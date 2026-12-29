package com.example.imgmounter

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.text.TextUtils
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

// The looks of the progress bar and the floating bar. Everything is drawn on a plain Android canvas, so the
// screen inside the app and the overlay shown when the app is minimized come out the same.

enum class Motion { WAVE, LIQUID, MATERIAL }

/** Colours are ARGB. [calm] is the resting colour, [hot] the one that follows the progress. */
class Look(
    val id: String, val label: String, val motion: Motion,
    val back: Int, val calm: Int, val hot: Int, val faint: Int, val instrument: Boolean = false
)

private fun c(v: Long) = v.toInt()

private val FIXED = listOf(
    Look("signal", "Signal", Motion.WAVE, c(0xFF0D1114), c(0xFFBDEBFA), c(0xFFFF3B3B), c(0xFF2A343B), true),
    Look("glass", "Glass", Motion.WAVE, c(0x59000000), c(0xFFF2FAFF), c(0xFFFF6B6B), c(0x55FFFFFF)),
    Look("material", "Material You", Motion.MATERIAL, c(0xFF2B2930), c(0xFFD0BCFF), c(0xFFEFB8C8), c(0xFF4A4458)),
    Look("aurora", "Aurora", Motion.LIQUID, c(0xFF0B1026), c(0xFF7DF9C6), c(0xFFB78CFF), c(0xFF1F2A4A)),
    Look("sunset", "Sunset", Motion.LIQUID, c(0xFF2A0F1F), c(0xFFFFD08A), c(0xFFFF4F87), c(0xFF4A2436)),
    Look("matrix", "Matrix", Motion.WAVE, c(0xFF030803), c(0xFF5CFF7A), c(0xFFEFFFF1), c(0xFF12301A), true),
    Look("mono", "Mono", Motion.WAVE, c(0xFF000000), c(0xFF9A9A9A), c(0xFFFFFFFF), c(0xFF2A2A2A)),
    Look("frost", "Frost glass", Motion.LIQUID, c(0x40203040), c(0xFFE6F7FF), c(0xFF6FD3FF), c(0x44FFFFFF))
)

val LOOK_CHOICES = FIXED.map { it.id to it.label }

/** The look saved as [id]. Material You takes its colours from the wallpaper on Android 12 and newer. */
fun lookOf(ctx: Context, id: String): Look {
    val look = FIXED.firstOrNull { it.id == id } ?: FIXED[0]
    if (look.id != "material" || Build.VERSION.SDK_INT < 31) return look
    return Look(
        look.id, look.label, look.motion, ctx.getColor(android.R.color.system_neutral1_800),
        ctx.getColor(android.R.color.system_accent1_200), ctx.getColor(android.R.color.system_accent3_200),
        ctx.getColor(android.R.color.system_neutral2_600)
    )
}

/** Where the colour sits: at the progress, or sweeping to and fro while that is unknown. */
fun spotAt(fraction: Float, now: Long) =
    if (fraction >= 0f) fraction.coerceAtMost(1f) else 1f - abs(2f * ((now % 2600) / 2600f) - 1f)

private fun mix(a: Int, b: Int, t: Float): Int {
    fun part(shift: Int) = ((a ushr shift and 0xFF) + ((b ushr shift and 0xFF) - (a ushr shift and 0xFF)) * t).toInt() shl shift
    return part(24) or part(16) or part(8) or part(0)
}

private fun alpha(colour: Int, share: Float) = (colour and 0xFFFFFF) or (((colour ushr 24) * share).toInt().coerceIn(0, 255) shl 24)

private fun wave(canvas: Canvas, paint: Paint, look: Look, w: Float, top: Float, tall: Float, side: Float, count: Int, spot: Float, now: Long, strength: Float) {
    val slot = (w - 2 * side) / count
    for (i in 0 until count) {
        val at = (i + 0.5f) / count
        val near = exp(-((at - spot) * (at - spot)) / 0.006f)
        val ripple = 0.5f + 0.5f * sin(2 * PI.toFloat() * ((now % 1600) / 800f) + i * 0.85f)
        val bar = tall * (0.08f + 0.20f * ripple + near * (0.45f + 0.25f * ripple))
        val left = side + i * slot + slot * 0.225f
        val from = top + (tall - bar) / 2
        paint.color = alpha(mix(look.calm, look.hot, (near * 1.4f).coerceAtMost(1f)), strength)
        canvas.drawRoundRect(left, from, left + slot * 0.55f, from + bar, slot, slot, paint)
    }
}

/** Two waves of liquid that rise with the progress. */
private fun liquid(canvas: Canvas, paint: Paint, look: Look, w: Float, h: Float, d: Float, fraction: Float, now: Long, strength: Float) {
    val level = if (fraction >= 0f) 0.12f + 0.68f * fraction.coerceAtMost(1f) else 0.35f
    paint.shader = LinearGradient(0f, 0f, w, 0f, look.calm, look.hot, Shader.TileMode.CLAMP)
    for (layer in 0..1) {
        val path = Path()
        val turn = 2 * PI.toFloat() * ((now % 2400) / 2400f) * (if (layer == 0) 1 else -1)
        path.moveTo(0f, h)
        var x = 0f
        while (x <= w + 4 * d) {
            path.lineTo(x, h * (1 - level) + sin(x / (26 * d) + turn + layer * 2f) * 3.5f * d + layer * 3 * d)
            x += 4 * d
        }
        path.lineTo(w, h)
        path.close()
        paint.alpha = ((if (layer == 0) 70 else 110) * strength).toInt()
        canvas.drawPath(path, paint)
    }
    paint.shader = null
}

/** Material's wavy bar: the done part ripples, the rest lies flat. */
private fun material(canvas: Canvas, paint: Paint, look: Look, from: Float, to: Float, y: Float, d: Float, swell: Float, fraction: Float, now: Long) {
    val width = to - from
    val start: Float
    val end: Float
    if (fraction >= 0f) { start = from; end = from + width * fraction.coerceAtMost(1f) }
    else { val s = spotAt(-1f, now); start = from + width * s * 0.7f; end = start + width * 0.3f }
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 4 * d
    paint.strokeCap = Paint.Cap.ROUND
    paint.color = look.faint
    if (end + 8 * d < to) canvas.drawLine(end + 8 * d, y, to, y, paint)
    if (start - 8 * d > from) canvas.drawLine(from, y, start - 8 * d, y, paint)
    val path = Path()
    var x = start
    val turn = 2 * PI.toFloat() * ((now % 1000) / 1000f)
    path.moveTo(x, y + sin(x / (6 * d) - turn) * swell)
    while (x < end) {
        x = minOf(x + 2 * d, end)
        path.lineTo(x, y + sin(x / (6 * d) - turn) * swell)
    }
    paint.color = look.calm
    canvas.drawPath(path, paint)
    paint.style = Paint.Style.FILL
    canvas.drawCircle(to, y, 2 * d, paint)
}

/** The big panel on the progress screen. */
fun drawPanel(canvas: Canvas, w: Float, h: Float, d: Float, look: Look, fraction: Float, now: Long) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val spot = spotAt(fraction, now)
    paint.color = look.back
    canvas.drawRoundRect(0f, 0f, w, h, 18 * d, 18 * d, paint)
    if (look.instrument) {
        paint.color = look.faint
        var y = 9 * d
        while (y < h) {
            var x = 9 * d
            while (x < w) { canvas.drawCircle(x, y, 0.9f * d, paint); x += 9 * d }
            y += 9 * d
        }
        paint.color = look.calm
        paint.strokeWidth = 1.5f * d
        val arm = 10 * d
        val inset = 6 * d
        for (cx in listOf(inset, w - inset)) for (cy in listOf(inset, h - inset)) {
            canvas.drawLine(cx, cy, cx + if (cx == inset) arm else -arm, cy, paint)
            canvas.drawLine(cx, cy, cx, cy + if (cy == inset) arm else -arm, paint)
        }
    }
    when (look.motion) {
        Motion.MATERIAL -> material(canvas, paint, look, 18 * d, w - 18 * d, h * 0.68f, d, 4 * d, fraction, now)
        Motion.LIQUID -> {
            canvas.save()
            canvas.clipPath(Path().apply { addRoundRect(0f, 0f, w, h, 18 * d, 18 * d, Path.Direction.CW) })
            liquid(canvas, paint, look, w, h, d, fraction, now, 1f)
            canvas.restore()
        }
        Motion.WAVE -> wave(canvas, paint, look, w, h * 0.34f, h * 0.40f, 18 * d, 41, spot, now, 1f)
    }
    if (look.motion == Motion.MATERIAL) return
    // The segmented bar along the bottom is the exact progress.
    val slot = (w - 36 * d) / 32
    for (i in 0 until 32) {
        val at = (i + 0.5f) / 32
        paint.color = when {
            fraction >= 0f && at <= fraction -> look.calm
            fraction < 0f && abs(at - spot) < 0.08f -> look.hot
            else -> look.faint
        }
        canvas.drawRect(18 * d + i * slot, h - 16 * d, 18 * d + i * slot + slot * 0.7f, h - 11 * d, paint)
    }
}

/** Width and height of the floating bar in dp, for the sizes small, normal and large. */
fun bubbleSize(size: Int) = when (size) { 0 -> 160 to 44; 2 -> 230 to 62; else -> 188 to 50 }

/**
 * The floating bar: the animation behind writing that stays put and takes the animation's colours.
 * [opacity] fades the background and animation, never the writing.
 */
fun drawBubble(
    canvas: Canvas, w: Float, h: Float, d: Float, look: Look, opacity: Float,
    title: String, text: String, fraction: Float, finished: Boolean, now: Long
) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val spot = spotAt(fraction, now)
    val k = h / 50f // everything inside grows with the bar
    val round = 14 * k
    paint.color = alpha(look.back, opacity)
    canvas.drawRoundRect(0f, 0f, w, h, round, round, paint)
    if (!finished) {
        when (look.motion) {
            Motion.WAVE -> wave(canvas, paint, look, w, 4 * k, h - 12 * k, 8 * k, 27, spot, now, 0.35f * opacity)
            Motion.LIQUID -> {
                canvas.save()
                canvas.clipPath(Path().apply { addRoundRect(0f, 0f, w, h, round, round, Path.Direction.CW) })
                liquid(canvas, paint, look, w, h, d, fraction, now, 0.7f * opacity)
                canvas.restore()
            }
            Motion.MATERIAL -> material(canvas, paint, look, 12 * k, w - 12 * k, h - 7 * k, d, 2 * k, fraction, now)
        }
        if (look.motion != Motion.MATERIAL) {
            paint.color = look.faint
            canvas.drawRect(12 * k, h - 4 * k, w - 12 * k, h - 2 * k, paint)
            paint.color = look.calm
            if (fraction >= 0f) canvas.drawRect(12 * k, h - 4 * k, 12 * k + (w - 24 * k) * spot, h - 2 * k, paint)
        }
    }
    val words = TextPaint(Paint.ANTI_ALIAS_FLAG)
    words.color = look.calm
    // A shadow keeps the writing readable over a see-through background.
    words.setShadowLayer(3 * d, 0f, d, c(0xCC000000))
    if (!finished) words.shader = LinearGradient(
        (spot - 0.22f) * w, 0f, (spot + 0.22f) * w, 0f, intArrayOf(look.calm, look.hot, look.calm), null, Shader.TileMode.CLAMP
    )
    val share = if (finished) "✓" else if (fraction >= 0f) "${(fraction * 100).toInt()}%" else "…"
    words.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    words.textSize = 14 * k
    val shareWidth = words.measureText(share)
    canvas.drawText(share, w - 12 * k - shareWidth, h / 2 + 4 * k, words)
    fun line(value: String, size: Float, face: Typeface, y: Float) {
        words.typeface = face
        words.textSize = size * k
        val fitted = TextUtils.ellipsize(value.replace('\n', ' '), words, w - 32 * k - shareWidth, TextUtils.TruncateAt.END)
        canvas.drawText(fitted, 0, fitted.length, 12 * k, y * k, words)
    }
    line(title, 12f, Typeface.DEFAULT_BOLD, 20f)
    line(text, 10f, Typeface.DEFAULT, 36f)
}
