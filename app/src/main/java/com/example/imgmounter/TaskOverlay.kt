package com.example.imgmounter

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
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
        if (Floating.tasks.any { !it.done && it.live() != null } || Downloads.floating().any { it.state == DlState.RUNNING }) tick.run()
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
                val download = Downloads.floating().firstOrNull()
                if (first == null && download != null) {
                    val count = Downloads.floating().size
                    val more = if (count > 1) " (+${count - 1})" else ""
                    w?.update(download.title + more, download.info.ifEmpty { "Starting…" }, download.fraction, false)
                } else if (first == null) w?.update("IMG Mounter", "Task ended. Tap to open", -1f, true)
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

    /** The same floating bar as inside the app, drawn by the same code. */
    private class Bubble(val manager: WindowManager, ctx: Context) : View(ctx) {
        private var title = ""
        private var text = ""
        private var fraction = -1f
        private var done = false

        fun update(name: String, label: String, at: Float, ended: Boolean) {
            title = name; text = label; fraction = at; done = ended
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            drawBubble(
                canvas, width.toFloat(), height.toFloat(), resources.displayMetrics.density, lookOf(context, Prefs.bubbleLook),
                Prefs.bubbleOpacity, title, text, fraction, done, SystemClock.uptimeMillis()
            )
            if (!done) postInvalidateDelayed(40)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun add(ctx: Context): Bubble? {
        val d = ctx.resources.displayMetrics.density
        fun px(dp: Int) = (dp * d).toInt()
        val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val box = Bubble(manager, ctx)
        val (wide, high) = bubbleSize(Prefs.bubbleSize)
        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
        val at = WindowManager.LayoutParams(
            px(wide), px(high), type,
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
