package com.example.readalong.data.generator

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Stores a GitHub fine-grained token as AES-GCM ciphertext. The AES key is non-exportable
 * in Android Keystore; only ciphertext is written to app-private preferences.
 */
class GitHubTokenVault(context: Context, namespace: String = "github") {
    init { require(namespace.matches(Regex("[a-z0-9-]{1,32}"))) }
    private val preferences = context.getSharedPreferences("generator_${namespace}_auth", Context.MODE_PRIVATE)
    private val alias = "readalong.generator.${namespace}-token.v1"
    private val lock = Any()

    suspend fun save(token: String) = withContext(Dispatchers.IO) {
        require(token.length in 20..512 && token.none { it.isWhitespace() }) { "GitHub token format is invalid" }
        synchronized(lock) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val ciphertext = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
            val stored = cipher.iv + ciphertext
            check(preferences.edit().putString(KEY_TOKEN, Base64.encodeToString(stored, Base64.NO_WRAP)).commit()) {
                "Could not save encrypted GitHub token"
            }
        }
    }

    suspend fun read(): String? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val encoded = preferences.getString(KEY_TOKEN, null) ?: return@synchronized null
            val stored = try { Base64.decode(encoded, Base64.NO_WRAP) } catch (_: IllegalArgumentException) {
                clearCorrupt()
                return@synchronized null
            }
            if (stored.size <= GCM_IV_BYTES) {
                clearCorrupt()
                return@synchronized null
            }
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, stored.copyOfRange(0, GCM_IV_BYTES)))
                String(cipher.doFinal(stored.copyOfRange(GCM_IV_BYTES, stored.size)), Charsets.UTF_8)
            } catch (_: Exception) {
                // Keystore keys can be invalidated by device security changes. Never return corrupt credentials.
                clearCorrupt()
                null
            }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            preferences.edit().remove(KEY_TOKEN).commit()
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        }
    }

    private fun clearCorrupt() {
        preferences.edit().remove(KEY_TOKEN).commit()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_TOKEN = "encrypted_token"
        private const val GCM_IV_BYTES = 12
    }
}
