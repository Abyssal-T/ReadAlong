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
        startMs: Long = 0L,
        endMs: Long = durationMs,
    ): Int {
        require(projectId.isNotBlank() && audioUri.isNotBlank() && durationMs > 0L)
        require(startMs in 0 until durationMs && endMs in (startMs + 1)..durationMs) {
            "The source-audio transcription range is invalid."
        }
        return engine.withPersistentSession { sessionEngine ->
            val state = checkpoint?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
            var cursor = checkpointCursor(state.toString(), endMs).coerceAtLeast(startMs)
            var saved = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val window = nextWindow(cursor, endMs) ?: break
                val start = window.first
                val end = window.second
                val turns = repository.getSourceSpeakerTurnsForRange(projectId, start, end)
                val batch = ArrayList<com.example.readalong.domain.model.TranscriptSegment>(64)
                sessionEngine.transcribe(
                    TranscriptionInput(
                        bookId = projectId,
                        chapterId = SOURCE_AUDIO_CHAPTER,
                        audioUri = audioUri,
                        startMs = start,
                        endMs = end,
                        isDemo = false,
                        fileStartMs = start,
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
                onProgress(SourceTranscriptionProgress(cursor - startMs, endMs - startMs, saved))
            }
            saved
        }
    }

    companion object {
        const val WINDOW_MS = 30_000L
        const val SOURCE_AUDIO_CHAPTER = "source-audio"

        /** Parse and clamp the durable cursor so corrupt or stale checkpoints cannot skip audio. */
        internal fun checkpointCursor(checkpoint: String?, durationMs: Long): Long {
            require(durationMs > 0L)
            val state = checkpoint?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
            return state.optLong("transcription_cursor_ms", 0L).coerceIn(0L, durationMs)
        }

        /** Returns one bounded half-open audio interval, or null when the source is complete. */
        internal fun nextWindow(cursorMs: Long, durationMs: Long): Pair<Long, Long>? {
            require(durationMs > 0L && cursorMs >= 0L)
            if (cursorMs >= durationMs) return null
            return cursorMs to (cursorMs + minOf(WINDOW_MS, durationMs - cursorMs))
        }
    }
}
