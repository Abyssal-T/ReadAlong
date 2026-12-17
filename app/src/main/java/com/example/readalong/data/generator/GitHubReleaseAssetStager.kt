package com.example.readalong.data.generator

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

data class GeneratorReleaseAssetChunk(
    val name: String,
    val url: String,
    val sha256: String,
    val bytes: Long,
)

data class GeneratorReleaseAssetSet(
    val releaseId: Long,
    val tag: String,
    val chunks: List<GeneratorReleaseAssetChunk>,
    val totalBytes: Long,
)

/** Streams a large encrypted archive into temporary GitHub Release assets (2 GB per-asset limit). */
class GitHubReleaseAssetStager(
    private val tokenVault: GitHubTokenVault,
    private val owner: String = "Abyssal-T",
    private val repository: String = "ReadAlong",
    private val baseRef: String = "feature/full-cast-audiobook-generator",
) {
    private val apiRoot = "https://api.github.com/repos/$owner/$repository"

    suspend fun stage(
        jobId: String,
        encryptedArchive: File,
        onProgress: (uploadedChunks: Int, totalChunks: Int, uploadedBytes: Long) -> Unit = { _, _, _ -> },
    ): GeneratorReleaseAssetSet = withContext(Dispatchers.IO) {
        require(encryptedArchive.isFile && encryptedArchive.length() > 32L) { "Encrypted export archive is missing." }
        val token = tokenVault.read() ?: error("Add a GitHub token with Contents: write permission.")
        val tag = tagFor(jobId)
        var releaseCreated = false
        try {
            cleanupByTag(tag)
            val releaseBody = request(
                "POST",
                "/releases",
                JSONObject()
                    .put("tag_name", tag)
                    .put("name", "Temporary encrypted audiobook export")
                    .put("body", "Encrypted temporary input for ReadAlong job $jobId. Automatically deleted after processing.")
                    .put("draft", false)
                    .put("prerelease", true)
                    .put("target_commitish", baseRef)
                    .toString(),
                setOf(201),
            )
            releaseCreated = true
            val release = JSONObject(releaseBody)
            val releaseId = release.getLong("id")
            val uploadUrl = release.getString("upload_url").substringBefore("{")
            val totalBytes = encryptedArchive.length()
            val totalChunks = ((totalBytes + MAX_ASSET_BYTES - 1L) / MAX_ASSET_BYTES).toInt()
            val chunks = mutableListOf<GeneratorReleaseAssetChunk>()
            var offset = 0L
            repeat(totalChunks) { index ->
                val length = minOf(MAX_ASSET_BYTES, totalBytes - offset)
                val name = "archive-${index.toString().padStart(3, '0')}.enc"
                val digest = sha256Range(encryptedArchive, offset, length)
                val uploaded = uploadChunk(uploadUrl, encryptedArchive, offset, length, name, token) { sent ->
                    onProgress(index + 1, totalChunks, offset + sent)
                }
                chunks += GeneratorReleaseAssetChunk(name, uploaded, digest, length)
                offset += length
                onProgress(index + 1, totalChunks, offset)
            }
            GeneratorReleaseAssetSet(releaseId, tag, chunks, totalBytes)
        } catch (failure: Throwable) {
            if (releaseCreated) {
                withContext(NonCancellable) { runCatching { cleanupByTag(tag) } }
            }
            throw failure
        }
    }

    suspend fun cleanup(jobId: String) = withContext(Dispatchers.IO) {
        cleanupByTag(tagFor(jobId))
    }

    private suspend fun cleanupByTag(tag: String) {
        val existing = request(
            "GET",
            "/releases/tags/${URLEncoder.encode(tag, "UTF-8")}",
            null,
            setOf(200, 404),
        )
        if (existing.isNotBlank()) {
            val id = JSONObject(existing).getLong("id")
            request("DELETE", "/releases/$id", null, setOf(204, 404))
        }
        request(
            "DELETE",
            "/git/refs/tags/${URLEncoder.encode(tag, "UTF-8")}",
            null,
            setOf(204, 404),
        )
    }

    private fun uploadChunk(
        uploadUrl: String,
        file: File,
        offset: Long,
        length: Long,
        name: String,
        token: String,
        onBytesSent: (Long) -> Unit,
    ): String {
        val url = URL("$uploadUrl?name=${URLEncoder.encode(name, "UTF-8")}")
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 30_000
            connection.readTimeout = 60 * 60_000
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(length)
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("User-Agent", "ReadAlong-Audiobook-Generator")
            FileInputStream(file).use { input ->
                skipFully(input, offset)
                connection.outputStream.use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    var remaining = length
                    var sent = 0L
                    var lastReported = 0L
                    while (remaining > 0L) {
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (count < 0) error("Encrypted archive changed during release upload.")
                        output.write(buffer, 0, count)
                        remaining -= count
                        sent += count
                        if (sent - lastReported >= 16L * 1024L * 1024L) {
                            onBytesSent(sent)
                            lastReported = sent
                        }
                    }
                    onBytesSent(sent)
                }
            }
            val status = connection.responseCode
            if (status != 201) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }?.take(500).orEmpty()
                error("GitHub release asset upload failed (HTTP $status). $detail")
            }
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                .getString("browser_download_url")
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun request(method: String, path: String, body: String?, expected: Set<Int>): String {
        val token = tokenVault.read() ?: error("Add a GitHub token with Contents: write permission.")
        val connection = URL(apiRoot + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 45_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("User-Agent", "ReadAlong-Audiobook-Generator")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            if (status !in expected) {
                val detail = (if (status >= 400) connection.errorStream else connection.inputStream)
                    ?.bufferedReader()?.use { it.readText() }?.take(500).orEmpty()
                error("GitHub release API request failed (HTTP $status). $detail")
            }
            return if (status == 204 || status == 404) "" else connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256Range(file: File, offset: Long, length: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            skipFully(input, offset)
            val buffer = ByteArray(1024 * 1024)
            var remaining = length
            while (remaining > 0L) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) error("Encrypted archive ended while calculating its checksum.")
                digest.update(buffer, 0, count)
                remaining -= count
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun skipFully(input: FileInputStream, bytes: Long) {
        var remaining = bytes
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped <= 0L) {
                if (input.read() < 0) error("Could not seek to the encrypted archive chunk.")
                remaining--
            } else remaining -= skipped
        }
    }

    private fun tagFor(jobId: String): String =
        "readalong-export-" + GeneratorPayloadCipher.sha256(jobId.toByteArray(Charsets.UTF_8)).take(20)

    companion object {
        private const val MAX_ASSET_BYTES = 1_500_000_000L
    }
}
