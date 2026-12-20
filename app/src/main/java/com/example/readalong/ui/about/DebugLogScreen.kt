package com.example.readalong.ui.about

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.dp
import com.example.readalong.ReadAlongApplication
import com.example.readalong.data.diagnostics.DebugLog
import com.example.readalong.domain.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DebugLogScreen(app: ReadAlongApplication, onBack: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var logText by remember { mutableStateOf("Loading debug log…") }
    var showClear by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(logText) }
                        ?: error("Unable to open the selected file.")
                }
            }
            status = result.fold({ "Debug log exported." }, { "Export failed: ${it.message ?: "unknown error"}" })
        }
    }
    fun refresh() {
        scope.launch {
            logText = withContext(Dispatchers.IO) {
                val journal = DebugLog.readAll(app)
                val transcription = com.example.readalong.data.diagnostics.CrashDiagnostics.transcriptionFailures(app.database)
                if (transcription.isBlank()) journal else "$journal\\n$transcription"
            }
        }
    }
    LaunchedEffect(Unit) {
        DebugLog.record(app, "settings", "Debug log screen opened")
        refresh()
    }
    Scaffold { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onBack) { Text(tr("Back to settings")) }
                Text(tr("Debug log"), style = MaterialTheme.typography.headlineSmall)
            }
            Text(
                tr("Operational events and errors are stored locally. Credentials are redacted; book text, prompts, and audio are not intentionally logged."),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    scope.launch {
                        clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(android.content.ClipData.newPlainText("ReadAlong debug log", logText)))
                        status = "Debug log copied."
                    }
                }) { Text(tr("Copy all")) }
                OutlinedButton(onClick = { export.launch("readalong-debug-log.txt") }) { Text(tr("Download .txt")) }
            }
            OutlinedTextField(
                value = logText,
                onValueChange = {},
                readOnly = true,
                modifier = Modifier.fillMaxWidth().heightIn(min = 320.dp),
                label = { Text(tr("Log contents")) },
                maxLines = 24,
                supportingText = { Text(tr("${logText.length} characters · newest events at the bottom")) }
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { refresh(); status = "Log refreshed." }) { Text(tr("Refresh")) }
                OutlinedButton(onClick = { showClear = true }) { Text(tr("Clear log")) }
            }
            if (status.isNotBlank()) Text(tr(status), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (showClear) AlertDialog(
        onDismissRequest = { showClear = false },
        title = { Text(tr("Clear debug log?")) },
        text = { Text(tr("This deletes the saved diagnostic history on this device. It cannot be undone.")) },
        confirmButton = { TextButton(onClick = { DebugLog.clear(app); showClear = false; refresh() }) { Text(tr("Clear")) } },
        dismissButton = { TextButton(onClick = { showClear = false }) { Text(tr("Cancel")) } }
    )
}
