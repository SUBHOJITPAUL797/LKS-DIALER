package com.example.webrtc

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import com.example.data.model.CallStatus
import com.example.util.CallAudioRecorder
import com.example.util.LksIncomingRingtonePlayer
import org.webrtc.PeerConnection
import org.webrtc.Priority
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Owns WebRTC audio DSP pipeline configuration, mic-off-during-ringing enforcement,
 * Opus adaptive bitrate tuning, video sender adaptation, and playout recording hooks.
 */
internal class CallAudioDspController(
    private val context: Context,
    private val stateProvider: () -> WebRtcState,
    private val onActiveAudioTrackStart: () -> Unit,
    private val onPreserveCallerAudioRoute: () -> Unit,
    private val onMicMuteRequested: (Boolean) -> Unit,
    private val onSpeakerMuteRequested: (Boolean) -> Unit,
    private val onLocalTrackEnabledRequested: (Boolean) -> Unit
) {
    private val voiceIsolationProcessor = StudioVoiceIsolationProcessor().apply {
        // Leave live mic PCM linear for WebRTC HW/SW AEC3 + NS2 so non-linear noise gating
        // cannot disturb echo-path convergence or chop quiet Bluetooth/handset syllables.
        isEnabled = false
    }

    fun isLowDataModeEnabled(): Boolean {
        return try {
            context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
                .getBoolean("low_data_mode", false)
        } catch (_: Exception) {
            false
        }
    }

    fun preferOpusAndEnableFec(sdp: String): String =
        IceTurnConfigManager.preferOpusAndEnableFec(
            sdp = sdp,
            maxAverageBitrateBps = if (isLowDataModeEnabled()) 18_000 else 32_000
        )

    fun createAudioDeviceModule(): JavaAudioDeviceModule {
        val isAecSupported = try {
            JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()
        } catch (_: Exception) {
            false
        }
        val isNsSupported = try {
            JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()
        } catch (_: Exception) {
            false
        }
        Log.i("CallAudioDsp", "Hardware AEC=$isAecSupported, NS=$isNsSupported (using SW NS2 for clean voice)")

        return JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(isAecSupported)
            .setUseHardwareNoiseSuppressor(false)
            .setUseLowLatency(false)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseStereoInput(false)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioRecordDataCallback { _, channelCount, sampleRate, byteBuffer ->
                if (voiceIsolationProcessor.isEnabled) {
                    try {
                        voiceIsolationProcessor.processInPlace(sampleRate, channelCount, byteBuffer)
                    } catch (_: Throwable) {}
                }
            }
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String?) {
                    Log.e("CallAudioDsp", "AudioRecord Init Error: $errorMessage")
                }
                override fun onWebRtcAudioRecordStartError(
                    errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                    errorMessage: String?
                ) {
                    Log.e("CallAudioDsp", "AudioRecord Start Error: $errorCode - $errorMessage")
                }
                override fun onWebRtcAudioRecordError(errorMessage: String?) {
                    Log.e("CallAudioDsp", "AudioRecord Runtime Error: $errorMessage")
                }
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(errorMessage: String?) {
                    Log.e("CallAudioDsp", "AudioTrack Init Error: $errorMessage")
                }
                override fun onWebRtcAudioTrackStartError(
                    errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode?,
                    errorMessage: String?
                ) {
                    Log.e("CallAudioDsp", "AudioTrack Start Error: $errorCode - $errorMessage")
                }
                override fun onWebRtcAudioTrackError(errorMessage: String?) {
                    Log.e("CallAudioDsp", "AudioTrack Runtime Error: $errorMessage")
                }
            })
            .setAudioRecordStateCallback(object : JavaAudioDeviceModule.AudioRecordStateCallback {
                override fun onWebRtcAudioRecordStart() {
                    voiceIsolationProcessor.reset()
                    val st = stateProvider()
                    val micAllowed = st.callStatus == CallStatus.ANSWERED &&
                        !st.isOnHold &&
                        !LksIncomingRingtonePlayer.isRinging
                    if (!micAllowed) {
                        onMicMuteRequested(true)
                        onLocalTrackEnabledRequested(false)
                    } else {
                        onMicMuteRequested(st.isMuted)
                        onLocalTrackEnabledRequested(!st.isMuted)
                    }
                    Log.i("CallAudioDsp", "AudioRecord started (micAllowed=$micAllowed, admAEC=$isAecSupported, swNS=true)")
                }
                override fun onWebRtcAudioRecordStop() {
                    Log.i("CallAudioDsp", "AudioRecord stopped")
                }
            })
            .setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                override fun onWebRtcAudioTrackStart() {
                    val st = stateProvider()
                    val isCalleeRinging = (!st.isCaller && st.callStatus == CallStatus.RINGING) ||
                        LksIncomingRingtonePlayer.isRinging
                    if (isCalleeRinging) {
                        Log.i("CallAudioDsp", "AudioTrack started during incoming RINGING — keeping muted & preserving ringtone speaker")
                        onSpeakerMuteRequested(true)
                        onMicMuteRequested(true)
                        try {
                            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                            LksIncomingRingtonePlayer.forceSpeakerForRingtone(am)
                        } catch (_: Exception) {}
                        return
                    }
                    if (st.isCaller && (st.callStatus == CallStatus.CALLING || st.callStatus == CallStatus.RINGING)) {
                        Log.i("CallAudioDsp", "AudioTrack started during outgoing RINGING — muting early track (${st.selectedAudioDevice})")
                        onSpeakerMuteRequested(true)
                        onMicMuteRequested(true)
                        onPreserveCallerAudioRoute()
                        return
                    }
                    onActiveAudioTrackStart()
                }
                override fun onWebRtcAudioTrackStop() {
                    Log.i("CallAudioDsp", "AudioTrack stopped")
                }
            })
            .setSamplesReadyCallback { audioSamples ->
                try {
                    val recorder = CallAudioRecorder.getInstance(context)
                    if (recorder.isRecording.value) {
                        recorder.onLocalPcmSamples(
                            audioSamples.sampleRate,
                            audioSamples.channelCount,
                            audioSamples.data
                        )
                    }
                } catch (_: Exception) {}
            }
            .createAudioDeviceModule()
    }

    /**
     * Configures the WebRTC RTP audio sender for WhatsApp-class 48kHz Opus + in-band FEC
     * (32 kbps ceiling on strong networks, scaling down to 12 kbps on weak links,
     * or capped at 18/12 kbps when Low Data Mode is enabled).
     */
    fun configureAudioSenderForHdVoice(pc: PeerConnection?, qualityBars: Int = 5) {
        val activePc = pc ?: return
        try {
            val audioSender = activePc.senders.find { it.track()?.kind() == "audio" } ?: return
            val params = audioSender.parameters ?: return
            if (params.encodings.isEmpty()) return
            val encoding = params.encodings[0]
            encoding.bitratePriority = 4.0
            encoding.networkPriority = Priority.HIGH
            encoding.adaptiveAudioPacketTime = false
            encoding.maxBitrateBps = if (isLowDataModeEnabled()) {
                if (qualityBars >= 4) 18_000 else 12_000
            } else {
                when (qualityBars) {
                    5 -> 32_000
                    4 -> 28_000
                    3 -> 24_000
                    2 -> 18_000
                    else -> 12_000
                }
            }
            audioSender.parameters = params
        } catch (e: Exception) {
            Log.d("CallAudioDsp", "Non-fatal audio sender parameter tune: ${e.message}")
        }
    }

    fun adaptVideoQuality(pc: PeerConnection?, qualityBars: Int) {
        val activePc = pc ?: return
        try {
            val videoSender = activePc.senders.find { it.track() is VideoTrack } ?: return
            val params = videoSender.parameters
            if (params.encodings.isNotEmpty()) {
                val encoding = params.encodings[0]
                val (maxBitrate, maxFps, scaleDown) = when (qualityBars) {
                    5 -> Triple(2_500_000, 30, 1.0)
                    4 -> Triple(1_600_000, 30, 1.0)
                    3 -> Triple(900_000, 24, 1.25)
                    2 -> Triple(350_000, 15, 2.0)
                    else -> Triple(140_000, 12, 3.0)
                }
                encoding.maxBitrateBps = maxBitrate
                encoding.maxFramerate = maxFps
                encoding.scaleResolutionDownBy = scaleDown
                encoding.bitratePriority = 1.0
                encoding.networkPriority = if (qualityBars <= 2) Priority.LOW else Priority.MEDIUM
                videoSender.parameters = params
                Log.d("CallAudioDsp", "Adaptive Video: bars=$qualityBars bitrate=$maxBitrate fps=$maxFps scale=$scaleDown")
            }
        } catch (e: Exception) {
            Log.w("CallAudioDsp", "Failed to adapt video quality: ${e.message}")
        }
    }

    /**
     * Hooks WebRTC's internal WebRtcAudioTrack only while call recording is active,
     * keeping normal voice playout untouched and zero-overhead.
     */
    fun hookWebRtcAudioTrackPlayout(audioDeviceModule: JavaAudioDeviceModule?) {
        try {
            val recorder = CallAudioRecorder.getInstance(context)
            if (!recorder.isRecording.value) return
            val adm = audioDeviceModule ?: return
            val audioOutputField = JavaAudioDeviceModule::class.java.getDeclaredField("audioOutput").apply {
                isAccessible = true
            }
            val webRtcAudioTrack = audioOutputField.get(adm) ?: return
            val audioTrackField = webRtcAudioTrack.javaClass.getDeclaredField("audioTrack").apply {
                isAccessible = true
            }
            val origTrack = audioTrackField.get(webRtcAudioTrack) as? android.media.AudioTrack ?: return
            if (origTrack !is RecordingAudioTrackWrapper) {
                audioTrackField.set(webRtcAudioTrack, RecordingAudioTrackWrapper(origTrack, context))
                Log.i("CallAudioDsp", "Hooked WebRtcAudioTrack playout for call recording")
            }
        } catch (e: Throwable) {
            Log.w("CallAudioDsp", "Could not hook WebRtcAudioTrack playout: ${e.message}")
        }
    }

    fun toggleCallRecording(audioDeviceModule: JavaAudioDeviceModule?): Boolean {
        val active = stateProvider().activeCall ?: return false
        val recorder = CallAudioRecorder.getInstance(context)
        return if (recorder.isRecording.value) {
            recorder.stopRecording(active.callId)
            false
        } else {
            recorder.startRecording(
                callId = active.callId,
                otherPartyName = active.calleeName.ifBlank { active.callerName },
                otherPartyNumber = active.calleeNumber.ifBlank { active.callerNumber }
            )
            hookWebRtcAudioTrackPlayout(audioDeviceModule)
            true
        }
    }
}
