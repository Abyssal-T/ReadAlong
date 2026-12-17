package com.example.readalong.data.generator

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

interface GeneratorPayloadStager {
    suspend fun stage(job: GeneratorJobEntity, encryptedPayload: ByteArray): StagedGeneratorPayload
    suspend fun cleanup(job: GeneratorJobEntity)
}

/**
 * Uses a short-lived Git branch as the encrypted job mailbox. The repository is public, so
 * only AES-GCM ciphertext is ever committed. The workflow deletes this branch after processing.
 * This avoids requiring a separate Cloudflare account or storage service.
 */
class GitHubPayloadStager(
    private val tokenVault: GitHubTokenVault,
    private val owner: String = "Abyssal-T",
    private val repository: String = "ReadAlong",
    private val baseRef: String = "feature/full-cast-audiobook-generator",
) : GeneratorPayloadStager {
    private val apiRoot = "https://api.github.com/repos/$owner/$repository"

    override suspend fun stage(
        job: GeneratorJobEntity,
        encryptedPayload: ByteArray,
    ): StagedGeneratorPayload = withContext(Dispatchers.IO) {
        require(encryptedPayload.isNotEmpty() && encryptedPayload.size <= MAX_PAYLOAD_BYTES) {
            "Encrypted job payload exceeds the GitHub mailbox limit."
        }
        val branch = branchFor(job.id)
        val existing = request(
            "GET",
            "/git/ref/heads/${URLEncoder.encode(branch, "UTF-8")}",
            null,
            expected = setOf(200, 404),
        )
        if (existing.isNotBlank()) {
            request(
                "DELETE",
                "/git/refs/heads/$branch",
                null,
                expected = setOf(204, 404),
            )
        }

        val base = request(
            "GET",
            "/git/ref/heads/${URLEncoder.encode(baseRef, "UTF-8")}",
            null,
            expected = setOf(200),
        )
        val baseSha = JSONObject(base).getJSONObject("object").getString("sha")
        request(
            "POST",
            "/git/refs",
            JSONObject().put("ref", "refs/heads/$branch").put("sha", baseSha).toString(),
            expected = setOf(201),
        )
        val contentPath = ".generator-payloads/payload.enc"
        val body = JSONObject()
            .put("message", "Stage encrypted audiobook job ${job.id}")
            .put("content", Base64.encodeToString(encryptedPayload, Base64.NO_WRAP))
            .put("branch", branch)
            .toString()
        request(
            "PUT",
            "/contents/$contentPath",
            body,
            expected = setOf(201),
        )
        StagedGeneratorPayload(
            downloadUrl = "https://raw.githubusercontent.com/$owner/$repository/$branch/$contentPath",
            sha256 = GeneratorPayloadCipher.sha256(encryptedPayload),
            byteCount = encryptedPayload.size,
            expiresAtEpochSeconds = System.currentTimeMillis() / 1000L + PAYLOAD_RETENTION_SECONDS,
        )
    }

    override suspend fun cleanup(job: GeneratorJobEntity) = withContext(Dispatchers.IO) {
        request(
            "DELETE",
            "/git/refs/heads/${branchFor(job.id)}",
            null,
            expected = setOf(204, 404),
        )
        Unit
    }

    private fun branchFor(jobId: String): String =
        "generator-payload-${GeneratorPayloadCipher.sha256(jobId.toByteArray(Charsets.UTF_8)).take(20)}"

    private suspend fun request(method: String, path: String, body: String?, expected: Set<Int>): String {
        val token = tokenVault.read() ?: error("Add a GitHub token with Contents: write and Actions: write permissions.")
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
                error("GitHub encrypted payload staging failed (HTTP $status). $detail")
            }
            return if (status == 204 || status == 404) "" else connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val MAX_PAYLOAD_BYTES = 3 * 1024 * 1024
        private const val PAYLOAD_RETENTION_SECONDS = 7L * 24L * 60L * 60L
    }
}
