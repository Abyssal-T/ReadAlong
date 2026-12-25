package com.example.readalong.data.generator

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

data class DiarizationModelStatus(val installed: Boolean, val segmentationBytes: Long, val embeddingBytes: Long, val requiredFreeBytes: Long)
data class DiarizationDownloadProgress(val model: String, val downloaded: Long, val total: Long?)

/** App-private model store. Downloads are bounded, temporary files are discarded on failure,
 * and the manifest is published only after both ONNX files have been written and hashed. */
class SpeakerDiarizationModelStore(context: Context) {
    private val root = File(context.applicationContext.filesDir, "speaker-diarization").apply { mkdirs() }
    private val segmentation = File(root, SEGMENTATION_FILE)
    private val embedding = File(root, EMBEDDING_FILE)
    private val manifest = File(root, "models.sha256")

    fun status(): DiarizationModelStatus {
        val hashes = runCatching { manifest.readLines().mapNotNull { it.trim().split(Regex("\\s+")).takeIf { p -> p.size == 2 }?.let { it[0] to it[1] } }.toMap() }.getOrDefault(emptyMap())
        val seg = segmentation.isFile && hashes[SEGMENTATION_FILE] == sha256(segmentation)
        val emb = embedding.isFile && hashes[EMBEDDING_FILE] == EMBEDDING_SHA256 &&
            sha256(embedding).equals(EMBEDDING_SHA256, ignoreCase = true)
        return DiarizationModelStatus(seg && emb, if (seg) segmentation.length() else 0L, if (emb) embedding.length() else 0L, REQUIRED_FREE_BYTES)
    }

    fun segmentationModel(): File { check(status().installed) { "Install the offline speaker models first." }; return segmentation }
    fun embeddingModel(): File { check(status().installed) { "Install the offline speaker models first." }; return embedding }

    suspend fun download(onProgress: (DiarizationDownloadProgress) -> Unit = {}) = withContext(Dispatchers.IO) {
        require(root.usableSpace >= REQUIRED_FREE_BYTES) { "Free at least 250 MB before installing speaker recognition models." }
        try {
            downloadSegmentation(onProgress)
            val temporary = File(root, "$EMBEDDING_FILE.partial")
            val embeddingHash = downloadFile(EMBEDDING_URL, temporary, "speaker embeddings", MAX_EMBEDDING_BYTES, onProgress)
            require(embeddingHash.equals(EMBEDDING_SHA256, ignoreCase = true)) {
                "Speaker embedding model failed its pinned SHA-256 verification."
            }
            check(temporary.renameTo(embedding)) { "Could not publish speaker embedding model." }
            manifest.writeText("$SEGMENTATION_FILE ${sha256(segmentation)}\n$EMBEDDING_FILE $embeddingHash\n")
            check(status().installed) { "Downloaded speaker models failed integrity verification." }
        } catch (failure: Exception) {
            File(root, "$EMBEDDING_FILE.partial").delete()
            throw failure
        }
    }

    private suspend fun downloadSegmentation(onProgress: (DiarizationDownloadProgress) -> Unit) {
        val archive = File(root, "segmentation.tar.bz2.partial")
        val temporary = File(root, "$SEGMENTATION_FILE.partial")
        downloadFile(SEGMENTATION_URL, archive, "speaker segmentation", MAX_ARCHIVE_BYTES, onProgress)
        try {
            TarArchiveInputStream(BZip2CompressorInputStream(archive.inputStream().buffered())).use { tar ->
                var found = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = tar.nextTarEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name.replace('\\', '/').substringAfterLast('/')
                    if (name != "model.int8.onnx" && name != "model.onnx") continue
                    require(entry.size in 1..MAX_SEGMENTATION_BYTES) { "Unexpected segmentation model size." }
                    FileOutputStream(temporary).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var copied = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = tar.read(buffer)
                            if (n < 0) break
                            copied += n
                            require(copied <= MAX_SEGMENTATION_BYTES) { "Segmentation model exceeded its size limit." }
                            output.write(buffer, 0, n)
                        }
                        output.fd.sync()
                    }
                    found = true
                    if (name == "model.int8.onnx") break
                }
                check(found && temporary.isFile && temporary.length() > 0) { "Archive did not contain a usable Pyannote ONNX model." }
            }
            if (segmentation.exists()) check(segmentation.delete()) { "Could not replace old segmentation model." }
            check(temporary.renameTo(segmentation)) { "Could not publish segmentation model." }
        } finally { archive.delete(); temporary.delete() }
    }

    private suspend fun downloadFile(url: String, destination: File, label: String, maximum: Long,
        onProgress: (DiarizationDownloadProgress) -> Unit): String {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000; readTimeout = 120_000; instanceFollowRedirects = true
                setRequestProperty("User-Agent", "ReadAlong-Android"); connect()
            }
            require(connection.responseCode == HttpURLConnection.HTTP_OK) { "$label download failed (HTTP ${connection.responseCode})." }
            val total = connection.contentLengthLong.takeIf { it > 0 }
            if (total != null) require(total <= maximum) { "$label download exceeded its size limit." }
            val digest = MessageDigest.getInstance("SHA-256")
            var bytes = 0L
            connection.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer); if (n < 0) break
                        bytes += n; require(bytes <= maximum) { "$label download exceeded its size limit." }
                        digest.update(buffer, 0, n); output.write(buffer, 0, n)
                        onProgress(DiarizationDownloadProgress(label, bytes, total))
                    }
                    output.fd.sync()
                }
            }
            require(bytes > 0) { "$label download was empty." }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        } catch (failure: Exception) { destination.delete(); throw failure }
        finally { connection?.disconnect() }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    companion object {
        const val SEGMENTATION_FILE = "pyannote-segmentation-int8.onnx"
        const val EMBEDDING_FILE = "3dspeaker-eres2net-en.onnx"
        const val SEGMENTATION_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2"
        const val EMBEDDING_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx"
        const val EMBEDDING_SHA256 = "c4947caf150b8502fdd75bbe4089b971ab1ec42e90ee3ba547faca2cde44d9ee"
        const val REQUIRED_FREE_BYTES = 250L * 1024 * 1024
        private const val MAX_ARCHIVE_BYTES = 100L * 1024 * 1024
        private const val MAX_SEGMENTATION_BYTES = 50L * 1024 * 1024
        private const val MAX_EMBEDDING_BYTES = 30L * 1024 * 1024
    }
}
