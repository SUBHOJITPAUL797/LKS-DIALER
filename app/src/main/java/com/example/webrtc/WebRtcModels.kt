package com.example.webrtc

import com.example.data.model.CallDto
import com.example.data.model.CallStatus
import com.example.data.model.CallType
import org.webrtc.IceCandidate
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

enum class CallHoldPhase {
    ACTIVE,
    LOCAL_HOLD,
    CELLULAR_HOLD,
    REMOTE_HOLD
}

enum class VideoUpgradePhase {
    NONE,
    OUTGOING_REQUESTED,
    INCOMING_REQUESTED,
    ACCEPTED,
    DECLINED
}

data class WebRtcState(
    val activeCall: CallDto? = null,
    val callStatus: CallStatus = CallStatus.IDLE,
    val callType: CallType = CallType.AUDIO,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val selectedAudioDevice: AudioDeviceType = AudioDeviceType.EARPIECE,
    val activeAudioDeviceName: String = "Earpiece",
    val availableAudioDevices: List<AudioDeviceOption> = emptyList(),
    val isCameraOn: Boolean = true,
    val isFrontCamera: Boolean = true,
    val callDurationSeconds: Int = 0,
    val callStartedAtMillis: Long = 0L,
    val networkQualityBars: Int = 5,
    val callQualityBadge: String = "Connecting...",
    val roundTripTimeMs: Int = 0,
    val jitterMs: Int = 0,
    val packetLossPercent: Int = 0,
    val audioBitrateKbps: Int = 64,
    val audioCodecName: String = "Opus",
    val connectionStatusText: String = "Idle",
    val localVideoTrack: VideoTrack? = null,
    val remoteVideoTrack: VideoTrack? = null,
    val isRemoteMuted: Boolean = false,
    val isRemoteCameraOn: Boolean = true,
    val videoUpgradePhase: VideoUpgradePhase = VideoUpgradePhase.NONE,
    val holdPhase: CallHoldPhase = CallHoldPhase.ACTIVE,
    val isCaller: Boolean = false,
    val activeCallerTuneTitle: String? = null
) {
    val isVideoUpgradeRequested: Boolean
        get() = videoUpgradePhase == VideoUpgradePhase.INCOMING_REQUESTED

    val didIRequestVideoUpgrade: Boolean
        get() = videoUpgradePhase == VideoUpgradePhase.OUTGOING_REQUESTED

    val isOnHold: Boolean
        get() = holdPhase != CallHoldPhase.ACTIVE

    val isHeldLocally: Boolean
        get() = holdPhase == CallHoldPhase.LOCAL_HOLD || holdPhase == CallHoldPhase.CELLULAR_HOLD
}

internal enum class OfferPushPhase {
    IDLE,
    FALLBACK_SENT,
    OFFER_SENT
}

internal enum class CameraSwitchPhase {
    IDLE,
    SWITCHING
}

internal data class IncomingCallerMeta(
    val callerNumber: String = "",
    val callerName: String = "",
    val callType: String = "AUDIO",
    val callerFcmToken: String = "",
    val callerWebToken: String = ""
)

/**
 * Explicit cohesive per-call signaling, SDP, and ICE candidate state container.
 * Replacing/resetting `callSession` atomically clears all per-call transient state.
 */
internal class ActiveCallSessionContext(
    @Volatile var sessionId: String? = null
) {
    @Volatile var hasProcessedOffer: Boolean = false
    @Volatile var hasProcessedAnswer: Boolean = false
    @Volatile var lastProcessedOfferSdp: String? = null
    @Volatile var lastProcessedOfferIceUfrag: String? = null
    @Volatile var lastProcessedOfferHasVideo: Boolean = false
    @Volatile var lastProcessedAnswerSdp: String? = null
    @Volatile var lastProcessedAnswerIceUfrag: String? = null
    @Volatile var lastProcessedAnswerHasVideo: Boolean = false
    @Volatile var stalePreRestartAnswerSdp: String? = null
    @Volatile var stalePreRestartAnswerIceUfrag: String? = null
    @Volatile var lastLoggedUnmutedTrackKey: String? = null
    @Volatile var isDirectVideoCall: Boolean = false
    @Volatile var isVideoUpgradeInFlight: Boolean = false
    @Volatile var lastProcessedIceRestartTimestamp: Long = 0L
    @Volatile var prebuiltAnswerSdp: String? = null
    @Volatile var prebuiltCallId: String? = null
    @Volatile var preWarmedCallId: String? = null
    @Volatile var preWarmDone: Boolean = false
    @Volatile var cachedIncomingOfferSdp: String? = null
    @Volatile var lastLocalHoldToggleTime: Long = 0L
    @Volatile var lastLocalOptionToggleAtMs: Long = 0L
    @Volatile var lastVideoUpgradeActionAtMs: Long = 0L
    @Volatile var hasSeededStatsBaseline: Boolean = false
    @Volatile var lastStatsPacketsReceived: Long = 0L
    @Volatile var lastStatsPacketsLost: Long = 0L
    @Volatile var lastRemotePacketsLost: Long = 0L
    @Volatile var lastOutboundPacketsSent: Long = 0L
    @Volatile var lastAppliedRemoteFractionLost: Double = -1.0
    @Volatile var lastStatsTimestampMs: Long = 0L
    @Volatile var lastStatsSnapshotLogAtMs: Long = 0L
    @Volatile var lastLoggedIcePath: String = ""
    @Volatile var lastAudioBytesSent: Long = 0L
    @Volatile var lastAudioBytesReceived: Long = 0L
    @Volatile var smoothedRttMs: Double = -1.0
    @Volatile var smoothedLossRate: Double = -1.0
    @Volatile var smoothedJitterMs: Double = -1.0
    @Volatile var smoothedAudioBitrateKbps: Double = -1.0
    @Volatile var consecutiveWeakWindows: Int = 0
    @Volatile var consecutiveSevereLossWindows: Int = 0
    @Volatile var lastLossRecoveryRestartMs: Long = 0L
    @Volatile var consecutiveZeroInboundWindows: Int = 0
    @Volatile var iceRestartInFlight: Boolean = false
    @Volatile var iceRestartStartedAtMs: Long = 0L
    @Volatile var iceConnectedAtMs: Long = 0L
    @Volatile var iceRestartCountThisCall: Int = 0
    @Volatile var wasLocallyHeldBeforeCellular: Boolean = false
    @Volatile var lastAppliedTurnUsername: String? = null
    val sentIceCandidateHashes = ConcurrentHashMap.newKeySet<String>()
    val processedCandidateStrings = ConcurrentHashMap.newKeySet<String>()
    val localGatheredCandidates = CopyOnWriteArrayList<String>()
    val queuedRemoteIceCandidates = mutableListOf<IceCandidate>()

    fun reset(newSessionId: String? = null) {
        sessionId = newSessionId
        hasProcessedOffer = false
        hasProcessedAnswer = false
        lastProcessedOfferSdp = null
        lastProcessedOfferIceUfrag = null
        lastProcessedOfferHasVideo = false
        lastProcessedAnswerSdp = null
        lastProcessedAnswerIceUfrag = null
        lastProcessedAnswerHasVideo = false
        stalePreRestartAnswerSdp = null
        stalePreRestartAnswerIceUfrag = null
        lastLoggedUnmutedTrackKey = null
        isDirectVideoCall = false
        isVideoUpgradeInFlight = false
        lastProcessedIceRestartTimestamp = 0L
        prebuiltAnswerSdp = null
        prebuiltCallId = null
        preWarmedCallId = null
        preWarmDone = false
        cachedIncomingOfferSdp = null
        lastLocalHoldToggleTime = 0L
        lastLocalOptionToggleAtMs = 0L
        lastVideoUpgradeActionAtMs = 0L
        hasSeededStatsBaseline = false
        lastStatsPacketsReceived = 0L
        lastStatsPacketsLost = 0L
        lastRemotePacketsLost = 0L
        lastOutboundPacketsSent = 0L
        lastAppliedRemoteFractionLost = -1.0
        lastStatsTimestampMs = 0L
        lastStatsSnapshotLogAtMs = 0L
        lastLoggedIcePath = ""
        lastAudioBytesSent = 0L
        lastAudioBytesReceived = 0L
        smoothedRttMs = -1.0
        smoothedLossRate = -1.0
        smoothedJitterMs = -1.0
        smoothedAudioBitrateKbps = -1.0
        consecutiveWeakWindows = 0
        consecutiveSevereLossWindows = 0
        lastLossRecoveryRestartMs = 0L
        consecutiveZeroInboundWindows = 0
        iceRestartInFlight = false
        iceRestartStartedAtMs = 0L
        iceConnectedAtMs = 0L
        iceRestartCountThisCall = 0
        wasLocallyHeldBeforeCellular = false
        lastAppliedTurnUsername = null
        sentIceCandidateHashes.clear()
        processedCandidateStrings.clear()
        localGatheredCandidates.clear()
        synchronized(queuedRemoteIceCandidates) {
            queuedRemoteIceCandidates.clear()
        }
    }
}

internal open class SimpleSdpObserver : SdpObserver {
    override fun onCreateSuccess(desc: SessionDescription?) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(p0: String?) {}
    override fun onSetFailure(p0: String?) {}
}
