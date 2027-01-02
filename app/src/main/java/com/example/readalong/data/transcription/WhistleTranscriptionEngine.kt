package com.example.readalong.data.transcription

import android.content.Context
import android.net.Uri
import com.example.readalong.domain.transcription.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import java.io.File

class WhistleTranscriptionEngine(private val context: Context, private val store: SpeechModelStore, override val id: String = SpeechModelStore.ID,
    private val connection: RecognitionConnection = RecognitionConnection(context),
    /** A [TranscriptionLanguages] code; "auto" lets Whistle detect the language. */
    private val language: String = TranscriptionLanguages.AUTO,
    private val onProgress: suspend (String) -> Unit = {},
    private val keywords: String = "") : TranscriptionEngine {
    /**
     * Keeps the recognition service bound across a sequence of bounded windows. The caller still
     * decodes and commits each window separately; this only avoids repeatedly starting the model
     * service for every 30-second slice of a long audiobook.
     */
    suspend fun <T> withPersistentSession(block: suspend (WhistleTranscriptionEngine) -> T): T =
        connection.withSession { session ->
            block(WhistleTranscriptionEngine(context, store, id, session, language, onProgress, keywords))
        }

    override fun transcribe(input: TranscriptionInput) = flow {
        require(!input.isDemo && input.audioUri != null)
        val duration = input.endMs - input.startMs
        require(duration in 1..30_000)
        val directory = File(context.filesDir, "recognition").apply { mkdirs() }
        val pcm = File(directory, "${java.util.UUID.randomUUID()}.pcm")
        var phase = "Reading audio"
        try {
            onProgress("Reading audio · ${com.example.readalong.playback.clockTime(input.startMs)}–${com.example.readalong.playback.clockTime(input.endMs)}")
            val decodeBegan = android.os.SystemClock.elapsedRealtime()
            val decodedMs = AudioDecoder(context).decode(Uri.parse(input.audioUri), input.fileStartMs, duration, pcm)
            android.util.Log.d("ReadAlongPerf", "audio_ms=$decodedMs decode_ms=${android.os.SystemClock.elapsedRealtime() - decodeBegan}")
            if (decodedMs == 0L) { onProgress("Saving the empty audio interval…"); return@flow }
            phase = "Speech recognition"
            store.withModel(id) { model ->
                onProgress("Loading ${store.spec(id).name}…")
                val recognitionBegan = android.os.SystemClock.elapsedRealtime()
                val json = coroutineScope {
                    val updates = kotlinx.coroutines.channels.Channel<Int>(kotlinx.coroutines.channels.Channel.CONFLATED)
                    val reporter = launch {
                        var previous: Int? = null
                        for (progress in updates) if (progress != previous) {
                            previous = progress
                            onProgress(if (progress < 0) "Loading ${store.spec(id).name}…"
                                else "${store.spec(id).name} · transcribing this audio section · ${progress.coerceIn(0, 100)}%")
                        }
                    }
                    try { connection.transcribe(
                        model, pcm, backend = store.spec(id).backend,
                        language = TranscriptionLanguages.forEngine(language),
                        keywords = keywords.takeIf { it.isNotBlank() },
                        cpuThreads = (context.applicationContext as? com.example.readalong.ReadAlongApplication)
                            ?.appPreferences?.preferences?.first()?.transcriptionCpuThreads ?: 0,
                        onProgress = { updates.trySend(it) },
                    ) }
                    finally { updates.close(); reporter.join() }
                }
                val recognitionMs = android.os.SystemClock.elapsedRealtime() - recognitionBegan
                runCatching {
                    val metrics = org.json.JSONObject(json)
                    android.util.Log.i("ReadAlongPerf", "recognition_ms=$recognitionMs whistle_ttft_ms=${metrics.optDouble("ttft_ms", -1.0)} whistle_decode_tps=${metrics.optDouble("decode_tps", -1.0)} detected_language=${metrics.optString("language", "unknown")} keyword_count=${keywords.lineSequence().count { it.isNotBlank() }}")
                }.onFailure { android.util.Log.d("ReadAlongPerf", "recognition_ms=$recognitionMs whistle_metrics_unavailable") }
                onProgress("Saving recognized text…")
                WhistleResult.segments(json, input.copy(endMs = minOf(input.endMs, input.startMs + decodedMs))).forEach { emit(it) }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            val explanation = when {
                failure is ModelUnavailableException -> failure.message ?: "Download the offline speech model in Settings, then try again."
                failure is SecurityException -> "ReadAlong lost access to this book's audio. Choose its folder again in Library folders, then try again."
                phase == "Reading audio" -> "Couldn't read part of this audio file. Check that it plays and is saved on this phone (not only in the cloud), then try again."
                else -> "The speech model stopped. Check that it's installed (Settings → Offline speech models) and close other apps, then try again."
            }
            throw SpeechPreparationException(explanation, failure)
        } finally { pcm.delete() }
    }.flowOn(Dispatchers.IO)
}

class SpeechPreparationException(val explanation: String, cause: Throwable) : Exception(explanation, cause)
