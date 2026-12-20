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
            append(timestamp.get().format(Date())).append(" [").append(safeCategory).append("] ")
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
                failure.stackTrace.take(12).forEach { frame -> append("\n  at ").append(sanitize(frame.toString()).take(300)) }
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
            File(context.applicationContext.filesDir, FILE_NAME)
                .takeIf { it.isFile }?.readText()?.takeLast(MAX_BYTES) ?: "No debug events recorded yet."
        }.getOrDefault("Debug log unavailable.")
    }

    /** Includes crash and background failures as well as the operational event journal. */
    fun readAll(context: Context): String {
        val events = CrashDiagnostics.redactPortable(read(context))
        val crashAndBackground = CrashDiagnostics.read(context)
        return buildString {
            append(events)
            if (crashAndBackground != "No captured crash.") {
                append("\n\n--- Crash and background details ---\n")
                append(crashAndBackground)
            }
        }.take(MAX_BYTES + 24_000)
    }

    fun clear(context: Context) = synchronized(lock) {
        runCatching {
            val root = context.applicationContext.filesDir
            File(root, FILE_NAME).delete()
            File(root, "background-errors.txt").delete()
            File(root, "last-crash.txt").delete()
        }
        record(context, "debug-log", "Log cleared by user")
    }

    private fun sanitize(input: String): String =
        CrashDiagnostics.redactPortable(input).replace(Regex("[\\r\\n\\t]+"), " ")
}
