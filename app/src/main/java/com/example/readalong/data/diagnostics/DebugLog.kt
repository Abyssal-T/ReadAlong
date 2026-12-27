package com.example.readalong.data.diagnostics

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.security.MessageDigest
import java.util.Date
import java.util.Locale

/**
 * Bounded, append-only diagnostic journal. It deliberately records operational metadata,
 * not book text, credentials, audio, or model prompts.
 */
object DebugLog {
    private const val FILE_NAME = "debug-log.txt"
    private const val MAX_BYTES = 512 * 1024
    private const val KEEP_BYTES = 384 * 1024
    private val lock = Any()
    private val timestamp = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    fun record(context: Context, category: String, message: String, error: Throwable? = null) {
        val safeCategory = sanitize(category).take(48)
        // When an exception is supplied, caller text may embed EPUB excerpts, filenames, or server
        // responses. Keep the operation category and exception type instead.
        val safeMessage = if (error != null) {
            "Operation failed (${error.javaClass.simpleName})."
        } else {
            sanitize(message).take(2_000)
        }
        val entry = buildString {
            append(timestamp.get().format(Date()))
                .append(" [v").append(com.example.readalong.BuildConfig.VERSION_NAME)
                .append("+").append(com.example.readalong.BuildConfig.VERSION_CODE).append("]")
                .append(" [").append(safeCategory).append("] ")
            append(safeMessage)
            error?.let { failure ->
                // Exception messages can contain source excerpts, file contents, or signed URLs.
                // Keep a stable message fingerprint for support correlation, never the raw message.
                val messageHash = failure.message.orEmpty().takeIf { it.isNotBlank() }?.let { value ->
                    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
                        .take(8).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
                }
                append("\n").append(failure.javaClass.name)
                messageHash?.let { append(" message_sha256=").append(it) }
                generateSequence(failure.cause) { it.cause }.take(4).forEach { cause ->
                    append("\ncaused_by=").append(cause.javaClass.name)
                }
                failure.stackTrace.take(48).forEach { frame -> append("\n  at ").append(sanitize(frame.toString()).take(300)) }
            }
            append('\n')
        }
        synchronized(lock) {
            runCatching {
                val file = File(context.applicationContext.filesDir, FILE_NAME)
                if (file.exists() && file.length() + entry.toByteArray().size > MAX_BYTES) {
                    val tail = file.readBytes().takeLast(KEEP_BYTES).toByteArray()
                    file.writeBytes(tail)
                }
                file.appendText(entry)
            }
        }
    }

    fun read(context: Context): String = synchronized(lock) {
        runCatching {
            val version = "ReadAlong v" + com.example.readalong.BuildConfig.VERSION_NAME + " (" + com.example.readalong.BuildConfig.VERSION_CODE + ")"
            val device = android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + " · Android " + android.os.Build.VERSION.RELEASE + " · API " + android.os.Build.VERSION.SDK_INT
            val contents = File(context.applicationContext.filesDir, FILE_NAME)
                .takeIf { it.isFile }?.readText()?.takeLast(MAX_BYTES) ?: "No debug events recorded yet."
            version + "\n" + device + "\n--- Newest events below; each event carries its own app version. Older entries without a version tag are from earlier builds. ---\n" + contents
        }.getOrDefault("Debug log unavailable.")
    }

    fun clear(context: Context) = synchronized(lock) {
        runCatching { File(context.applicationContext.filesDir, FILE_NAME).delete() }
        record(context, "debug-log", "Log cleared by user")
    }

    private fun sanitize(input: String): String =
        CrashDiagnostics.redactPortable(input).replace(Regex("[\\r\\n\\t]+"), " ")
}
