package com.example.webrtc

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.data.model.CallType

/**
 * AudioRouteManager
 * Dedicated manager for VoIP audio routing across Speaker, Earpiece, Bluetooth SCO/BLE,
 * and Wired Headsets, with Samsung Voice Focus enhancement and Telecom subsystem synchronization.
 */
sealed interface AudioRoutePhase {
    data class Unconfigured(val preferredDevice: AudioDeviceType? = null) : AudioRoutePhase
    data class Active(
        val selectedDevice: AudioDeviceType,
        val availableDevices: List<AudioDeviceOption> = emptyList(),
        val explicitOverride: AudioDeviceType? = null,
        val explicitOverrideAtMs: Long = 0L,
        val lastNonBtDevice: AudioDeviceType = AudioDeviceType.EARPIECE,
        val focusGrantedAtMs: Long = 0L,
        val lastTelecomRoute: Int? = null,
        val callType: CallType = CallType.AUDIO
    ) : AudioRoutePhase
    data class InterruptedByCellular(val resumeState: Active) : AudioRoutePhase
}

class AudioRouteManager(
    private val context: Context,
    private val onRouteChanged: (
        selectedDevice: AudioDeviceOption,
        availableDevices: List<AudioDeviceOption>,
        isSpeakerOn: Boolean
    ) -> Unit,
    private val onCellularInterruption: (isInterrupted: Boolean) -> Unit
) {
    companion object {
        private const val TAG = "AudioRouteManager"

        /**
         * Distinguishes a real external GSM/carrier call from Android's self-managed VoIP
         * CALL_STATE_OFFHOOK echo (observed on POCO F1/HyperOS and Samsung One UI where
         * TelephonyCallback emits state=2 while audioMode remains MODE_IN_COMMUNICATION=3).
         */
        internal fun classifyCellularCallState(
            telephonyState: Int,
            audioMode: Int,
            sawCellularRinging: Boolean,
            hasActiveSelfManagedVoip: Boolean
        ): Boolean {
            if (audioMode == AudioManager.MODE_IN_CALL) return true
            return when (telephonyState) {
                TelephonyManager.CALL_STATE_RINGING -> true
                TelephonyManager.CALL_STATE_OFFHOOK -> sawCellularRinging || !hasActiveSelfManagedVoip
                else -> false
            }
        }
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var headsetReceiver: BroadcastReceiver? = null
    private var telephonyCallback: TelephonyCallback? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneStateListener: PhoneStateListener? = null
    private var audioModeChangedListener: AudioManager.OnModeChangedListener? = null
    @Volatile
    private var isCellularCallActiveFromTelephony: Boolean = false
    @Volatile
    private var sawCellularRinging: Boolean = false
    @Volatile
    private var callConfiguredAtMs: Long = 0L
    private var pendingCellularIdleRetryRunnable: Runnable? = null
    private var pendingOffhookVerifyRunnable: Runnable? = null

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val debouncedRefreshRunnable = Runnable { refreshAvailableAudioDevices() }
    private val delayedRefreshRunnable400 = Runnable { refreshAvailableAudioDevices() }
    private val delayedRefreshRunnable1000 = Runnable { refreshAvailableAudioDevices() }
    private val pendingBtRetries = java.util.concurrent.CopyOnWriteArrayList<Runnable>()
    private val pendingSpeakerRetries = java.util.concurrent.CopyOnWriteArrayList<Runnable>()

    @Volatile
    var phase: AudioRoutePhase = AudioRoutePhase.Unconfigured()
        private set

    private inline fun activePhaseOrNull(): AudioRoutePhase.Active? = when (val p = phase) {
        is AudioRoutePhase.Active -> p
        is AudioRoutePhase.InterruptedByCellular -> p.resumeState
        is AudioRoutePhase.Unconfigured -> null
    }

    private fun updateActivePhase(transform: (AudioRoutePhase.Active) -> AudioRoutePhase.Active) {
        when (val p = phase) {
            is AudioRoutePhase.Active -> phase = transform(p)
            is AudioRoutePhase.InterruptedByCellular -> phase = p.copy(resumeState = transform(p.resumeState))
            is AudioRoutePhase.Unconfigured -> Unit
        }
    }

    private fun cancelPendingBtRetries() {
        for (r in pendingBtRetries) {
            mainHandler.removeCallbacks(r)
        }
        pendingBtRetries.clear()
    }

    private fun cancelPendingSpeakerRetries() {
        for (r in pendingSpeakerRetries) {
            mainHandler.removeCallbacks(r)
        }
        pendingSpeakerRetries.clear()
    }

    private fun requestVoipAudioFocus(forceRefresh: Boolean = false) {
        val now = System.currentTimeMillis()
        val lastGrantedAt = activePhaseOrNull()?.focusGrantedAtMs ?: 0L
        if (!forceRefresh && lastGrantedAt > 0L &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || audioFocusRequest != null)
        ) {
            return
        }

        val focusAt = System.currentTimeMillis()
        updateActivePhase { it.copy(focusGrantedAtMs = focusAt) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (forceRefresh) {
                audioFocusRequest?.let { prior ->
                    try {
                        audioManager.abandonAudioFocusRequest(prior)
                    } catch (_: Exception) {}
                }
            }
            val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
            audioFocusRequest = focusRequest
            audioManager.requestAudioFocus(focusRequest)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
    }

    private fun triggerHardwareDeviceRefresh() {
        mainHandler.removeCallbacks(debouncedRefreshRunnable)
        mainHandler.postDelayed(debouncedRefreshRunnable, 150L)
    }

    val isAudioConfigured: Boolean
        get() = phase !is AudioRoutePhase.Unconfigured

    val currentAvailableDevices: List<AudioDeviceOption>
        get() = activePhaseOrNull()?.availableDevices ?: emptyList()

    val currentSelectedDevice: AudioDeviceType
        get() = when (val p = phase) {
            is AudioRoutePhase.Unconfigured -> p.preferredDevice ?: AudioDeviceType.EARPIECE
            is AudioRoutePhase.Active -> p.selectedDevice
            is AudioRoutePhase.InterruptedByCellular -> p.resumeState.selectedDevice
        }

    private fun hasActiveSelfManagedVoipConnection(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                com.example.services.LksConnectionService.hasActiveConnection()
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }
    }

    /**
     * Checks whether a real GSM/carrier phone call is active.
     * Returns (telephonyCheckAvailable, isCellularActive).
     * Never treats MODE_RINGTONE or a self-managed VoIP CALL_STATE_OFFHOOK echo as a cellular call.
     */
    private fun queryCellularCallState(): Pair<Boolean, Boolean> {
        val mode = try { audioManager.mode } catch (_: Exception) { AudioManager.MODE_NORMAL }
        val hasPhonePerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (hasPhonePerm) {
            try {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                if (tm != null) {
                    @Suppress("DEPRECATION")
                    val state = tm.callState
                    val isCellular = classifyCellularCallState(
                        telephonyState = state,
                        audioMode = mode,
                        sawCellularRinging = sawCellularRinging,
                        hasActiveSelfManagedVoip = hasActiveSelfManagedVoipConnection()
                    )
                    return true to isCellular
                }
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
        if (mode == AudioManager.MODE_IN_CALL) {
            return true to true
        }
        return false to false
    }

    fun getAudioModeForLog(): Int =
        try { audioManager.mode } catch (_: Exception) { -99 }

    fun getTelephonyCallStateForLog(): Int {
        val hasPhonePerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhonePerm) return -1
        return try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                ?: return -1
            @Suppress("DEPRECATION")
            tm.callState
        } catch (_: Throwable) {
            -1
        }
    }

    fun msSinceAudioConfigured(): Long {
        val configuredAt = callConfiguredAtMs
        return if (configuredAt > 0L) System.currentTimeMillis() - configuredAt else -1L
    }

    fun isCellularCallActiveNow(): Boolean =
        isCellularCallActiveFromTelephony || queryCellularCallState().second

    private fun cancelPendingCellularIdleRetry() {
        pendingCellularIdleRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCellularIdleRetryRunnable = null
    }

    private fun cancelPendingOffhookVerify() {
        pendingOffhookVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingOffhookVerifyRunnable = null
    }

    private fun triggerCellularInterruptionFromModeInCall() {
        if (!isAudioConfigured) return
        cancelPendingCellularIdleRetry()
        cancelPendingOffhookVerify()
        isCellularCallActiveFromTelephony = true
        when (val p = phase) {
            is AudioRoutePhase.Active -> {
                phase = AudioRoutePhase.InterruptedByCellular(p)
                onCellularInterruption(true)
            }
            is AudioRoutePhase.InterruptedByCellular -> {
                onCellularInterruption(true)
            }
            is AudioRoutePhase.Unconfigured -> Unit
        }
    }

    private fun handleTelephonyCallStateChanged(state: Int) {
        if (state == TelephonyManager.CALL_STATE_RINGING) {
            sawCellularRinging = true
        } else if (state == TelephonyManager.CALL_STATE_IDLE) {
            sawCellularRinging = false
            cancelPendingOffhookVerify()
        }
        val audioMode = try { audioManager.mode } catch (_: Exception) { -99 }
        val hasActiveVoipConn = hasActiveSelfManagedVoipConnection()
        val isCellularActive = classifyCellularCallState(
            telephonyState = state,
            audioMode = audioMode,
            sawCellularRinging = sawCellularRinging,
            hasActiveSelfManagedVoip = hasActiveVoipConn
        )
        if (state == TelephonyManager.CALL_STATE_OFFHOOK && !isCellularActive) {
            isCellularCallActiveFromTelephony = false
            if (!isAudioConfigured) return
            Log.i(
                TAG,
                "🛡️ Suppressing self-managed VoIP CALL_STATE_OFFHOOK (audioMode=$audioMode, sawRinging=$sawCellularRinging, hasActiveVoipConn=$hasActiveVoipConn)"
            )
            com.example.util.logging.LksLogger.event(
                "AUDIO_HOLD",
                "SUPPRESSED_SELF_VOIP_OFFHOOK",
                mapOf(
                    "state" to state,
                    "audioMode" to audioMode,
                    "sawRinging" to sawCellularRinging,
                    "hasActiveVoipConn" to hasActiveVoipConn,
                    "phase" to (phase::class.simpleName ?: "Unknown")
                )
            )
            // Re-verify shortly in case a real outgoing SIM call briefly emitted OFFHOOK before entering MODE_IN_CALL.
            cancelPendingOffhookVerify()
            val verify = object : Runnable {
                override fun run() {
                    if (pendingOffhookVerifyRunnable === this) {
                        pendingOffhookVerifyRunnable = null
                    }
                    if (!isAudioConfigured) return
                    val recheckMode = try { audioManager.mode } catch (_: Exception) { AudioManager.MODE_NORMAL }
                    if (recheckMode == AudioManager.MODE_IN_CALL || sawCellularRinging) {
                        Log.i(TAG, "Deferred OFFHOOK verification confirmed real cellular call (mode=$recheckMode, sawRinging=$sawCellularRinging)")
                        triggerCellularInterruptionFromModeInCall()
                    }
                }
            }
            pendingOffhookVerifyRunnable = verify
            mainHandler.postDelayed(verify, 350L)
            return
        }

        isCellularCallActiveFromTelephony = isCellularActive
        if (!isAudioConfigured) return
        Log.i(TAG, "Telephony call state changed: state=$state (cellularActive=$isCellularActive, phase=${phase::class.simpleName})")
        com.example.util.logging.LksLogger.event(
            "AUDIO_HOLD",
            "CELLULAR_TELEPHONY_STATE",
            mapOf(
                "state" to state,
                "cellularActive" to isCellularActive,
                "phase" to (phase::class.simpleName ?: "Unknown"),
                "audioMode" to audioMode,
                "sawRinging" to sawCellularRinging,
                "hasActiveVoipConn" to hasActiveVoipConn
            )
        )
        if (isCellularActive) {
            cancelPendingCellularIdleRetry()
            cancelPendingOffhookVerify()
            when (val p = phase) {
                is AudioRoutePhase.Active -> {
                    phase = AudioRoutePhase.InterruptedByCellular(p)
                    onCellularInterruption(true)
                }
                is AudioRoutePhase.InterruptedByCellular -> {
                    // Second/back-to-back SIM call arrived while already on cellular hold — ensure VoIP stays held
                    onCellularInterruption(true)
                }
                is AudioRoutePhase.Unconfigured -> Unit
            }
        } else {
            val interrupted = phase as? AudioRoutePhase.InterruptedByCellular
            if (interrupted != null) {
                cancelPendingCellularIdleRetry()
                // Only resume once audio mode is no longer stuck in a GSM call
                val mode = try { audioManager.mode } catch (_: Exception) { AudioManager.MODE_NORMAL }
                if (mode != AudioManager.MODE_IN_CALL) {
                    Log.i(TAG, "GSM call returned to IDLE — restoring VoIP audio mode, focus, and route")
                    phase = interrupted.resumeState
                    onCellularInterruption(false)
                } else {
                    val retry = object : Runnable {
                        override fun run() {
                            if (pendingCellularIdleRetryRunnable === this) {
                                pendingCellularIdleRetryRunnable = null
                            }
                            if (isAudioConfigured &&
                                !isCellularCallActiveFromTelephony &&
                                !queryCellularCallState().second &&
                                phase is AudioRoutePhase.InterruptedByCellular
                            ) {
                                val retryInterrupted = phase as? AudioRoutePhase.InterruptedByCellular ?: return
                                phase = retryInterrupted.resumeState
                                onCellularInterruption(false)
                            }
                        }
                    }
                    pendingCellularIdleRetryRunnable = retry
                    mainHandler.postDelayed(retry, 400L)
                }
            }
        }
    }

    private fun registerTelephonyListener() {
        val hasPhonePerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhonePerm) return
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (telephonyCallback == null) {
                    val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                        override fun onCallStateChanged(state: Int) {
                            mainHandler.post { handleTelephonyCallStateChanged(state) }
                        }
                    }
                    tm.registerTelephonyCallback(context.mainExecutor, cb)
                    telephonyCallback = cb
                }
            } else {
                if (legacyPhoneStateListener == null) {
                    @Suppress("DEPRECATION")
                    val listener = object : PhoneStateListener() {
                        @Deprecated("Deprecated in Java")
                        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                            mainHandler.post { handleTelephonyCallStateChanged(state) }
                        }
                    }
                    @Suppress("DEPRECATION")
                    tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                    legacyPhoneStateListener = listener
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && audioModeChangedListener == null) {
                val modeListener = AudioManager.OnModeChangedListener { mode ->
                    if (mode == AudioManager.MODE_IN_CALL) {
                        mainHandler.post {
                            if (isAudioConfigured) {
                                Log.i(TAG, "AudioManager entered MODE_IN_CALL — interrupting VoIP call for cellular hold")
                                triggerCellularInterruptionFromModeInCall()
                            }
                        }
                    }
                }
                audioManager.addOnModeChangedListener(context.mainExecutor, modeListener)
                audioModeChangedListener = modeListener
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Non-fatal telephony call state listener registration error: ${t.message}")
        }
    }

    private fun unregisterTelephonyListener() {
        cancelPendingCellularIdleRetry()
        cancelPendingOffhookVerify()
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                telephonyCallback?.let { tm?.unregisterTelephonyCallback(it) }
                telephonyCallback = null
                audioModeChangedListener?.let { audioManager.removeOnModeChangedListener(it) }
                audioModeChangedListener = null
            } else {
                @Suppress("DEPRECATION")
                legacyPhoneStateListener?.let { tm?.listen(it, PhoneStateListener.LISTEN_NONE) }
                legacyPhoneStateListener = null
            }
        } catch (_: Throwable) {}
        isCellularCallActiveFromTelephony = false
        sawCellularRinging = false
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        Log.d(TAG, "AudioFocus changed: $focusChange")
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Background media playback (e.g. YouTube, Spotify, navigation, games).
                // VoIP call retains top priority: do NOT place VoIP call on hold!
                Log.d(TAG, "AudioFocus transient can duck received ── maintaining active VoIP call (media ducked)")
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS -> {
                val (telephonyCheckAvailable, isCellularActiveRaw) = queryCellularCallState()
                val isCellularActive = isCellularActiveRaw || isCellularCallActiveFromTelephony
                val currentPhase = phase
                if (currentPhase is AudioRoutePhase.InterruptedByCellular) {
                    if (isCellularActive) {
                        Log.d(TAG, "Additional cellular call / focus loss ($focusChange) while already interrupted — keeping VoIP on hold")
                        onCellularInterruption(true)
                    }
                    return@OnAudioFocusChangeListener
                }
                val active = currentPhase as? AudioRoutePhase.Active ?: return@OnAudioFocusChangeListener
                if (com.example.util.LksIncomingRingtonePlayer.isRinging) {
                    Log.d(TAG, "Suppressing audio focus hold while local incoming ringtone is still stopping")
                    return@OnAudioFocusChangeListener
                }
                val timeSinceFocusGrant = System.currentTimeMillis() - active.focusGrantedAtMs
                val shouldHold = IceTurnConfigManager.shouldTriggerAudioFocusHold(
                    focusChange = focusChange,
                    msSinceFocusGrant = timeSinceFocusGrant,
                    isCellularCallActive = isCellularActive,
                    telephonyCheckAvailable = telephonyCheckAvailable
                )
                if (!shouldHold) {
                    Log.d(
                        TAG,
                        "Suppressing false auto-hold (focus=$focusChange, msSinceGrant=$timeSinceFocusGrant, telephonyAvail=$telephonyCheckAvailable, cellularActive=$isCellularActive)"
                    )
                    com.example.util.logging.LksLogger.event(
                        "AUDIO_HOLD",
                        "AUDIO_FOCUS_EVENT",
                        mapOf(
                            "focus" to focusChange,
                            "decision" to "SUPPRESSED",
                            "cellularActive" to isCellularActive,
                            "msSinceGrant" to timeSinceFocusGrant,
                            "audioMode" to getAudioModeForLog(),
                            "tmState" to getTelephonyCallStateForLog()
                        )
                    )
                    return@OnAudioFocusChangeListener
                }
                Log.i(TAG, "Cellular call interruption detected (focus=$focusChange) ── placing VoIP call on hold")
                com.example.util.logging.LksLogger.event(
                    "AUDIO_HOLD",
                    "AUDIO_FOCUS_EVENT",
                    mapOf(
                        "focus" to focusChange,
                        "decision" to "HOLD",
                        "cellularActive" to isCellularActive,
                        "msSinceGrant" to timeSinceFocusGrant
                    )
                )
                phase = AudioRoutePhase.InterruptedByCellular(active)
                onCellularInterruption(true)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                val interrupted = phase as? AudioRoutePhase.InterruptedByCellular
                if (interrupted != null) {
                    val (_, isCellularStillActive) = queryCellularCallState()
                    if (isCellularCallActiveFromTelephony || isCellularStillActive) {
                        Log.d(TAG, "Ignoring premature AUDIOFOCUS_GAIN while GSM call is still active")
                        com.example.util.logging.LksLogger.event(
                            "AUDIO_HOLD",
                            "AUDIO_FOCUS_EVENT",
                            mapOf("focus" to focusChange, "decision" to "IGNORED_CELLULAR_STILL_ACTIVE")
                        )
                        return@OnAudioFocusChangeListener
                    }
                    Log.i(TAG, "Regained audio focus after cellular call ── resuming VoIP call")
                    com.example.util.logging.LksLogger.event(
                        "AUDIO_HOLD",
                        "AUDIO_FOCUS_EVENT",
                        mapOf("focus" to focusChange, "decision" to "RESUME")
                    )
                    phase = interrupted.resumeState
                    onCellularInterruption(false)
                }
            }
        }
    }

    fun configureAudio(callType: CallType) {
        val prevActive = activePhaseOrNull()
        val isDowngradingFromVideo = callType == CallType.AUDIO && prevActive?.callType == CallType.VIDEO
        val rawPreferred = (phase as? AudioRoutePhase.Unconfigured)?.preferredDevice ?: currentSelectedDevice
        val preferred = if (isDowngradingFromVideo && rawPreferred == AudioDeviceType.SPEAKERPHONE) {
            AudioDeviceType.EARPIECE
        } else {
            rawPreferred
        }
        val isSpeaker = callType == CallType.VIDEO || (!isDowngradingFromVideo && preferred == AudioDeviceType.SPEAKERPHONE)
        val initialNonBt = if (isSpeaker) AudioDeviceType.SPEAKERPHONE else AudioDeviceType.EARPIECE
        callConfiguredAtMs = System.currentTimeMillis()
        phase = AudioRoutePhase.Active(
            selectedDevice = if (isSpeaker) AudioDeviceType.SPEAKERPHONE else preferred,
            lastNonBtDevice = initialNonBt,
            explicitOverride = if (!isDowngradingFromVideo && preferred == AudioDeviceType.SPEAKERPHONE) AudioDeviceType.SPEAKERPHONE else null,
            callType = callType
        )
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (!isSpeaker) {
            // Immediately clear any residual loudspeaker state left over from incoming ringtone playback
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    if (audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                        audioManager.clearCommunicationDevice()
                    }
                } catch (_: Exception) {}
            }
            try {
                @Suppress("DEPRECATION")
                if (audioManager.isSpeakerphoneOn) {
                    audioManager.isSpeakerphoneOn = false
                }
            } catch (_: Exception) {}
        }

        // Activate Samsung One UI Voice Focus hardware noise suppression pipeline
        com.example.util.SamsungVoiceFocusManager.start(isSpeaker = isSpeaker, context = context)

        registerAudioDeviceListeners()
        registerTelephonyListener()

        requestVoipAudioFocus(forceRefresh = true)

        // Ensure voice call volume is clear and un-ducked
        try {
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            if (curVol < (maxVol * 0.7f).toInt()) {
                audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (maxVol * 0.85f).toInt(), 0)
            }
        } catch (_: Exception) {}

        refreshAvailableAudioDevices(defaultCallType = callType, forceApply = true)
    }

    private fun registerAudioDeviceListeners() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioDeviceCallback == null) {
            try {
                audioDeviceCallback = object : AudioDeviceCallback() {
                    override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                        Log.d(TAG, "Audio devices added, refreshing device list")
                        triggerHardwareDeviceRefresh()
                    }

                    override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                        Log.d(TAG, "Audio devices removed, refreshing device list")
                        triggerHardwareDeviceRefresh()
                    }
                }
                audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to register audio device callback: ${e.message}")
            }
        }

        if (headsetReceiver == null) {
            try {
                headsetReceiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        when (intent?.action) {
                            Intent.ACTION_HEADSET_PLUG,
                            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
                            BluetoothDevice.ACTION_ACL_CONNECTED,
                            BluetoothDevice.ACTION_ACL_DISCONNECTED,
                            BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED,
                            BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED,
                            AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                                Log.d(TAG, "Audio hardware broadcast received: ${intent.action}")
                                triggerHardwareDeviceRefresh()
                            }
                        }
                    }
                }
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_HEADSET_PLUG)
                    addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                    addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                    addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                    addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
                    addAction(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED)
                    addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(headsetReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    context.registerReceiver(headsetReceiver, filter)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to register headset receiver: ${e.message}")
            }
        }
    }

    private fun unregisterAudioDeviceListeners() {
        unregisterTelephonyListener()
        mainHandler.removeCallbacks(delayedRefreshRunnable400)
        mainHandler.removeCallbacks(delayedRefreshRunnable1000)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioDeviceCallback != null) {
            try {
                audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
            } catch (_: Exception) {}
            audioDeviceCallback = null
        }
        if (headsetReceiver != null) {
            try {
                context.unregisterReceiver(headsetReceiver)
            } catch (_: Exception) {}
            headsetReceiver = null
        }
    }

    @Synchronized
    fun refreshAvailableAudioDevices(defaultCallType: CallType? = null, forceApply: Boolean = false) {
        val deviceList = mutableListOf<AudioDeviceOption>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commDevices = audioManager.availableCommunicationDevices
            var hasEarpiece = false
            var hasSpeaker = false

            for (dev in commDevices) {
                when (dev.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_HEARING_AID -> {
                        val rawName = dev.productName?.toString()?.ifBlank { "Bluetooth" } ?: "Bluetooth"
                        val name = if (rawName.startsWith("Bluetooth", ignoreCase = true)) rawName else "Bluetooth ($rawName)"
                        deviceList.add(
                            AudioDeviceOption(
                                id = "bt_${dev.id}",
                                name = name,
                                type = AudioDeviceType.BLUETOOTH,
                                rawDevice = dev
                            )
                        )
                    }
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_USB_DEVICE -> {
                        val name = dev.productName?.toString()?.ifBlank { "Wired Headset" } ?: "Wired Headset"
                        deviceList.add(
                            AudioDeviceOption(
                                id = "wired_${dev.id}",
                                name = name,
                                type = AudioDeviceType.WIRED_HEADSET,
                                rawDevice = dev
                            )
                        )
                    }
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> {
                        hasSpeaker = true
                        deviceList.add(
                            AudioDeviceOption(
                                id = "speaker_${dev.id}",
                                name = "Speaker",
                                type = AudioDeviceType.SPEAKERPHONE,
                                rawDevice = dev
                            )
                        )
                    }
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> {
                        hasEarpiece = true
                        deviceList.add(
                            AudioDeviceOption(
                                id = "earpiece_${dev.id}",
                                name = "Phone Earpiece",
                                type = AudioDeviceType.EARPIECE,
                                rawDevice = dev
                            )
                        )
                    }
                }
            }

            val hasBtInComm = deviceList.any { it.type == AudioDeviceType.BLUETOOTH }
            if (!hasBtInComm) {
                try {
                    val allDevices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    val btOutput = allDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_HEARING_AID
                    }
                    if (btOutput != null) {
                        val rawName = btOutput.productName?.toString()?.ifBlank { "Bluetooth" } ?: "Bluetooth"
                        val name = if (rawName.startsWith("Bluetooth", ignoreCase = true)) rawName else "Bluetooth ($rawName)"
                        val isAllowedComm = audioManager.availableCommunicationDevices.any { it.id == btOutput.id }
                        deviceList.add(
                            AudioDeviceOption(
                                id = "bt_${btOutput.id}",
                                name = name,
                                type = AudioDeviceType.BLUETOOTH,
                                rawDevice = if (isAllowedComm) btOutput else null
                            )
                        )
                    }
                } catch (_: Exception) {}
            }

            if (deviceList.none { it.type == AudioDeviceType.BLUETOOTH }) {
                try {
                    @Suppress("DEPRECATION")
                    val btAdapter = BluetoothAdapter.getDefaultAdapter()
                    if (btAdapter != null && btAdapter.isEnabled) {
                        val headsetState = btAdapter.getProfileConnectionState(BluetoothProfile.HEADSET)
                        val a2dpState = btAdapter.getProfileConnectionState(BluetoothProfile.A2DP)
                        if (headsetState == BluetoothProfile.STATE_CONNECTED || a2dpState == BluetoothProfile.STATE_CONNECTED) {
                            var btName = "Bluetooth Headset"
                            try {
                                val bonded = btAdapter.bondedDevices
                                val firstBt = bonded?.firstOrNull()
                                if (firstBt != null && !firstBt.name.isNullOrBlank()) {
                                    btName = "Bluetooth (${firstBt.name})"
                                }
                            } catch (_: Exception) {}
                            deviceList.add(
                                AudioDeviceOption(
                                    id = "bt_connected_fallback",
                                    name = btName,
                                    type = AudioDeviceType.BLUETOOTH
                                )
                            )
                        }
                    }
                } catch (_: Exception) {}
            }

            if (!hasSpeaker) {
                deviceList.add(
                    AudioDeviceOption(
                        id = "speaker_default",
                        name = "Speaker",
                        type = AudioDeviceType.SPEAKERPHONE
                    )
                )
            }
            if (!hasEarpiece) {
                deviceList.add(
                    AudioDeviceOption(
                        id = "earpiece_default",
                        name = "Phone Earpiece",
                        type = AudioDeviceType.EARPIECE
                    )
                )
            }
        } else {
            // Legacy Android (< API 31)
            var isBtConnected = false
            try {
                @Suppress("DEPRECATION")
                val btAdapter = BluetoothAdapter.getDefaultAdapter()
                if (btAdapter != null && btAdapter.isEnabled) {
                    val headsetState = btAdapter.getProfileConnectionState(BluetoothProfile.HEADSET)
                    val a2dpState = btAdapter.getProfileConnectionState(BluetoothProfile.A2DP)
                    if (headsetState == BluetoothProfile.STATE_CONNECTED ||
                        a2dpState == BluetoothProfile.STATE_CONNECTED) {
                        isBtConnected = true
                    }
                }
            } catch (_: Exception) {}

            if (isBtConnected) {
                deviceList.add(
                    AudioDeviceOption(
                        id = "bt_legacy",
                        name = "Bluetooth Headset",
                        type = AudioDeviceType.BLUETOOTH
                    )
                )
            }

            @Suppress("DEPRECATION")
            if (audioManager.isWiredHeadsetOn) {
                deviceList.add(
                    AudioDeviceOption(
                        id = "wired_legacy",
                        name = "Wired Headset",
                        type = AudioDeviceType.WIRED_HEADSET
                    )
                )
            }

            deviceList.add(
                AudioDeviceOption(
                    id = "speaker_legacy",
                    name = "Speaker",
                    type = AudioDeviceType.SPEAKERPHONE
                )
            )
            deviceList.add(
                AudioDeviceOption(
                    id = "earpiece_legacy",
                    name = "Phone Earpiece",
                    type = AudioDeviceType.EARPIECE
                )
            )
        }

        val activeSnapshot = activePhaseOrNull()
        val currentSelected = currentSelectedDevice
        val hadBluetoothBefore = (activeSnapshot?.availableDevices ?: emptyList()).any { it.type == AudioDeviceType.BLUETOOTH }
        val hasBluetoothNow = deviceList.any { it.type == AudioDeviceType.BLUETOOTH }
        val btOption = deviceList.firstOrNull { it.type == AudioDeviceType.BLUETOOTH }
        val wiredOption = deviceList.firstOrNull { it.type == AudioDeviceType.WIRED_HEADSET }
        val speakerOption = deviceList.firstOrNull { it.type == AudioDeviceType.SPEAKERPHONE }
        val earpieceOption = deviceList.firstOrNull { it.type == AudioDeviceType.EARPIECE }
        val explicitSelected = activeSnapshot?.explicitOverride
        val lastNonBt = activeSnapshot?.lastNonBtDevice ?: AudioDeviceType.EARPIECE
        val targetDevice: AudioDeviceOption

        if (defaultCallType == null && explicitSelected != null) {
            val target = deviceList.firstOrNull { it.type == explicitSelected }
                ?: (if (explicitSelected == AudioDeviceType.SPEAKERPHONE) speakerOption ?: earpieceOption else earpieceOption ?: speakerOption)
                ?: deviceList.first()
            val updatedList = deviceList.map {
                it.copy(isSelected = it.id == target.id || it.type == target.type)
            }
            val routeChanged = currentSelectedDevice != target.type
            updateActivePhase {
                it.copy(
                    availableDevices = updatedList,
                    selectedDevice = target.type
                )
            }
            onRouteChanged(target, updatedList, target.type == AudioDeviceType.SPEAKERPHONE)
            // Only re-assert audio routing if the target device type actually changed or initial config forced apply
            if (routeChanged || forceApply) {
                selectAudioDevice(target, updateDeviceList = false, forceApply = forceApply)
            }
            return
        }

        if (defaultCallType != null) {
            targetDevice = when {
                btOption != null -> btOption
                wiredOption != null -> wiredOption
                defaultCallType == CallType.VIDEO -> speakerOption ?: earpieceOption ?: deviceList.first()
                explicitSelected == AudioDeviceType.SPEAKERPHONE || currentSelected == AudioDeviceType.SPEAKERPHONE -> speakerOption ?: earpieceOption ?: deviceList.first()
                else -> earpieceOption ?: speakerOption ?: deviceList.first()
            }
            val routeChanged = currentSelectedDevice != targetDevice.type
            if (routeChanged || forceApply) {
                selectAudioDevice(targetDevice, updateDeviceList = false, forceApply = forceApply)
            }
        } else {
            targetDevice = when {
                !hadBluetoothBefore && hasBluetoothNow && btOption != null -> {
                    if (currentSelected != AudioDeviceType.BLUETOOTH) {
                        updateActivePhase { it.copy(lastNonBtDevice = currentSelected) }
                    }
                    Log.i(TAG, "🎧 Bluetooth connected during call -> Auto-switching to Bluetooth")
                    btOption
                }
                hadBluetoothBefore && !hasBluetoothNow && currentSelected == AudioDeviceType.BLUETOOTH -> {
                    Log.i(TAG, "🎧 Bluetooth disconnected during call -> Reverting to: $lastNonBt")
                    when (lastNonBt) {
                        AudioDeviceType.SPEAKERPHONE -> speakerOption ?: earpieceOption ?: deviceList.first()
                        AudioDeviceType.WIRED_HEADSET -> wiredOption ?: earpieceOption ?: deviceList.first()
                        else -> earpieceOption ?: speakerOption ?: deviceList.first()
                    }
                }
                else -> {
                    val matchedCurrent = deviceList.firstOrNull { it.type == currentSelected }
                    matchedCurrent ?: (if (currentSelected == AudioDeviceType.SPEAKERPHONE) speakerOption ?: earpieceOption else earpieceOption ?: speakerOption)
                        ?: deviceList.first()
                }
            }
            val routeChanged = currentSelectedDevice != targetDevice.type
            if (routeChanged || forceApply) {
                selectAudioDevice(targetDevice, updateDeviceList = false, forceApply = forceApply)
            }
        }

        val updatedList = deviceList.map {
            it.copy(isSelected = it.id == targetDevice.id || it.type == targetDevice.type)
        }
        updateActivePhase {
            it.copy(
                availableDevices = updatedList,
                selectedDevice = targetDevice.type
            )
        }
        onRouteChanged(targetDevice, updatedList, targetDevice.type == AudioDeviceType.SPEAKERPHONE)
    }

    private fun applyLocalSpeakerRoute(rawDevice: AudioDeviceInfo? = null, scheduleRetries: Boolean = true) {
        @Suppress("DEPRECATION")
        try {
            if (audioManager.isBluetoothScoOn) {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
        } catch (_: Exception) {}

        cancelPendingSpeakerRetries()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val speaker = rawDevice
                ?: try {
                    audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                } catch (_: Throwable) { null }
            var setSuccess = false
            if (speaker != null) {
                // Set communication device BEFORE isSpeakerphoneOn so legacy flag cannot short-circuit API 31+ routing
                setSuccess = try {
                    audioManager.setCommunicationDevice(speaker)
                } catch (t: Throwable) {
                    Log.w(TAG, "Non-fatal setCommunicationDevice(SPEAKER) error: ${t.message}")
                    false
                }
                Log.d(TAG, "setCommunicationDevice(SPEAKER): $setSuccess")
            }
            @Suppress("DEPRECATION")
            try {
                if (!audioManager.isSpeakerphoneOn) {
                    audioManager.isSpeakerphoneOn = true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Non-fatal isSpeakerphoneOn=true error: ${t.message}")
            }

            if (scheduleRetries && speaker != null) {
                val retryDelays = if (!setSuccess) listOf(120L, 350L, 750L) else listOf(180L, 500L)
                for (delayMs in retryDelays) {
                    val retryRunnable = object : Runnable {
                        override fun run() {
                            pendingSpeakerRetries.remove(this)
                            if (!isAudioConfigured || currentSelectedDevice != AudioDeviceType.SPEAKERPHONE) return
                            try {
                                val retrySpeaker = audioManager.availableCommunicationDevices.firstOrNull {
                                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                                }
                                if (retrySpeaker != null && audioManager.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                                    val r = audioManager.setCommunicationDevice(retrySpeaker)
                                    Log.d(TAG, "Speaker retry (${delayMs}ms) setCommunicationDevice(SPEAKER): $r")
                                }
                                @Suppress("DEPRECATION")
                                if (!audioManager.isSpeakerphoneOn) {
                                    audioManager.isSpeakerphoneOn = true
                                }
                            } catch (t: Throwable) {
                                Log.w(TAG, "Non-fatal speaker retry (${delayMs}ms) error: ${t.message}")
                            }
                        }
                    }
                    pendingSpeakerRetries.add(retryRunnable)
                    mainHandler.postDelayed(retryRunnable, delayMs)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            try {
                audioManager.isSpeakerphoneOn = true
            } catch (t: Throwable) {
                Log.w(TAG, "Non-fatal isSpeakerphoneOn=true error: ${t.message}")
            }
        }
        com.example.util.SamsungVoiceFocusManager.updateRoute(isSpeaker = true, context = context)
    }

    private fun isBluetoothHardwareConnected(): Boolean {
        val activeBtListed = activePhaseOrNull()?.availableDevices?.any { it.type == AudioDeviceType.BLUETOOTH } == true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return try {
                audioManager.availableCommunicationDevices.any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_HEARING_AID ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                }
            } catch (_: Throwable) {
                activeBtListed
            }
        }
        return try {
            val adapter = BluetoothAdapter.getDefaultAdapter()
            val profileConnected = adapter != null &&
                adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
            profileConnected || activeBtListed
        } catch (_: Throwable) {
            activeBtListed
        }
    }

    fun selectAudioDevice(
        device: AudioDeviceOption,
        updateDeviceList: Boolean = true,
        forceApply: Boolean = false,
        isUserSelection: Boolean = updateDeviceList
    ) {
        val currentPhase = phase
        if (currentPhase is AudioRoutePhase.Unconfigured) {
            Log.d(TAG, "🛡️ selectAudioDevice: Audio not yet configured (call not active). Storing preferred device ${device.type} without modifying hardware audioManager.")
            phase = AudioRoutePhase.Unconfigured(preferredDevice = device.type)
            return
        }

        val now = System.currentTimeMillis()
        updateActivePhase { active ->
            active.copy(
                explicitOverride = if (isUserSelection) device.type else active.explicitOverride,
                explicitOverrideAtMs = if (isUserSelection) now else active.explicitOverrideAtMs,
                lastNonBtDevice = if (device.type != AudioDeviceType.BLUETOOTH) device.type else active.lastNonBtDevice
            )
        }

        Log.i(TAG, "🔊 Switching audio route to: ${device.type} (${device.name})")
        com.example.util.logging.LksLogger.breadcrumb("AUDIO_ROUTE", "Switching route to: ${device.type} (${device.name})")

        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            // Guarantee audio focus without leaking prior AudioFocusRequest
            requestVoipAudioFocus(forceRefresh = false)

            // Sync with Telecom Connection; only cache lastTelecomRoute when dispatched on active connection
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    val telecomRoute = when (device.type) {
                        AudioDeviceType.SPEAKERPHONE -> android.telecom.CallAudioState.ROUTE_SPEAKER
                        AudioDeviceType.BLUETOOTH -> android.telecom.CallAudioState.ROUTE_BLUETOOTH
                        AudioDeviceType.EARPIECE -> android.telecom.CallAudioState.ROUTE_EARPIECE
                        AudioDeviceType.WIRED_HEADSET -> android.telecom.CallAudioState.ROUTE_WIRED_HEADSET
                    }
                    val lastRoute = activePhaseOrNull()?.lastTelecomRoute
                    if (lastRoute != telecomRoute) {
                        val dispatched = com.example.services.LksConnectionService.setAudioRoute(telecomRoute)
                        if (dispatched) {
                            updateActivePhase { it.copy(lastTelecomRoute = telecomRoute) }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to set Telecom audio route: ${e.message}")
                }
            }

            if (device.type != AudioDeviceType.SPEAKERPHONE) {
                cancelPendingSpeakerRetries()
            }
            if (device.type != AudioDeviceType.BLUETOOTH) {
                cancelPendingBtRetries()
            }

            when (device.type) {
                AudioDeviceType.SPEAKERPHONE -> {
                    applyLocalSpeakerRoute(rawDevice = device.rawDevice as? AudioDeviceInfo, scheduleRetries = true)
                }
                AudioDeviceType.EARPIECE -> {
                    @Suppress("DEPRECATION")
                    if (audioManager.isSpeakerphoneOn) {
                        audioManager.isSpeakerphoneOn = false
                    }
                    @Suppress("DEPRECATION")
                    try {
                        if (audioManager.isBluetoothScoOn) {
                            audioManager.isBluetoothScoOn = false
                            audioManager.stopBluetoothSco()
                        }
                    } catch (_: Exception) {}

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val earpiece = (device.rawDevice as? AudioDeviceInfo)
                            ?: audioManager.availableCommunicationDevices.firstOrNull {
                                it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                            }
                        if (earpiece != null) {
                            if (forceApply || audioManager.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                                val res = audioManager.setCommunicationDevice(earpiece)
                                Log.d(TAG, "setCommunicationDevice(EARPIECE): $res")
                                if (!res) {
                                    audioManager.clearCommunicationDevice()
                                    audioManager.setCommunicationDevice(earpiece)
                                }
                            } else {
                                Log.d(TAG, "setCommunicationDevice(EARPIECE): already active on hardware, skipping redundant binder call")
                            }
                        } else {
                            audioManager.clearCommunicationDevice()
                        }
                    }
                    com.example.util.SamsungVoiceFocusManager.updateRoute(isSpeaker = false, context = context)
                }
                AudioDeviceType.BLUETOOTH -> {
                    @Suppress("DEPRECATION")
                    if (audioManager.isSpeakerphoneOn) {
                        audioManager.isSpeakerphoneOn = false
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val validCommBt = (device.rawDevice as? AudioDeviceInfo)?.takeIf { dev ->
                            audioManager.availableCommunicationDevices.any { it.id == dev.id }
                        } ?: audioManager.availableCommunicationDevices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                        } ?: audioManager.availableCommunicationDevices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_HEARING_AID
                        } ?: audioManager.availableCommunicationDevices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        }

                        var btSetSuccess = false
                        if (validCommBt != null) {
                            if (audioManager.communicationDevice?.id != validCommBt.id) {
                                val res = audioManager.setCommunicationDevice(validCommBt)
                                btSetSuccess = res
                                Log.d(TAG, "setCommunicationDevice(BLUETOOTH - ${validCommBt.productName}): $res")
                                if (!res) {
                                    @Suppress("DEPRECATION")
                                    try {
                                        audioManager.startBluetoothSco()
                                        audioManager.isBluetoothScoOn = true
                                    } catch (_: Exception) {}
                                }
                            } else {
                                btSetSuccess = true
                                Log.d(TAG, "setCommunicationDevice(BLUETOOTH): already active on hardware, skipping redundant binder call")
                            }
                        } else {
                            @Suppress("DEPRECATION")
                            try {
                                if (!audioManager.isBluetoothScoOn) {
                                    audioManager.startBluetoothSco()
                                    audioManager.isBluetoothScoOn = true
                                }
                            } catch (_: Exception) {}
                        }

                        // Deduplicated Bluetooth retry: only schedule retries if initial setCommunicationDevice failed
                        cancelPendingBtRetries()
                        if (!btSetSuccess && validCommBt != null) {
                            val r250 = object : Runnable {
                                override fun run() {
                                    pendingBtRetries.remove(this)
                                    if (currentSelectedDevice == AudioDeviceType.BLUETOOTH) {
                                        try {
                                            val retryBt = audioManager.availableCommunicationDevices.firstOrNull {
                                                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                                                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                                it.type == AudioDeviceInfo.TYPE_HEARING_AID
                                            }
                                            if (retryBt != null && audioManager.communicationDevice?.id != retryBt.id) {
                                                val r = audioManager.setCommunicationDevice(retryBt)
                                                Log.d(TAG, "Delayed retry 250ms setCommunicationDevice: $r (${retryBt.productName})")
                                            }
                                        } catch (t: Throwable) {
                                            Log.w(TAG, "Non-fatal BT 250ms retry error: ${t.message}")
                                        }
                                    }
                                }
                            }
                            val r700 = object : Runnable {
                                override fun run() {
                                    pendingBtRetries.remove(this)
                                    if (currentSelectedDevice == AudioDeviceType.BLUETOOTH) {
                                        try {
                                            val retryBt = audioManager.availableCommunicationDevices.firstOrNull {
                                                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                                                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                                                it.type == AudioDeviceInfo.TYPE_HEARING_AID
                                            }
                                            if (retryBt != null && audioManager.communicationDevice?.id != retryBt.id) {
                                                val r = audioManager.setCommunicationDevice(retryBt)
                                                Log.d(TAG, "Delayed retry 700ms setCommunicationDevice: $r (${retryBt.productName})")
                                            }
                                        } catch (t: Throwable) {
                                            Log.w(TAG, "Non-fatal BT 700ms retry error: ${t.message}")
                                        }
                                    }
                                }
                            }
                            pendingBtRetries.add(r250)
                            pendingBtRetries.add(r700)
                            mainHandler.postDelayed(r250, 250L)
                            mainHandler.postDelayed(r700, 700L)
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        try {
                            if (!audioManager.isBluetoothScoOn) {
                                audioManager.startBluetoothSco()
                                audioManager.isBluetoothScoOn = true
                            }
                        } catch (_: Exception) {}
                    }
                }
                AudioDeviceType.WIRED_HEADSET -> {
                    @Suppress("DEPRECATION")
                    if (audioManager.isSpeakerphoneOn) {
                        audioManager.isSpeakerphoneOn = false
                    }
                    @Suppress("DEPRECATION")
                    try {
                        if (audioManager.isBluetoothScoOn) {
                            audioManager.stopBluetoothSco()
                            audioManager.isBluetoothScoOn = false
                        }
                    } catch (_: Exception) {}

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val wired = if (device.rawDevice is AudioDeviceInfo) {
                            device.rawDevice as AudioDeviceInfo
                        } else {
                            audioManager.availableCommunicationDevices.firstOrNull {
                                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                                it.type == AudioDeviceInfo.TYPE_USB_DEVICE
                            }
                        }
                        if (wired != null) {
                            if (audioManager.communicationDevice?.id != wired.id) {
                                val res = audioManager.setCommunicationDevice(wired)
                                Log.d(TAG, "setCommunicationDevice(WIRED - ${wired.productName}): $res")
                                if (!res) {
                                    audioManager.clearCommunicationDevice()
                                    audioManager.setCommunicationDevice(wired)
                                }
                            }
                        } else {
                            audioManager.clearCommunicationDevice()
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error setting audio device: ${device.name}", e)
        }

        if (updateDeviceList) {
            val updatedList = currentAvailableDevices.map {
                it.copy(isSelected = it.id == device.id || it.type == device.type)
            }
            updateActivePhase {
                it.copy(
                    availableDevices = updatedList,
                    selectedDevice = device.type
                )
            }
            onRouteChanged(device, updatedList, device.type == AudioDeviceType.SPEAKERPHONE)
        }
    }

    fun selectAudioDeviceType(type: AudioDeviceType, isUserSelection: Boolean = true) {
        val target = currentAvailableDevices.firstOrNull { it.type == type }
            ?: AudioDeviceOption(
                id = "${type.name.lowercase()}_default",
                name = when (type) {
                    AudioDeviceType.BLUETOOTH -> "Bluetooth"
                    AudioDeviceType.SPEAKERPHONE -> "Speaker"
                    AudioDeviceType.WIRED_HEADSET -> "Wired Headset"
                    AudioDeviceType.EARPIECE -> "Phone Earpiece"
                },
                type = type
            )
        if (isUserSelection) {
            updateActivePhase {
                it.copy(
                    explicitOverride = type,
                    explicitOverrideAtMs = System.currentTimeMillis()
                )
            }
        }
        selectAudioDevice(target, updateDeviceList = true, isUserSelection = isUserSelection)
    }

    fun onTelecomAudioRouteChanged(targetType: AudioDeviceType) {
        val active = activePhaseOrNull()
        if (active == null) {
            Log.d(TAG, "🛡️ Suppressing onTelecomAudioRouteChanged($targetType): Audio not configured / call not active")
            return
        }

        val explicit = active.explicitOverride
        val current = active.selectedDevice

        Log.d(TAG, "Telecom onTelecomAudioRouteChanged: targetType=$targetType, current=$current, explicit=$explicit")
        com.example.util.logging.LksLogger.breadcrumb("AUDIO_ROUTE", "Telecom route event: target=$targetType, current=$current, explicit=$explicit")

        // 🛡️ UNSOLICITED TELECOM LOUDSPEAKER HIJACK GUARD (AUDIO CALLS):
        // During incoming ringing, LksIncomingRingtonePlayer sets isSpeakerphoneOn=true so the ringtone plays loudly.
        // When the call is answered, Android Telecom often emits a delayed onCallAudioStateChanged(ROUTE_SPEAKER)
        // even though the user never pressed Speaker in our UI. Never let Telecom flip an AUDIO call to SPEAKERPHONE
        // unless the user explicitly selected SPEAKERPHONE!
        if (active.callType == CallType.AUDIO &&
            targetType == AudioDeviceType.SPEAKERPHONE &&
            explicit != AudioDeviceType.SPEAKERPHONE &&
            current != AudioDeviceType.SPEAKERPHONE
        ) {
            Log.i(TAG, "🛡️ Ignoring unsolicited Telecom transition to SPEAKERPHONE during AUDIO call (staying on $current)")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    val desiredTelecomRoute = when (current) {
                        AudioDeviceType.BLUETOOTH -> android.telecom.CallAudioState.ROUTE_BLUETOOTH
                        AudioDeviceType.WIRED_HEADSET -> android.telecom.CallAudioState.ROUTE_WIRED_HEADSET
                        else -> android.telecom.CallAudioState.ROUTE_EARPIECE
                    }
                    if (com.example.services.LksConnectionService.setAudioRoute(desiredTelecomRoute)) {
                        updateActivePhase { it.copy(lastTelecomRoute = desiredTelecomRoute) }
                    }
                } catch (_: Exception) {}
            }
            val currentOption = active.availableDevices.firstOrNull { it.type == current }
                ?: AudioDeviceOption(id = "${current.name.lowercase()}_default", name = current.name, type = current)
            selectAudioDevice(currentOption, updateDeviceList = false, forceApply = true, isUserSelection = false)
            return
        }

        // 🛡️ PERMANENT LOUDSPEAKER PROTECTION:
        // If the user explicitly selected SPEAKERPHONE or this is a VIDEO call on SPEAKERPHONE,
        // Telecom MUST NEVER automatically degrade the audio route to EARPIECE!
        if ((explicit == AudioDeviceType.SPEAKERPHONE || (active.callType == CallType.VIDEO && current == AudioDeviceType.SPEAKERPHONE)) &&
            targetType == AudioDeviceType.EARPIECE
        ) {
            Log.d(TAG, "🛡️ Ignoring Telecom transition to EARPIECE because call is locked on SPEAKERPHONE")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    if (com.example.services.LksConnectionService.setAudioRoute(android.telecom.CallAudioState.ROUTE_SPEAKER)) {
                        updateActivePhase { it.copy(lastTelecomRoute = android.telecom.CallAudioState.ROUTE_SPEAKER) }
                    }
                } catch (_: Exception) {}
            }
            applyLocalSpeakerRoute(scheduleRetries = true)
            return
        }

        // 🛡️ ACTIVE BLUETOOTH PROTECTION:
        // Samsung One UI / Telecom occasionally emits a brief (~100ms) transient EARPIECE route glitch
        // while Bluetooth HFP/BLE audio is renegotiating. Ignore EARPIECE while Bluetooth is still connected.
        if ((current == AudioDeviceType.BLUETOOTH || explicit == AudioDeviceType.BLUETOOTH) &&
            targetType == AudioDeviceType.EARPIECE &&
            isBluetoothHardwareConnected()
        ) {
            Log.d(TAG, "🛡️ Ignoring transient Telecom transition to EARPIECE because BLUETOOTH is still connected")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    if (com.example.services.LksConnectionService.setAudioRoute(android.telecom.CallAudioState.ROUTE_BLUETOOTH)) {
                        updateActivePhase { it.copy(lastTelecomRoute = android.telecom.CallAudioState.ROUTE_BLUETOOTH) }
                    }
                } catch (_: Exception) {}
            }
            val btTarget = active.availableDevices.firstOrNull { it.type == AudioDeviceType.BLUETOOTH }
                ?: AudioDeviceOption(id = "bluetooth_default", name = "Bluetooth", type = AudioDeviceType.BLUETOOTH)
            selectAudioDevice(btTarget, updateDeviceList = true, forceApply = true, isUserSelection = false)
            return
        }

        if (explicit == AudioDeviceType.EARPIECE && targetType == AudioDeviceType.BLUETOOTH) {
            Log.d(TAG, "Ignoring Telecom automatic transition to BLUETOOTH because user explicitly chose EARPIECE")
            return
        }

        val telecomRoute = when (targetType) {
            AudioDeviceType.SPEAKERPHONE -> android.telecom.CallAudioState.ROUTE_SPEAKER
            AudioDeviceType.BLUETOOTH -> android.telecom.CallAudioState.ROUTE_BLUETOOTH
            AudioDeviceType.EARPIECE -> android.telecom.CallAudioState.ROUTE_EARPIECE
            AudioDeviceType.WIRED_HEADSET -> android.telecom.CallAudioState.ROUTE_WIRED_HEADSET
        }
        updateActivePhase { it.copy(lastTelecomRoute = telecomRoute) }

        if (current != targetType) {
            Log.i(TAG, "Syncing route from Telecom: $targetType")
            // Passive Telecom sync MUST NOT mutate explicitOverride (prevents transient route glitches
            // from locking out Bluetooth or other preferred routes).
            selectAudioDeviceType(targetType, isUserSelection = false)
        }
    }

    fun toggleSpeaker() {
        if (currentAvailableDevices.isEmpty()) {
            refreshAvailableAudioDevices()
        }
        val current = currentSelectedDevice
        val target = if (current == AudioDeviceType.SPEAKERPHONE) {
            val bt = currentAvailableDevices.firstOrNull { it.type == AudioDeviceType.BLUETOOTH }
            val wired = currentAvailableDevices.firstOrNull { it.type == AudioDeviceType.WIRED_HEADSET }
            val earpiece = currentAvailableDevices.firstOrNull { it.type == AudioDeviceType.EARPIECE }
            bt ?: wired ?: earpiece ?: AudioDeviceOption(id = "earpiece_default", name = "Phone Earpiece", type = AudioDeviceType.EARPIECE)
        } else {
            currentAvailableDevices.firstOrNull { it.type == AudioDeviceType.SPEAKERPHONE }
                ?: AudioDeviceOption(id = "speaker_default", name = "Speaker", type = AudioDeviceType.SPEAKERPHONE)
        }
        updateActivePhase {
            it.copy(
                explicitOverride = target.type,
                explicitOverrideAtMs = System.currentTimeMillis()
            )
        }
        selectAudioDevice(target, updateDeviceList = true, isUserSelection = true)
    }

    fun resetAudioRouting() {
        phase = AudioRoutePhase.Unconfigured()

        // Release Samsung One UI Voice Focus pipeline
        com.example.util.SamsungVoiceFocusManager.stop()

        cancelPendingBtRetries()
        cancelPendingSpeakerRetries()
        unregisterAudioDeviceListeners()
        mainHandler.removeCallbacksAndMessages(null)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(audioFocusChangeListener)
            }
            audioFocusRequest = null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                try {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                } catch (_: Exception) {}
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                try {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                } catch (_: Exception) {}
            }
            callConfiguredAtMs = 0L
            sawCellularRinging = false
            isCellularCallActiveFromTelephony = false
            audioManager.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
        } catch (_: Exception) {}
    }

    /**
     * Re-applies the current audio route to ensure audio output is firmly bound to the selected
     * device (e.g. when WebRTC finishes ICE negotiation and starts media tracks).
     */
    fun reassertCurrentRoute() {
        if (!isAudioConfigured) {
            Log.d(TAG, "🛡️ reassertCurrentRoute: Ignored because audio is not configured / call not active")
            return
        }
        mainHandler.post {
            if (!isAudioConfigured) return@post
            val selected = currentSelectedDevice
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val activeCommType = try { audioManager.communicationDevice?.type } catch (_: Exception) { null }
                    val alreadyActiveOnHardware = when (selected) {
                        AudioDeviceType.EARPIECE -> activeCommType == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                        AudioDeviceType.SPEAKERPHONE -> activeCommType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        AudioDeviceType.WIRED_HEADSET -> activeCommType == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            activeCommType == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                            activeCommType == AudioDeviceInfo.TYPE_USB_HEADSET
                        AudioDeviceType.BLUETOOTH -> activeCommType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            activeCommType == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            activeCommType == AudioDeviceInfo.TYPE_HEARING_AID
                    }
                    if (alreadyActiveOnHardware) {
                        try {
                            val wantSpeaker = (selected == AudioDeviceType.SPEAKERPHONE)
                            @Suppress("DEPRECATION")
                            if (audioManager.isSpeakerphoneOn != wantSpeaker) {
                                audioManager.isSpeakerphoneOn = wantSpeaker
                            }
                            com.example.util.SamsungVoiceFocusManager.updateRoute(
                                isSpeaker = wantSpeaker,
                                context = context
                            )
                        } catch (_: Exception) {}
                        return@post
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val alreadyActiveLegacy = try {
                        when (selected) {
                            AudioDeviceType.EARPIECE -> !audioManager.isSpeakerphoneOn && !audioManager.isBluetoothScoOn
                            AudioDeviceType.SPEAKERPHONE -> audioManager.isSpeakerphoneOn && !audioManager.isBluetoothScoOn
                            AudioDeviceType.BLUETOOTH -> audioManager.isBluetoothScoOn && !audioManager.isSpeakerphoneOn
                            AudioDeviceType.WIRED_HEADSET -> !audioManager.isSpeakerphoneOn && !audioManager.isBluetoothScoOn
                        }
                    } catch (_: Exception) { false }
                    if (alreadyActiveLegacy) {
                        return@post
                    }
                }
            }
            Log.d(TAG, "🔊 Re-asserting current audio route: $selected")
            val target = currentAvailableDevices.firstOrNull { it.type == selected }
            if (target != null) {
                selectAudioDevice(target, updateDeviceList = false, forceApply = true, isUserSelection = false)
            } else {
                selectAudioDeviceType(selected, isUserSelection = false)
            }
        }
    }

    /**
     * Restores VoIP communication mode, audio focus, and active hardware route after a cellular
     * interruption or manual Unhold (even when Android One UI dropped AUDIOFOCUS_GAIN).
     */
    fun restoreActiveCallAudio(clearCellularInterruption: Boolean = false) {
        if (!isAudioConfigured) return
        val current = phase
        val modeBefore = try { audioManager.mode } catch (_: Exception) { -99 }
        val cleared = clearCellularInterruption && current is AudioRoutePhase.InterruptedByCellular
        if (cleared) {
            phase = (current as AudioRoutePhase.InterruptedByCellular).resumeState
        }
        com.example.util.logging.LksLogger.event(
            "AUDIO_HOLD",
            "AUDIO_RESTORE_EXECUTED",
            mapOf(
                "clearedInterrupted" to cleared,
                "modeBefore" to modeBefore,
                "selectedDevice" to currentSelectedDevice.name
            )
        )
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        } catch (_: Throwable) {}
        try {
            requestVoipAudioFocus(forceRefresh = true)
        } catch (_: Throwable) {}
        reassertCurrentRoute()
        mainHandler.postDelayed({
            if (isAudioConfigured && phase !is AudioRoutePhase.InterruptedByCellular) {
                reassertCurrentRoute()
            }
        }, 500L)
    }
}
