package com.v2ray.ang.ui.mobile.compose

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

enum class OrbitalState { IDLE, CONNECTING, CONNECTED }

internal fun orbitalAnimationDuration(state: OrbitalState, visible: Boolean): Int? = when {
    !visible || state == OrbitalState.IDLE -> null
    state == OrbitalState.CONNECTING -> 2000
    else -> 7000
}

/**
 * Iconic Emerald Minimal circular power button rendered natively in Compose Canvas.
 * Matches DESIGN.md & the approved Stitch centerpiece: pure white floating button,
 * concentric translucent halo rings, tilted orbital path with animated bead when active.
 */
@Composable
fun OrbitalConnectButton(
    state: OrbitalState,
    contentDescriptionText: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 196.dp,
) {
    val em = LocalEmeraldPalette.current
    val isActive = state == OrbitalState.CONNECTED || state == OrbitalState.CONNECTING

    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val duration = orbitalAnimationDuration(state, lifecycleState.isAtLeast(Lifecycle.State.STARTED))
    val orbitAngle = if (duration != null) {
        val transition = rememberInfiniteTransition(label = "orbital")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = duration, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "orbitAngle",
        )
    } else null

    val buttonSize = size * 0.62f

    Box(
        modifier = modifier
            .size(size)
            .semantics { contentDescription = contentDescriptionText }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Read the per-frame state in draw, not composition: only this canvas redraws.
            val phase = orbitAngle?.value ?: 0f
            val pulse = if (isActive) (sin(phase.toDouble()).toFloat() + 1f) * 0.5f else 0f
            val cx = this.size.width / 2f
            val cy = this.size.height / 2f
            val maxR = this.size.minDimension / 2f

            val haloBase = if (isActive) em.primaryGlow else em.textMuted
            val outerR = maxR * (0.94f + pulse * 0.04f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        haloBase.copy(alpha = if (isActive) 0.16f else 0.05f),
                        haloBase.copy(alpha = if (isActive) 0.04f else 0.01f),
                        Color.Transparent,
                    ),
                    center = Offset(cx, cy),
                    radius = outerR,
                ),
                radius = outerR,
                center = Offset(cx, cy),
            )

            drawCircle(
                color = if (isActive) em.primaryGlow.copy(alpha = 0.09f) else em.textMuted.copy(alpha = 0.06f),
                radius = maxR * 0.88f,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = if (isActive) em.primaryGlow.copy(alpha = 0.15f) else em.textMuted.copy(alpha = 0.07f),
                radius = maxR * 0.77f,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = if (isActive) em.primaryGlow.copy(alpha = 0.30f) else em.textMuted.copy(alpha = 0.18f),
                radius = maxR * 0.88f,
                center = Offset(cx, cy),
                style = Stroke(width = 1.1.dp.toPx()),
            )

            if (isActive) {
                val rx = maxR * 0.90f
                val ry = maxR * 0.56f
                rotate(degrees = -24f, pivot = Offset(cx, cy)) {
                    drawOval(
                        color = em.primaryGlow.copy(alpha = 0.40f),
                        topLeft = Offset(cx - rx, cy - ry),
                        size = Size(rx * 2f, ry * 2f),
                        style = Stroke(width = 1.1.dp.toPx()),
                    )
                    val bx = cx + rx * cos(phase.toDouble()).toFloat()
                    val by = cy + ry * sin(phase.toDouble()).toFloat()
                    drawCircle(color = em.surface, radius = 7.dp.toPx(), center = Offset(bx, by))
                    drawCircle(color = em.primary, radius = 4.5.dp.toPx(), center = Offset(bx, by))
                }
                val rx2 = maxR * 0.85f
                val ry2 = maxR * 0.62f
                rotate(degrees = 32f, pivot = Offset(cx, cy)) {
                    drawOval(
                        color = em.primaryGlow.copy(alpha = 0.28f),
                        topLeft = Offset(cx - rx2, cy - ry2),
                        size = Size(rx2 * 2f, ry2 * 2f),
                        style = Stroke(width = 1.dp.toPx()),
                    )
                }
            }
        }

        Surface(
            modifier = Modifier
                .size(buttonSize)
                .shadow(
                    elevation = if (isActive) EmeraldElevation.Hero else EmeraldElevation.FloatingBar,
                    shape = CircleShape,
                    ambientColor = if (isActive) em.primary else Color.Black,
                    spotColor = if (isActive) em.primary else Color.Black,
                ),
            shape = CircleShape,
            color = em.surface,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = this.size.width / 2f
                val cy = this.size.height / 2f
                val glyphR = this.size.minDimension * 0.16f
                val strokeW = 3.2.dp.toPx()
                val iconColor = when (state) {
                    OrbitalState.CONNECTED -> em.primaryText
                    OrbitalState.CONNECTING -> em.primarySolid
                    OrbitalState.IDLE -> em.textMuted
                }
                drawArc(
                    color = iconColor,
                    startAngle = -55f,
                    sweepAngle = 290f,
                    useCenter = false,
                    topLeft = Offset(cx - glyphR, cy - glyphR + 1.5.dp.toPx()),
                    size = Size(glyphR * 2f, glyphR * 2f),
                    style = Stroke(width = strokeW, cap = StrokeCap.Round),
                )
                drawLine(
                    color = iconColor,
                    start = Offset(cx, cy - glyphR - 3.dp.toPx()),
                    end = Offset(cx, cy + 1.dp.toPx()),
                    strokeWidth = strokeW,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}
