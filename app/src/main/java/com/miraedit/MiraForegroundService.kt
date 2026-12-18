package com.miraedit

import android.app.*
import android.content.*
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat

class MiraForegroundService : Service() {
    private var windowManager: WindowManager? = null
    private var bubble: LinearLayout? = null
    private var paused = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PAYWALL -> { paused = true; updateNotification("Paused at a payment screen. Please review it."); speak("Yahan paid ya Pro screen dikh rahi hai. Main pause hoon, aap review kar lo."); refreshBubble() }
                ACTION_BUBBLE -> when (intent.getStringExtra(EXTRA_COMMAND)) {
                    "PAUSE" -> { paused = true; updateNotification("Mira is paused"); refreshBubble() }
                    "RESUME" -> { paused = false; updateNotification("Mira is active"); refreshBubble() }
                    "STOP" -> stopSelf()
                    else -> Unit
                }
                else -> Unit
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        createChannel()
        val filter = IntentFilter().apply { addAction(ACTION_PAYWALL); addAction(ACTION_BUBBLE) }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_PAUSE -> { paused = true; updateNotification("Mira is paused"); refreshBubble() }
            ACTION_RESUME -> { paused = false; updateNotification("Mira is active"); refreshBubble() }
            ACTION_START, null -> { paused = false; startForeground(NOTIFICATION_ID, buildNotification("Mira is active")); showBubbleIfAllowed() }
            else -> Unit
        }
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "Mira assistant", NotificationManager.IMPORTANCE_LOW).apply { description = "Mira status and emergency stop" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(line: String): Notification {
        val stop = PendingIntent.getService(this, 2, Intent(this, MiraForegroundService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 3, packageManager.getLaunchIntentForPackage(packageName) ?: Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Mira is active")
            .setContentText(line)
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_media_pause, "Emergency Stop", stop)
            .build()
    }
    private fun updateNotification(line: String) { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(line)) }

    private fun showBubbleIfAllowed() {
        if (!Settings.canDrawOverlays(this) || bubble != null) return
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 12, 14, 12)
            setBackgroundColor(Color.rgb(20, 34, 48))
        }
        val title = TextView(this).apply { text = "✦ MIRA"; setTextColor(Color.rgb(85, 230, 209)); textSize = 12f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER }
        panel.addView(title)
        panel.addView(button(if (paused) "Resume" else "Pause") { sendBubble(if (paused) "RESUME" else "PAUSE") })
        panel.addView(button("Emergency Stop") { sendBubble("STOP") }.apply { setTextColor(Color.rgb(255, 117, 147)) })
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.END; x = 12; y = 220 }
        runCatching { windowManager?.addView(panel, params); bubble = panel }
    }
    private fun button(label: String, click: () -> Unit) = Button(this).apply { text = label; textSize = 11f; setOnClickListener { click() } }
    private fun refreshBubble() {
        val old = bubble ?: return
        runCatching { windowManager?.removeView(old) }; bubble = null; showBubbleIfAllowed()
    }
    private fun sendBubble(command: String) { sendBroadcast(Intent(ACTION_BUBBLE).setPackage(packageName).putExtra(EXTRA_COMMAND, command)) }
    private fun speak(line: String) { MiraSpeaker.say(applicationContext, line) }

    override fun onDestroy() {
        runCatching { unregisterReceiver(receiver) }
        bubble?.let { runCatching { windowManager?.removeView(it) } }; bubble = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "mira_assistant"
        const val NOTIFICATION_ID = 812
        const val ACTION_START = "com.miraedit.action.START"
        const val ACTION_STOP = "com.miraedit.action.STOP"
        const val ACTION_PAUSE = "com.miraedit.action.PAUSE"
        const val ACTION_RESUME = "com.miraedit.action.RESUME"
        const val ACTION_PAYWALL = "com.miraedit.action.PAYWALL"
        const val ACTION_BUBBLE = "com.miraedit.action.BUBBLE"
        const val EXTRA_COMMAND = "command"
    }
}

object MiraSpeaker {
    private val lock = Any()
    @Volatile private var engine: TextToSpeech? = null
    @Volatile private var ready = false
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
