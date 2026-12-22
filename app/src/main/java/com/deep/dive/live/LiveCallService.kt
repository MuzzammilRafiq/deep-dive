package com.deep.dive.live

import android.Manifest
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
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.deep.dive.BuildConfig.APP_NAME
import com.deep.dive.log.AppLog
import com.deep.dive.log.Log
import com.deep.dive.R
import com.deep.dive.i18n.tr
import com.deep.dive.ui.MainActivity

private const val TAG = "LiveCallService"

/**
 * The "on a call" notification of a Gemini Live call. Once deep-dive leaves its own screen to operate another app, Android
 * would hand it a silent mic and let its network sleep; a microphone foreground service keeps both going.
 */
class LiveCallService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var openIntent: PendingIntent? = null
    private var hangUpIntent: PendingIntent? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, tr("Live calls", "라이브 통화"), NotificationManager.IMPORTANCE_LOW).apply {
                description = tr("Shown while you're on a call with $APP_NAME Live", "$APP_NAME Live와 통화하는 동안 표시돼요")
                setShowBadge(false)
            },
        )
        openIntent = PendingIntent.getActivity(
            this,
            OPEN_REQUEST,
            Intent(this, MainActivity::class.java)
                .setAction(ACTION_OPEN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        hangUpIntent = PendingIntent.getBroadcast(
            this,
            HANG_UP_REQUEST,
            Intent(this, LiveCallHangUpReceiver::class.java).setAction(LiveCallHangUpReceiver.ACTION_HANG_UP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            // No mic permission, or not allowed from the background. The call still works while deep-dive is on screen.
            Log.w(TAG, "couldn't go foreground: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        instance = this
        AppLog.d("live") { "the call service runs in the foreground" }
        holdAwake()
        // Not restarted if the app is killed: the call went with it.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        wifiLock = null
        super.onDestroy()
    }

    /** The CPU and Wi-Fi would otherwise doze off mid-call with the screen off. */
    private fun holdAwake() {
        try {
            if (wakeLock == null) {
                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vd:live-call")
                    .apply {
                        setReferenceCounted(false)
                        acquire(MAX_CALL_MS)
                    }
            }
            applyLowLatency()
        } catch (e: Exception) {
            Log.w(TAG, "couldn't keep the phone awake: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun applyLowLatency() {
        try {
            if (lowLatency) {
                val lock = wifiLock ?: applicationContext.getSystemService(WifiManager::class.java)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "vd:live-call")
                    .apply { setReferenceCounted(false) }
                    .also { wifiLock = it }
                if (!lock.isHeld) lock.acquire()
            } else {
                wifiLock?.takeIf { it.isHeld }?.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "couldn't update the Wi-Fi lock: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun showStatus() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        } catch (e: Exception) {
            Log.w(TAG, "updating the call notification failed: ${e.javaClass.simpleName}")
        }
    }

    private fun notification(): Notification {
        val open = openIntent ?: PendingIntent.getActivity(
            this,
            OPEN_REQUEST,
            Intent(this, MainActivity::class.java)
                .setAction(ACTION_OPEN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val hangUp = hangUpIntent ?: PendingIntent.getBroadcast(
            this,
            HANG_UP_REQUEST,
            Intent(this, LiveCallHangUpReceiver::class.java).setAction(LiveCallHangUpReceiver.ACTION_HANG_UP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_phoneuse)
            .setContentTitle("$APP_NAME Live")
            .setContentText(status)
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setWhen(startedAt)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .addAction(Notification.Action.Builder(null as Icon?, tr("Hang up", "끊기"), hangUp).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "vd-live-call-v1"
        private const val NOTIFICATION_ID = 4318
        private const val OPEN_REQUEST = 4318
        private const val HANG_UP_REQUEST = 4319
        private const val ACTION_OPEN = "com.deep.dive.live.OPEN"

        /** A forgotten call doesn't hold the phone awake forever. */
        private const val MAX_CALL_MS = 3 * 60 * 60_000L

        private val main by lazy { Handler(Looper.getMainLooper()) }

        /** The service while it's in the foreground. Main thread only. */
        private var instance: LiveCallService? = null

        @Volatile private var onHangUp: (() -> Unit)? = null
        @Volatile private var status = ""
        @Volatile private var startedAt = 0L
        @Volatile private var lowLatency = true

        internal fun begin(context: Context, onHangUp: () -> Unit) {
            this.onHangUp = onHangUp
            status = tr("Connecting…", "연결 중…")
            startedAt = System.currentTimeMillis()
            lowLatency = true
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "no microphone permission, so no call service")
                return
            }
            try {
                // Not startForegroundService: that one crashes the app when the call ends, or is refused the mic,
                // before the service has gone foreground. A call starts with deep-dive on screen, where this is allowed.
                context.startService(Intent(context, LiveCallService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "couldn't start the call service: ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        internal fun update(text: String) {
            if (text == status) return
            status = text
            // On the main thread, where the service also ends, so an update can't bring back a finished call's notification.
            main.post { instance?.showStatus() }
        }

        internal fun setLowLatency(active: Boolean) {
            if (active == lowLatency) return
            lowLatency = active
            main.post { instance?.applyLowLatency() }
        }

        internal fun end(context: Context) {
            onHangUp = null
            context.stopService(Intent(context, LiveCallService::class.java))
        }

        internal fun hangUp(context: Context) {
            val callback = onHangUp
            end(context)
            callback?.invoke()
        }
    }
}

/** The notification's Hang up button. */
class LiveCallHangUpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AppLog.i("live") { "hang up pressed on the notification" }
        if (intent.action == ACTION_HANG_UP) LiveCallService.hangUp(context.applicationContext)
    }

    companion object {
        internal const val ACTION_HANG_UP = "com.deep.dive.live.HANG_UP"
    }
}

/** [start] while deep-dive is on screen: Android only lets a foreground app keep its mic. */
class AndroidLiveForegroundHost(private val context: Context) : LiveForegroundHost {
    override fun start(onHangUp: () -> Unit) = LiveCallService.begin(context.applicationContext, onHangUp)
    override fun updateStatus(text: String) = LiveCallService.update(text)
    override fun setLowLatency(active: Boolean) = LiveCallService.setLowLatency(active)
    override fun stop() = LiveCallService.end(context.applicationContext)
}
