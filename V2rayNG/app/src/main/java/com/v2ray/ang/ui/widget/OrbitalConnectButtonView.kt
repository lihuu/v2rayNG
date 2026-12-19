package com.v2ray.ang.ui.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.v2ray.ang.R
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Tactile orbital power button inspired by the Emerald Minimal Stitch redesign.
 * Renders a soft glowing halo, delicate elliptical orbit lines, an animated
 * orbital bead when connected, and a crisp power glyph inside a floating circle.
 */
class OrbitalConnectButtonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class State { IDLE, CONNECTING, CONNECTED }

    private var state: State = State.IDLE
    private var orbitPhase = 0f
    private var pulsePhase = 0f
    private var pressScale = 1f

    private var orbitAnimator: ValueAnimator? = null
    private val density = resources.displayMetrics.density

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val orbitLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val beadHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val beadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val buttonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val buttonBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcRect = RectF()
    private val orbitRect = RectF()

    init {
        isClickable = true
        isFocusable = true
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        contentDescription = context.getString(R.string.tasker_start_service)
    }

    fun setState(newState: State) {
        if (state == newState && (newState != State.IDLE || orbitAnimator?.isRunning != true)) {
            return
        }
        state = newState
        when (newState) {
            State.CONNECTED -> {
                contentDescription = context.getString(R.string.action_stop_service)
                startAnimation(durationMs = 7000L)
            }
            State.CONNECTING -> {
                contentDescription = context.getString(R.string.em_state_connecting)
                startAnimation(durationMs = 2000L)
            }
            State.IDLE -> {
                contentDescription = context.getString(R.string.tasker_start_service)
                stopAnimation()
            }
        }
        invalidate()
    }

    private fun startAnimation(durationMs: Long) {
        orbitAnimator?.cancel()
        orbitAnimator = ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
            duration = durationMs
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                orbitPhase = it.animatedValue as Float
                pulsePhase = (sin(orbitPhase.toDouble()).toFloat() + 1f) * 0.5f
                invalidate()
            }
            start()
        }
    }

    private fun stopAnimation() {
        orbitAnimator?.cancel()
        orbitAnimator = null
        pulsePhase = 0f
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (state != State.IDLE && orbitAnimator == null) {
            startAnimation(if (state == State.CONNECTING) 2000L else 7000L)
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressScale = 0.94f
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pressScale = 1f
                invalidate()
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = min(width, height) / 2f
        val buttonR = maxR * 0.62f * pressScale

        val primaryColor = ContextCompat.getColor(context, R.color.em_primary)
        val glowColor = ContextCompat.getColor(context, R.color.em_primary_glow)
        val surfaceColor = ContextCompat.getColor(context, R.color.em_surface)
        val borderColor = ContextCompat.getColor(context, R.color.em_border)
        val mutedColor = ContextCompat.getColor(context, R.color.em_text_muted)

        val isActive = state == State.CONNECTED
        val isConnecting = state == State.CONNECTING

        // Soft ambient radial halo
        val outerR = maxR * (0.94f + pulsePhase * 0.04f)
        val haloAlpha = when (state) {
            State.CONNECTED -> 0x26
            State.CONNECTING -> 0x33
            State.IDLE -> 0x0D
        }
        val haloBase = if (isActive || isConnecting) glowColor else mutedColor
        glowPaint.shader = RadialGradient(
            cx, cy, outerR,
            intArrayOf(withAlpha(haloBase, haloAlpha), withAlpha(haloBase, 0x05), Color.TRANSPARENT),
            floatArrayOf(0.55f, 0.82f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, outerR, glowPaint)

        // Concentric translucent rings
        val ringFill = ContextCompat.getColor(
            context,
            if (isActive || isConnecting) R.color.em_halo_outer else R.color.em_halo_idle_fill
        )
        val ringMid = ContextCompat.getColor(
            context,
            if (isActive || isConnecting) R.color.em_halo_mid else R.color.em_halo_idle_fill
        )
        val ringStroke = ContextCompat.getColor(
            context,
            if (isActive || isConnecting) R.color.em_halo_stroke else R.color.em_halo_idle_stroke
        )

        fillRingPaint.color = ringFill
        canvas.drawCircle(cx, cy, maxR * 0.88f, fillRingPaint)
        fillRingPaint.color = ringMid
        canvas.drawCircle(cx, cy, maxR * 0.77f, fillRingPaint)

        ringPaint.color = ringStroke
        ringPaint.strokeWidth = 1.1f * density
        canvas.drawCircle(cx, cy, maxR * 0.88f, ringPaint)

        // Delicate elliptical orbit lines & animated bead when connected/connecting
        if (isActive || isConnecting) {
            orbitLinePaint.color = withAlpha(glowColor, 0x66)
            orbitLinePaint.strokeWidth = 1.1f * density

            val rx = maxR * 0.90f
            val ry = maxR * 0.56f
            orbitRect.set(cx - rx, cy - ry, cx + rx, cy + ry)

            canvas.save()
            canvas.rotate(-24f, cx, cy)
            canvas.drawOval(orbitRect, orbitLinePaint)

            // Orbital bead position
            val bx = cx + (rx * cos(orbitPhase.toDouble())).toFloat()
            val by = cy + (ry * sin(orbitPhase.toDouble())).toFloat()
            beadHaloPaint.color = surfaceColor
            canvas.drawCircle(bx, by, 7.5f * density, beadHaloPaint)
            beadPaint.color = primaryColor
            canvas.drawCircle(bx, by, 4.8f * density, beadPaint)
            canvas.restore()

            // Secondary subtle tilted ring
            canvas.save()
            canvas.rotate(32f, cx, cy)
            orbitLinePaint.color = withAlpha(glowColor, 0x44)
            val rx2 = maxR * 0.85f
            val ry2 = maxR * 0.62f
            orbitRect.set(cx - rx2, cy - ry2, cx + rx2, cy + ry2)
            canvas.drawOval(orbitRect, orbitLinePaint)
            canvas.restore()
        } else {
            ringPaint.color = withAlpha(mutedColor, 0x2E)
            ringPaint.strokeWidth = 1f * density
            canvas.drawCircle(cx, cy, maxR * 0.77f, ringPaint)
        }

        // Main circular floating button with whisper shadow
        buttonPaint.color = surfaceColor
        val shadowAlpha = if (isActive || isConnecting) 0x28 else 0x16
        val shadowColor = if (isActive || isConnecting) withAlpha(primaryColor, shadowAlpha) else withAlpha(Color.BLACK, shadowAlpha)
        buttonPaint.setShadowLayer(18f * density, 0f, 8f * density, shadowColor)
        canvas.drawCircle(cx, cy, buttonR, buttonPaint)
        buttonPaint.clearShadowLayer()

        buttonBorderPaint.strokeWidth = 1f * density
        buttonBorderPaint.color = if (isActive || isConnecting) withAlpha(glowColor, 0x33) else borderColor
        canvas.drawCircle(cx, cy, buttonR, buttonBorderPaint)

        // Centered Power glyph
        val glyphR = buttonR * 0.25f
        iconPaint.strokeWidth = 3.2f * density
        iconPaint.color = when (state) {
            State.CONNECTED -> primaryColor
            State.CONNECTING -> glowColor
            State.IDLE -> mutedColor
        }
        arcRect.set(cx - glyphR, cy - glyphR + 1.5f * density, cx + glyphR, cy + glyphR + 1.5f * density)
        canvas.drawArc(arcRect, -55f, 290f, false, iconPaint)
        canvas.drawLine(cx, cy - glyphR - 3.5f * density, cx, cy + 1f * density, iconPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return (color and 0x00FFFFFF) or (alpha shl 24)
    }
}
