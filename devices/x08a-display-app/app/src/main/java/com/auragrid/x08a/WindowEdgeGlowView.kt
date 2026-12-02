package com.auragrid.x08a

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SweepGradient
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import kotlin.math.sin

/** Draws the conversation indicator inside the window perimeter. */
class WindowEdgeGlowView(context: Context) : View(context) {
    private enum class Mode(val label: String, val secondsPerTurn: Float, val brightness: Float) {
        IDLE("", 12f, 0f),
        WAKE("已唤醒", 8f, 1f),
        LISTEN("正在倾听", 12f, 0.86f),
        THINK("正在思考", 26f, 0.69f),
        SPEAK("正在播报", 10f, 0.9f),
        FOLLOW_UP("可以继续说", 12f, 0.82f)
    }

    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(231, 239, 249)
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 22f, resources.displayMetrics)
    }
    private val rotation = Matrix()
    private var gradient: SweepGradient? = null
    private var mode = Mode.IDLE
    private var foreground = false
    private var wakeUntil = 0L
    private var lastFrameAt = 0L
    private var angle = 0f
    private var brightness = 0f
    private var playbackEnvelope = 0f

    var playbackLevel: (() -> Float)? = null

    fun updateConversation(state: AuraVoiceService.UiState, justWoke: Boolean) {
        val next = when (state.faceState) {
            RobotFaceView.State.THINKING -> Mode.THINK
            RobotFaceView.State.SPEAKING -> Mode.SPEAK
            RobotFaceView.State.LISTENING -> if (state.inFollowUp) Mode.FOLLOW_UP else Mode.LISTEN
            RobotFaceView.State.IDLE -> if (state.isListening) Mode.LISTEN else Mode.IDLE
            RobotFaceView.State.ERROR -> Mode.IDLE
        }
        if (justWoke) {
            wakeUntil = SystemClock.uptimeMillis() + 650L
            brightness = Mode.WAKE.brightness
        } else if (state.faceState == RobotFaceView.State.ERROR ||
            (next == Mode.IDLE && mode != Mode.IDLE)) {
            wakeUntil = 0L
        }
        if (mode == next && !justWoke && state.faceState != RobotFaceView.State.ERROR) return
        mode = next
        invalidate()
    }

    fun setForegroundActive(active: Boolean) {
        if (foreground == active) return
        foreground = active
        lastFrameAt = 0L
        if (!active) {
            brightness = 0f
            playbackEnvelope = 0f
            wakeUntil = 0L
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val dim = 0xFF1A202B.toInt()
        gradient = SweepGradient(
            w / 2f, h / 2f,
            intArrayOf(dim, dim, 0xFF4285F4.toInt(), 0xFF1AA64A.toInt(), dim,
                0xFFFCBD00.toInt(), 0xFFDB372D.toInt(), dim),
            floatArrayOf(0f, 69f / 360f, 115f / 360f, 193f / 360f,
                270f / 360f, 291f / 360f, 322f / 360f, 1f)
        ).also { edgePaint.shader = it }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!foreground || !isShown) return
        val now = SystemClock.uptimeMillis()
        val activeMode = if (now < wakeUntil) Mode.WAKE else mode
        val motion = ValueAnimator.areAnimatorsEnabled()
        val dt = if (lastFrameAt == 0L) 33L else (now - lastFrameAt).coerceIn(1L, 66L)
        lastFrameAt = now
        brightness = if (motion) {
            brightness + (activeMode.brightness - brightness) * (dt / 85f).coerceAtMost(1f)
        } else {
            activeMode.brightness
        }
        if (brightness < 0.012f && activeMode == Mode.IDLE) {
            brightness = 0f
            lastFrameAt = 0L
            return
        }

        if (motion) angle = (angle + dt * 0.36f / activeMode.secondsPerTurn) % 360f
        val cx = width / 2f
        val cy = height / 2f
        rotation.setRotate(angle - 90f, cx, cy)
        gradient?.setLocalMatrix(rotation)
        val audio = if (motion && activeMode == Mode.SPEAK) playbackLevel?.invoke() ?: 0f else 0f
        playbackEnvelope += (audio - playbackEnvelope) * 0.35f
        val pulse = when {
            !motion -> 1f
            activeMode != Mode.SPEAK -> 1f
            else -> 0.82f + 0.16f * playbackEnvelope + 0.035f * sin(now % 1000L / 159f)
        }
        val strength = brightness * pulse
        val scale = minOf(width / 1280f, height / 800f)

        // Adjacent narrow strokes fade toward the interior without a full-window blur pass.
        for (band in 14 downTo 1) {
            val fraction = 1f - band / 15f
            val opacity = 0.30f * fraction * fraction
            drawBorder(canvas, band * 4f * scale, 5f * scale, strength * opacity, scale)
        }
        drawBorder(canvas, 3f * scale, 4f * scale, strength, scale)
        if (activeMode != Mode.IDLE) {
            canvas.drawText(activeMode.label, cx, 54f * scale, labelPaint)
        }

        if (motion) {
            postInvalidateDelayed(33L)
        } else if (activeMode == Mode.WAKE) {
            postInvalidateDelayed((wakeUntil - now).coerceAtLeast(1L))
        }
    }

    private fun drawBorder(canvas: Canvas, inset: Float, stroke: Float, opacity: Float, scale: Float) {
        edgePaint.alpha = (255f * opacity).toInt().coerceIn(0, 255)
        edgePaint.strokeWidth = stroke
        val radius = (23f * scale - inset).coerceAtLeast(7f * scale)
        canvas.drawRoundRect(inset, inset, width - inset, height - inset, radius, radius, edgePaint)
    }
}
