package com.miraedit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.max

class MiraForegroundService : Service(), MiraState.Listener {
    private val handler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var bubble: LinearLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var titleText: TextView? = null
    private var actionText: TextView? = null
    private var hintText: TextView? = null
    private var pauseButton: Button? = null
    private var stopButton: Button? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastPaywallSpeechAt = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PAYWALL -> handlePaywall()
                ACTION_BUBBLE -> when (intent.getStringExtra(EXTRA_COMMAND)) {
                    "PAUSE" -> setPausedByUser(true)
                    "RESUME" -> setPausedByUser(false)
                    "STOP" -> stopAssistant()
                    else -> Unit
                }
                ACTION_TOGGLE_PAUSE -> setPausedByUser(!MiraState.paused)
                ACTION_PAUSE -> setPausedByUser(true)
                ACTION_RESUME -> setPausedByUser(false)
                Intent.ACTION_SCREEN_OFF -> {
                    MiraState.screenOn = false
                    MiraState.notifyChanged()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    MiraState.screenOn = true
                    MiraState.notifyChanged()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        MiraState.addListener(this)
        val filter = IntentFilter().apply {
            addAction(ACTION_PAYWALL)
            addAction(ACTION_BUBBLE)
            addAction(ACTION_TOGGLE_PAUSE)
            addAction(ACTION_PAUSE)
            addAction(ACTION_RESUME)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAssistant()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> setPausedByUser(true)
            ACTION_RESUME -> setPausedByUser(false)
            ACTION_TOGGLE_PAUSE -> setPausedByUser(!MiraState.paused)
            ACTION_PAYWALL -> handlePaywall()
            ACTION_BUBBLE -> when (intent.getStringExtra(EXTRA_COMMAND)) {
                "PAUSE" -> setPausedByUser(true)
                "RESUME" -> setPausedByUser(false)
                "STOP" -> {
                    stopAssistant()
                    return START_NOT_STICKY
                }
            }
            ACTION_START, null -> {
                if (!MiraState.serviceRunning) {
                    // Fresh start or START_STICKY restart after the system killed us.
                    MiraState.paused = false
                    MiraState.pauseReason = ""
                    if (!MiraState.automationActive && !MiraState.goalRunning) {
                        MiraState.action = "Mira is active — waiting for your choice"
                    }
                    MiraState.hint = ""
                }
                MiraState.serviceRunning = true
                ensureForeground()
                acquireWakeLock()
                ensureBubble()
                updateUi()
                return START_STICKY
            }
            else -> Unit
        }
        MiraState.serviceRunning = true
        ensureForeground()
        acquireWakeLock()
        updateUi()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the foreground service + overlay alive when the user switches to CapCut/VN.
        super.onTaskRemoved(rootIntent)
    }

    override fun onMiraStateChanged() {
        handler.post { updateUi() }
    }

    private fun togglePause() {
        setPausedByUser(!MiraState.paused)
    }

    private fun setPausedByUser(paused: Boolean) {
        if (paused) {
            MiraState.paused = true
            MiraState.pauseReason = "manual"
            MiraState.notifyChanged()
            speak("Mira pause ho gayi hai.")
        } else {
            MiraState.paused = false
            MiraState.pauseReason = ""
            MiraState.notifyChanged()
            speak("Mira wapas active hai.")
        }
    }

    private fun handlePaywall() {
        if (MiraState.paused && MiraState.pauseReason == "paywall") return
        MiraState.paused = true
        MiraState.pauseReason = "paywall"
        MiraState.hint = "Pro/paywall screen detected — review and tap Resume."
        if (MiraState.automationActive || MiraState.currentPackage.isNotBlank()) {
            MiraState.setAction(MiraState.currentPackage, "Paused at Pro/paywall screen")
        } else {
            MiraState.notifyChanged()
        }
        val now = System.currentTimeMillis()
        if (now - lastPaywallSpeechAt > 4000) {
            lastPaywallSpeechAt = now
            speak("Yahan Pro paywall aa gaya hai, main ruk gayi hoon—aap choose karke Resume dabao.")
        }
    }

    private fun stopAssistant() {
        MiraBrain.cancelActive()
        MiraAccessibilityService.instance?.stopAutomation("Stopped by user")
        MiraState.stopAutomation("Mira stopped")
        MiraState.serviceRunning = false
        MiraState.notifyChanged()
        stopSelf()
    }

    private fun ensureForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Mira assistant",
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = "Mira live status, Pause/Resume and emergency Stop" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val paused = MiraState.paused
        val title = when {
            paused -> "Mira paused"
            MiraState.goalRunning && MiraState.goalTotal > 0 ->
                "MiraMind ${MiraState.goalStep.coerceAtLeast(1)}/${MiraState.goalTotal} • Goal"
            MiraState.automationActive && MiraState.currentApp.isNotBlank() -> "Mira auto-editing • ${MiraState.currentApp}"
            else -> "Mira is active"
        }
        val body = buildString {
            append(MiraState.action.ifBlank { "Mira is active" })
            if (MiraState.hint.isNotBlank()) append(" • ").append(MiraState.hint)
        }
        val toggle = PendingIntent.getService(
            this,
            1,
            Intent(this, MiraForegroundService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            2,
            Intent(this, MiraForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            this,
            3,
            packageManager.getLaunchIntentForPackage(packageName) ?: Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (paused) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (paused) "Resume" else "Pause",
                toggle,
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop)
            .build()
    }

    private fun updateNotification() {
        if (!MiraState.serviceRunning) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun updateUi() {
        if (!MiraState.serviceRunning) return
        updateNotification()
        ensureBubble()
        applyBubbleState()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiraEdit:assistant").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun dp(value: Int): Int = Math.round(value * resources.displayMetrics.density)

    private fun ensureBubble() {
        if (bubble != null) return
        if (!MiraState.serviceRunning) return
        if (!Settings.canDrawOverlays(this)) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val prefs = getSharedPreferences(BUBBLE_PREFS, MODE_PRIVATE)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.argb(240, 15, 27, 40))
                setStroke(dp(1), Color.rgb(85, 230, 209))
            }
        }

        val title = TextView(this).apply {
            text = "✦ MIRA"
            setTextColor(Color.rgb(85, 230, 209))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
        }
        val action = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            maxWidth = dp(210)
            maxLines = 4
            setPadding(0, dp(4), 0, 0)
            text = MiraState.action
        }
        val hint = TextView(this).apply {
            setTextColor(Color.rgb(255, 210, 125))
            textSize = 11f
            maxWidth = dp(210)
            maxLines = 5
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val pause = makeBubbleButton(if (MiraState.paused) "▶ Resume" else "⏸ Pause") {
            setPausedByUser(!MiraState.paused)
        }.apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.rgb(34, 62, 82))
            }
            setTextColor(Color.rgb(190, 245, 235))
        }
        val stop = makeBubbleButton("■ STOP") {
            stopAssistant()
        }.apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.rgb(220, 45, 70))
            }
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        val pauseLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
        }
        val stopLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        buttons.addView(pause, pauseLp)
        buttons.addView(stop, stopLp)
        panel.addView(title)
        panel.addView(action)
        panel.addView(hint)
        panel.addView(buttons)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", dp(10))
            y = prefs.getInt("y", dp(180))
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        attachDrag(panel, params)
        runCatching { wm.addView(panel, params) }
        bubble = panel
        bubbleParams = params
        titleText = title
        actionText = action
        hintText = hint
        pauseButton = pause
        stopButton = stop
    }

    private fun makeBubbleButton(label: String, click: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 10f
            isAllCaps = false
            minimumHeight = 0
            minimumWidth = 0
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setOnClickListener { click() }
        }
    }

    private fun attachDrag(view: View, params: WindowManager.LayoutParams) {
        val prefs = getSharedPreferences(BUBBLE_PREFS, MODE_PRIVATE)
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false
        view.setOnTouchListener { touched, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > dp(4) || abs(dy) > dp(4)) dragging = true
                    val metrics = resources.displayMetrics
                    val viewWidth = touched.width.coerceAtLeast(dp(120))
                    val viewHeight = touched.height.coerceAtLeast(dp(80))
                    params.x = (startX + dx).coerceIn(0, max(0, metrics.widthPixels - viewWidth))
                    params.y = (startY + dy).coerceIn(0, max(0, metrics.heightPixels - viewHeight))
                    runCatching { windowManager?.updateViewLayout(view, params) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        prefs.edit().putInt("x", params.x).putInt("y", params.y).apply()
                    }
                    dragging
                }
                else -> false
            }
        }
    }

    private fun applyBubbleState() {
        val app = MiraState.currentApp.ifBlank { "Active" }
        titleText?.text = when {
            MiraState.paused -> "✦ MIRA • PAUSED"
            MiraState.goalRunning && MiraState.goalTotal > 0 ->
                "✦ MIRA • GOAL ${MiraState.goalStep.coerceIn(1, MiraState.goalTotal)}/${MiraState.goalTotal}"
            else -> "✦ MIRA • $app"
        }
        actionText?.text = MiraState.action.ifBlank { "Mira is ready" }
        val hint = MiraState.hint
        hintText?.text = hint
        hintText?.visibility = if (hint.isBlank()) View.GONE else View.VISIBLE
        pauseButton?.text = if (MiraState.paused) "▶ Resume" else "⏸ Pause"
        stopButton?.text = "■ STOP"
    }

    private fun speak(line: String) {
        MiraSpeaker.say(applicationContext, line)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        MiraState.removeListener(this)
        runCatching { unregisterReceiver(receiver) }
        bubble?.let { runCatching { windowManager?.removeView(it) } }
        bubble = null
        titleText = null
        actionText = null
        hintText = null
        pauseButton = null
        stopButton = null
        releaseWakeLock()
        if (MiraState.serviceRunning) {
            MiraBrain.cancelActive()
            MiraState.serviceRunning = false
            if (MiraState.automationActive || MiraState.goalRunning) {
                MiraAccessibilityService.instance?.stopAutomation("Mira stopped")
                MiraState.stopAutomation("Mira stopped")
            }
            MiraState.notifyChanged()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "mira_assistant"
        const val NOTIFICATION_ID = 812
        private const val BUBBLE_PREFS = "mira_bubble_v2"
        const val ACTION_START = "com.miraedit.action.START"
        const val ACTION_STOP = "com.miraedit.action.STOP"
        const val ACTION_PAUSE = "com.miraedit.action.PAUSE"
        const val ACTION_RESUME = "com.miraedit.action.RESUME"
        const val ACTION_TOGGLE_PAUSE = "com.miraedit.action.TOGGLE_PAUSE"
        const val ACTION_PAYWALL = "com.miraedit.action.PAYWALL"
        const val ACTION_BUBBLE = "com.miraedit.action.BUBBLE"
        const val EXTRA_COMMAND = "command"
    }
}

object MiraSpeaker {
    private val lock = Any()
    @Volatile
    private var engine: TextToSpeech? = null
    @Volatile
    private var ready = false
    private var pending: String? = null

    fun say(context: Context, message: String) {
        synchronized(lock) {
            val current = engine
            if (current != null && ready) {
                current.speak(message, TextToSpeech.QUEUE_FLUSH, null, "mira-service")
                return
            }
            pending = message
            if (current == null) {
                engine = TextToSpeech(context.applicationContext) { result ->
                    val tts = engine
                    if (result == TextToSpeech.SUCCESS && tts != null) {
                        MiraTts.applyPreferredVoice(tts)
                        tts.setSpeechRate(0.96f)
                        tts.setPitch(1.04f)
                        val line = synchronized(lock) {
                            ready = true
                            val queued = pending
                            pending = null
                            queued
                        }
                        if (line != null) {
                            tts.speak(line, TextToSpeech.QUEUE_FLUSH, null, "mira-service")
                        }
                    }
                }
            }
        }
    }
}
