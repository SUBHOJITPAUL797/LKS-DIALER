package com.example.services

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.data.repository.FirebaseManager
import com.example.util.LksRingtoneManager

/**
 * LksKeepAliveService
 * Industry-standard persistent foreground service (like WhatsApp/Telegram) that:
 * 1. Keeps the app process alive 24/7 so FCM messages are received instantly
 * 2. Plays incoming call ringtone from ALREADY-RUNNING foreground context
 *    (no background service start restrictions — the service is ALREADY in foreground)
 * 3. Periodically refreshes FCM token (every 6 hours) — write-only to Firestore
 *
 * Why ringtone is played here (not FloatingCallBubbleService):
 * Android 12+ restricts starting NEW foreground services from background.
 * On locked/idle screens, startForegroundService() fails silently.
 * Since this service is ALREADY foreground, it can play audio immediately.
 * This is exactly how WhatsApp and Telegram handle it.
 */
class LksKeepAliveService : Service() {

    companion object {
        private const val TAG = "LksKeepAlive"
        private const val CHANNEL_ID = "keep_alive_channel"
        private const val NOTIFICATION_ID = 3001
        private const val TOKEN_REFRESH_INTERVAL = 6 * 60 * 60 * 1000L // 6 hours

        const val ACTION_START_RINGTONE = "com.example.action.START_RINGTONE"
        const val ACTION_STOP_RINGTONE = "com.example.action.STOP_RINGTONE"
        const val ACTION_SILENCE_RINGTONE = "com.example.action.SILENCE_RINGTONE"
        const val ACTION_RESURRECT_KEEP_ALIVE = "com.example.action.RESURRECT_KEEP_ALIVE"
        const val ACTION_WATCHDOG_HEARTBEAT = "com.example.action.WATCHDOG_HEARTBEAT"
        private const val WATCHDOG_INTERVAL = 60 * 60 * 1000L // 1 hour

        sealed interface KeepAliveRingState {
            data object Idle : KeepAliveRingState
            data class Ringing(val callerNumber: String) : KeepAliveRingState
        }

        @Volatile
        var instance: LksKeepAliveService? = null
            private set

        @Volatile
        var ringState: KeepAliveRingState = KeepAliveRingState.Idle
            private set

        val isRinging: Boolean
            get() = ringState is KeepAliveRingState.Ringing

        /**
         * Start ringtone from the already-running keep-alive service.
         * This is 100% reliable because the service is ALREADY in foreground.
         */
        fun startRingtone(context: Context, callerNumber: String) {
            val intent = Intent(context, LksKeepAliveService::class.java).apply {
                action = ACTION_START_RINGTONE
                putExtra("caller_number", callerNumber)
            }
            try {
                context.startService(intent) // NOT startForegroundService — already foreground
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send ringtone intent: ${e.message}")
            }
        }

        /**
         * Stop ringtone playback.
         */
        fun stopRingtone(context: Context) {
            val intent = Intent(context, LksKeepAliveService::class.java).apply {
                action = ACTION_STOP_RINGTONE
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send stop ringtone intent: ${e.message}")
                // Direct call as fallback
                instance?.stopRingingInternal()
            }
        }

        /**
         * Silence ringtone (volume button press). Stops audio but keeps vibration pattern info.
         */
        fun silenceRingtone(context: Context) {
            val intent = Intent(context, LksKeepAliveService::class.java).apply {
                action = ACTION_SILENCE_RINGTONE
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send silence intent: ${e.message}")
                instance?.stopRingingInternal()
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var tokenRefreshRunnable: Runnable? = null
    private var ringtonePlayer: MediaPlayer? = null
    private var ringtoneObject: Ringtone? = null
    private var vibrator: Vibrator? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        startServiceForeground()
        scheduleTokenRefresh()
        schedulePeriodicWatchdog()
        // Defer Firebase/WebRTC singleton warmups off the synchronous FGS startup critical path
        handler.post {
            try {
                val phone = getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE).getString("user_phone", null)
                if (!phone.isNullOrBlank()) {
                    val chatRepo = com.example.data.repository.ChatRepository.getInstance(applicationContext)
                    chatRepo.attachChatListeners(phone)
                    chatRepo.fetchPendingMessagesAndReceipts()
                    com.example.webrtc.WebRtcEngine.getInstance(applicationContext).listenForIncomingCalls(phone)
                }
            } catch (_: Throwable) {}
        }
        Log.d(TAG, "LKS Keep-Alive Service started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always satisfy startForegroundService() contract on every onStartCommand invocation
        createNotificationChannel()
        startServiceForeground()

        when (intent?.action) {
            ACTION_START_RINGTONE -> {
                val callerNumber = intent.getStringExtra("caller_number") ?: ""
                startRingingInternal(callerNumber)
            }
            ACTION_STOP_RINGTONE -> {
                stopRingingInternal()
            }
            ACTION_SILENCE_RINGTONE -> {
                stopRingingInternal()
            }
            ACTION_RESURRECT_KEEP_ALIVE -> {
                Log.d(TAG, "Resurrection intent received — keep-alive service is active")
                schedulePeriodicWatchdog()
                handler.post {
                    try {
                        FirebaseManager.getInstance(this).fetchAndUpdateFcmToken()
                        val phone = getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE).getString("user_phone", null)
                        if (!phone.isNullOrBlank()) {
                            com.example.webrtc.WebRtcEngine.getInstance(applicationContext).listenForIncomingCalls(phone)
                        }
                    } catch (_: Throwable) {}
                }
            }
            ACTION_WATCHDOG_HEARTBEAT -> {
                Log.d(TAG, "Watchdog heartbeat received — refreshing token & scheduling next watchdog")
                schedulePeriodicWatchdog()
                handler.post {
                    try {
                        FirebaseManager.getInstance(this).fetchAndUpdateFcmToken()
                        val phone = getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE).getString("user_phone", null)
                        if (!phone.isNullOrBlank()) {
                            com.example.webrtc.WebRtcEngine.getInstance(applicationContext).listenForIncomingCalls(phone)
                        }
                    } catch (_: Throwable) {}
                }
            }
        }
        return START_STICKY
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // RINGTONE PLAYBACK (runs in already-foreground service context)
    // ─────────────────────────────────────────────────────────────────────────────

    private fun startRingingInternal(callerNumber: String) {
        // Stop any existing ringtone first
        stopRingingInternal()

        Log.d(TAG, "Starting ringtone for caller: $callerNumber")
        ringState = KeepAliveRingState.Ringing(callerNumber)

        // Get the user's custom ringtone (per-contact → app-level → system default)
        val ringtoneUri: Uri? = try {
            LksRingtoneManager.getRingtoneForIncomingCall(this, callerNumber)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to get custom ringtone, using system default: ${e.message}")
            try {
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            } catch (_: Throwable) {
                null
            }
        }

        // 🔊 XIAOMI / MIUI FIX: Force loudspeaker BEFORE starting MediaPlayer.
        // MIUI's audio policy routes STREAM_RING to earpiece unless we explicitly pin the speaker.
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        try {
            am?.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            am?.isSpeakerphoneOn = true
            Log.d(TAG, "🔊 Forced isSpeakerphoneOn=true before keep-alive ringtone (Xiaomi MIUI fix)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to force speaker for keep-alive ringtone: ${e.message}")
        }

        // Try MediaPlayer first (better control: looping, volume)
        if (ringtoneUri != null) {
            try {
                ringtonePlayer = MediaPlayer().apply {
                    val ringtonePath = if (ringtoneUri.scheme == "file") ringtoneUri.path else null
                    if (ringtonePath != null) {
                        setDataSource(ringtonePath)
                    } else {
                        setDataSource(this@LksKeepAliveService, ringtoneUri)
                    }
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    isLooping = true
                    prepare()
                    // Re-assert loudspeaker AFTER prepare() and pin MediaPlayer directly to BUILTIN_SPEAKER (API 28+)
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            am?.clearCommunicationDevice()
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && am != null) {
                            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                            val hasWired = outputs.any {
                                it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                                    it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                            }
                            if (!hasWired) {
                                val spk = outputs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                                if (spk != null) setPreferredDevice(spk)
                            }
                        }
                        @Suppress("DEPRECATION")
                        am?.isSpeakerphoneOn = true
                    } catch (_: Exception) {}
                    start()
                }
                Log.d(TAG, "Ringtone playing via MediaPlayer: $ringtoneUri")
            } catch (e: Throwable) {
                Log.w(TAG, "MediaPlayer failed, falling back to Ringtone API: ${e.message}")
                // Fallback: Use Ringtone API
                try {
                    ringtoneObject = RingtoneManager.getRingtone(this, ringtoneUri)?.apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            isLooping = true
                        }
                        play()
                    }
                    Log.d(TAG, "Ringtone playing via Ringtone API")
                } catch (e2: Throwable) {
                    Log.e(TAG, "Both ringtone methods failed: ${e2.message}")
                }
            }
        }

        // Start vibration pattern
        startVibration()
    }

    fun stopRingingInternal() {
        ringState = KeepAliveRingState.Idle

        try {
            ringtonePlayer?.stop()
            ringtonePlayer?.release()
            ringtonePlayer = null
        } catch (_: Exception) {}

        try {
            ringtoneObject?.stop()
            ringtoneObject = null
        } catch (_: Exception) {}

        try {
            vibrator?.cancel()
            vibrator = null
        } catch (_: Exception) {}

        Log.d(TAG, "Ringtone stopped")
    }

    private fun startVibration() {
        try {
            vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }

            val pattern = longArrayOf(0, 500, 200, 500, 200, 500, 1000) // ring-ring-ring-pause pattern
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0)) // 0 = repeat from index 0
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(pattern, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Vibration failed: ${e.message}")
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // NOTIFICATION CHANNEL + FOREGROUND
    // ─────────────────────────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "RB Dialer Background",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps RB Dialer ready to receive calls"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.createNotificationChannel(channel)
        }
    }

    private fun startServiceForeground() {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RB DIALER")
            .setContentText("Ready for incoming calls")
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start foreground: ${e.message}")
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (e2: Throwable) {
                Log.e(TAG, "Fallback startForeground also rejected (${e2.message}); stopping service cleanly")
                try { stopSelf() } catch (_: Throwable) {}
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // FCM TOKEN REFRESH
    // ─────────────────────────────────────────────────────────────────────────────

    private fun scheduleTokenRefresh() {
        tokenRefreshRunnable = object : Runnable {
            override fun run() {
                try {
                    com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                        .addOnSuccessListener { token ->
                            FirebaseManager.getInstance(this@LksKeepAliveService).updateFcmToken(token)
                            Log.d(TAG, "Periodic FCM token refresh successful")
                        }
                } catch (e: Exception) {
                    Log.w(TAG, "Token refresh failed: ${e.message}")
                }
                handler.postDelayed(this, TOKEN_REFRESH_INTERVAL)
            }
        }
        tokenRefreshRunnable?.let { handler.postDelayed(it, TOKEN_REFRESH_INTERVAL) }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.i(TAG, "Task removed (app swiped from recents) — scheduling service resurrection")
        try {
            val hasTransfers = com.example.data.repository.ChatRepository.getInstance(applicationContext).hasActiveTransfers()
            if (!hasTransfers) {
                com.example.data.repository.FirebaseManager.getInstance(applicationContext).updateUserPresence(false)
            } else {
                Log.i(TAG, "Transfer active in background — keeping presence active across onTaskRemoved")
            }
            com.example.data.repository.ChatRepository.getInstance(applicationContext).setAppForeground(false)
            com.example.data.repository.ChatRepository.getInstance(applicationContext).setActiveChatPeer(null)
        } catch (_: Exception) {}
        scheduleServiceRestart(delayMillis = 500L)
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        stopRingingInternal()
        tokenRefreshRunnable?.let { handler.removeCallbacks(it) }
        Log.d(TAG, "LKS Keep-Alive Service destroyed")

        // Resurrect service if unexpectedly killed by OS or RAM clear
        scheduleServiceRestart(delayMillis = 1000L)
    }

    private fun scheduleServiceRestart(delayMillis: Long) {
        try {
            // Route via BootReceiver broadcast instead of PendingIntent.getForegroundService so
            // Android 12+ background FGS restrictions are caught cleanly instead of throwing RemoteServiceException.
            val restartBroadcastIntent = Intent(applicationContext, BootReceiver::class.java).apply {
                action = ACTION_RESURRECT_KEEP_ALIVE
            }
            val pendingIntent = PendingIntent.getBroadcast(
                applicationContext,
                101,
                restartBroadcastIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            val triggerAt = System.currentTimeMillis() + delayMillis

            // AlarmClockInfo is the gold standard: treated by Android OS / MIUI as a real alarm clock,
            // immune to Doze, battery restrictions, and allowed to start foreground services from system.
            try {
                val showIntent = Intent(applicationContext, MainActivity::class.java)
                val showPendingIntent = PendingIntent.getActivity(
                    applicationContext, 0, showIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val alarmClockInfo = AlarmManager.AlarmClockInfo(triggerAt, showPendingIntent)
                alarmManager?.setAlarmClock(alarmClockInfo, pendingIntent)
                Log.i(TAG, "Resurrection scheduled via AlarmClock in ${delayMillis}ms")
                return
            } catch (e: Exception) {
                Log.w(TAG, "AlarmClock schedule failed, falling back to exact alarm: ${e.message}")
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (alarmManager?.canScheduleExactAlarms() == true) {
                        alarmManager.setExactAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP,
                            triggerAt,
                            pendingIntent
                        )
                    } else {
                        alarmManager?.setAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP,
                            triggerAt,
                            pendingIntent
                        )
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager?.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAt,
                        pendingIntent
                    )
                } else {
                    alarmManager?.setExact(
                        AlarmManager.RTC_WAKEUP,
                        triggerAt,
                        pendingIntent
                    )
                }
            } catch (_: SecurityException) {
                alarmManager?.set(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            }
            Log.d(TAG, "Resurrection alarm scheduled in ${delayMillis}ms")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to schedule restart alarm: ${e.message}")
        }
    }

    private fun schedulePeriodicWatchdog() {
        try {
            val heartbeatBroadcastIntent = Intent(applicationContext, BootReceiver::class.java).apply {
                action = ACTION_WATCHDOG_HEARTBEAT
            }
            val pendingIntent = PendingIntent.getBroadcast(
                applicationContext,
                102,
                heartbeatBroadcastIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            val triggerAt = System.currentTimeMillis() + WATCHDOG_INTERVAL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager?.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            } else {
                alarmManager?.set(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            }
            Log.d(TAG, "Periodic 1-hour watchdog scheduled via AlarmManager")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to schedule periodic watchdog: ${e.message}")
        }
    }
}
