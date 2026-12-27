package com.example.readalong.data.generator

import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class HuggingFaceModelProgress(
    val fileName: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val completedFiles: Int,
    val totalFiles: Int,
)

data class HuggingFaceModelStatus(
    val installed: Boolean,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val fileCount: Int,
)

class HuggingFaceModelStore(private val root: File) {
    companion object {
        const val REPOSITORY = "ResembleAI/chatterbox-turbo-ONNX"
        const val REVISION = "d21799bd0354adb85e348b8a0442a8405110a2cf"
        const val MODEL_ID = "chatterbox-turbo-q4f16"
        private const val API = "https://huggingface.co/api/models/$REPOSITORY/tree/$REVISION"
        private const val RESOLVE = "https://huggingface.co/$REPOSITORY/resolve/$REVISION/"
        private val REQUIRED = listOf(
            "config.json", "generation_config.json", "preprocessor_config.json",
            "tokenizer.json", "tokenizer_config.json",
            "onnx/conditional_decoder_q4f16.onnx",
            "onnx/conditional_decoder_q4f16.onnx_data",
            "onnx/embed_tokens_q4f16.onnx",
            "onnx/embed_tokens_q4f16.onnx_data",
            "onnx/language_model_q4f16.onnx",
            "onnx/language_model_q4f16.onnx_data",
            "onnx/speech_encoder_q4f16.onnx",
            "onnx/speech_encoder_q4f16.onnx_data",
        )
    }

    private data class RemoteFile(val path: String, val size: Long, val sha256: String)

    init {
        check(root.exists() || root.mkdirs()) { "Could not create model storage." }
    }

    fun modelDirectory(): File = File(root, MODEL_ID)

    fun status(): HuggingFaceModelStatus {
        val dir = modelDirectory()
        val manifest = File(dir, ".readalong-model-installed")
        val valid = manifest.isFile && runCatching {
            val lines = manifest.readLines()
            lines.firstOrNull() == "$REPOSITORY@$REVISION" &&
                REQUIRED.all { path ->
                    val parts = lines.firstOrNull { it.startsWith("$path|") }?.split("|") ?: return@all false
                    val target = File(dir, path)
                    val marker = File(dir, ".${path.replace('/', '_')}.verified")
                    parts.size == 3 && target.isFile &&
                        target.length() == parts[1].toLongOrNull() &&
                        parts[2].matches(Regex("[a-f0-9]{64}")) &&
                        runCatching { marker.readText().trim() == "${parts[2]}:${target.length()}:${target.lastModified()}" }.getOrDefault(false)
                }
        }.getOrDefault(false)
        return HuggingFaceModelStatus(
            installed = valid,
            downloadedBytes = REQUIRED.sumOf { File(dir, it).takeIf(File::isFile)?.length() ?: 0L },
            totalBytes = REQUIRED.sumOf { File(dir, it).takeIf(File::isFile)?.length() ?: 0L },
            fileCount = REQUIRED.count { File(dir, it).isFile },
        )
    }

    suspend fun install(onProgress: (HuggingFaceModelProgress) -> Unit = {}) = withContext(Dispatchers.IO) {
        val dir = modelDirectory()
        check(dir.exists() || dir.mkdirs()) { "Could not create Chatterbox model folder." }
        val remote = loadManifest()
        val selected = REQUIRED.map { path ->
            remote.firstOrNull { it.path == path }
                ?: error("The Hugging Face model revision is missing required file: $path")
        }
        val total = selected.sumOf { it.size }
        require(total > 0L) { "Hugging Face returned an empty model manifest." }
        val free = StatFs(dir.absolutePath).availableBytes
        require(free >= total + 96L * 1024L * 1024L) {
            "Chatterbox Q4F16 needs about ${(total / 1_000_000_000.0).toInt() + 1} GB free, including temporary download space."
        }
        File(dir, ".readalong-model-installed").delete()
        var completed = 0
        var completedBytes = 0L
        selected.forEach { file ->
            currentCoroutineContext().ensureActive()
            val target = File(dir, file.path)
            target.parentFile?.let { check(it.exists() || it.mkdirs()) { "Could not create model subfolder." } }
            val marker = File(dir, ".${file.path.replace('/', '_')}.verified")
            if (target.isFile && target.length() == file.size &&
                runCatching { sha256(target) == file.sha256 }.getOrDefault(false)) {
                completed++
                completedBytes += file.size
                onProgress(HuggingFaceModelProgress(file.path.substringAfterLast('/'), completedBytes, total, completed, selected.size))
                return@forEach
            }
            val partial = File(target.parentFile, target.name + ".partial")
            var offset = partial.takeIf(File::isFile)?.length() ?: 0L
            val connection = (URL(RESOLVE + file.path.split("/").joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8") })
                .openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 30_000
                readTimeout = 120_000
                if (offset > 0L) setRequestProperty("Range", "bytes=$offset-")
            }
            try {
                val response = connection.responseCode
                if (offset > 0L && response != HttpURLConnection.HTTP_PARTIAL) {
                    partial.delete()
                    offset = 0L
                }
                require(connection.responseCode in 200..299) { "Hugging Face download failed for ${file.path}: HTTP ${connection.responseCode}" }
                val length = connection.getHeaderFieldLong("Content-Length", -1L)
                require(length < 0L || length + offset == file.size) { "Unexpected file size for ${file.path}." }
                connection.inputStream.use { input ->
                    FileOutputStream(partial, offset > 0L).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var current = offset
                        var lastUpdate = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            current += count
                            val now = System.currentTimeMillis()
                            if (now - lastUpdate >= 300L) {
                                lastUpdate = now
                                onProgress(HuggingFaceModelProgress(
                                    file.path.substringAfterLast('/'), completedBytes + current, total, completed, selected.size
                                ))
                            }
                        }
                        output.fd.sync()
                    }
                }
            } finally {
                connection.disconnect()
            }
            require(partial.length() == file.size) { "Downloaded ${file.path} is incomplete." }
            require(sha256(partial) == file.sha256) {
                partial.delete()
                "SHA-256 verification failed for ${file.path}; the incomplete file was discarded."
            }
            if (target.exists()) check(target.delete()) { "Could not replace existing model file." }
            check(partial.renameTo(target)) { "Could not install ${file.path}." }
            marker.writeText("${file.sha256}:${file.size}:${target.lastModified()}")
            completed++
            completedBytes += file.size
            onProgress(HuggingFaceModelProgress(file.path.substringAfterLast('/'), completedBytes, total, completed, selected.size))
        }
        val manifestText = buildString {
            appendLine("$REPOSITORY@$REVISION")
            selected.forEach { appendLine("${it.path}|${it.size}|${it.sha256}") }
        }
        val temporary = File(dir, ".readalong-model-installed.tmp")
        temporary.writeText(manifestText)
        val installed = File(dir, ".readalong-model-installed")
        if (installed.exists()) check(installed.delete())
        check(temporary.renameTo(installed)) { "Could not finish model installation." }
    }

    private fun loadManifest(): List<RemoteFile> {
        val files = mutableListOf<RemoteFile>()
        listOf("$API?recursive=false&expand=true", "$API/onnx?recursive=false&expand=true").forEach { endpoint ->
            val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "ReadAlong-Android")
            }
            try {
                require(connection.responseCode in 200..299) { "Could not read the Hugging Face model manifest (HTTP ${connection.responseCode})." }
                val array = JSONArray(connection.inputStream.bufferedReader().use { it.readText() })
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    val rawPath = item.optString("path")
                    val path = if (endpoint.contains("/onnx?") && !rawPath.startsWith("onnx/")) "onnx/$rawPath" else rawPath
                    if (path !in REQUIRED) continue
                    val size = item.optLong("size", -1L)
                    val lfs = item.optJSONObject("lfs")
                    val oid = lfs?.optString("oid").orEmpty().removePrefix("sha256:")
                    require(size > 0L && oid.matches(Regex("[a-fA-F0-9]{64}"))) {
                        "Hugging Face did not provide a verifiable SHA-256 and size for $path."
                    }
                    files += RemoteFile(path, size, oid.lowercase())
                }
            } finally {
                connection.disconnect()
            }
        }
        return files.distinctBy { it.path }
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
