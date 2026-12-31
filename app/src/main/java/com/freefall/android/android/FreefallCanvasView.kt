package com.freefall.android.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import com.freefall.android.core.brain.OverlayDrawing
import com.freefall.android.core.model.BuddyState
import com.freefall.android.core.model.FlightSpeed
import com.freefall.android.macro.model.DryRunOverlayTarget
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen non-touchable overlay canvas faithfully modeling Freefall's `BuddyViews.swift`,
 * `Flight.swift`, and `DrawLayer.swift`:
 * - Animated 7-state Canopy Drop companion with parabolic arc flight, trailing dots,
 *   voice-reactive listening rings, error shake, and emerald done burst
 * - Full Guide & action ink renderer (`box`, `highlight`, `circle`, `ellipse`, `line`,
 *   curved `arrow`, `stroke`/`pen`/`marker`, numbered `step` badges, `label`, glass `card`)
 * - Hybrid Macro Dry-Run crosshair/ring target visualizer
 */
class FreefallCanvasView(context: Context) : View(context) {

    private var buddyState: BuddyState = BuddyState.IDLE
    private var buddyLabel: String = ""
    private var buddyVisible: Boolean = true
    private var flightSpeed: FlightSpeed = FlightSpeed.NORMAL
    private var micLevel: Float = 0f

    // Animated flight coordinates
    private var startX = 240f
    private var startY = 360f
    private var targetX = 240f
    private var targetY = 360f
    private var currentX = 240f
    private var currentY = 360f
    private var flightStartMs = 0L
    private var flightDurationMs = 550L
    private var errorShakeStartMs = 0L
    private var doneBurstStartMs = 0L

    private val trail = ArrayDeque<Pair<Float, Float>>()
    private val drawings = mutableListOf<OverlayDrawing>()
    private var sayBubbleText: String? = null
    private var sayBubbleExpiresMs: Long = 0L

    private var dryRunTarget: DryRunOverlayTarget? = null
    private var dryRunExpiresUptimeMs: Long = 0L

    private val density = resources.displayMetrics.density

    private val dropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dropStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(180, 255, 255, 255)
        strokeWidth = 1.5f * density
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val bubbleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 21, 23, 28)
        style = Paint.Style.FILL
    }
    private val bubbleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    fun setCompanionVisibility(visible: Boolean) {
        buddyVisible = visible
        invalidate()
    }

    fun setFlightSpeed(speed: FlightSpeed) {
        flightSpeed = speed
    }

    fun updateState(state: BuddyState, label: String) {
        val now = SystemClock.uptimeMillis()
        if (state == BuddyState.ERROR && buddyState != BuddyState.ERROR) {
            errorShakeStartMs = now
        }
        if (state == BuddyState.DONE && buddyState != BuddyState.DONE) {
            doneBurstStartMs = now
        }
        buddyState = state
        buddyLabel = label
        invalidate()
    }

    fun updateMicLevel(level: Float) {
        micLevel = level.coerceIn(0f, 1f)
        if (buddyState == BuddyState.LISTENING) invalidate()
    }

    fun flyTo(x: Int, y: Int, label: String, state: BuddyState) {
        val now = SystemClock.uptimeMillis()
        startX = currentX
        startY = currentY
        targetX = x.toFloat()
        targetY = y.toFloat()
        val dist = hypot((targetX - startX).toDouble(), (targetY - startY).toDouble())
        flightDurationMs = ((dist / 900.0).coerceIn(0.45, 1.15) * 1000.0 / flightSpeed.factor).toLong()
        flightStartMs = now
        buddyState = state
        buddyLabel = label
        invalidate()
    }

    fun showSayBubble(text: String, durationMs: Long = 5_000L) {
        sayBubbleText = text
        sayBubbleExpiresMs = SystemClock.uptimeMillis() + durationMs
        invalidate()
    }

    fun addOrReplaceDrawing(drawing: OverlayDrawing) {
        drawings.removeAll { it.id == drawing.id }
        drawings.add(drawing)
        invalidate()
    }

    fun eraseDrawing(id: String) {
        drawings.removeAll { it.id == id }
        invalidate()
    }

    fun clearDrawings() {
        drawings.clear()
        invalidate()
    }

    fun showDryRunTarget(target: DryRunOverlayTarget, durationMs: Long = 6_000L) {
        dryRunTarget = target
        dryRunExpiresUptimeMs = SystemClock.uptimeMillis() + durationMs
        invalidate()
    }

    fun clearDryRunTargets() {
        dryRunTarget = null
        dryRunExpiresUptimeMs = 0L
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val nowUptime = SystemClock.uptimeMillis()
        val nowWall = System.currentTimeMillis()
        var needsNextFrame = false

        // 1. Render Guide & Action ink drawings with smooth fade-out
        val iter = drawings.iterator()
        while (iter.hasNext()) {
            val d = iter.next()
            val remainingMs = d.expiresAtMs - nowWall
            if (!d.keep && remainingMs <= 0L) {
                iter.remove()
                continue
            }
            val alpha = if (d.keep || remainingMs > 800L) 1f else (remainingMs / 800f).coerceIn(0f, 1f)
            if (!d.keep) needsNextFrame = true
            drawOverlayShape(canvas, d, alpha)
        }

        // 1b. Render Hybrid Macro Dry-Run target crosshair & ring
        val dry = dryRunTarget
        if (dry != null && nowUptime < dryRunExpiresUptimeMs) {
            val rem = dryRunExpiresUptimeMs - nowUptime
            val alpha = if (rem > 700L) 1f else (rem / 700f).coerceIn(0f, 1f)
            drawDryRunCrosshair(canvas, dry, alpha)
            needsNextFrame = true
        } else if (dry != null && nowUptime >= dryRunExpiresUptimeMs) {
            dryRunTarget = null
        }

        // 2. Render say bubble (if active)
        val bubble = sayBubbleText
        if (!bubble.isNullOrBlank() && nowUptime < sayBubbleExpiresMs) {
            drawSpeechBubble(canvas, bubble, currentX, currentY)
            needsNextFrame = true
        } else if (bubble != null && nowUptime >= sayBubbleExpiresMs) {
            sayBubbleText = null
        }

        // 3. Render animated 7-state Freefall Drop companion
        if (buddyVisible && buddyState != BuddyState.IDLE) {
            needsNextFrame = true
            val t = ((nowUptime - flightStartMs).toFloat() / flightDurationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
            val eased = 1f - (1f - t) * (1f - t) * (1f - t)
            val dist = hypot((targetX - startX).toDouble(), (targetY - startY).toDouble()).toFloat()
            val arcLift = min(dist * 0.22f, 110f * density)
            currentX = startX + (targetX - startX) * eased
            currentY = startY + (targetY - startY) * eased - sin(eased * Math.PI).toFloat() * arcLift

            if (t < 1f) {
                trail.addLast(currentX to currentY)
                while (trail.size > 10) trail.removeFirst()
            } else if (trail.isNotEmpty()) {
                trail.removeFirst()
            }

            // Error horizontal shake
            var shakeX = 0f
            if (buddyState == BuddyState.ERROR && nowUptime - errorShakeStartMs < 450L) {
                val p = (nowUptime - errorShakeStartMs) / 450f
                shakeX = sin(p * Math.PI * 6).toFloat() * (1f - p) * 12f * density
            }

            drawTrail(canvas)
            drawListeningRings(canvas, currentX + shakeX, currentY, nowUptime)
            drawDoneBurst(canvas, currentX + shakeX, currentY, nowUptime)
            drawDropIcon(canvas, currentX + shakeX, currentY)
            if (buddyLabel.isNotBlank()) {
                drawCompanionPillLabel(canvas, currentX + shakeX, currentY, buddyLabel)
            }
        }

        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawDryRunCrosshair(canvas: Canvas, target: DryRunOverlayTarget, alpha: Float) {
        val colorRgb = when (target.source.lowercase()) {
            "ai" -> 0xFF6233      // Canopy orange for AI popup coordinate
            "cache" -> 0x1FA971   // Emerald green for 0-cost popup cache
            else -> 0x5E9BFF      // Sky blue for local macro tap
        }
        val cx = target.pixelX.toFloat()
        val cy = target.pixelY.toFloat()
        val outerR = 28f * density
        val innerR = 7f * density
        val arm = 40f * density

        // Semi-transparent halo
        fillPaint.color = withAlpha(colorRgb, alpha * 0.22f)
        canvas.drawCircle(cx, cy, outerR, fillPaint)

        // High-contrast dark outline + colored crosshair & ring
        drawPaint.strokeWidth = 4.5f * density
        drawPaint.color = withAlpha(0x111319, alpha * 0.85f)
        canvas.drawCircle(cx, cy, outerR, drawPaint)
        canvas.drawLine(cx - arm, cy, cx + arm, cy, drawPaint)
        canvas.drawLine(cx, cy - arm, cx, cy + arm, drawPaint)

        drawPaint.strokeWidth = 2.4f * density
        drawPaint.color = withAlpha(colorRgb, alpha)
        canvas.drawCircle(cx, cy, outerR, drawPaint)
        canvas.drawLine(cx - arm, cy, cx + arm, cy, drawPaint)
        canvas.drawLine(cx, cy - arm, cx, cy + arm, drawPaint)

        fillPaint.color = withAlpha(colorRgb, alpha)
        canvas.drawCircle(cx, cy, innerR, fillPaint)

        val tagText = "[DRY] ${target.label.take(24)} (${target.normalizedX},${target.normalizedY})"
        drawTag(canvas, tagText, cx - 40f * density, cy - outerR - 10f * density, colorRgb, alpha)
    }

    private fun drawTrail(canvas: Canvas) {
        val baseColor = statePrimaryColor(buddyState)
        trail.forEachIndexed { idx, (tx, ty) ->
            val frac = (idx + 1).toFloat() / trail.size.coerceAtLeast(1)
            fillPaint.color = withAlpha(baseColor, frac * 0.45f)
            canvas.drawCircle(tx, ty, (3f + frac * 4f) * density, fillPaint)
        }
    }

    private fun drawListeningRings(canvas: Canvas, cx: Float, cy: Float, nowUptime: Long) {
        if (buddyState != BuddyState.LISTENING) return
        val pulse = ((nowUptime % 1200L) / 1200f)
        for (i in 0..2) {
            val phase = (pulse + i * 0.33f) % 1f
            val r = (18f + phase * (34f + micLevel * 28f)) * density
            ringPaint.color = withAlpha(0xFF6233, (1f - phase) * 0.65f)
            canvas.drawCircle(cx, cy, r, ringPaint)
        }
    }

    private fun drawDoneBurst(canvas: Canvas, cx: Float, cy: Float, nowUptime: Long) {
        if (buddyState != BuddyState.DONE || nowUptime - doneBurstStartMs > 650L) return
        val p = (nowUptime - doneBurstStartMs) / 650f
        ringPaint.color = withAlpha(0x1FA971, (1f - p) * 0.85f)
        canvas.drawCircle(cx, cy, (14f + p * 36f) * density, ringPaint)
    }

    private fun drawDropIcon(canvas: Canvas, tipX: Float, tipY: Float) {
        val sz = 28f * density
        val path = Path().apply {
            moveTo(tipX, tipY)
            lineTo(tipX + sz * 0.95f, tipY + sz * 0.42f)
            lineTo(tipX + sz * 0.50f, tipY + sz * 0.56f)
            lineTo(tipX + sz * 0.36f, tipY + sz * 0.98f)
            close()
        }
        val (topColor, bottomColor) = when (buddyState) {
            BuddyState.WAITING, BuddyState.PAUSED -> Color.rgb(0xFF, 0xBB, 0x2E) to Color.rgb(0xD4, 0x8A, 0x00)
            BuddyState.ERROR -> Color.rgb(0xFF, 0x55, 0x77) to Color.rgb(0xC8, 0x26, 0x4A)
            BuddyState.DONE -> Color.rgb(0x38, 0xC9, 0x8B) to Color.rgb(0x1F, 0xA9, 0x71)
            else -> Color.rgb(0xFF, 0x8F, 0x61) to Color.rgb(0xE3, 0x4A, 0x1C)
        }
        dropPaint.shader = LinearGradient(tipX, tipY, tipX + sz, tipY + sz, topColor, bottomColor, Shader.TileMode.CLAMP)
        canvas.drawPath(path, dropPaint)
        canvas.drawPath(path, dropStrokePaint)
    }

    private fun drawCompanionPillLabel(canvas: Canvas, tipX: Float, tipY: Float, text: String) {
        val clipped = text.take(36)
        val tw = textPaint.measureText(clipped)
        val padH = 10f * density
        val padV = 6f * density
        val boxW = tw + padH * 2
        val boxH = 26f * density
        val bx = (tipX + 18f * density).coerceIn(12f * density, (width - boxW - 12f * density).coerceAtLeast(12f * density))
        val by = (tipY + 26f * density).coerceIn(48f * density, (height - boxH - 12f * density).coerceAtLeast(48f * density))
        val rect = RectF(bx, by, bx + boxW, by + boxH)
        canvas.drawRoundRect(rect, 13f * density, 13f * density, bubbleBgPaint)
        canvas.drawRoundRect(rect, 13f * density, 13f * density, bubbleStrokePaint)
        canvas.drawText(clipped, bx + padH, by + boxH - padV - 2f * density, textPaint)
    }

    private fun drawSpeechBubble(canvas: Canvas, text: String, anchorX: Float, anchorY: Float) {
        val clipped = text.take(120)
        val maxW = (width * 0.78f).coerceAtLeast(200f)
        val pad = 12f * density
        val tw = min(textPaint.measureText(clipped), maxW - pad * 2)
        val boxW = tw + pad * 2
        val boxH = 40f * density
        val bx = (width - boxW) / 2f
        val by = (height * 0.14f).coerceAtLeast(80f * density)
        val rect = RectF(bx, by, bx + boxW, by + boxH)
        canvas.drawRoundRect(rect, 14f * density, 14f * density, bubbleBgPaint)
        canvas.drawRoundRect(rect, 14f * density, 14f * density, bubbleStrokePaint)
        val shown = if (textPaint.measureText(clipped) > tw) clipped.take(48) + "…" else clipped
        canvas.drawText(shown, bx + pad, by + boxH / 2f + 5f * density, textPaint)
    }

    private fun drawOverlayShape(canvas: Canvas, d: OverlayDrawing, alpha: Float) {
        val baseColor = resolveColor(d.colorName)
        drawPaint.color = withAlpha(baseColor, alpha)
        drawPaint.strokeWidth = d.strokeWidth.coerceIn(2, 24) * density

        when (d.shape) {
            "box", "highlight" -> {
                val rect = RectF(d.x.toFloat(), d.y.toFloat(), (d.x + d.w).toFloat(), (d.y + d.h).toFloat())
                fillPaint.color = withAlpha(baseColor, alpha * 0.16f)
                canvas.drawRoundRect(rect, 10f * density, 10f * density, fillPaint)
                canvas.drawRoundRect(rect, 10f * density, 10f * density, drawPaint)
                if (d.label.isNotEmpty()) drawTag(canvas, d.label, rect.left, rect.top - 8f * density, baseColor, alpha)
            }

            "circle" -> {
                fillPaint.color = withAlpha(baseColor, alpha * 0.14f)
                canvas.drawCircle(d.x.toFloat(), d.y.toFloat(), d.r.toFloat(), fillPaint)
                canvas.drawCircle(d.x.toFloat(), d.y.toFloat(), d.r.toFloat(), drawPaint)
                if (d.label.isNotEmpty()) drawTag(canvas, d.label, d.x.toFloat(), d.y - d.r - 8f * density, baseColor, alpha)
            }

            "ellipse" -> {
                val rect = RectF(d.x.toFloat(), d.y.toFloat(), (d.x + d.w).toFloat(), (d.y + d.h).toFloat())
                canvas.drawOval(rect, drawPaint)
                if (d.label.isNotEmpty()) drawTag(canvas, d.label, rect.left, rect.top - 8f * density, baseColor, alpha)
            }

            "line" -> {
                canvas.drawLine(d.x1.toFloat(), d.y1.toFloat(), d.x2.toFloat(), d.y2.toFloat(), drawPaint)
            }

            "arrow" -> {
                val x1 = d.x1.toFloat()
                val y1 = d.y1.toFloat()
                val x2 = d.x2.toFloat()
                val y2 = d.y2.toFloat()
                val midX = (x1 + x2) / 2f
                val midY = (y1 + y2) / 2f - 28f * density
                val path = Path().apply {
                    moveTo(x1, y1)
                    quadTo(midX, midY, x2, y2)
                }
                canvas.drawPath(path, drawPaint)
                // Arrowhead
                val angle = atan2((y2 - midY).toDouble(), (x2 - midX).toDouble())
                val headLen = 14f * density
                val a1 = angle - Math.PI / 6
                val a2 = angle + Math.PI / 6
                canvas.drawLine(x2, y2, (x2 - headLen * cos(a1)).toFloat(), (y2 - headLen * sin(a1)).toFloat(), drawPaint)
                canvas.drawLine(x2, y2, (x2 - headLen * cos(a2)).toFloat(), (y2 - headLen * sin(a2)).toFloat(), drawPaint)
                if (d.label.isNotEmpty()) drawTag(canvas, d.label, midX, midY - 8f * density, baseColor, alpha)
            }

            "step" -> {
                val cx = if (d.w > 0) d.x.toFloat() else d.x.toFloat()
                val cy = if (d.h > 0) d.y.toFloat() else d.y.toFloat()
                val radius = 15f * density
                fillPaint.color = withAlpha(baseColor, alpha)
                canvas.drawCircle(cx, cy, radius, fillPaint)
                val num = d.stepNumber.toString()
                val nw = textPaint.measureText(num)
                canvas.drawText(num, cx - nw / 2f, cy + 5f * density, textPaint)
                if (d.label.isNotEmpty()) drawTag(canvas, d.label, cx + radius + 6f * density, cy + 5f * density, baseColor, alpha)
            }

            "label", "card", "text" -> {
                val txt = d.text.ifEmpty { d.label }
                if (txt.isNotEmpty()) drawTag(canvas, txt, d.x.toFloat(), d.y.toFloat(), baseColor, alpha)
            }

            "stroke", "pen", "marker" -> {
                if (d.points.size >= 2) {
                    val path = Path().apply {
                        moveTo(d.points[0].first.toFloat(), d.points[0].second.toFloat())
                        for (i in 1 until d.points.size) {
                            lineTo(d.points[i].first.toFloat(), d.points[i].second.toFloat())
                        }
                    }
                    if (d.shape == "marker") {
                        drawPaint.strokeWidth = 14f * density
                        drawPaint.color = withAlpha(baseColor, alpha * 0.42f)
                    }
                    canvas.drawPath(path, drawPaint)
                }
            }
        }
    }

    private fun drawTag(canvas: Canvas, text: String, x: Float, y: Float, colorRgb: Int, alpha: Float) {
        val clipped = text.take(40)
        val tw = textPaint.measureText(clipped)
        val padH = 8f * density
        val boxW = tw + padH * 2
        val boxH = 24f * density
        val bx = x.coerceIn(8f * density, (width - boxW - 8f * density).coerceAtLeast(8f * density))
        val by = (y - boxH).coerceIn(36f * density, (height - boxH - 8f * density).coerceAtLeast(36f * density))
        val rect = RectF(bx, by, bx + boxW, by + boxH)
        fillPaint.color = withAlpha(colorRgb, alpha * 0.92f)
        canvas.drawRoundRect(rect, 8f * density, 8f * density, fillPaint)
        canvas.drawText(clipped, bx + padH, by + boxH - 6f * density, textPaint)
    }

    private fun statePrimaryColor(s: BuddyState): Int = when (s) {
        BuddyState.WAITING, BuddyState.PAUSED -> 0xF2A600
        BuddyState.ERROR -> 0xE3365A
        BuddyState.DONE -> 0x1FA971
        else -> 0xFF6233
    }

    private fun resolveColor(name: String): Int {
        if (name.startsWith("#")) {
            return runCatching { Color.parseColor(name) and 0xFFFFFF }.getOrDefault(0xFF6233)
        }
        return when (name.lowercase()) {
            "red" -> 0xE3365A
            "orange" -> 0xFF6233
            "yellow" -> 0xF2A600
            "green", "mint" -> 0x1FA971
            "teal", "cyan" -> 0x0EA5E9
            "blue" -> 0x5E9BFF
            "indigo", "purple" -> 0x8B5CF6
            "pink" -> 0xEC4899
            "white" -> 0xF3F4F7
            "black" -> 0x15171C
            else -> 0xFF6233
        }
    }

    private fun withAlpha(rgb: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
        return Color.argb(a, (rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
    }
}
