package com.example.readalong.data.generator

import android.os.StatFs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class QwenDownloadProgress(
    val fileName: String,
    val downloadedBytes: Long,
    val totalBytes: Long?,
)

class QwenModelStore(private val root: File) {
    data class ModelFile(
        val name: String,
        val sha256: String,
        val minimumBytes: Long,
        val exactBytes: Long? = null,
    )

    val customVoiceTalker = ModelFile(
        name = "qwen-talker-0.6b-customvoice-Q4_K_M.gguf",
        sha256 = "b3a7e6613d80f8a703c06267fc1e94d48ce91932ab82ab6e31c50f4ca4868e1e",
        minimumBytes = 600_000_000L,
    )
    val voiceDesignTalker = ModelFile(
        name = "qwen-talker-1.7b-voicedesign-Q4_K_M.gguf",
        sha256 = "7605ed0cc5e72059f27468c27f70c070e05d1cc0c7b1c76bfb9cba717a59eee3",
        minimumBytes = 1_100_000_000L,
    )
    val tokenizer = ModelFile(
        name = "qwen-tokenizer-12hz-Q4_K_M.gguf",
        sha256 = "cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039",
        minimumBytes = 254_974_752L,
        exactBytes = 254_974_752L,
    )

    private val revision = "9c57e72bc889ca381fe5e463dd9e22e8201e01fa"
    private val baseUrl = "https://huggingface.co/CC-TM/Qwen3-TTS-GGUF/resolve/$revision"

    init {
        check(root.exists() || root.mkdirs()) { "Could not create Qwen model storage." }
    }

    fun isSpeechModelReady(): Boolean = isValid(customVoiceTalker) && isValid(tokenizer)
    fun isVoiceDesignReady(): Boolean = isValid(voiceDesignTalker) && isValid(tokenizer)

    suspend fun downloadSpeechModel(onProgress: (QwenDownloadProgress) -> Unit = {}) {
        download(listOf(customVoiceTalker, tokenizer), onProgress)
    }

    suspend fun downloadVoiceDesign(onProgress: (QwenDownloadProgress) -> Unit = {}) {
        download(listOf(voiceDesignTalker, tokenizer), onProgress)
    }

    fun modelDirectory(): File = root

    private suspend fun download(files: List<ModelFile>, onProgress: (QwenDownloadProgress) -> Unit) {
        withContext(Dispatchers.IO) {
            files.forEach { file ->
                currentCoroutineContext().ensureActive()
                if (isValid(file)) return@forEach
                val destination = File(root, file.name)
                val partial = File(root, "${file.name}.partial")
                if (destination.exists()) destination.delete()
                markerFor(file).delete()
                var offset = partial.takeIf { it.isFile }?.length() ?: 0L
                val requiredBytes = (file.minimumBytes - offset).coerceAtLeast(0L) + 64L * 1024L * 1024L
                require(StatFs(root.absolutePath).availableBytes >= requiredBytes) {
                    "Not enough free phone storage to download " + file.name + ". Free at least " + (requiredBytes / (1024L * 1024L)) + " MB."
                }
                val connection = (URL("$baseUrl/${file.name}").openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 30_000
                    readTimeout = 90_000
                    if (offset > 0L) setRequestProperty("Range", "bytes=$offset-")
                }
                try {
                    val response = connection.responseCode
                    if (response == 416) {
                        val completePartial = partial.isFile &&
                            partial.length() >= file.minimumBytes &&
                            (file.exactBytes == null || partial.length() == file.exactBytes) &&
                            runCatching { sha256(partial).equals(file.sha256, ignoreCase = true) }.getOrDefault(false)
                        if (completePartial) {
                            check(partial.renameTo(destination)) { "Could not finish installing model " + file.name + "." }
                            writeMarker(file, destination)
                            onProgress(QwenDownloadProgress(file.name, destination.length(), file.exactBytes ?: destination.length()))
                            return@forEach
                        }
                        partial.delete()
                        error("The saved partial download for " + file.name + " could not be resumed. Tap download again to restart it.")
                    }
                    if (offset > 0L && response != HttpURLConnection.HTTP_PARTIAL) {
                        partial.delete()
                        offset = 0L
                    }
                    if (response !in 200..299) error("Model download failed for ${file.name}: HTTP $response")
                    val responseLength = connection.getHeaderFieldLong("Content-Length", -1L)
                    if (responseLength > 0L) {
                        val requiredForResponse = responseLength + 64L * 1024L * 1024L
                        require(StatFs(root.absolutePath).availableBytes >= requiredForResponse) {
                            "Not enough free phone storage for the remaining ${file.name} download. Free at least " +
                                (requiredForResponse / (1024L * 1024L)) + " MB."
                        }
                    }
                    val total = if (responseLength >= 0L) responseLength + offset else file.exactBytes
                    connection.inputStream.use { input ->
                        FileOutputStream(partial, offset > 0L).use { output ->
                            val buffer = ByteArray(256 * 1024)
                            var downloaded = offset
                            var lastReport = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                downloaded += count
                                val now = System.currentTimeMillis()
                                if (now - lastReport >= 300L) {
                                    lastReport = now
                                    onProgress(QwenDownloadProgress(file.name, downloaded, total))
                                }
                            }
                            output.fd.sync()
                        }
                    }
                } finally {
                    connection.disconnect()
                }
                val actualSize = partial.length()
                require(actualSize >= file.minimumBytes) { "Downloaded model ${file.name} is incomplete ($actualSize bytes)." }
                file.exactBytes?.let { require(actualSize == it) { "Downloaded model ${file.name} has an unexpected size." } }
                val actualSha = sha256(partial)
                require(actualSha.equals(file.sha256, ignoreCase = true)) {
                    partial.delete()
                    "Downloaded model ${file.name} failed SHA-256 verification."
                }
                check(partial.renameTo(destination)) { "Could not atomically install model ${file.name}." }
                writeMarker(file, destination)
                onProgress(QwenDownloadProgress(file.name, actualSize, file.exactBytes ?: actualSize))
            }
        }
    }

    private fun isValid(file: ModelFile): Boolean {
        val target = File(root, file.name)
        if (!target.isFile || target.length() < file.minimumBytes) return false
        if (file.exactBytes != null && target.length() != file.exactBytes) return false
        val marker = markerFor(file)
        val markerValue = runCatching { marker.readText().trim() }.getOrNull()
        val expectedMarker = "${file.sha256}:${target.length()}:${target.lastModified()}"
        // A SHA-only marker is not sufficient: it would keep trusting a model whose bytes
        // were modified after installation. Metadata-bound markers avoid re-hashing multi-GB
        // models on every readiness check while detecting ordinary replacement/tampering.
        if (markerValue == expectedMarker) return true
        val valid = runCatching { sha256(target).equals(file.sha256, ignoreCase = true) }.getOrDefault(false)
        if (valid) runCatching { writeMarker(file, target) }
        return valid
    }

    private fun markerFor(file: ModelFile) = File(root, ".${file.name}.verified-sha256")

    private fun writeMarker(file: ModelFile, target: File) {
        val marker = markerFor(file)
        val temporary = File(root, marker.name + ".tmp")
        temporary.writeText("${file.sha256}:${target.length()}:${target.lastModified()}")
        if (marker.exists()) check(marker.delete()) { "Could not replace model verification marker." }
        check(temporary.renameTo(marker)) { "Could not commit model verification marker." }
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
}
