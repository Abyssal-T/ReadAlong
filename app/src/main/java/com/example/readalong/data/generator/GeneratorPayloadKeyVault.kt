package com.example.readalong.data.generator

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Keeps the shared AES-256 payload key encrypted at rest under a separate Android Keystore key. */
class GeneratorPayloadKeyVault(context: Context) {
    private val preferences = context.getSharedPreferences("generator_payload_key", Context.MODE_PRIVATE)
    private val alias = "readalong.generator.payload-key.v1"
    private val lock = Any()

    fun generateBase64Key(): String = Base64.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) }, Base64.NO_WRAP)

    fun normalizeBase64Key(base64Key: String): String {
        val decoded = try { Base64.decode(base64Key, Base64.DEFAULT) } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Payload key must be Base64-encoded.")
        }
        require(decoded.size == 32) { "Payload encryption key must decode to exactly 32 bytes (AES-256)." }
        return Base64.encodeToString(decoded, Base64.NO_WRAP)
    }

    suspend fun save(base64Key: String) = withContext(Dispatchers.IO) {
        val normalizedKey = normalizeBase64Key(base64Key)
        synchronized(lock) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val encrypted = cipher.doFinal(normalizedKey.toByteArray(Charsets.UTF_8))
            val stored = cipher.iv + encrypted
            check(preferences.edit().putString(KEY, Base64.encodeToString(stored, Base64.NO_WRAP)).commit()) {
                "Could not save the encrypted payload key."
            }
        }
    }

    suspend fun read(): String? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val encoded = preferences.getString(KEY, null) ?: return@synchronized null
            val stored = try { Base64.decode(encoded, Base64.NO_WRAP) } catch (_: IllegalArgumentException) {
                clearStored()
                return@synchronized null
            }
            if (stored.size <= IV_BYTES) {
                clearStored()
                return@synchronized null
            }
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, stored.copyOfRange(0, IV_BYTES)))
                val value = String(cipher.doFinal(stored.copyOfRange(IV_BYTES, stored.size)), Charsets.UTF_8)
                require(Base64.decode(value, Base64.DEFAULT).size == 32)
                value
            } catch (_: Exception) {
                clearStored()
                null
            }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            clearStored()
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        }
    }

    private fun clearStored() { preferences.edit().remove(KEY).commit() }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY = "encrypted_payload_key"
        private const val IV_BYTES = 12
    }
}
