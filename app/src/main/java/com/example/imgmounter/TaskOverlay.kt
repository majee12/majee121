package com.example.imgmounter

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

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
        window?.let { try { it.manager.removeView(it.view) } catch (_: Exception) { } }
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
                    val speed = if (running.size == 1 && Live.speed.isNotEmpty()) "\n" + Live.speed else ""
                    w?.update((now.title ?: task.title) + more, now.label + speed, now.fraction, false)
                }
            }
            handler.postDelayed(this, 1000)
        }
    }

    private class Bubble(val manager: WindowManager, val view: View, val ring: Ring, val title: TextView, val text: TextView) {
        fun update(name: String, label: String, fraction: Float, done: Boolean) {
            title.text = name; text.text = label
            ring.fraction = fraction; ring.done = done; ring.invalidate()
        }
    }

    /** A progress ring with the percentage in it; it turns while the amount of work is unknown. */
    private class Ring(ctx: Context) : View(ctx) {
        var fraction = -1f
        var done = false
        private val d = resources.displayMetrics.density
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5 * d; strokeCap = Paint.Cap.ROUND }
        private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14 * d; textAlign = Paint.Align.CENTER; color = Color.WHITE; isFakeBoldText = true }

        override fun onDraw(canvas: Canvas) {
            val edge = 3 * d
            arc.color = 0xFF3D4A33.toInt()
            canvas.drawOval(edge, edge, width - edge, height - edge, arc)
            arc.color = 0xFFA9C497.toInt()
            val known = fraction >= 0f
            val start = if (done || known) -90f else (android.os.SystemClock.uptimeMillis() / 4 % 360).toFloat()
            val sweep = if (done) 360f else if (known) 360f * fraction.coerceIn(0f, 1f) else 90f
            canvas.drawArc(edge, edge, width - edge, height - edge, start, sweep, false, arc)
            val inside = if (done) "✓" else if (known) "${(fraction * 100).toInt()}%" else "…"
            canvas.drawText(inside, width / 2f, height / 2f - (words.ascent() + words.descent()) / 2, words)
            if (!done && !known) postInvalidateDelayed(32)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun add(ctx: Context): Bubble? {
        val d = ctx.resources.displayMetrics.density
        fun px(dp: Int) = (dp * d).toInt()
        fun line(size: Float, lines: Int, colour: Int) = TextView(ctx).apply {
            textSize = size; maxLines = lines; ellipsize = TextUtils.TruncateAt.END; setTextColor(colour); maxWidth = px(170)
        }
        val ring = Ring(ctx)
        val title = line(14f, 1, Color.WHITE)
        val text = line(12f, 3, 0xFFCFD6C8.toInt())
        val words = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(text) }
        val box = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(8), px(8), px(18), px(8))
            background = GradientDrawable().apply { cornerRadius = 100 * d; setColor(0xF2293420.toInt()) }
            addView(ring, LinearLayout.LayoutParams(px(56), px(56)).apply { marginEnd = px(10) })
            addView(words)
        }
        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
        val at = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.END; x = px(12); y = px(96) }
        val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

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
        return try { manager.addView(box, at); Bubble(manager, box, ring, title, text) } catch (_: Exception) { null }
    }
}
