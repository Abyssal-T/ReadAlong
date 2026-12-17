package com.example.readalong.data.generator

import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** AES-256-GCM envelope shared with tools/audiobook_generator/payload_crypto.py. */
object GeneratorPayloadCipher {
    private const val AAD = "readalong-audiobook-generator:v1"

    fun encrypt(plaintext: ByteArray, base64Key: String): ByteArray {
        require(plaintext.isNotEmpty() && plaintext.size <= 2 * 1024 * 1024) { "Job payload must be between 1 byte and 2 MiB." }
        val key = Base64.decode(base64Key, Base64.DEFAULT)
        require(key.size == 32) { "Payload key must be 32 bytes." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(plaintext)
        return JSONObject()
            .put("schema_version", 1)
            .put("encryption", "AES-256-GCM")
            .put("nonce", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("ciphertext", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
