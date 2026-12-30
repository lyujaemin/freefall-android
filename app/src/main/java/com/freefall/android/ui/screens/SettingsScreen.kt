package com.freefall.android.ui.screens

import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.freefall.android.FreefallController
import com.freefall.android.core.model.CaptureMode
import com.freefall.android.core.model.DeciderBackend
import com.freefall.android.core.model.FlightSpeed
import com.freefall.android.core.model.LiveProviderType
import com.freefall.android.core.model.ModelCatalog
import com.freefall.android.core.model.ProviderType
import com.freefall.android.core.model.SttBackend
import com.freefall.android.core.model.ThinkingLevel
import com.freefall.android.ui.theme.FreefallPalette

@Composable
fun SettingsScreen(controller: FreefallController) {
    val settings by controller.settings.collectAsState()
    val pingStatus by controller.pingStatus.collectAsState()
    val remoteState by controller.remoteBrainClient.state.collectAsState()

    var apiKeyDraft by remember(settings.provider) {
        mutableStateOf(controller.keyStore.getApiKey(settings.provider).orEmpty())
    }
    var modelDraft by remember(settings.provider, settings.activeModelId) {
        mutableStateOf(settings.activeModelId)
    }
    var baseUrlDraft by remember(settings.customBaseUrl) { mutableStateOf(settings.customBaseUrl) }
    var privatePkgDraft by remember(settings.privateAppPackage) { mutableStateOf(settings.privateAppPackage.orEmpty()) }
    var privateNameDraft by remember(settings.privateAppName) { mutableStateOf(settings.privateAppName.orEmpty()) }
    var whisperUrlDraft by remember(settings.whisperLocalUrl) { mutableStateOf(settings.whisperLocalUrl) }
    var remoteUrlDraft by remember(settings.brainConnection.remoteWsUrl) { mutableStateOf(settings.brainConnection.remoteWsUrl) }
    var remoteTokenDraft by remember { mutableStateOf(controller.keyStore.getRemoteBrainToken().orEmpty()) }
    var remoteMsg by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

        // 1. Models & Keys
        SectionCard("Models & API Keys") {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ProviderType.entries.forEach { p ->
                    FilterChip(
                        selected = settings.provider == p,
                        onClick = {
                            controller.prefs.selectProvider(p)
                            apiKeyDraft = controller.keyStore.getApiKey(p).orEmpty()
                            modelDraft = controller.settings.value.activeModelId
                        },
                        label = { Text(p.displayName) }
                    )
                }
            }

            val presets = ModelCatalog.presetsFor(settings.provider)
            if (presets.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    presets.forEach { preset ->
                        FilterChip(
                            selected = modelDraft == preset.modelId,
                            onClick = {
                                modelDraft = preset.modelId
                                controller.prefs.setModelForCurrentProvider(preset.modelId)
                            },
                            label = { Text(preset.label) }
                        )
                    }
                }
            }

            if (settings.provider != ProviderType.DEMO) {
                OutlinedTextField(
                    value = modelDraft,
                    onValueChange = {
                        modelDraft = it
                        controller.prefs.setModelForCurrentProvider(it)
                    },
                    label = { Text("Model ID (remembered per provider)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (settings.provider == ProviderType.OLLAMA) {
                OutlinedTextField(
                    value = baseUrlDraft,
                    onValueChange = {
                        baseUrlDraft = it
                        controller.prefs.update { s -> s.copy(customBaseUrl = it) }
                    },
                    label = { Text("Ollama / OpenAI-compatible Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (settings.provider.requiresApiKey || settings.provider == ProviderType.OLLAMA) {
                OutlinedTextField(
                    value = apiKeyDraft,
                    onValueChange = { apiKeyDraft = it },
                    label = { Text("${settings.provider.displayName} API Key (Android KeyStore)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { controller.keyStore.saveApiKey(settings.provider, apiKeyDraft) },
                        colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                    ) { Text("Save Key") }
                    OutlinedButton(onClick = { controller.pingActiveProvider() }) {
                        Text("Doctor Ping")
                    }
                }
            } else {
                OutlinedButton(onClick = { controller.pingActiveProvider() }) {
                    Text("Doctor Ping")
                }
            }

            if (!pingStatus.isNullOrBlank()) {
                Text(pingStatus!!, style = MaterialTheme.typography.bodySmall, color = FreefallPalette.Sky)
            }

            if (settings.provider == ProviderType.GEMINI || settings.provider == ProviderType.OPENROUTER) {
                Text("Thinking / Reasoning level (Gemini Helium, Neon, Carbon)", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ThinkingLevel.entries.forEach { level ->
                        FilterChip(
                            selected = settings.thinkingLevel == level,
                            onClick = { controller.prefs.update { it.copy(thinkingLevel = level) } },
                            label = { Text(level.label) }
                        )
                    }
                }
            }

            Text("Decision model (safety check)", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DeciderBackend.entries.forEach { d ->
                    FilterChip(
                        selected = settings.deciderBackend == d,
                        onClick = { controller.prefs.update { it.copy(deciderBackend = d) } },
                        label = { Text(d.label) }
                    )
                }
            }
        }

        // 2. Safety
        SectionCard("Safety") {
            ToggleRow(
                title = "Allow Drive mode",
                subtitle = "Real taps, swipes, and typing with a one-tap Stop pill.",
                checked = settings.driveModeAllowed,
                onCheckedChange = { allowed ->
                    controller.prefs.update {
                        it.copy(
                            driveModeAllowed = allowed,
                            mode = if (!allowed && it.mode.wireValue == "drive") com.freefall.android.core.model.InputMode.BACKGROUND else it.mode
                        )
                    }
                }
            )
            ToggleRow(
                title = "Confirm irreversible actions",
                subtitle = "Ask before sending, deleting, or sharing personal data. Logins, payments, signatures, and saved-key leaks ALWAYS ask even if turned off.",
                checked = settings.confirmationsEnabled,
                onCheckedChange = { v -> controller.prefs.update { it.copy(confirmationsEnabled = v) } }
            )
            ToggleRow(
                title = "Per-step readback check (v0.4.0)",
                subtitle = "Re-reads the screen & UI tree right after each step to catch missed taps, doubled text, and premature 'done' claims.",
                checked = settings.perStepVerifyEnabled,
                onCheckedChange = { v -> controller.prefs.update { it.copy(perStepVerifyEnabled = v) } }
            )
        }

        // 3. Privacy
        SectionCard("Privacy") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = settings.captureMode == CaptureMode.WHOLE_SCREEN,
                    onClick = { controller.prefs.update { it.copy(captureMode = CaptureMode.WHOLE_SCREEN) } },
                    label = { Text("Whole screen (default)") }
                )
                FilterChip(
                    selected = settings.captureMode == CaptureMode.PRIVATE_APP,
                    onClick = { controller.prefs.update { it.copy(captureMode = CaptureMode.PRIVATE_APP) } },
                    label = { Text("Private mode (1 app)") }
                )
            }
            if (settings.captureMode == CaptureMode.PRIVATE_APP) {
                OutlinedTextField(
                    value = privateNameDraft,
                    onValueChange = { privateNameDraft = it },
                    label = { Text("Private app display name (e.g. Chrome)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = privatePkgDraft,
                    onValueChange = { privatePkgDraft = it },
                    label = { Text("Private app package ID (e.g. com.android.chrome)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(onClick = {
                    controller.prefs.update {
                        it.copy(
                            privateAppName = privateNameDraft.trim().ifBlank { null },
                            privateAppPackage = privatePkgDraft.trim().ifBlank { null }
                        )
                    }
                }) { Text("Save Private App") }
            }
            ToggleRow(
                title = "Hide password managers",
                subtitle = "Blacks out 1Password, Bitwarden, KeePass, Samsung Pass, and OTP apps in frames and hides their element tables.",
                checked = settings.hidePasswordManagers,
                onCheckedChange = { v -> controller.prefs.update { it.copy(hidePasswordManagers = v) } }
            )
            Text(
                "Consented providers: ${settings.consentedCompanies.ifEmpty { setOf("None yet") }.joinToString(", ")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(onClick = { controller.prefs.revokeAllConsents() }) {
                Text("Reset privacy consents")
            }
        }

        // 4. Voice & Live
        SectionCard("Voice & Live Mode") {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SttBackend.entries.forEach { stt ->
                    FilterChip(
                        selected = settings.sttBackend == stt,
                        onClick = { controller.prefs.update { it.copy(sttBackend = stt) } },
                        label = { Text(stt.label) }
                    )
                }
            }
            if (settings.sttBackend == SttBackend.WHISPER_LOCAL) {
                OutlinedTextField(
                    value = whisperUrlDraft,
                    onValueChange = {
                        whisperUrlDraft = it
                        controller.prefs.update { s -> s.copy(whisperLocalUrl = it) }
                    },
                    label = { Text("Local Whisper URL (127.0.0.1 only)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Text("Speech & planner language (ISO 639-1)", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("auto", "ko", "en", "ja", "zh", "es", "fr", "de").forEach { code ->
                    FilterChip(
                        selected = settings.sttLanguage == code,
                        onClick = { controller.prefs.update { it.copy(sttLanguage = code) } },
                        label = { Text(code) }
                    )
                }
            }
            ToggleRow(
                title = "Speak replies (off by default)",
                subtitle = "Speaks Freefall replies aloud via on-device Android TTS. Stop or Volume Down x2 silences it immediately.",
                checked = settings.speakRepliesEnabled,
                onCheckedChange = { v -> controller.prefs.update { it.copy(speakRepliesEnabled = v) } }
            )
            Text("Live mode provider (preview)", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LiveProviderType.entries.forEach { lp ->
                    FilterChip(
                        selected = settings.liveProvider == lp,
                        onClick = { controller.prefs.update { it.copy(liveProvider = lp) } },
                        label = { Text(lp.label) }
                    )
                }
            }
        }

        // 5. Companion & Remote Brain
        SectionCard("Companion & Remote Brain") {
            ToggleRow(
                title = "Show floating Canopy Drop companion",
                subtitle = "Confirmation pills are always shown even when the companion is hidden.",
                checked = settings.companionVisible,
                onCheckedChange = { v -> controller.prefs.update { it.copy(companionVisible = v) } }
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FlightSpeed.entries.forEach { sp ->
                    FilterChip(
                        selected = settings.flightSpeed == sp,
                        onClick = { controller.prefs.update { it.copy(flightSpeed = sp) } },
                        label = { Text(sp.label) }
                    )
                }
            }
            ToggleRow(
                title = "Pair with remote Freefall Brain (`freefall serve`)",
                subtitle = "Optional: forward frames & commands over WebSocket protocol v1 instead of running on-device.",
                checked = settings.brainConnection.useRemoteBrain,
                onCheckedChange = { v ->
                    controller.prefs.update { it.copy(brainConnection = it.brainConnection.copy(useRemoteBrain = v)) }
                }
            )
            if (settings.brainConnection.useRemoteBrain) {
                OutlinedTextField(
                    value = remoteUrlDraft,
                    onValueChange = {
                        remoteUrlDraft = it
                        controller.prefs.update { s -> s.copy(brainConnection = s.brainConnection.copy(remoteWsUrl = it)) }
                    },
                    label = { Text("Brain WebSocket URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = remoteTokenDraft,
                    onValueChange = { remoteTokenDraft = it },
                    label = { Text("Bearer Token") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                ToggleRow(
                    title = "Allow non-loopback remote brain",
                    subtitle = "Matches `serve --allow-remote` security check.",
                    checked = settings.brainConnection.allowRemoteNonLoopback,
                    onCheckedChange = { v ->
                        controller.prefs.update { it.copy(brainConnection = it.brainConnection.copy(allowRemoteNonLoopback = v)) }
                    }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            controller.keyStore.saveRemoteBrainToken(remoteTokenDraft)
                            val res = controller.connectRemoteBrain()
                            remoteMsg = res.fold(onSuccess = { "Connecting..." }, onFailure = { it.message })
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                    ) { Text(if (remoteState.connected) "Reconnect" else "Connect") }
                    if (remoteState.connected) {
                        OutlinedButton(onClick = { controller.remoteBrainClient.disconnect() }) { Text("Disconnect") }
                    }
                }
                val st = remoteMsg ?: remoteState.error ?: if (remoteState.connected) "Connected (${remoteState.sessionId})" else null
                if (!st.isNullOrBlank()) Text(st, style = MaterialTheme.typography.bodySmall, color = FreefallPalette.Sky)
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = FreefallPalette.Canopy)
            content()
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
