package com.example.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

class ActiveCallService : Service() {

    private var headsetButtonManager: HeadsetButtonManager? = null
    private var proximityWakeLock: android.os.PowerManager.WakeLock? = null
    private var cpuWakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private val serviceJob = kotlinx.coroutines.SupervisorJob()
    private val serviceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main + serviceJob)
    private var stateMonitorJob: Job? = null
    private var watchdogJob: Job? = null

    companion object {
        const val CHANNEL_ID = "active_call_channel"
        const val NOTIFICATION_ID = 2001

        @Volatile
        private var isForegroundActive: Boolean = false
        @Volatile
        private var activeServiceCallId: String = ""
        @Volatile
        private var pendingStopRequested: Boolean = false
        private val pendingStartCount = java.util.concurrent.atomic.AtomicInteger(0)

        fun start(context: Context, callId: String, callType: String) {
            try {
                pendingStopRequested = false
                if (callId.isNotBlank()) {
                    activeServiceCallId = callId
                }
                pendingStartCount.incrementAndGet()
                val intent = Intent(context, ActiveCallService::class.java).apply {
                    putExtra("callId", callId)
                    putExtra("callType", callType)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                pendingStartCount.updateAndGet { c -> (c - 1).coerceAtLeast(0) }
                e.printStackTrace()
            }
        }

        fun stop(context: Context, expectedCallId: String? = null) {
            if (!expectedCallId.isNullOrBlank() &&
                activeServiceCallId.isNotBlank() &&
                activeServiceCallId != expectedCallId
            ) {
                android.util.Log.d(
                    "ActiveCallService",
                    "Ignoring stop() for superseded callId=$expectedCallId (active=$activeServiceCallId)"
                )
                return
            }
            pendingStopRequested = true
            // Android 12+ throws ForegroundServiceDidNotStartInTimeException if stopService() cancels
            // a queued startForegroundService() before onStartCommand() calls startForeground().
            // Only invoke stopService() once foreground is active and no start is pending in flight.
            if (isForegroundActive && pendingStartCount.get() == 0) {
                try {
                    val intent = Intent(context, ActiveCallService::class.java)
                    context.stopService(intent)
                } catch (_: Exception) {}
            } else {
                android.util.Log.d(
                    "ActiveCallService",
                    "Deferring stop until pending startForegroundService completes (fg=$isForegroundActive, pending=${pendingStartCount.get()})"
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        pendingStartCount.updateAndGet { c -> (c - 1).coerceAtLeast(0) }
        val callId = intent?.getStringExtra("callId") ?: ""
        val callType = intent?.getStringExtra("callType") ?: "Audio"
        if (callId.isNotBlank()) {
            activeServiceCallId = callId
        }

        // Satisfy startForegroundService() contract immediately before acquiring locks or stopping
        createNotificationChannel()
        currentCallId = callId
        currentCallType = callType
        val initialEngine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
        val activeCall = initialEngine?.state?.value?.activeCall
        val isCaller = initialEngine?.state?.value?.isCaller == true
        currentPeerName = if (isCaller) activeCall?.calleeName else activeCall?.callerName
        currentPeerNumber = if (isCaller) activeCall?.calleeNumber else activeCall?.callerNumber
        val fgStarted = startForegroundImmediately(callType, initialEngine?.state?.value?.callStartedAtMillis ?: 0L)
        if (!fgStarted) {
            return START_NOT_STICKY
        }
        isForegroundActive = true

        val initialStatus = initialEngine?.state?.value?.callStatus
        val callAlreadyTerminated = callId.isNotBlank() && com.example.webrtc.WebRtcEngine.isCallTerminated(callId)
        val engineSwitchedToNewCall = callId.isNotBlank() &&
            activeCall != null &&
            activeCall.callId.isNotBlank() &&
            activeCall.callId != callId &&
            initialStatus != com.example.data.model.CallStatus.IDLE
        if ((pendingStopRequested || callAlreadyTerminated) && pendingStartCount.get() == 0 && !engineSwitchedToNewCall) {
            android.util.Log.i("ActiveCallService", "Stopping ActiveCallService cleanly after startForeground() (callId=$callId, pendingStop=$pendingStopRequested, terminated=$callAlreadyTerminated)")
            releaseCallLocks()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (headsetButtonManager == null) {
            headsetButtonManager = HeadsetButtonManager(this).also { it.startListening() }
        } else {
            headsetButtonManager?.startListening()
        }

        val powerManager = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        // Battery & Deep Sleep Armor: Prevent CPU suspension during call (MIUI/Samsung OneUI)
        if (cpuWakeLock == null) {
            try {
                cpuWakeLock = powerManager?.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "LksDialer:ActiveCallCpuLock"
                )?.apply {
                    setReferenceCounted(false)
                    acquire(60 * 60 * 1000L) // 1-hour safety max timeout
                }
            } catch (_: Exception) {}
        }

        // Full Performance / Low Latency Wi-Fi Armor: Prevent Wi-Fi radio sleep/packet batching
        if (wifiLock == null) {
            try {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
                @Suppress("DEPRECATION")
                val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifiManager?.createWifiLock(wifiMode, "LksDialer:ActiveCallWifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {}
        }

        // PROXIMITY_SCREEN_OFF_WAKE_LOCK is 32 (added in API 21)
        if (powerManager?.isWakeLockLevelSupported(32) == true && proximityWakeLock == null) {
            try {
                proximityWakeLock = powerManager.newWakeLock(32, "LksDialer:ActiveCallProximity").apply {
                    setReferenceCounted(false)
                }
            } catch (_: Exception) {}
        }

        // Auto-stop self if call ends in WebRtcEngine (replace any prior collectors on re-start)
        stateMonitorJob?.cancel()
        stateMonitorJob = serviceScope.launch {
            val engine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
                ?: com.example.webrtc.WebRtcEngine.getInstance(applicationContext)
            engine.state.collectLatest { s ->
                when (s.callStatus) {
                    com.example.data.model.CallStatus.ENDED,
                    com.example.data.model.CallStatus.DECLINED,
                    com.example.data.model.CallStatus.MISSED,
                    com.example.data.model.CallStatus.IDLE -> {
                        val activeMatchesThisService = s.activeCall == null ||
                            s.activeCall.callId.isBlank() ||
                            currentCallId.isBlank() ||
                            s.activeCall.callId == currentCallId
                        if (pendingStartCount.get() == 0 && activeMatchesThisService) {
                            releaseCallLocks()
                            stopSelf(startId)
                        }
                    }
                    else -> {
                        val shouldLock = (s.callStatus == com.example.data.model.CallStatus.ANSWERED ||
                            s.callStatus == com.example.data.model.CallStatus.CALLING ||
                            s.callStatus == com.example.data.model.CallStatus.RINGING) &&
                            s.callType == com.example.data.model.CallType.AUDIO &&
                            s.selectedAudioDevice == com.example.webrtc.AudioDeviceType.EARPIECE &&
                            !s.isOnHold
                        if (shouldLock) {
                            try { proximityWakeLock?.acquire() } catch (_: Exception) {}
                        } else {
                            try { if (proximityWakeLock?.isHeld == true) proximityWakeLock?.release() } catch (_: Exception) {}
                        }

                        // Refresh peer metadata if resolved after service launch, then update notification ONLY when visible fields change
                        s.activeCall?.let { ac ->
                            val resolvedName = if (s.isCaller) ac.calleeName else ac.callerName
                            val resolvedNum = if (s.isCaller) ac.calleeNumber else ac.callerNumber
                            if (resolvedName.isNotBlank()) currentPeerName = resolvedName
                            if (resolvedNum.isNotBlank()) currentPeerNumber = resolvedNum
                            if (ac.callId.isNotBlank()) {
                                currentCallId = ac.callId
                                activeServiceCallId = ac.callId
                            }
                        }
                        currentCallType = s.callType.name.lowercase().replaceFirstChar { it.uppercase() }

                        if (s.callStatus == com.example.data.model.CallStatus.ANSWERED && s.callStartedAtMillis > 0L) {
                            updateOngoingNotification(s.callStartedAtMillis)
                        }
                    }
                }
            }
        }

        // Watchdog: heartbeat check every 10 seconds to eliminate zombie notifications
        // and renew CPU wake lock on very long (60+ min) calls so Doze never throttles audio.
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            var lastWakeLockRefreshMs = System.currentTimeMillis()
            while (isActive) {
                delay(10_000L)
                val eng = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
                val status = eng?.state?.value?.callStatus
                if (pendingStartCount.get() == 0 && (
                        status == null || status == com.example.data.model.CallStatus.IDLE ||
                            status == com.example.data.model.CallStatus.ENDED ||
                            status == com.example.data.model.CallStatus.DECLINED ||
                            status == com.example.data.model.CallStatus.MISSED ||
                            status == com.example.data.model.CallStatus.FAILED
                        )
                ) {
                    android.util.Log.i("ActiveCallService", "Watchdog: call no longer active (status=$status) -> stopping service")
                    stopSelf(startId)
                    break
                }
                val nowMs = System.currentTimeMillis()
                if (status == com.example.data.model.CallStatus.ANSWERED && (nowMs - lastWakeLockRefreshMs) >= 30 * 60 * 1000L) {
                    lastWakeLockRefreshMs = nowMs
                    try {
                        cpuWakeLock?.acquire(60 * 60 * 1000L)
                    } catch (_: Exception) {}
                }
            }
        }

        return START_NOT_STICKY
    }

    private fun startForegroundImmediately(callType: String, callStartedAtMillis: Long): Boolean {
        lastNotifiedSignature = computeNotificationSignature(callStartedAtMillis)
        val notification = buildOngoingNotification(callStartedAtMillis = callStartedAtMillis)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                val hasCam = androidx.core.content.ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.CAMERA
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                var type = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                }
                if (hasMic) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                if (callType.equals("VIDEO", ignoreCase = true) && hasCam) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                if (type != 0) {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            android.util.Log.e("ActiveCallService", "Failed typed startForeground, trying fallback: ${t.message}")
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                true
            } catch (t2: Throwable) {
                android.util.Log.e("ActiveCallService", "Fallback startForeground failed (${t2.message}); stopping cleanly")
                try { stopSelf() } catch (_: Throwable) {}
                false
            }
        }
    }

    private var currentCallId: String = ""
    private var currentCallType: String = "Audio"
    private var currentPeerName: String? = null
    private var currentPeerNumber: String? = null
    private var lastNotifiedSignature: String? = null

    private fun computeNotificationSignature(callStartedAtMillis: Long): String {
        return "$currentCallId|$currentCallType|${currentPeerName.orEmpty()}|${currentPeerNumber.orEmpty()}|$callStartedAtMillis"
    }

    private fun buildOngoingNotification(callStartedAtMillis: Long = 0L): android.app.Notification {
        val fullScreenIntent = Intent(this, MainActivity::class.java).apply {
            this.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("incoming_call", true)
            putExtra("call_id", currentCallId)
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val hangupIntent = Intent(this, CallNotificationReceiver::class.java).apply {
            action = CallNotificationReceiver.ACTION_HANGUP
            putExtra("call_id", currentCallId)
        }
        val hangupPendingIntent = PendingIntent.getBroadcast(
            this, 1, hangupIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = currentPeerName?.ifBlank { null } ?: "Ongoing $currentCallType Call"
        val text = currentPeerNumber?.ifBlank { null } ?: "Tap to return to call screen"

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Hang Up",
                hangupPendingIntent
            )

        if (callStartedAtMillis > 0L) {
            builder.setWhen(callStartedAtMillis)
            builder.setUsesChronometer(true)
        }
        return builder.build()
    }

    private fun updateOngoingNotification(callStartedAtMillis: Long) {
        val signature = computeNotificationSignature(callStartedAtMillis)
        if (signature == lastNotifiedSignature) return
        lastNotifiedSignature = signature
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(NOTIFICATION_ID, buildOngoingNotification(callStartedAtMillis))
        } catch (_: Exception) {}
    }

    private fun releaseCallLocks() {
        releaseProximityLock()
        try {
            if (cpuWakeLock?.isHeld == true) {
                cpuWakeLock?.release()
            }
        } catch (_: Exception) {}
        cpuWakeLock = null

        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Exception) {}
        wifiLock = null
    }

    private fun releaseProximityLock() {
        try {
            if (proximityWakeLock?.isHeld == true) {
                proximityWakeLock?.release()
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isForegroundActive = false
        if (pendingStartCount.get() == 0) {
            pendingStopRequested = false
            activeServiceCallId = ""
        }
        serviceJob.cancel()
        releaseCallLocks()
        proximityWakeLock = null
        try {
            headsetButtonManager?.stopListening()
        } catch (_: Exception) {}
        headsetButtonManager = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Ongoing Calls",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows an ongoing call indicator"
            }
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }
}
