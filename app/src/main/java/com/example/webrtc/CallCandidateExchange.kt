package com.example.webrtc

import android.util.Log
import com.example.util.logging.LksLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages local ICE candidate coalescing (direct-P2P-first), Firestore/REST/push candidate
 * synchronization, remote candidate deduplication, and queued-candidate draining.
 */
internal class CallCandidateExchange(
    private val scope: CoroutineScope,
    private val callSession: ActiveCallSessionContext,
    private val restClient: CallFirestoreRestClient,
    private val peerDirectory: CallPeerDirectory,
    private val stateProvider: () -> WebRtcState,
    private val peerConnectionProvider: () -> PeerConnection?,
    private val sendPushCandidates: (
        targetNumber: String,
        myPhoneNumber: String,
        callTypeName: String,
        callId: String,
        fcmToken: String,
        webToken: String,
        candidatesStr: String
    ) -> Unit
) {
    private var coalescedSyncJob: Job? = null
    private val flushedDirectForCall = ConcurrentHashMap.newKeySet<String>()
    private val sentPushCandidatesByCall = ConcurrentHashMap<String, MutableSet<String>>()

    fun clearForCall(callId: String?) {
        coalescedSyncJob?.cancel()
        coalescedSyncJob = null
        if (!callId.isNullOrBlank()) {
            flushedDirectForCall.remove(callId)
            sentPushCandidatesByCall.remove(callId)
        }
    }

    fun clearAll() {
        coalescedSyncJob?.cancel()
        coalescedSyncJob = null
        flushedDirectForCall.clear()
        sentPushCandidatesByCall.clear()
    }

    fun markPushCandidatesSent(callId: String, candidates: Collection<String>) {
        if (callId.isBlank() || candidates.isEmpty()) return
        val sent = sentSetFor(callId)
        sent.addAll(candidates)
    }

    private fun sentSetFor(callId: String): MutableSet<String> {
        if (sentPushCandidatesByCall.size > 40) sentPushCandidatesByCall.clear()
        return sentPushCandidatesByCall.getOrPut(callId) {
            java.util.Collections.synchronizedSet(mutableSetOf())
        }
    }

    fun scheduleCoalescedCandidateSync(callId: String, isCaller: Boolean) {
        val hasDirectNow = callSession.localGatheredCandidates.any {
            it.contains("typ host") || it.contains("typ srflx")
        }
        val isFirstDirectFlush = hasDirectNow && flushedDirectForCall.add(callId)
        if (!isFirstDirectFlush && coalescedSyncJob?.isActive == true) return
        if (isFirstDirectFlush) coalescedSyncJob?.cancel()

        val batchDelayMs = if (isFirstDirectFlush) 15L else 75L
        coalescedSyncJob = scope.launch(Dispatchers.IO) {
            delay(batchDelayMs)
            val prioritized = callSession.localGatheredCandidates
                .sortedBy { IceTurnConfigManager.candidatePriorityRank(it) }
                .take(30)
            if (prioritized.isEmpty()) return@launch

            val fieldName = if (isCaller) "callerCandidates" else "calleeCandidates"
            restClient.patchCallDocViaRest(
                callId = callId,
                listFields = mapOf(fieldName to prioritized)
            )

            val hasImportant = prioritized.any { it.contains("typ srflx") || it.contains("typ relay") }
            if (hasImportant) {
                val sentSet = sentSetFor(callId)
                val unsentImportant = prioritized
                    .filter { (it.contains("typ srflx") || it.contains("typ relay")) && sentSet.add(it) }
                    .take(12)
                if (unsentImportant.isNotEmpty()) {
                    val batchedStr = unsentImportant.joinToString(";;;")
                    val activeCall = stateProvider().activeCall
                    val myPhoneNum = peerDirectory.getEffectivePhoneNumber()
                    if (isCaller) {
                        val calleeNum = activeCall?.calleeNumber ?: ""
                        if (calleeNum.isNotBlank()) {
                            val (tFcm, tWeb) = peerDirectory.resolveCalleeTokens(calleeNum, activeCall)
                            sendPushCandidates(
                                calleeNum,
                                myPhoneNum,
                                (activeCall?.callType ?: stateProvider().callType).name,
                                callId,
                                tFcm,
                                tWeb,
                                batchedStr
                            )
                        }
                    } else {
                        val callerNum = peerDirectory.resolveCallerNumberForCall(callId, activeCall?.callerNumber)
                        if (callerNum.isNotBlank()) {
                            val (tFcm, tWeb) = peerDirectory.resolveCallerTokensForCall(callId, callerNum, activeCall)
                            sendPushCandidates(
                                callerNum,
                                myPhoneNum,
                                (activeCall?.callType ?: stateProvider().callType).name,
                                callId,
                                tFcm,
                                tWeb,
                                batchedStr
                            )
                        }
                    }
                }
            }
        }
    }

    fun addCandidateDirect(compactStr: String) {
        if (compactStr.isBlank() || !callSession.processedCandidateStrings.add(compactStr)) return
        val parts = compactStr.split("|", limit = 3)
        if (parts.size != 3) return

        val activeCid = stateProvider().activeCall?.callId ?: callSession.sessionId ?: ""
        if (activeCid.isNotBlank()) {
            val isRelay = parts[2].contains("typ relay")
            LksLogger.mutateCallDiagnostic(activeCid) {
                it.remoteCandsCount += 1
                if (isRelay) it.remoteRelayCount += 1
            }
        }
        val lineIndex = parts[1].toIntOrNull() ?: 0
        val candidate = IceCandidate(parts[0], lineIndex, parts[2])
        val pc = peerConnectionProvider()
        if (pc != null && pc.remoteDescription != null) {
            Log.d("CallCandidateExchange", "Added remote candidate: mid=${parts[0]} sdp=${parts[2]}")
            pc.addIceCandidate(candidate)
        } else {
            synchronized(callSession.queuedRemoteIceCandidates) {
                callSession.queuedRemoteIceCandidates.add(candidate)
            }
            val pcNow = peerConnectionProvider()
            if (pcNow != null && pcNow.remoteDescription != null) {
                drainQueuedRemoteIceCandidates()
            }
        }
    }

    fun addCandidatesFromPush(candidatesStr: String) {
        if (candidatesStr.isBlank()) return
        for (item in candidatesStr.split(";;;")) {
            addCandidateDirect(item)
        }
    }

    fun drainQueuedRemoteIceCandidates() {
        val pc = peerConnectionProvider() ?: return
        synchronized(callSession.queuedRemoteIceCandidates) {
            if (callSession.queuedRemoteIceCandidates.isNotEmpty()) {
                Log.i("CallCandidateExchange", "Draining ${callSession.queuedRemoteIceCandidates.size} queued ICE candidates")
                for (candidate in callSession.queuedRemoteIceCandidates) {
                    pc.addIceCandidate(candidate)
                }
                callSession.queuedRemoteIceCandidates.clear()
            }
        }
    }
}
