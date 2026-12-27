package com.example.services

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import androidx.annotation.RequiresApi
import com.example.data.model.CallType
import com.example.webrtc.WebRtcEngine

/**
 * LksConnectionService
 * Self-Managed ConnectionService that bridges Android Telecom with LKS WebRtcEngine.
 * Handles Bluetooth HFP events (answer, hangup, reject) from wireless earbuds/headsets.
 */
@RequiresApi(Build.VERSION_CODES.O)
class LksConnectionService : ConnectionService() {

    companion object {
        private const val TAG = "LksConnectionService"
        var activeConnection: LksCallConnection? = null
            private set

        fun setCallActive() {
            activeConnection?.let {
                it.setActive()
                Log.d(TAG, "Telecom Connection set to ACTIVE")
            }
        }

        fun setAudioRoute(route: Int): Boolean {
            val conn = activeConnection ?: return false
            if (conn.state == android.telecom.Connection.STATE_RINGING || conn.state == android.telecom.Connection.STATE_INITIALIZING) {
                Log.d(TAG, "🛡️ Suppressing setAudioRoute($route) while Connection is in STATE_RINGING/INITIALIZING")
                return false
            }
            return try {
                conn.setAudioRoute(route)
                Log.d(TAG, "Telecom Connection setAudioRoute to: $route")
                true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to set Telecom audio route: ${e.message}")
                false
            }
        }

        fun setCallOnHold(onHold: Boolean) {
            activeConnection?.let {
                try {
                    if (onHold) {
                        it.setOnHold()
                        Log.d(TAG, "Telecom Connection set to ON_HOLD")
                    } else {
                        it.setActive()
                        Log.d(TAG, "Telecom Connection resumed to ACTIVE")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to set Telecom hold state: ${e.message}")
                }
            }
        }

        fun clearActiveConnection() {
            activeConnection = null
        }

        fun hasActiveConnection(): Boolean {
            val conn = activeConnection ?: return false
            return conn.state != Connection.STATE_DISCONNECTED
        }

        fun disconnectCall(expectedCallId: String? = null) {
            activeConnection?.let { conn ->
                if (!expectedCallId.isNullOrBlank() && conn.callId.isNotBlank() && conn.callId != expectedCallId) {
                    Log.d(TAG, "Skipping disconnectCall for stale callId=$expectedCallId (active=${conn.callId})")
                    return
                }
                conn.setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
                conn.destroy()
                activeConnection = null
                Log.d(TAG, "Telecom Connection set to DISCONNECTED and destroyed")
            }
        }
    }

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ): Connection {
        Log.d(TAG, "onCreateIncomingConnection received by Telecom")
        activeConnection?.let {
            try {
                it.setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
                it.destroy()
            } catch (_: Exception) {}
        }

        // Read from both top-level extras and EXTRA_INCOMING_CALL_EXTRAS (for Samsung One UI compatibility)
        val topExtras = request?.extras ?: Bundle()
        val nestedExtras = topExtras.getBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS)
        val engine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
        val rawCallId = topExtras.getString("call_id")?.takeIf { it.isNotBlank() }
            ?: nestedExtras?.getString("call_id")?.takeIf { it.isNotBlank() }
            ?: engine?.state?.value?.activeCall?.callId
            ?: ""
        val uriNum = request?.address?.schemeSpecificPart?.takeIf { it.isNotBlank() && !it.equals("LKS", ignoreCase = true) }
            ?: topExtras.getParcelable<Uri>(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS)?.schemeSpecificPart?.takeIf { it.isNotBlank() && !it.equals("LKS", ignoreCase = true) }
        val rawCallerNumber = topExtras.getString("caller_number")?.takeIf { it.isNotBlank() }
            ?: nestedExtras?.getString("caller_number")?.takeIf { it.isNotBlank() }
            ?: uriNum
            ?: ""
        val callerNumber = engine?.resolveCallerNumberForCall(rawCallId, rawCallerNumber)
            ?.ifBlank { com.example.data.model.CallIdentitySanitizer.cleanNumber(rawCallerNumber) }
            ?: com.example.data.model.CallIdentitySanitizer.cleanNumber(rawCallerNumber)
        val rawCallerName = topExtras.getString("caller_name")?.takeIf { it.isNotBlank() }
            ?: nestedExtras?.getString("caller_name")?.takeIf { it.isNotBlank() }
            ?: ""
        val callerName = engine?.resolveCallerNameForCall(rawCallId, rawCallerName, callerNumber)
            ?.ifBlank { callerNumber.ifBlank { "LKS Caller" } }
            ?: com.example.data.model.CallIdentitySanitizer.cleanName(rawCallerName).ifBlank { callerNumber.ifBlank { "LKS Caller" } }
        val callId = rawCallId
        val callTypeStr = topExtras.getString("call_type")?.takeIf { it.isNotBlank() }
            ?: nestedExtras?.getString("call_type")?.takeIf { it.isNotBlank() }
            ?: engine?.resolveCallTypeForCall(callId)
            ?: "AUDIO"
        val callType = try { CallType.valueOf(callTypeStr) } catch (_: Exception) { CallType.AUDIO }

        val connection = LksCallConnection(this, callId, callerName, callerNumber, callType, isIncoming = true)
        connection.setCallerDisplayName(callerName, TelecomManager.PRESENTATION_ALLOWED)
        val addressUri = Uri.fromParts(PhoneAccount.SCHEME_SIP, callerNumber.ifBlank { "LKS" }, null)
        connection.setAddress(addressUri, TelecomManager.PRESENTATION_ALLOWED)
        connection.setRinging()
        connection.extras = topExtras

        activeConnection = connection
        return connection
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ): Connection {
        Log.d(TAG, "onCreateOutgoingConnection received by Telecom")
        activeConnection?.let {
            try {
                it.setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
                it.destroy()
            } catch (_: Exception) {}
        }

        val extras = request?.extras?.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS) ?: request?.extras ?: Bundle()
        val callId = extras.getString("call_id") ?: ""
        val calleeName = extras.getString("callee_name") ?: "LKS Contact"
        val calleeNumber = extras.getString("callee_number") ?: ""
        val callTypeStr = extras.getString("call_type") ?: "AUDIO"
        val callType = try { CallType.valueOf(callTypeStr) } catch (_: Exception) { CallType.AUDIO }

        val connection = LksCallConnection(this, callId, calleeName, calleeNumber, callType, isIncoming = false)
        connection.setCallerDisplayName(calleeName, TelecomManager.PRESENTATION_ALLOWED)
        val addressUri = Uri.fromParts(PhoneAccount.SCHEME_SIP, calleeNumber.ifBlank { "LKS" }, null)
        connection.setAddress(addressUri, TelecomManager.PRESENTATION_ALLOWED)
        connection.setDialing()
        connection.extras = extras

        activeConnection = connection
        return connection
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ) {
        Log.e(TAG, "onCreateIncomingConnectionFailed in Telecom")
        super.onCreateIncomingConnectionFailed(connectionManagerPhoneAccount, request)
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ) {
        Log.e(TAG, "onCreateOutgoingConnectionFailed in Telecom")
        super.onCreateOutgoingConnectionFailed(connectionManagerPhoneAccount, request)
    }
}

class LksCallConnection(
    val context: android.content.Context,
    val callId: String,
    val peerName: String,
    val peerNumber: String,
    val callType: CallType,
    val isIncoming: Boolean
) : Connection() {

    private val connectionStartTime = System.currentTimeMillis()
    private var lastTelecomMuted: Boolean? = null

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            connectionProperties = PROPERTY_SELF_MANAGED
        }
        connectionCapabilities = CAPABILITY_HOLD or CAPABILITY_SUPPORT_HOLD or CAPABILITY_MUTE
        audioModeIsVoip = true
    }

    override fun onAnswer(videoState: Int) {
        Log.i("LksCallConnection", "🎯 Bluetooth Headset / System answered the call via Telecom! callId=$callId")
        try { com.example.util.LksIncomingRingtonePlayer.stop() } catch (_: Exception) {}
        try { com.example.services.LksKeepAliveService.stopRingtone(context) } catch (_: Exception) {}
        try {
            val nm = context.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            nm?.cancel(1001)
        } catch (_: Exception) {}
        try { com.example.services.FloatingCallBubbleService.hide(context, callId.ifBlank { null }) } catch (_: Exception) {}
        val engine = WebRtcEngine.getInstanceIfCreated() ?: WebRtcEngine.getInstance(context)
        engine.answerIncomingCall(callId, peerName, peerNumber, callType.name)
        if (state != STATE_ACTIVE) {
            setActive()
        }
    }

    override fun onReject() {
        Log.i("LksCallConnection", "🎯 Bluetooth Headset / System rejected the call via Telecom! callId=$callId")
        setDisconnected(DisconnectCause(DisconnectCause.REJECTED))
        destroy()
        LksConnectionService.clearActiveConnection()
        com.example.util.LksIncomingRingtonePlayer.stop()
        try { com.example.services.LksKeepAliveService.stopRingtone(context) } catch (_: Exception) {}
        com.example.services.FloatingCallBubbleService.hide(context)
        (WebRtcEngine.getInstanceIfCreated() ?: WebRtcEngine.getInstance(context)).declineCall(callId, peerNumber)
    }

    override fun onDisconnect() {
        val cause = disconnectCause
        Log.i("LksCallConnection", "Telecom onDisconnect called: causeCode=${cause?.code}, causeDesc=${cause?.description}, callId=$callId, isIncoming=$isIncoming, state=$state")

        // 🛡️ CRITICAL GUARD: If this is an incoming call that has NOT been answered yet (still RINGING/INITIALIZING),
        // Android Telecom onDisconnect is just the system releasing its internal phone account connection.
        // The user did NOT hang up (the user can only decline via onReject()).
        // DO NOT terminate the WebRTC call! Preserve the incoming ringing UI and ringtone!
        if (isIncoming && (state == STATE_RINGING || state == STATE_INITIALIZING)) {
            Log.w("LksCallConnection", "🛡️ Telecom disconnect occurred while incoming call is still RINGING. Preserving active ringing call!")
            try {
                setDisconnected(cause ?: DisconnectCause(DisconnectCause.LOCAL))
                destroy()
                LksConnectionService.clearActiveConnection()
            } catch (_: Exception) {}
            return
        }

        // Guard: If Android OS Telecom kills this connection because of cellular radio/telephony drop
        // (ERROR, RESTRICTED, CANCELED, OTHER), DO NOT terminate the WebRTC call!
        // The VoIP call is active over Wi-Fi / IP and has nothing to do with cellular radio status.
        if (cause != null && (
            cause.code == DisconnectCause.ERROR ||
            cause.code == DisconnectCause.RESTRICTED ||
            cause.code == DisconnectCause.CANCELED ||
            cause.code == DisconnectCause.OTHER
        )) {
            Log.w("LksCallConnection", "🛡️ Telecom disconnect triggered by cellular/radio state change (${cause.code}). Preserving active VoIP call!")
            try {
                setDisconnected(cause)
                destroy()
                LksConnectionService.clearActiveConnection()
            } catch (_: Exception) {}
            return
        }

        Log.i("LksCallConnection", "🎯 Bluetooth Headset / System hung up the call via Telecom! callId=$callId")
        setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
        destroy()
        LksConnectionService.clearActiveConnection()
        com.example.util.LksIncomingRingtonePlayer.stop()
        try { com.example.services.LksKeepAliveService.stopRingtone(context) } catch (_: Exception) {}
        com.example.services.FloatingCallBubbleService.hide(context)
        (WebRtcEngine.getInstanceIfCreated() ?: WebRtcEngine.getInstance(context)).endCall(callId)
    }

    override fun onHold() {
        Log.i("LksCallConnection", "🎯 System / Bluetooth Headset requested Hold via Telecom! callId=$callId (state=$state)")
        val engine = WebRtcEngine.getInstanceIfCreated() ?: return
        val activeCallId = engine.state.value.activeCall?.callId
        val activeStatus = engine.state.value.callStatus
        val isCellular = try { engine.audioRouteManager.isCellularCallActiveNow() } catch (_: Throwable) { false }
        val audioMode = try { engine.audioRouteManager.getAudioModeForLog() } catch (_: Throwable) { -99 }
        val tmState = try { engine.audioRouteManager.getTelephonyCallStateForLog() } catch (_: Throwable) { -1 }
        val msSinceConfigured = try { engine.audioRouteManager.msSinceAudioConfigured() } catch (_: Throwable) { -1L }

        val isStaleCall = !activeCallId.isNullOrBlank() && callId.isNotBlank() && callId != activeCallId
        val isNotAnswered = activeStatus != com.example.data.model.CallStatus.ANSWERED
        val isSpuriousStartupHold = !isCellular && (state != STATE_ACTIVE || msSinceConfigured in 0L until 3_500L)

        if (isStaleCall || isNotAnswered || isSpuriousStartupHold) {
            Log.w(
                "LksCallConnection",
                "🛡️ Suppressing spurious Telecom onHold (callId=$callId, activeCallId=$activeCallId, status=$activeStatus, connState=$state, isCellular=$isCellular, audioMode=$audioMode, tmState=$tmState, msSinceConfigured=$msSinceConfigured)"
            )
            com.example.util.logging.LksLogger.event(
                "AUDIO_HOLD",
                "TELECOM_ON_HOLD_SUPPRESSED",
                mapOf(
                    "callId" to callId,
                    "activeStatus" to activeStatus.name,
                    "connState" to state,
                    "classifiedAsCellular" to isCellular,
                    "audioMode" to audioMode,
                    "tmState" to tmState,
                    "msSinceConfigured" to msSinceConfigured,
                    "reason" to when {
                        isStaleCall -> "STALE_CALL"
                        isNotAnswered -> "NOT_ANSWERED"
                        else -> "SPURIOUS_STARTUP_NON_CELLULAR"
                    }
                )
            )
            if (!isStaleCall && !isNotAnswered) {
                try { setActive() } catch (_: Exception) {}
            }
            return
        }

        setOnHold()
        com.example.util.logging.LksLogger.event(
            "AUDIO_HOLD",
            "TELECOM_ON_HOLD",
            mapOf(
                "callId" to callId,
                "classifiedAsCellular" to isCellular,
                "audioMode" to audioMode,
                "tmState" to tmState,
                "msSinceConfigured" to msSinceConfigured,
                "connState" to state
            )
        )
        engine.putCallOnHold(onHold = true, isCellularInterruption = isCellular)
    }

    override fun onUnhold() {
        Log.i("LksCallConnection", "🎯 System / Bluetooth Headset requested Unhold via Telecom! callId=$callId")
        setActive()
        com.example.util.logging.LksLogger.event(
            "AUDIO_HOLD",
            "TELECOM_ON_UNHOLD",
            mapOf("callId" to callId)
        )
        WebRtcEngine.getInstanceIfCreated()?.putCallOnHold(false)
    }

    override fun onSilence() {
        val elapsed = System.currentTimeMillis() - connectionStartTime
        Log.i("LksCallConnection", "Telecom onSilence called on callId=$callId (elapsed=${elapsed}ms)")
        // 🛡️ CRITICAL OEM GUARD: On Samsung One UI, Xiaomi HyperOS, and Android 12+, Telecom autonomously sends
        // onSilence() to self-managed ConnectionServices when floating overlay windows (TYPE_APPLICATION_OVERLAY) are
        // added or when system focus shifts. To avoid muting/killing the ringtone when our floating pill appears,
        // we DO NOT silence playback from here. Physical volume button silencing is reliably handled via
        // VOLUME_CHANGED_ACTION in LksIncomingRingtonePlayer and the dedicated Silence button on the floating pill.
    }

    override fun onCallAudioStateChanged(state: android.telecom.CallAudioState?) {
        super.onCallAudioStateChanged(state)
        val route = state?.route ?: return
        Log.d("LksCallConnection", "Telecom onCallAudioStateChanged: route=$route, isMuted=${state.isMuted}")

        val engine = WebRtcEngine.getInstanceIfCreated() ?: return
        val prevTelecomMuted = lastTelecomMuted
        lastTelecomMuted = state.isMuted
        if (prevTelecomMuted != null &&
            prevTelecomMuted != state.isMuted &&
            engine.state.value.callStatus == com.example.data.model.CallStatus.ANSWERED &&
            !engine.state.value.isOnHold &&
            this.state != android.telecom.Connection.STATE_HOLDING
        ) {
            engine.setMicrophoneMute(state.isMuted)
        }

        // 🛡️ CRITICAL GUARD: During incoming ringing, Telecom defaults to ROUTE_EARPIECE on Samsung/Xiaomi.
        // We MUST NOT pass this route change to WebRtcEngine/AudioRouteManager while ringing,
        // otherwise Android forces AudioManager.MODE_IN_COMMUNICATION with EARPIECE,
        // which hijacks the incoming ringtone from loudspeaker to the earpiece!
        if (this.state == android.telecom.Connection.STATE_RINGING || this.state == android.telecom.Connection.STATE_INITIALIZING) {
            Log.d("LksCallConnection", "🛡️ Suppressing onCallAudioStateChanged during STATE_RINGING / INITIALIZING")
            return
        }
        if (engine.state.value.callStatus == com.example.data.model.CallStatus.RINGING ||
            engine.state.value.callStatus == com.example.data.model.CallStatus.IDLE) {
            Log.d("LksCallConnection", "🛡️ Suppressing onCallAudioStateChanged because WebRtcEngine callStatus is ${engine.state.value.callStatus}")
            return
        }

        val targetType = when (route) {
            android.telecom.CallAudioState.ROUTE_SPEAKER -> com.example.webrtc.AudioDeviceType.SPEAKERPHONE
            android.telecom.CallAudioState.ROUTE_BLUETOOTH -> com.example.webrtc.AudioDeviceType.BLUETOOTH
            android.telecom.CallAudioState.ROUTE_WIRED_HEADSET -> com.example.webrtc.AudioDeviceType.WIRED_HEADSET
            android.telecom.CallAudioState.ROUTE_EARPIECE -> com.example.webrtc.AudioDeviceType.EARPIECE
            else -> null
        }
        if (targetType != null) {
            engine.onTelecomAudioRouteChanged(targetType)
        }
    }

    override fun onShowIncomingCallUi() {
        val km = context.getSystemService(android.content.Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val isLocked = km?.isKeyguardLocked == true
        if (isLocked) {
            Log.d("LksCallConnection", "onShowIncomingCallUi triggered on locked device -> launching full screen UI")
            com.example.util.LksIncomingRingtonePlayer.start(context, peerNumber, callId)
            try {
                val fullScreenIntent = android.content.Intent(context, com.example.MainActivity::class.java).apply {
                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("incoming_call", true)
                    putExtra("call_id", callId)
                    putExtra("caller_name", peerName)
                    putExtra("caller_number", peerNumber)
                    putExtra("call_type", callType.name)
                }
                context.startActivity(fullScreenIntent)
            } catch (e: Exception) {
                Log.e("LksCallConnection", "Failed to launch incoming call UI from Telecom", e)
            }
        } else {
            Log.d("LksCallConnection", "onShowIncomingCallUi on unlocked device")
            if (!com.example.MainActivity.isForeground) {
                val canDrawOverlays = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    android.provider.Settings.canDrawOverlays(context)
                } else true
                if (canDrawOverlays) {
                    com.example.services.FloatingCallBubbleService.showIncoming(context, callId, peerName, peerNumber, callType)
                }
            }
        }
    }
}
