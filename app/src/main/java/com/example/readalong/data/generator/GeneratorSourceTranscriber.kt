package com.example.readalong.data.generator

import android.net.Uri
import com.example.readalong.domain.transcription.TranscriptionInput
import com.example.readalong.data.transcription.WhistleTranscriptionEngine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import org.json.JSONObject

data class SourceTranscriptionProgress(val processedMs: Long, val totalMs: Long, val savedSegments: Int)

/**
 * Local source-audio ASR. It never holds more than one 30-second decoder window and commits
 * each window before advancing the checkpoint, so process death does not discard completed work.
 */
class GeneratorSourceTranscriber(
    private val engine: WhistleTranscriptionEngine,
    private val repository: GeneratorRepository,
    private val onProgress: suspend (SourceTranscriptionProgress) -> Unit = {},
    private val onCheckpoint: suspend (String) -> Unit = {},
) {
    suspend fun transcribe(
        projectId: String,
        audioUri: String,
        durationMs: Long,
        checkpoint: String? = null,
    ): Int {
        require(projectId.isNotBlank() && audioUri.isNotBlank() && durationMs > 0L)
        return engine.withPersistentSession { sessionEngine ->
            val state = checkpoint?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
            var cursor = state.optLong("transcription_cursor_ms", 0L).coerceIn(0L, durationMs)
            var saved = 0
            while (cursor < durationMs) {
                currentCoroutineContext().ensureActive()
                val end = minOf(durationMs, cursor + WINDOW_MS)
                val turns = repository.getSourceSpeakerTurnsForRange(projectId, cursor, end)
                val batch = ArrayList<com.example.readalong.domain.model.TranscriptSegment>(64)
                sessionEngine.transcribe(
                    TranscriptionInput(
                        bookId = projectId,
                        chapterId = SOURCE_AUDIO_CHAPTER,
                        audioUri = audioUri,
                        startMs = cursor,
                        endMs = end,
                        isDemo = false,
                        fileStartMs = cursor,
                    )
                ).collect { segment ->
                    if (segment.text.isNotBlank() && segment.endMs > segment.startMs) batch += segment
                }
                repository.saveSourceTranscripts(projectId, batch, turns)
                saved += batch.size
                cursor = end
                state.put("schema_version", 1)
                    .put("transcription_cursor_ms", cursor)
                    .put("transcription_schema_version", 1)
                onCheckpoint(state.toString())
                onProgress(SourceTranscriptionProgress(cursor, durationMs, saved))
            }
            saved
        }
    }

    companion object {
        const val WINDOW_MS = 30_000L
        const val SOURCE_AUDIO_CHAPTER = "source-audio"
    }
}
