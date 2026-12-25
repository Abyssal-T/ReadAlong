package com.example.readalong.data.generator

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

data class StoredVoiceAsset(val relativePath: String, val sha256: String, val byteCount: Int)

/** Durable app-private storage for synthetic reference WAVs and opaque Qwen CustomVoice ICL prompt files. */
class GeneratorVoiceAssetStore(context: Context) {
    private val root = File(context.filesDir, "audiobook-generator/voice-profiles")

    fun saveReferenceAudio(profileId: String, bytes: ByteArray, expectedSha256: String): StoredVoiceAsset =
        save(profileId, "reference", "wav", bytes, expectedSha256, MAX_REFERENCE_BYTES)

    fun saveReusablePrompt(profileId: String, bytes: ByteArray, expectedSha256: String): StoredVoiceAsset =
        save(profileId, "prompt", "pt", bytes, expectedSha256, MAX_PROMPT_BYTES)

    fun verify(relativePath: String, expectedSha256: String): Boolean {
        val file = resolve(relativePath)
        return file.isFile && sha256(file).equals(expectedSha256, ignoreCase = true)
    }

    fun resolve(relativePath: String): File {
        require(relativePath.isNotBlank() && !relativePath.contains("..")) { "Invalid voice asset path." }
        val rootPath = root.canonicalFile.toPath()
        val file = File(root, relativePath).canonicalFile
        require(file.toPath().startsWith(rootPath)) { "Voice asset path escapes app storage." }
        return file
    }

    private fun save(
        profileId: String,
        kind: String,
        extension: String,
        bytes: ByteArray,
        expectedSha256: String,
        maxBytes: Int,
    ): StoredVoiceAsset {
        require(profileId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) { "Invalid voice profile ID." }
        require(bytes.isNotEmpty() && bytes.size <= maxBytes) { "Voice asset exceeds its size limit." }
        val actual = sha256(bytes)
        require(actual.equals(expectedSha256, ignoreCase = true)) { "Voice asset checksum mismatch." }
        val directory = File(root, profileId)
        check(directory.exists() || directory.mkdirs()) { "Could not create voice profile storage." }
        val filename = "$kind-$actual.$extension"
        val destination = File(directory, filename)
        if (destination.exists()) {
            check(sha256(destination) == actual) { "Existing voice asset failed checksum verification." }
        } else {
            val temporary = File(directory, ".$filename.tmp")
            try {
                FileOutputStream(temporary).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
                check(temporary.renameTo(destination)) { "Could not atomically store voice asset." }
            } finally {
                if (temporary.exists()) temporary.delete()
            }
        }
        return StoredVoiceAsset("$profileId/$filename", actual, bytes.size)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    companion object {
        private const val MAX_REFERENCE_BYTES = 20 * 1024 * 1024
        private const val MAX_PROMPT_BYTES = 128 * 1024 * 1024
    }
}
