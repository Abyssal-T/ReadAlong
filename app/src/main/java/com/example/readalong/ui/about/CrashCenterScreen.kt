package com.example.readalong.ui.about

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.unit.dp
import com.example.readalong.ReadAlongApplication
import com.example.readalong.data.diagnostics.CrashDiagnostics

@Composable
internal fun CrashCenterScreen(app: ReadAlongApplication, onBack: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val clipboard = LocalClipboard.current
    var report by remember { mutableStateOf("") }
    var copied by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    fun refresh() { report = CrashDiagnostics.readAll(context) }
    LaunchedEffect(Unit) { refresh() }
    Scaffold { insets ->
        Column(Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Text("‹", style = MaterialTheme.typography.headlineMedium) }
                Text("Crash Center", style = MaterialTheme.typography.headlineMedium)
            }
            val hasReport = CrashDiagnostics.hasIncident(context)
            Surface(color = if (hasReport) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.large) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(if (hasReport) "A saved incident needs attention" else "No saved crash reports", style = MaterialTheme.typography.titleMedium)
                    Text(if (hasReport) "Failure details were saved across app restarts. Review the likely cause and copy the report."
                        else "Fatal crashes are saved before Android closes the process. Recoverable background failures are saved here too.", style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (hasReport) {
                Text("Likely cause", style = MaterialTheme.typography.titleMedium)
                Text(CrashDiagnostics.likelyCause(report), style = MaterialTheme.typography.bodyMedium)
                Text("Incident details", style = MaterialTheme.typography.titleMedium)
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium) {
                    Text(report, Modifier.fillMaxWidth().padding(12.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    clipboard.setClipEntry(ClipEntry(android.content.ClipData.newPlainText("ReadAlong crash report", report)))
                    copied = true
                }, enabled = report.isNotBlank()) { Text(if (copied) "Copied" else "Copy full report") }
                OutlinedButton(onClick = { refresh(); copied = false }) { Text("Refresh") }
            }
            if (hasReport) TextButton(onClick = { confirmClear = true }) { Text("Clear saved reports") }
            Text("Reports include app/build version, device and Android version, exception type, stack locations and recent events. Private book text, audio, model prompts and credentials are excluded or redacted.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false }, title = { Text("Clear saved crash reports?") },
        text = { Text("This removes saved fatal-crash and background-error reports. The normal event journal remains available.") },
        confirmButton = { TextButton(onClick = { CrashDiagnostics.clear(context); confirmClear = false; refresh() }) { Text("Clear reports") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } })
}
