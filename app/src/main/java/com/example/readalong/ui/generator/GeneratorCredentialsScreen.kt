package com.example.readalong.ui.generator

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.readalong.ReadAlongApplication
import kotlinx.coroutines.launch

@Composable
fun GeneratorCredentialsScreen(app: ReadAlongApplication, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var githubToken by remember { mutableStateOf("") }
    var payloadKey by remember { mutableStateOf("") }
    var tokenSaved by remember { mutableStateOf(false) }
    var keySaved by remember { mutableStateOf(false) }
    var revealToken by remember { mutableStateOf(false) }
    var revealKey by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        tokenSaved = app.generatorGitHubTokenVault.read() != null
        payloadKeySaved = app.generatorPayloadKeyVault.read() != null
    }

    fun copySecret(label: String, value: String) {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText(label, value))
        status = "$label copied to clipboard. Keep it private."
    }

    Scaffold { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onBack) { Text("Back") }
                Text("Keys & credentials", style = MaterialTheme.typography.headlineSmall)
            }
            Text(
                "Manage the credentials used by GitHub Actions and encrypted job transfer. Values are encrypted at rest with Android Keystore and are never included in project backups.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("GitHub fine-grained token", style = MaterialTheme.typography.titleMedium)
                    Text(if (tokenSaved) "Saved securely on this device." else "Not configured.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = githubToken,
                        onValueChange = { githubToken = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("GitHub token") },
                        singleLine = true,
                        visualTransformation = if (revealToken) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { revealToken = !revealToken }) { Text(if (revealToken) "Hide" else "Show") }
                        Button(enabled = githubToken.isNotBlank() && !busy, onClick = {
                            busy = true
                            scope.launch {
                                runCatching { app.generatorGitHubTokenVault.save(githubToken.trim()) }
                                    .onSuccess {
                                        tokenSaved = true
                                        githubToken = ""
                                        status = "GitHub token saved securely."
                                        com.example.readalong.data.generator.GeneratorJobSyncScheduler.enqueueNow(app)
                                    }
                                    .onFailure { status = it.message ?: "Could not save GitHub token." }
                                busy = false
                            }
                        }) { Text("Save securely") }
                        OutlinedButton(enabled = tokenSaved && !busy, onClick = {
                            busy = true
                            scope.launch {
                                val value = app.generatorGitHubTokenVault.read()
                                if (value == null) status = "No readable GitHub token is saved."
                                else {
                                    githubToken = value
                                    revealToken = true
                                    copySecret("ReadAlong GitHub token", value)
                                }
                                busy = false
                            }
                        }) { Text("View & copy") }
                    }
                    TextButton(enabled = tokenSaved && !busy, onClick = {
                        busy = true
                        scope.launch {
                            app.generatorGitHubTokenVault.clear()
                            tokenSaved = false
                            githubToken = ""
                            revealToken = false
                            status = "GitHub token cleared from this device."
                            busy = false
                        }
                    }) { Text("Clear token") }
                    TextButton(onClick = {
                        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://github.com/settings/personal-access-tokens/new")))
                    }) { Text("Create fine-grained token") }
                    Text("Grant this repository Actions: read/write and Contents: read/write. The token is used only for GitHub workflow operations.", style = MaterialTheme.typography.bodySmall)
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("AES-256 payload encryption key", style = MaterialTheme.typography.titleMedium)
                    Text(if (keySaved) "Saved securely on this device." else "Not configured.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = payloadKey,
                        onValueChange = { payloadKey = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Base64 AES-256 key") },
                        singleLine = true,
                        visualTransformation = if (revealKey) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { revealKey = !revealKey }) { Text(if (revealKey) "Hide" else "Show") }
                        Button(enabled = payloadKey.isNotBlank() && !busy, onClick = {
                            busy = true
                            scope.launch {
                                runCatching {
                                    val normalized = app.generatorPayloadKeyVault.normalizeBase64Key(payloadKey.trim())
                                    app.generatorPayloadKeyVault.save(normalized)
                                    normalized
                                }.onSuccess { normalized ->
                                    keySaved = true
                                    payloadKey = normalized
                                    revealKey = true
                                    status = "AES-256 key saved. Copy it into GitHub Actions secret GENERATOR_PAYLOAD_KEY_B64."
                                }.onFailure { status = it.message ?: "Could not save payload key." }
                                busy = false
                            }
                        }) { Text("Save key") }
                        Button(enabled = !busy, onClick = {
                            busy = true
                            scope.launch {
                                runCatching {
                                    app.generatorPayloadKeyVault.generateBase64Key().also { app.generatorPayloadKeyVault.save(it) }
                                }.onSuccess { value ->
                                    keySaved = true
                                    payloadKey = value
                                    revealKey = true
                                    copySecret("ReadAlong AES-256 payload key", value)
                                    status = "New AES-256 key saved and copied. Update GitHub Actions secret GENERATOR_PAYLOAD_KEY_B64 to the same value."
                                }.onFailure { status = it.message ?: "Could not generate payload key." }
                                busy = false
                            }
                        }) { Text("Generate") }
                        OutlinedButton(enabled = keySaved && !busy, onClick = {
                            busy = true
                            scope.launch {
                                val value = app.generatorPayloadKeyVault.read()
                                if (value == null) status = "No readable payload key is saved."
                                else { payloadKey = value; revealKey = true; copySecret("ReadAlong AES-256 payload key", value) }
                                busy = false
                            }
                        }) { Text("View & copy") }
                    }
                    TextButton(enabled = keySaved && !busy, onClick = {
                        busy = true
                        scope.launch {
                            app.generatorPayloadKeyVault.clear()
                            keySaved = false
                            payloadKey = ""
                            revealKey = false
                            status = "Payload key cleared from this device."
                            busy = false
                        }
                    }) { Text("Clear payload key") }
                    TextButton(onClick = {
                        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://github.com/Abyssal-T/ReadAlong/settings/secrets/actions")))
                    }) { Text("Open repository Actions secrets") }
                    Text("The same key must be saved as GENERATOR_PAYLOAD_KEY_B64 in this repository's Actions secrets. Keep a secure backup; replacing it can make previously encrypted transfers unreadable.", style = MaterialTheme.typography.bodySmall)
                }
            }
            OutlinedButton(enabled = tokenSaved && !busy, onClick = {
                busy = true
                scope.launch {
                    runCatching { app.generatorGitHubActions.recentRuns(5) }
                        .onSuccess { status = "GitHub connection verified. Found ${it.size} recent workflow run(s)." }
                        .onFailure { status = it.message ?: "GitHub connection test failed." }
                    busy = false
                }
            }) { Text(if (busy) "Checking…" else "Test GitHub connection") }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary) }
        }
    }
}
