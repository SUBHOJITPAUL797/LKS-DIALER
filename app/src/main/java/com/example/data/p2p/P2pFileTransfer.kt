package com.example.data.p2p

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import org.webrtc.*
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

enum class TransferMode { P2P, RELAY, CLOUD }
enum class TransferStatus { CONNECTING, TRANSFERRING, DONE, FAILED, CANCELLED }

enum class P2pSenderStage {
    INITIALIZING,
    OFFER_PUBLISHED,
    ANSWER_APPLIED,
    STREAMING,
    AWAITING_ACK,
    COMPLETED,
    CANCELLED,
    FAILED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == CANCELLED || this == FAILED
}

enum class P2pReceiverStage {
    AWAITING_OFFER,
    CONNECTING,
    RECEIVING,
    SENDER_COMPLETE_ANNOUNCED,
    FINALIZING,
    COMPLETED,
    CANCELLED,
    FAILED;

    val isTerminal: Boolean
        get() = this == FINALIZING || this == COMPLETED || this == CANCELLED || this == FAILED
}

data class FileTransferProgress(
    val messageId: String,
    val fileName: String,
    val totalBytes: Long,
    val transferredBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val mode: TransferMode = TransferMode.P2P,
    val status: TransferStatus = TransferStatus.CONNECTING,
    val isIncoming: Boolean = false
) {
    val percent: Int get() = if (totalBytes > 0) ((transferredBytes * 100) / totalBytes).toInt() else 0
    val speedMbps: Float get() = speedBytesPerSec / (1024f * 1024f)
    val etaSeconds: Long
        get() = if (speedBytesPerSec > 0 && totalBytes > transferredBytes)
            (totalBytes - transferredBytes) / speedBytesPerSec else 0L
}

/**
 * P2P file transfer engine using WebRTC DataChannel.
 *
 * Signaling uses a dedicated Firestore collection `p2p_transfers/{sessionId}`
 * (separate from chat inbox) for scalability.
 *
 * Protocol:
 *  - Text message 1: JSON header {type, messageId, fileName, totalBytes, totalChunks}
 *  - Binary messages 2..N: raw file chunks in order (16KB each)
 *  - Text message N+1: JSON FILE_COMPLETE {type, sessionId, totalBytes, totalChunks}
 *  - Response: JSON FILE_ACK {type, sessionId, status}
 *
 * Offline fallback is handled by the caller (ChatRepository).
 */
class P2pFileTransfer(private val context: Context) {

    companion object {
        private const val TAG = "P2pFileTransfer"
        internal const val CHUNK_SIZE = 64 * 1024            // 64 KB per DataChannel send (safe < 256 KB SCTP max, 4x fewer JNI calls)
        private const val BUFFER_HIGH_THRESHOLD = 4 * 1024 * 1024L // 4 MB high-water mark to saturate fast Wi-Fi/5G pipes
        private const val BUFFER_LOW_THRESHOLD = 1536 * 1024L      // 1.5 MB resume threshold
        private const val NO_ANSWER_TIMEOUT_MS = 8_000L      // 8s fast failover if peer is offline / didn't publish answerSdp
        private const val ICE_TIMEOUT_MS = 14_000L           // 14s total handshake timeout if answer arrived
        private const val PROGRESS_EMIT_INTERVAL_MS = 150L   // Throttle UI StateFlow progress updates to ~6-7 Hz
        private const val WAKELOCK_TIMEOUT_MS = 30 * 60 * 1000L // 30 minutes max for heavy files
        private const val COLLECTION = "p2p_transfers"

        @Volatile private var sharedFactory: PeerConnectionFactory? = null
        private val factoryLock = Any()

        private fun getOrCreateFactory(context: Context): PeerConnectionFactory {
            return sharedFactory ?: synchronized(factoryLock) {
                sharedFactory ?: run {
                    PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions
                            .builder(context.applicationContext)
                            .setEnableInternalTracer(false)
                            .createInitializationOptions()
                    )
                    val f = PeerConnectionFactory.builder()
                        .setOptions(PeerConnectionFactory.Options())
                        .createPeerConnectionFactory()
                    sharedFactory = f
                    f
                }
            }
        }

        private val STATIC_ICE_SERVERS: List<PeerConnection.IceServer> = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
            PeerConnection.IceServer.builder(
                listOf(
                    "turn:a.relay.metered.ca:80",
                    "turn:a.relay.metered.ca:443?transport=tcp"
                )
            ).setUsername("openrelayproject").setPassword("openrelayproject").createIceServer()
        )

        suspend fun getEffectiveIceServers(context: Context? = null): List<PeerConnection.IceServer> {
            // Fast path (0ms): use already-warmed ICE/TURN servers from WebRtcEngine without blocking on network
            val cachedEngineServers = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()?.getIceServers()
            if (!cachedEngineServers.isNullOrEmpty() && cachedEngineServers.any { srv ->
                    srv.urls.any { it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true) }
                }
            ) {
                return cachedEngineServers
            }
            if (context != null) {
                try {
                    val fresh = withTimeoutOrNull(1200L) {
                        com.example.webrtc.WebRtcEngine.getInstance(context).getFreshIceServers()
                    }
                    if (!fresh.isNullOrEmpty()) return fresh
                } catch (_: Exception) {}
            }
            if (!cachedEngineServers.isNullOrEmpty()) {
                return cachedEngineServers
            }
            return com.example.webrtc.WebRtcEngine.buildDefaultGlobalIceServers()
        }
    }

    private val firestore = FirebaseFirestore.getInstance()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val listeners = mutableListOf<ListenerRegistration>()

    @Volatile var senderStage: P2pSenderStage = P2pSenderStage.INITIALIZING
        private set
    @Volatile var receiverStage: P2pReceiverStage = P2pReceiverStage.AWAITING_OFFER
        private set

    private val isCancelled: Boolean
        get() = senderStage == P2pSenderStage.CANCELLED || receiverStage == P2pReceiverStage.CANCELLED

    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private fun acquireWakeLock(tag: String) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LKS:P2P:$tag")?.apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS) // 30 minutes max for heavy files
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire wake lock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
        wakeLock = null
    }

    // --- Helper: build RTCConfiguration ---
    private suspend fun buildRtcConfig(): PeerConnection.RTCConfiguration =
        PeerConnection.RTCConfiguration(getEffectiveIceServers(context)).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceCandidatePoolSize = 2
            pruneTurnPorts = true
        }

    private fun parseCompactCandidate(raw: String): IceCandidate? {
        val p1 = raw.indexOf('|')
        val p2 = if (p1 >= 0) raw.indexOf('|', p1 + 1) else -1
        if (p1 < 0 || p2 <= p1) return null
        val sdpMid = raw.substring(0, p1)
        val mLine = raw.substring(p1 + 1, p2).toIntOrNull() ?: 0
        val sdp = raw.substring(p2 + 1)
        if (sdp.isBlank()) return null
        return IceCandidate(sdpMid, mLine, sdp)
    }

    // --- Helper: coroutine SdpObserver wrappers ---
    private suspend fun PeerConnection.createOfferSuspend(): SessionDescription? =
        suspendCancellableCoroutine { cont ->
            createOffer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) { cont.resume(sdp) {} }
                override fun onCreateFailure(error: String?) {
                    Log.w(TAG, "createOffer failed: $error")
                    cont.resume(null) {}
                }
                override fun onSetSuccess() {}
                override fun onSetFailure(error: String?) {}
            }, MediaConstraints())
        }

    private suspend fun PeerConnection.createAnswerSuspend(): SessionDescription? =
        suspendCancellableCoroutine { cont ->
            createAnswer(object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) { cont.resume(sdp) {} }
                override fun onCreateFailure(error: String?) {
                    Log.w(TAG, "createAnswer failed: $error")
                    cont.resume(null) {}
                }
                override fun onSetSuccess() {}
                override fun onSetFailure(error: String?) {}
            }, MediaConstraints())
        }

    private suspend fun PeerConnection.setLocalSuspend(sdp: SessionDescription) =
        suspendCancellableCoroutine<Unit> { cont ->
            setLocalDescription(object : SdpObserver {
                override fun onSetSuccess() { cont.resume(Unit) {} }
                override fun onSetFailure(error: String?) {
                    Log.w(TAG, "setLocalDescription failed: $error")
                    cont.resume(Unit) {}
                }
                override fun onCreateSuccess(sdp: SessionDescription?) {}
                override fun onCreateFailure(error: String?) {}
            }, sdp)
        }

    private suspend fun PeerConnection.setRemoteSuspend(sdp: SessionDescription) =
        suspendCancellableCoroutine<Unit> { cont ->
            setRemoteDescription(object : SdpObserver {
                override fun onSetSuccess() { cont.resume(Unit) {} }
                override fun onSetFailure(error: String?) {
                    Log.w(TAG, "setRemoteDescription failed: $error")
                    cont.resume(Unit) {}
                }
                override fun onCreateSuccess(sdp: SessionDescription?) {}
                override fun onCreateFailure(error: String?) {}
            }, sdp)
        }

    // --- SENDER: Initiate P2P transfer ---
    /**
     * Called by sender. Returns true if P2P transfer succeeded and was acknowledged by receiver.
     * Returns false -> caller should fall back to Firestore relay.
     */
    suspend fun sendFile(
        sessionId: String,
        myPhone: String,
        recipientPhone: String,
        file: File,
        fileName: String = file.name,
        onOfferReady: (suspend (offerSdp: String) -> Unit)? = null,
        onProgress: (FileTransferProgress) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val deferred = CompletableDeferred<Boolean>()
        val ackDeferred = CompletableDeferred<Boolean>()

        try {
            val totalBytes = file.length()
            val totalChunks = ((totalBytes + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()

            onProgress(FileTransferProgress(
                messageId = sessionId, fileName = fileName,
                totalBytes = totalBytes, status = TransferStatus.CONNECTING
            ))

            acquireWakeLock("tx_$sessionId")

            val factory = getOrCreateFactory(context)
            val rtcConfig = buildRtcConfig()
            val localCandidatesBatch = java.util.Collections.synchronizedList(mutableListOf<String>())
            var localCandFlushJob: Job? = null
            fun scheduleSenderCandidateBatchFlush() {
                if (localCandFlushJob?.isActive == true) return
                localCandFlushJob = scope.launch {
                    delay(40L)
                    val snapshot = synchronized(localCandidatesBatch) { localCandidatesBatch.toList() }
                    if (snapshot.isNotEmpty() && !isCancelled) {
                        try {
                            firestore.collection(COLLECTION).document(sessionId)
                                .set(mapOf("senderCandidates" to snapshot), SetOptions.merge())
                        } catch (_: Exception) {}
                    }
                }
            }

            val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate?) {
                    candidate ?: return
                    val compact = "${candidate.sdpMid ?: ""}|${candidate.sdpMLineIndex}|${candidate.sdp}"
                    localCandidatesBatch.add(compact)
                    scheduleSenderCandidateBatchFlush()
                    firestore.collection(COLLECTION).document(sessionId)
                        .collection("sender_ice")
                        .add(mapOf(
                            "sdpMid" to (candidate.sdpMid ?: ""),
                            "sdpMLineIndex" to candidate.sdpMLineIndex,
                            "candidate" to candidate.sdp,
                            "ts" to System.currentTimeMillis()
                        ))
                }
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    Log.d(TAG, "Sender ICE: $s")
                    if (s == PeerConnection.IceConnectionState.FAILED && !deferred.isCompleted) {
                        if (!ackDeferred.isCompleted) ackDeferred.complete(false)
                        deferred.complete(false)
                    }
                }
                override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {
                    Log.d(TAG, "Sender PC: $s")
                    if ((s == PeerConnection.PeerConnectionState.FAILED ||
                            s == PeerConnection.PeerConnectionState.CLOSED) &&
                        !deferred.isCompleted) {
                        if (!ackDeferred.isCompleted) ackDeferred.complete(false)
                        deferred.complete(false)
                    }
                }
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            })

            if (pc == null) {
                ackDeferred.complete(false)
                deferred.complete(false)
                return@withContext false
            }
            peerConnection = pc

            // Create DataChannel BEFORE creating offer
            val dcInit = DataChannel.Init().apply {
                ordered = true
                maxRetransmits = -1
                protocol = "lks-file"
            }
            val dc = pc.createDataChannel("lks-file", dcInit)
            if (dc == null) {
                ackDeferred.complete(false)
                deferred.complete(false)
                cleanup(sessionId)
                return@withContext false
            }
            dataChannel = dc

            senderStage = P2pSenderStage.INITIALIZING
            val bufferDrainSignal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

            fun startStreaming() {
                synchronized(pc) {
                    if (senderStage == P2pSenderStage.STREAMING ||
                        senderStage == P2pSenderStage.AWAITING_ACK ||
                        senderStage.isTerminal
                    ) return
                    senderStage = P2pSenderStage.STREAMING
                }
                scope.launch {
                    val success = streamFile(
                        dc = dc, file = file,
                        totalChunks = totalChunks,
                        sessionId = sessionId, fileName = fileName,
                        totalBytes = totalBytes,
                        ackDeferred = ackDeferred,
                        bufferDrainSignal = bufferDrainSignal,
                        onProgress = onProgress
                    )
                    if (!senderStage.isTerminal) {
                        senderStage = if (success) P2pSenderStage.COMPLETED else P2pSenderStage.FAILED
                    }
                    if (!deferred.isCompleted) deferred.complete(success)
                }
            }

            dc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(prev: Long) {
                    if (dc.bufferedAmount() <= BUFFER_LOW_THRESHOLD) {
                        bufferDrainSignal.trySend(Unit)
                    }
                }
                override fun onStateChange() {
                    Log.d(TAG, "Sender DC state: ${dc.state()}")
                    when (dc.state()) {
                        DataChannel.State.OPEN -> startStreaming()
                        DataChannel.State.CLOSED, DataChannel.State.CLOSING -> {
                            bufferDrainSignal.trySend(Unit)
                            if (!ackDeferred.isCompleted) ackDeferred.complete(false)
                            if (!deferred.isCompleted) deferred.complete(false)
                        }
                        else -> {}
                    }
                }
                override fun onMessage(b: DataChannel.Buffer?) {
                    b ?: return
                    if (!b.binary) {
                        try {
                            val data = ByteArray(b.data.remaining())
                            b.data.get(data)
                            val json = JSONObject(String(data, Charsets.UTF_8))
                            val type = json.optString("type")
                            if (type == "FILE_ACK" && json.optString("sessionId") == sessionId) {
                                Log.i(TAG, "Sender: received FILE_ACK from receiver for $sessionId")
                                ackDeferred.complete(true)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Sender parse error for incoming message: ${e.message}")
                        }
                    }
                }
            })

            // If DataChannel is already open upon observer registration, start streaming immediately
            if (dc.state() == DataChannel.State.OPEN) {
                startStreaming()
            }

            // Create and set local offer
            val offerSdp = pc.createOfferSuspend() ?: run {
                ackDeferred.complete(false)
                deferred.complete(false)
                cleanup(sessionId)
                return@withContext false
            }
            pc.setLocalSuspend(offerSdp)

            // 1. Write session document to dedicated p2p_transfers collection with merge to avoid overwriting early answer
            try {
                firestore.collection(COLLECTION).document(sessionId).set(mapOf(
                    "sessionId" to sessionId,
                    "senderPhone" to myPhone,
                    "recipientPhone" to recipientPhone,
                    "fileName" to fileName,
                    "fileSize" to totalBytes,
                    "offerSdp" to offerSdp.description,
                    "status" to "PENDING",
                    "timestamp" to System.currentTimeMillis()
                ), SetOptions.merge()).await()
            } catch (e: Exception) {
                Log.w(TAG, "p2p_transfers session write warning: ${e.message}")
            }

            // 2. Listen for answer SDP and queue early candidates to prevent race condition
            senderStage = P2pSenderStage.OFFER_PUBLISHED
            val pendingCandidates = mutableListOf<IceCandidate>()
            val seenRemoteCandidates = java.util.Collections.synchronizedSet(mutableSetOf<String>())

            fun addRemoteCandidateDedup(cand: IceCandidate) {
                val key = "${cand.sdpMid}|${cand.sdpMLineIndex}|${cand.sdp}"
                if (!seenRemoteCandidates.add(key)) return
                synchronized(pendingCandidates) {
                    if (senderStage >= P2pSenderStage.ANSWER_APPLIED && pc.remoteDescription != null) {
                        try { pc.addIceCandidate(cand) } catch (_: Exception) {}
                    } else {
                        pendingCandidates.add(cand)
                    }
                }
            }

            fun applyAnswerSdpOnce(answerSdp: String) {
                if (answerSdp.isBlank() || isCancelled) return
                synchronized(pc) {
                    if (senderStage >= P2pSenderStage.ANSWER_APPLIED) return
                    senderStage = P2pSenderStage.ANSWER_APPLIED
                }
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        Log.d(TAG, "Sender: answer applied, draining ${pendingCandidates.size} queued ICE candidates")
                        synchronized(pendingCandidates) {
                            for (cand in pendingCandidates) {
                                try { pc.addIceCandidate(cand) } catch (_: Exception) {}
                            }
                            pendingCandidates.clear()
                        }
                    }
                    override fun onSetFailure(e: String?) { Log.w(TAG, "Sender set remote fail: $e") }
                    override fun onCreateSuccess(s: SessionDescription?) {}
                    override fun onCreateFailure(e: String?) {}
                }, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
            }

            val answerListener = firestore.collection(COLLECTION).document(sessionId)
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null || isCancelled) return@addSnapshotListener
                    snap.getString("answerSdp")?.let { applyAnswerSdpOnce(it) }
                    @Suppress("UNCHECKED_CAST")
                    val rxBatch = snap.get("receiverCandidates") as? List<String>
                    rxBatch?.forEach { raw -> parseCompactCandidate(raw)?.let { addRemoteCandidateDedup(it) } }
                }
            listeners.add(answerListener)

            // 3. Listen for receiver ICE candidates subcollection (backwards compatible)
            val rxIceListener = firestore.collection(COLLECTION).document(sessionId)
                .collection("receiver_ice")
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    for (ch in snap.documentChanges) {
                        if (ch.type == com.google.firebase.firestore.DocumentChange.Type.ADDED) {
                            val d = ch.document
                            addRemoteCandidateDedup(
                                IceCandidate(
                                    d.getString("sdpMid") ?: "",
                                    (d.getLong("sdpMLineIndex") ?: 0).toInt(),
                                    d.getString("candidate") ?: ""
                                )
                            )
                        }
                    }
                }
            listeners.add(rxIceListener)

            // 3b. Active Source.SERVER handshake polling (400ms) so stalled cellular gRPC never freezes on "Connecting..."
            val handshakePollJob = scope.launch {
                delay(250L)
                while (isActive && !isCancelled && !deferred.isCompleted && dc.state() != DataChannel.State.OPEN) {
                    try {
                        val doc = withTimeoutOrNull(1800L) {
                            firestore.collection(COLLECTION).document(sessionId)
                                .get(com.google.firebase.firestore.Source.SERVER)
                                .await()
                        }
                        if (doc != null && doc.exists()) {
                            doc.getString("answerSdp")?.let { applyAnswerSdpOnce(it) }
                            @Suppress("UNCHECKED_CAST")
                            val rxBatch = doc.get("receiverCandidates") as? List<String>
                            rxBatch?.forEach { raw -> parseCompactCandidate(raw)?.let { addRemoteCandidateDedup(it) } }
                        }
                        if (senderStage >= P2pSenderStage.ANSWER_APPLIED) {
                            val rxSub = withTimeoutOrNull(1500L) {
                                firestore.collection(COLLECTION).document(sessionId)
                                    .collection("receiver_ice")
                                    .get(com.google.firebase.firestore.Source.SERVER)
                                    .await()
                            }
                            rxSub?.documents?.forEach { d ->
                                addRemoteCandidateDedup(
                                    IceCandidate(
                                        d.getString("sdpMid") ?: "",
                                        (d.getLong("sdpMLineIndex") ?: 0).toInt(),
                                        d.getString("candidate") ?: ""
                                    )
                                )
                            }
                        }
                    } catch (_: Exception) {}
                    delay(400L)
                }
            }

            // 4. NOW that listeners and session doc are completely armed, dispatch P2P_OFFER to recipient inbox
            try {
                onOfferReady?.invoke(offerSdp.description)
            } catch (e: Exception) {
                Log.w(TAG, "onOfferReady callback failed: ${e.message}")
            }

            // Smart two-phase handshake timeout:
            // - 8s if peer hasn't answered at all (offline/sleeping -> instant failover to fast parallel relay)
            // - 14s total if peer answered and ICE/TURN is negotiating
            scope.launch {
                delay(NO_ANSWER_TIMEOUT_MS)
                if (!deferred.isCompleted && dc.state() != DataChannel.State.OPEN && senderStage < P2pSenderStage.ANSWER_APPLIED) {
                    Log.w(TAG, "P2P receiver did not answer within ${NO_ANSWER_TIMEOUT_MS}ms -- fast failover to encrypted relay")
                    com.example.util.logging.LksLogger.selfHealEvent(
                        subsystem = "P2P_TRANSFER",
                        actionName = "FAST_RELAY_FALLBACK_NO_ANSWER",
                        details = mapOf("sessionId" to sessionId, "fileSize" to totalBytes, "timeoutMs" to NO_ANSWER_TIMEOUT_MS)
                    )
                    if (!ackDeferred.isCompleted) ackDeferred.complete(false)
                    deferred.complete(false)
                    return@launch
                }
                delay((ICE_TIMEOUT_MS - NO_ANSWER_TIMEOUT_MS).coerceAtLeast(1000L))
                if (!deferred.isCompleted && dc.state() != DataChannel.State.OPEN) {
                    Log.w(TAG, "P2P ICE timeout (${ICE_TIMEOUT_MS}ms) -- falling back to encrypted relay")
                    com.example.util.logging.LksLogger.selfHealEvent(
                        subsystem = "P2P_TRANSFER",
                        actionName = "FAST_RELAY_FALLBACK_ICE_TIMEOUT",
                        details = mapOf("sessionId" to sessionId, "fileSize" to totalBytes, "stage" to senderStage.name)
                    )
                    if (!ackDeferred.isCompleted) ackDeferred.complete(false)
                    deferred.complete(false)
                }
            }

            try {
                deferred.await()
            } finally {
                handshakePollJob.cancel()
                localCandFlushJob?.cancel()
            }

        } catch (ce: kotlinx.coroutines.CancellationException) {
            false
        } catch (e: Exception) {
            if (!isCancelled) {
                Log.e(TAG, "sendFile error: ${e.message}", e)
            }
            false
        } finally {
            cleanup(sessionId)
        }
    }

    // --- Stream file chunks over open DataChannel ---
    private suspend fun streamFile(
        dc: DataChannel,
        file: File,
        totalChunks: Int,
        sessionId: String,
        fileName: String,
        totalBytes: Long,
        ackDeferred: CompletableDeferred<Boolean>,
        bufferDrainSignal: kotlinx.coroutines.channels.Channel<Unit>,
        onProgress: (FileTransferProgress) -> Unit
    ): Boolean {
        return try {
            // 1. Send JSON header (text frame)
            val header = JSONObject().apply {
                put("type", "FILE_HEADER")
                put("messageId", sessionId)
                put("fileName", fileName)
                put("totalBytes", totalBytes)
                put("totalChunks", totalChunks)
            }.toString().toByteArray(Charsets.UTF_8)
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(header), false))

            onProgress(FileTransferProgress(
                messageId = sessionId, fileName = fileName,
                totalBytes = totalBytes, transferredBytes = 0L,
                speedBytesPerSec = 0L,
                mode = TransferMode.P2P, status = TransferStatus.TRANSFERRING
            ))

            var sentBytes = 0L
            var lastSpeedTs = System.currentTimeMillis()
            var lastSpeedBytes = 0L
            var lastProgressEmitTs = lastSpeedTs
            var currentSpeed = 0L

            // 2. Stream file in 64KB binary chunks with 256KB buffered I/O & event-driven backpressure
            file.inputStream().buffered(256 * 1024).use { fis ->
                val buf = ByteArray(CHUNK_SIZE)
                var chunkIndex = 0

                while (true) {
                    if (isCancelled || dc.state() != DataChannel.State.OPEN) return false

                    val read = fis.read(buf)
                    if (read <= 0) break

                    // High-water / low-water backpressure woken immediately by onBufferedAmountChange
                    if (dc.bufferedAmount() > BUFFER_HIGH_THRESHOLD) {
                        val waitStart = System.currentTimeMillis()
                        while (dc.bufferedAmount() > BUFFER_LOW_THRESHOLD) {
                            if (isCancelled || dc.state() != DataChannel.State.OPEN ||
                                System.currentTimeMillis() - waitStart > 30_000L
                            ) {
                                Log.w(TAG, "Sender: Backpressure wait timeout or disconnect at chunk $chunkIndex")
                                return false
                            }
                            withTimeoutOrNull(15L) { bufferDrainSignal.receive() }
                        }
                    }

                    val chunk = if (read == CHUNK_SIZE) buf.copyOf() else buf.copyOf(read)
                    val enqueued = dc.send(DataChannel.Buffer(ByteBuffer.wrap(chunk), true))
                    if (!enqueued) {
                        Log.w(TAG, "Sender: DataChannel.send returned false at chunk $chunkIndex (buffered=${dc.bufferedAmount()})")
                        return false
                    }
                    sentBytes += read
                    chunkIndex++

                    val now = System.currentTimeMillis()
                    if (now - lastSpeedTs >= 200L) {
                        currentSpeed = ((sentBytes - lastSpeedBytes) * 1000L) / (now - lastSpeedTs).coerceAtLeast(1)
                        lastSpeedTs = now
                        lastSpeedBytes = sentBytes
                    }

                    // Throttled UI progress update (max ~6-7 times/sec) so Compose never starves SCTP
                    if (now - lastProgressEmitTs >= PROGRESS_EMIT_INTERVAL_MS || sentBytes >= totalBytes) {
                        lastProgressEmitTs = now
                        onProgress(FileTransferProgress(
                            messageId = sessionId, fileName = fileName,
                            totalBytes = totalBytes, transferredBytes = sentBytes,
                            speedBytesPerSec = currentSpeed,
                            mode = TransferMode.P2P, status = TransferStatus.TRANSFERRING
                        ))
                    }
                }
            }

            Log.d(TAG, "Sender: All bytes read from disk ($sentBytes/$totalBytes). Draining DataChannel buffer...")

            // 3. Drain SCTP buffer until all chunks leave the sender
            val drainStart = System.currentTimeMillis()
            while (dc.bufferedAmount() > 0L) {
                if (System.currentTimeMillis() - drainStart > 60_000L || isCancelled || dc.state() != DataChannel.State.OPEN) {
                    Log.w(TAG, "Sender: drain timeout or DC closed while draining")
                    return false
                }
                withTimeoutOrNull(20L) { bufferDrainSignal.receive() }
            }
            Log.d(TAG, "Sender: DataChannel buffer fully drained for $sessionId ($sentBytes bytes). Sending FILE_COMPLETE control message...")

            // 4. Send FILE_COMPLETE control message
            val completeMsg = JSONObject().apply {
                put("type", "FILE_COMPLETE")
                put("messageId", sessionId)
                put("sessionId", sessionId)
                put("totalBytes", totalBytes)
                put("totalChunks", totalChunks)
            }.toString().toByteArray(Charsets.UTF_8)
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(completeMsg), false))

            // 5. Wait for FILE_ACK from receiver (up to 25s)
            if (senderStage == P2pSenderStage.STREAMING) {
                senderStage = P2pSenderStage.AWAITING_ACK
            }
            val acked = withTimeoutOrNull(25_000L) {
                ackDeferred.await()
            } ?: false

            if (!acked) {
                Log.w(TAG, "Sender: timed out or received false waiting for FILE_ACK from receiver for $sessionId")
                return false
            }

            Log.i(TAG, "Sender: Transfer confirmed by receiver via FILE_ACK for $sessionId!")

            // Mark done in Firestore asynchronously (do not block completion UI)
            scope.launch {
                try {
                    firestore.collection(COLLECTION).document(sessionId)
                        .update("status", "DONE").await()
                } catch (_: Exception) {}
            }

            onProgress(FileTransferProgress(
                messageId = sessionId, fileName = fileName,
                totalBytes = totalBytes, transferredBytes = totalBytes,
                speedBytesPerSec = currentSpeed,
                mode = TransferMode.P2P, status = TransferStatus.DONE
            ))

            delay(250)
            true

        } catch (ce: kotlinx.coroutines.CancellationException) {
            false
        } catch (e: Exception) {
            if (!isCancelled) {
                Log.e(TAG, "streamFile error: ${e.message}", e)
            }
            false
        }
    }

    // --- RECEIVER: Accept incoming P2P file transfer ---
    /**
     * Called when a P2P_OFFER inbox message is received.
     * Creates PeerConnection as answerer, listens to DataChannel, assembles file.
     */
    fun receiveFile(
        sessionId: String,
        initialOfferSdp: String? = null,
        initialFileName: String? = null,
        initialFileSize: Long = 0L,
        filePrefix: String? = null,
        outputDir: File,
        onProgress: (FileTransferProgress) -> Unit,
        onComplete: (assembledFile: File?, messageId: String) -> Unit
    ) {
        scope.launch {
            try {
                acquireWakeLock("rx_$sessionId")
                var fileName = initialFileName?.takeIf { it.isNotBlank() } ?: "received_file"
                var totalBytes = initialFileSize

                val offerSdpStr: String = if (!initialOfferSdp.isNullOrBlank()) {
                    initialOfferSdp
                } else {
                    // Fallback: wait up to 12 seconds for offerSdp to be written to Firestore
                    withTimeoutOrNull(12000L) {
                        suspendCancellableCoroutine<String?> { cont ->
                            var listener: ListenerRegistration? = null
                            listener = firestore.collection(COLLECTION).document(sessionId)
                                .addSnapshotListener { snap, err ->
                                    if (err != null || snap == null) return@addSnapshotListener
                                    val sdp = snap.getString("offerSdp")
                                    if (!sdp.isNullOrBlank() && cont.isActive) {
                                        if (fileName == "received_file") {
                                            fileName = snap.getString("fileName") ?: fileName
                                        }
                                        if (totalBytes <= 0L) {
                                            totalBytes = snap.getLong("fileSize") ?: 0L
                                        }
                                        listener?.remove()
                                        cont.resume(sdp) {}
                                    }
                                }
                            cont.invokeOnCancellation { listener?.remove() }
                        }
                    } ?: run {
                        Log.w(TAG, "Timed out waiting for offerSdp on sessionId=$sessionId")
                        onComplete(null, sessionId); return@launch
                    }
                }

                onProgress(FileTransferProgress(
                    messageId = sessionId, fileName = fileName, totalBytes = totalBytes,
                    status = TransferStatus.CONNECTING, mode = TransferMode.P2P, isIncoming = true
                ))

                val factory = getOrCreateFactory(context)
                val rtcConfig = buildRtcConfig()

                // Direct stream tracking -- ordered DataChannel guarantees sequential bytes
                if (!outputDir.exists()) outputDir.mkdirs()
                val tempOutputFile = File(outputDir, "tmp_${sessionId}.bin")
                if (tempOutputFile.exists()) tempOutputFile.delete()

                val fileOutputStream = java.io.BufferedOutputStream(FileOutputStream(tempOutputFile, true), 256 * 1024)
                receiverStage = P2pReceiverStage.CONNECTING
                var totalChunks = -1
                var receivedChunkCount = 0
                var receivedBytes = 0L
                var lastSpeedTs = System.currentTimeMillis()
                var lastSpeedBytes = 0L
                var lastProgressEmitTs = lastSpeedTs
                var currentSpeed = 0L
                val rxCandidatesBatch = java.util.Collections.synchronizedList(mutableListOf<String>())
                var rxCandFlushJob: Job? = null
                fun scheduleReceiverCandidateBatchFlush() {
                    if (rxCandFlushJob?.isActive == true) return
                    rxCandFlushJob = scope.launch {
                        delay(40L)
                        val snapshot = synchronized(rxCandidatesBatch) { rxCandidatesBatch.toList() }
                        if (snapshot.isNotEmpty() && !isCancelled && !receiverStage.isTerminal) {
                            try {
                                firestore.collection(COLLECTION).document(sessionId)
                                    .set(mapOf("receiverCandidates" to snapshot), SetOptions.merge())
                            } catch (_: Exception) {}
                        }
                    }
                }

                fun checkAndFinalize() {
                    val bytesMatched = totalBytes > 0 && receivedBytes >= totalBytes
                    val chunksMatched = totalChunks > 0 && receivedChunkCount >= totalChunks
                    val senderCompleteAnnounced = receiverStage == P2pReceiverStage.SENDER_COMPLETE_ANNOUNCED
                    val allReceived = bytesMatched || chunksMatched || (senderCompleteAnnounced && receivedBytes > 0 && (totalBytes <= 0 || receivedBytes >= totalBytes))

                    if (allReceived && !receiverStage.isTerminal) {
                        receiverStage = P2pReceiverStage.FINALIZING
                        scope.launch {
                            try {
                                fileOutputStream.flush()
                                fileOutputStream.close()

                                val ext = fileName.substringAfterLast('.', "bin")
                                val prefix = filePrefix ?: when {
                                    fileName.startsWith("img_") -> "img_"
                                    fileName.startsWith("voice_") -> "voice_"
                                    fileName.startsWith("sticker_") -> "sticker_"
                                    else -> "doc_"
                                }
                                val finalOutFile = File(outputDir, "${prefix}${sessionId}.$ext")
                                if (finalOutFile.exists()) finalOutFile.delete()
                                val renamed = tempOutputFile.renameTo(finalOutFile)
                                val resultFile = if (renamed) {
                                    finalOutFile
                                } else {
                                    try {
                                        tempOutputFile.copyTo(finalOutFile, overwrite = true)
                                        tempOutputFile.delete()
                                        finalOutFile
                                    } catch (_: Exception) {
                                        tempOutputFile
                                    }
                                }

                                Log.i(TAG, "✅ P2P Direct transfer complete: ${resultFile.absolutePath} (${resultFile.length()} bytes)")

                                // Send FILE_ACK to sender before closing
                                try {
                                    val ackJson = JSONObject().apply {
                                        put("type", "FILE_ACK")
                                        put("sessionId", sessionId)
                                        put("status", "OK")
                                    }.toString().toByteArray(Charsets.UTF_8)
                                    dataChannel?.send(DataChannel.Buffer(ByteBuffer.wrap(ackJson), false))
                                    Log.i(TAG, "Receiver: sent FILE_ACK to sender for $sessionId")
                                } catch (e: Exception) {
                                    Log.w(TAG, "Failed to send FILE_ACK: ${e.message}")
                                }

                                receiverStage = P2pReceiverStage.COMPLETED
                                onProgress(FileTransferProgress(
                                    messageId = sessionId, fileName = fileName,
                                    totalBytes = if (totalBytes > 0) totalBytes else receivedBytes,
                                    transferredBytes = if (totalBytes > 0) totalBytes else receivedBytes,
                                    speedBytesPerSec = currentSpeed,
                                    mode = TransferMode.P2P, status = TransferStatus.DONE, isIncoming = true
                                ))
                                onComplete(resultFile, sessionId)

                                // Keep connection open briefly so sender receives FILE_ACK and drains gracefully
                                delay(1500)
                                cleanup(sessionId)
                            } catch (e: Exception) {
                                receiverStage = P2pReceiverStage.FAILED
                                Log.e(TAG, "Final file completion error: ${e.message}", e)
                                try { fileOutputStream.close() } catch (_: Exception) {}
                                try { tempOutputFile.delete() } catch (_: Exception) {}
                                onComplete(null, sessionId)
                            }
                        }
                    }
                }

                val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                    override fun onIceCandidate(candidate: IceCandidate?) {
                        candidate ?: return
                        val compact = "${candidate.sdpMid ?: ""}|${candidate.sdpMLineIndex}|${candidate.sdp}"
                        rxCandidatesBatch.add(compact)
                        scheduleReceiverCandidateBatchFlush()
                        firestore.collection(COLLECTION).document(sessionId)
                            .collection("receiver_ice")
                            .add(mapOf(
                                "sdpMid" to (candidate.sdpMid ?: ""),
                                "sdpMLineIndex" to candidate.sdpMLineIndex,
                                "candidate" to candidate.sdp,
                                "ts" to System.currentTimeMillis()
                            ))
                    }
                    override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                        Log.d(TAG, "Receiver ICE: $s")
                        if (s == PeerConnection.IceConnectionState.FAILED && !receiverStage.isTerminal) {
                            Log.w(TAG, "Receiver ICE failed -- cleaning up")
                            receiverStage = P2pReceiverStage.FAILED
                            try { fileOutputStream.close() } catch (_: Exception) {}
                            try { tempOutputFile.delete() } catch (_: Exception) {}
                            scope.launch {
                                onComplete(null, sessionId)
                                cleanup(sessionId)
                            }
                        }
                    }
                    override fun onDataChannel(dc: DataChannel?) {
                        dc ?: return
                        Log.d(TAG, "Receiver: DataChannel opened: ${dc.label()}")
                        dataChannel = dc

                        dc.registerObserver(object : DataChannel.Observer {
                            override fun onBufferedAmountChange(prev: Long) {}
                            override fun onStateChange() {
                                Log.d(TAG, "Receiver DC: ${dc.state()}")
                                if (dc.state() == DataChannel.State.OPEN) {
                                    if (receiverStage == P2pReceiverStage.CONNECTING) {
                                        receiverStage = P2pReceiverStage.RECEIVING
                                    }
                                    onProgress(FileTransferProgress(
                                        messageId = sessionId, fileName = fileName,
                                        totalBytes = totalBytes, status = TransferStatus.TRANSFERRING,
                                        mode = TransferMode.P2P, isIncoming = true
                                    ))
                                } else if ((dc.state() == DataChannel.State.CLOSED || dc.state() == DataChannel.State.CLOSING) && !receiverStage.isTerminal) {
                                    Log.w(TAG, "Receiver DC closed before transfer completed (received=$receivedBytes/$totalBytes)")
                                    receiverStage = P2pReceiverStage.FAILED
                                    try { fileOutputStream.close() } catch (_: Exception) {}
                                    try { tempOutputFile.delete() } catch (_: Exception) {}
                                    scope.launch {
                                        onComplete(null, sessionId)
                                        cleanup(sessionId)
                                    }
                                }
                            }
                            override fun onMessage(buffer: DataChannel.Buffer?) {
                                buffer ?: return
                                if (receiverStage.isTerminal) return
                                val data = ByteArray(buffer.data.remaining())
                                buffer.data.get(data)

                                if (!buffer.binary) {
                                    // Text = JSON header or control frame
                                    try {
                                        val json = JSONObject(String(data, Charsets.UTF_8))
                                        val type = json.optString("type")
                                        if (type == "FILE_HEADER") {
                                            if (receiverStage == P2pReceiverStage.CONNECTING) {
                                                receiverStage = P2pReceiverStage.RECEIVING
                                            }
                                            totalChunks = json.getInt("totalChunks")
                                            val reportedBytes = json.optLong("totalBytes", 0L)
                                            if (reportedBytes > 0L) totalBytes = reportedBytes
                                            Log.d(TAG, "Receiver: expecting $totalChunks chunks ($totalBytes bytes) for '$fileName'")
                                        } else if (type == "FILE_COMPLETE") {
                                            Log.d(TAG, "Receiver: sender announced FILE_COMPLETE for $sessionId (received=$receivedBytes, expected=$totalBytes)")
                                            if (!receiverStage.isTerminal) {
                                                receiverStage = P2pReceiverStage.SENDER_COMPLETE_ANNOUNCED
                                            }
                                            checkAndFinalize()
                                        }
                                    } catch (e: Exception) {
                                        Log.w(TAG, "Header parse error: ${e.message}")
                                    }
                                } else {
                                    // Binary = file chunk -- write directly to buffered stream
                                    if (receiverStage == P2pReceiverStage.CONNECTING) {
                                        receiverStage = P2pReceiverStage.RECEIVING
                                    }
                                    try {
                                        fileOutputStream.write(data)
                                    } catch (e: Exception) {
                                        if (receiverStage.isTerminal) return
                                        receiverStage = P2pReceiverStage.FAILED
                                        Log.e(TAG, "Chunk write error: ${e.message}")
                                        try { fileOutputStream.close() } catch (_: Exception) {}
                                        try { tempOutputFile.delete() } catch (_: Exception) {}
                                        onComplete(null, sessionId)
                                        return
                                    }
                                    receivedChunkCount++
                                    receivedBytes += data.size

                                    val now = System.currentTimeMillis()
                                    if (now - lastSpeedTs >= 200L) {
                                        currentSpeed = ((receivedBytes - lastSpeedBytes) * 1000L) / (now - lastSpeedTs).coerceAtLeast(1)
                                        lastSpeedTs = now
                                        lastSpeedBytes = receivedBytes
                                    }

                                    // Throttle UI progress updates to ~6-7 Hz so Main thread never stalls DataChannel callbacks
                                    if (now - lastProgressEmitTs >= PROGRESS_EMIT_INTERVAL_MS || (totalBytes > 0 && receivedBytes >= totalBytes)) {
                                        lastProgressEmitTs = now
                                        onProgress(FileTransferProgress(
                                            messageId = sessionId, fileName = fileName,
                                            totalBytes = totalBytes, transferredBytes = receivedBytes,
                                            speedBytesPerSec = currentSpeed,
                                            mode = TransferMode.P2P, status = TransferStatus.TRANSFERRING,
                                            isIncoming = true
                                        ))
                                    }

                                    checkAndFinalize()
                                }
                            }
                        })
                        // If DataChannel is already OPEN upon arrival, notify progress immediately
                        if (dc.state() == DataChannel.State.OPEN) {
                            onProgress(FileTransferProgress(
                                messageId = sessionId, fileName = fileName,
                                totalBytes = totalBytes, status = TransferStatus.TRANSFERRING,
                                mode = TransferMode.P2P, isIncoming = true
                            ))
                        }
                    }
                    override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                    override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                    override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                    override fun onAddStream(s: MediaStream?) {}
                    override fun onRemoveStream(s: MediaStream?) {}
                    override fun onRenegotiationNeeded() {}
                    override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
                    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                    override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {
                        Log.d(TAG, "Receiver PC: $s")
                        if ((s == PeerConnection.PeerConnectionState.FAILED ||
                            s == PeerConnection.PeerConnectionState.CLOSED) && !receiverStage.isTerminal) {
                            receiverStage = P2pReceiverStage.FAILED
                            try { fileOutputStream.close() } catch (_: Exception) {}
                            try { tempOutputFile.delete() } catch (_: Exception) {}
                            scope.launch { onComplete(null, sessionId) }
                        }
                    }
                })

                if (pc == null) { onComplete(null, sessionId); return@launch }
                peerConnection = pc

                // Set remote offer
                pc.setRemoteSuspend(SessionDescription(SessionDescription.Type.OFFER, offerSdpStr))

                // Create and set local answer
                val answerSdp = pc.createAnswerSuspend() ?: run {
                    onComplete(null, sessionId); cleanup(sessionId); return@launch
                }
                pc.setLocalSuspend(answerSdp)

                val seenSenderCandidates = java.util.Collections.synchronizedSet(mutableSetOf<String>())
                fun addSenderCandidateDedup(cand: IceCandidate) {
                    val key = "${cand.sdpMid}|${cand.sdpMLineIndex}|${cand.sdp}"
                    if (!seenSenderCandidates.add(key)) return
                    try { pc.addIceCandidate(cand) } catch (_: Exception) {}
                }

                // Listen for sender ICE candidates (both coalesced doc field and legacy subcollection)
                val txDocListener = firestore.collection(COLLECTION).document(sessionId)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null) return@addSnapshotListener
                        @Suppress("UNCHECKED_CAST")
                        val txBatch = snap.get("senderCandidates") as? List<String>
                        txBatch?.forEach { raw -> parseCompactCandidate(raw)?.let { addSenderCandidateDedup(it) } }
                    }
                listeners.add(txDocListener)

                val txIceListener = firestore.collection(COLLECTION).document(sessionId)
                    .collection("sender_ice")
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null) return@addSnapshotListener
                        for (ch in snap.documentChanges) {
                            if (ch.type == com.google.firebase.firestore.DocumentChange.Type.ADDED) {
                                val d = ch.document
                                addSenderCandidateDedup(
                                    IceCandidate(
                                        d.getString("sdpMid") ?: "",
                                        (d.getLong("sdpMLineIndex") ?: 0).toInt(),
                                        d.getString("candidate") ?: ""
                                    )
                                )
                            }
                        }
                    }
                listeners.add(txIceListener)

                // Write answer back to Firestore session immediately
                firestore.collection(COLLECTION).document(sessionId)
                    .set(mapOf("answerSdp" to answerSdp.description, "status" to "ANSWERING"), SetOptions.merge())
                    .await()

                // Active Source.SERVER polling for sender ICE candidates while connecting (prevents mobile-data gRPC stall)
                scope.launch {
                    while (isActive && !isCancelled && !receiverStage.isTerminal &&
                        (dataChannel == null || dataChannel?.state() != DataChannel.State.OPEN)
                    ) {
                        try {
                            val doc = withTimeoutOrNull(1800L) {
                                firestore.collection(COLLECTION).document(sessionId)
                                    .get(com.google.firebase.firestore.Source.SERVER)
                                    .await()
                            }
                            @Suppress("UNCHECKED_CAST")
                            val txBatch = doc?.get("senderCandidates") as? List<String>
                            txBatch?.forEach { raw -> parseCompactCandidate(raw)?.let { addSenderCandidateDedup(it) } }

                            val txSub = withTimeoutOrNull(1500L) {
                                firestore.collection(COLLECTION).document(sessionId)
                                    .collection("sender_ice")
                                    .get(com.google.firebase.firestore.Source.SERVER)
                                    .await()
                            }
                            txSub?.documents?.forEach { d ->
                                addSenderCandidateDedup(
                                    IceCandidate(
                                        d.getString("sdpMid") ?: "",
                                        (d.getLong("sdpMLineIndex") ?: 0).toInt(),
                                        d.getString("candidate") ?: ""
                                    )
                                )
                            }
                        } catch (_: Exception) {}
                        delay(400L)
                    }
                }

                // ICE connection & stream timeout (18s) for receiver safety
                scope.launch {
                    delay(18_000L)
                    if (!receiverStage.isTerminal && (dataChannel == null || dataChannel?.state() != DataChannel.State.OPEN)) {
                        Log.w(TAG, "Receiver handshake timeout -- cleaning up sessionId=$sessionId")
                        receiverStage = P2pReceiverStage.FAILED
                        try { fileOutputStream.close() } catch (_: Exception) {}
                        try { tempOutputFile.delete() } catch (_: Exception) {}
                        onComplete(null, sessionId)
                        cleanup(sessionId)
                    }
                }

            } catch (ce: kotlinx.coroutines.CancellationException) {
                receiverStage = P2pReceiverStage.CANCELLED
                onComplete(null, sessionId)
                cleanup(sessionId)
            } catch (e: Exception) {
                if (!isCancelled) {
                    receiverStage = P2pReceiverStage.FAILED
                    Log.e(TAG, "receiveFile error: ${e.message}", e)
                }
                onComplete(null, sessionId)
                cleanup(sessionId)
            }
        }
    }

    /** Cancel an in-progress transfer and clean up. */
    fun cancel(sessionId: String) {
        senderStage = P2pSenderStage.CANCELLED
        receiverStage = P2pReceiverStage.CANCELLED
        cleanup(sessionId)
    }

    private fun cleanup(sessionId: String) {
        releaseWakeLock()
        listeners.forEach { try { it.remove() } catch (_: Exception) {} }
        listeners.clear()
        try { dataChannel?.close() } catch (_: Exception) {}
        try { peerConnection?.close() } catch (_: Exception) {}
        dataChannel = null
        peerConnection = null
        // Clean up Firestore session after delay (give other side time to finish reading)
        scope.launch {
            delay(8000)
            try {
                val sessionRef = firestore.collection(COLLECTION).document(sessionId)
                listOf("sender_ice", "receiver_ice").forEach { sub ->
                    sessionRef.collection(sub).get().await().documents
                        .forEach { it.reference.delete() }
                }
                sessionRef.delete().await()
            } catch (_: Exception) {}
        }
    }

    /** Release scope when no longer needed. */
    fun release() {
        scope.cancel()
    }
}
