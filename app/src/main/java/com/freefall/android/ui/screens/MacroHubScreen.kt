package com.freefall.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.freefall.android.FreefallController
import com.freefall.android.android.FreefallAccessibilityService
import com.freefall.android.android.FreefallOverlayService
import com.freefall.android.core.model.ProviderType
import com.freefall.android.macro.ai.UsageCostTracker
import com.freefall.android.macro.engine.PreviewSnapshot
import com.freefall.android.macro.model.AnchorRegion
import com.freefall.android.macro.model.GameMacroProfile
import com.freefall.android.macro.model.HybridMacroState
import com.freefall.android.macro.model.ImageCompressionFormat
import com.freefall.android.macro.model.MacroAiEndpoint
import com.freefall.android.macro.model.MacroAiSettings
import com.freefall.android.macro.model.MacroExecutionLog
import com.freefall.android.macro.model.MacroTapStep
import com.freefall.android.macro.model.UsagePeriodBucket
import com.freefall.android.ui.theme.FreefallPalette
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class PreviewToolMode { TAP_STEP, ANCHOR_BOX }

@Composable
fun MacroHubScreen(controller: FreefallController) {
    val snapshot by controller.macroRepository.snapshot.collectAsState()
    val macroState by controller.macroEngine.state.collectAsState()
    val statusDetail by controller.macroEngine.statusDetail.collectAsState()
    val lastEval by controller.macroEngine.lastEvaluation.collectAsState()
    val preview by controller.macroEngine.previewSnapshot.collectAsState()
    val totalLoops by controller.macroEngine.totalLocalLoops.collectAsState()
    val axConnected by FreefallAccessibilityService.isConnected.collectAsState()
    val floatingVisible by FreefallOverlayService.macroControlsVisible.collectAsState()

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val activeProfile = remember(snapshot) {
        snapshot.profiles.firstOrNull { it.id == snapshot.activeProfileId } ?: snapshot.profiles.first()
    }
    val aiSettings = snapshot.aiSettings

    var subTab by remember { mutableIntStateOf(0) }
    var bannerMessage by remember { mutableStateOf<String?>(null) }
    var showNewProfileDialog by remember { mutableStateOf(false) }
    var editingStep by remember { mutableStateOf<MacroTapStep?>(null) }
    var pendingNewAnchorBox by remember { mutableStateOf<IntArray?>(null) } // [l, t, r, b]

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Live State & Controls Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(11.dp)
                            .clip(CircleShape)
                            .background(stateColor(macroState))
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Hybrid Macro · ${macroState.label}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "$statusDetail · Local taps: $totalLoops",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = if (axConnected) "AX ON" else "AX OFF",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (axConnected) FreefallPalette.Landed else FreefallPalette.Cutaway
                    )
                }

                // Multi-game Profile Switcher
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    snapshot.profiles.forEach { profile ->
                        FilterChip(
                            selected = profile.id == activeProfile.id,
                            onClick = { controller.macroRepository.selectProfile(profile.id) },
                            label = { Text(profile.name) }
                        )
                    }
                    FilterChip(
                        selected = false,
                        onClick = { showNewProfileDialog = true },
                        label = { Text("+ Profile") }
                    )
                    if (snapshot.profiles.size > 1) {
                        IconButton(
                            onClick = { controller.macroRepository.deleteProfile(activeProfile.id) },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete profile", tint = FreefallPalette.Cutaway)
                        }
                    }
                }

                // Primary Playback Controls
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val isRunning = macroState !in setOf(
                        HybridMacroState.IDLE,
                        HybridMacroState.PAUSED,
                        HybridMacroState.HALTED_CIRCUIT_BREAKER
                    )
                    Button(
                        onClick = {
                            when {
                                isRunning -> controller.macroEngine.pauseMacro()
                                macroState == HybridMacroState.PAUSED -> controller.macroEngine.resumeMacro()
                                else -> controller.macroEngine.startMacro()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isRunning) FreefallPalette.Hold else FreefallPalette.Landed
                        )
                    ) {
                        Icon(
                            if (isRunning) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            when {
                                isRunning -> "Pause"
                                macroState == HybridMacroState.PAUSED -> "Resume"
                                else -> "Start"
                            }
                        )
                    }
                    OutlinedButton(
                        onClick = { controller.macroEngine.stopMacro() },
                        modifier = Modifier.weight(0.75f)
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp), tint = FreefallPalette.Cutaway)
                        Spacer(Modifier.width(4.dp))
                        Text("Stop")
                    }
                }

                // Dry-Run & Floating Overlay Quick Toggles
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Dry-Run (No Tap)", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                        Switch(
                            checked = aiSettings.dryRunMode,
                            onCheckedChange = { controller.macroEngine.setDryRunMode(it) }
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Floating Bar", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                        Switch(
                            checked = floatingVisible,
                            onCheckedChange = { enable ->
                                if (enable && !Settings.canDrawOverlays(context)) {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:${context.packageName}")
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                } else {
                                    controller.setFloatingMacroControlsVisible(enable)
                                }
                            }
                        )
                    }
                }

                if (!axConnected) {
                    OutlinedButton(
                        onClick = {
                            context.startActivity(
                                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Enable Accessibility Service (takeScreenshot & dispatchGesture)")
                    }
                }

                lastEval?.let { ev ->
                    Text(
                        text = "Last Check: anchors=${ev.anchorSummary()} | lum=${"%.1f".format(ev.currentLuminance)} (drop=${"%.1f".format(ev.luminanceDropRatio * 100)}%) | frozen=${ev.frozenDurationMs / 1000}s",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                bannerMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = FreefallPalette.Canopy
                    )
                }
            }
        }

        // 2. Sub-tab Switcher
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("Steps & Anchors", "Cost & Cache", "Logs (${snapshot.logs.size})", "API & Guard").forEachIndexed { idx, label ->
                FilterChip(
                    selected = subTab == idx,
                    onClick = { subTab = idx },
                    label = { Text(label) }
                )
            }
        }

        when (subTab) {
            0 -> SequenceAndAnchorSection(
                controller = controller,
                profile = activeProfile,
                preview = preview,
                onBanner = { bannerMessage = it },
                onEditStep = { editingStep = it },
                onAnchorBoxDrawn = { box -> pendingNewAnchorBox = box }
            )

            1 -> CostDashboardAndCacheSection(
                controller = controller,
                profile = activeProfile,
                settings = aiSettings,
                today = snapshot.usage.today,
                month = snapshot.usage.month,
                lifetimeAi = snapshot.usage.lifetimeAiCalls,
                lifetimeCache = snapshot.usage.lifetimeCacheHits
            )

            2 -> ExecutionLogsSection(
                logs = snapshot.logs,
                onCopy = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Freefall Macro Logs", controller.macroRepository.exportLogsText()))
                    bannerMessage = "Logs copied to clipboard."
                },
                onClear = {
                    controller.macroRepository.clearLogs()
                    bannerMessage = "Logs cleared."
                }
            )

            else -> MacroSettingsSection(
                controller = controller,
                profile = activeProfile,
                settings = aiSettings,
                onBanner = { bannerMessage = it }
            )
        }
    }

    if (showNewProfileDialog) {
        NewProfileDialog(
            onDismiss = { showNewProfileDialog = false },
            onCreate = { name, pkg ->
                controller.macroRepository.createProfile(name, pkg)
                showNewProfileDialog = false
            }
        )
    }

    editingStep?.let { step ->
        TapStepEditorDialog(
            initial = step,
            onDismiss = { editingStep = null },
            onSave = { updated ->
                controller.macroRepository.addOrUpdateStep(updated)
                editingStep = null
            }
        )
    }

    pendingNewAnchorBox?.let { box ->
        AnchorLabelDialog(
            box = box,
            onDismiss = { pendingNewAnchorBox = null },
            onConfirm = { label, maxHamming ->
                val res = controller.macroEngine.registerAnchorBoxFromPreview(
                    label = label,
                    left = box[0],
                    top = box[1],
                    right = box[2],
                    bottom = box[3],
                    maxHammingDistance = maxHamming
                )
                bannerMessage = res.fold(
                    onSuccess = { "Registered Anchor '${it.label}'" },
                    onFailure = { "Anchor error: ${it.message}" }
                )
                pendingNewAnchorBox = null
            }
        )
    }
}

@Composable
private fun SequenceAndAnchorSection(
    controller: FreefallController,
    profile: GameMacroProfile,
    preview: PreviewSnapshot?,
    onBanner: (String) -> Unit,
    onEditStep: (MacroTapStep) -> Unit,
    onAnchorBoxDrawn: (IntArray) -> Unit
) {
    val scope = rememberCoroutineScope()
    var learnHint by remember { mutableStateOf("") }
    var toolMode by remember { mutableStateOf(PreviewToolMode.TAP_STEP) }

    // Capture & AI Learning Card
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Stage 1 & 2 · Capture, AI Learn & Visual Calibration", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = learnHint,
                onValueChange = { learnHint = it },
                label = { Text("Optional AI sequence hint (e.g. 'upgrade attack & claim quest')") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val res = controller.macroEngine.captureReferenceScreen(registerDefaultAnchorsIfEmpty = false)
                            onBanner(res.fold(
                                onSuccess = { "Reference captured (${it.bitmapWidth}x${it.bitmapHeight}, lum=${"%.1f".format(it.averageLuminance)})" },
                                onFailure = { "Capture failed: ${it.message}" }
                            ))
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Capture Screen")
                }
                Button(
                    onClick = {
                        scope.launch {
                            val res = controller.macroEngine.learnMacroSequence(captureCount = 2, userHint = learnHint)
                            onBanner(res.fold(
                                onSuccess = { "Learned ${it.size} steps from Qwen3.7 Flash!" },
                                onFailure = { "Learn failed: ${it.message}" }
                            ))
                        }
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                ) {
                    Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("AI Learn")
                }
            }

            if (preview != null && preview.jpegBytes.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = toolMode == PreviewToolMode.TAP_STEP,
                        onClick = { toolMode = PreviewToolMode.TAP_STEP },
                        label = { Text("Tap to Add Step") }
                    )
                    FilterChip(
                        selected = toolMode == PreviewToolMode.ANCHOR_BOX,
                        onClick = { toolMode = PreviewToolMode.ANCHOR_BOX },
                        label = { Text("Drag Anchor Box") }
                    )
                }

                InteractivePreviewCanvas(
                    preview = preview,
                    steps = profile.steps,
                    anchors = profile.anchors,
                    toolMode = toolMode,
                    onTapNormalized = { nx, ny ->
                        onEditStep(
                            MacroTapStep(
                                label = "Tap ${profile.steps.size + 1}",
                                x = nx,
                                y = ny,
                                delayMs = 1500L
                            )
                        )
                    },
                    onDragBoxNormalized = { l, t, r, b ->
                        onAnchorBoxDrawn(intArrayOf(l, t, r, b))
                    }
                )
            } else {
                Text(
                    text = "Tip: Tap 'Capture Screen' (or use the Floating Bar 'Anchor' button inside your game) to calibrate tap points and drag multi-region Anchor boxes on a live screenshot.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    // Repeating Local Tap Sequence Card
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Local Repeating Steps (${profile.steps.size}) · Offline 0원", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                TextButton(
                    onClick = {
                        onEditStep(MacroTapStep(label = "Step ${profile.steps.size + 1}", x = 500, y = 780, delayMs = 1500L))
                    }
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("Add Manual")
                }
            }

            if (profile.steps.isEmpty()) {
                Text(
                    "No tap steps yet. Use 'AI Learn', tap on a captured screenshot, or press '+ Add Manual'.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                profile.steps.forEachIndexed { idx, step ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${idx + 1}. ${step.label}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "norm=(${step.x}, ${step.y}) · delay=${step.delayMs}ms",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = step.enabled,
                            onCheckedChange = { enabled ->
                                controller.macroRepository.addOrUpdateStep(step.copy(enabled = enabled))
                            }
                        )
                        IconButton(onClick = { controller.macroRepository.moveStep(step.id, -1) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Default.ArrowUpward, contentDescription = "Move up", modifier = Modifier.size(16.dp))
                        }
                        IconButton(onClick = { controller.macroRepository.moveStep(step.id, +1) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Default.ArrowDownward, contentDescription = "Move down", modifier = Modifier.size(16.dp))
                        }
                        IconButton(onClick = { onEditStep(step) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Default.Edit, contentDescription = "Edit step", modifier = Modifier.size(16.dp))
                        }
                        IconButton(onClick = { controller.macroRepository.removeStep(step.id) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete step", modifier = Modifier.size(16.dp), tint = FreefallPalette.Cutaway)
                        }
                    }
                }
            }
        }
    }

    // Multi-region Normal Anchors Card
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Normal Screen Anchors (${profile.anchors.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "Baseline luminance: ${"%.1f".format(profile.baselineLuminance)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (preview != null) {
                    TextButton(onClick = {
                        controller.macroEngine.registerAnchorBoxFromPreview("Top Menu Bar", 40, 15, 960, 105)
                        controller.macroEngine.registerAnchorBoxFromPreview("Bottom Menu Bar", 40, 885, 960, 985)
                        onBanner("Registered Top & Bottom preset Anchors from preview.")
                    }) {
                        Text("+ Presets")
                    }
                }
            }

            if (profile.anchors.isEmpty()) {
                Text(
                    "Register 2+ static UI regions (menu bars, settings icon) by dragging on the screenshot preview.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                profile.anchors.forEach { anchor ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(anchor.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "box=[${anchor.left},${anchor.top}-${anchor.right},${anchor.bottom}] · maxD=${anchor.maxHammingDistance} · lum=${"%.0f".format(anchor.averageLuminance)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { controller.macroRepository.removeAnchor(anchor.id) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete anchor", tint = FreefallPalette.Cutaway)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InteractivePreviewCanvas(
    preview: PreviewSnapshot,
    steps: List<MacroTapStep>,
    anchors: List<AnchorRegion>,
    toolMode: PreviewToolMode,
    onTapNormalized: (Int, Int) -> Unit,
    onDragBoxNormalized: (Int, Int, Int, Int) -> Unit
) {
    val imageBitmap = remember(preview.capturedAtMs) {
        runCatching {
            val bmp = BitmapFactory.decodeByteArray(preview.jpegBytes, 0, preview.jpegBytes.size)
            bmp?.asImageBitmap()
        }.getOrNull()
    }
    if (imageBitmap == null) return

    val aspect = (preview.bitmapWidth.toFloat() / preview.bitmapHeight.coerceAtLeast(1).toFloat()).coerceIn(0.42f, 2.2f)
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var dragStart by remember { mutableStateOf<Offset?>(null) }
    var dragCurrent by remember { mutableStateOf<Offset?>(null) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(aspect)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, FreefallPalette.Canopy.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
            .onSizeChanged { canvasSize = it }
            .pointerInput(toolMode, canvasSize) {
                if (toolMode == PreviewToolMode.TAP_STEP) {
                    detectTapGestures { offset ->
                        if (canvasSize.width > 0 && canvasSize.height > 0) {
                            val nx = ((offset.x / canvasSize.width) * 1000f).roundToInt().coerceIn(0, 1000)
                            val ny = ((offset.y / canvasSize.height) * 1000f).roundToInt().coerceIn(0, 1000)
                            onTapNormalized(nx, ny)
                        }
                    }
                } else {
                    detectDragGestures(
                        onDragStart = { start ->
                            dragStart = start
                            dragCurrent = start
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            dragCurrent = change.position
                        },
                        onDragEnd = {
                            val s = dragStart
                            val e = dragCurrent
                            dragStart = null
                            dragCurrent = null
                            if (s != null && e != null && canvasSize.width > 0 && canvasSize.height > 0) {
                                val x1 = ((s.x / canvasSize.width) * 1000f).roundToInt().coerceIn(0, 1000)
                                val y1 = ((s.y / canvasSize.height) * 1000f).roundToInt().coerceIn(0, 1000)
                                val x2 = ((e.x / canvasSize.width) * 1000f).roundToInt().coerceIn(0, 1000)
                                val y2 = ((e.y / canvasSize.height) * 1000f).roundToInt().coerceIn(0, 1000)
                                val l = min(x1, x2)
                                val r = max(x1, x2)
                                val t = min(y1, y2)
                                val b = max(y1, y2)
                                if ((r - l) >= 20 && (b - t) >= 20) {
                                    onDragBoxNormalized(l, t, r, b)
                                }
                            }
                        },
                        onDragCancel = {
                            dragStart = null
                            dragCurrent = null
                        }
                    )
                }
            }
    ) {
        Image(
            bitmap = imageBitmap,
            contentDescription = "Captured game screen preview",
            contentScale = ContentScale.FillBounds,
            modifier = Modifier.fillMaxSize()
        )
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Draw registered Anchor boxes in emerald green
            anchors.forEach { a ->
                val left = (a.left / 1000f) * size.width
                val top = (a.top / 1000f) * size.height
                val w = ((a.right - a.left) / 1000f) * size.width
                val h = ((a.bottom - a.top) / 1000f) * size.height
                drawRect(
                    color = FreefallPalette.Landed.copy(alpha = 0.22f),
                    topLeft = Offset(left, top),
                    size = Size(w, h)
                )
                drawRect(
                    color = FreefallPalette.Landed,
                    topLeft = Offset(left, top),
                    size = Size(w, h),
                    style = Stroke(width = 3f)
                )
            }

            // Draw tap step targets in canopy orange / sky blue
            steps.forEach { step ->
                val cx = (step.x / 1000f) * size.width
                val cy = (step.y / 1000f) * size.height
                val color = if (step.enabled) FreefallPalette.Canopy else Color.Gray
                drawCircle(color = color.copy(alpha = 0.28f), radius = 18f, center = Offset(cx, cy))
                drawCircle(color = color, radius = 18f, center = Offset(cx, cy), style = Stroke(width = 3f))
                drawCircle(color = Color.White, radius = 5f, center = Offset(cx, cy))
            }

            // Draw live Anchor drag rectangle
            val ds = dragStart
            val dc = dragCurrent
            if (ds != null && dc != null) {
                val l = min(ds.x, dc.x)
                val t = min(ds.y, dc.y)
                val w = max(ds.x, dc.x) - l
                val h = max(ds.y, dc.y) - t
                drawRect(
                    color = FreefallPalette.Sky.copy(alpha = 0.25f),
                    topLeft = Offset(l, t),
                    size = Size(w, h)
                )
                drawRect(
                    color = FreefallPalette.Sky,
                    topLeft = Offset(l, t),
                    size = Size(w, h),
                    style = Stroke(width = 4f)
                )
            }
        }
    }
}

@Composable
private fun CostDashboardAndCacheSection(
    controller: FreefallController,
    profile: GameMacroProfile,
    settings: MacroAiSettings,
    today: UsagePeriodBucket,
    month: UsagePeriodBucket,
    lifetimeAi: Long,
    lifetimeCache: Long
) {
    var inputPrice by remember(settings.inputPricePerMillionUsd) { mutableStateOf(settings.inputPricePerMillionUsd.toString()) }
    var cachedPrice by remember(settings.cachedInputPricePerMillionUsd) { mutableStateOf(settings.cachedInputPricePerMillionUsd.toString()) }
    var outputPrice by remember(settings.outputPricePerMillionUsd) { mutableStateOf(settings.outputPricePerMillionUsd.toString()) }
    var krwRate by remember(settings.usdToKrwRate) { mutableStateOf(settings.usdToKrwRate.toString()) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Token & Cost Dashboard (Qwen3.7 Flash)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                UsagePeriodCard("Today (${today.periodKey.ifEmpty { "-" }})", today, settings, Modifier.weight(1f))
                UsagePeriodCard("This Month (${month.periodKey.ifEmpty { "-" }})", month, settings, Modifier.weight(1f))
            }
            Text(
                text = "Lifetime · AI calls: $lifetimeAi | Cache Hits (0원): $lifetimeCache",
                style = MaterialTheme.typography.labelMedium,
                color = FreefallPalette.Landed,
                fontWeight = FontWeight.SemiBold
            )

            HorizontalDivider()
            Text("Unit Prices (USD / 1M tokens) & KRW Rate", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = inputPrice,
                    onValueChange = { inputPrice = it },
                    label = { Text("Input \$") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = cachedPrice,
                    onValueChange = { cachedPrice = it },
                    label = { Text("Cache \$") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = outputPrice,
                    onValueChange = { outputPrice = it },
                    label = { Text("Output \$") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = krwRate,
                    onValueChange = { krwRate = it },
                    label = { Text("KRW / USD") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        controller.macroRepository.updateAiSettings { cur ->
                            cur.copy(
                                inputPricePerMillionUsd = inputPrice.toDoubleOrNull() ?: cur.inputPricePerMillionUsd,
                                cachedInputPricePerMillionUsd = cachedPrice.toDoubleOrNull() ?: cur.cachedInputPricePerMillionUsd,
                                outputPricePerMillionUsd = outputPrice.toDoubleOrNull() ?: cur.outputPricePerMillionUsd,
                                usdToKrwRate = krwRate.toDoubleOrNull() ?: cur.usdToKrwRate
                            )
                        }
                    }
                ) { Text("Save Rates") }
            }
        }
    }

    // Self-Learning Popup Cache Card
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Self-Learning Popup Cache (${profile.popupCache.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                if (profile.popupCache.isNotEmpty()) {
                    TextButton(onClick = { controller.macroRepository.clearPopupCache() }) {
                        Text("Clear All", color = FreefallPalette.Cutaway)
                    }
                }
            }
            if (profile.popupCache.isEmpty()) {
                Text(
                    "Popups dismissed by Qwen3.7 Flash are automatically cached here so future repeats close at 0원 without AI.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                profile.popupCache.forEach { entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(entry.targetLabel, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "tap=(${entry.tapX}, ${entry.tapY}) · hits=${entry.hitCount} · fails=${entry.failCount}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = {
                            controller.macroRepository.updatePopupCacheList(profile.popupCache.filterNot { it.id == entry.id })
                        }) {
                            Icon(Icons.Default.Delete, contentDescription = "Remove cache entry", tint = FreefallPalette.Cutaway)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UsagePeriodCard(
    title: String,
    bucket: UsagePeriodBucket,
    settings: MacroAiSettings,
    modifier: Modifier = Modifier
) {
    val krw = UsageCostTracker.estimateCostKrw(bucket.estimatedCostUsd, settings)
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        Text("AI: ${bucket.aiCalls} · Cache 0원: ${bucket.cacheHits}", style = MaterialTheme.typography.bodySmall)
        Text(
            "Tok: ${bucket.promptTokens} in (${bucket.cachedTokens} cached) / ${bucket.completionTokens} out",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = "${"$"}${"%.5f".format(bucket.estimatedCostUsd)} (₩${"%.1f".format(krw)})",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = FreefallPalette.Canopy
        )
    }
}

@Composable
private fun ExecutionLogsSection(
    logs: List<MacroExecutionLog>,
    onCopy: () -> Unit,
    onClear: () -> Unit
) {
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Execution Logs (${logs.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Row {
                    TextButton(onClick = onCopy) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Export")
                    }
                    TextButton(onClick = onClear) {
                        Text("Clear", color = FreefallPalette.Cutaway)
                    }
                }
            }
            if (logs.isEmpty()) {
                Text("No logs recorded yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                logs.take(80).forEach { log ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "${timeFmt.format(Date(log.timestampMs))} · ${log.state.name}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = stateColor(log.state)
                            )
                            if (log.cacheHit) {
                                Text("CACHE 0원", style = MaterialTheme.typography.labelSmall, color = FreefallPalette.Landed, fontWeight = FontWeight.Bold)
                            }
                        }
                        Text(log.message, style = MaterialTheme.typography.bodySmall)
                        val meta = buildList {
                            log.anchorHammingSummary?.let { add("anchor=$it") }
                            log.luminanceDeltaPct?.let { add("lum=${"%.1f".format(it)}%") }
                            log.modelUsed?.let { add("model=$it") }
                            log.thinkingEnabled?.let { add("think=$it") }
                            log.latencyMs?.let { add("${it}ms") }
                            log.usage?.let { add("tok=${it.promptTokens}/${it.cachedTokens}c/${it.completionTokens}") }
                            log.recoverySucceeded?.let { add(if (it) "RECOVERED" else "NOT_RECOVERED") }
                        }
                        if (meta.isNotEmpty()) {
                            Text(
                                meta.joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        log.rawOrParsedJson?.takeIf { it.isNotBlank() }?.let { raw ->
                            Text(
                                text = raw.take(240),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MacroSettingsSection(
    controller: FreefallController,
    profile: GameMacroProfile,
    settings: MacroAiSettings,
    onBanner: (String) -> Unit
) {
    val det = profile.detection
    var openRouterKeyInput by remember { mutableStateOf("") }
    var dashScopeKeyInput by remember { mutableStateOf("") }
    var hasOpenRouterKey by remember { mutableStateOf(controller.keyStore.hasApiKey(ProviderType.OPENROUTER)) }
    var hasDashScopeKey by remember { mutableStateOf(!controller.keyStore.getDashScopeApiKey().isNullOrBlank()) }

    var openRouterModel by remember(settings.openRouterModel) { mutableStateOf(settings.openRouterModel) }
    var dashScopeUrl by remember(settings.dashScopeUrl) { mutableStateOf(settings.dashScopeUrl) }
    var dashScopeModel by remember(settings.dashScopeModel) { mutableStateOf(settings.dashScopeModel) }
    var fallbackModel by remember(settings.fallbackModel) { mutableStateOf(settings.fallbackModel) }

    // 1. Qwen3.7 Flash Endpoint & Keys Card
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Qwen3.7 Flash API Endpoint (Single-Turn Stateless)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MacroAiEndpoint.entries.forEach { ep ->
                    FilterChip(
                        selected = settings.endpoint == ep,
                        onClick = { controller.macroRepository.updateAiSettings { it.copy(endpoint = ep) } },
                        label = { Text(if (ep == MacroAiEndpoint.OPENROUTER) "OpenRouter" else "DashScope") }
                    )
                }
            }

            if (settings.endpoint == MacroAiEndpoint.OPENROUTER) {
                OutlinedTextField(
                    value = openRouterModel,
                    onValueChange = { openRouterModel = it },
                    label = { Text("OpenRouter Model ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = openRouterKeyInput,
                    onValueChange = { openRouterKeyInput = it },
                    label = { Text(if (hasOpenRouterKey) "OpenRouter API Key (Saved in KeyStore · enter to replace)" else "OpenRouter API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(onClick = {
                    if (openRouterKeyInput.isNotBlank()) {
                        controller.keyStore.saveApiKey(ProviderType.OPENROUTER, openRouterKeyInput)
                        hasOpenRouterKey = controller.keyStore.hasApiKey(ProviderType.OPENROUTER)
                        openRouterKeyInput = ""
                    }
                    controller.macroRepository.updateAiSettings { it.copy(openRouterModel = openRouterModel.trim()) }
                    onBanner("Saved OpenRouter settings securely.")
                }) { Text("Save OpenRouter") }
            } else {
                OutlinedTextField(
                    value = dashScopeUrl,
                    onValueChange = { dashScopeUrl = it },
                    label = { Text("DashScope Compatible Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = dashScopeModel,
                    onValueChange = { dashScopeModel = it },
                    label = { Text("DashScope Model ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = dashScopeKeyInput,
                    onValueChange = { dashScopeKeyInput = it },
                    label = { Text(if (hasDashScopeKey) "DashScope API Key (Saved in KeyStore · enter to replace)" else "DashScope API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(onClick = {
                    if (dashScopeKeyInput.isNotBlank()) {
                        controller.keyStore.saveDashScopeApiKey(dashScopeKeyInput)
                        hasDashScopeKey = !controller.keyStore.getDashScopeApiKey().isNullOrBlank()
                        dashScopeKeyInput = ""
                    }
                    controller.macroRepository.updateAiSettings {
                        it.copy(dashScopeUrl = dashScopeUrl.trim(), dashScopeModel = dashScopeModel.trim())
                    }
                    onBanner("Saved DashScope settings securely.")
                }) { Text("Save DashScope") }
            }

            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Optional 1-Time Fallback Model", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text("Escalates once after Qwen retries fail (default OFF)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = settings.fallbackEnabled,
                    onCheckedChange = { en -> controller.macroRepository.updateAiSettings { it.copy(fallbackEnabled = en) } }
                )
            }
            if (settings.fallbackEnabled) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = fallbackModel,
                        onValueChange = { fallbackModel = it },
                        label = { Text("Fallback Model (e.g. openai/gpt-6-luna)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = {
                        controller.macroRepository.updateAiSettings { it.copy(fallbackModel = fallbackModel.trim()) }
                        onBanner("Fallback model saved.")
                    }) { Text("Save") }
                }
            }
        }
    }

    // 2. Image Resize & Compression Card
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Image Resize & Encoding", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = settings.maxImageLongSidePx <= 960,
                    onClick = { controller.macroRepository.updateAiSettings { it.copy(maxImageLongSidePx = 960) } },
                    label = { Text("540×960 (960px Default)") }
                )
                FilterChip(
                    selected = settings.maxImageLongSidePx > 960,
                    onClick = { controller.macroRepository.updateAiSettings { it.copy(maxImageLongSidePx = 1280) } },
                    label = { Text("720×1280 (1280px)") }
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ImageCompressionFormat.entries.forEach { fmt ->
                    FilterChip(
                        selected = settings.imageFormat == fmt,
                        onClick = { controller.macroRepository.updateAiSettings { it.copy(imageFormat = fmt) } },
                        label = { Text(fmt.label) }
                    )
                }
            }
            Text("Compression Quality: ${settings.imageQuality}%", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = settings.imageQuality.toFloat(),
                onValueChange = { q -> controller.macroRepository.updateAiSettings { it.copy(imageQuality = q.roundToInt()) } },
                valueRange = 80f..85f,
                steps = 4
            )
        }
    }

    // 3. 3-Factor Detection, Capture Guard & Jitter Card
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Detection Thresholds & Capture Guard", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(
                "Capture: AccessibilityService.takeScreenshot(DEFAULT_DISPLAY) (Android 15/16 safe)",
                style = MaterialTheme.typography.labelSmall,
                color = FreefallPalette.Landed
            )

            Text("Capture Interval: ${det.captureIntervalMs} ms", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = det.captureIntervalMs.toFloat(),
                onValueChange = { v -> controller.macroRepository.updateDetection { it.copy(captureIntervalMs = v.roundToInt().toLong()) } },
                valueRange = 1500f..10000f
            )

            Text("Min Screenshot Guard: ${det.minScreenshotIntervalMs} ms (prevents INTERVAL_TIME_SHORT)", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = det.minScreenshotIntervalMs.toFloat(),
                onValueChange = { v -> controller.macroRepository.updateDetection { it.copy(minScreenshotIntervalMs = v.roundToInt().toLong()) } },
                valueRange = 1000f..5000f
            )

            Text("Anchor Mismatch Ratio: ${(det.anchorMismatchRatioThreshold * 100).roundToInt()}%", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = det.anchorMismatchRatioThreshold.toFloat(),
                onValueChange = { v -> controller.macroRepository.updateDetection { it.copy(anchorMismatchRatioThreshold = v.toDouble()) } },
                valueRange = 0.25f..1.0f
            )

            Text("Modal Dim Luminance Drop: ${(det.dimDropRatioThreshold * 100).roundToInt()}%", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = det.dimDropRatioThreshold.toFloat(),
                onValueChange = { v -> controller.macroRepository.updateDetection { it.copy(dimDropRatioThreshold = v.toDouble()) } },
                valueRange = 0.10f..0.60f
            )

            Text("Frame Freeze Timeout: ${det.freezeDurationMs / 1000}s", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = (det.freezeDurationMs / 1000L).toFloat(),
                onValueChange = { v -> controller.macroRepository.updateDetection { it.copy(freezeDurationMs = v.roundToInt().toLong() * 1000L) } },
                valueRange = 5f..60f
            )

            Text("Debounce Consecutive Ticks (N): ${det.anomalyDebounceCount} · AI Retries: ${det.maxAiRetryAttempts}", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (1..4).forEach { n ->
                    FilterChip(
                        selected = det.anomalyDebounceCount == n,
                        onClick = { controller.macroRepository.updateDetection { it.copy(anomalyDebounceCount = n) } },
                        label = { Text("N=$n") }
                    )
                }
                (1..3).forEach { r ->
                    FilterChip(
                        selected = det.maxAiRetryAttempts == r,
                        onClick = { controller.macroRepository.updateDetection { it.copy(maxAiRetryAttempts = r) } },
                        label = { Text("Retry=$r") }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Conservative Micro Random Jitter (±${det.jitterRadiusPx}px)", style = MaterialTheme.typography.bodySmall)
                Switch(
                    checked = det.enableRandomJitter,
                    onCheckedChange = { en -> controller.macroRepository.updateDetection { it.copy(enableRandomJitter = en) } }
                )
            }
            if (det.enableRandomJitter) {
                Slider(
                    value = det.jitterRadiusPx.toFloat(),
                    onValueChange = { v -> controller.macroRepository.updateDetection { it.copy(jitterRadiusPx = v.roundToInt()) } },
                    valueRange = 1f..12f,
                    steps = 10
                )
            }
        }
    }
}

@Composable
private fun NewProfileDialog(onDismiss: () -> Unit, onCreate: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var pkg by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New Game Profile") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Game Name") }, singleLine = true)
                OutlinedTextField(value = pkg, onValueChange = { pkg = it }, label = { Text("Package Name (optional)") }, singleLine = true)
            }
        },
        confirmButton = {
            Button(onClick = { onCreate(name, pkg) }) { Text("Create") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun TapStepEditorDialog(
    initial: MacroTapStep,
    onDismiss: () -> Unit,
    onSave: (MacroTapStep) -> Unit
) {
    var label by remember(initial) { mutableStateOf(initial.label) }
    var xStr by remember(initial) { mutableStateOf(initial.x.toString()) }
    var yStr by remember(initial) { mutableStateOf(initial.y.toString()) }
    var delayStr by remember(initial) { mutableStateOf(initial.delayMs.toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit Tap Step (0..1000)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = label, onValueChange = { label = it }, label = { Text("Label") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = xStr,
                        onValueChange = { xStr = it },
                        label = { Text("X (0..1000)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = yStr,
                        onValueChange = { yStr = it },
                        label = { Text("Y (0..1000)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = delayStr,
                    onValueChange = { delayStr = it },
                    label = { Text("Delay after tap (ms)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                val x = (xStr.toIntOrNull() ?: initial.x).coerceIn(0, 1000)
                val y = (yStr.toIntOrNull() ?: initial.y).coerceIn(0, 1000)
                val delay = (delayStr.toLongOrNull() ?: initial.delayMs).coerceIn(250L, 60_000L)
                onSave(initial.copy(label = label.trim().ifEmpty { "Step" }, x = x, y = y, delayMs = delay))
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun AnchorLabelDialog(
    box: IntArray,
    onDismiss: () -> Unit,
    onConfirm: (String, Int) -> Unit
) {
    var label by remember { mutableStateOf("Static UI Region") }
    var hammingStr by remember { mutableStateOf("12") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Register Anchor Region") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Normalized Box: [${box[0]}, ${box[1]} - ${box[2]}, ${box[3]}]",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(value = label, onValueChange = { label = it }, label = { Text("Anchor Name") }, singleLine = true)
                OutlinedTextField(
                    value = hammingStr,
                    onValueChange = { hammingStr = it },
                    label = { Text("Max Hamming Distance (0..32)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                val maxH = (hammingStr.toIntOrNull() ?: 12).coerceIn(2, 32)
                onConfirm(label.trim().ifEmpty { "Anchor" }, maxH)
            }) { Text("Register") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

private fun stateColor(state: HybridMacroState): Color = when (state) {
    HybridMacroState.RUNNING_MACRO, HybridMacroState.RESOLVING_POPUP_CACHE -> FreefallPalette.Landed
    HybridMacroState.RESOLVING_POPUP_AI, HybridMacroState.LEARNING_MACRO -> FreefallPalette.Canopy
    HybridMacroState.DETECTING_ANOMALY, HybridMacroState.VERIFYING_RECOVERY, HybridMacroState.CAPTURING_ANCHOR -> FreefallPalette.Sky
    HybridMacroState.PAUSED -> FreefallPalette.Hold
    HybridMacroState.HALTED_CIRCUIT_BREAKER -> FreefallPalette.Cutaway
    HybridMacroState.IDLE -> Color.Gray
}
