package com.example.webrtc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.data.model.CallStatus
import com.example.data.model.CallType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.Camera2Enumerator
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import org.webrtc.AudioSource
import org.webrtc.AudioTrack

/**
 * Owns WebRTC factory initialization, local audio/video track creation,
 * camera permission checks, and async teardown of stale capturers/sources.
 */
internal class CallMediaFactory(
    private val context: Context,
    private val eglBaseContext: EglBase.Context,
    private val teardownScope: CoroutineScope,
    private val audioDspController: CallAudioDspController,
    private val stateProvider: () -> WebRtcState,
    private val stateUpdater: ((WebRtcState) -> WebRtcState) -> Unit
) {
    private val initLock = Any()
    @Volatile
    private var isInitialized = false

    var peerConnectionFactory: PeerConnectionFactory? = null
        private set
    var audioDeviceModule: JavaAudioDeviceModule? = null
        private set
    var audioSource: AudioSource? = null
    var localAudioTrack: AudioTrack? = null
    var videoCapturer: VideoCapturer? = null
    var videoSource: VideoSource? = null
    var surfaceTextureHelper: SurfaceTextureHelper? = null

    fun ensureInitialized() {
        if (isInitialized && peerConnectionFactory != null) return
        synchronized(initLock) {
            if (isInitialized && peerConnectionFactory != null) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context)
                    .setFieldTrials("WebRTC-Audio-Red-For-Opus/Disabled/")
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            val adm = audioDspController.createAudioDeviceModule()
            audioDeviceModule = adm
            peerConnectionFactory = PeerConnectionFactory.builder()
                .setOptions(PeerConnectionFactory.Options())
                .setAudioDeviceModule(adm)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBaseContext))
                .createPeerConnectionFactory()
            isInitialized = (peerConnectionFactory != null)
        }
    }

    fun hasCameraPermission(): Boolean {
        return try {
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun createAudioTrack() {
        val factory = peerConnectionFactory ?: return
        try { localAudioTrack?.setEnabled(false) } catch (_: Exception) {}
        try { localAudioTrack?.dispose() } catch (_: Exception) {}
        localAudioTrack = null
        try { audioSource?.dispose() } catch (_: Exception) {}
        audioSource = null

        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("echoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googDAEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAudioMirroring", "false"))
        }
        audioSource = factory.createAudioSource(audioConstraints)
        localAudioTrack = factory.createAudioTrack("ARDAMSa0", audioSource)
        val st = stateProvider()
        localAudioTrack?.setEnabled(st.callStatus == CallStatus.ANSWERED && !st.isMuted && !st.isOnHold)
    }

    fun createVideoTrack(peerConnection: PeerConnection?, startCaptureNow: Boolean = true) {
        val factory = peerConnectionFactory ?: return
        if (!hasCameraPermission()) {
            Log.w("CallMediaFactory", "Skipping createVideoTrack: CAMERA permission not yet granted")
            return
        }
        val existingTrack = stateProvider().localVideoTrack
        if (existingTrack != null && videoCapturer != null && videoSource != null && surfaceTextureHelper != null) {
            if (startCaptureNow) {
                startVideoCaptureIfNeeded()
            } else {
                try { existingTrack.setEnabled(false) } catch (_: Throwable) {}
            }
            return
        }

        val prevCapturer = videoCapturer
        val prevSource = videoSource
        val prevHelper = surfaceTextureHelper
        val prevTrack = stateProvider().localVideoTrack
        if (prevCapturer != null || prevSource != null || prevHelper != null || prevTrack != null) {
            videoCapturer = null
            videoSource = null
            surfaceTextureHelper = null
            try { prevTrack?.setEnabled(false) } catch (_: Throwable) {}
            try {
                peerConnection?.senders?.filter { it.track() == prevTrack }?.forEach { sender ->
                    sender.setTrack(null, false)
                }
            } catch (_: Throwable) {}
            stateUpdater { it.copy(localVideoTrack = null) }
            teardownScope.launch {
                delay(120)
                try { prevCapturer?.stopCapture() } catch (_: Throwable) {}
                try { prevCapturer?.dispose() } catch (_: Throwable) {}
                try { prevTrack?.dispose() } catch (_: Throwable) {}
                try { prevSource?.dispose() } catch (_: Throwable) {}
                try { prevHelper?.dispose() } catch (_: Throwable) {}
            }
        }

        try {
            val enumerator = Camera2Enumerator(context)
            val deviceNames = enumerator.deviceNames
            val cameraDeviceName = deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
                ?: deviceNames.firstOrNull { enumerator.isBackFacing(it) }
                ?: return
            val capturer = enumerator.createCapturer(cameraDeviceName, null)
            videoCapturer = capturer
            if (capturer != null) {
                surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBaseContext)
                videoSource = factory.createVideoSource(capturer.isScreencast)
                capturer.initialize(surfaceTextureHelper, context, videoSource?.capturerObserver)
                if (startCaptureNow) {
                    try { capturer.startCapture(1280, 720, 30) } catch (_: Exception) {}
                }
                val videoTrack = factory.createVideoTrack("ARDAMSv0", videoSource)
                videoTrack?.setEnabled(startCaptureNow)
                stateUpdater { it.copy(localVideoTrack = videoTrack) }
            } else {
                Log.w("CallMediaFactory", "createCapturer returned null for $cameraDeviceName")
            }
        } catch (e: Throwable) {
            Log.e("CallMediaFactory", "Failed to create video track safely: ${e.message}", e)
        }
    }

    fun startVideoCaptureIfNeeded() {
        if (!hasCameraPermission()) return
        try {
            videoCapturer?.startCapture(1280, 720, 30)
            stateProvider().localVideoTrack?.setEnabled(true)
        } catch (_: Exception) {}
    }

    fun ensureLocalVideoTrackReady(
        peerConnection: PeerConnection?,
        attachVideoTrack: (PeerConnection, VideoTrack) -> Unit
    ) {
        val st = stateProvider()
        if (!hasCameraPermission() || st.callType != CallType.VIDEO) return
        if (st.localVideoTrack == null) {
            createVideoTrack(peerConnection, startCaptureNow = st.isCameraOn)
            val track = stateProvider().localVideoTrack
            if (peerConnection != null && track != null) {
                val hasExistingVideoTransceiver = try {
                    peerConnection.transceivers.any {
                        it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO && !it.isStopped
                    }
                } catch (_: Throwable) {
                    false
                }
                if (st.isCaller || hasExistingVideoTransceiver) {
                    attachVideoTrack(peerConnection, track)
                    audioDspController.adaptVideoQuality(peerConnection, st.networkQualityBars)
                }
            }
        } else if (st.isCameraOn) {
            startVideoCaptureIfNeeded()
        }
    }
}
