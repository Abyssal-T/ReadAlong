package com.example.readalong.data.diagnostics

import android.content.Context
import java.io.File

/** Save bounded stack locations locally, then let Android handle the crash normally. No book text. */
object CrashDiagnostics {
    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            try {
                val report = buildString {
                    append("ReadAlong v${com.example.readalong.BuildConfig.VERSION_NAME} (${com.example.readalong.BuildConfig.VERSION_CODE})\n")
                    append("${System.currentTimeMillis()} · ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} · API ${android.os.Build.VERSION.SDK_INT}\n")
                    append("Fatal thread: ${thread.name} (id=${thread.id})\n")
                    generateSequence(failure) { it.cause }.take(8).forEach { cause ->
                        append(cause.javaClass.name).append('\n')
                        cause.stackTrace.take(32).forEach { append(it.toString()).append('\n') }
                    }
                }.take(16000)
                File(context.filesDir, "last-crash.txt").writeText(report)
                DebugLog.record(context, "fatal-crash", "Uncaught exception on thread ${thread.name}", failure)
            } catch (_: Throwable) { }
            previous?.uncaughtException(thread, failure)
        }
    }
    fun readAll(context: Context): String = runCatching {
        val version = "ReadAlong v${com.example.readalong.BuildConfig.VERSION_NAME} (${com.example.readalong.BuildConfig.VERSION_CODE})"
        val fatal = File(context.filesDir, "last-crash.txt").takeIf { it.isFile }?.readText().orEmpty()
        val background = BackgroundFailures.read(context).orEmpty()
        val events = DebugLog.read(context)
        redact(buildString {
            append(version).append("\\n")
            append("DEVICE: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})\\n")
            if (fatal.isNotBlank() && fatal != "No captured crash.") append("\\n=== LAST FATAL CRASH ===\\n").append(fatal)
            if (background.isNotBlank()) append("\\n=== BACKGROUND ERRORS ===\\n").append(background)
            append("\\n=== RECENT EVENT JOURNAL ===\\n").append(events)
        })
    }.getOrDefault("Crash report unavailable.")

    fun clear(context: Context) {
        listOf("last-crash.txt", "background-errors.txt").forEach { File(context.filesDir, it).delete() }
        DebugLog.record(context, "crash-center", "Saved crash reports cleared by user")
    }

    fun hasIncident(context: Context): Boolean =
        File(context.filesDir, "last-crash.txt").let { it.isFile && it.length() > 0 } ||
        File(context.filesDir, "background-errors.txt").let { it.isFile && it.length() > 0 }

    fun likelyCause(report: String): String {
        val value = report.lowercase()
        return when {
            "android.database" in value || "sqlite" in value || "room" in value -> "A local database operation failed. The stack trace identifies the failing database call."
            "workmanager" in value || "workinfo" in value || "observeforever" in value -> "A background-work observer or WorkManager lifecycle operation failed."
            "securityexception" in value || "documentsui" in value || "contentresolver" in value -> "Android denied a file or folder operation. Check storage access and the selected document provider."
            "outofmemoryerror" in value -> "The app ran out of memory. The report identifies the operation and stack location."
            "androidx.compose" in value -> "A user-interface composition or lifecycle operation failed."
            "network" in value || "socketexception" in value || "unknownhostexception" in value -> "A network operation failed."
            else -> "No known signature matched. The exception and stack trace below remain the authoritative evidence."
        }
    }

    fun read(context: Context): String = runCatching {
        val crash = File(context.filesDir, "last-crash.txt").takeIf { it.length() in 1..16000 }?.readText() ?: "No captured crash."
        val background = BackgroundFailures.read(context)
        redact(if (background == null) crash else "$crash\nRecovered background errors:\n$background")
    }.getOrDefault("Crash report unavailable.")

    /**
     * Diagnostics can contain exception messages or paths supplied by platform libraries.
     * Strip common credentials and private storage paths before anything is copied for support.
     */
    internal fun redact(input: String): String = redactInternal(input, 24_000)

    /** Same credential/path filtering without truncating user project records. */
    internal fun redactPortable(input: String): String = redactInternal(input, Int.MAX_VALUE)

    private fun redactInternal(input: String, maxChars: Int): String {
        var value = input
        value = Regex("(?i)(authorization\\s*[:=]\\s*bearer\\s+)[^\\s,;]+").replace(value) { "${it.groupValues[1]}[REDACTED]" }
        value = Regex("(?i)(gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,}|AIza[0-9A-Za-z_-]{20,})").replace(value, "[REDACTED_CREDENTIAL]")
        value = Regex("(?i)(api[_-]?key|access[_-]?token|refresh[_-]?token|password|secret)(\\s*[:=]\\s*)[^\\s,;]+").replace(value) {
            "${it.groupValues[1]}${it.groupValues[2]}[REDACTED]"
        }
        value = Regex("(?i)([?&](?:token|key|password|access_token)=)[^&\\s]+").replace(value) { "${it.groupValues[1]}[REDACTED]" }
        value = Regex("/(?:data/user/0|data/data)/[^\\s)]+").replace(value, "[APP_PRIVATE_PATH]")
        value = Regex("/storage/emulated/\\d+/[^\\s)]+").replace(value, "[DEVICE_STORAGE_PATH]")
        return value.take(maxChars)
    }

    /** The last saved transcription error of each book, which isn't a crash and so isn't in last-crash.txt. */
    suspend fun transcriptionFailures(database: com.example.readalong.data.local.ReadAlongDatabase): String = runCatching {
        val failures = database.bookDao().metadataWithPrefix("preparation_failure:")
        val reports = failures.map { entry ->
            val bookId = entry.key.removePrefix("preparation_failure:")
            val title = database.bookDao().findBook(bookId)?.title ?: bookId.take(12)
            "$title\n${entry.value}"
        }
        if (reports.isEmpty()) "" else redact(reports.joinToString("\n\n", "\nTranscription errors:\n").take(8000))
    }.getOrDefault("")
}
