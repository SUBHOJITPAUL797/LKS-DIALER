package com.example.util

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.AudioAttributes
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream

/**
 * CallSoundEffectsManager
 * Provides professional telecom audio progress feedback:
 * 1. Outgoing Connecting Tone: Telecom connecting pulse ("tuk... tuk...") played while callStatus == CALLING.
 * 2. Outgoing Ringback Tone: Supervisory "tuuut... tuuut..." played while callStatus == RINGING (if no caller tune).
 * 3. Outgoing Caller Tune: Plays callee's custom Hello Tune immediately on RINGING with zero delay (pre-buffered).
 * 4. Call Ended / Disconnect Tone: 1 single crisp prompt beep played when call drops or hangs up.
 * 5. Call Hold Tone: Soft prompt double-chime when call is placed on hold + periodic reminder.
 * 6. Call Resume / Unhold Tone: Rising confirmation chime when call is taken off hold.
 */
enum class OutgoingAudioPhase {
    IDLE,
    CONNECTING,
    RINGING_BUFFERING,
    RINGING_CALLER_TUNE,
    RINGING_RINGBACK,
    ANSWERED;

    val isConnecting: Boolean get() = this == CONNECTING
    val isRinging: Boolean
        get() = this == RINGING_BUFFERING || this == RINGING_CALLER_TUNE || this == RINGING_RINGBACK
    val isRingbackActive: Boolean
        get() = this == RINGING_CALLER_TUNE || this == RINGING_RINGBACK
}

object CallSoundEffectsManager {

    private const val TAG = "CallSoundEffects"
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    var audioPhase: OutgoingAudioPhase = OutgoingAudioPhase.IDLE
        private set

    private val toneExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LksToneEffects").apply { isDaemon = true }
    }

    @Volatile
    private var connectingToneGenerator: ToneGenerator? = null
    @Volatile
    private var connectingGeneration: Long = 0L
    private var connectingRunnable: Runnable? = null

    @Volatile
    private var ringbackToneGenerator: ToneGenerator? = null
    @Volatile
    private var ringbackGeneration: Long = 0L
    private var ringbackRunnable: Runnable? = null

    private fun safeReleaseToneGenerator(tg: ToneGenerator?) {
        if (tg == null) return
        try {
            tg.stopTone()
        } catch (_: Throwable) {}
        try {
            tg.release()
        } catch (_: Throwable) {}
    }

    private fun createToneGenerator(streamOrder: IntArray, volume: Int, label: String): ToneGenerator? {
        for (stream in streamOrder) {
            try {
                return ToneGenerator(stream, volume)
            } catch (e: Throwable) {
                Log.w(TAG, "$label ToneGenerator failed on stream=$stream: ${e.message}")
            }
        }
        return null
    }

    private fun playOneShotTone(
        streamOrder: IntArray,
        volume: Int,
        toneType: Int,
        toneDurationMs: Int,
        label: String
    ) {
        toneExecutor.execute {
            val toneGen = createToneGenerator(streamOrder, volume, label) ?: return@execute
            try {
                toneGen.startTone(toneType, toneDurationMs)
                Thread.sleep(toneDurationMs + 80L)
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to play $label tone: ${e.message}")
            } finally {
                safeReleaseToneGenerator(toneGen)
            }
        }
    }

    private data class PendingTune(
        val audioBase64: String?,
        val audioUrl: String?,
        val title: String?,
        val startMs: Long,
        val isBase64Playing: Boolean
    )

    private sealed interface CallerTuneLoadState {
        data object Empty : CallerTuneLoadState
        data class Preparing(val tune: PendingTune, val player: MediaPlayer) : CallerTuneLoadState
        data class Prepared(val tune: PendingTune, val player: MediaPlayer) : CallerTuneLoadState
        data class Playing(val tune: PendingTune, val player: MediaPlayer) : CallerTuneLoadState

        val tuneOrNull: PendingTune?
            get() = when (this) {
                Empty -> null
                is Preparing -> tune
                is Prepared -> tune
                is Playing -> tune
            }

        val playerOrNull: MediaPlayer?
            get() = when (this) {
                Empty -> null
                is Preparing -> player
                is Prepared -> player
                is Playing -> player
            }
    }

    @Volatile
    private var callerTuneState: CallerTuneLoadState = CallerTuneLoadState.Empty

    private var holdReminderRunnable: Runnable? = null

    /**
     * Start the outgoing connecting tone ("tuk... tuk...").
     * Played to the caller while the call is being routed/connected (callStatus == CALLING).
     * Cadence: double "tuk... tuk..." pulse every 1.4s, conveying active telecom connection.
     */
    @Synchronized
    fun startConnectingTone(context: Context) {
        if (audioPhase == OutgoingAudioPhase.CONNECTING) return
        stopConnectingTone()
        internalStopToneGenerator()

        audioPhase = OutgoingAudioPhase.CONNECTING
        val gen = ++connectingGeneration
        Log.i(TAG, "Starting outgoing connecting tone (tuk... tuk...)")

        toneExecutor.execute {
            if (connectingGeneration != gen || audioPhase != OutgoingAudioPhase.CONNECTING) return@execute
            val tg = createToneGenerator(
                intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_RING),
                80,
                "Connecting"
            )
            if (connectingGeneration == gen && audioPhase == OutgoingAudioPhase.CONNECTING) {
                connectingToneGenerator = tg
            } else {
                safeReleaseToneGenerator(tg)
            }
        }

        connectingRunnable = object : Runnable {
            override fun run() {
                if (connectingGeneration != gen || audioPhase != OutgoingAudioPhase.CONNECTING) return
                // Pulse 1: "tuk" (65ms)
                toneExecutor.execute {
                    if (connectingGeneration == gen && audioPhase == OutgoingAudioPhase.CONNECTING) {
                        try {
                            connectingToneGenerator?.startTone(ToneGenerator.TONE_PROP_PROMPT, 65)
                        } catch (_: Throwable) {}
                    }
                }

                // Pulse 2: "tuk" (65ms) after 160ms
                handler.postDelayed({
                    if (connectingGeneration == gen && audioPhase == OutgoingAudioPhase.CONNECTING) {
                        toneExecutor.execute {
                            if (connectingGeneration == gen && audioPhase == OutgoingAudioPhase.CONNECTING) {
                                try {
                                    connectingToneGenerator?.startTone(ToneGenerator.TONE_PROP_PROMPT, 65)
                                } catch (_: Throwable) {}
                            }
                        }
                    }
                }, 160L)

                // Repeat cadence every 1400ms: "tuk... tuk...      tuk... tuk..."
                if (connectingGeneration == gen && audioPhase == OutgoingAudioPhase.CONNECTING) {
                    handler.postDelayed(this, 1400L)
                }
            }
        }

        connectingRunnable?.let { handler.post(it) }
    }

    @Synchronized
    fun stopConnectingTone() {
        if (audioPhase != OutgoingAudioPhase.CONNECTING && connectingToneGenerator == null) return
        if (audioPhase == OutgoingAudioPhase.CONNECTING) {
            audioPhase = OutgoingAudioPhase.IDLE
        }
        Log.d(TAG, "Stopping outgoing connecting tone")
        connectingGeneration++
        connectingRunnable?.let { handler.removeCallbacks(it) }
        connectingRunnable = null
        val tg = connectingToneGenerator
        connectingToneGenerator = null
        if (tg != null) {
            toneExecutor.execute { safeReleaseToneGenerator(tg) }
        }
    }

    @Volatile
    private var callerTunePrepareGeneration: Long = 0L

    /**
     * Prepares (preloads) the callee's Caller Tune in the background while CALLING.
     * Base64 decoding and file validation run strictly on Dispatchers.IO so the Main thread
     * and WebRTC ICE candidate gathering are never blocked (eliminates 1.8s Davey freeze).
     */
    @Synchronized
    fun prepareCallerTune(
        context: Context,
        audioBase64: String?,
        audioUrl: String? = null,
        title: String? = null,
        startMs: Long = 0L
    ) {
        if (audioBase64.isNullOrBlank() && audioUrl.isNullOrBlank()) {
            stopCallerTune()
            return
        }

        // Avoid recreating if already preparing/prepared/playing the same tune
        if (callerTuneState.tuneOrNull?.title == title && callerTuneState.playerOrNull != null) {
            return
        }

        stopCallerTune()
        val gen = ++callerTunePrepareGeneration
        val appCtx = context.applicationContext
        val player = MediaPlayer()
        val validUrl = !audioUrl.isNullOrBlank() && !audioUrl.contains("youtube.com") && !audioUrl.contains("youtu.be")
        val initialTuneInfo = PendingTune(audioBase64, audioUrl, title, startMs, !audioBase64.isNullOrBlank())
        callerTuneState = CallerTuneLoadState.Preparing(initialTuneInfo, player)

        CoroutineScope(Dispatchers.IO).launch {
            if (callerTunePrepareGeneration != gen) {
                try { player.release() } catch (_: Exception) {}
                return@launch
            }
            try {
                val httpHeaders = mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36")
                var isBase64Playing = false
                var isStreamingUrl = false
                val cachedUrlFile = if (validUrl) File(appCtx.cacheDir, "ct_url_${audioUrl!!.hashCode()}.mp4") else null

                fun bindAudioUrlOrCache(): Boolean {
                    if (!validUrl || audioUrl == null) return false
                    if (cachedUrlFile != null && LksCallerTuneManager.isValidAudioFile(cachedUrlFile)) {
                        val fis = FileInputStream(cachedUrlFile)
                        try {
                            player.setDataSource(fis.fd, 0, cachedUrlFile.length())
                            isBase64Playing = false
                            return true
                        } finally {
                            fis.close()
                        }
                    }
                    player.setDataSource(appCtx, android.net.Uri.parse(audioUrl), httpHeaders)
                    isStreamingUrl = true
                    return true
                }

                if (!audioBase64.isNullOrBlank()) {
                    val tempFile = LksCallerTuneManager.base64ToTempFile(appCtx, audioBase64, "caller_playback")
                    if (tempFile != null && LksCallerTuneManager.isValidAudioFile(tempFile)) {
                        val fis = FileInputStream(tempFile)
                        try {
                            player.setDataSource(fis.fd, 0, tempFile.length())
                            isBase64Playing = true
                        } finally {
                            fis.close()
                        }
                    } else {
                        try { tempFile?.delete() } catch (_: Exception) {}
                        if (bindAudioUrlOrCache()) {
                            Log.w(TAG, "Base64 caller tune missing or corrupted; using URL/cache fallback: $audioUrl")
                        } else {
                            synchronized(this@CallSoundEffectsManager) {
                                if (callerTunePrepareGeneration == gen) stopCallerTune()
                            }
                            try { player.release() } catch (_: Exception) {}
                            return@launch
                        }
                    }
                } else if (!bindAudioUrlOrCache()) {
                    synchronized(this@CallSoundEffectsManager) {
                        if (callerTunePrepareGeneration == gen) stopCallerTune()
                    }
                    try { player.release() } catch (_: Exception) {}
                    return@launch
                }

                synchronized(this@CallSoundEffectsManager) {
                    if (callerTunePrepareGeneration != gen || audioPhase == OutgoingAudioPhase.ANSWERED) {
                        try { player.release() } catch (_: Exception) {}
                        return@launch
                    }
                    val tuneInfo = PendingTune(audioBase64, audioUrl, title, startMs, isBase64Playing)
                    callerTuneState = CallerTuneLoadState.Preparing(tuneInfo, player)

                    player.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setLegacyStreamType(AudioManager.STREAM_VOICE_CALL)
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    player.isLooping = true

                    player.setOnPreparedListener { mp ->
                        synchronized(this@CallSoundEffectsManager) {
                            val current = callerTuneState
                            if (callerTunePrepareGeneration == gen && current is CallerTuneLoadState.Preparing && current.player == mp) {
                                callerTuneState = CallerTuneLoadState.Prepared(current.tune, mp)
                                Log.i(TAG, "🎵 Caller Tune prepared in memory: $title (audioPhase=$audioPhase)")
                                if (audioPhase.isRinging) {
                                    startPreparedCallerTune(mp, current.tune, appCtx)
                                }
                            } else {
                                try { mp.release() } catch (_: Exception) {}
                            }
                        }
                    }

                    player.setOnErrorListener { _, what, extra ->
                        Log.w(TAG, "Caller tune prepare error ($what, $extra) [isBase64=$isBase64Playing, isStreaming=$isStreamingUrl]")
                        val wasRinging = audioPhase.isRinging
                        stopCallerTune()
                        if (isBase64Playing && validUrl) {
                            Log.i(TAG, "Retrying caller tune playback via URL/cache fallback: $audioUrl")
                            if (wasRinging && audioPhase != OutgoingAudioPhase.ANSWERED) {
                                audioPhase = OutgoingAudioPhase.RINGING_BUFFERING
                            }
                            prepareCallerTune(appCtx, null, audioUrl, title, startMs)
                        } else if (isStreamingUrl && validUrl && audioPhase != OutgoingAudioPhase.ANSWERED) {
                            if (wasRinging) {
                                audioPhase = OutgoingAudioPhase.RINGING_BUFFERING
                            }
                            CoroutineScope(Dispatchers.IO).launch {
                                try {
                                    val dl = YouTubeSearchHelper.downloadSongToTempFile(appCtx, audioUrl!!)
                                    if (dl != null && LksCallerTuneManager.isValidAudioFile(dl) && cachedUrlFile != null) {
                                        dl.copyTo(cachedUrlFile, overwrite = true)
                                        try { dl.delete() } catch (_: Exception) {}
                                        withContext(Dispatchers.Main) {
                                            if (audioPhase.isRinging) {
                                                prepareCallerTune(appCtx, null, audioUrl, title, startMs)
                                            }
                                        }
                                        return@launch
                                    } else {
                                        try { dl?.delete() } catch (_: Exception) {}
                                    }
                                } catch (_: Exception) {}
                                withContext(Dispatchers.Main) {
                                    if (audioPhase.isRinging) startRingbackTone(appCtx)
                                }
                            }
                        } else if (wasRinging && audioPhase != OutgoingAudioPhase.ANSWERED) {
                            startRingbackTone(appCtx)
                        }
                        true
                    }

                    player.prepareAsync()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to prepare caller tune in background: ${e.message}", e)
                synchronized(this@CallSoundEffectsManager) {
                    if (callerTunePrepareGeneration == gen) {
                        val wasRinging = audioPhase.isRinging
                        stopCallerTune()
                        if (wasRinging && audioPhase != OutgoingAudioPhase.ANSWERED) {
                            startRingbackTone(appCtx)
                        }
                    }
                }
            }
        }
    }

    private fun startPreparedCallerTune(mp: MediaPlayer, tuneInfo: PendingTune, context: Context) {
        try {
            stopConnectingTone()
            internalStopToneGenerator()

            if (!tuneInfo.isBase64Playing && tuneInfo.startMs > 0) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    mp.seekTo(tuneInfo.startMs, MediaPlayer.SEEK_CLOSEST)
                } else {
                    mp.seekTo(tuneInfo.startMs.toInt())
                }
            }
            mp.start()
            callerTuneState = CallerTuneLoadState.Playing(tuneInfo, mp)
            audioPhase = OutgoingAudioPhase.RINGING_CALLER_TUNE
            Log.i(TAG, "🎵 Outgoing Caller Tune playing INSTANTLY: ${tuneInfo.title ?: "Song"} (startMs=${tuneInfo.startMs})")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start prepared caller tune: ${e.message}")
            startRingbackTone(context)
        }
    }

    /**
     * Start Caller Tune immediately (or fallback to prepare).
     */
    @Synchronized
    fun startCallerTune(
        context: Context,
        audioBase64: String?,
        audioUrl: String? = null,
        title: String? = null,
        startMs: Long = 0L
    ) {
        if (audioPhase == OutgoingAudioPhase.ANSWERED) return
        stopConnectingTone()
        audioPhase = OutgoingAudioPhase.RINGING_BUFFERING

        when (val existing = callerTuneState) {
            is CallerTuneLoadState.Playing -> {
                if (existing.tune.title == title) {
                    audioPhase = OutgoingAudioPhase.RINGING_CALLER_TUNE
                    return
                }
            }
            is CallerTuneLoadState.Prepared -> {
                if (existing.tune.title == title) {
                    startPreparedCallerTune(existing.player, existing.tune, context)
                    return
                }
            }
            else -> Unit
        }

        prepareCallerTune(context, audioBase64, audioUrl, title, startMs)
        val afterPrepare = callerTuneState
        if (afterPrepare is CallerTuneLoadState.Prepared) {
            startPreparedCallerTune(afterPrepare.player, afterPrepare.tune, context)
        }
    }

    /**
     * Called when outgoing call transitions to RINGING.
     * Stops "tuk... tuk..." connecting tone.
     * If caller tune is prepared, starts it with 0ms delay.
     * If caller tune is currently buffering, waits for onPrepared (NO false "ring ring").
     * If no caller tune exists for callee, plays standard ringback tone ("ring ring").
     */
    @Synchronized
    fun onCallRinging(context: Context) {
        if (audioPhase == OutgoingAudioPhase.ANSWERED) return
        Log.i(TAG, "Call transitioned to RINGING")
        stopConnectingTone()
        audioPhase = OutgoingAudioPhase.RINGING_BUFFERING

        when (val state = callerTuneState) {
            is CallerTuneLoadState.Prepared -> {
                startPreparedCallerTune(state.player, state.tune, context)
                return
            }
            is CallerTuneLoadState.Playing -> {
                audioPhase = OutgoingAudioPhase.RINGING_CALLER_TUNE
                return
            }
            is CallerTuneLoadState.Preparing -> {
                Log.i(TAG, "Caller Tune is buffering in background; setting 3.5s timeout fallback to ringback tone")
                handler.postDelayed({
                    synchronized(this) {
                        if (audioPhase == OutgoingAudioPhase.RINGING_BUFFERING && callerTuneState is CallerTuneLoadState.Preparing) {
                            Log.i(TAG, "Caller Tune buffer timeout reached, falling back to standard ringback tone")
                            startRingbackTone(context)
                        }
                    }
                }, 3500L)
                return
            }
            CallerTuneLoadState.Empty -> {
                startRingbackTone(context)
            }
        }
    }

    /**
     * Start the outgoing supervisory ringback tone ("tuuut... tuuut... / ring ring").
     * Played to the caller while the recipient is ringing.
     * Uses STREAM_MUSIC for clear speaker/emulator playback with STREAM_VOICE_CALL fallback.
     */
    @Synchronized
    fun startRingbackTone(context: Context) {
        if (audioPhase == OutgoingAudioPhase.ANSWERED) return
        if (audioPhase == OutgoingAudioPhase.RINGING_RINGBACK && ringbackToneGenerator != null) return
        stopConnectingTone()
        stopCallerTune()
        internalStopToneGenerator()

        audioPhase = OutgoingAudioPhase.RINGING_RINGBACK
        val gen = ++ringbackGeneration
        Log.i(TAG, "Starting outgoing supervisory ringback tone cadence (ring ring)")

        toneExecutor.execute {
            if (ringbackGeneration != gen || audioPhase != OutgoingAudioPhase.RINGING_RINGBACK) return@execute
            val tg = createToneGenerator(
                intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_RING),
                85,
                "Ringback"
            )
            if (ringbackGeneration == gen && audioPhase == OutgoingAudioPhase.RINGING_RINGBACK) {
                ringbackToneGenerator = tg
            } else {
                safeReleaseToneGenerator(tg)
            }
        }

        ringbackRunnable = object : Runnable {
            override fun run() {
                if (ringbackGeneration != gen || audioPhase != OutgoingAudioPhase.RINGING_RINGBACK) return
                toneExecutor.execute {
                    if (ringbackGeneration == gen && audioPhase == OutgoingAudioPhase.RINGING_RINGBACK) {
                        try {
                            // Play 1.6 second standard supervisory ring tone
                            ringbackToneGenerator?.startTone(ToneGenerator.TONE_SUP_RINGTONE, 1600)
                        } catch (e: Throwable) {
                            Log.w(TAG, "Ringback tone start error: ${e.message}")
                        }
                    }
                }

                // Standard telecom supervisory cycle: 1.6s ring + 2.2s silence = 3.8s cadence
                if (ringbackGeneration == gen && audioPhase == OutgoingAudioPhase.RINGING_RINGBACK) {
                    handler.postDelayed(this, 3800L)
                }
            }
        }
        ringbackRunnable?.let { handler.post(it) }
    }

    @Synchronized
    fun stopCallerTune() {
        try {
            callerTuneState.playerOrNull?.let { player ->
                if (player.isPlaying) {
                    try { player.stop() } catch (_: Exception) {}
                }
                try { player.release() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing caller tune player: ${e.message}")
        } finally {
            callerTuneState = CallerTuneLoadState.Empty
            if (audioPhase == OutgoingAudioPhase.RINGING_CALLER_TUNE) {
                audioPhase = OutgoingAudioPhase.RINGING_BUFFERING
            }
        }
    }

    /**
     * Stop all outgoing progress tones (connecting, ringback, caller tune).
     * Called when the call is answered, declined, or ended.
     */
    @Synchronized
    fun stopRingbackTone() {
        audioPhase = OutgoingAudioPhase.ANSWERED
        stopConnectingTone()
        stopCallerTune()
        internalStopToneGenerator()
    }

    private fun internalStopToneGenerator() {
        if (audioPhase == OutgoingAudioPhase.RINGING_RINGBACK) {
            audioPhase = OutgoingAudioPhase.IDLE
        }
        ringbackGeneration++
        ringbackRunnable?.let { handler.removeCallbacks(it) }
        ringbackRunnable = null
        Log.d(TAG, "Stopping outgoing ringback tone")
        val tg = ringbackToneGenerator
        ringbackToneGenerator = null
        if (tg != null) {
            toneExecutor.execute { safeReleaseToneGenerator(tg) }
        }
    }

    /**
     * Play standard telecom busy tone ("tu-tu-tu...") when the callee is on another call.
     */
    fun playBusyTone(context: Context) {
        resetAll()
        // Use STREAM_MUSIC/RING after call reset so ToneGenerator never stalls on closing STREAM_VOICE_CALL HAL
        playOneShotTone(
            streamOrder = intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_RING),
            volume = 90,
            toneType = ToneGenerator.TONE_SUP_BUSY,
            toneDurationMs = 1200,
            label = "busy"
        )
    }

    /**
     * Play a gentle in-ear call waiting pip when a second call arrives while already in a call.
     * Does not interrupt ongoing speech or play through loud speaker.
     */
    fun playCallWaitingBeep(context: Context) {
        playOneShotTone(
            streamOrder = intArrayOf(AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_MUSIC),
            volume = 70,
            toneType = ToneGenerator.TONE_SUP_CALL_WAITING,
            toneDurationMs = 250,
            label = "call waiting"
        )
    }

    /**
     * Play the professional Call Ended / Hangup tone (1 single crisp disconnect beep).
     */
    fun playCallEndedTone(context: Context) {
        resetAll()
        // Use STREAM_MUSIC/RING because resetAudioRouting() has already returned AudioManager to MODE_NORMAL;
        // opening STREAM_VOICE_CALL during voice HAL teardown triggers AudioTrack::stop timeouts/deadlocks.
        playOneShotTone(
            streamOrder = intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_RING),
            volume = 85,
            toneType = ToneGenerator.TONE_PROP_PROMPT,
            toneDurationMs = 220,
            label = "call ended"
        )
    }

    /**
     * Play the Call Hold tone when call is placed on hold.
     * Also starts a gentle 8-second periodic reminder chime.
     */
    fun playHoldTone(context: Context) {
        stopRingbackTone()
        stopHoldReminder()

        // 1. Initial double-chime for hold
        playOneShotTone(
            streamOrder = intArrayOf(AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_MUSIC),
            volume = 85,
            toneType = ToneGenerator.TONE_PROP_BEEP2,
            toneDurationMs = 220,
            label = "hold"
        )

        // 2. Periodic gentle reminder chime every 8 seconds (serialized on toneExecutor off Main thread)
        holdReminderRunnable = object : Runnable {
            override fun run() {
                playOneShotTone(
                    streamOrder = intArrayOf(AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_MUSIC),
                    volume = 60,
                    toneType = ToneGenerator.TONE_PROP_BEEP,
                    toneDurationMs = 80,
                    label = "hold reminder"
                )
                handler.postDelayed(this, 8000L)
            }
        }
        holdReminderRunnable?.let { handler.postDelayed(it, 8000L) }
    }

    /**
     * Play the Call Resume / Unhold tone when call is taken off hold.
     */
    fun playUnholdTone(context: Context) {
        stopHoldReminder()

        playOneShotTone(
            streamOrder = intArrayOf(AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_MUSIC),
            volume = 85,
            toneType = ToneGenerator.TONE_PROP_ACK,
            toneDurationMs = 250,
            label = "unhold"
        )
    }

    /**
     * Stop hold reminder ticker.
     */
    fun stopHoldReminder() {
        holdReminderRunnable?.let { handler.removeCallbacks(it) }
        holdReminderRunnable = null
    }

    /**
     * Reset all call sound effects (e.g. when app goes IDLE).
     */
    @Synchronized
    fun resetAll() {
        stopConnectingTone()
        stopCallerTune()
        internalStopToneGenerator()
        stopHoldReminder()
        audioPhase = OutgoingAudioPhase.IDLE
    }
}
