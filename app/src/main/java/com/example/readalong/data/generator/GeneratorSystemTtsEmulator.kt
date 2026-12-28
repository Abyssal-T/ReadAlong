package com.example.readalong.data.generator

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Produces a short, disposable stand-in source recording using the device's installed TTS engine.
 * It is not a book-to-audiobook feature: it exercises the existing source-audio pipeline while a
 * real audiobook is absent.
 */
object GeneratorSystemTtsEmulator {
    suspend fun synthesizeSourceSample(context: Context, text: String, destination: File): File {
        val sample = text.trim().take(MAX_SAMPLE_CHARACTERS)
        require(sample.length >= MIN_SAMPLE_CHARACTERS) {
            "There is not enough chapter text to create a source-audio test sample."
        }
        destination.parentFile?.mkdirs()
        destination.delete()
        withContext(Dispatchers.Main.immediate) {
            withTimeout(SYNTHESIS_TIMEOUT_MS) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    var engine: TextToSpeech? = null
                    var finished = false
                    val utteranceId = "readalong-source-${UUID.randomUUID()}"
                    fun finish(failure: Throwable? = null) {
                        if (finished) return
                        finished = true
                        engine?.stop()
                        engine?.shutdown()
                        if (failure != null) {
                            destination.delete()
                            if (continuation.isActive) continuation.resumeWithException(failure)
                        } else if (continuation.isActive) {
                            continuation.resume(Unit)
                        }
                    }
                    continuation.invokeOnCancellation {
                        engine?.stop()
                        engine?.shutdown()
                        destination.delete()
                    }
                    engine = TextToSpeech(context.applicationContext) { status ->
                        if (status != TextToSpeech.SUCCESS) {
                            finish(IllegalStateException("Android's installed text-to-speech engine could not start."))
                            return@TextToSpeech
                        }
                        val tts = engine ?: run {
                            finish(IllegalStateException("Android's text-to-speech engine was released unexpectedly."))
                            return@TextToSpeech
                        }
                        val language = tts.setLanguage(Locale.US)
                        if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) {
                            finish(IllegalStateException("The installed system TTS engine has no supported English voice."))
                            return@TextToSpeech
                        }
                        tts.setSpeechRate(1.0f)
                        tts.setPitch(1.0f)
                        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(id: String?) = Unit
                            override fun onDone(id: String?) {
                                if (id == utteranceId) {
                                    if (destination.isFile && destination.length() > MIN_AUDIO_BYTES) finish()
                                    else finish(IllegalStateException("System TTS finished without creating a readable audio sample."))
                                }
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(id: String?) {
                                if (id == utteranceId) finish(IllegalStateException("System TTS failed while creating the source-audio sample."))
                            }
                            override fun onError(id: String?, errorCode: Int) {
                                if (id == utteranceId) finish(IllegalStateException("System TTS failed with error $errorCode."))
                            }
                        })
                        val result = tts.synthesizeToFile(sample, Bundle(), destination, utteranceId)
                        if (result != TextToSpeech.SUCCESS) {
                            finish(IllegalStateException("The installed system TTS engine rejected the source-audio sample."))
                        }
                    }
                }
            }
        }
        require(destination.isFile && destination.length() > MIN_AUDIO_BYTES) {
            "System TTS did not produce a valid source-audio sample."
        }
        return destination
    }

    private const val MAX_SAMPLE_CHARACTERS = 4_500
    private const val MIN_SAMPLE_CHARACTERS = 120
    private const val MIN_AUDIO_BYTES = 1_024L
    private const val SYNTHESIS_TIMEOUT_MS = 180_000L
}
