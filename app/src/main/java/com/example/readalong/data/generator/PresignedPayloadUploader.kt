package com.example.readalong.data.generator

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

data class StagedGeneratorPayload(
    val downloadUrl: String,
    val sha256: String,
    val byteCount: Int,
    val expiresAtEpochSeconds: Long,
)

/**
 * Uploads an already-encrypted payload to a broker-provided pre-signed PUT URL.
 * The broker must return a separate, short-lived HTTPS GET URL for the runner.
 */
fun interface GeneratorPayloadUploader {
    suspend fun upload(
        encryptedPayload: ByteArray,
        uploadUrl: String,
        downloadUrl: String,
        expiresAtEpochSeconds: Long,
    ): StagedGeneratorPayload
}

class PresignedPayloadUploader : GeneratorPayloadUploader {
    override suspend fun upload(
        encryptedPayload: ByteArray,
        uploadUrl: String,
        downloadUrl: String,
        expiresAtEpochSeconds: Long,
    ): StagedGeneratorPayload = withContext(Dispatchers.IO) {
        require(encryptedPayload.isNotEmpty() && encryptedPayload.size <= 3 * 1024 * 1024) {
            "Encrypted job payload exceeds the 3 MiB transfer limit."
        }
        require(uploadUrl.startsWith("https://") && downloadUrl.startsWith("https://")) {
            "Payload transfer URLs must use HTTPS."
        }
        require(expiresAtEpochSeconds > System.currentTimeMillis() / 1000L) {
            "Payload download URL has already expired."
        }
        val connection = URL(uploadUrl).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "PUT"
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(encryptedPayload.size)
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.outputStream.use { it.write(encryptedPayload) }
            val status = connection.responseCode
            require(status in setOf(200, 201, 204)) { "Temporary payload upload failed (HTTP $status)." }
        } finally {
            connection.disconnect()
        }
        StagedGeneratorPayload(
            downloadUrl = downloadUrl,
            sha256 = GeneratorPayloadCipher.sha256(encryptedPayload),
            byteCount = encryptedPayload.size,
            expiresAtEpochSeconds = expiresAtEpochSeconds,
        )
    }
}
