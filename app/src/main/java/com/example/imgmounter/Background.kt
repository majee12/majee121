package com.example.imgmounter

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.View
import android.widget.RemoteViews
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicInteger

/** State of the flash job. It lives outside the screen so the job survives the screen being rebuilt. */
object FlashState {
    val running = mutableStateOf(false)
    val phase = mutableStateOf("")
    val frac = mutableFloatStateOf(-1f)
    val status = mutableStateOf("")
    val job = mutableStateOf<Job?>(null)
}

/** Long jobs run here, not in a screen's scope, with a foreground service and wake lock while they last. */
object Background {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val active = AtomicInteger(0)

    suspend fun <T> working(ctx: Context, block: suspend () -> T): T {
        active.incrementAndGet()
        try {
            startService(ctx)
            return block()
        } finally { active.decrementAndGet() }  // The service notices and stops itself.
    }

    fun startService(ctx: Context) {
        val i = Intent(ctx.applicationContext, KeepAliveService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.applicationContext.startForegroundService(i)
            else ctx.applicationContext.startService(i)
        } catch (_: Exception) { } // The system refuses starts from the background; the job still runs.
    }

    fun askNotifications(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
    }

    fun batteryUnrestricted(ctx: Context): Boolean =
        (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)

    @SuppressLint("BatteryLife")
    fun askBattery(ctx: Context) {
        try {
            ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + ctx.packageName)))
        } catch (_: Exception) {
            ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

class KeepAliveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loop: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Background work", NotificationManager.IMPORTANCE_LOW))
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, build())
        holdWake()
        if (loop?.isActive != true) loop = scope.launch {
            while (true) {
                delay(1000)
                if (Background.active.get() == 0 && !Prefs.keepRunning) break
                holdWake()
                nm.notify(1, build())
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Keeps the CPU awake only while something is actually running. */
    private fun holdWake() {
        if (Background.active.get() > 0) {
            if (wake?.isHeld != true) wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "imgmounter:work")
                .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        } else release()
    }

    private fun release() { wake?.let { if (it.isHeld) it.release() }; wake = null }

    private fun build(): Notification {
        val busy = Background.active.get() > 0
        val flashing = FlashState.running.value
        // A background download has no Operation of its own, so the notification reads it directly.
        val download = if (flashing || Operation.title.isNotEmpty()) null
            else Downloads.floating().firstOrNull { it.state == DlState.RUNNING }
        val title = if (!busy) "IMG Mounter" else if (flashing) "Writing drive" else download?.title ?: Operation.title.ifEmpty { "Working…" }
        val text = if (!busy) "Ready in the background" else if (flashing) FlashState.phase.value else download?.info ?: Operation.label
        val fraction = if (flashing) FlashState.frac.floatValue else download?.fraction ?: Operation.fraction
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        b.setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle(title).setContentText(text)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
        if (busy) {
            // Our own layouts, so the bar looks like the in-app one. The system still draws the header around them.
            val percent = if (fraction >= 0f) (fraction * 100).toInt().coerceIn(1, 100) else -1
            fun views(layout: Int) = RemoteViews(packageName, layout).apply {
                val known = percent >= 0
                setViewVisibility(R.id.bar, if (known) View.VISIBLE else View.GONE)
                setViewVisibility(R.id.busy, if (known) View.GONE else View.VISIBLE)
                if (known) setProgressBar(R.id.bar, 100, percent, false)
            }
            val small = views(R.layout.notification_small).apply {
                setTextViewText(R.id.title, listOf(title, if (percent >= 0) "$percent%" else "", Live.speed).filter { it.isNotEmpty() }.joinToString("  "))
                setTextViewText(R.id.file, Live.lines.lastOrNull() ?: text)
            }
            val big = views(R.layout.notification_big).apply {
                setTextViewText(R.id.title, title)
                setTextViewText(R.id.percent, if (Live.speed.isEmpty()) "$percent%" else "$percent%  ·  ${Live.speed}")
                setViewVisibility(R.id.percent, if (percent >= 0) View.VISIBLE else View.GONE)
                setTextViewText(R.id.label, if (percent < 0 && Live.speed.isNotEmpty()) "$text · ${Live.speed}" else text)
                setTextViewText(R.id.file, Live.lines.lastOrNull().orEmpty())
            }
            b.setStyle(Notification.DecoratedCustomViewStyle()).setCustomContentView(small).setCustomBigContentView(big)
        }
        return b.build()
    }

    override fun onDestroy() { release(); scope.cancel() }

    private companion object { const val CHANNEL = "work" }
}
