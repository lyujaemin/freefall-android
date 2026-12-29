package com.freefall.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freefall.android.FreefallController
import com.freefall.android.ui.theme.FreefallPalette

/**
 * Scrubbed Task History & Six Clocks Telemetry screen.
 * Typed text and API keys are never persisted or shown here.
 */
@Composable
fun HistoryScreen(controller: FreefallController) {
    val settings by controller.settings.collectAsState()
    val context = LocalContext.current
    var copiedTaskId by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Task History & Six Clocks", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    "Typed text and API keys are scrubbed before logging.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (settings.history.isNotEmpty()) {
                TextButton(onClick = { controller.prefs.clearHistory() }) { Text("Clear") }
            }
        }

        if (settings.history.isEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Text(
                    "No tasks yet. Run an instant command or ask Freefall something from the Command tab.",
                    modifier = Modifier.padding(18.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        settings.history.forEach { task ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(task.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        StatusPill(task.status.name)
                    }
                    Text(
                        "${task.mode} · ${task.providerSpec} · ${task.steps.size} step(s)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!task.summary.isNullOrBlank()) {
                        Text(task.summary, style = MaterialTheme.typography.bodySmall)
                    }

                    task.steps.forEach { step ->
                        val clock = step.clock?.let { "obs=${it.observationMs}ms inf=${it.inferenceMs}ms disp=${it.dispatchMs}ms" }
                        Text(
                            text = "• [${step.status}] ${step.commandSummary}" +
                                (step.reason?.let { " — $it" } ?: "") +
                                (clock?.let { "\n   $it" } ?: ""),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                        )
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        OutlinedButton(onClick = {
                            val logText = controller.exportScrubbedLog(task)
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Freefall Log", logText))
                            copiedTaskId = task.id
                        }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null)
                            Text(if (copiedTaskId == task.id) " Copied!" else " Copy Log")
                        }
                    }
                }
            }
        }
    }
}

/**
 * Per-App Notes (up to 10 apps, 5 notes each — sent ONLY when that app is active,
 * sanitized against prompt injection) & User Memory screen.
 */
@Composable
fun NotesScreen(controller: FreefallController) {
    val settings by controller.settings.collectAsState()
    var appName by remember { mutableStateOf("") }
    var packageName by remember { mutableStateOf("") }
    var noteText by remember { mutableStateOf("") }
    var memoryDraft by remember(settings.userMemory) { mutableStateOf(settings.userMemory) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Per-App Notes & Memory", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(
            "App notes are sent ONLY while that specific app is active (up to 10 apps, 5 notes each). Notes never disable safety confirmations.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Add a note for one app", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = appName,
                    onValueChange = { appName = it },
                    label = { Text("App name (e.g. Gmail, KakaoTalk)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = packageName,
                    onValueChange = { packageName = it },
                    label = { Text("Package name (optional, e.g. com.google.android.gm)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = noteText,
                    onValueChange = { noteText = it },
                    label = { Text("Instruction (e.g. \"Sign emails with 'Best, Sam'\")") },
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        if (appName.isNotBlank() && noteText.isNotBlank()) {
                            controller.prefs.addAppNote(
                                appName = appName.trim(),
                                packageName = packageName.trim().ifEmpty { appName.trim().lowercase() },
                                note = noteText.trim()
                            )
                            noteText = ""
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save note")
                }
            }
        }

        settings.appNotes.forEach { entry ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(14.dp)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${entry.appName} (${entry.packageName})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    entry.notes.forEachIndexed { idx, n ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("• $n", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            IconButton(onClick = { controller.prefs.removeAppNote(entry.packageName, idx) }) {
                                Icon(Icons.Default.Delete, contentDescription = "Remove note")
                            }
                        }
                    }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("User Memory", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text("Short preferences included in planner context.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = settings.memoryEnabled,
                        onCheckedChange = { enabled -> controller.prefs.update { it.copy(memoryEnabled = enabled) } }
                    )
                }
                OutlinedTextField(
                    value = memoryDraft,
                    onValueChange = { memoryDraft = it },
                    label = { Text("Saved preferences (max 2,000 chars)") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = { controller.prefs.update { it.copy(userMemory = memoryDraft.take(2000)) } },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save memory")
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
