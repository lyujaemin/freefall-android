package com.freefall.android.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.freefall.android.FreefallController
import com.freefall.android.R
import com.freefall.android.core.brain.OverlayDrawing
import com.freefall.android.core.brain.PendingConfirmation
import com.freefall.android.core.model.BuddyState
import com.freefall.android.core.model.FlightSpeed
import com.freefall.android.core.model.InputMode
import com.freefall.android.macro.model.DryRunOverlayTarget
import com.freefall.android.macro.model.HybridMacroState
import com.freefall.android.ui.MainActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Foreground Service managing Freefall's floating system overlays on Android:
 * 1. Non-touchable full-screen companion, Guide ink & Dry-Run target canvas (`FreefallCanvasView`)
 * 2. Draggable floating Companion Pill (live status, Mic push-to-talk, one-tap Stop, expand Command Box)
 * 3. Always-visible Confirmation Pill (renders even when companion is hidden; stays until answered)
 * 4. Written Answer Card with Copy / Insert / Close buttons
 * 5. Minimizable Floating Hybrid Macro Control Bar (Start/Pause, Stop, Anchor capture, Dry-Run toggle)
 */
class FreefallOverlayService : Service() {

    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density by lazy { resources.displayMetrics.density }

    private var canvasView: FreefallCanvasView? = null
    private var pillContainer: LinearLayout? = null
    private var pillStatusDot: View? = null
    private var pillLabelView: TextView? = null
    private var pillStopBtn: TextView? = null
    private var pillMicBtn: TextView? = null
    private var pillParams: WindowManager.LayoutParams? = null

    private var macroPanelContainer: LinearLayout? = null
    private var macroMiniRow: LinearLayout? = null
    private var macroExpandedPanel: LinearLayout? = null
    private var macroStateDot: View? = null
    private var macroMiniText: TextView? = null
    private var macroHeaderText: TextView? = null
    private var macroStartPauseBtn: TextView? = null
    private var macroDryRunBtn: TextView? = null
    private var macroMinimized: Boolean = false
    private var macroState: HybridMacroState = HybridMacroState.IDLE
    private var macroDryRun: Boolean = false

    private var commandBoxView: View? = null
    private var confirmOverlayView: View? = null
    private var answerOverlayView: View? = null
    private var pendingConfirmDeferred: CompletableDeferred<Boolean>? = null
    private var confirmCountdownRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        instance = this
        _isRunning.value = true
        ensureNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Freefall ready"))
        if (Settings.canDrawOverlays(this)) {
            attachCanvasOverlay()
            attachFloatingPill()
            if (_macroControlsVisible.value) {
                attachMacroControlsOverlay()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_TASK -> FreefallController.instanceOrNull()?.stopAll("Stopped from notification")
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_COMMAND_BOX -> mainHandler.post { toggleCommandBox() }
            ACTION_SHOW_MACRO_CONTROLS -> mainHandler.post { setMacroControlsVisible(true) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        cancelConfirmation()
        dismissCommandBox()
        dismissAnswerCard()
        detachMacroControlsOverlay()
        detachView(pillContainer)
        detachView(canvasView)
        pillContainer = null
        canvasView = null
        instance = null
        _isRunning.value = false
        super.onDestroy()
    }

    fun updateCompanionState(state: BuddyState, label: String) {
        mainHandler.post {
            canvasView?.updateState(state, label)
            val isActive = state in setOf(BuddyState.THINKING, BuddyState.WORKING, BuddyState.LISTENING, BuddyState.WAITING)
            pillStopBtn?.visibility = if (isActive) View.VISIBLE else View.GONE
            pillLabelView?.text = label.ifBlank { state.word.ifBlank { "Freefall" } }.take(22)
            pillStatusDot?.background = roundedBg(
                when (state) {
                    BuddyState.WAITING, BuddyState.PAUSED -> Color.rgb(0xF2, 0xA6, 0x00)
                    BuddyState.ERROR -> Color.rgb(0xE3, 0x36, 0x5A)
                    BuddyState.DONE -> Color.rgb(0x1F, 0xA9, 0x71)
                    else -> Color.rgb(0xFF, 0x62, 0x33)
                },
                radiusDp = 6f
            )
            val notifText = if (isActive) "${state.word}: ${label.take(40)}" else "Freefall Companion active"
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(notifText))
        }
    }

    fun updateSettings(companionVisible: Boolean, speed: FlightSpeed) {
        mainHandler.post {
            canvasView?.setCompanionVisibility(companionVisible)
            canvasView?.setFlightSpeed(speed)
        }
    }

    fun flyCompanionTo(x: Int, y: Int, label: String, state: BuddyState) {
        mainHandler.post {
            canvasView?.flyTo(x, y, label, state)
        }
    }

    fun updateMicLevel(level: Float) {
        mainHandler.post { canvasView?.updateMicLevel(level) }
    }

    fun showSayBubble(text: String) {
        mainHandler.post { canvasView?.showSayBubble(text) }
    }

    fun addDrawing(drawing: OverlayDrawing) {
        mainHandler.post { canvasView?.addOrReplaceDrawing(drawing) }
    }

    fun eraseDrawing(id: String) {
        mainHandler.post { canvasView?.eraseDrawing(id) }
    }

    fun clearDrawings() {
        mainHandler.post { canvasView?.clearDrawings() }
    }

    /**
     * Always-drawn confirmation pill (v0.4.0: drawn even with companion hidden, stays on screen
     * until answered; fail-closed on timeout or cancel; 450ms settle-delay before Now activates).
     */
    suspend fun showConfirmationPill(req: PendingConfirmation): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingConfirmDeferred?.complete(false)
        pendingConfirmDeferred = deferred

        mainHandler.post {
            dismissConfirmViewOnly()
            if (!Settings.canDrawOverlays(this)) {
                deferred.complete(false)
                return@post
            }

            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(Color.argb(248, 24, 26, 33), radiusDp = 16f, strokeColor = Color.rgb(0xF2, 0xA6, 0x00))
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }

            val header = TextView(this).apply {
                text = if (req.alwaysAsk) "Always-ask safety confirmation" else "Confirm action"
                setTextColor(Color.rgb(0xFF, 0xBB, 0x2E))
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
            }
            val cmdText = TextView(this).apply {
                text = req.commandSummary
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(4), 0, dp(2))
            }
            val reasonText = TextView(this).apply {
                text = req.reason
                setTextColor(Color.rgb(0xA4, 0xA9, 0xB5))
                textSize = 12f
            }
            val countdownView = TextView(this).apply {
                text = "Auto-cancel in ${req.timeoutSec}s"
                setTextColor(Color.rgb(0x93, 0x9A, 0xA7))
                textSize = 11f
                setPadding(0, dp(6), 0, dp(10))
            }

            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val cancelBtn = Button(this).apply {
                text = "Cancel"
                setTextColor(Color.WHITE)
                background = roundedBg(Color.rgb(0x34, 0x38, 0x46), radiusDp = 8f)
                setOnClickListener {
                    dismissConfirmViewOnly()
                    if (!deferred.isCompleted) deferred.complete(false)
                }
            }
            val nowBtn = Button(this).apply {
                text = "Allow Now"
                isEnabled = false
                alpha = 0.45f
                setTextColor(Color.WHITE)
                background = roundedBg(Color.rgb(0xFF, 0x62, 0x33), radiusDp = 8f)
                setOnClickListener {
                    dismissConfirmViewOnly()
                    if (!deferred.isCompleted) deferred.complete(true)
                }
            }
            // v0.4.0 settle-delay arming so accidental tap never approves immediately
            mainHandler.postDelayed({
                nowBtn.isEnabled = true
                nowBtn.alpha = 1f
            }, 450L)

            val spacer = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(10), 1) }
            btnRow.addView(cancelBtn)
            btnRow.addView(spacer)
            btnRow.addView(nowBtn)

            root.addView(header)
            root.addView(cmdText)
            root.addView(reasonText)
            root.addView(countdownView)
            root.addView(btnRow)

            val lp = WindowManager.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.90f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(64)
            }

            runCatching { wm.addView(root, lp) }.onSuccess {
                confirmOverlayView = root
            }.onFailure {
                if (!deferred.isCompleted) deferred.complete(false)
                return@post
            }

            var remaining = req.timeoutSec
            val ticker = object : Runnable {
                override fun run() {
                    if (deferred.isCompleted) return
                    remaining--
                    if (remaining <= 0) {
                        dismissConfirmViewOnly()
                        deferred.complete(false)
                    } else {
                        countdownView.text = "Auto-cancel in ${remaining}s"
                        mainHandler.postDelayed(this, 1000L)
                    }
                }
            }
            confirmCountdownRunnable = ticker
            mainHandler.postDelayed(ticker, 1000L)
        }

        return deferred.await()
    }

    fun cancelConfirmation() {
        mainHandler.post {
            dismissConfirmViewOnly()
            pendingConfirmDeferred?.complete(false)
            pendingConfirmDeferred = null
        }
    }

    /**
     * Render Freefall v0.4.0's streaming written Answer Card on screen with Copy, Insert, Close.
     */
    fun showAnswerCard(markdown: String) {
        mainHandler.post {
            dismissAnswerCard()
            if (!Settings.canDrawOverlays(this)) return@post

            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(Color.argb(248, 24, 26, 33), radiusDp = 16f, strokeColor = Color.argb(70, 255, 255, 255))
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }

            val title = TextView(this).apply {
                text = "Freefall Answer"
                setTextColor(Color.rgb(0xFF, 0x8F, 0x61))
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
            }
            val scroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(220)
                )
            }
            val body = TextView(this).apply {
                text = markdown
                setTextColor(Color.rgb(0xF3, 0xF4, 0xF7))
                textSize = 13.5f
                setPadding(0, dp(8), 0, dp(8))
            }
            scroll.addView(body)

            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(8), 0, 0)
            }
            val copyBtn = Button(this).apply {
                text = "Copy"
                setTextColor(Color.WHITE)
                background = roundedBg(Color.rgb(0x34, 0x38, 0x46), radiusDp = 8f)
                setOnClickListener {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Freefall Answer", markdown))
                    text = "Copied"
                }
            }
            val insertBtn = Button(this).apply {
                text = "Insert"
                setTextColor(Color.WHITE)
                background = roundedBg(Color.rgb(0x5E, 0x9B, 0xFF), radiusDp = 8f)
                setOnClickListener {
                    val singleLine = markdown.replace(Regex("\\s+"), " ").trim().take(1200)
                    dismissAnswerCard()
                    if (singleLine.isNotEmpty()) {
                        FreefallController.instanceOrNull()?.submitRequest("type \"$singleLine\"")
                    }
                }
            }
            val closeBtn = Button(this).apply {
                text = "Close"
                setTextColor(Color.WHITE)
                background = roundedBg(Color.rgb(0xFF, 0x62, 0x33), radiusDp = 8f)
                setOnClickListener { dismissAnswerCard() }
            }

            actions.addView(copyBtn)
            actions.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
            actions.addView(insertBtn)
            actions.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
            actions.addView(closeBtn)

            root.addView(title)
            root.addView(scroll)
            root.addView(actions)

            val lp = WindowManager.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.92f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(96)
            }
            runCatching { wm.addView(root, lp) }.onSuccess { answerOverlayView = root }
        }
    }

    fun dismissAnswerCard() {
        detachView(answerOverlayView)
        answerOverlayView = null
    }

    private fun attachCanvasOverlay() {
        val view = FreefallCanvasView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        runCatching { wm.addView(view, lp) }.onSuccess { canvasView = view }
    }

    private fun attachFloatingPill() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.argb(238, 21, 23, 28), radiusDp = 22f, strokeColor = Color.argb(70, 255, 255, 255))
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }

        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) }
            background = roundedBg(Color.rgb(0xFF, 0x62, 0x33), radiusDp = 5f)
        }
        val label = TextView(this).apply {
            text = "Freefall"
            setTextColor(Color.WHITE)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener { toggleCommandBox() }
        }
        val mic = TextView(this).apply {
            text = "  Mic  "
            setTextColor(Color.rgb(0xFF, 0x8F, 0x61))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener { FreefallController.instanceOrNull()?.togglePushToTalk() }
        }
        val stop = TextView(this).apply {
            text = " Stop "
            visibility = View.GONE
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(Color.rgb(0xE3, 0x36, 0x5A), radiusDp = 10f)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            setOnClickListener { FreefallController.instanceOrNull()?.stopAll("Stopped from pill") }
        }

        container.addView(dot)
        container.addView(label)
        container.addView(mic)
        container.addView(stop)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(140)
        }

        // Smooth drag-to-reposition pill anywhere on screen
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        container.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = lp.x
                    initY = lp.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (ev.rawY - touchY).toInt()
                    if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) {
                        moved = true
                        lp.x = initX + dx
                        lp.y = initY + dy
                        runCatching { wm.updateViewLayout(container, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleCommandBox()
                    true
                }
                else -> false
            }
        }

        runCatching { wm.addView(container, lp) }.onSuccess {
            pillContainer = container
            pillStatusDot = dot
            pillLabelView = label
            pillMicBtn = mic
            pillStopBtn = stop
            pillParams = lp
        }
    }

    private fun toggleCommandBox() {
        if (commandBoxView != null) {
            dismissCommandBox()
            return
        }
        if (!Settings.canDrawOverlays(this)) return

        val controller = FreefallController.instanceOrNull()
        val currentMode = controller?.settings?.value?.mode ?: InputMode.BACKGROUND

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.argb(250, 22, 24, 31), radiusDp = 16f, strokeColor = Color.argb(80, 255, 255, 255))
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Ask Freefall (${currentMode.label})"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val close = TextView(this).apply {
            text = "✕"
            setTextColor(Color.rgb(0xA4, 0xA9, 0xB5))
            textSize = 16f
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener { dismissCommandBox() }
        }
        headerRow.addView(title)
        headerRow.addView(close)

        val input = EditText(this).apply {
            hint = "Tell Freefall what to do (e.g. \"scroll down\", \"open YouTube\")..."
            setHintTextColor(Color.rgb(0x88, 0x90, 0x9E))
            setTextColor(Color.WHITE)
            background = roundedBg(Color.rgb(0x15, 0x17, 0x1C), radiusDp = 10f, strokeColor = Color.argb(55, 255, 255, 255))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        }

        fun submitInput() {
            val text = input.text.toString().trim()
            if (text.isNotEmpty()) {
                dismissCommandBox()
                controller?.submitRequest(text)
            }
        }

        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitInput()
                true
            } else false
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val voiceBtn = Button(this).apply {
            text = "Talk"
            setTextColor(Color.WHITE)
            background = roundedBg(Color.rgb(0x34, 0x38, 0x46), radiusDp = 8f)
            setOnClickListener {
                dismissCommandBox()
                controller?.togglePushToTalk()
            }
        }
        val runBtn = Button(this).apply {
            text = "Run"
            setTextColor(Color.WHITE)
            background = roundedBg(Color.rgb(0xFF, 0x62, 0x33), radiusDp = 8f)
            setOnClickListener { submitInput() }
        }
        btnRow.addView(voiceBtn)
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        btnRow.addView(runBtn)

        root.addView(headerRow)
        root.addView(input)
        root.addView(btnRow)

        val lp = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(90)
        }
        runCatching { wm.addView(root, lp) }.onSuccess {
            commandBoxView = root
            input.requestFocus()
        }
    }

    fun showDryRunTarget(target: DryRunOverlayTarget) {
        mainHandler.post { canvasView?.showDryRunTarget(target) }
    }

    fun clearDryRunTargets() {
        mainHandler.post { canvasView?.clearDryRunTargets() }
    }

    fun setMacroControlsVisible(visible: Boolean) {
        _macroControlsVisible.value = visible
        mainHandler.post {
            if (visible) {
                if (macroPanelContainer == null && Settings.canDrawOverlays(this)) {
                    attachMacroControlsOverlay()
                }
                refreshMacroControlsUi()
            } else {
                detachMacroControlsOverlay()
            }
        }
    }

    fun updateMacroStatus(state: HybridMacroState, detail: String, dryRun: Boolean) {
        macroState = state
        macroDryRun = dryRun
        mainHandler.post {
            refreshMacroControlsUi()
            if (state != HybridMacroState.IDLE) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                val suffix = if (dryRun) " [DRY-RUN]" else ""
                nm.notify(NOTIF_ID, buildNotification("Macro ${state.label}$suffix: ${detail.take(36)}"))
            }
        }
    }

    private fun attachMacroControlsOverlay() {
        if (macroPanelContainer != null || !Settings.canDrawOverlays(this)) return

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(
                Color.argb(242, 18, 20, 27),
                radiusDp = 16f,
                strokeColor = Color.argb(95, 255, 143, 97)
            )
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        // Minimized pill row (tap to expand)
        val miniRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = if (macroMinimized) View.VISIBLE else View.GONE
        }
        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(6) }
            background = roundedBg(Color.rgb(0x1F, 0xA9, 0x71), radiusDp = 5f)
        }
        val miniText = TextView(this).apply {
            text = "Macro ▸"
            setTextColor(Color.WHITE)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(2), dp(2), dp(4), dp(2))
        }
        miniRow.addView(dot)
        miniRow.addView(miniText)

        // Expanded compact control panel
        val expanded = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (macroMinimized) View.GONE else View.VISIBLE
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        val headerText = TextView(this).apply {
            text = "Macro: Idle"
            setTextColor(Color.rgb(0xF3, 0xF4, 0xF7))
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val minBtn = TextView(this).apply {
            text = " − "
            setTextColor(Color.rgb(0xA4, 0xA9, 0xB5))
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(1), dp(4), dp(1))
            setOnClickListener {
                macroMinimized = true
                refreshMacroControlsUi()
            }
        }
        val closeBtn = TextView(this).apply {
            text = " ✕ "
            setTextColor(Color.rgb(0xA4, 0xA9, 0xB5))
            textSize = 12f
            setPadding(dp(4), dp(1), dp(2), dp(1))
            setOnClickListener { setMacroControlsVisible(false) }
        }
        headerRow.addView(headerText)
        headerRow.addView(minBtn)
        headerRow.addView(closeBtn)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun makeActionChip(label: String, bgColor: Int, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(bgColor, radiusDp = 8f)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setOnClickListener { onClick() }
        }

        val startPauseBtn = makeActionChip("Start", Color.rgb(0x1F, 0xA9, 0x71)) {
            val ctrl = FreefallController.instanceOrNull() ?: return@makeActionChip
            when (ctrl.macroEngine.state.value) {
                HybridMacroState.IDLE, HybridMacroState.HALTED_CIRCUIT_BREAKER -> ctrl.macroEngine.startMacro()
                HybridMacroState.PAUSED -> ctrl.macroEngine.resumeMacro()
                else -> ctrl.macroEngine.pauseMacro("Paused from floating bar")
            }
        }
        val stopBtn = makeActionChip("Stop", Color.rgb(0xE3, 0x36, 0x5A)) {
            FreefallController.instanceOrNull()?.macroEngine?.stopMacro("Stopped from floating bar")
        }
        val anchorBtn = makeActionChip("Anchor", Color.rgb(0x5E, 0x9B, 0xFF)) {
            FreefallController.instanceOrNull()?.captureAnchorFromFloatingBar()
        }
        val dryRunBtn = makeActionChip("Dry", Color.rgb(0x34, 0x38, 0x46)) {
            val ctrl = FreefallController.instanceOrNull() ?: return@makeActionChip
            val next = !ctrl.macroRepository.snapshot.value.aiSettings.dryRunMode
            ctrl.macroEngine.setDryRunMode(next)
        }

        btnRow.addView(startPauseBtn)
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(5), 1) })
        btnRow.addView(stopBtn)
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(5), 1) })
        btnRow.addView(anchorBtn)
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(5), 1) })
        btnRow.addView(dryRunBtn)

        expanded.addView(headerRow)
        expanded.addView(btnRow)

        root.addView(miniRow)
        root.addView(expanded)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(210)
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        root.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = lp.x
                    initY = lp.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (ev.rawY - touchY).toInt()
                    if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) {
                        moved = true
                        lp.x = initX + dx
                        lp.y = initY + dy
                        runCatching { wm.updateViewLayout(root, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && macroMinimized) {
                        v.performClick()
                        macroMinimized = false
                        refreshMacroControlsUi()
                    }
                    true
                }
                else -> false
            }
        }

        runCatching { wm.addView(root, lp) }.onSuccess {
            macroPanelContainer = root
            macroMiniRow = miniRow
            macroExpandedPanel = expanded
            macroStateDot = dot
            macroMiniText = miniText
            macroHeaderText = headerText
            macroStartPauseBtn = startPauseBtn
            macroDryRunBtn = dryRunBtn
            refreshMacroControlsUi()
        }
    }

    private fun refreshMacroControlsUi() {
        macroMiniRow?.visibility = if (macroMinimized) View.VISIBLE else View.GONE
        macroExpandedPanel?.visibility = if (macroMinimized) View.GONE else View.VISIBLE

        val dotColor = when (macroState) {
            HybridMacroState.RUNNING_MACRO -> Color.rgb(0x1F, 0xA9, 0x71)
            HybridMacroState.RESOLVING_POPUP_CACHE -> Color.rgb(0x38, 0xC9, 0x8B)
            HybridMacroState.RESOLVING_POPUP_AI, HybridMacroState.LEARNING_MACRO -> Color.rgb(0xFF, 0x62, 0x33)
            HybridMacroState.DETECTING_ANOMALY, HybridMacroState.VERIFYING_RECOVERY, HybridMacroState.CAPTURING_ANCHOR -> Color.rgb(0x5E, 0x9B, 0xFF)
            HybridMacroState.PAUSED -> Color.rgb(0xF2, 0xA6, 0x00)
            HybridMacroState.HALTED_CIRCUIT_BREAKER -> Color.rgb(0xE3, 0x36, 0x5A)
            HybridMacroState.IDLE -> Color.rgb(0x88, 0x90, 0x9E)
        }
        macroStateDot?.background = roundedBg(dotColor, radiusDp = 5f)
        val dryBadge = if (macroDryRun) " [DRY]" else ""
        val shortName = when (macroState) {
            HybridMacroState.RUNNING_MACRO -> "0원"
            HybridMacroState.RESOLVING_POPUP_CACHE -> "Cache"
            HybridMacroState.RESOLVING_POPUP_AI -> "AI"
            HybridMacroState.DETECTING_ANOMALY -> "Check"
            HybridMacroState.VERIFYING_RECOVERY -> "Verify"
            HybridMacroState.PAUSED -> "Pause"
            HybridMacroState.HALTED_CIRCUIT_BREAKER -> "HALT"
            HybridMacroState.LEARNING_MACRO -> "Learn"
            HybridMacroState.CAPTURING_ANCHOR -> "Anchor"
            HybridMacroState.IDLE -> "Idle"
        }
        macroMiniText?.text = "M:$shortName$dryBadge ▸"
        macroHeaderText?.text = "Macro: ${macroState.label}$dryBadge"

        val isRunningNow = macroState !in setOf(
            HybridMacroState.IDLE,
            HybridMacroState.PAUSED,
            HybridMacroState.HALTED_CIRCUIT_BREAKER
        )
        macroStartPauseBtn?.text = when {
            isRunningNow -> "Pause"
            macroState == HybridMacroState.PAUSED -> "Resume"
            else -> "Start"
        }
        macroStartPauseBtn?.background = roundedBg(
            if (isRunningNow) Color.rgb(0xF2, 0xA6, 0x00) else Color.rgb(0x1F, 0xA9, 0x71),
            radiusDp = 8f
        )
        macroDryRunBtn?.text = if (macroDryRun) "Dry:ON" else "Dry"
        macroDryRunBtn?.background = roundedBg(
            if (macroDryRun) Color.rgb(0xFF, 0x62, 0x33) else Color.rgb(0x34, 0x38, 0x46),
            radiusDp = 8f
        )
    }

    private fun detachMacroControlsOverlay() {
        detachView(macroPanelContainer)
        macroPanelContainer = null
        macroMiniRow = null
        macroExpandedPanel = null
        macroStateDot = null
        macroMiniText = null
        macroHeaderText = null
        macroStartPauseBtn = null
        macroDryRunBtn = null
    }

    private fun dismissCommandBox() {
        detachView(commandBoxView)
        commandBoxView = null
    }

    private fun dismissConfirmViewOnly() {
        confirmCountdownRunnable?.let { mainHandler.removeCallbacks(it) }
        confirmCountdownRunnable = null
        detachView(confirmOverlayView)
        confirmOverlayView = null
    }

    private fun detachView(v: View?) {
        if (v != null) {
            runCatching { wm.removeView(v) }
        }
    }

    private fun roundedBg(fillColor: Int, radiusDp: Float, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(fillColor)
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    private fun dp(value: Int): Int = (value * density).toInt()

    private fun ensureNotificationChannel() {
        ensureNotificationChannels(this)
    }

    private fun buildNotification(statusText: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPending = PendingIntent.getService(
            this, 1,
            Intent(this, FreefallOverlayService::class.java).setAction(ACTION_STOP_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val askPending = PendingIntent.getService(
            this, 2,
            Intent(this, FreefallOverlayService::class.java).setAction(ACTION_TOGGLE_COMMAND_BOX),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_freefall_tile)
            .setContentTitle("Freefall")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "Ask", askPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "freefall_companion"
        const val ALERT_CHANNEL_ID = "freefall_macro_alerts"
        const val NOTIF_ID = 4040
        const val ALERT_NOTIF_ID = 4045
        const val ACTION_STOP_TASK = "com.freefall.android.STOP_TASK"
        const val ACTION_STOP_SERVICE = "com.freefall.android.STOP_SERVICE"
        const val ACTION_TOGGLE_COMMAND_BOX = "com.freefall.android.TOGGLE_COMMAND_BOX"
        const val ACTION_SHOW_MACRO_CONTROLS = "com.freefall.android.SHOW_MACRO_CONTROLS"

        @Volatile
        var instance: FreefallOverlayService? = null
            private set

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _macroControlsVisible = MutableStateFlow(false)
        val macroControlsVisible: StateFlow<Boolean> = _macroControlsVisible.asStateFlow()

        fun ensureNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                val companionCh = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.notification_channel_desc)
                }
                val alertCh = NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "Freefall Macro Safety Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "High-priority alerts for Circuit Breaker halts, safety ABORTs, and Accessibility interruptions"
                }
                nm.createNotificationChannel(companionCh)
                nm.createNotificationChannel(alertCh)
            }
        }

        fun postHighPriorityAlert(context: Context, title: String, message: String) {
            runCatching {
                ensureNotificationChannels(context)
                val openApp = PendingIntent.getActivity(
                    context,
                    11,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val notif = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_freefall_tile)
                    .setContentTitle(title)
                    .setContentText(message)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(openApp)
                    .build()
                val nm = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(ALERT_NOTIF_ID, notif)
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, FreefallOverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startWithMacroControls(context: Context) {
            _macroControlsVisible.value = true
            val existing = instance
            if (existing != null) {
                existing.setMacroControlsVisible(true)
                return
            }
            val intent = Intent(context, FreefallOverlayService::class.java).setAction(ACTION_SHOW_MACRO_CONTROLS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FreefallOverlayService::class.java))
        }
    }
}
