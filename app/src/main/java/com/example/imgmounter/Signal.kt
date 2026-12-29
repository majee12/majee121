package com.example.imgmounter

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

// The "signal" look: a little instrument screen with a waveform, used where the app is busy.

private val Screen = Color(0xFF0D1114)
private val Calm = Color(0xFFBDEBFA)
private val Hot = Color(0xFFFF3B3B)
private val Faint = Color(0xFF2A343B)

/** 0 to 1, over and over. It is only read while drawing, so the animation doesn't recompose anything. */
@Composable
private fun loop(millis: Int): State<Float> = rememberInfiniteTransition(label = "signal").animateFloat(
    0f, 1f, infiniteRepeatable(tween(millis, easing = LinearEasing)), label = "phase"
)

/** Back and forth between the two ends. */
private fun bounce(t: Float) = 1f - abs(2f * t - 1f)

/** Bars around a middle line that swell and turn red near [spot] (0 to 1). */
private fun DrawScope.wave(t: Float, spot: Float, count: Int, top: Float, height: Float, side: Float) {
    val slot = (size.width - 2 * side) / count
    val middle = top + height / 2
    for (i in 0 until count) {
        val at = (i + 0.5f) / count
        val near = exp(-((at - spot) * (at - spot)) / 0.006f)
        val ripple = 0.5f + 0.5f * sin(2 * PI.toFloat() * (t * 2f) + i * 0.85f)
        val h = height * (0.08f + 0.20f * ripple + near * (0.45f + 0.25f * ripple))
        val w = slot * 0.55f
        drawRoundRect(
            lerp(Calm, Hot, (near * 1.4f).coerceAtMost(1f)),
            Offset(side + i * slot + (slot - w) / 2, middle - h / 2), Size(w, h), CornerRadius(w / 2)
        )
    }
}

/** The panel on the progress screen. The red swell sits at [fraction]; while that is unknown it sweeps. */
@Composable
fun SignalPanel(fraction: Float, modifier: Modifier = Modifier) {
    val phase = loop(1600)
    val sweep = loop(2600)
    val known = fraction >= 0f
    val done = animateFloatAsState(fraction.coerceIn(0f, 1f), tween(600), label = "done")
    Box(modifier.fillMaxWidth().height(115.dp).clip(RoundedCornerShape(18.dp)).background(Screen)) {
        Canvas(Modifier.matchParentSize()) {
            val t = phase.value
            val gap = 9.dp.toPx()
            var y = gap
            while (y < size.height) {
                var x = gap
                while (x < size.width) {
                    drawCircle(Faint, 0.9.dp.toPx(), Offset(x, y))
                    x += gap
                }
                y += gap
            }
            // Corner brackets.
            val arm = 14.dp.toPx()
            val inset = 8.dp.toPx()
            val line = 1.5.dp.toPx()
            for (cx in listOf(inset, size.width - inset)) for (cy in listOf(inset, size.height - inset)) {
                val dx = if (cx == inset) arm else -arm
                val dy = if (cy == inset) arm else -arm
                drawLine(Calm, Offset(cx, cy), Offset(cx + dx, cy), line)
                drawLine(Calm, Offset(cx, cy), Offset(cx, cy + dy), line)
            }
            val spot = if (known) done.value else bounce(sweep.value)
            wave(t, spot, 41, size.height * 0.20f, size.height * 0.50f, 18.dp.toPx())
            // The segmented bar along the bottom is the exact progress.
            val segments = 32
            val side = 18.dp.toPx()
            val slot = (size.width - 2 * side) / segments
            val barTop = size.height - 24.dp.toPx()
            for (i in 0 until segments) {
                val at = (i + 0.5f) / segments
                val color = when {
                    known && at <= done.value -> Calm
                    !known && abs(at - spot) < 0.08f -> Hot
                    else -> Faint
                }
                drawRect(color, Offset(side + i * slot, barTop), Size(slot * 0.7f, 6.dp.toPx()))
            }
        }
        Text(
            if (known) "● RUNNING" else "● SCANNING",
            Modifier.align(Alignment.TopEnd).padding(12.dp).clip(RoundedCornerShape(50)).background(Calm)
                .padding(horizontal = 10.dp, vertical = 2.dp),
            color = Screen, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace
        )
    }
}

/** A thin strip with a sweeping waveform, for "looking for something". */
@Composable
fun ScanBars(modifier: Modifier = Modifier) {
    val phase = loop(1200)
    val sweep = loop(2200)
    Box(modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(12.dp)).background(Screen)) {
        Canvas(Modifier.matchParentSize()) {
            wave(phase.value, bounce(sweep.value), 33, size.height * 0.10f, size.height * 0.80f, 14.dp.toPx())
        }
    }
}
