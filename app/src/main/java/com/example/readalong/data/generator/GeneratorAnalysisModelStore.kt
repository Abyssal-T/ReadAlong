package com.example.readalong.data.generator

import android.content.Context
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

data class GeneratorAnalysisModelStatus(
    val installed: Boolean,
    val verified: Boolean,
    val bytes: Long,
    val availableBytes: Long,
    val requiredFreeBytes: Long,
)

/**
 * Optional local verifier model package. This store only downloads and verifies weights;
 * the native llama.cpp execution backend is a separate capability gate.
 */
class GeneratorAnalysisModelStore(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "generator-analysis-models")
    private val model = File(root, MODEL_FILE)
    @Volatile private var verifiedLength = -1L
    @Volatile private var verifiedModified = -1L
    @Volatile private var verifiedValue = false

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
            require(current.availableBytes >= REQUIRED_FREE_BYTES) {
                "Free at least 1.5 GB before downloading the local analysis model."
            }
            check(root.exists() || root.mkdirs()) { "Could not create local analysis model storage." }
            val partial = File(root, "$MODEL_FILE.partial")
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000
                    readTimeout = 120_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "ReadAlong-Android")
                    connect()
                }
                require(connection.responseCode == HttpURLConnection.HTTP_OK) {
                    "Model download failed with HTTP ${connection.responseCode}."
                }
                val total = connection.contentLengthLong.takeIf { it > 0 }
                if (total != null) require(total in MIN_MODEL_BYTES..MAX_MODEL_BYTES) {
                    "The model host returned an unexpected file size."
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                connection.inputStream.use { input ->
                    FileOutputStream(partial).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            downloaded += count
                            require(downloaded <= MAX_MODEL_BYTES) { "Model download exceeded the allowed size." }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            onProgress(GeneratorAnalysisModelProgress(downloaded, total))
                        }
                        output.flush()
                        output.fd.sync()
                    }
                }
                require(downloaded in MIN_MODEL_BYTES..MAX_MODEL_BYTES) { "Downloaded model is incomplete." }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                require(actualSha.equals(MODEL_SHA256, ignoreCase = true)) {
                    "Local analysis model failed SHA-256 verification. The partial file was discarded."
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
            } catch (failure: Exception) {
                partial.delete()
                com.example.readalong.data.diagnostics.DebugLog.record(app, "model-error", "Local analysis model download failed", failure)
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
        const val MODEL_URL = "https://huggingface.co/QuantFactory/Qwen3-0.6B-GGUF/resolve/4b9fb1416e9cb96d63913c70cfa93482a714a39d/Qwen3-0.6B.Q4_K_M.gguf"
        const val MODEL_SHA256 = "7af3fdf842f87b24672f8a7f1dd50404043f0bfb71093ff91c31d2b49df4631d"
        const val MIN_MODEL_BYTES = 450L * 1024 * 1024
        const val MAX_MODEL_BYTES = 550L * 1024 * 1024
        const val REQUIRED_FREE_BYTES = 1536L * 1024 * 1024
    }
}
