package com.freefall.android.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.freefall.android.FreefallController
import com.freefall.android.core.brain.ExecutionOutcome
import com.freefall.android.core.commands.Command
import com.freefall.android.core.elements.ElementSanitizer
import com.freefall.android.core.elements.ElementTable
import com.freefall.android.core.elements.UiElement
import com.freefall.android.core.model.InputMode
import com.freefall.android.core.model.ScreenFrame
import com.freefall.android.core.security.PasswordManagerDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Core Android AccessibilityService implementing Freefall's desktop client equivalents:
 * - Screen capture (API 30+ `takeScreenshot`) with password-manager & Private-mode pixel blackout
 * - Interactive Accessibility tree -> numbered `#N` ElementTable with stale-target re-check
 * - Background (semantic AccessibilityNodeInfo) and Drive (dispatchGesture + semantic) execution
 * - Hardware emergency kill switch: double-press Volume Down or Esc within 1 second stops everything
 */
class FreefallAccessibilityService : AccessibilityService() {

    private val frameSeqCounter = AtomicInteger(0)
    private var lastKillKeyTimeMs = 0L
    private var lastKillKeyCode = -1

    // Serializes takeScreenshot() calls and guards against ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
    private val screenshotMutex = Mutex()

    @Volatile
    private var lastScreenshotAttemptMs = 0L

    // Map tableId -> (elementN -> AccessibilityNodeInfo snapshot) for fast semantic execution
    private var cachedTableId: String = ""
    private val cachedNodes = ConcurrentHashMap<Int, AccessibilityNodeInfo>()

    @Volatile
    var latestForegroundPackage: String? = null
        private set

    @Volatile
    var latestWindowTitle: String? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        _isConnected.value = false
        instance = null
        clearCachedNodes()
        FreefallController.instanceOrNull()?.onAccessibilityDisconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        _isConnected.value = false
        instance = null
        clearCachedNodes()
        FreefallController.instanceOrNull()?.onAccessibilityDisconnected()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            latestForegroundPackage = pkg
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                latestWindowTitle = event.text?.firstOrNull()?.toString()
            }
        }
    }

    override fun onInterrupt() {
        FreefallController.instanceOrNull()?.stopAll("Accessibility interrupted")
    }

    /**
     * Hardware kill switch matching Freefall's "Esc twice within 1 second stops everything":
     * Double-press Volume Down (or hardware Esc) within 1,000 ms aborts immediately.
     */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val code = event.keyCode
            if (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_ESCAPE) {
                val now = System.currentTimeMillis()
                if (code == lastKillKeyCode && now - lastKillKeyTimeMs <= 1_000L) {
                    lastKillKeyTimeMs = 0L
                    val controller = FreefallController.instanceOrNull()
                    if (controller != null && controller.isWorkingOrConfirming()) {
                        controller.stopAll("Emergency stop (double-press)")
                        return true
                    }
                }
                lastKillKeyCode = code
                lastKillKeyTimeMs = now
            }
        }
        return super.onKeyEvent(event)
    }

    fun getScreenMetrics(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    /**
     * Capture the current display and apply Freefall v0.4.0 privacy masking BEFORE JPEG encoding:
     * - Blacks out any visible password manager window when `hidePasswordManagers` is enabled
     * - In Private mode (`privatePackage != null`), blacks out everything outside that app's window bounds
     */
    suspend fun captureScreenFrame(
        privatePackage: String?,
        hidePasswordManagers: Boolean
    ): ScreenFrame? = withContext(Dispatchers.Default) {
        val (screenW, screenH) = getScreenMetrics()
        val seq = frameSeqCounter.incrementAndGet()
        val fgPkg = latestForegroundPackage
        val fgApp = fgPkg?.let { resolveAppLabel(it) }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // API 29 fallback: return metadata-only placeholder if MediaProjection isn't active
            return@withContext ScreenFrame(
                jpegBytes = ByteArray(0),
                width = screenW,
                height = screenH,
                seq = seq,
                capturedAtMs = System.currentTimeMillis(),
                contentHash = seq.toLong(),
                activePackage = fgPkg,
                activeAppName = fgApp
            )
        }

        val captureResult = takeScreenshotApi30(minIntervalMs = 1_500L)
        val rawBitmap = (captureResult as? ScreenshotCaptureResult.Success)?.bitmap ?: return@withContext null
        try {
            val actualW = rawBitmap.width.coerceAtLeast(1)
            val actualH = rawBitmap.height.coerceAtLeast(1)
            val mutable = rawBitmap.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(mutable)
            val blackPaint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
            var maskedPw = false

            // Inspect interactive windows for password managers & Private mode masking
            val allWindows = runCatching { windows }.getOrNull().orEmpty()
            val allowedRects = mutableListOf<Rect>()
            for (win in allWindows) {
                val root = win.root ?: continue
                val pkg = root.packageName?.toString()
                val bounds = Rect()
                win.getBoundsInScreen(bounds)
                if (pkg == packageName) continue // Skip Freefall's own overlay

                val appLabel = pkg?.let { resolveAppLabel(it) }
                val winTitle = win.title?.toString()
                if (hidePasswordManagers && PasswordManagerDetector.isPasswordManager(pkg, appLabel, winTitle)) {
                    canvas.drawRect(bounds, blackPaint)
                    maskedPw = true
                }
                if (privatePackage != null && pkg.equals(privatePackage, ignoreCase = true)) {
                    allowedRects.add(bounds)
                }
            }

            // In Private mode, mask everything outside the chosen app's visible window(s) black!
            if (privatePackage != null) {
                if (allowedRects.isEmpty()) {
                    canvas.drawRect(0f, 0f, mutable.width.toFloat(), mutable.height.toFloat(), blackPaint)
                } else {
                    val masked = Bitmap.createBitmap(mutable.width, mutable.height, Bitmap.Config.ARGB_8888)
                    try {
                        val mc = Canvas(masked)
                        mc.drawColor(Color.BLACK)
                        for (r in allowedRects) {
                            mc.drawBitmap(mutable, r, r, null)
                        }
                        canvas.drawBitmap(masked, 0f, 0f, null)
                    } finally {
                        if (!masked.isRecycled) masked.recycle()
                    }
                }
            }

            // Downscale for fast LLM transport while keeping sharp legibility (max width 900 px)
            val scale = if (mutable.width > 900) 900f / mutable.width else 1f
            val finalBmp = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    mutable,
                    (mutable.width * scale).toInt().coerceAtLeast(1),
                    (mutable.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                mutable
            }

            val jpeg: ByteArray
            val hash: Long
            try {
                hash = computeQuickHash(finalBmp)
                val baos = ByteArrayOutputStream()
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                jpeg = baos.toByteArray()
            } finally {
                if (finalBmp !== mutable && !finalBmp.isRecycled) finalBmp.recycle()
                if (!mutable.isRecycled) mutable.recycle()
            }

            ScreenFrame(
                jpegBytes = jpeg,
                width = actualW,
                height = actualH,
                seq = seq,
                capturedAtMs = System.currentTimeMillis(),
                contentHash = hash,
                activePackage = fgPkg,
                activeAppName = fgApp,
                isMaskedPasswordManager = maskedPw
            )
        } finally {
            if (!rawBitmap.isRecycled) rawBitmap.recycle()
        }
    }

    /**
     * Low-overhead software Bitmap capture for the Hybrid Macro engine.
     * Caller MUST recycle the returned Bitmap immediately inside `try/finally`.
     */
    suspend fun captureMacroBitmap(minIntervalMs: Long = 1_500L): Result<Bitmap> = withContext(Dispatchers.Default) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return@withContext Result.failure(UnsupportedOperationException("AccessibilityService.takeScreenshot requires Android 11+ (API 30+)."))
        }
        when (val res = takeScreenshotApi30(minIntervalMs)) {
            is ScreenshotCaptureResult.Success -> Result.success(res.bitmap)
            is ScreenshotCaptureResult.Failure -> Result.failure(
                IllegalStateException("takeScreenshot failed: ${res.errorName} (code=${res.errorCode})")
            )
        }
    }

    /**
     * Direct pixel tap via AccessibilityService.dispatchGesture() for the local repeating macro loop.
     */
    suspend fun dispatchMacroTap(x: Int, y: Int, durationMs: Long = 55L): Boolean =
        dispatchTap(x, y, durationMs)

    /**
     * Build Freefall's numbered `#N` Accessibility Element Table.
     * Overlay dialogs/menus are listed first, password values are stripped, and password managers
     * or focused password fields suppress the table completely.
     */
    fun buildElementTable(
        frameSeq: Int,
        frameWidth: Int,
        frameHeight: Int,
        privatePackage: String?,
        hidePasswordManagers: Boolean
    ): ElementTable? {
        val allWindows = runCatching { windows }.getOrNull().orEmpty()
            .filter { win ->
                val pkg = win.root?.packageName?.toString()
                pkg != null && pkg != packageName &&
                    win.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                    win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD
            }
            .sortedByDescending { it.layer }

        val targetWindows = if (privatePackage != null) {
            allWindows.filter { it.root?.packageName?.toString().equals(privatePackage, ignoreCase = true) }
        } else {
            allWindows
        }

        val activeWin = targetWindows.firstOrNull { it.isActive } ?: targetWindows.firstOrNull()
        val activePkg = activeWin?.root?.packageName?.toString() ?: latestForegroundPackage
        val activeApp = activePkg?.let { resolveAppLabel(it) }
        val activeTitle = activeWin?.title?.toString() ?: latestWindowTitle

        val focusedNode = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val hasFocusedPassword = focusedNode?.isPassword == true

        if (PasswordManagerDetector.shouldHideElementTable(
                packageName = activePkg,
                appName = activeApp,
                windowTitle = activeTitle,
                hasFocusedPasswordField = hasFocusedPassword,
                hidePasswordManagers = hidePasswordManagers
            )
        ) {
            clearCachedNodes()
            return null
        }

        val tableId = "tbl_" + UUID.randomUUID().toString().take(8)
        clearCachedNodes()
        cachedTableId = tableId

        val elementsMap = LinkedHashMap<Int, UiElement>()
        var nextId = 1
        var truncated = false

        val roots = if (targetWindows.isNotEmpty()) {
            targetWindows.mapNotNull { w -> w.root?.let { it to w } }
        } else {
            rootInActiveWindow?.let { listOf(it to null) } ?: emptyList()
        }

        for ((root, win) in roots) {
            val isDialogLayer = win != null && (
                win.type == AccessibilityWindowInfo.TYPE_SYSTEM ||
                    (win.boundsInScreenWidth() < (frameWidth * 0.92).toInt() &&
                        win.boundsInScreenHeight() < (frameHeight * 0.85).toInt())
                )
            val layerTag = if (isDialogLayer) "dialog" else null
            val dialogSummary = if (isDialogLayer) collectDialogText(root) else null

            fun traverse(node: AccessibilityNodeInfo?, ancestorName: String?) {
                if (node == null || !node.isVisibleToUser) return
                if (nextId > ElementSanitizer.MAX_ELEMENTS) {
                    truncated = true
                    return
                }
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val w = bounds.width()
                val h = bounds.height()
                val role = mapClassToRole(node)
                val text = node.text?.toString()
                val desc = node.contentDescription?.toString()
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString() else null
                val resId = node.viewIdResourceName?.substringAfterLast('/')
                val isInteractive = node.isClickable || node.isCheckable || node.isEditable || node.isScrollable
                val hasReadableLabel = !text.isNullOrBlank() || !desc.isNullOrBlank() || !hint.isNullOrBlank()

                if (w > 4 && h > 4 && (isInteractive || (hasReadableLabel && node.childCount == 0))) {
                    val rawEl = UiElement(
                        n = nextId,
                        role = role,
                        title = if (node.isEditable) hint else text,
                        label = desc,
                        placeholder = hint,
                        viewId = resId,
                        value = if (node.isEditable) text else null,
                        enabled = node.isEnabled,
                        focused = node.isFocused,
                        password = node.isPassword,
                        checked = if (node.isCheckable) node.isChecked else null,
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        layer = layerTag,
                        dialog = dialogSummary,
                        ancestor = ancestorName,
                        packageName = node.packageName?.toString(),
                        x = bounds.left,
                        y = bounds.top,
                        w = w,
                        h = h
                    )
                    val sanitized = ElementSanitizer.sanitize(rawEl, frameWidth, frameHeight)
                    if (sanitized != null) {
                        elementsMap[nextId] = sanitized
                        cachedNodes[nextId] = node
                        nextId++
                    }
                }

                val nextAncestor = desc?.takeIf { it.isNotBlank() } ?: text?.takeIf { it.isNotBlank() && it.length <= 40 } ?: ancestorName
                for (i in 0 until node.childCount) {
                    if (nextId > ElementSanitizer.MAX_ELEMENTS) {
                        truncated = true
                        break
                    }
                    traverse(node.getChild(i), nextAncestor)
                }
            }

            traverse(root, null)
        }

        return ElementTable(
            tableId = tableId,
            frameSeq = frameSeq,
            width = frameWidth,
            height = frameHeight,
            appName = activeApp,
            packageName = activePkg,
            elements = elementsMap,
            truncated = truncated
        )
    }

    /**
     * Execute a single Freefall command in Background or Drive mode.
     * Hard-refuses all mutating commands in Guide / Dry-run modes (defense in depth).
     */
    suspend fun executeCommand(
        command: Command,
        mode: InputMode,
        privatePackage: String?
    ): ExecutionOutcome {
        if (mode == InputMode.GUIDE || mode == InputMode.DRY_RUN) {
            return ExecutionOutcome(ok = false, detail = "Executor refused acting command in ${mode.label} mode")
        }

        return when (command.verb) {
            "el_press" -> {
                val id = command.elementId ?: return ExecutionOutcome(false, "Missing element id")
                val expected = command.element
                val node = cachedNodes[id]
                if (node == null || !refreshAndVerifyNode(node, expected)) {
                    return ExecutionOutcome(false, "stale_target: element #$id changed before pressing", staleTarget = true)
                }
                val clicked = performSemanticClick(node)
                if (clicked) {
                    ExecutionOutcome(true, "Clicked #$id")
                } else if (mode == InputMode.DRIVE && expected != null) {
                    val ok = dispatchTap(expected.centerX, expected.centerY)
                    ExecutionOutcome(ok, if (ok) "Tapped #$id" else "Gesture tap failed")
                } else {
                    ExecutionOutcome(false, "Accessibility click on #$id was rejected (switch to Drive mode for raw tap)")
                }
            }

            "el_focus" -> {
                val id = command.elementId ?: return ExecutionOutcome(false, "Missing element id")
                val node = cachedNodes[id] ?: return ExecutionOutcome(false, "stale_target", staleTarget = true)
                val ok = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                ExecutionOutcome(ok, if (ok) "Focused #$id" else "Could not focus #$id")
            }

            "el_type" -> {
                val id = command.elementId ?: return ExecutionOutcome(false, "Missing element id")
                val text = command.textArg ?: return ExecutionOutcome(false, "Missing text")
                val expected = command.element
                val node = cachedNodes[id]
                if (node == null || !refreshAndVerifyNode(node, expected)) {
                    return ExecutionOutcome(false, "stale_target: field #$id changed before typing", staleTarget = true)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val ok = setNodeText(node, text)
                ExecutionOutcome(ok, if (ok) "Typed into #$id" else "Could not set text on #$id")
            }

            "type" -> {
                val text = command.textArg ?: return ExecutionOutcome(false, "Missing text")
                val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused == null || !focused.isEditable) {
                    return ExecutionOutcome(false, "No editable field currently has keyboard focus")
                }
                val ok = setNodeText(focused, text)
                ExecutionOutcome(ok, if (ok) "Typed into focused field" else "Failed to enter text")
            }

            "click", "double", "longpress" -> {
                val x = command.args["x"] as? Int ?: return ExecutionOutcome(false, "Missing X")
                val y = command.args["y"] as? Int ?: return ExecutionOutcome(false, "Missing Y")
                if (mode == InputMode.BACKGROUND) {
                    // In Background mode, resolve pixel to cached accessibility node rather than raw touch
                    val matched = findCachedNodeAt(x, y)
                        ?: return ExecutionOutcome(false, "Background mode found no Accessibility control at ($x,$y); use #N or Drive mode")
                    val ok = if (command.verb == "longpress") {
                        matched.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                    } else {
                        performSemanticClick(matched)
                    }
                    ExecutionOutcome(ok, if (ok) "Activated control at ($x,$y)" else "Control refused click")
                } else {
                    val ok = when (command.verb) {
                        "longpress" -> dispatchTap(x, y, durationMs = 650L)
                        "double" -> dispatchTap(x, y) && run { kotlinx.coroutines.delay(90); dispatchTap(x, y) }
                        else -> dispatchTap(x, y)
                    }
                    ExecutionOutcome(ok, if (ok) "Dispatched ${command.verb} at ($x,$y)" else "Gesture failed")
                }
            }

            "drag" -> {
                if (mode == InputMode.BACKGROUND) {
                    return ExecutionOutcome(false, "Raw drag requires Drive mode")
                }
                val x1 = command.args["x1"] as? Int ?: 0
                val y1 = command.args["y1"] as? Int ?: 0
                val x2 = command.args["x2"] as? Int ?: 0
                val y2 = command.args["y2"] as? Int ?: 0
                val dur = (command.args["durationMs"] as? Int ?: 350).toLong()
                val ok = dispatchSwipe(x1, y1, x2, y2, dur)
                ExecutionOutcome(ok, if (ok) "Swiped ($x1,$y1)->($x2,$y2)" else "Swipe failed")
            }

            "scroll" -> {
                val x = command.args["x"] as? Int ?: 540
                val y = command.args["y"] as? Int ?: 1200
                val dx = command.args["dx"] as? Int ?: 0
                val dy = command.args["dy"] as? Int ?: 540
                if (mode == InputMode.BACKGROUND) {
                    val scrollable = findScrollableNode()
                        ?: return ExecutionOutcome(false, "No scrollable Accessibility container found")
                    val action = if (dy >= 0) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    val ok = scrollable.performAction(action)
                    ExecutionOutcome(ok, if (ok) "Scrolled container" else "Container refused scroll")
                } else {
                    // DY > 0 scrolls down toward content below => finger drags upward (y -> y - delta)
                    val (_, screenH) = getScreenMetrics()
                    val clampedDy = dy.coerceIn(-(screenH / 2), screenH / 2)
                    val clampedDx = dx.coerceIn(-400, 400)
                    val endX = (x - clampedDx).coerceIn(40, getScreenMetrics().first - 40)
                    val endY = (y - clampedDy).coerceIn(120, screenH - 120)
                    val ok = dispatchSwipe(x, y, endX, endY, durationMs = 320L)
                    ExecutionOutcome(ok, if (ok) "Scrolled by ($dx,$dy)" else "Scroll gesture failed")
                }
            }

            "press" -> {
                val combo = (command.args["combo"] as? String).orEmpty()
                executeKeyAction(combo)
            }

            "open" -> {
                val target = (command.args["target"] as? String).orEmpty()
                openTarget(target, privatePackage)
            }

            else -> ExecutionOutcome(false, "Unsupported command: ${command.verb}")
        }
    }

    private fun executeKeyAction(combo: String): ExecutionOutcome {
        val ok = when (combo) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents", "overview" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "power_dialog" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            "return", "enter" -> {
                val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else {
                    false
                }
            }
            "backspace", "delete" -> {
                val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && focused.isEditable) {
                    val cur = focused.text?.toString().orEmpty()
                    if (cur.isNotEmpty()) setNodeText(focused, cur.dropLast(1)) else true
                } else {
                    false
                }
            }
            else -> false
        }
        return ExecutionOutcome(ok, if (ok) "Pressed $combo" else "Key action '$combo' is not available here")
    }

    private fun openTarget(target: String, privatePackage: String?): ExecutionOutcome {
        val trimmed = target.trim()
        if (trimmed.startsWith("mailto:", ignoreCase = true)) {
            if (privatePackage != null) {
                return ExecutionOutcome(false, "Private mode refuses opening mail drafts outside the shared app.")
            }
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse(trimmed)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching {
                startActivity(intent)
                ExecutionOutcome(true, "Opened mail draft")
            }.getOrElse { ExecutionOutcome(false, "Could not open mail draft: ${it.message}") }
        }

        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (privatePackage != null) setPackage(privatePackage)
            }
            return runCatching {
                startActivity(intent)
                ExecutionOutcome(true, "Opened $trimmed")
            }.getOrElse { ExecutionOutcome(false, "Could not open URL: ${it.message}") }
        }

        // Resolve installed Android app by display label or package name
        val resolvedPkg = resolveInstalledPackage(trimmed)
            ?: return ExecutionOutcome(false, "Could not find installed app matching \"$trimmed\"")

        if (privatePackage != null && !resolvedPkg.equals(privatePackage, ignoreCase = true)) {
            return ExecutionOutcome(false, "Private mode allows opening only your selected app.")
        }

        val launchIntent = packageManager.getLaunchIntentForPackage(resolvedPkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return ExecutionOutcome(false, "App \"$trimmed\" has no launchable activity")

        return runCatching {
            startActivity(launchIntent)
            ExecutionOutcome(true, "Opened $trimmed")
        }.getOrElse { ExecutionOutcome(false, "Failed to launch $trimmed: ${it.message}") }
    }

    fun listLaunchableApps(): List<Pair<String, String>> {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = packageManager.queryIntentActivities(query, PackageManager.MATCH_ALL)
        return activities
            .mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == packageName) return@mapNotNull null
                val label = ri.loadLabel(packageManager)?.toString()?.trim() ?: pkg
                label to pkg
            }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    private fun resolveInstalledPackage(queryName: String): String? {
        val q = queryName.trim().lowercase()
        val apps = listLaunchableApps()
        // Exact label or package match first
        apps.firstOrNull { it.first.lowercase() == q || it.second.lowercase() == q }?.let { return it.second }
        // Common Korean/English aliases
        val alias = when (q) {
            "설정", "system settings" -> "settings"
            "유튜브" -> "youtube"
            "크롬", "브라우저" -> "chrome"
            "카카오톡", "카톡" -> "kakaotalk"
            "네이버" -> "naver"
            "지도", "구글 지도" -> "maps"
            "메시지", "문자" -> "messages"
            "전화" -> "phone"
            "카메라" -> "camera"
            "갤러리", "사진" -> "photos"
            "계산기" -> "calculator"
            "시계", "알람" -> "clock"
            "캘린더", "달력" -> "calendar"
            "메모", "노트" -> "notes"
            else -> q
        }
        apps.firstOrNull { it.first.lowercase() == alias }?.let { return it.second }
        val prefixMatches = apps.filter { it.first.lowercase().startsWith(alias) || it.second.lowercase().contains(alias) }
        return if (prefixMatches.size == 1) prefixMatches.first().second else prefixMatches.firstOrNull()?.second
    }

    private fun setNodeText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun performSemanticClick(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        repeat(4) {
            if (cur == null) return false
            if (cur!!.isClickable && cur!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            cur = cur!!.parent
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun refreshAndVerifyNode(node: AccessibilityNodeInfo, expected: UiElement?): Boolean {
        if (!node.refresh()) return false
        if (!node.isVisibleToUser || !node.isEnabled) return false
        if (expected == null) return true
        val r = Rect()
        node.getBoundsInScreen(r)
        val dx = abs(r.centerX() - expected.centerX)
        val dy = abs(r.centerY() - expected.centerY)
        return dx <= 80 && dy <= 80
    }

    private fun findCachedNodeAt(x: Int, y: Int): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        val r = Rect()
        for (node in cachedNodes.values) {
            node.getBoundsInScreen(r)
            if (r.contains(x, y)) {
                val area = r.width().toLong() * r.height().toLong()
                if (area < bestArea) {
                    bestArea = area
                    best = node
                }
            }
        }
        return best
    }

    private fun findScrollableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (n.isScrollable && n.isVisibleToUser) return n
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private suspend fun dispatchTap(x: Int, y: Int, durationMs: Long = 60L): Boolean =
        suspendCancellableCoroutine { cont ->
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val started = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!started && cont.isActive) cont.resume(false)
        }

    private suspend fun dispatchSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            val path = Path().apply {
                moveTo(x1.toFloat(), y1.toFloat())
                lineTo(x2.toFloat(), y2.toFloat())
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 2000L))
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val started = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!started && cont.isActive) cont.resume(false)
        }

    private sealed class ScreenshotCaptureResult {
        data class Success(val bitmap: Bitmap) : ScreenshotCaptureResult()
        data class Failure(val errorCode: Int, val errorName: String) : ScreenshotCaptureResult()
    }

    /**
     * Android 11–16+ safe `AccessibilityService.takeScreenshot()` wrapper:
     * - Uses `Display.DEFAULT_DISPLAY` directly (avoids Android 16+ service-context display crashes)
     * - Serialized via `screenshotMutex` with minimum interval guard (1000..10000ms, default 1500ms)
     * - Logs every `onFailure(errorCode)` with constant name
     * - Retries once after interval wait (no exponential backoff) on `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`
     * - Guarantees immediate `hardwareBuffer.close()` and hardware `Bitmap.recycle()` in `try/finally`
     */
    private suspend fun takeScreenshotApi30(minIntervalMs: Long = 1_500L): ScreenshotCaptureResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotCaptureResult.Failure(-1, "API_BELOW_30")
        }
        val safeMinGap = minIntervalMs.coerceIn(1_000L, 10_000L)
        return screenshotMutex.withLock {
            val elapsed = System.currentTimeMillis() - lastScreenshotAttemptMs
            if (lastScreenshotAttemptMs > 0L && elapsed in 0 until safeMinGap) {
                delay(safeMinGap - elapsed)
            }
            val first = captureOnceApi30()
            if (first is ScreenshotCaptureResult.Failure &&
                first.errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
            ) {
                Log.w(TAG, "takeScreenshot interval too short; waiting ${safeMinGap}ms before single retry")
                delay(safeMinGap)
                return@withLock captureOnceApi30()
            }
            first
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureOnceApi30(): ScreenshotCaptureResult {
        lastScreenshotAttemptMs = System.currentTimeMillis()
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val softwareBitmap = try {
                                val hwBmp = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                                if (hwBmp != null) {
                                    try {
                                        hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                    } finally {
                                        if (!hwBmp.isRecycled) hwBmp.recycle()
                                    }
                                } else {
                                    null
                                }
                            } catch (t: Throwable) {
                                Log.e(TAG, "Failed to copy screenshot hardware buffer: ${t.message}")
                                null
                            } finally {
                                runCatching { screenshot.hardwareBuffer.close() }
                            }

                            if (!cont.isActive) {
                                if (softwareBitmap != null && !softwareBitmap.isRecycled) {
                                    softwareBitmap.recycle()
                                }
                                return
                            }
                            if (softwareBitmap != null) {
                                cont.resume(ScreenshotCaptureResult.Success(softwareBitmap))
                            } else {
                                cont.resume(ScreenshotCaptureResult.Failure(-2, "HARDWARE_BUFFER_COPY_FAILED"))
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            val name = mapScreenshotErrorCode(errorCode)
                            Log.w(TAG, "takeScreenshot onFailure: code=$errorCode ($name)")
                            if (cont.isActive) {
                                cont.resume(ScreenshotCaptureResult.Failure(errorCode, name))
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                Log.e(TAG, "takeScreenshot threw exception: ${t.message}")
                if (cont.isActive) {
                    cont.resume(ScreenshotCaptureResult.Failure(-3, t.javaClass.simpleName))
                }
            }
        }
    }

    private fun mapScreenshotErrorCode(errorCode: Int): String = when (errorCode) {
        ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR"
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS"
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT"
        ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY"
        ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "ERROR_TAKE_SCREENSHOT_INVALID_WINDOW"
        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "ERROR_TAKE_SCREENSHOT_SECURE_WINDOW"
        else -> "UNKNOWN_ERROR_$errorCode"
    }

    private fun computeQuickHash(bmp: Bitmap): Long {
        val sample = Bitmap.createScaledBitmap(bmp, 16, 16, true)
        try {
            var hash = 1125899906842597L
            for (y in 0 until 16) {
                for (x in 0 until 16) {
                    val px = sample.getPixel(x, y)
                    val luma = ((Color.red(px) * 3 + Color.green(px) * 6 + Color.blue(px)) / 10) shr 4
                    hash = hash * 31L + luma
                }
            }
            return hash
        } finally {
            if (!sample.isRecycled) sample.recycle()
        }
    }

    private fun mapClassToRole(node: AccessibilityNodeInfo): String {
        if (node.isPassword) return "password"
        val cls = node.className?.toString()?.substringAfterLast('.')?.lowercase().orEmpty()
        return when {
            node.isEditable || "edittext" in cls -> "textfield"
            "checkbox" in cls -> "checkbox"
            "switch" in cls || "togglebutton" in cls -> "switch"
            "radiobutton" in cls -> "radio"
            "seekbar" in cls || "slider" in cls -> "slider"
            "button" in cls -> "button"
            "tab" in cls -> "tab"
            "spinner" in cls -> "combobox"
            "recyclerview" in cls || "listview" in cls -> "list"
            node.isClickable -> "button"
            "textview" in cls -> "text"
            else -> cls.ifBlank { "element" }
        }
    }

    private fun collectDialogText(root: AccessibilityNodeInfo): String? {
        val parts = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || parts.size >= 6) return
            val t = n.text?.toString()?.trim()
            if (!t.isNullOrEmpty() && !n.isPassword && !n.isClickable) {
                parts.add(t.take(80))
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        return parts.joinToString(" ").take(180).ifBlank { null }
    }

    private fun AccessibilityWindowInfo.boundsInScreenWidth(): Int {
        val r = Rect()
        getBoundsInScreen(r)
        return r.width()
    }

    private fun AccessibilityWindowInfo.boundsInScreenHeight(): Int {
        val r = Rect()
        getBoundsInScreen(r)
        return r.height()
    }

    private fun resolveAppLabel(pkg: String): String =
        runCatching {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(pkg)

    private fun clearCachedNodes() {
        cachedNodes.clear()
        cachedTableId = ""
    }

    companion object {
        private const val TAG = "FreefallAccessibility"

        @Volatile
        var instance: FreefallAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }
}
