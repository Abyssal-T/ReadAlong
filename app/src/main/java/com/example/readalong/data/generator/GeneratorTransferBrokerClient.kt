package com.example.readalong.data.generator

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Requests short-lived upload/download URLs from the configured transfer broker. */
class GeneratorTransferBrokerClient(
    private val vault: GeneratorTransferBrokerVault,
    private val expiresInSeconds: Long = 21_600L,
) {
    suspend fun createTarget(job: GeneratorJobEntity, encryptedPayload: ByteArray): GeneratorUploadTarget =
        withContext(Dispatchers.IO) {
            require(encryptedPayload.isNotEmpty() && encryptedPayload.size <= 3 * 1024 * 1024)
            val config = vault.read() ?: error("Configure the transfer broker endpoint and token first.")
            val connection = URL("${config.endpoint}/v1/payloads").openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 15_000
                connection.readTimeout = 20_000
                connection.doOutput = true
                connection.setRequestProperty("Authorization", "Bearer ${config.token}")
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Accept", "application/json")
                val body = JSONObject()
                    .put("project_id", job.projectId)
                    .put("job_id", job.id)
                    .put("operation", job.operation)
                    .put("sha256", GeneratorPayloadCipher.sha256(encryptedPayload))
                    .put("size_bytes", encryptedPayload.size)
                    .put("content_type", "application/octet-stream")
                    .put("expires_in_seconds", expiresInSeconds)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
                val status = connection.responseCode
                require(status in setOf(200, 201)) { "Transfer broker could not create a temporary upload (HTTP $status)." }
                val response = connection.inputStream.bufferedReader().use { it.readText() }
                require(response.length <= 32 * 1024) { "Transfer broker response is too large." }
                val json = JSONObject(response)
                val uploadUrl = json.getString("upload_url")
                val downloadUrl = json.getString("download_url")
                val expiresAt = json.getLong("expires_at_epoch_seconds")
                require(uploadUrl.startsWith("https://") && downloadUrl.startsWith("https://")) {
                    "Transfer broker must return HTTPS URLs."
                }
                require(expiresAt > System.currentTimeMillis() / 1000L) {
                    "Transfer broker returned an expired upload target."
                }
                GeneratorUploadTarget(uploadUrl, downloadUrl, expiresAt)
            } finally {
                connection.disconnect()
            }
        }
}
