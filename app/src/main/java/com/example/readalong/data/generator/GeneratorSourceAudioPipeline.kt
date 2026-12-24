package com.example.readalong.data.generator

import android.content.Context
import android.net.Uri
import com.example.readalong.data.transcription.SpeechModelStore
import com.example.readalong.data.transcription.WhistleTranscriptionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import org.json.JSONObject

data class GeneratorSourceAudioPipelineResult(
    val detectedSpeakers: Int,
    val diarizedTurns: Int,
    val transcriptPassages: Int,
    val matchedCharacters: Int,
    val recoveredVoices: Int,
    val unresolvedSpeakers: Int,
    val failures: List<String>,
)

/** One resumable, local-only operation for diarization → ASR → EPUB matching → voice cloning. */
class GeneratorSourceAudioPipeline(
    context: Context,
    private val repository: GeneratorRepository,
    private val diarizationModels: SpeakerDiarizationModelStore,
    private val speechModel: SpeechModelStore,
    private val transcriptionEngine: WhistleTranscriptionEngine,
    private val speechGenerator: QwenLocalSpeechGenerator,
    private val chapterReader: GeneratorChapterReader,
    private val localAnalysisEngine: GeneratorLocalAnalysisEngine,
    private val buildFingerprint: String,
) {
    private val app = context.applicationContext

    suspend fun prepare(
        projectId: String,
        onProgress: suspend (String) -> Unit = {},
        onDiarizationDownload: (DiarizationDownloadProgress) -> Unit = {},
        onQwenDownload: (QwenDownloadProgress) -> Unit = {},
    ): GeneratorSourceAudioPipelineResult {
        var state = repository.getDiarizationState(projectId)
            ?: error("Choose the source audiobook before preparing its original voices.")
        require(state.audioUri.isNotBlank() && state.durationMs > 0L) {
            "The imported project needs its source audiobook relinked first."
        }
        check(speechModel.available()) {
            "Install the offline speech-recognition model in Settings before preparing source voices."
        }
        var hasIncompleteChapters = false
        var chapterOffset = 0
        val chapterCount = repository.getChapterCount(projectId)
        while (chapterOffset < chapterCount) {
            val page = repository.getChapterPage(projectId, chapterOffset, 10)
            require(page.isNotEmpty()) { "Indexed chapter list ended unexpectedly." }
            if (page.any { chapter ->
                val analysis = chapter.analysisJson?.let { runCatching { JSONObject(it) }.getOrNull() }
                val complete = analysis?.optBoolean("complete") == true
                val dialogue = analysis?.optJSONArray("dialogue")
                val unresolved = dialogue != null && (0 until dialogue.length()).any { index ->
                    dialogue.optJSONObject(index)?.optString("resolved_speaker_id").isNullOrBlank()
                }
                !complete || unresolved
            }) hasIncompleteChapters = true
            chapterOffset += page.size
        }
        if (hasIncompleteChapters) {
            onProgress("Analyzing the complete EPUB locally before matching its original cast…")
            GeneratorLocalProjectAnalyzer(
                repository = repository,
                chapterReader = chapterReader,
                engine = localAnalysisEngine,
                buildFingerprint = buildFingerprint,
                onProgress = onProgress,
            ).analyzeAll(projectId)
        }
        if (repository.getCastMembers(projectId).none { it.castRole == "narrator" }) {
            val narrator = repository.ensureProvisionalCastMember(
                projectId, "Narrator", "Narration voice for this audiobook.",
            )
            repository.updateCastIdentity(
                narrator.id, narrator.displayName, emptyList(), narrator.notes,
                narrator.identityLocked, "narrator",
            )
        }
        var checkpoint = state.checkpointJson
        if (!diarizationModels.status().installed) {
            onProgress("Installing verified local speaker-recognition models…")
            diarizationModels.download(onDiarizationDownload)
        }

        onProgress("Detecting speakers across the source audiobook…")
        repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "running")
        val diarizer = LocalSpeakerDiarizationEngine(
            context = app,
            models = diarizationModels,
            onWindowCompleted = { turns ->
                repository.saveDiarizationTurns(projectId, turns)
            },
            onCheckpoint = { value ->
                checkpoint = value
                repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, value, "running")
            },
            onProgress = { progress ->
                onProgress("Speaker detection: ${progress.processedMs / 1000}s / ${progress.totalMs / 1000}s")
            },
        )
        try {
            diarizer.diarize(Uri.parse(state.audioUri), state.durationMs, checkpoint).collect { }
        } catch (cancelled: CancellationException) {
            repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "paused")
            throw cancelled
        } catch (failure: Exception) {
            repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "failed")
            throw failure
        }

        repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "completed")
        val diarizedTurnCount = repository.getSourceSpeakerTurnCount(projectId)
        val detectedSpeakers = repository.getSourceSpeakerIds(projectId).size

        try {
        onProgress("Transcribing source speech locally in resumable 30-second windows…")
        val transcriber = GeneratorSourceTranscriber(
            engine = transcriptionEngine,
            repository = repository,
            onCheckpoint = { value ->
                checkpoint = value
                repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, value, "running")
            },
            onProgress = { progress ->
                onProgress("Local transcription: ${progress.processedMs / 1000}s / ${progress.totalMs / 1000}s")
            },
        )
        transcriber.transcribe(projectId, state.audioUri, state.durationMs, checkpoint)
        state = repository.getDiarizationState(projectId) ?: state
        checkpoint = state.checkpointJson
        val transcriptCount = repository.getSourceTranscriptCount(projectId)

        onProgress("Matching source voices to validated EPUB dialogue…")
        val matcher = GeneratorSourceCharacterMatcher(repository) { progress -> onProgress(progress) }
        val matches = matcher.match(projectId)
        val updatedCheckpoint = JSONObject(checkpoint ?: "{}")
            .put("schema_version", 1)
            .put("speaker_cast_map", matcher.checkpointMap(matches))
        checkpoint = updatedCheckpoint.toString()
        repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "completed")

        onProgress("Cloning matched character and narration voices locally…")
        val recovery = GeneratorSourceVoiceRecovery(app, repository, speechGenerator)
        val recovered = recovery.recover(
            projectId = projectId,
            audioUri = state.audioUri,
            durationMs = state.durationMs,
            checkpoint = checkpoint,
            onProgress = onProgress,
            onModelProgress = onQwenDownload,
            onCheckpoint = { value ->
                checkpoint = value
                repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, value, "running")
            },
        )
        repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "completed")
        return GeneratorSourceAudioPipelineResult(
            detectedSpeakers = detectedSpeakers,
            diarizedTurns = diarizedTurnCount,
            transcriptPassages = transcriptCount,
            matchedCharacters = matches.matches.size,
            recoveredVoices = recovered.cloned,
            unresolvedSpeakers = (matches.unresolvedSpeakerIds.toSet() - recovered.recoveredSpeakerIds.toSet() + recovered.skipped.toSet()).size,
            failures = recovered.failures,
        )
        } catch (cancelled: CancellationException) {
            repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "paused")
            throw cancelled
        } catch (failure: Exception) {
            repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "failed")
            com.example.readalong.data.diagnostics.DebugLog.record(
                app, "source-audio-pipeline-error",
                "Source-audio transcription, character matching, or voice recovery failed; completed checkpoints were preserved.",
                failure,
            )
            throw failure
        }
    }
}
