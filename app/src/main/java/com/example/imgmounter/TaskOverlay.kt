package com.example.imgmounter

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/**
 * The task bubble while the app is in the background: a system overlay window.
 * Compose stops redrawing a hidden activity, so this reads each job's live state itself, once a second.
 */
object TaskOverlay {
    private val handler = Handler(Looper.getMainLooper())
    private var window: Bubble? = null
    private var app: Context? = null

    /** The "draw over other apps" permission, granted through root so nobody has to find it in Settings. */
    suspend fun allow(ctx: Context) {
        if (!Settings.canDrawOverlays(ctx)) Root.run("appops set ${ctx.packageName} SYSTEM_ALERT_WINDOW allow")
    }

    /** Call when the app goes to the background. */
    fun show(ctx: Context) {
        app = ctx.applicationContext
        handler.removeCallbacks(tick)
        // Nothing to follow unless a job is running right now.
        if (Floating.tasks.any { !it.done && it.live() != null }) tick.run()
    }

    /** Call when the app is back on screen. */
    fun hide() {
        handler.removeCallbacks(tick)
        window?.let { try { it.manager.removeView(it) } catch (_: Exception) { } }
        window = null
    }

    private val tick = object : Runnable {
        override fun run() {
            val ctx = app ?: return
            if (Settings.canDrawOverlays(ctx)) {
                val running = Floating.tasks.filter { !it.done }.mapNotNull { t -> t.live()?.let { t to it } }
                val w = window ?: add(ctx)?.also { window = it }
                val first = running.firstOrNull()
                if (first == null) w?.update("IMG Mounter", "Task ended. Tap to open", -1f, true)
                else {
                    val (task, now) = first
                    val more = if (running.size > 1) " (+${running.size - 1})" else ""
                    val speed = if (running.size == 1 && Live.speed.isNotEmpty()) Live.speed + " · " else ""
                    w?.update((now.title ?: task.title) + more, speed + now.label, now.fraction, false)
                }
            }
            handler.postDelayed(this, 1000)
        }
    }

    /**
     * The same small panel as the in-app bubble: the waveform faint behind writing that stays put and
     * takes the waveform's colours, red where the swell passes under it.
     */
    private class Bubble(val manager: WindowManager, ctx: Context) : View(ctx) {
        private val d = resources.displayMetrics.density
        private var title = ""
        private var text = ""
        private var fraction = -1f
        private var done = false
        private val calm = 0xFFBDEBFA.toInt()
        private val hot = 0xFFFF3B3B.toInt()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val words = TextPaint(Paint.ANTI_ALIAS_FLAG)

        fun update(name: String, label: String, at: Float, ended: Boolean) {
            title = name; text = label.replace('\n', ' '); fraction = at; done = ended
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val now = SystemClock.uptimeMillis()
            val known = fraction >= 0f
            val swing = (now % 2600) / 2600f
            val spot = if (known) fraction.coerceIn(0f, 1f) else 1f - abs(2f * swing - 1f)
            fill.color = 0xFF0D1114.toInt()
            canvas.drawRoundRect(0f, 0f, w, h, 14 * d, 14 * d, fill)
            if (!done) {
                val count = 27
                val side = 8 * d
                val slot = (w - 2 * side) / count
                val tall = h - 12 * d
                for (i in 0 until count) {
                    val x = (i + 0.5f) / count
                    val near = exp(-((x - spot) * (x - spot)) / 0.006f)
                    val ripple = 0.5f + 0.5f * sin(2 * PI.toFloat() * ((now % 1600) / 800f) + i * 0.85f)
                    val bar = tall * (0.08f + 0.20f * ripple + near * (0.45f + 0.25f * ripple))
                    val left = side + i * slot + slot * 0.225f
                    val top = 4 * d + tall / 2 - bar / 2
                    fill.color = mix(calm, hot, (near * 1.4f).coerceAtMost(1f))
                    fill.alpha = 90
                    canvas.drawRoundRect(left, top, left + slot * 0.55f, top + bar, slot, slot, fill)
                }
                // The line along the bottom is the exact progress.
                fill.color = 0xFF2A343B.toInt()
                canvas.drawRect(12 * d, h - 4 * d, w - 12 * d, h - 2 * d, fill)
                fill.color = calm
                if (known) canvas.drawRect(12 * d, h - 4 * d, 12 * d + (w - 24 * d) * spot, h - 2 * d, fill)
            }
            words.color = calm
            words.shader = if (done) null else LinearGradient(
                (spot - 0.22f) * w, 0f, (spot + 0.22f) * w, 0f, intArrayOf(calm, hot, calm), null, Shader.TileMode.CLAMP
            )
            val share = if (done) "✓" else if (known) "${(fraction * 100).toInt()}%" else "…"
            words.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            words.textSize = 14 * d
            val shareWidth = words.measureText(share)
            canvas.drawText(share, w - 12 * d - shareWidth, h / 2 + 5 * d, words)
            val room = w - 32 * d - shareWidth
            fun line(value: String, size: Float, face: Typeface, y: Float) {
                words.typeface = face
                words.textSize = size * d
                val fitted = TextUtils.ellipsize(value, words, room, TextUtils.TruncateAt.END)
                canvas.drawText(fitted, 0, fitted.length, 12 * d, y, words)
            }
            line(title, 12f, Typeface.DEFAULT_BOLD, 21 * d)
            line(text, 10f, Typeface.DEFAULT, 37 * d)
            if (!done) postInvalidateDelayed(40)
        }

        private fun mix(a: Int, b: Int, t: Float) = Color.rgb(
            (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt()
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun add(ctx: Context): Bubble? {
        val d = ctx.resources.displayMetrics.density
        fun px(dp: Int) = (dp * d).toInt()
        val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val box = Bubble(manager, ctx)
        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
        val at = WindowManager.LayoutParams(
            px(188), px(50), type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.END; x = px(12); y = px(96) }

        // Drag to move, tap to return to the app.
        var downX = 0f; var downY = 0f; var fromX = 0; var fromY = 0; var dragged = false
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        box.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; fromX = at.x; fromY = at.y; dragged = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) > slop || abs(dy) > slop) dragged = true
                    // The position counts from the bottom right corner, so it moves against the finger.
                    if (dragged) { at.x = fromX - dx.toInt(); at.y = fromY - dy.toInt(); manager.updateViewLayout(v, at) }
                }
                MotionEvent.ACTION_UP -> if (!dragged) ctx.startActivity(
                    Intent(ctx, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                )
            }
            true
        }
        return try { manager.addView(box, at); box } catch (_: Exception) { null }
    }
}
