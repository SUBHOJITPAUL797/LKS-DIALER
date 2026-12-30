package com.example.webrtc

import android.util.Log
import com.example.data.model.CallDto
import com.example.data.model.CallStatus
import com.example.data.model.CallType
import com.example.util.logging.LksLogger
import com.google.firebase.firestore.DocumentSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.webrtc.PeerConnection
import org.webrtc.RTCStats
import org.webrtc.RTCStatsCollectorCallback
import org.webrtc.RTCStatsReport

/**
 * Monitors live WebRTC media stats, classifies the active ICE path
 * (`DIRECT_LAN`, `DIRECT_P2P`, or `RELAY_BACKUP`), adapts Opus/video bitrates,
 * triggers safe ICE restarts on sustained silent dead-air, and double-checks
 * remote hangup on unexpected transport disconnects.
 */
internal class CallQualityMonitor(
    private val scope: CoroutineScope,
    private val callSession: ActiveCallSessionContext,
    private val audioDspController: CallAudioDspController,
    private val audioRouteManager: AudioRouteManager,
    private val restClient: CallFirestoreRestClient,
    private val stateProvider: () -> WebRtcState,
    private val stateUpdater: ((WebRtcState) -> WebRtcState) -> Unit,
    private val peerConnectionProvider: () -> PeerConnection?,
    private val isIceConnected: () -> Boolean,
    private val isCallTerminated: (String) -> Boolean,
    private val hasActiveTimer: () -> Boolean,
    private val startCallTimer: () -> Unit,
    private val lastIceRestartTriggerMsProvider: () -> Long,
    private val onTriggerIceRestart: (callId: String, isCaller: Boolean) -> Unit,
    private val onRemoteHangupRecovered: (call: CallDto, doc: DocumentSnapshot?, isCaller: Boolean) -> Unit
) {
    fun verifyRemoteHangupOnTransportDisconnect(callId: String, isCaller: Boolean) {
        if (callId.isBlank() || isCallTerminated(callId)) return
        scope.launch(Dispatchers.IO) {
            for (waitMs in longArrayOf(0L, 350L, 900L)) {
                if (waitMs > 0L) delay(waitMs)
                val st = stateProvider()
                if (st.activeCall?.callId != callId ||
                    st.callStatus == CallStatus.IDLE ||
                    st.callStatus == CallStatus.ENDED ||
                    st.callStatus == CallStatus.DECLINED ||
                    isCallTerminated(callId)
                ) {
                    return@launch
                }
                val (remoteCall, remoteDoc) = try {
                    restClient.fetchCallDocRaceServerAndRest(callId = callId, timeoutMs = 1400L) { dto ->
                        dto.status == CallStatus.ENDED ||
                            dto.status == CallStatus.DECLINED ||
                            dto.status == CallStatus.MISSED
                    }
                } catch (_: Exception) {
                    null to null
                }
                if (remoteCall != null && (
                        remoteCall.status == CallStatus.ENDED ||
                            remoteCall.status == CallStatus.DECLINED ||
                            remoteCall.status == CallStatus.MISSED
                        )
                ) {
                    Log.i("CallQualityMonitor", "Peer ended call $callId (${remoteCall.status}) — ending immediately")
                    LksLogger.selfHealEvent(
                        subsystem = "CALL_ENGINE",
                        actionName = "REMOTE_HANGUP_RECOVERED_ON_DISCONNECT",
                        details = mapOf("callId" to callId, "remoteStatus" to remoteCall.status.name, "waitMs" to waitMs)
                    )
                    withContext(Dispatchers.Main) {
                        onRemoteHangupRecovered(remoteCall, remoteDoc, isCaller)
                    }
                    return@launch
                }
            }
        }
    }

    fun sampleOnce() {
        val pc = peerConnectionProvider() ?: return
        try {
            pc.getStats(object : RTCStatsCollectorCallback {
                override fun onStatsDelivered(report: RTCStatsReport?) {
                    if (report == null) return
                    processStatsReport(report)
                }
            })
        } catch (_: Exception) {}
    }

    private fun processStatsReport(report: RTCStatsReport) {
        var selectedPairRttMs = -1.0
        var nominatedPairRttMs = -1.0
        var fallbackWritableRttMs = -1.0
        var fallbackSucceededRttMs = -1.0
        var remoteInboundRttMs = -1.0
        var selectedPairId: String? = null
        var activePair: RTCStats? = null
        var nominatedPair: RTCStats? = null
        var writablePair: RTCStats? = null
        var succeededPair: RTCStats? = null
        var audioPacketsLost = 0L
        var audioPacketsReceived = 0L
        var totalPacketsReceived = 0L
        var audioJitterMs = 0.0
        var remoteAudioLossFraction = -1.0
        var remoteAudioPacketsLost = 0L
        var outboundAudioPacketsSent = 0L
        var inboundAudioBytesReceived = 0L
        var outboundAudioBytesSent = 0L
        var detectedAudioCodec = stateProvider().audioCodecName.ifBlank { "Opus" }

        for (stat in report.statsMap.values) {
            if (stat.type == "transport") {
                val selId = stat.members["selectedCandidatePairId"]?.toString()?.ifBlank { null }
                if (selId != null) selectedPairId = selId
            }
        }

        for (stat in report.statsMap.values) {
            when (stat.type) {
                "codec" -> {
                    val mimeType = stat.members["mimeType"]?.toString()?.trim() ?: ""
                    if (mimeType.startsWith("audio/", ignoreCase = true)) {
                        val rawCodec = mimeType.substringAfter("/").trim()
                        if (rawCodec.isNotBlank()) {
                            detectedAudioCodec = if (rawCodec.equals("opus", ignoreCase = true)) "Opus" else rawCodec.uppercase()
                        }
                    }
                }
                "candidate-pair" -> {
                    val isSelected = selectedPairId != null && stat.id == selectedPairId
                    val isNominated = stat.members["nominated"] == true
                    val isWritable = stat.members["writable"] == true
                    val isSucceeded = stat.members["state"] == "succeeded"
                    when {
                        isSelected -> activePair = stat
                        isNominated && nominatedPair == null -> nominatedPair = stat
                        isWritable && writablePair == null -> writablePair = stat
                        isSucceeded && succeededPair == null -> succeededPair = stat
                    }
                    val currentRtt = (stat.members["currentRoundTripTime"] as? Number)?.toDouble()
                    if (currentRtt != null && currentRtt > 0.0) {
                        val ms = currentRtt * 1000.0
                        when {
                            isSelected -> selectedPairRttMs = ms
                            isNominated -> nominatedPairRttMs = ms
                            isWritable && fallbackWritableRttMs < 0.0 -> fallbackWritableRttMs = ms
                            isSucceeded && fallbackSucceededRttMs < 0.0 -> fallbackSucceededRttMs = ms
                        }
                    }
                }
                "inbound-rtp" -> {
                    val kind = (stat.members["kind"] ?: stat.members["mediaType"])?.toString()
                    val lost = ((stat.members["packetsLost"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
                    val received = ((stat.members["packetsReceived"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
                    totalPacketsReceived += received
                    if (kind == null || kind == "audio") {
                        audioPacketsLost += lost
                        audioPacketsReceived += received
                        inboundAudioBytesReceived += ((stat.members["bytesReceived"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
                        val jitterSec = (stat.members["jitter"] as? Number)?.toDouble()
                        if (jitterSec != null && jitterSec >= 0.0) {
                            audioJitterMs = maxOf(audioJitterMs, jitterSec * 1000.0)
                        }
                    }
                }
                "remote-inbound-rtp" -> {
                    val kind = (stat.members["kind"] ?: stat.members["mediaType"])?.toString()
                    if (kind == null || kind == "audio") {
                        val fraction = (stat.members["fractionLost"] as? Number)?.toDouble()
                        if (fraction != null && fraction in 0.0..1.0) {
                            remoteAudioLossFraction = maxOf(remoteAudioLossFraction, fraction * 100.0)
                        }
                        val rRtt = (stat.members["roundTripTime"] as? Number)?.toDouble()
                        if (rRtt != null && rRtt > 0.0) {
                            remoteInboundRttMs = if (remoteInboundRttMs < 0.0) rRtt * 1000.0 else minOf(remoteInboundRttMs, rRtt * 1000.0)
                        }
                        remoteAudioPacketsLost += ((stat.members["packetsLost"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
                        val rJitterSec = (stat.members["jitter"] as? Number)?.toDouble()
                        if (audioJitterMs <= 0.0 && rJitterSec != null && rJitterSec >= 0.0) {
                            audioJitterMs = rJitterSec * 1000.0
                        }
                    }
                }
                "outbound-rtp" -> {
                    val kind = (stat.members["kind"] ?: stat.members["mediaType"])?.toString()
                    if (kind == null || kind == "audio") {
                        outboundAudioPacketsSent += ((stat.members["packetsSent"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
                        outboundAudioBytesSent += ((stat.members["bytesSent"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
                    }
                }
            }
        }

        val rttMs = when {
            selectedPairRttMs > 0.0 -> selectedPairRttMs
            nominatedPairRttMs > 0.0 -> nominatedPairRttMs
            fallbackWritableRttMs > 0.0 -> fallbackWritableRttMs
            remoteInboundRttMs > 0.0 -> remoteInboundRttMs
            else -> fallbackSucceededRttMs
        }
        val measuredRttMs = if (rttMs > 0.0) rttMs else if (callSession.smoothedRttMs > 0.0) callSession.smoothedRttMs else 80.0

        val prevReceived = callSession.lastStatsPacketsReceived
        val prevLost = callSession.lastStatsPacketsLost
        val prevRemoteLost = callSession.lastRemotePacketsLost
        val prevSent = callSession.lastOutboundPacketsSent
        val countersReset = !callSession.hasSeededStatsBaseline ||
            audioPacketsReceived < prevReceived ||
            outboundAudioPacketsSent < prevSent

        callSession.lastStatsPacketsReceived = audioPacketsReceived
        callSession.lastStatsPacketsLost = audioPacketsLost
        callSession.lastRemotePacketsLost = remoteAudioPacketsLost
        callSession.lastOutboundPacketsSent = outboundAudioPacketsSent

        val deltaReceived: Long
        val downlinkLossRate: Double
        val uplinkLossRate: Double
        if (countersReset) {
            callSession.hasSeededStatsBaseline = true
            if (remoteAudioLossFraction >= 0.0) callSession.lastAppliedRemoteFractionLost = remoteAudioLossFraction
            deltaReceived = 0L
            downlinkLossRate = 0.0
            uplinkLossRate = 0.0
        } else {
            deltaReceived = (audioPacketsReceived - prevReceived).coerceAtLeast(0L)
            val deltaLost = (audioPacketsLost - prevLost).coerceAtLeast(0L)
            val windowTotal = deltaReceived + deltaLost
            downlinkLossRate = if (windowTotal >= 15L) {
                ((deltaLost.toDouble() / windowTotal) * 100.0).coerceIn(0.0, 100.0)
            } else 0.0

            val deltaRemoteLost = (remoteAudioPacketsLost - prevRemoteLost).coerceAtLeast(0L)
            val deltaSent = (outboundAudioPacketsSent - prevSent).coerceAtLeast(0L)
            val prevFraction = callSession.lastAppliedRemoteFractionLost
            val hasFreshFractionReport = remoteAudioLossFraction >= 0.0 &&
                kotlin.math.abs(remoteAudioLossFraction - prevFraction) > 0.01
            if (remoteAudioLossFraction >= 0.0) callSession.lastAppliedRemoteFractionLost = remoteAudioLossFraction
            uplinkLossRate = when {
                deltaSent >= 20L && deltaRemoteLost > 0L ->
                    ((deltaRemoteLost.toDouble() / (deltaSent + deltaRemoteLost)) * 100.0).coerceIn(0.0, 100.0)
                deltaSent >= 20L && hasFreshFractionReport -> remoteAudioLossFraction
                else -> 0.0
            }
        }

        val instantLossRate = maxOf(downlinkLossRate, uplinkLossRate)
        val smoothedRtt = if (callSession.smoothedRttMs < 0.0) measuredRttMs else callSession.smoothedRttMs * 0.55 + measuredRttMs * 0.45
        val smoothedLoss = if (callSession.smoothedLossRate < 0.0) instantLossRate else callSession.smoothedLossRate * 0.50 + instantLossRate * 0.50
        val smoothedJitter = if (callSession.smoothedJitterMs < 0.0) audioJitterMs else callSession.smoothedJitterMs * 0.55 + audioJitterMs * 0.45
        callSession.smoothedRttMs = smoothedRtt
        callSession.smoothedLossRate = smoothedLoss
        callSession.smoothedJitterMs = smoothedJitter

        val now = System.currentTimeMillis()
        if (callSession.iceRestartInFlight && (now - callSession.iceRestartStartedAtMs) >= 15_000L) {
            callSession.iceRestartInFlight = false
        }
        val stNow = stateProvider()
        val isIceConn = isIceConnected()
        val iceConnectedAgeMs = if (callSession.iceConnectedAtMs > 0L) now - callSession.iceConnectedAtMs else stNow.callDurationSeconds * 1000L

        if (stNow.callStatus == CallStatus.ANSWERED && !stNow.isOnHold && deltaReceived > 0L) {
            if (stNow.connectionStatusText.contains("Connecting", ignoreCase = true)) {
                stateUpdater { it.copy(connectionStatusText = "Connected") }
            }
            if (!hasActiveTimer() || stNow.callStartedAtMillis == 0L) {
                startCallTimer()
            }
        }

        evaluateIceRestartIfDegraded(stNow, isIceConn, iceConnectedAgeMs, countersReset, deltaReceived, smoothedRtt, smoothedLoss, smoothedJitter, now)

        val isQualityWarmingUp = !isIceConn || iceConnectedAgeMs < 3_500L || callSession.iceRestartInFlight || (rttMs < 0.0 && totalPacketsReceived < 5L)
        val assessment = IceTurnConfigManager.assessCallQuality(
            smoothedRttMs = smoothedRtt,
            smoothedLossPercent = smoothedLoss,
            smoothedJitterMs = smoothedJitter,
            isVideoCall = stNow.callType == CallType.VIDEO,
            previousConsecutiveWeakWindows = if (isQualityWarmingUp) 0 else callSession.consecutiveWeakWindows
        )
        callSession.consecutiveWeakWindows = if (isQualityWarmingUp) 0 else assessment.nextConsecutiveWeakWindows
        val bars = if (isQualityWarmingUp && assessment.bars < 2) 2 else assessment.bars
        val badge = if (isQualityWarmingUp && assessment.bars < 2) "Fair Connection" else assessment.badge

        val prevStatsMs = callSession.lastStatsTimestampMs
        val elapsedStatsMs = if (prevStatsMs > 0L) (now - prevStatsMs).coerceAtLeast(1L) else 0L
        callSession.lastStatsTimestampMs = now
        val prevBytesSent = callSession.lastAudioBytesSent
        val prevBytesRecv = callSession.lastAudioBytesReceived
        callSession.lastAudioBytesSent = outboundAudioBytesSent
        callSession.lastAudioBytesReceived = inboundAudioBytesReceived
        val activeBytesDelta = maxOf(
            if (prevBytesSent > 0L && outboundAudioBytesSent >= prevBytesSent) outboundAudioBytesSent - prevBytesSent else 0L,
            if (prevBytesRecv > 0L && inboundAudioBytesReceived >= prevBytesRecv) inboundAudioBytesReceived - prevBytesRecv else 0L
        )
        val targetOpusKbps = if (audioDspController.isLowDataModeEnabled()) {
            if (bars >= 4) 18.0 else 12.0
        } else {
            when {
                bars >= 5 -> 32.0
                bars == 4 -> 28.0
                bars == 3 -> 24.0
                bars == 2 -> 18.0
                else -> 12.0
            }
        }
        val measuredBitrateKbps = when {
            elapsedStatsMs in 500L..10_000L && activeBytesDelta > 0L -> ((activeBytesDelta * 8.0) / elapsedStatsMs.toDouble()).coerceIn(8.0, 96.0)
            callSession.smoothedAudioBitrateKbps > 0.0 -> callSession.smoothedAudioBitrateKbps
            else -> targetOpusKbps
        }
        val smoothedBitrateKbps = if (callSession.smoothedAudioBitrateKbps < 0.0) {
            measuredBitrateKbps
        } else {
            callSession.smoothedAudioBitrateKbps * 0.55 + measuredBitrateKbps * 0.45
        }
        callSession.smoothedAudioBitrateKbps = smoothedBitrateKbps

        val chosenPair = activePair ?: nominatedPair ?: writablePair ?: succeededPair
        var connectionPathKind = stNow.connectionPath
        val icePathLabel = if (chosenPair != null) {
            val localCand = chosenPair.members["localCandidateId"]?.toString()?.let { report.statsMap[it] }
            val remoteCand = chosenPair.members["remoteCandidateId"]?.toString()?.let { report.statsMap[it] }
            val lType = localCand?.members?.get("candidateType")?.toString() ?: "?"
            val rType = remoteCand?.members?.get("candidateType")?.toString() ?: "?"
            val proto = (localCand?.members?.get("relayProtocol")
                ?: localCand?.members?.get("protocol")
                ?: remoteCand?.members?.get("protocol"))?.toString() ?: "?"
            connectionPathKind = IceTurnConfigManager.classifyIcePath(lType, rType)
            if (connectionPathKind.isNotBlank()) "$connectionPathKind:$lType/$rType($proto)" else "$lType/$rType($proto)"
        } else ""

        scope.launch(Dispatchers.Main) {
            val current = stateProvider()
            if (current.callStatus != CallStatus.ANSWERED) return@launch
            val oldBars = current.networkQualityBars
            val curRttInt = smoothedRtt.toInt().coerceAtLeast(1)
            val curJitterInt = smoothedJitter.toInt().coerceAtLeast(0)
            val curLossInt = smoothedLoss.toInt().coerceIn(0, 100)
            val curBitrateInt = smoothedBitrateKbps.toInt().coerceAtLeast(8)
            val curAudioRoute = current.selectedAudioDevice.name
            val curAudioMode = try { audioRouteManager.getAudioModeForLog() } catch (_: Throwable) { -99 }

            stateUpdater {
                it.copy(
                    networkQualityBars = bars,
                    callQualityBadge = badge,
                    roundTripTimeMs = curRttInt,
                    jitterMs = curJitterInt,
                    packetLossPercent = curLossInt,
                    audioBitrateKbps = curBitrateInt,
                    audioCodecName = detectedAudioCodec,
                    connectionPath = connectionPathKind
                )
            }

            current.activeCall?.callId?.takeIf { it.isNotBlank() }?.let { activeId ->
                LksLogger.mutateCallDiagnostic(activeId) { rec ->
                    if (bars < rec.minQualityBars) rec.minQualityBars = bars
                    rec.lastAudioBitrateKbps = curBitrateInt
                    rec.lastRttMs = curRttInt
                    if (curRttInt > rec.maxRttMs) rec.maxRttMs = curRttInt
                    if (curJitterInt > rec.maxJitterMs) rec.maxJitterMs = curJitterInt
                    if (curLossInt > rec.maxLossPct) rec.maxLossPct = curLossInt
                    rec.lastCodec = detectedAudioCodec
                    if (icePathLabel.isNotBlank()) rec.icePath = icePathLabel
                    rec.lastAudioRoute = curAudioRoute
                    rec.lastAudioMode = curAudioMode
                }
                val logNow = System.currentTimeMillis()
                val icePathChanged = icePathLabel.isNotBlank() && icePathLabel != callSession.lastLoggedIcePath
                if (icePathChanged || (logNow - callSession.lastStatsSnapshotLogAtMs) >= 10_000L) {
                    if (icePathLabel.isNotBlank()) callSession.lastLoggedIcePath = icePathLabel
                    callSession.lastStatsSnapshotLogAtMs = logNow
                    LksLogger.event(
                        "CALL_QUALITY",
                        "CALL_STATS_SNAPSHOT",
                        mapOf(
                            "callId" to activeId,
                            "bars" to bars,
                            "rttMs" to curRttInt,
                            "jitterMs" to curJitterInt,
                            "lossPct" to curLossInt,
                            "bitrateKbps" to curBitrateInt,
                            "codec" to detectedAudioCodec,
                            "icePath" to icePathLabel,
                            "audioRoute" to curAudioRoute,
                            "audioMode" to curAudioMode,
                            "muted" to current.isMuted,
                            "remoteMuted" to current.isRemoteMuted,
                            "onHold" to current.isOnHold,
                            "lowDataMode" to audioDspController.isLowDataModeEnabled()
                        )
                    )
                }
                if (oldBars != bars) {
                    val pc = peerConnectionProvider()
                    audioDspController.configureAudioSenderForHdVoice(pc, bars)
                    LksLogger.event(
                        "CALL_QUALITY",
                        "QUALITY_BAR_CHANGED",
                        mapOf(
                            "callId" to activeId,
                            "fromBars" to oldBars,
                            "toBars" to bars,
                            "rttMs" to curRttInt,
                            "lossPct" to curLossInt,
                            "jitterMs" to curJitterInt,
                            "bitrateKbps" to curBitrateInt,
                            "codec" to detectedAudioCodec,
                            "icePath" to icePathLabel,
                            "lowDataMode" to audioDspController.isLowDataModeEnabled()
                        )
                    )
                    if (current.callType == CallType.VIDEO) {
                        audioDspController.adaptVideoQuality(pc, bars)
                    }
                }
            }
        }
    }

    private fun evaluateIceRestartIfDegraded(
        st: WebRtcState,
        isIceConn: Boolean,
        iceConnectedAgeMs: Long,
        countersReset: Boolean,
        deltaReceived: Long,
        smoothedRtt: Double,
        smoothedLoss: Double,
        smoothedJitter: Double,
        now: Long
    ) {
        if (st.callStatus != CallStatus.ANSWERED || st.isOnHold || !isIceConn || callSession.iceRestartInFlight || iceConnectedAgeMs < 6_000L || countersReset) {
            callSession.consecutiveZeroInboundWindows = 0
            callSession.consecutiveSevereLossWindows = 0
            return
        }
        callSession.consecutiveZeroInboundWindows = if (deltaReceived == 0L && !st.isRemoteMuted) callSession.consecutiveZeroInboundWindows + 1 else 0
        val isSevere = (smoothedLoss >= 25.0) || (smoothedLoss >= 12.0 && smoothedRtt >= 1100.0) || (smoothedRtt >= 1800.0)
        callSession.consecutiveSevereLossWindows = if (isSevere) callSession.consecutiveSevereLossWindows + 1 else 0

        val lastTrigger = lastIceRestartTriggerMsProvider()
        val activeId = st.activeCall?.callId ?: return
        when (IceTurnConfigManager.evaluateQualityIceRestart(
            isAnswered = true,
            isOnHold = st.isOnHold,
            isRemoteMuted = st.isRemoteMuted,
            isIceConnected = isIceConn,
            iceConnectedAgeMs = iceConnectedAgeMs,
            iceRestartInFlight = callSession.iceRestartInFlight,
            msSinceLastIceRestart = if (lastTrigger > 0L) now - lastTrigger else -1L,
            iceRestartCountThisCall = callSession.iceRestartCountThisCall,
            consecutiveZeroInboundWindows = callSession.consecutiveZeroInboundWindows,
            consecutiveSevereLossWindows = callSession.consecutiveSevereLossWindows,
            smoothedRttMs = smoothedRtt,
            smoothedLossPercent = smoothedLoss
        )) {
            IceTurnConfigManager.QualityIceRestartReason.ZERO_INBOUND_RTP -> {
                callSession.consecutiveZeroInboundWindows = 0
                LksLogger.selfHealEvent("CALL_AUDIO_QUALITY", "ZERO_INBOUND_RTP_ICE_RECOVERY", mapOf("callId" to activeId, "rttMs" to smoothedRtt.toInt()))
                onTriggerIceRestart(activeId, st.isCaller)
            }
            IceTurnConfigManager.QualityIceRestartReason.SUSTAINED_LOSS -> {
                callSession.consecutiveSevereLossWindows = 0
                callSession.lastLossRecoveryRestartMs = now
                LksLogger.selfHealEvent(
                    "CALL_AUDIO_QUALITY",
                    "SUSTAINED_LOSS_ICE_RECOVERY",
                    mapOf("callId" to activeId, "lossPct" to smoothedLoss.toInt(), "rttMs" to smoothedRtt.toInt(), "jitterMs" to smoothedJitter.toInt())
                )
                onTriggerIceRestart(activeId, st.isCaller)
            }
            IceTurnConfigManager.QualityIceRestartReason.NONE -> {}
        }
    }
}
