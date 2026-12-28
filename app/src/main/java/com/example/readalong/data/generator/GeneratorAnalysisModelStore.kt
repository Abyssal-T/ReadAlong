package com.example.readalong.data.generator

import android.content.Context
import android.app.ActivityManager
import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

data class GeneratorAnalysisModelProgress(val downloadedBytes: Long, val totalBytes: Long?)

data class GeneratorAnalysisMemoryStatus(
    val ready: Boolean,
    val totalBytes: Long,
    val availableBytes: Long,
    val message: String,
)

data class GeneratorAnalysisModelStatus(
    val installed: Boolean,
    val verified: Boolean,
    val bytes: Long,
    val availableBytes: Long,
    val requiredFreeBytes: Long,
)

/**
 * Phone-local chapter-analysis model package. This store downloads and verifies weights;
 * the native llama.cpp execution backend is a separate capability gate.
 */
class GeneratorAnalysisModelStore(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "generator-analysis-models")
    private val model = File(root, MODEL_FILE)
    @Volatile private var verifiedLength = -1L
    @Volatile private var verifiedModified = -1L
    @Volatile private var verifiedValue = false

    fun memoryStatus(reserveBytes: Long = 0L): GeneratorAnalysisMemoryStatus {
        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (manager == null) {
            return GeneratorAnalysisMemoryStatus(false, 0L, 0L, "Android could not report available memory.")
        }
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val ready = info.totalMem >= MIN_TOTAL_MEMORY_BYTES &&
            info.availMem >= MIN_AVAILABLE_MEMORY_BYTES + reserveBytes.coerceAtLeast(0L) &&
            !info.lowMemory
        val message = when {
            info.totalMem < MIN_TOTAL_MEMORY_BYTES -> "Local inference requires a device with at least 4 GB of RAM."
            info.lowMemory || info.availMem < MIN_AVAILABLE_MEMORY_BYTES + reserveBytes.coerceAtLeast(0L) -> "Close other apps or lower the RAM reserve. Local inference needs 1.25 GB plus your selected reserve free."
            else -> "Memory headroom is sufficient for the small local model."
        }
        return GeneratorAnalysisMemoryStatus(ready, info.totalMem, info.availMem, message)
    }

    fun status(): GeneratorAnalysisModelStatus {
        val available = runCatching { StatFs(app.filesDir.absolutePath).availableBytes }.getOrDefault(0L)
        val valid = verifyCached()
        return GeneratorAnalysisModelStatus(
            installed = model.isFile,
            verified = valid,
            bytes = model.takeIf { it.isFile }?.length() ?: 0L,
            availableBytes = available,
            requiredFreeBytes = REQUIRED_FREE_BYTES,
        )
    }

    suspend fun download(onProgress: (GeneratorAnalysisModelProgress) -> Unit = {}): File =
        withContext(Dispatchers.IO) {
            val current = status()
            if (current.verified) return@withContext model
            check(root.exists() || root.mkdirs()) { "Could not create local analysis model storage." }
            // The existing destination is known-invalid (status() just failed its checksum).
            // Remove it before downloading so the phone does not need space for two full models.
            if (model.exists()) check(model.delete()) { "Could not remove the invalid local analysis model." }
            val partial = File(root, "$MODEL_FILE.partial")
            var connection: HttpURLConnection? = null
            try {
                var offset = partial.takeIf { it.isFile }?.length() ?: 0L
                if (offset > MAX_MODEL_BYTES) {
                    check(partial.delete()) { "Could not remove an oversized partial model download." }
                    offset = 0L
                }
                val requiredBytes = (MAX_MODEL_BYTES - offset).coerceAtLeast(0L) + 64L * 1024L * 1024L
                require(StatFs(app.filesDir.absolutePath).availableBytes >= requiredBytes) {
                    "Free at least ${requiredBytes / (1024L * 1024L)} MB on the phone to download or resume the local analysis model."
                }
                connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000
                    readTimeout = 120_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "ReadAlong-Android")
                    if (offset > 0L) setRequestProperty("Range", "bytes=$offset-")
                    connect()
                }
                var response = connection.responseCode
                if (response == 416) {
                    val completePartial = partial.isFile &&
                        partial.length() in MIN_MODEL_BYTES..MAX_MODEL_BYTES &&
                        runCatching { sha256(partial) == MODEL_SHA256 }.getOrDefault(false)
                    if (completePartial) {
                        if (model.exists()) check(model.delete()) { "Could not replace the old model file." }
                        check(partial.renameTo(model)) { "Could not publish the verified local analysis model." }
                        synchronized(this) {
                            verifiedLength = model.length()
                            verifiedModified = model.lastModified()
                            verifiedValue = true
                        }
                        return@withContext model
                    }
                    partial.delete()
                    error("The saved partial analysis model could not be resumed; start the download again.")
                }
                if (offset > 0L && response != HttpURLConnection.HTTP_PARTIAL) {
                    // Some mirrors ignore Range. A 200 response starts at byte zero, so never
                    // append it to an existing partial file.
                    check(partial.delete()) { "Could not reset the partial analysis model download." }
                    offset = 0L
                }
                require(response in 200..299) { "Model download failed with HTTP $response." }
                val responseLength = connection.getHeaderFieldLong("Content-Length", -1L)
                val total = if (responseLength >= 0L) responseLength + offset else null
                if (total != null) require(total in MIN_MODEL_BYTES..MAX_MODEL_BYTES) {
                    "The model host returned an unexpected file size."
                }
                connection.inputStream.use { input ->
                    FileOutputStream(partial, offset > 0L).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var downloaded = offset
                        var lastProgressAt = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            downloaded = Math.addExact(downloaded, count.toLong())
                            require(downloaded <= MAX_MODEL_BYTES) { "Model download exceeded the allowed size." }
                            output.write(buffer, 0, count)
                            val now = System.currentTimeMillis()
                            if (now - lastProgressAt >= 300L) {
                                lastProgressAt = now
                                onProgress(GeneratorAnalysisModelProgress(downloaded, total))
                            }
                        }
                        output.flush()
                        output.fd.sync()
                    }
                }
                val downloaded = partial.length()
                onProgress(GeneratorAnalysisModelProgress(downloaded, total))
                require(downloaded in MIN_MODEL_BYTES..MAX_MODEL_BYTES) {
                    "Downloaded model is incomplete. Its partial file has been kept so the download can resume."
                }
                val actualSha = sha256(partial)
                require(actualSha.equals(MODEL_SHA256, ignoreCase = true)) {
                    partial.delete()
                    "Local analysis model failed SHA-256 verification. The invalid partial file was discarded."
                }
                if (model.exists()) check(model.delete()) { "Could not replace the old model file." }
                check(partial.renameTo(model)) { "Could not publish the verified local analysis model." }
                synchronized(this) {
                    verifiedLength = model.length()
                    verifiedModified = model.lastModified()
                    verifiedValue = true
                }
                com.example.readalong.data.diagnostics.DebugLog.record(app, "model", "Qwen3 0.6B analysis model downloaded and SHA-256 verified; bytes=$downloaded")
                model
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // Keep the partial file: a later attempt resumes from its verified byte offset.
                com.example.readalong.data.diagnostics.DebugLog.record(app, "model-download-paused", "Local analysis model download was cancelled; partial bytes were preserved.")
                throw cancelled
            } catch (failure: Exception) {
                com.example.readalong.data.diagnostics.DebugLog.record(app, "model-error", "Local analysis model download failed; any resumable partial download is retained for retry. Integrity failures are discarded.", failure)
                throw failure
            } finally {
                connection?.disconnect()
            }
        }

    suspend fun delete(): Boolean = withContext(Dispatchers.IO) {
        if (!model.exists()) return@withContext true
        check(model.delete()) { "Could not delete the local analysis model." }
        synchronized(this) {
            verifiedLength = -1L
            verifiedModified = -1L
            verifiedValue = false
        }
        com.example.readalong.data.diagnostics.DebugLog.record(app, "model", "Deleted local Qwen3 analysis model")
        true
    }

    fun modelFile(): File {
        require(status().verified) { "Local analysis model is not installed and verified." }
        return model
    }

    @Synchronized
    private fun verifyCached(): Boolean {
        if (!model.isFile) {
            verifiedLength = -1L
            verifiedModified = -1L
            verifiedValue = false
            return false
        }
        val length = model.length()
        val modified = model.lastModified()
        if (length == verifiedLength && modified == verifiedModified) return verifiedValue
        verifiedValue = length in MIN_MODEL_BYTES..MAX_MODEL_BYTES &&
            runCatching { sha256(model) == MODEL_SHA256 }.getOrDefault(false)
        verifiedLength = length
        verifiedModified = modified
        return verifiedValue
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    companion object {
        const val MODEL_FILE = "qwen3-0.6b-q4_k_m.gguf"
        const val MODEL_URL = "https://huggingface.co/lm-kit/qwen-3-0.6b-instruct-gguf/resolve/main/Qwen3-0.6B-Q4_K_M.gguf"
        const val MODEL_SHA256 = "2b1a7ed56061ad1275847412f61e8e009ada37ef865dccc25747dcc76eea9811"
        const val MIN_MODEL_BYTES = 450L * 1024 * 1024
        const val MAX_MODEL_BYTES = 550L * 1024 * 1024
        const val REQUIRED_FREE_BYTES = MAX_MODEL_BYTES + 64L * 1024L * 1024L
        const val MIN_TOTAL_MEMORY_BYTES = 4L * 1024 * 1024 * 1024
        const val MIN_AVAILABLE_MEMORY_BYTES = 1280L * 1024 * 1024
    }
}
