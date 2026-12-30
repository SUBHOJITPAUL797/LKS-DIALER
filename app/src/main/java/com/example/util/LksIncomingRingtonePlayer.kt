package com.example.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * LksIncomingRingtonePlayer
 * Bulletproof, non-stopping ringtone and vibration manager.
 * 
 * 1. Looping MediaPlayer with AssetFileDescriptor fallback.
 * 2. Active Loop Monitor (ticks every 800ms) that detects if a 3-second system sound finished
 *    and immediately restarts playback, guaranteeing the ringtone NEVER stops after 3 seconds.
 * 3. Continuous hardware ToneGenerator fallback if audio files cannot be decoded.
 * 4. Requests exclusive AUDIOFOCUS_GAIN_TRANSIENT so system chimes cannot silence the ringtone.
 * 5. Partial WakeLock keeps CPU running continuously through lockscreen deep-sleep.
 * 6. Native hardware volume key silence detection (background broadcast & Telecom).
 */
enum class RingtonePlaybackBackend {
    NONE, MEDIA_PLAYER, RINGTONE_API, TONE_GENERATOR
}

sealed interface RingtoneState {
    data object Idle : RingtoneState
    data class Ringing(
        val callId: String?,
        val startedAtMs: Long,
        val backend: RingtonePlaybackBackend = RingtonePlaybackBackend.NONE
    ) : RingtoneState
    data class Silenced(val callId: String?) : RingtoneState
}

object LksIncomingRingtonePlayer {
    private const val TAG = "LksRingtonePlayer"

    private var appContext: Context? = null
    private var mediaPlayer: MediaPlayer? = null
    private var ringtone: Ringtone? = null
    private var toneGenerator: ToneGenerator? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val maxHandledCallIds = 32
    private val handledCallIds = object : LinkedHashMap<String, Boolean>(maxHandledCallIds, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
            return size > maxHandledCallIds
        }
    }

    @Synchronized
    fun markCallHandled(callId: String?) {
        if (!callId.isNullOrBlank()) {
            handledCallIds[callId] = true
        }
    }

    @Synchronized
    internal fun isCallHandled(callId: String?): Boolean {
        return !callId.isNullOrBlank() && handledCallIds.containsKey(callId)
    }

    @Synchronized
    internal fun resetHandledCallIdsForTest() {
        handledCallIds.clear()
        state = RingtoneState.Idle
    }

    @Volatile
    var state: RingtoneState = RingtoneState.Idle
        private set

    val isRinging: Boolean
        get() = state is RingtoneState.Ringing

    val isSilenced: Boolean
        get() = state is RingtoneState.Silenced

    val activeCallId: String?
        get() = when (val s = state) {
            RingtoneState.Idle -> null
            is RingtoneState.Ringing -> s.callId
            is RingtoneState.Silenced -> s.callId
        }

    private var volumeChangeReceiver: BroadcastReceiver? = null

    private fun registerVolumeChangeReceiver(context: Context) {
        if (volumeChangeReceiver != null) return
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    val action = intent?.action ?: return
                    val ringing = state as? RingtoneState.Ringing ?: return
                    val elapsed = System.currentTimeMillis() - ringing.startedAtMs
                    // Guard against initial broadcasts during audio session setup: only respond after 1.5s
                    if (elapsed < 1500L) return

                    if (action == "android.media.VOLUME_CHANGED_ACTION") {
                        val streamType = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                        val newVol = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                        val prevVol = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1)
                        // Only trigger if STREAM_RING volume was modified by physical volume key
                        if (streamType == AudioManager.STREAM_RING && newVol != prevVol && newVol != -1 && prevVol != -1) {
                            Log.i(TAG, "🔇 Hardware Volume key event detected ($action, stream=$streamType, old=$prevVol, new=$newVol, elapsed=${elapsed}ms) -> silencing ringtone & vibration!")
                            silence()
                            com.example.services.FloatingCallBubbleService.silenceRingtone(c ?: context)
                        }
                    } else if (action == AudioManager.RINGER_MODE_CHANGED_ACTION) {
                        val mode = intent.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1)
                        // Sticky broadcast: only silence if user explicitly flipped hardware switch to Silent or Vibrate
                        if (mode == AudioManager.RINGER_MODE_SILENT || mode == AudioManager.RINGER_MODE_VIBRATE) {
                            Log.i(TAG, "🔇 Hardware Ringer mode changed to silent/vibrate ($mode, elapsed=${elapsed}ms) -> silencing ringtone!")
                            silence()
                            com.example.services.FloatingCallBubbleService.silenceRingtone(c ?: context)
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction("android.media.VOLUME_CHANGED_ACTION")
                addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            volumeChangeReceiver = receiver
            Log.d(TAG, "Registered volume change broadcast receiver for hardware silence detection")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register volume change receiver: ${e.message}")
        }
    }

    private fun unregisterVolumeChangeReceiver() {
        volumeChangeReceiver?.let {
            try {
                appContext?.unregisterReceiver(it)
            } catch (_: Exception) {}
        }
        volumeChangeReceiver = null
    }

    /**
     * Safety timeout: auto-stop ringing after 45 seconds to prevent infinite loops
     * (e.g. when FCM cancel_call push is delayed by Doze mode).
     */
    private var stopTimeoutRunnable: Runnable? = null

    /**
     * Active Loop Monitor:
     * System ringtones played via RingtoneManager often play once for 3-4 seconds and stop because
     * Android's IRingtonePlayer IPC ignores isLooping for 3rd-party apps.
     * This monitor checks every 800ms: if the ringtone stopped playing while isRinging is true,
     * it immediately restarts it, ensuring an unbroken, continuous ring until answered.
     *
     * CRITICAL: The body is synchronized to prevent a race condition where stop() runs on a
     * worker thread, nullifies mediaPlayer/ringtone, and the monitor concurrently falls into
     * startToneGeneratorFallback(), creating an unstoppable hardware tone.
     */
    private val loopMonitorRunnable = object : Runnable {
        override fun run() {
            synchronized(LksIncomingRingtonePlayer) {
                if (!isRinging) return
                try {
                    // 🔊 XIAOMI / POCO FIX: Only re-assert loudspeaker if routing actually drifted away from
                    // BUILTIN_SPEAKER (re-applying unconditionally every 800ms causes HyperOS AudioFlinger bounce).
                    val am = appContext?.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
                    val mp = mediaPlayer
                    val currentRoutedType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && mp != null) {
                        try { mp.routedDevice?.type ?: -1 } catch (_: Throwable) { -1 }
                    } else -1
                    val driftedMode = am != null && am.mode != AudioManager.MODE_NORMAL
                    val driftedComm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        am != null && (try { am.communicationDevice != null } catch (_: Exception) { false })
                    val driftedSpeaker = mp != null &&
                        currentRoutedType != -1 &&
                        currentRoutedType != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER &&
                        !hasWiredHeadsetConnected(am)
                    if (driftedMode || driftedComm || driftedSpeaker) {
                        forceSpeakerForRingtone(am, mp)
                    }

                    val rt = ringtone
                    if (mp != null) {
                        if (!mp.isPlaying) {
                            Log.d(TAG, "MediaPlayer paused or finished loop cycle, restarting...")
                            mp.start()
                        }
                    } else if (rt != null) {
                        if (!rt.isPlaying) {
                            Log.d(TAG, "Ringtone completed 3-second cycle, replaying loop...")
                            rt.play()
                        }
                    } else if (toneGenerator == null) {
                        Log.d(TAG, "No active audio player found during ring, activating ToneGenerator fallback...")
                        startToneGeneratorFallback()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Loop monitor error: ${e.message}")
                }
                if (isRinging) {
                    mainHandler.postDelayed(this, 800L)
                }
            }
        }
    }

    /**
     * Start playing incoming call ringtone and vibration.
     * Thread-safe and idempotent.
     */
    @Synchronized
    fun start(context: Context, callerNumber: String, callId: String? = null) {
        if (isCallHandled(callId)) {
            Log.d(TAG, "Ignoring ringtone start for already-handled callId=$callId")
            return
        }
        val engine = try { com.example.webrtc.WebRtcEngine.getInstanceIfCreated() } catch (_: Throwable) { null }
        if (engine != null) {
            if (!callId.isNullOrBlank() && com.example.webrtc.WebRtcEngine.isCallTerminated(callId)) {
                markCallHandled(callId)
                Log.d(TAG, "Ignoring ringtone start for terminated callId=$callId")
                return
            }
            val st = engine.state.value
            val isSameCallNoLongerRinging = !callId.isNullOrBlank() &&
                st.activeCall?.callId == callId &&
                (st.isCaller || st.callStatus != com.example.data.model.CallStatus.RINGING)
            if (st.callStatus == com.example.data.model.CallStatus.ANSWERED || isSameCallNoLongerRinging) {
                markCallHandled(callId)
                Log.d(TAG, "Ignoring ringtone start while call is already ${st.callStatus} (callId=$callId)")
                return
            }
        }
        when (val current = state) {
            is RingtoneState.Silenced -> {
                // If silenced by hardware volume key for this call, do NOT restart ringtone!
                if (callId == null || callId == current.callId) {
                    Log.d(TAG, "Ringtone is currently silenced by user for call ${current.callId}, skipping start")
                    return
                }
            }
            is RingtoneState.Ringing -> {
                if (callId == null || callId == current.callId || current.callId == null) {
                    if (callId != null && current.callId == null) {
                        state = current.copy(callId = callId)
                    }
                    Log.d(TAG, "Already ringing actively, ensuring loop monitor is running")
                    mainHandler.removeCallbacks(loopMonitorRunnable)
                    mainHandler.postDelayed(loopMonitorRunnable, 800L)
                    return
                }
            }
            RingtoneState.Idle -> Unit
        }

        state = RingtoneState.Ringing(
            callId = callId ?: activeCallId,
            startedAtMs = System.currentTimeMillis(),
            backend = RingtonePlaybackBackend.NONE
        )
        Log.i(TAG, "🔔 STARTING BULLETPROOF RINGTONE for caller: $callerNumber (callId=$callId)")

        val appCtx = context.applicationContext
        appContext = appCtx
        registerVolumeChangeReceiver(appCtx)

        // 1. Acquire partial wake lock to keep CPU awake while ringing on locked screen
        try {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (wakeLock?.isHeld != true) {
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lksdialer:ringtone_wake")?.apply {
                    acquire(60_000L) // 60s safety timeout
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire ringtone wake lock: ${e.message}")
        }

        // 2. Set AudioManager mode to MODE_NORMAL for STREAM_RING loudspeaker routing
        val audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val ringerMode = audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL

        try {
            // MODE_NORMAL routes STREAM_RING through loudspeaker at full volume (not earpiece).
            // MODE_IN_COMMUNICATION would route to earpiece — we must NOT use that here.
            audioManager?.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            Log.w(TAG, "Failed to set audio mode: ${e.message}")
        }

        // 🔊 XIAOMI / POCO / SAMSUNG FIX: Explicitly force loudspeaker in MODE_NORMAL and clear any
        // leftover communication device before requesting focus or starting playback.
        forceSpeakerForRingtone(audioManager, null)
        Log.d(TAG, "🔊 Forced loudspeaker routing (clearCommunicationDevice + MODE_NORMAL + speakerphone) before ringtone start")

        // Start Vibration (if not in silent mode)
        if (ringerMode != AudioManager.RINGER_MODE_SILENT) {
            startVibration(appCtx)
        }

        // If phone is in explicit Silent or Vibrate mode, do not play audio
        if (ringerMode == AudioManager.RINGER_MODE_SILENT || ringerMode == AudioManager.RINGER_MODE_VIBRATE) {
            Log.d(TAG, "Device is in Silent/Vibrate mode ($ringerMode), vibration only")
            return
        }

        // Request Audio Focus on STREAM_RING.
        // Use AUDIOFOCUS_GAIN (not TRANSIENT) so Xiaomi MIUI doesn't reclaim focus after a few seconds
        // and drop the ringtone to earpiece. GAIN ensures our ringtone keeps ownership for full duration.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .setLegacyStreamType(AudioManager.STREAM_RING)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener { focusChange ->
                        Log.d(TAG, "Ringtone AudioFocus changed: $focusChange")
                        when (focusChange) {
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                                // MIUI/Xiaomi transient focus loss (e.g. notification sound) — keep ringing
                                Log.d(TAG, "Transient focus loss during ringtone — keeping ringtone active")
                                // Re-assert speaker to prevent MIUI from re-routing to earpiece
                                try {
                                    @Suppress("DEPRECATION")
                                    audioManager?.isSpeakerphoneOn = true
                                } catch (_: Exception) {}
                            }
                            AudioManager.AUDIOFOCUS_GAIN -> {
                                if (isRinging) {
                                    try {
                                        @Suppress("DEPRECATION")
                                        audioManager?.isSpeakerphoneOn = true
                                        if (mediaPlayer?.isPlaying == false) mediaPlayer?.start()
                                        if (ringtone?.isPlaying == false) ringtone?.play()
                                    } catch (_: Exception) {}
                                }
                            }
                        }
                    }
                    .build()
                audioFocusRequest = focusReq
                audioManager?.requestAudioFocus(focusReq)
            } else {
                @Suppress("DEPRECATION")
                audioManager?.requestAudioFocus(null, AudioManager.STREAM_RING, AudioManager.AUDIOFOCUS_GAIN)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio focus request failed: ${e.message}")
        }

        // 3. Resolve ringtone URI
        val resolvedUri: Uri = try {
            LksRingtoneManager.getRingtoneForIncomingCall(appCtx, callerNumber)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to resolve ringtone via LksRingtoneManager: ${e.message}")
            val fallback = try {
                RingtoneManager.getActualDefaultRingtoneUri(appCtx, RingtoneManager.TYPE_RINGTONE)
            } catch (_: Throwable) { null }
            fallback ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        }

        Log.d(TAG, "Resolved Ringtone URI: $resolvedUri")

        // 4. PRIMARY ENGINE: Looping MediaPlayer with AssetFileDescriptor fallback
        var playedViaMediaPlayer = false
        try {
            val player = MediaPlayer()
            var dataSourceSet = false

            val resolvedPath = resolvedUri.path
            if (resolvedUri.scheme == "file" && resolvedPath != null) {
                val file = java.io.File(resolvedPath)
                if (file.exists() && file.length() > 0) {
                    player.setDataSource(file.absolutePath)
                    dataSourceSet = true
                    Log.d(TAG, "MediaPlayer dataSource set from file: ${file.absolutePath} (${file.length()} bytes)")
                }
            }

            if (!dataSourceSet) {
                player.setDataSource(appCtx, resolvedUri)
                dataSourceSet = true
                Log.d(TAG, "MediaPlayer dataSource set from Context URI: $resolvedUri")
            }

            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            player.isLooping = true
            player.setVolume(1.0f, 1.0f)
            player.setOnCompletionListener {
                try {
                    if (isRinging) it.start()
                } catch (_: Exception) {}
            }
            player.setOnErrorListener { mp, what, extra ->
                Log.w(TAG, "MediaPlayer error ($what, $extra), switching to fallback")
                try { mp.release() } catch (_: Exception) {}
                mediaPlayer = null
                playFallbackRingtone(appCtx, resolvedUri)
                true
            }
            player.prepare()
            // 🔊 XIAOMI / POCO FIX: Pin MediaPlayer directly to physical BUILTIN_SPEAKER (API 28+)
            // right before start(), bypassing OEM STREAM_RING earpiece policy even when WebRTC is pre-warmed.
            val pinnedSpeaker = forceSpeakerForRingtone(audioManager, player)
            player.start()
            mediaPlayer = player
            (state as? RingtoneState.Ringing)?.let {
                state = it.copy(backend = RingtonePlaybackBackend.MEDIA_PLAYER)
            }
            playedViaMediaPlayer = true
            // Re-assert 180ms after start() in case MIUI/HyperOS AudioPolicy resets routing on track open
            mainHandler.postDelayed({
                synchronized(LksIncomingRingtonePlayer) {
                    if (isRinging && mediaPlayer === player) {
                        val rePinned = forceSpeakerForRingtone(audioManager, player)
                        val routedType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            try { player.routedDevice?.type ?: -1 } catch (_: Throwable) { -1 }
                        } else -1
                        com.example.util.logging.LksLogger.event(
                            "RINGTONE_ROUTE",
                            "RINGTONE_STARTED",
                            mapOf(
                                "callId" to (callId ?: ""),
                                "pinnedSpeaker" to (pinnedSpeaker || rePinned),
                                "routedDeviceType" to routedType,
                                "audioMode" to (try { audioManager?.mode ?: -99 } catch (_: Exception) { -99 }),
                                "commDeviceType" to (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    try { audioManager?.communicationDevice?.type ?: -1 } catch (_: Exception) { -1 }
                                } else -1)
                            )
                        )
                    }
                }
            }, 180L)
            Log.i(TAG, "✅ Ringtone PLAYING via MediaPlayer: $resolvedUri (pinnedSpeaker=$pinnedSpeaker)")
        } catch (e: Exception) {
            Log.w(TAG, "MediaPlayer playback failed (${e.message}), attempting RingtoneManager fallback...")
            try { mediaPlayer?.release() } catch (_: Exception) {}
            mediaPlayer = null
        }

        // 5. FALLBACK ENGINE: RingtoneManager
        if (!playedViaMediaPlayer) {
            playFallbackRingtone(appCtx, resolvedUri)
        }

        // 6. Start Loop Monitor to guarantee playback never cuts out
        mainHandler.removeCallbacks(loopMonitorRunnable)
        mainHandler.postDelayed(loopMonitorRunnable, 800L)

        // 7. Safety timeout: auto-stop after 45s to prevent infinite ringing
        stopTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val timeout = Runnable {
            Log.w(TAG, "⏰ 45-second safety timeout reached — force stopping ringtone")
            stop()
        }
        stopTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 45_000L)
    }

    private fun playFallbackRingtone(appCtx: Context, uri: Uri) {
        try {
            var r: Ringtone? = null
            if (uri.scheme != "file") {
                r = try {
                    RingtoneManager.getRingtone(appCtx, uri)
                } catch (_: Throwable) { null }
            }
            if (r == null) {
                val fallbackUri = try {
                    RingtoneManager.getActualDefaultRingtoneUri(appCtx, RingtoneManager.TYPE_RINGTONE)
                } catch (_: Throwable) { null }
                    ?: try {
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    } catch (_: Throwable) { null }
                if (fallbackUri != null) {
                    r = try {
                        RingtoneManager.getRingtone(appCtx, fallbackUri)
                    } catch (_: Throwable) { null }
                }
            }

            if (r != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    r.audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    r.isLooping = true
                }
                r.play()
                ringtone = r
                (state as? RingtoneState.Ringing)?.let {
                    state = it.copy(backend = RingtonePlaybackBackend.RINGTONE_API)
                }
                Log.i(TAG, "✅ Ringtone PLAYING via IRingtonePlayer fallback")
            } else {
                startToneGeneratorFallback()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "RingtoneManager fallback also failed: ${e.message}, using ToneGenerator")
            startToneGeneratorFallback()
        }
    }

    private fun startToneGeneratorFallback() {
        val current = state as? RingtoneState.Ringing ?: return
        try {
            if (toneGenerator == null) {
                toneGenerator = ToneGenerator(AudioManager.STREAM_RING, 100)
                toneGenerator?.startTone(ToneGenerator.TONE_SUP_RINGTONE)
                state = current.copy(backend = RingtonePlaybackBackend.TONE_GENERATOR)
                Log.i(TAG, "✅ Continuous hardware ToneGenerator ringing active")
            }
        } catch (e: Throwable) {
            Log.w(TAG, "ToneGenerator fallback failed: ${e.message}")
        }
    }

    /**
     * Stop ringtone and vibration immediately, resetting state to Idle.
     */
    @Synchronized
    fun stop(callId: String? = null) {
        markCallHandled(callId)
        markCallHandled(activeCallId)
        if (state is RingtoneState.Idle && mediaPlayer == null && ringtone == null && toneGenerator == null && vibrator == null) {
            return
        }
        Log.i(TAG, "⏹️ STOPPING RINGTONE and vibration (prev=$state)")
        state = RingtoneState.Idle
        releaseHardwareAndLocks()
    }

    /**
     * Silence ringtone (e.g. user pressed volume key) while keeping activeCallId tracked as Silenced.
     */
    @Synchronized
    fun silence() {
        val callIdForSilence = when (val current = state) {
            is RingtoneState.Ringing -> current.callId
            is RingtoneState.Silenced -> return
            RingtoneState.Idle -> return
        }
        Log.i(TAG, "🔇 SILENCING RINGTONE & VIBRATION (activeCallId=$callIdForSilence)")
        state = RingtoneState.Silenced(callId = callIdForSilence)
        releaseHardwareAndLocks()
    }

    private fun releaseHardwareAndLocks() {
        unregisterVolumeChangeReceiver()
        mainHandler.removeCallbacks(loopMonitorRunnable)
        stopTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        stopTimeoutRunnable = null

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                mediaPlayer?.setPreferredDevice(null)
            }
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null

        try {
            ringtone?.stop()
        } catch (_: Exception) {}
        ringtone = null

        try {
            toneGenerator?.stopTone()
            toneGenerator?.release()
        } catch (_: Exception) {}
        toneGenerator = null

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appContext?.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.cancel()
            }
            vibrator?.cancel()
        } catch (_: Exception) {}
        vibrator = null

        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
        wakeLock = null

        // Abandon audio focus, restore mode, and clear residual ringtone speakerphone state
        // unless the active call explicitly wants loudspeaker/video.
        try {
            val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null) {
                audioFocusRequest?.let { am?.abandonAudioFocusRequest(it) }
            }
            val engineState = try { com.example.webrtc.WebRtcEngine.getInstanceIfCreated()?.state?.value } catch (_: Throwable) { null }
            val keepSpeaker = engineState != null &&
                engineState.callStatus == com.example.data.model.CallStatus.ANSWERED &&
                (engineState.callType == com.example.data.model.CallType.VIDEO ||
                    engineState.selectedAudioDevice == com.example.webrtc.AudioDeviceType.SPEAKERPHONE)
            if (!keepSpeaker && am != null) {
                @Suppress("DEPRECATION")
                if (am.isSpeakerphoneOn) {
                    am.isSpeakerphoneOn = false
                }
            }
            if (am?.mode == AudioManager.MODE_RINGTONE) {
                am.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {}
        audioFocusRequest = null
    }

    private fun startVibration(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am?.ringerMode == AudioManager.RINGER_MODE_SILENT) {
                Log.d(TAG, "Device is in Silent mode, skipping vibration")
                return
            }

            vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }

            val pattern = longArrayOf(0, 1000, 1000) // 1s vibrate, 1s pause
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0)) // 0 = repeat
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(pattern, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Vibration start failed: ${e.message}")
        }
    }

    private fun hasWiredHeadsetConnected(audioManager: AudioManager?): Boolean {
        if (audioManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    dev.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Forces incoming ringtone playback onto the physical loudspeaker (TYPE_BUILTIN_SPEAKER)
     * whenever no wired headset is plugged in. All mutations are guarded so already-correct
     * routes are never needlessly bounced on Xiaomi/POCO HyperOS AudioFlinger.
     */
    internal fun forceSpeakerForRingtone(audioManager: AudioManager?, player: MediaPlayer? = null): Boolean {
        if (audioManager == null) return false
        try {
            if (audioManager.mode != AudioManager.MODE_NORMAL) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {}

        var hasWiredHeadset = false
        var speakerDevice: AudioDeviceInfo? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                for (dev in outputs) {
                    when (dev.type) {
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_USB_HEADSET -> hasWiredHeadset = true
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> if (speakerDevice == null) speakerDevice = dev
                    }
                }
            } catch (_: Exception) {}
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                if (audioManager.communicationDevice != null) {
                    audioManager.clearCommunicationDevice()
                }
            } catch (_: Exception) {}
        }

        var preferredSet = false
        if (!hasWiredHeadset) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && player != null && speakerDevice != null) {
                try {
                    val alreadyPreferred = player.preferredDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    preferredSet = if (alreadyPreferred) true else player.setPreferredDevice(speakerDevice)
                } catch (e: Exception) {
                    Log.w(TAG, "setPreferredDevice(BUILTIN_SPEAKER) failed: ${e.message}")
                }
            }
            try {
                @Suppress("DEPRECATION")
                if (!audioManager.isSpeakerphoneOn) {
                    audioManager.isSpeakerphoneOn = true
                }
            } catch (_: Exception) {}
        }
        return preferredSet
    }
}

