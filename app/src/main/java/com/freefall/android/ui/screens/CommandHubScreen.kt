package com.freefall.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freefall.android.FreefallController
import com.freefall.android.android.FreefallAccessibilityService
import com.freefall.android.android.FreefallOverlayService
import com.freefall.android.core.model.BuddyState
import com.freefall.android.core.model.InputMode
import com.freefall.android.core.model.StepStatus
import com.freefall.android.core.model.TaskStatus
import com.freefall.android.ui.theme.FreefallPalette

@Composable
fun CommandHubScreen(
    controller: FreefallController,
    onOpenSettings: () -> Unit
) {
    val settings by controller.settings.collectAsState()
    val buddyState by controller.brainEngine.buddyState.collectAsState()
    val activeTask by controller.brainEngine.activeTask.collectAsState()
    val queuedTasks by controller.brainEngine.queuedTasks.collectAsState()
    val answerText by controller.brainEngine.answerText.collectAsState()
    val noticeBanner by controller.brainEngine.noticeBanner.collectAsState()
    val voiceState by controller.voiceController.state.collectAsState()
    val liveStatus by controller.liveClient.status.collectAsState()
    val overlayRunning by FreefallOverlayService.isRunning.collectAsState()
    val axConnected by FreefallAccessibilityService.isConnected.collectAsState()

    val context = LocalContext.current
    var commandInput by remember { mutableStateOf("") }
    var liveError by remember { mutableStateOf<String?>(null) }

    val isRunning = activeTask?.status == TaskStatus.RUNNING || liveStatus.active
    val problems = remember(settings, axConnected, overlayRunning, voiceState.error) {
        controller.computeReadinessProblems()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Live privacy & sharing status bar (v0.4.0 transparent disclosure)
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                isRunning -> FreefallPalette.Canopy
                                buddyState == BuddyState.ERROR -> FreefallPalette.Cutaway
                                buddyState == BuddyState.DONE -> FreefallPalette.Landed
                                else -> FreefallPalette.Sky
                            }
                        )
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = settings.sharingStatusLine(isActive = isRunning),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Kill switch: Volume Down x2 or Esc x2",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Overlay", style = MaterialTheme.typography.labelSmall)
                    Switch(
                        checked = overlayRunning,
                        onCheckedChange = { enable ->
                            if (enable) {
                                if (Settings.canDrawOverlays(context)) {
                                    FreefallOverlayService.start(context)
                                } else {
                                    val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                                    context.startActivity(i)
                                }
                            } else {
                                FreefallOverlayService.stop(context)
                            }
                        }
                    )
                }
            }
        }

        // Offline fallback or Live warning notice
        val banner = noticeBanner ?: liveError ?: voiceState.error
        if (!banner.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = FreefallPalette.Hold.copy(alpha = 0.16f)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = FreefallPalette.Hold)
                    Spacer(Modifier.width(8.dp))
                    Text(banner, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        controller.brainEngine.dismissNotice()
                        liveError = null
                    }) { Text("OK") }
                }
            }
        }

        // Readiness Doctor card when permissions or keys are missing
        if (problems.isNotEmpty()) {
            val first = problems.first()
            Card(
                colors = CardDefaults.cardColors(containerColor = FreefallPalette.Cutaway.copy(alpha = 0.12f)),
                shape = RoundedCornerShape(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(first.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = FreefallPalette.Cutaway)
                        Text(first.detail, style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(onClick = {
                        when (first.id) {
                            "accessibility" -> context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            "overlay" -> context.startActivity(
                                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                            )
                            else -> onOpenSettings()
                        }
                    }) {
                        Text(first.actionLabel)
                    }
                }
            }
        }

        // 4-Mode Selector (Dry-run, Background, Drive, Guide)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                InputMode.entries.forEach { mode ->
                    val enabled = mode != InputMode.DRIVE || settings.driveModeAllowed
                    FilterChip(
                        selected = settings.mode == mode,
                        onClick = {
                            if (enabled) controller.prefs.setMode(mode)
                            else onOpenSettings()
                        },
                        label = {
                            Text(if (mode == InputMode.DRIVE && !settings.driveModeAllowed) "Drive (Off)" else mode.label)
                        }
                    )
                }
            }
            Text(
                text = settings.mode.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Command input box + Mic + Live + Stop
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = commandInput,
                    onValueChange = { commandInput = it },
                    label = { Text("Ask Freefall (multi-line task lists supported)") },
                    placeholder = { Text("e.g. \"open YouTube\", \"스크롤 내려\", or a multi-step task...") },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )

                if (voiceState.isListening && voiceState.partialTranscript.isNotBlank()) {
                    Text(
                        text = "Hearing: \"${voiceState.partialTranscript}\"",
                        style = MaterialTheme.typography.bodySmall,
                        color = FreefallPalette.Canopy
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            val t = commandInput.trim()
                            if (t.isNotEmpty()) {
                                commandInput = ""
                                controller.submitRequest(t)
                            }
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isRunning) "Queue" else "Run")
                    }

                    OutlinedButton(
                        onClick = { controller.togglePushToTalk() }
                    ) {
                        Icon(
                            if (voiceState.isListening) Icons.Default.MicOff else Icons.Default.Mic,
                            contentDescription = "Push to talk",
                            tint = if (voiceState.isListening) FreefallPalette.Cutaway else FreefallPalette.Canopy
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(if (voiceState.isListening) "Done" else "Talk")
                    }

                    OutlinedButton(
                        onClick = {
                            liveError = controller.toggleLiveMode()
                        }
                    ) {
                        Icon(
                            Icons.Default.GraphicEq,
                            contentDescription = "Live mode",
                            tint = if (liveStatus.active) FreefallPalette.Landed else MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(if (liveStatus.active) "Live On" else "Live")
                    }
                }

                if (isRunning) {
                    Button(
                        onClick = { controller.stopAll("Stopped by user") },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Cutaway)
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Stop immediately", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Instant command quick chips (zero model call!)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Instant commands (0 ms, no model key)", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("scroll down", "스크롤 올려", "open Settings", "open naver.com", "back", "home").forEach { cmd ->
                    AssistChip(
                        onClick = { controller.submitRequest(cmd) },
                        label = { Text(cmd) }
                    )
                }
            }
        }

        // Written Answer Card (v0.4.0 on-screen answer card)
        if (!answerText.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Freefall Answer", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = FreefallPalette.Canopy, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Freefall Answer", answerText))
                        }) { Text("Copy") }
                        TextButton(onClick = { controller.brainEngine.clearAnswerCard() }) { Text("Dismiss") }
                    }
                    Text(answerText!!, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        // Active Task & Queued Tasks Progress
        activeTask?.let { task ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = task.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        StatusPill(task.status.name)
                    }
                    if (!task.summary.isNullOrBlank()) {
                        Text(task.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (queuedTasks.isNotEmpty()) {
                        Text(
                            text = "${queuedTasks.size} follow-up task(s) queued",
                            style = MaterialTheme.typography.labelSmall,
                            color = FreefallPalette.Sky
                        )
                    }
                    task.steps.takeLast(8).forEach { step ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            val dotColor = when (step.status) {
                                StepStatus.SUCCEEDED, StepStatus.DRY_RUN -> FreefallPalette.Landed
                                StepStatus.DENIED, StepStatus.REFUSED, StepStatus.FAILED -> FreefallPalette.Cutaway
                                else -> FreefallPalette.Hold
                            }
                            Box(
                                modifier = Modifier
                                    .padding(top = 5.dp)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(dotColor)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(step.commandSummary, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                if (!step.reason.isNullOrBlank()) {
                                    Text(step.reason, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun StatusPill(label: String) {
    val color = when (label.uppercase()) {
        "DONE" -> FreefallPalette.Landed
        "RUNNING" -> FreefallPalette.Canopy
        "WAITING_USER", "QUEUED" -> FreefallPalette.Hold
        else -> FreefallPalette.Cutaway
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = color, fontWeight = FontWeight.Bold)
    }
}
