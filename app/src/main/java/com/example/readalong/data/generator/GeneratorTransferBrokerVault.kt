package com.example.readalong.data.generator

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI

data class GeneratorTransferBrokerConfig(
    val endpoint: String,
    val token: String,
)

/** Stores the broker endpoint locally and its bearer token encrypted with Android Keystore. */
class GeneratorTransferBrokerVault(context: Context) {
    private val preferences = context.getSharedPreferences("generator_transfer_broker_config", Context.MODE_PRIVATE)
    private val tokenVault = GitHubTokenVault(context, "transfer-broker")

    suspend fun save(endpoint: String, token: String) = withContext(Dispatchers.IO) {
        val normalized = endpoint.trim().trimEnd('/')
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: throw IllegalArgumentException("Transfer broker endpoint is invalid.")
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawQuery == null && uri.rawFragment == null) {
            "Transfer broker endpoint must be an HTTPS base URL without query parameters."
        }
        tokenVault.save(token)
        check(preferences.edit().putString(KEY_ENDPOINT, normalized).commit()) {
            "Could not save transfer broker endpoint."
        }
    }

    suspend fun read(): GeneratorTransferBrokerConfig? = withContext(Dispatchers.IO) {
        val endpoint = preferences.getString(KEY_ENDPOINT, null) ?: return@withContext null
        val token = tokenVault.read() ?: return@withContext null
        GeneratorTransferBrokerConfig(endpoint, token)
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        preferences.edit().remove(KEY_ENDPOINT).commit()
        tokenVault.clear()
    }

    companion object {
        private const val KEY_ENDPOINT = "endpoint"
    }
}
