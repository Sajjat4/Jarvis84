package com.jarvis.assistant.overlay

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.automation.VirtualCursorState
import com.jarvis.assistant.ui.theme.LocalJarvisGlass
import com.jarvis.assistant.ui.theme.LocalReduceMotion
import kotlin.math.roundToInt

/**
 * Non-blocking virtual pointer overlay drawn cleanly above the WebView.
 * Animates smoothly to target DOM button bounds and displays a pulsing click ripple.
 */
@Composable
fun VirtualCursorOverlay(
    cursor: VirtualCursorState,
    modifier: Modifier = Modifier
) {
    if (!cursor.visible) return

    val glass = LocalJarvisGlass.current
    val reduceMotion = LocalReduceMotion.current
    val density = LocalDensity.current

    val animatedOffset by animateOffsetAsState(
        targetValue = Offset(cursor.xPx, cursor.yPx),
        animationSpec = if (reduceMotion) {
            tween(durationMillis = 0)
        } else {
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMediumLow
            )
        },
        label = "virtual_cursor_position"
    )

    val clickRippleProgress by animateFloatAsState(
        targetValue = if (cursor.isClicking) 1f else 0f,
        animationSpec = if (reduceMotion) tween(0) else tween(durationMillis = 260),
        label = "virtual_cursor_click_ripple"
    )

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val tip = animatedOffset
            val glowColor = glass.pointerGlow

            // Soft outer halo
            drawCircle(
                color = glowColor.copy(alpha = 0.22f),
                radius = 22.dp.toPx(),
                center = tip
            )

            // Click pulse ripple
            if (clickRippleProgress > 0.02f) {
                val rippleRadius = (16.dp.toPx() + 26.dp.toPx() * clickRippleProgress)
                drawCircle(
                    color = glass.accentCyan.copy(alpha = (1f - clickRippleProgress) * 0.72f),
                    radius = rippleRadius,
                    center = tip,
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                )
            }

            // Crisp pointer arrow polygon anchored at tip
            val arrowLen = 22.dp.toPx()
            val arrowWidth = 14.dp.toPx()
            val pointerPath = Path().apply {
                moveTo(tip.x, tip.y)
                lineTo(tip.x + arrowWidth * 0.22f, tip.y + arrowLen)
                lineTo(tip.x + arrowWidth * 0.56f, tip.y + arrowLen * 0.72f)
                lineTo(tip.x + arrowWidth, tip.y + arrowLen * 0.68f)
                close()
            }

            drawPath(
                path = pointerPath,
                color = Color.White
            )
            drawPath(
                path = pointerPath,
                color = glass.accentBlue,
                style = Stroke(width = 2.dp.toPx())
            )
        }

        if (cursor.actionLabel.isNotBlank()) {
            val xOffsetPx = (animatedOffset.x + with(density) { 18.dp.toPx() }).roundToInt()
            val yOffsetPx = (animatedOffset.y + with(density) { 18.dp.toPx() }).roundToInt()
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = glass.glassElevated.copy(alpha = 0.92f),
                shadowElevation = 6.dp,
                modifier = Modifier.offset { IntOffset(xOffsetPx, yOffsetPx) }
            ) {
                Text(
                    text = cursor.actionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = glass.primaryInk,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}
