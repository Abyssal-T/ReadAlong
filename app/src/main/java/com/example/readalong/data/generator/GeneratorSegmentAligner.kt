package com.example.readalong.data.generator

import android.net.Uri
import com.example.readalong.data.transcription.WhistleTranscriptionEngine
import com.example.readalong.domain.alignment.EpubAligner
import com.example.readalong.domain.epub.EpubBlock
import com.example.readalong.domain.transcription.TranscriptionEngine
import com.example.readalong.domain.transcription.TranscriptionInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

data class GeneratorSegmentAlignmentSummary(
    val matchedWords: Int,
    val totalWords: Int,
    val coverage: Float,
    val durationMs: Long,
)

data class GeneratorSegmentAlignmentBatchResult(
    val aligned: Int,
    val alreadyAligned: Int,
    val failed: Int,
    val checked: Int,
    val failures: List<String> = emptyList(),
)

/**
 * Uses ReadAlong's existing offline Whistle word timestamps, then maps those real acoustic
 * times back to the generated source text with EpubAligner. It never interpolates word times.
 */
class GeneratorSegmentAligner(
    private val engine: TranscriptionEngine,
    private val repository: GeneratorRepository,
    private val audioStore: GeneratorAudioStore,
    private val aligner: EpubAligner = EpubAligner(),
) {
    suspend fun alignAndSave(
        segmentId: String,
        durationMs: Long,
        minimumCoverage: Float = 0.70f,
    ): GeneratorSegmentAlignmentSummary = withRecognizer { recognizer ->
        alignAndSaveUsing(recognizer, segmentId, durationMs, minimumCoverage)
    }

    suspend fun alignSegments(
        segmentIds: List<String>,
        durationMs: (File) -> Long,
        onProgress: (checked: Int, total: Int, segmentId: String) -> Unit = { _, _, _ -> },
    ): GeneratorSegmentAlignmentBatchResult {
        require(segmentIds.distinct().size == segmentIds.size) { "Alignment batch contains duplicate segment IDs." }
        var aligned = 0
        var alreadyAligned = 0
        var failed = 0
        var checked = 0
        val failures = mutableListOf<String>()
        withRecognizer { recognizer ->
            for (segmentId in segmentIds) {
                when (alignOne(recognizer, segmentId, durationMs) { message -> failures += message }) {
                    ALIGNMENT_SAVED -> aligned++
                    ALIGNMENT_ALREADY_VALID -> alreadyAligned++
                    else -> failed++
                }
                checked++
                onProgress(checked, segmentIds.size, segmentId)
            }
        }
        return GeneratorSegmentAlignmentBatchResult(aligned, alreadyAligned, failed, checked, failures)
    }

    suspend fun alignProject(
        projectId: String,
        durationMs: (File) -> Long,
        onProgress: (checked: Int, total: Int, segmentId: String) -> Unit = { _, _, _ -> },
    ): GeneratorSegmentAlignmentBatchResult = alignPaged(
        total = repository.getProjectSegmentCount(projectId),
        page = { offset -> repository.getProjectSegmentPage(projectId, offset) },
        durationMs = durationMs,
        onProgress = onProgress,
    )

    suspend fun alignChapter(
        projectId: String,
        chapterId: String,
        durationMs: (File) -> Long,
        onProgress: (checked: Int, total: Int, segmentId: String) -> Unit = { _, _, _ -> },
    ): GeneratorSegmentAlignmentBatchResult = alignPaged(
        total = repository.getChapterSegmentCount(projectId, chapterId),
        page = { offset -> repository.getChapterSegmentPage(projectId, chapterId, offset) },
        durationMs = durationMs,
        onProgress = onProgress,
    )

    private suspend fun alignPaged(
        total: Int,
        page: suspend (Int) -> List<GeneratorSegmentEntity>,
        durationMs: (File) -> Long,
        onProgress: (Int, Int, String) -> Unit,
    ): GeneratorSegmentAlignmentBatchResult {
        require(total > 0) { "There are no speech segments to align." }
        var aligned = 0
        var alreadyAligned = 0
        var failed = 0
        var checked = 0
        val failures = mutableListOf<String>()
        withRecognizer { recognizer ->
            var offset = 0
            while (offset < total) {
                val items = page(offset)
                require(items.isNotEmpty()) { "Segment paging ended unexpectedly during word alignment." }
                for (segment in items) {
                    when (alignOne(recognizer, segment.id, durationMs) { message -> failures += message }) {
                        ALIGNMENT_SAVED -> aligned++
                        ALIGNMENT_ALREADY_VALID -> alreadyAligned++
                        else -> failed++
                    }
                    checked++
                    onProgress(checked, total, segment.id)
                }
                offset += items.size
            }
        }
        return GeneratorSegmentAlignmentBatchResult(aligned, alreadyAligned, failed, checked, failures)
    }

    private suspend fun alignOne(
        recognizer: TranscriptionEngine,
        segmentId: String,
        durationMs: (File) -> Long,
        onFailure: (String) -> Unit = {},
    ): Int {
        return try {
            val segment = repository.getSegment(segmentId) ?: error("Unknown generator segment.")
            val audioPath = segment.audioPath ?: error("Segment $segmentId has no audio path.")
            val audioSha = segment.audioSha256 ?: error("Segment $segmentId has no audio checksum.")
            require(audioStore.verifySegment(segmentId)) {
                "Segment $segmentId has no checksum-verified generated audio."
            }
            val existing = segment.alignmentJson?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (existing?.optString("audio_sha256").equals(audioSha, ignoreCase = true) &&
                existing?.optLong("duration_ms", 0L)?.let { it > 0L } == true &&
                existing?.optJSONArray("words")?.length()?.let { it > 0 } == true
            ) return ALIGNMENT_ALREADY_VALID
            val audioFile = audioStore.resolve(audioPath)
            alignAndSaveUsing(recognizer, segmentId, durationMs(audioFile), DEFAULT_MINIMUM_COVERAGE)
            ALIGNMENT_SAVED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            onFailure("$segmentId: ${failure.message ?: failure.javaClass.simpleName}")
            ALIGNMENT_FAILED
        }
    }

    private suspend fun <T> withRecognizer(block: suspend (TranscriptionEngine) -> T): T {
        val whistle = engine as? WhistleTranscriptionEngine ?: return block(engine)
        return whistle.withPersistentSession { session -> block(session) }
    }

    private suspend fun alignAndSaveUsing(
        recognizer: TranscriptionEngine,
        segmentId: String,
        durationMs: Long,
        minimumCoverage: Float,
    ): GeneratorSegmentAlignmentSummary {
        require(durationMs in 1..(24L * 60 * 60 * 1000)) { "Invalid generated audio duration." }
        require(minimumCoverage in 0f..1f)
        val segment = repository.getSegment(segmentId) ?: error("Unknown generator segment.")
        require(segment.audioPath != null && segment.audioSha256 != null && audioStore.verifySegment(segmentId)) {
            "Generated audio must be checksum-verified in local storage before alignment."
        }
        val audioFile = audioStore.resolve(segment.audioPath)
        val audioUri = Uri.fromFile(audioFile).toString()
        val project = repository.getProject(segment.projectId) ?: error("Unknown generator project.")
        // Portable project imports intentionally detach from the destination library's book IDs.
        // The recognizer only needs a stable transcript owner; use the project ID when no library book exists.
        val transcriptionBookId = project.sourceBookId ?: project.id

        val transcript = mutableListOf<com.example.readalong.domain.model.TranscriptSegment>()
        var offsetMs = 0L
        while (offsetMs < durationMs) {
            val endMs = minOf(offsetMs + MAX_TRANSCRIPTION_WINDOW_MS, durationMs)
            val input = TranscriptionInput(
                bookId = transcriptionBookId,
                chapterId = segment.chapterId,
                audioUri = audioUri,
                startMs = offsetMs,
                endMs = endMs,
                isDemo = false,
                fileStartMs = offsetMs,
            )
            transcript += recognizer.transcribe(input).toList()
            offsetMs = endMs
        }
        if (transcript.isEmpty()) error("Speech recognition returned no usable word timings.")

        val sourceBlock = EpubBlock(
            ordinal = 0,
            spine = 0,
            href = "generated-segment/$segmentId",
            text = segment.sourceText,
        )
        val result = aligner.align(listOf(sourceBlock), transcript)
        val words = result.blocks.single().words.sortedBy { it.startMs }
        val totalWords = WORD_PATTERN.findAll(segment.sourceText).count()
        val matchedWords = words.distinctBy { it.start to it.end }.size
        val coverage = if (totalWords == 0) 0f else matchedWords.toFloat() / totalWords
        if (matchedWords == 0 || coverage < minimumCoverage) {
            error("Word alignment coverage ${(coverage * 100).toInt()}% is below the required ${(minimumCoverage * 100).toInt()}%. Audio is preserved for retry.")
        }
        require(words.all { it.startMs >= 0 && it.endMs > it.startMs && it.endMs <= durationMs }) {
            "Recognizer returned word timings outside the generated audio."
        }

        val alignmentJson = JSONObject()
            .put("schema_version", 1)
            .put("audio_sha256", segment.audioSha256)
            .put("duration_ms", durationMs)
            .put("matched_words", matchedWords)
            .put("total_words", totalWords)
            .put("coverage", coverage.toDouble())
            .put("words", JSONArray().apply {
                words.distinctBy { it.start to it.end }.forEach { word ->
                    this.put(JSONObject()
                        .put("word", word.word)
                        .put("start_ms", word.startMs)
                        .put("end_ms", word.endMs)
                        .put("char_start", word.start)
                        .put("char_end", word.end)
                        .put("confidence", word.confidence.toDouble()))
                }
            })
            .toString()
        repository.saveSegmentAlignment(segmentId, alignmentJson)
        return GeneratorSegmentAlignmentSummary(matchedWords, totalWords, coverage, durationMs)
    }

    companion object {
        private const val ALIGNMENT_FAILED = 0
        private const val ALIGNMENT_SAVED = 1
        private const val ALIGNMENT_ALREADY_VALID = 2
        private const val MAX_TRANSCRIPTION_WINDOW_MS = 30_000L
        private const val DEFAULT_MINIMUM_COVERAGE = 0.70f
        private val WORD_PATTERN = Regex("[\\p{L}\\p{N}]+(?:['’][\\p{L}\\p{N}]+)*")
    }
}
