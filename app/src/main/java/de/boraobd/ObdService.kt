package de.boraobd

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * Foreground service: keeps the connection and the logbook running while the screen shows
 * something else (e.g. CarPlay). Shows a notification and, if enabled, the floating display.
 */
class ObdService : Service(), EngineListener {

    companion object {
        private const val CHANNEL = "obd"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "de.boraobd.STOP"

        /** Starts the service; only with Bluetooth permission (otherwise Android refuses it). */
        fun start(ctx: Context) {
            val engine = Engine.get(ctx)
            if (!engine.hasBtPermission()) return
            val i = Intent(ctx, ObdService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (e: Exception) {
                engine.diag.add("Hintergrunddienst nicht gestartet: ${e.message}")
            }
        }
    }

    private lateinit var engine: Engine
    private var overlayView: OverlayView? = null
    private var lastNotifyMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        engine = Engine.get(this)
        createChannel()
        try {
            val n = notification(engine.statusText)
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        // GPS for the trip map keeps working with the screen on CarPlay
                        (if (Engine.get(this).hasGpsPermission()) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0),
                )
            } else {
                startForeground(NOTIFICATION_ID, n)
            }
        } catch (e: Exception) {
            engine.diag.add("Vordergrund-Dienst abgelehnt: ${e.message}")
        }
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(powerReceiver, filter)
        engine.addListener(this)
        engine.start()
        engine.diag.add("Hintergrunddienst läuft")
        updateOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            engine.stopAll()
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private val powerReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context?, i: Intent?) {
            i?.action?.let { engine.onPowerEvent(it) }
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(powerReceiver)
        } catch (e: Exception) {
        }
        engine.removeListener(this)
        removeOverlay()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else stopForeground(true)
    }

    // ---------- Notification ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Verbindung zum Auto", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Zeigt an, dass OBD2 Board im Hintergrund verbunden ist"
                setShowBadge(false)
            },
        )
    }

    @Suppress("DEPRECATION")
    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ObdService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_engine)
            .setContentTitle("OBD2 Board")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stop), "Beenden", stop).build(),
            )
            .build()
    }

    private fun updateNotification(text: String) {
        val now = System.currentTimeMillis()
        if (now - lastNotifyMs < 5000) return
        lastNotifyMs = now
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(text))
        } catch (_: Exception) {
        }
    }

    // ---------- EngineListener ----------

    override fun onLive(state: LiveState) {
        val v = state.value
        val text = when {
            v == null -> engine.statusText
            state.moving -> String.format(Locale.GERMANY, "%.1f l/100 km", v)
            else -> String.format(Locale.GERMANY, "%.1f l/h im Stand", v)
        } + engine.trip.let { t ->
            if (t.active) String.format(Locale.GERMANY, " · Fahrt %.1f km · %.2f €", t.km, t.cost) else ""
        }
        updateNotification(text)
        overlayView?.show(state)
    }

    override fun onStatus(text: String, ok: Boolean) {
        lastNotifyMs = 0
        updateNotification(text)
    }

    override fun onSettingsChanged() = updateOverlay()

    // ---------- Floating display over CarPlay ----------

    private fun canOverlay() = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)

    private fun updateOverlay() {
        val want = engine.overlay && !engine.activityVisible && engine.isRunning && canOverlay()
        if (want && overlayView == null) {
            overlayView = try {
                OverlayView(this, engine).also { it.attach() }
            } catch (e: Exception) {
                engine.diag.add("Schwebende Anzeige nicht möglich: ${e.message}")
                null
            }
            engine.lastLive?.let { overlayView?.show(it) }
        } else if (!want && overlayView != null) {
            removeOverlay()
        }
    }

    private fun removeOverlay() {
        overlayView?.detach()
        overlayView = null
    }
}

/** Small draggable card with the current consumption. Tap opens the app. */
class OverlayView(private val ctx: Context, private val engine: Engine) {
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    private val value = TextView(ctx).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        setTextColor(Theme.TEXT)
        text = "–"
        includeFontPadding = false
    }
    private val unit = TextView(ctx).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(Theme.MUTED)
        text = "l/100 km"
    }
    private val view = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = GradientDrawable().apply {
            setColor(Color.argb(235, 22, 24, 31))
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Theme.BORDER)
        }
        addView(value)
        addView(unit)
    }

    @Suppress("DEPRECATION")
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = engine.prefs.getInt("overlayX", dp(24))
        y = engine.prefs.getInt("overlayY", dp(24))
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (moved || dx * dx + dy * dy > dp(8) * dp(8)) {
                        moved = true
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        wm.updateViewLayout(view, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        engine.prefs.edit().putInt("overlayX", params.x).putInt("overlayY", params.y).apply()
                    } else {
                        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            }
            true
        }
        wm.addView(view, params)
    }

    fun detach() {
        try {
            wm.removeView(view)
        } catch (_: Exception) {
        }
    }

    fun show(state: LiveState) {
        val v = state.value
        value.text = if (v == null) "–" else String.format(Locale.GERMANY, "%.1f", v)
        value.setTextColor(if (v != null && state.moving) Theme.zone(v) else Theme.TEXT)
        unit.text = if (state.moving) "l/100 km" else "l/h"
    }
}

/** Starts the service (and optionally the app) when the head unit boots. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val engine = Engine.get(ctx)
        engine.diag.add("Systemstart erkannt: ${intent.action}")
        if (!engine.autostart) return
        if (Build.VERSION.SDK_INT >= 31 &&
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return
        ObdService.start(ctx)
        val mayOpen = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx)
        if (engine.openOnBoot && mayOpen) {
            try {
                ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                engine.diag.add("App-Start nach Systemstart abgelehnt: ${e.message}")
            }
        }
    }
}
