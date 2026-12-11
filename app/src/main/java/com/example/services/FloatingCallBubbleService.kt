package com.example.services

import android.annotation.SuppressLint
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
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.data.model.CallStatus
import com.example.data.model.CallType
import com.example.data.repository.FirebaseManager
import com.example.webrtc.WebRtcEngine
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * FloatingCallBubbleService
 * Renders a sleek, moveable floating pill overlay over other apps using WindowManager.
 * 1. MODE_INCOMING: Moveable top pill with caller info, Green Answer (answers in background), Red Decline.
 * 2. MODE_ACTIVE: Moveable pill with live timer, Mute, Speaker, and Hangup controls.
 */
class FloatingCallBubbleService : Service() {

    companion object {
        private const val TAG = "FloatingCallBubble"
        private const val NOTIFICATION_ID = 2002
        private const val CHANNEL_ID = "floating_call_channel"

        const val ACTION_SHOW_INCOMING = "com.example.SHOW_INCOMING_PILL"
        const val ACTION_SHOW_ACTIVE = "com.example.SHOW_ACTIVE_PILL"
        const val ACTION_HIDE = "com.example.HIDE_PILL"

        const val EXTRA_CALL_ID = "call_id"
        const val EXTRA_CALLER_NAME = "caller_name"
        const val EXTRA_CALLER_NUMBER = "caller_number"
        const val EXTRA_CALL_TYPE = "call_type"

        sealed interface FloatingBubbleState {
            data object Hidden : FloatingBubbleState
            data class Incoming(
                val callId: String,
                val callerName: String,
                val callerNumber: String,
                val callType: CallType,
                val isRingtoneSilenced: Boolean = false
            ) : FloatingBubbleState
            data class Active(
                val callId: String,
                val callerName: String,
                val callerNumber: String,
                val callType: CallType,
                val startedAtMs: Long = 0L
            ) : FloatingBubbleState

            val activeCallId: String
                get() = when (this) {
                    Hidden -> ""
                    is Incoming -> callId
                    is Active -> callId
                }

            val activeCallerName: String
                get() = when (this) {
                    Hidden -> ""
                    is Incoming -> callerName
                    is Active -> callerName
                }

            val activeCallerNumber: String
                get() = when (this) {
                    Hidden -> ""
                    is Incoming -> callerNumber
                    is Active -> callerNumber
                }

            val activeCallType: CallType
                get() = when (this) {
                    Hidden -> CallType.AUDIO
                    is Incoming -> callType
                    is Active -> callType
                }
        }

        private val _bubbleState = kotlinx.coroutines.flow.MutableStateFlow<FloatingBubbleState>(FloatingBubbleState.Hidden)
        val bubbleState: kotlinx.coroutines.flow.StateFlow<FloatingBubbleState> = _bubbleState

        @Volatile var instance: FloatingCallBubbleService? = null
        @Volatile var isShowingPill: Boolean = false
        val currentCallId: String
            get() = _bubbleState.value.activeCallId
        val currentCallerName: String
            get() = _bubbleState.value.activeCallerName
        val currentCallerNumber: String
            get() = _bubbleState.value.activeCallerNumber
        val currentCallType: CallType
            get() = _bubbleState.value.activeCallType

        fun silenceRingtone(context: Context) {
            com.example.util.LksIncomingRingtonePlayer.silence()
            instance?.silenceRingingInternal()
            LksKeepAliveService.silenceRingtone(context)
        }

        fun registerIncomingCallInfo(
            callId: String,
            callerName: String,
            callerNumber: String,
            callType: CallType
        ) {
            val current = _bubbleState.value
            if (current is FloatingBubbleState.Active && current.callId == callId) return
            val silenced = (current as? FloatingBubbleState.Incoming)?.takeIf { it.callId == callId }?.isRingtoneSilenced == true
            _bubbleState.value = FloatingBubbleState.Incoming(
                callId = callId,
                callerName = callerName,
                callerNumber = callerNumber,
                callType = callType,
                isRingtoneSilenced = silenced
            )
        }

        fun clearIncomingCallInfo(expectedCallId: String? = null) {
            val currentCallId = _bubbleState.value.activeCallId
            if (expectedCallId.isNullOrBlank() || currentCallId.isBlank() || currentCallId == expectedCallId) {
                _bubbleState.value = FloatingBubbleState.Hidden
            }
        }

        fun showIncoming(
            context: Context,
            callId: String,
            callerName: String,
            callerNumber: String,
            callType: CallType
        ) {
            registerIncomingCallInfo(callId, callerName, callerNumber, callType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                Log.w(TAG, "Cannot show incoming pill: overlay permission not granted")
                return
            }
            val current = _bubbleState.value
            if (isShowingPill && current is FloatingBubbleState.Incoming && current.callId == callId) {
                Log.d(TAG, "showIncoming called but pill already showing for callId $callId — skipping duplicate")
                return
            }
            val intent = Intent(context, FloatingCallBubbleService::class.java).apply {
                action = ACTION_SHOW_INCOMING
                putExtra(EXTRA_CALL_ID, callId)
                putExtra(EXTRA_CALLER_NAME, callerName)
                putExtra(EXTRA_CALLER_NUMBER, callerNumber)
                putExtra(EXTRA_CALL_TYPE, callType.name)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start incoming FloatingCallBubbleService", e)
            }
        }

        fun showActive(
            context: Context,
            callId: String,
            peerName: String,
            peerNumber: String,
            callType: CallType
        ) {
            if (MainActivity.isInPipMode) {
                // If native Video PiP window is currently visible, do not show overlapping pill
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                return
            }
            val current = _bubbleState.value
            if (isShowingPill && current is FloatingBubbleState.Active && current.callId == callId) {
                Log.d(TAG, "showActive called but pill already showing for callId $callId — skipping duplicate")
                return
            }
            val intent = Intent(context, FloatingCallBubbleService::class.java).apply {
                action = ACTION_SHOW_ACTIVE
                putExtra(EXTRA_CALL_ID, callId)
                putExtra(EXTRA_CALLER_NAME, peerName)
                putExtra(EXTRA_CALLER_NUMBER, peerNumber)
                putExtra(EXTRA_CALL_TYPE, callType.name)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start active FloatingCallBubbleService", e)
            }
        }

        fun hide(context: Context, expectedCallId: String? = null) {
            val currentCallId = _bubbleState.value.activeCallId
            if (!expectedCallId.isNullOrBlank() && currentCallId.isNotBlank() && currentCallId != expectedCallId) {
                Log.d(TAG, "Ignoring stale bubble hide for old callId=$expectedCallId (active=$currentCallId)")
                return
            }
            clearIncomingCallInfo(expectedCallId)
            if (instance == null && !isShowingPill) {
                return
            }
            val intent = Intent(context, FloatingCallBubbleService::class.java).apply {
                action = ACTION_HIDE
                if (!expectedCallId.isNullOrBlank()) {
                    putExtra(EXTRA_CALL_ID, expectedCallId)
                }
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {}
        }
    }

    private var boundCallId: String = ""
    @Volatile private var wasRinging: Boolean = false
    @Volatile private var currentFgsType: Int = 0

    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var activeTimerView: TextView? = null
    private var activeQualityBadgeView: TextView? = null
    private var activeMuteBtn: ImageView? = null
    private var activeSpeakerBtn: ImageView? = null

    private val callId: String
        get() = _bubbleState.value.activeCallId
    private val callerName: String
        get() = _bubbleState.value.activeCallerName
    private val callerNumber: String
        get() = _bubbleState.value.activeCallerNumber
    private val callType: CallType
        get() = _bubbleState.value.activeCallType

    private val handler = Handler(Looper.getMainLooper())
    private var timerRunnable: Runnable? = null
    private var callStartTime: Long = 0L
    private var lastPillX: Int = Int.MIN_VALUE
    private var lastPillY: Int = Int.MIN_VALUE

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)
    private var stateObserverJob: Job? = null

    // BUG-24: Screen-on receiver — registered in FloatingCallBubbleService (persistent foreground
    // service) so it survives after CallMessagingService (transient FCM service) is destroyed.
    private var screenOnReceiver: BroadcastReceiver? = null
    private var screenOnReceiverRegistered = false

    private fun registerScreenOnReceiver() {
        if (screenOnReceiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action != Intent.ACTION_SCREEN_ON && action != Intent.ACTION_USER_PRESENT) return
                val engine = WebRtcEngine.getInstanceIfCreated() ?: return
                val status = engine.state.value.callStatus
                if (status == CallStatus.RINGING && !com.example.MainActivity.isForeground) {
                    val km = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
                    val isLocked = km?.isKeyguardLocked == true
                    if (isLocked) {
                        Log.d(TAG, "Screen turned on during ringing while locked — relaunching full-screen call UI (BUG-24)")
                        openFullScreenCallActivity(callId, autoAnswer = false)
                    }
                }
            }
        }
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                receiver,
                filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenOnReceiver = receiver
            screenOnReceiverRegistered = true
            Log.d(TAG, "Screen-on receiver registered (BUG-24)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register screen-on receiver: ${e.message}")
        }
    }

    private fun unregisterScreenOnReceiver() {
        if (screenOnReceiverRegistered) {
            try { unregisterReceiver(screenOnReceiver) } catch (_: Exception) {}
            screenOnReceiver = null
            screenOnReceiverRegistered = false
            Log.d(TAG, "Screen-on receiver unregistered (BUG-24)")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        createNotificationChannel()
        try {
            startServiceForeground("Call in progress")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground in onCreate: ${e.message}")
        }
        observeEngineState()
    }

    private var callDocListener: ListenerRegistration? = null

    private fun listenToCallDocument(cId: String) {
        callDocListener?.remove()
        if (cId.isBlank()) return
        try {
            callDocListener = FirebaseFirestore.getInstance()
                .collection("calls")
                .document(cId)
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null || !snapshot.exists()) return@addSnapshotListener
                    val status = snapshot.getString("status")
                    Log.d(TAG, "callDocListener update for $cId: status=$status")
                    if (status == CallStatus.ENDED.name || status == CallStatus.DECLINED.name || status == CallStatus.MISSED.name) {
                        Log.i(TAG, "Call $cId ended/declined/missed remotely in Firestore -> instant teardown (<50ms)")
                        val currentBubble = _bubbleState.value
                        val wasIncoming = currentBubble is FloatingBubbleState.Incoming
                        val callerNum = currentBubble.activeCallerNumber
                        val callerNm = currentBubble.activeCallerName
                        val cType = currentBubble.activeCallType

                        stopRinging()
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                        nm?.cancel(CallMessagingService.NOTIFICATION_ID)
                        nm?.cancel(1001)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            try { LksConnectionService.disconnectCall() } catch (_: Exception) {}
                        }
                        val engine = WebRtcEngine.getInstanceIfCreated() ?: WebRtcEngine.getInstance(applicationContext)
                        engine.forceEndCallFromPush(cId, try { CallStatus.valueOf(status) } catch (_: Exception) { CallStatus.ENDED })
                        removeFloatingView()
                        stopSelf()

                        if (wasIncoming && callerNum.isNotBlank()) {
                            try {
                                FirebaseManager.getInstance(applicationContext).showMissedCallNotification(
                                    callerNumber = callerNum,
                                    callerName = callerNm,
                                    callType = cType,
                                    callId = cId
                                )
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed to show missed call notification from bubble: ${e.message}")
                            }
                        }
                    }
                }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to listen to call document: ${e.message}")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        isShowingPill = false
        currentFgsType = 0
        val currentStateCallId = _bubbleState.value.activeCallId
        if (currentStateCallId.isBlank() || currentStateCallId == boundCallId) {
            _bubbleState.value = FloatingBubbleState.Hidden
        }
        val activeStatus = WebRtcEngine.getInstanceIfCreated()?.state?.value?.callStatus
        if (activeStatus != CallStatus.RINGING) {
            stopRinging()
        }
        callDocListener?.remove()
        callDocListener = null
        stateObserverJob?.cancel()
        serviceJob.cancel()
        // BUG-24: Unregister screen-on receiver
        unregisterScreenOnReceiver()
        removeFloatingView()
    }

    private fun startRinging(callerNumber: String) {
        wasRinging = true
        com.example.util.LksIncomingRingtonePlayer.start(this, callerNumber, callId)
    }

    private fun silenceRingingInternal() {
        val current = _bubbleState.value
        if (current is FloatingBubbleState.Incoming && !current.isRingtoneSilenced) {
            _bubbleState.value = current.copy(isRingtoneSilenced = true)
        }
        try { com.example.util.LksIncomingRingtonePlayer.silence() } catch (_: Exception) {}
        try { LksKeepAliveService.silenceRingtone(this) } catch (_: Exception) {}
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am?.mode == AudioManager.MODE_RINGTONE) {
                am.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {}
    }

    private fun stopRinging() {
        val hasActiveRingtone = wasRinging ||
            com.example.util.LksIncomingRingtonePlayer.isRinging ||
            com.example.util.LksIncomingRingtonePlayer.isSilenced ||
            LksKeepAliveService.isRinging
        if (!hasActiveRingtone) return
        wasRinging = false
        try { com.example.util.LksIncomingRingtonePlayer.stop() } catch (_: Exception) {}
        try { LksKeepAliveService.stopRingtone(this) } catch (_: Exception) {}
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am?.mode == AudioManager.MODE_RINGTONE) {
                am.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {}
    }

    private fun observeEngineState() {
        stateObserverJob?.cancel()
        stateObserverJob = serviceScope.launch {
            val engine = WebRtcEngine.getInstanceIfCreated() ?: WebRtcEngine.getInstance(applicationContext)
            var hasSeenActiveCall = false
            engine.state.collectLatest { rtcState ->
                when (rtcState.callStatus) {
                    CallStatus.RINGING -> {
                        hasSeenActiveCall = true
                        if (!rtcState.isCaller) {
                            wasRinging = true
                        }
                    }
                    CallStatus.CALLING -> {
                        hasSeenActiveCall = true
                    }
                    CallStatus.ANSWERED -> {
                        hasSeenActiveCall = true
                        stopRinging()
                        promoteForegroundToMicrophoneIfPermitted()
                        if (!com.example.MainActivity.isForeground && !com.example.MainActivity.isInPipMode) {
                            if (_bubbleState.value !is FloatingBubbleState.Active || floatingView == null) {
                                showActiveCallPill()
                            } else {
                                updateActivePillControls(rtcState)
                            }
                        }
                    }
                    CallStatus.ENDED, CallStatus.DECLINED, CallStatus.MISSED, CallStatus.FAILED -> {
                        stopRinging()
                        removeFloatingView()
                        stopSelf()
                    }
                    CallStatus.IDLE -> {
                        if (hasSeenActiveCall) {
                            stopRinging()
                            removeFloatingView()
                            stopSelf()
                        }
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        try {
            val fgsText = when (intent?.action) {
                ACTION_SHOW_INCOMING -> "Incoming call"
                ACTION_SHOW_ACTIVE -> "Call in progress"
                else -> "Call in progress"
            }
            startServiceForeground(fgsText)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to ensure foreground in onStartCommand: ${t.message}")
        }

        val action = intent?.action
        if (action == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (action == ACTION_HIDE) {
            val hideCallId = intent.getStringExtra(EXTRA_CALL_ID) ?: ""
            val activeStateCallId = _bubbleState.value.activeCallId
            if (hideCallId.isNotBlank() && activeStateCallId.isNotBlank() && hideCallId != activeStateCallId) {
                Log.d(TAG, "ACTION_HIDE ignored for stale callId=$hideCallId (active=$activeStateCallId)")
                return START_NOT_STICKY
            }
            // Only remove the floating overlay UI, do NOT stop ringtone here.
            stateObserverJob?.cancel()
            removeFloatingView()
            stopSelf()
            return START_NOT_STICKY
        }

        val incomingCallId = intent.getStringExtra(EXTRA_CALL_ID) ?: ""
        if (incomingCallId.isNotBlank()) {
            boundCallId = incomingCallId
        }
        if (action == ACTION_SHOW_INCOMING && this.callId != incomingCallId) {
            lastPillX = Int.MIN_VALUE
            lastPillY = Int.MIN_VALUE
        }
        val parsedNumber = com.example.data.model.CallIdentitySanitizer.cleanNumber(intent.getStringExtra(EXTRA_CALLER_NUMBER))
            .ifBlank {
                _bubbleState.value.takeIf { it.activeCallId == incomingCallId }?.activeCallerNumber.orEmpty()
            }
        val parsedName = com.example.data.model.CallIdentitySanitizer.cleanName(intent.getStringExtra(EXTRA_CALLER_NAME))
            .ifBlank {
                _bubbleState.value.takeIf { it.activeCallId == incomingCallId }?.activeCallerName.orEmpty()
            }
            .ifBlank { parsedNumber }
        val typeStr = intent.getStringExtra(EXTRA_CALL_TYPE) ?: "AUDIO"
        val parsedType = try { CallType.valueOf(typeStr) } catch (_: Exception) { CallType.AUDIO }

        if (incomingCallId.isNotBlank()) {
            listenToCallDocument(incomingCallId)
        }

        if (action == ACTION_SHOW_INCOMING) {
            val existingSilenced = (_bubbleState.value as? FloatingBubbleState.Incoming)
                ?.takeIf { it.callId == incomingCallId }?.isRingtoneSilenced == true
            _bubbleState.value = FloatingBubbleState.Incoming(
                callId = incomingCallId,
                callerName = parsedName,
                callerNumber = parsedNumber,
                callType = parsedType,
                isRingtoneSilenced = existingSilenced
            )
            val ringNumber = parsedNumber.ifBlank { currentCallerNumber }
            try {
                startRinging(ringNumber)
            } catch (t: Throwable) {
                Log.w(TAG, "Non-fatal ringtone error in FloatingCallBubbleService: ${t.message}")
            }
            try {
                val engine = WebRtcEngine.getInstanceIfCreated() ?: WebRtcEngine.getInstance(applicationContext)
                engine.attachToCall(
                    incomingCallId,
                    autoAnswer = false,
                    parsedName.ifBlank { null },
                    parsedNumber.ifBlank { null },
                    parsedType.name
                )
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to pre-attach WebRtcEngine: ${e.message}")
            }
            try {
                showIncomingCallPill()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to render incoming call pill: ${t.message}")
            }
        } else if (action == ACTION_SHOW_ACTIVE) {
            _bubbleState.value = FloatingBubbleState.Active(
                callId = incomingCallId,
                callerName = parsedName,
                callerNumber = parsedNumber,
                callType = parsedType,
                startedAtMs = System.currentTimeMillis()
            )
            try { stopRinging() } catch (_: Throwable) {}
            try { promoteForegroundToMicrophoneIfPermitted() } catch (_: Throwable) {}
            try {
                showActiveCallPill()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to render active call pill: ${t.message}")
            }
        }

        return START_NOT_STICKY
    }

    private fun dpToPx(dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            resources.displayMetrics
        ).toInt()
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // 1. INCOMING CALL PILL (Draggable Top Banner with Accept & Decline)
    // ─────────────────────────────────────────────────────────────────────────────
    @SuppressLint("ClickableViewAccessibility")
    private fun showIncomingCallPill() {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val isLocked = km?.isKeyguardLocked == true
        if (com.example.MainActivity.isForeground || isLocked) {
            Log.d(TAG, "Full screen incoming call is active (isForeground=${com.example.MainActivity.isForeground}, isLocked=$isLocked) - suppressing pill")
            removeFloatingView()
            return
        }

        // Idempotency: avoid removing and re-adding if already showing incoming pill for this call
        val currentBubble = _bubbleState.value
        if (isShowingPill && currentBubble is FloatingBubbleState.Incoming && currentBubble.callId == callId && floatingView != null) {
            Log.d(TAG, "Incoming call pill already visible for callId $callId — skipping duplicate addView")
            return
        }

        removeFloatingView(clearState = false)
        val wm = windowManager ?: return

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            // Non-focusable so overlay never steals focus from One UI Home / launcher / foreground app
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = if (lastPillX != Int.MIN_VALUE) lastPillX else 0
            y = if (lastPillY != Int.MIN_VALUE) lastPillY else dpToPx(36f)
            windowAnimations = 0
        }

        // Pill Card (Dark Teal Glassmorphism with rounded corners & elevation)
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(14f), dpToPx(10f), dpToPx(14f), dpToPx(10f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(28f).toFloat()
                colors = intArrayOf(0xFF1E293B.toInt(), 0xFF0F172A.toInt()) // Sleek Slate 900
                setStroke(dpToPx(1.5f), 0xFF00ADB5.toInt()) // Teal border
            }
            elevation = dpToPx(12f).toFloat()
        }

        // 🎯 Info Area (Avatar + Text) — Touch/Drag this area to move or tap to expand full-screen
        val infoArea = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
        }

        // Avatar Icon Circle
        val avatar = ImageView(this).apply {
            setImageResource(android.R.drawable.sym_action_call)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF00ADB5.toInt())
            }
            setPadding(dpToPx(7f), dpToPx(7f), dpToPx(7f), dpToPx(7f))
            layoutParams = LinearLayout.LayoutParams(dpToPx(38f), dpToPx(38f))
        }

        // Text Info Container
        val textContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpToPx(10f)
                marginEnd = dpToPx(14f)
            }
        }

        val nameView = TextView(this).apply {
            text = callerName.ifBlank { "LKS Call" }
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
            maxWidth = dpToPx(130f)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }

        val subTextView = TextView(this).apply {
            text = "Incoming ${if (callType == CallType.VIDEO) "Video" else "Audio"}..."
            setTextColor(0xFF94A3B8.toInt()) // Slate 400
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }

        textContainer.addView(nameView)
        textContainer.addView(subTextView)

        infoArea.addView(avatar)
        infoArea.addView(textContainer)

        // Action Buttons Row (Silence, Decline, Answer — NEVER opens full screen!)
        val buttonsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // 🔇 Quick Silence / Mute Ringtone Button
        val initialSilenced = (_bubbleState.value as? FloatingBubbleState.Incoming)?.isRingtoneSilenced == true
        val silenceBtn = ImageView(this).apply {
            setImageResource(com.example.R.drawable.ic_ringtone_silent)
            setColorFilter(if (initialSilenced) 0xFF94A3B8.toInt() else Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (initialSilenced) 0xFF1E293B.toInt() else 0xFF475569.toInt())
            }
            setPadding(dpToPx(8f), dpToPx(8f), dpToPx(8f), dpToPx(8f))
            layoutParams = LinearLayout.LayoutParams(dpToPx(38f), dpToPx(38f)).apply {
                marginEnd = dpToPx(8f)
            }
            setOnClickListener {
                val inc = _bubbleState.value as? FloatingBubbleState.Incoming
                if (inc != null && !inc.isRingtoneSilenced) {
                    Log.i(TAG, "🔇 Silence pressed on incoming call pill for callId=${inc.callId}")
                    silenceRingingInternal()
                    subTextView.text = "Ringtone Silenced"
                    subTextView.setTextColor(0xFFF59E0B.toInt()) // Amber 500
                    setColorFilter(0xFF94A3B8.toInt())
                    (background as? GradientDrawable)?.setColor(0xFF1E293B.toInt())
                }
            }
        }

        // Red Decline Button
        val declineBtn = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFEF4444.toInt()) // Bright Red
            }
            setPadding(dpToPx(8f), dpToPx(8f), dpToPx(8f), dpToPx(8f))
            layoutParams = LinearLayout.LayoutParams(dpToPx(38f), dpToPx(38f)).apply {
                marginEnd = dpToPx(8f)
            }
            setOnClickListener {
                Log.i(TAG, "Decline pressed on incoming call pill for callId=$callId")
                stopRinging()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(CallMessagingService.NOTIFICATION_ID)
                nm?.cancel(1001)

                val engine = WebRtcEngine.getInstanceIfCreated() ?: WebRtcEngine.getInstance(applicationContext)
                engine.declineCall(callId, callerNumber)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try { LksConnectionService.disconnectCall() } catch (_: Exception) {}
                }

                removeFloatingView()
                stopSelf()
            }
        }

        // Green Answer Button - Answers directly in background without opening full screen!
        val answerBtn = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_call)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF10B981.toInt()) // Emerald Green
            }
            setPadding(dpToPx(8f), dpToPx(8f), dpToPx(8f), dpToPx(8f))
            layoutParams = LinearLayout.LayoutParams(dpToPx(38f), dpToPx(38f))
            setOnClickListener {
                Log.i(TAG, "⚡ Answer pressed on incoming call pill - answering directly via WebRtcEngine (<100ms)")
                stopRinging()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(CallMessagingService.NOTIFICATION_ID)
                nm?.cancel(1001)

                // Answer directly via WebRtcEngine in background (<100ms)
                val engine = WebRtcEngine.getInstanceIfCreated() ?: WebRtcEngine.getInstance(applicationContext)
                engine.answerIncomingCall(callId, callerName, callerNumber, callType.name)
                if (callType == CallType.VIDEO) {
                    openFullScreenCallActivity(callId, autoAnswer = false)
                    removeFloatingView()
                } else {
                    // Switch pill to active in-call pill
                    showActiveCallPill()
                }
            }
        }

        buttonsContainer.addView(silenceBtn)
        buttonsContainer.addView(declineBtn)
        buttonsContainer.addView(answerBtn)

        pill.addView(infoArea)
        pill.addView(buttonsContainer)

        // 🎯 Touch & Drag Listener attached to infoArea so action buttons can receive clean clicks!
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        infoArea.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (Math.abs(dx) > 10 || Math.abs(dy) > 10) {
                        isDragging = true
                        params.x = initialX + dx.toInt()
                        params.y = (initialY + dy.toInt()).coerceAtLeast(-dpToPx(60f))
                        if (dy < -dpToPx(15f)) {
                            pill.alpha = (1f - (-dy / dpToPx(85f).toFloat())).coerceIn(0.25f, 1f)
                        } else {
                            pill.alpha = 1f
                        }
                        try { wm.updateViewLayout(pill, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dy = event.rawY - initialTouchY
                    if (isDragging && (dy < -dpToPx(34f) || params.y < dpToPx(6f))) {
                        // Smoothly animate upward to hide the pop-up bubble when dragged up
                        pill.animate()
                            .translationY(-dpToPx(90f).toFloat())
                            .alpha(0f)
                            .setDuration(180L)
                            .withEndAction {
                                lastPillX = 0
                                lastPillY = dpToPx(36f)
                                removeFloatingView()
                                stopSelf()
                            }
                            .start()
                    } else {
                        pill.alpha = 1f
                        lastPillX = params.x
                        lastPillY = params.y.coerceAtLeast(dpToPx(16f))
                        if (!isDragging) {
                            openFullScreenCallActivity(callId, autoAnswer = false)
                        }
                    }
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(pill, params)
            floatingView = pill
            isShowingPill = true
            Log.d(TAG, "Draggable incoming call pill attached successfully")
            // BUG-24: Register screen-on receiver HERE (persistent foreground service) not in
            // CallMessagingService (which is transient and gets destroyed after onMessageReceived).
            registerScreenOnReceiver()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add incoming call pill to WindowManager", e)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // 2. ACTIVE IN-CALL PILL (Draggable with Live Timer & Controls)
    // ─────────────────────────────────────────────────────────────────────────────
    @SuppressLint("ClickableViewAccessibility")
    private fun showActiveCallPill() {
        promoteForegroundToMicrophoneIfPermitted()
        if (com.example.MainActivity.isForeground || com.example.MainActivity.isInPipMode) {
            Log.d(TAG, "MainActivity is in foreground or PiP mode - checking again in 150ms")
            handler.postDelayed({
                if (!com.example.MainActivity.isForeground && !com.example.MainActivity.isInPipMode) {
                    val status = WebRtcEngine.getInstanceIfCreated()?.state?.value?.callStatus
                    if (status == CallStatus.ANSWERED || status == CallStatus.CALLING) {
                        showActiveCallPill()
                    }
                }
            }, 150)
            removeFloatingView()
            return
        }

        // Idempotency: avoid removing and re-adding if already showing active pill
        if (isShowingPill && _bubbleState.value is FloatingBubbleState.Active && floatingView != null) {
            Log.d(TAG, "Active call pill already visible — skipping duplicate addView")
            return
        }

        removeFloatingView(clearState = false)
        val wm = windowManager ?: return

        val engine = WebRtcEngine.getInstanceIfCreated()
        val engineStartTime = engine?.state?.value?.callStartedAtMillis ?: 0L
        val currentDuration = engine?.state?.value?.callDurationSeconds ?: 0
        callStartTime = when {
            engineStartTime > 0L -> engineStartTime
            currentDuration > 0 -> System.currentTimeMillis() - (currentDuration * 1000L)
            else -> System.currentTimeMillis()
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = if (lastPillX != Int.MIN_VALUE) lastPillX else 0
            y = if (lastPillY != Int.MIN_VALUE) lastPillY else dpToPx(36f)
            windowAnimations = 0
        }

        // Draggable In-Call Pill Card
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(14f), dpToPx(10f), dpToPx(14f), dpToPx(10f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(24f).toFloat()
                colors = intArrayOf(0xFF111827.toInt(), 0xFF1F2937.toInt()) // Gray 900 -> Gray 800
                setStroke(dpToPx(1.5f), 0xFF10B981.toInt()) // Glowing Green active call border
            }
            elevation = dpToPx(12f).toFloat()
        }

        // 🎯 Info Area (Indicator + Name + Timer) — Touch/Drag this area to move or tap to expand full-screen
        val infoArea = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
        }

        // Pulsing Green Indicator Dot
        val liveIndicator = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF10B981.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(dpToPx(10f), dpToPx(10f)).apply {
                marginEnd = dpToPx(8f)
            }
        }

        // Name + Live Duration Timer
        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val resolvedPeerPair = run {
            val activeCall = engine?.state?.value?.activeCall
            val fb = try { FirebaseManager.getInstance(applicationContext) } catch (_: Exception) { null }
            val myPhone = fb?.currentUser?.value?.phoneNumber ?: ""
            val isOutgoing = engine?.state?.value?.isCaller == true ||
                (myPhone.isNotBlank() && activeCall != null && com.example.util.ContactsHelper.numbersMatch(activeCall.callerNumber, myPhone))
            val peerNum = com.example.data.model.CallIdentitySanitizer.cleanNumber(
                if (activeCall != null) {
                    if (isOutgoing) activeCall.calleeNumber else activeCall.callerNumber
                } else callerNumber
            ).ifBlank { com.example.data.model.CallIdentitySanitizer.cleanNumber(callerNumber) }
            val rawPeerName = if (activeCall != null) {
                if (isOutgoing) activeCall.calleeName else activeCall.callerName
            } else callerName
            val contactName = if (peerNum.isNotBlank()) {
                fb?.syncedContacts?.value?.find { com.example.util.ContactsHelper.numbersMatch(it.phoneNumber, peerNum) }?.name
            } else null
            val regUserName = if (peerNum.isNotBlank()) {
                fb?.lookupUserByNumber(peerNum)?.displayName
            } else null
            val bestName = contactName?.takeUnless { com.example.data.model.CallIdentitySanitizer.isPlaceholderName(it) }
                ?: regUserName?.takeUnless { com.example.data.model.CallIdentitySanitizer.isPlaceholderName(it) }
                ?: rawPeerName.takeUnless { com.example.data.model.CallIdentitySanitizer.isPlaceholderName(it) }
                ?: callerName.takeUnless { com.example.data.model.CallIdentitySanitizer.isPlaceholderName(it) }
                ?: peerNum.ifBlank { "Active Call" }
            bestName to peerNum
        }
        val resolvedPeerName = resolvedPeerPair.first
        val resolvedPeerNumber = resolvedPeerPair.second
        if (callId.isNotBlank()) {
            boundCallId = callId
        }
        _bubbleState.value = FloatingBubbleState.Active(
            callId = callId,
            callerName = resolvedPeerName,
            callerNumber = resolvedPeerNumber,
            callType = callType,
            startedAtMs = callStartTime
        )

        val nameView = TextView(this).apply {
            text = resolvedPeerName
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
            maxWidth = dpToPx(110f)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }

        val timerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val timerView = TextView(this).apply {
            text = "00:00"
            setTextColor(0xFF34D399.toInt()) // Emerald 400
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.MONOSPACE
        }

        val qualityBadgeView = TextView(this).apply {
            val eng = WebRtcEngine.getInstanceIfCreated()
            val rtt = eng?.state?.value?.roundTripTimeMs ?: 0
            text = if (rtt > 0) " • HD ${rtt}ms" else " • HD"
            setTextColor(0xFF22C55E.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }

        timerRow.addView(timerView)
        timerRow.addView(qualityBadgeView)

        infoCol.addView(nameView)
        infoCol.addView(timerRow)

        infoArea.addView(liveIndicator)
        infoArea.addView(infoCol)

        // Live Timer Loop
        timerRunnable?.let { handler.removeCallbacks(it) }
        timerRunnable = object : Runnable {
            override fun run() {
                val eng = WebRtcEngine.getInstanceIfCreated()
                val elapsedSeconds = if (eng != null && eng.state.value.callDurationSeconds > 0) {
                    eng.state.value.callDurationSeconds.toLong()
                } else {
                    ((System.currentTimeMillis() - callStartTime) / 1000).coerceAtLeast(0)
                }
                val mins = elapsedSeconds / 60
                val secs = elapsedSeconds % 60
                timerView.text = String.format("%02d:%02d", mins, secs)
                handler.postDelayed(this, 1000)
            }
        }

        // Action Buttons Row (Mute, Speaker, End — NEVER opens full screen!)
        val buttonsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Quick Mic Mute Toggle Button
        var isMuted = engine?.state?.value?.isMuted ?: false
        val muteBtn = ImageView(this).apply {
            setImageResource(if (isMuted) com.example.R.drawable.ic_mic_off else com.example.R.drawable.ic_mic_on)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isMuted) 0xFF7F1D1D.toInt() else 0xFF374151.toInt())
            }
            setPadding(dpToPx(7f), dpToPx(7f), dpToPx(7f), dpToPx(7f))
            layoutParams = LinearLayout.LayoutParams(dpToPx(34f), dpToPx(34f)).apply {
                marginStart = dpToPx(10f)
            }
            setOnClickListener {
                val eng = WebRtcEngine.getInstanceIfCreated() ?: return@setOnClickListener
                eng.toggleMute()
                isMuted = eng.state.value.isMuted
                setImageResource(if (isMuted) com.example.R.drawable.ic_mic_off else com.example.R.drawable.ic_mic_on)
                setColorFilter(if (isMuted) 0xFFEF4444.toInt() else Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (isMuted) 0xFF7F1D1D.toInt() else 0xFF374151.toInt())
                }
            }
        }

        // Quick Speaker Toggle Button
        var isSpeaker = engine?.state?.value?.isSpeakerOn ?: false
        val speakerBtn = ImageView(this).apply {
            setImageResource(if (isSpeaker) com.example.R.drawable.ic_speaker_on else com.example.R.drawable.ic_speaker_off)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isSpeaker) 0xFF134E4A.toInt() else 0xFF374151.toInt())
            }
            setPadding(dpToPx(7f), dpToPx(7f), dpToPx(7f), dpToPx(7f))
            layoutParams = LinearLayout.LayoutParams(dpToPx(34f), dpToPx(34f)).apply {
                marginStart = dpToPx(8f)
            }
            setOnClickListener {
                val eng = WebRtcEngine.getInstanceIfCreated() ?: return@setOnClickListener
                eng.toggleSpeaker()
                isSpeaker = eng.state.value.isSpeakerOn
                setImageResource(if (isSpeaker) com.example.R.drawable.ic_speaker_on else com.example.R.drawable.ic_speaker_off)
                setColorFilter(if (isSpeaker) 0xFF00ADB5.toInt() else Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (isSpeaker) 0xFF134E4A.toInt() else 0xFF374151.toInt())
                }
            }
        }

        // Red End Call Button
        val endBtn = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFEF4444.toInt())
            }
            setPadding(dpToPx(8f), dpToPx(8f), dpToPx(8f), dpToPx(8f))
            layoutParams = LinearLayout.LayoutParams(dpToPx(34f), dpToPx(34f)).apply {
                marginStart = dpToPx(8f)
            }
            setOnClickListener {
                Log.i(TAG, "End Call pressed on active floating pill")
                stopRinging()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(CallMessagingService.NOTIFICATION_ID)
                nm?.cancel(1001)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try { LksConnectionService.disconnectCall() } catch (_: Exception) {}
                }

                (WebRtcEngine.getInstanceIfCreated() ?: WebRtcEngine.getInstance(applicationContext)).endCall()
                removeFloatingView()
                stopSelf()
            }
        }

        buttonsContainer.addView(muteBtn)
        buttonsContainer.addView(speakerBtn)
        buttonsContainer.addView(endBtn)

        pill.addView(infoArea)
        pill.addView(buttonsContainer)

        // 🎯 Touch & Drag Listener on infoArea with smooth edge drag
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        infoArea.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (Math.abs(dx) > 10 || Math.abs(dy) > 10) {
                        isDragging = true
                        params.x = initialX + dx.toInt()
                        params.y = (initialY + dy.toInt()).coerceAtLeast(-dpToPx(60f))
                        if (dy < -dpToPx(15f)) {
                            pill.alpha = (1f - (-dy / dpToPx(85f).toFloat())).coerceIn(0.25f, 1f)
                        } else {
                            pill.alpha = 1f
                        }
                        try { wm.updateViewLayout(pill, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dy = event.rawY - initialTouchY
                    if (isDragging && (dy < -dpToPx(34f) || params.y < dpToPx(6f))) {
                        // Smoothly animate upward to hide the pop-up bubble when dragged up
                        pill.animate()
                            .translationY(-dpToPx(90f).toFloat())
                            .alpha(0f)
                            .setDuration(180L)
                            .withEndAction {
                                lastPillX = 0
                                lastPillY = dpToPx(36f)
                                removeFloatingView()
                                stopSelf()
                            }
                            .start()
                    } else {
                        pill.alpha = 1f
                        lastPillX = params.x
                        lastPillY = params.y.coerceAtLeast(dpToPx(16f))
                        if (!isDragging) {
                            stopRinging()
                            openFullScreenCallActivity(callId, autoAnswer = false)
                        }
                    }
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(pill, params)
            floatingView = pill
            isShowingPill = true
            activeTimerView = timerView
            activeQualityBadgeView = qualityBadgeView
            activeMuteBtn = muteBtn
            activeSpeakerBtn = speakerBtn
            timerRunnable?.let { handler.post(it) }
            Log.d(TAG, "Active call draggable pill attached to WindowManager")
        } catch (e: Exception) {
            timerRunnable?.let { handler.removeCallbacks(it) }
            timerRunnable = null
            activeTimerView = null
            activeQualityBadgeView = null
            activeMuteBtn = null
            activeSpeakerBtn = null
            Log.e(TAG, "Failed to add active call pill to WindowManager", e)
        }
    }

    private fun openFullScreenCallActivity(callId: String, autoAnswer: Boolean) {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("incoming_call", true)
                putExtra("call_id", callId)
                putExtra("auto_answer", autoAnswer)
                putExtra("caller_name", callerName)
                putExtra("caller_number", callerNumber)
                putExtra("call_type", callType.name)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch MainActivity from floating pill", e)
        }
    }

    private fun removeFloatingView(clearState: Boolean = true) {
        timerRunnable?.let { handler.removeCallbacks(it) }
        timerRunnable = null
        activeTimerView = null
        activeQualityBadgeView = null
        activeMuteBtn = null
        activeSpeakerBtn = null
        callDocListener?.remove()
        callDocListener = null
        floatingView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {}
        }
        floatingView = null
        isShowingPill = false
        if (clearState) {
            _bubbleState.value = FloatingBubbleState.Hidden
        }
        // BUG-24: Clean up screen-on receiver when pill is removed
        unregisterScreenOnReceiver()
    }

    private fun updateActivePillControls(rtcState: com.example.webrtc.WebRtcState) {
        activeMuteBtn?.let { btn ->
            val isMuted = rtcState.isMuted
            btn.setImageResource(if (isMuted) com.example.R.drawable.ic_mic_off else com.example.R.drawable.ic_mic_on)
            btn.setColorFilter(if (isMuted) 0xFFEF4444.toInt() else Color.WHITE)
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isMuted) 0xFF7F1D1D.toInt() else 0xFF374151.toInt())
            }
        }
        activeSpeakerBtn?.let { btn ->
            val isSpeaker = rtcState.isSpeakerOn
            btn.setImageResource(if (isSpeaker) com.example.R.drawable.ic_speaker_on else com.example.R.drawable.ic_speaker_off)
            btn.setColorFilter(if (isSpeaker) 0xFF00ADB5.toInt() else Color.WHITE)
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isSpeaker) 0xFF134E4A.toInt() else 0xFF374151.toInt())
            }
        }
        if (rtcState.callDurationSeconds > 0) {
            updateActivePillTimer(rtcState.callDurationSeconds)
        }
        activeQualityBadgeView?.let { qv ->
            val bars = rtcState.networkQualityBars
            val rtt = rtcState.roundTripTimeMs
            when {
                bars >= 4 -> {
                    qv.text = if (rtt > 0) " • HD ${rtt}ms" else " • HD"
                    qv.setTextColor(0xFF22C55E.toInt()) // Green
                }
                bars == 3 -> {
                    qv.text = if (rtt > 0) " • ${rtt}ms" else " • Good"
                    qv.setTextColor(0xFFF59E0B.toInt()) // Amber
                }
                else -> {
                    qv.text = " • Weak"
                    qv.setTextColor(0xFFEF4444.toInt()) // Red
                }
            }
        }
    }

    private fun updateActivePillTimer(durationSeconds: Int) {
        activeTimerView?.let { tv ->
            val mins = durationSeconds / 60
            val secs = durationSeconds % 60
            tv.text = String.format("%02d:%02d", mins, secs)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "LKS Floating Call Overlay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active floating call pill notification"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.createNotificationChannel(channel)
        }
    }

    private fun hasMicPermission(): Boolean {
        return androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun promoteForegroundToMicrophoneIfPermitted() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!hasMicPermission()) {
            Log.d(TAG, "Skipping MICROPHONE FGS promotion: RECORD_AUDIO permission not granted")
            return
        }
        val desiredType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (currentFgsType == desiredType) return
        startServiceForeground("Call in progress", forceActiveMic = true)
    }

    private fun startServiceForeground(text: String, forceActiveMic: Boolean = false) {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LKS Call Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val isActiveCall = forceActiveMic || _bubbleState.value is FloatingBubbleState.Active
        val canUseMicFgs = hasMicPermission()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val fgsType = if (isActiveCall && canUseMicFgs) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(NOTIFICATION_ID, notification, fgsType)
                currentFgsType = fgsType
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val fgsType = if (canUseMicFgs) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
                if (fgsType != 0) {
                    startForeground(NOTIFICATION_ID, notification, fgsType)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                currentFgsType = fgsType
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start foreground (isActive=$isActiveCall, mic=$canUseMicFgs): ${e.message}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    currentFgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } catch (_: Throwable) {
                    try { stopSelf() } catch (_: Throwable) {}
                }
            } else {
                try {
                    startForeground(NOTIFICATION_ID, notification)
                } catch (_: Throwable) {
                    try { stopSelf() } catch (_: Throwable) {}
                }
            }
        }
    }
}
