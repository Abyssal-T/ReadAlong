package com.example.readalong.data.diagnostics

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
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
        val safeMessage = sanitize(message).take(2_000)
        val entry = buildString {
            append(timestamp.get().format(Date())).append(" [").append(safeCategory).append("] ")
            append(safeMessage)
            error?.let {
                append("\n").append(it.javaClass.name).append(": ")
                append(sanitize(it.message.orEmpty()).take(1_000))
                it.stackTrace.take(12).forEach { frame -> append("\n  at ").append(sanitize(frame.toString()).take(300)) }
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

    fun clear(context: Context) = synchronized(lock) {
        runCatching { File(context.applicationContext.filesDir, FILE_NAME).delete() }
        record(context, "debug-log", "Log cleared by user")
    }

    private fun sanitize(input: String): String =
        CrashDiagnostics.redactPortable(input).replace(Regex("[\\r\\n\\t]+"), " ")
}
