package com.freefall.android.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.freefall.android.FreefallController
import com.freefall.android.android.FreefallAccessibilityService
import com.freefall.android.core.model.InputMode
import com.freefall.android.core.model.ModelCatalog
import com.freefall.android.core.model.ProviderType
import com.freefall.android.ui.theme.FreefallPalette

/**
 * 5-step Guided Onboarding faithfully modeled after Freefall v0.4.0:
 * 1. Welcome + "See it work first" zero-key dry run
 * 2. Pick Provider & Model + Encrypted KeyStore API key (or Demo / Ollama)
 * 3. Plain-language First-Run Privacy Disclosure & Consent Sheet
 * 4. Android Permissions (Accessibility, Overlay, Microphone, Notifications)
 * 5. Guided One-Time Drive Mode opt-in (defaulting to Background if skipped)
 */
@Composable
fun OnboardingFlow(
    controller: FreefallController,
    onComplete: () -> Unit
) {
    val settings by controller.settings.collectAsState()
    val axConnected by FreefallAccessibilityService.isConnected.collectAsState()
    val context = LocalContext.current

    var step by remember { mutableIntStateOf(1) }
    var apiKeyInput by remember(settings.provider) {
        mutableStateOf(controller.keyStore.getApiKey(settings.provider).orEmpty())
    }
    var customModelInput by remember(settings.provider, settings.activeModelId) {
        mutableStateOf(settings.activeModelId)
    }
    var dryDemoRan by remember { mutableStateOf(false) }
    var hasMic by remember { mutableStateOf(controller.voiceController.hasMicPermission()) }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasMic = granted
    }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Step progress bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (i in 1..5) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(
                                if (i <= step) FreefallPalette.Canopy
                                else MaterialTheme.colorScheme.surfaceVariant
                            )
                    )
                }
            }
            Text(
                text = "Step $step of 5",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            when (step) {
                1 -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(FreefallPalette.AltitudeBrush)
                            .padding(24.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = "Freefall for Android",
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Bold,
                                color = FreefallPalette.Stratos
                            )
                            Text(
                                text = "Talk, it taps. Voice & screen agent modeled on Freefall v0.4.0 — works with any AI model, checks every step, and always asks before sends, deletes, payments, or passwords.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = FreefallPalette.Stratos.copy(alpha = 0.85f)
                            )
                        }
                    }

                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("See it work first", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Runs \"scroll down\" as an offline dry run: no API key, no network, no permission needed. Nothing leaves your phone.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(
                                onClick = {
                                    dryDemoRan = true
                                    controller.runFirstDryDemo()
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(if (dryDemoRan) "Dry run executed! (scroll down planned)" else "Run offline dry run")
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { step = 2 },
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                    ) {
                        Text("Get started", fontWeight = FontWeight.SemiBold)
                    }
                }

                2 -> {
                    Text("Pick your AI model", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "GPT-6.1 Terra is the v0.4.0 default planner. Switch anytime to Claude, Gemini, DeepSeek, local Ollama, or try offline Demo without a key.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ProviderType.entries.chunked(2).forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowItems.forEach { p ->
                                    FilterChip(
                                        selected = settings.provider == p,
                                        onClick = {
                                            controller.prefs.selectProvider(p)
                                            apiKeyInput = controller.keyStore.getApiKey(p).orEmpty()
                                            customModelInput = controller.settings.value.activeModelId
                                        },
                                        label = { Text(p.displayName, maxLines = 1) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }

                    val presets = ModelCatalog.presetsFor(settings.provider)
                    if (presets.isNotEmpty()) {
                        Text("Recommended models", style = MaterialTheme.typography.labelLarge)
                        presets.take(4).forEach { preset ->
                            FilterChip(
                                selected = customModelInput == preset.modelId,
                                onClick = {
                                    customModelInput = preset.modelId
                                    controller.prefs.setModelForCurrentProvider(preset.modelId)
                                },
                                label = { Text("${preset.label} — ${preset.note}") },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    if (settings.provider != ProviderType.DEMO) {
                        OutlinedTextField(
                            value = customModelInput,
                            onValueChange = {
                                customModelInput = it
                                controller.prefs.setModelForCurrentProvider(it)
                            },
                            label = { Text("Model ID") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    if (settings.provider.requiresApiKey) {
                        OutlinedTextField(
                            value = apiKeyInput,
                            onValueChange = { apiKeyInput = it },
                            label = { Text("${settings.provider.displayName} API Key (encrypted in KeyStore)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { step = 1 }) { Text("Back") }
                        Button(
                            onClick = {
                                if (settings.provider.requiresApiKey && apiKeyInput.isNotBlank()) {
                                    controller.keyStore.saveApiKey(settings.provider, apiKeyInput)
                                }
                                controller.prefs.setModelForCurrentProvider(customModelInput)
                                step = 3
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                        ) {
                            Text("Continue")
                        }
                    }
                }

                3 -> {
                    Icon(
                        Icons.Default.Security,
                        contentDescription = null,
                        tint = FreefallPalette.Canopy,
                        modifier = Modifier.size(36.dp)
                    )
                    Text("What leaves your device", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            val recipient = settings.provider.companyName
                            Text(
                                text = "Active planner: ${settings.activeModelId} ($recipient)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = FreefallPalette.Canopy
                            )
                            Text(
                                text = if (settings.provider == ProviderType.DEMO) {
                                    "Offline Demo mode sends nothing over the network."
                                } else {
                                    "Freefall sends your full screen by default (with a live status indicator), plus the visible UI controls of the app you ask Freefall to use, and your voice when you use cloud STT or Live mode, to $recipient while running."
                                },
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                text = "• Private mode (opt-in in Settings > Privacy) limits capture & UI reading to ONE app only.\n" +
                                    "• Password fields are NEVER read, and password manager apps are blacked out before encoding.\n" +
                                    "• API keys are stored encrypted in Android KeyStore and scrubbed from all logs & history.\n" +
                                    "• Double-press Volume Down (or Esc) anytime to stop immediately.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { step = 2 }) { Text("Back") }
                        Button(
                            onClick = {
                                if (settings.provider != ProviderType.DEMO && settings.provider != ProviderType.OLLAMA) {
                                    controller.prefs.grantConsentForCompany(settings.provider.companyName)
                                }
                                step = 4
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                        ) {
                            Text("I understand & agree")
                        }
                    }
                }

                4 -> {
                    val hasOverlay = Settings.canDrawOverlays(context)
                    Text("Turn on permissions", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "Android requires these permissions so Freefall can see your screen, draw the floating companion, hear voice commands, and act safely.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    PermissionRow(
                        title = "Accessibility Service",
                        subtitle = "Reads UI controls (#N), captures screen frames (Android 11+), runs taps/swipes, and listens for Volume-Down x2 kill switch.",
                        granted = axConnected,
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    )
                    PermissionRow(
                        title = "Display over other apps",
                        subtitle = "Draws the floating Companion pill, Guide ink arrows/boxes, Answer card, and always-visible Confirmation pill.",
                        granted = hasOverlay,
                        onClick = {
                            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                            context.startActivity(intent)
                        }
                    )
                    PermissionRow(
                        title = "Microphone",
                        subtitle = "Push-to-talk and Live voice commands. Only open while you listen.",
                        granted = hasMic,
                        onClick = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        PermissionRow(
                            title = "Notifications",
                            subtitle = "Keeps the live sharing indicator and one-tap Stop button accessible in your shade.",
                            granted = false,
                            onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                        )
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { step = 3 }) { Text("Back") }
                        Button(
                            onClick = { step = 5 },
                            colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                        ) {
                            Text("Continue")
                        }
                    }
                }

                5 -> {
                    Icon(
                        Icons.Default.TouchApp,
                        contentDescription = null,
                        tint = FreefallPalette.Canopy,
                        modifier = Modifier.size(36.dp)
                    )
                    Text("Allow Drive mode?", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "Just like Freefall v0.4.0, Drive mode is the guided default once allowed: Freefall operates Android with real taps, swipes, and typing while showing a one-tap Stop pill on screen.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "If you prefer semantic Accessibility controls only (Background mode) or Dry-run/Guide, you can keep Background and turn Drive on anytime in Settings > Safety.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Button(
                        onClick = {
                            controller.prefs.allowDriveMode(enableNow = settings.provider != ProviderType.DEMO)
                            controller.prefs.update {
                                it.copy(
                                    onboardingCompleted = true,
                                    mode = if (it.provider == ProviderType.DEMO) InputMode.DRY_RUN else InputMode.DRIVE
                                )
                            }
                            onComplete()
                        },
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                    ) {
                        Text("Use Drive mode", fontWeight = FontWeight.SemiBold)
                    }

                    OutlinedButton(
                        onClick = {
                            controller.prefs.update {
                                it.copy(
                                    onboardingCompleted = true,
                                    driveOfferShown = true,
                                    driveModeAllowed = false,
                                    mode = if (it.provider == ProviderType.DEMO) InputMode.DRY_RUN else InputMode.BACKGROUND
                                )
                            }
                            onComplete()
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        Text("Start in Background / Dry-run instead")
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (granted) FreefallPalette.Landed else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                text = if (granted) "On" else "Enable",
                color = if (granted) FreefallPalette.Landed else FreefallPalette.Canopy,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
