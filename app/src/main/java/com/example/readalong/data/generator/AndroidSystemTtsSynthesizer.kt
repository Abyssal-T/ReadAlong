package com.example.readalong.data.generator

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Uses the speech engine configured in Android settings; output is a verified WAV segment. */
internal class AndroidSystemTtsSynthesizer(context: Context) {
    private val appContext = context.applicationContext

    suspend fun synthesize(text: String, output: File): ByteArray = withContext(Dispatchers.Main) {
        require(text.isNotBlank()) { "Cannot synthesize empty text." }
        output.parentFile?.mkdirs()
        suspendCancellableCoroutine { continuation ->
            var engine: TextToSpeech? = null
            var finished = false
            fun finish(bytes: ByteArray? = null, failure: Throwable? = null) {
                if (finished) return
                finished = true
                engine?.shutdown()
                if (failure != null) {
                    output.delete()
                    if (continuation.isActive) continuation.resumeWithException(failure)
                } else if (bytes != null && continuation.isActive) {
                    continuation.resume(bytes)
                }
            }
            continuation.invokeOnCancellation {
                engine?.stop()
                engine?.shutdown()
                output.delete()
            }
            engine = TextToSpeech(appContext) { status ->
                val tts = engine
                if (status != TextToSpeech.SUCCESS || tts == null) {
                    finish(failure = IllegalStateException("Android system TTS could not initialize. Check that a speech engine and voice are installed in Android settings."))
                    return@TextToSpeech
                }
                val language = tts.setLanguage(Locale.getDefault())
                if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) {
                    finish(failure = IllegalStateException("The Android system TTS engine does not support the phone's current language. Install a supported voice or change the system TTS language."))
                    return@TextToSpeech
                }
                val utteranceId = UUID.randomUUID().toString()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String) = Unit
                    override fun onDone(id: String) {
                        if (id != utteranceId) return
                        try {
                            val bytes = output.readBytes()
                            require(bytes.size >= 44 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                                String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") {
                                "The installed Android TTS engine did not produce a WAV audio file."
                            }
                            require(bytes.size <= 32 * 1024 * 1024) { "Android TTS segment exceeded the 32 MB safety limit." }
                            finish(bytes = bytes)
                        } catch (failure: Throwable) {
                            finish(failure = failure)
                        }
                    }
                    override fun onError(id: String) {
                        if (id == utteranceId) finish(failure = IllegalStateException("Android system TTS failed while speaking this segment."))
                    }
                })
                val result = tts.synthesizeToFile(text, Bundle(), output, utteranceId)
                if (result != TextToSpeech.SUCCESS) {
                    finish(failure = IllegalStateException("Android system TTS rejected the speech request."))
                }
            }
        }
    }
}
