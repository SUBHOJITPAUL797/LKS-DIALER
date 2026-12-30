package com.example.webrtc

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.data.model.CallDto
import com.example.data.model.CallStatus
import com.example.data.model.CallType
import com.example.data.model.IceCandidateDto
import com.example.data.repository.FirebaseManager
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.UUID

class WebRtcEngine private constructor(private val context: Context) {
    private val callSession = ActiveCallSessionContext()

    private val restClient: CallFirestoreRestClient by lazy {
        CallFirestoreRestClient(
            firestore = firestore,
            scope = scope,
            onCallerMetaDiscovered = { callId, callerNum, callerNm, callType, fcm, web ->
                cacheIncomingCallMeta(callId, callerNum, callerNm, callType, fcm, web)
            }
        )
    }

    private val pushSender: CallPushSender by lazy {
        CallPushSender(
            context = context,
            firestore = firestore,
            scope = scope,
            pushTokenCache = pushTokenCache
        )
    }

    private fun patchCallDocViaRest(
        callId: String,
        stringFields: Map<String, String> = emptyMap(),
        longFields: Map<String, Long> = emptyMap(),
        listFields: Map<String, List<String>> = emptyMap(),
        boolFields: Map<String, Boolean> = emptyMap()
    ) = restClient.patchCallDocViaRest(
        callId = callId,
        stringFields = stringFields,
        longFields = longFields,
        boolFields = boolFields,
        listFields = listFields
    )

    private suspend fun fetchCallDocRaceServerAndRest(
        callId: String,
        timeoutMs: Long = 3200L,
        isDesired: (CallDto) -> Boolean = { true }
    ) = restClient.fetchCallDocRaceServerAndRest(callId, timeoutMs, isDesired)

    private fun fetchUserTuneViaRest(calleeNumber: String) =
        restClient.fetchUserTuneViaRest(calleeNumber)

    fun prewarmPushSocket() =
        pushSender.prewarmPushSocket(getEffectiveWorkerUrl())

    private inline var hasProcessedOffer: Boolean
        get() = callSession.hasProcessedOffer
        set(value) { callSession.hasProcessedOffer = value }

    private inline var hasProcessedAnswer: Boolean
        get() = callSession.hasProcessedAnswer
        set(value) { callSession.hasProcessedAnswer = value }

    private inline var isDirectVideoCall: Boolean
        get() = callSession.isDirectVideoCall
        set(value) { callSession.isDirectVideoCall = value }

    private val queuedRemoteIceCandidates: MutableList<IceCandidate>
        get() = callSession.queuedRemoteIceCandidates

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var timerJob: Job? = null
    private var reconnectJob: Job? = null
    private var resetIdleJob: Job? = null
    private var videoUpgradeWatchdogJob: Job? = null
    private var activeCallPollingJob: Job? = null
    private var callerRingWatchdogJob: Job? = null
    private var postAnswerSyncJob: Job? = null

    private val _state = MutableStateFlow(WebRtcState())
    val state: StateFlow<WebRtcState> = _state.asStateFlow()
    private val headsetButtonManager = com.example.services.HeadsetButtonManager(context)

    val audioRouteManager: AudioRouteManager by lazy {
        AudioRouteManager(
            context = context,
            onRouteChanged = { target, available, isSpeaker ->
                _state.value = _state.value.copy(
                    availableAudioDevices = available,
                    selectedAudioDevice = target.type,
                    activeAudioDeviceName = target.name,
                    isSpeakerOn = isSpeaker
                )
            },
            onCellularInterruption = { isInterrupted ->
                val currentStatus = _state.value.callStatus
                if (currentStatus == CallStatus.ANSWERED) {
                    if (isInterrupted) {
                        if (_state.value.holdPhase == CallHoldPhase.LOCAL_HOLD) {
                            callSession.wasLocallyHeldBeforeCellular = true
                        } else if (_state.value.holdPhase != CallHoldPhase.CELLULAR_HOLD) {
                            callSession.wasLocallyHeldBeforeCellular = false
                            putCallOnHold(true, isCellularInterruption = true)
                        }
                    } else {
                        val restoreLocalHold = callSession.wasLocallyHeldBeforeCellular
                        callSession.wasLocallyHeldBeforeCellular = false
                        if (!restoreLocalHold && _state.value.holdPhase == CallHoldPhase.CELLULAR_HOLD) {
                            putCallOnHold(false, isCellularInterruption = false)
                        }
                    }
                }
            }
        )
    }

    val signalingManager: CallSignalingManager by lazy {
        CallSignalingManager(firestore)
    }

    private val firestore = FirebaseFirestore.getInstance()
    private var myPhoneNumber: String = ""

    fun getEffectivePhoneNumber(): String {
        if (myPhoneNumber.isNotBlank()) return myPhoneNumber
        val fromUser = com.example.data.repository.FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
        if (!fromUser.isNullOrBlank()) {
            myPhoneNumber = fromUser
            return fromUser
        }
        val fromPrefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE).getString("user_phone", "") ?: ""
        if (fromPrefs.isNotBlank()) {
            myPhoneNumber = fromPrefs
            return fromPrefs
        }
        return ""
    }
    
    private var incomingCallListener: ListenerRegistration? = null
    private var incomingListenerRetryJob: Job? = null
    @Volatile private var globalNetworkCallbackRegistered = false
    @Volatile private var lastNetworkValidated: Boolean? = null
    private var activeCallListener: ListenerRegistration? = null
    private var currentListeningCallId: String? = null
    @Volatile private var lastRecordedCalleeCallId: String? = null
    private var iceCandidateListener: ListenerRegistration? = null

    private fun refreshIncomingAndActiveAfterNetworkChange(reason: String) {
        scope.launch {
            val phone = myPhoneNumber.ifBlank { getEffectivePhoneNumber() }
            if (phone.isNotBlank()) {
                Log.d("WebRtcEngine", "🌐 $reason: refreshing incoming call listener & polling pending calls")
                listenForIncomingCalls(phone)
                pollPendingIncomingCalls(phone)
                pollPendingIncomingCallsViaRest(phone)
            }
            val activeCall = _state.value.activeCall
            val st = _state.value.callStatus
            if (activeCall != null && (st == CallStatus.CALLING || st == CallStatus.RINGING || st == CallStatus.ANSWERED)) {
                listenToActiveCall(activeCall.callId, _state.value.isCaller)
            }
        }
    }

    private fun ensureGlobalNetworkRecovery() {
        if (globalNetworkCallbackRegistered) return
        globalNetworkCallbackRegistered = true
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return
            val request = android.net.NetworkRequest.Builder()
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    val validatedNow = try {
                        cm.getNetworkCapabilities(network)
                            ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                    } catch (_: Exception) { false }
                    lastNetworkValidated = validatedNow
                    refreshIncomingAndActiveAfterNetworkChange("Network available (validated=$validatedNow)")
                }

                override fun onCapabilitiesChanged(
                    network: android.net.Network,
                    networkCapabilities: android.net.NetworkCapabilities
                ) {
                    val isValidated = networkCapabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    val prev = lastNetworkValidated
                    lastNetworkValidated = isValidated
                    if (isValidated && prev != true) {
                        refreshIncomingAndActiveAfterNetworkChange("Network validated (recovered from unvalidated state)")
                    }
                }
            })
        } catch (e: Exception) {
            globalNetworkCallbackRegistered = false
            Log.w("WebRtcEngine", "Failed to register global network recovery callback: ${e.message}")
        }
    }
    
    private val incomingCallerMetaCache = java.util.concurrent.ConcurrentHashMap<String, IncomingCallerMeta>()
    private val answeredOrFinishedCallIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun isCallAnsweredOrFinished(callId: String): Boolean {
        if (callId.isBlank()) return false
        if (isCallTerminated(callId) || answeredOrFinishedCallIds.contains(callId)) return true
        val cur = _state.value
        return cur.activeCall?.callId == callId && (
            cur.callStatus == CallStatus.ANSWERED ||
            cur.callStatus == CallStatus.ENDED ||
            cur.callStatus == CallStatus.DECLINED ||
            cur.callStatus == CallStatus.MISSED
        )
    }

    /**
     * Returns true ONLY when the user on this device explicitly answered [callId]
     * (used to prevent late caller `missed_call` pushes from overwriting an answered call with Missed Call).
     */
    fun wasCallAnsweredLocally(callId: String): Boolean {
        if (callId.isBlank()) return false
        if (answeredOrFinishedCallIds.contains(callId)) return true
        val cur = _state.value
        return cur.activeCall?.callId == callId && cur.callStatus == CallStatus.ANSWERED
    }

    private fun markCallAnsweredLocally(callId: String) {
        if (callId.isNotBlank()) {
            if (answeredOrFinishedCallIds.size > 200) answeredOrFinishedCallIds.clear()
            answeredOrFinishedCallIds.add(callId)
            com.example.util.LksIncomingRingtonePlayer.markCallHandled(callId)
        }
    }

    /**
     * When a delayed/retry `incoming_call` or `call_offer` push arrives on the Callee device
     * AFTER the Callee has already answered the call, immediately re-send `call_answered`
     * (with answerSdp + prioritized TURN relay/srflx candidates) instead of sending a false `call_ringing`.
     */
    @Volatile
    private var lastResentAnsweredAckCallId: String? = null
    @Volatile
    private var lastResentAnsweredAckAtMs: Long = 0L

    fun resendAnsweredAckIfActive(
        callId: String,
        callerNumber: String? = null,
        callerFcmToken: String? = null,
        callerWebToken: String? = null
    ): Boolean {
        if (callId.isBlank() || !isCallAnsweredOrFinished(callId)) return false
        val cur = _state.value
        val active = cur.activeCall
        if (active?.callId == callId && cur.callStatus == CallStatus.ANSWERED && !isCallTerminated(callId)) {
            val nowMs = System.currentTimeMillis()
            if (lastResentAnsweredAckCallId == callId && (nowMs - lastResentAnsweredAckAtMs) < 1_500L) {
                Log.d("WebRtcEngine", "Skipping duplicate resendAnsweredAck for $callId (cooldown ${nowMs - lastResentAnsweredAckAtMs}ms)")
                return true
            }
            lastResentAnsweredAckCallId = callId
            lastResentAnsweredAckAtMs = nowMs
            cacheIncomingCallMeta(
                callId = callId,
                callerNumber = callerNumber,
                callerFcmToken = callerFcmToken,
                callerWebToken = callerWebToken
            )
            val resolvedCallerNum = resolveCallerNumberForCall(callId, callerNumber)
            val (tFcm, tWeb) = resolveCallerTokensForCall(callId, resolvedCallerNum, active)
            val effectiveFcm = callerFcmToken?.takeIf { it.isNotBlank() } ?: tFcm
            val effectiveWeb = callerWebToken?.takeIf { it.isNotBlank() } ?: tWeb
            val currentAnswerSdp = peerConnection?.localDescription?.description
                ?.takeIf { peerConnection?.localDescription?.type == SessionDescription.Type.ANSWER && it.isNotBlank() }
                ?: active.answerSdp
                ?: prebuiltAnswerSdp?.takeIf { prebuiltCallId == callId }
            val prioritizedCands = localGatheredCandidates
                .sortedBy { c ->
                    when {
                        c.contains("typ relay") -> 0
                        c.contains("typ srflx") -> 1
                        else -> 2
                    }
                }
                .take(12)
            val candsStr = prioritizedCands.joinToString(";;;").ifBlank { null }
            val restStrings = mutableMapOf("status" to CallStatus.ANSWERED.name).apply {
                if (!currentAnswerSdp.isNullOrBlank()) put("answerSdp", currentAnswerSdp)
                if (resolvedCallerNum.isNotBlank()) put("callerNumber", resolvedCallerNum)
            }
            patchCallDocViaRest(
                callId = callId,
                stringFields = restStrings,
                listFields = if (prioritizedCands.isNotEmpty()) mapOf("calleeCandidates" to prioritizedCands) else emptyMap()
            )
            if (resolvedCallerNum.isNotBlank()) {
                val myPhoneNum = getEffectivePhoneNumber()
                triggerPushNotification(
                    calleeNumber = resolvedCallerNum,
                    callerName = myPhoneNum,
                    callerNumber = myPhoneNum,
                    callType = active.callType.name,
                    callId = callId,
                    type = "call_answered",
                    explicitFcmToken = effectiveFcm,
                    explicitWebToken = effectiveWeb,
                    answerSdp = currentAnswerSdp,
                    candidates = candsStr
                )
                Log.i("WebRtcEngine", "⚡ Re-dispatched call_answered push + REST patch for already-answered call $callId to $resolvedCallerNum (hasSdp=${!currentAnswerSdp.isNullOrBlank()}, cands=${prioritizedCands.size})")
            }
        }
        return true
    }

    fun cacheIncomingCallMeta(
        callId: String,
        callerNumber: String?,
        callerName: String? = null,
        callType: String? = null,
        callerFcmToken: String? = null,
        callerWebToken: String? = null
    ) {
        if (callId.isBlank()) return
        val cleanNum = com.example.data.model.CallIdentitySanitizer.cleanNumber(callerNumber)
        val cleanNm = com.example.data.model.CallIdentitySanitizer.cleanName(callerName)
        val cleanType = callType?.takeIf { it.isNotBlank() }
        val fcm = callerFcmToken?.trim() ?: ""
        val web = callerWebToken?.trim() ?: ""

        if (cleanNum.isNotBlank() && (fcm.isNotBlank() || web.isNotBlank())) {
            cachePeerTokensIfLive(cleanNum, fcm, web, overwriteExisting = true)
        }

        val existing = incomingCallerMetaCache[callId]
        val merged = IncomingCallerMeta(
            callerNumber = cleanNum.ifBlank { existing?.callerNumber ?: "" },
            callerName = cleanNm.ifBlank { existing?.callerName ?: "" },
            callType = cleanType ?: existing?.callType ?: "AUDIO",
            callerFcmToken = fcm.ifBlank { existing?.callerFcmToken ?: "" },
            callerWebToken = web.ifBlank { existing?.callerWebToken ?: "" }
        )
        if (incomingCallerMetaCache.size > 200) incomingCallerMetaCache.clear()
        incomingCallerMetaCache[callId] = merged

        // Also patch activeCall in-place if it matches callId and was missing callerNumber/callerName
        val cur = _state.value.activeCall
        if (cur != null && cur.callId == callId) {
            val patchedNum = com.example.data.model.CallIdentitySanitizer.cleanNumber(cur.callerNumber).ifBlank { merged.callerNumber }
            val patchedNm = com.example.data.model.CallIdentitySanitizer.cleanName(cur.callerName).ifBlank { merged.callerName }.ifBlank { patchedNum }
            val patchedFcm = cur.callerFcmToken.ifBlank { merged.callerFcmToken }
            val patchedWeb = cur.callerWebToken.ifBlank { merged.callerWebToken }
            if (patchedNum != cur.callerNumber || patchedNm != cur.callerName || patchedFcm != cur.callerFcmToken) {
                _state.value = _state.value.copy(
                    activeCall = cur.copy(
                        callerNumber = patchedNum,
                        callerName = patchedNm,
                        callerFcmToken = patchedFcm,
                        callerWebToken = patchedWeb
                    )
                )
            }
        }
    }

    fun resolveCallerNumberForCall(callId: String, candidateNumber: String? = null): String {
        val direct = com.example.data.model.CallIdentitySanitizer.cleanNumber(candidateNumber)
        if (direct.isNotBlank()) return direct
        val fromActive = _state.value.activeCall?.takeIf { it.callId == callId || callId.isBlank() }?.callerNumber
            ?.let { com.example.data.model.CallIdentitySanitizer.cleanNumber(it) }
        if (!fromActive.isNullOrBlank()) return fromActive
        val fromCache = incomingCallerMetaCache[callId]?.callerNumber
            ?.let { com.example.data.model.CallIdentitySanitizer.cleanNumber(it) }
        if (!fromCache.isNullOrBlank()) return fromCache
        val fromBubble = com.example.services.FloatingCallBubbleService.bubbleState.value
            .takeIf { it.activeCallId == callId || callId.isBlank() }?.activeCallerNumber
            ?.let { com.example.data.model.CallIdentitySanitizer.cleanNumber(it) }
        if (!fromBubble.isNullOrBlank()) return fromBubble
        return ""
    }

    fun resolveCallerNameForCall(callId: String, candidateName: String? = null, resolvedNumber: String = ""): String {
        val direct = com.example.data.model.CallIdentitySanitizer.cleanName(candidateName)
        if (direct.isNotBlank()) return direct
        val fromActive = _state.value.activeCall?.takeIf { it.callId == callId || callId.isBlank() }?.callerName
            ?.let { com.example.data.model.CallIdentitySanitizer.cleanName(it) }
        if (!fromActive.isNullOrBlank()) return fromActive
        val fromCache = incomingCallerMetaCache[callId]?.callerName
            ?.let { com.example.data.model.CallIdentitySanitizer.cleanName(it) }
        if (!fromCache.isNullOrBlank()) return fromCache
        val fromBubble = com.example.services.FloatingCallBubbleService.bubbleState.value
            .takeIf { it.activeCallId == callId || callId.isBlank() }?.activeCallerName
            ?.let { com.example.data.model.CallIdentitySanitizer.cleanName(it) }
        if (!fromBubble.isNullOrBlank()) return fromBubble
        val num = resolvedNumber.ifBlank { resolveCallerNumberForCall(callId) }
        if (num.isNotBlank()) {
            val fbMgr = com.example.data.repository.FirebaseManager.getInstance(context)
            val contactNm = fbMgr.syncedContacts.value.find { com.example.util.ContactsHelper.numbersMatch(it.phoneNumber, num) }?.name
                ?.let { com.example.data.model.CallIdentitySanitizer.cleanName(it) }
            if (!contactNm.isNullOrBlank()) return contactNm
            val userNm = fbMgr.lookupUserByNumber(num)?.displayName
                ?.let { com.example.data.model.CallIdentitySanitizer.cleanName(it) }
            if (!userNm.isNullOrBlank()) return userNm
            return num
        }
        return ""
    }

    fun resolveCallTypeForCall(callId: String, candidateType: String? = null): String {
        if (!candidateType.isNullOrBlank()) return candidateType
        _state.value.activeCall?.takeIf { it.callId == callId }?.callType?.name?.let { return it }
        incomingCallerMetaCache[callId]?.callType?.takeIf { it.isNotBlank() }?.let { return it }
        return "AUDIO"
    }

    private fun resolveCallerTokensForCall(callId: String, callerNumber: String, activeCall: CallDto? = _state.value.activeCall): Pair<String, String> {
        val meta = incomingCallerMetaCache[callId]
        var fcm = activeCall?.callerFcmToken?.takeIf { it.isNotBlank() } ?: meta?.callerFcmToken?.takeIf { it.isNotBlank() } ?: ""
        var web = activeCall?.callerWebToken?.takeIf { it.isNotBlank() } ?: meta?.callerWebToken?.takeIf { it.isNotBlank() } ?: ""
        if (fcm.isBlank() && web.isBlank() && callerNumber.isNotBlank()) {
            for (v in com.example.util.ContactsHelper.generateNumberVariations(callerNumber)) {
                val pair = pushTokenCache[v]
                if (pair != null && (pair.first.isNotBlank() || pair.second.isNotBlank())) {
                    fcm = pair.first
                    web = pair.second
                    break
                }
            }
        }
        return Pair(fcm, web)
    }

    private val seenCallIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun recordSeenCall(callId: String) {
        if (callId.isNotBlank()) {
            if (seenCallIds.size > 200) {
                val it = seenCallIds.iterator()
                var c = 0
                while (it.hasNext() && c < 100) {
                    it.next()
                    it.remove()
                    c++
                }
            }
            seenCallIds.add(callId)
        }
    }
    private val sentIceCandidateHashes: MutableSet<String>
        get() = callSession.sentIceCandidateHashes
    private var incomingCallWakeLock: android.os.PowerManager.WakeLock? = null
    private inline var lastProcessedIceRestartTimestamp: Long
        get() = callSession.lastProcessedIceRestartTimestamp
        set(value) { callSession.lastProcessedIceRestartTimestamp = value }

    // Pre-warm & offer cache properties backed by ActiveCallSessionContext
    private inline var prebuiltAnswerSdp: String?
        get() = callSession.prebuiltAnswerSdp
        set(value) { callSession.prebuiltAnswerSdp = value }
    private inline var prebuiltCallId: String?
        get() = callSession.prebuiltCallId
        set(value) { callSession.prebuiltCallId = value }
    private inline var preWarmedCallId: String?
        get() = callSession.preWarmedCallId
        set(value) { callSession.preWarmedCallId = value }
    private inline var activeCallSessionId: String?
        get() = callSession.sessionId
        set(value) { callSession.sessionId = value }
    private val callEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private inline var preWarmDone: Boolean
        get() = callSession.preWarmDone
        set(value) { callSession.preWarmDone = value }
    private inline var cachedIncomingOfferSdp: String?
        get() = callSession.cachedIncomingOfferSdp
        set(value) { callSession.cachedIncomingOfferSdp = value }
    private var incomingOfferFetchJob: Job? = null

    // WebRTC Core
    private val eglBase = EglBase.create()
    val eglBaseContext: EglBase.Context = eglBase.eglBaseContext
    
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null  // kept to mute/unmute playout during pre-warm
    
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    
    private var videoCapturer: VideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null

    // ICE servers: populated dynamically at call start via fetchIceServers().
    // Fallback list used if dynamic fetch fails (STUN-only — works for ~70% of networks).
    // TURN relay is fetched from Cloudflare Worker so credentials rotate and are not baked into APK.
    // High-availability ICE servers: 5-endpoint Google STUN pool, Cloudflare STUN, Metered STUN,
    // and multi-region Metered TURN relays (both UDP & TCP across ports 80 and 443).
    // TCP 443 penetrates strict Carrier-Grade NAT (CGNAT) and mobile carrier firewalls (Jio, Airtel, etc.).
    // High-availability ICE servers: Google STUN pool & Cloudflare STUN.
    // Official Cloudflare Anycast TURN relays are dynamically fetched from Cloudflare Worker
    // and merged with global multi-port UDP/TCP/TLS TURN relays (ports 80 & 443) so cross-network
    // calls across symmetric CGNAT & international carrier firewalls connect in real time from 0ms.
    private fun buildDefaultGlobalIceServers(): List<PeerConnection.IceServer> =
        Companion.buildDefaultGlobalIceServers()

    @Volatile
    private var iceServers: List<PeerConnection.IceServer> = buildDefaultGlobalIceServers()
    @Volatile
    private var iceCacheChecked = false
    private val iceCacheLock = Any()
    private val webRtcInitLock = Any()
    @Volatile
    private var isWebRtcInitialized = false
    private val processedCandidateStrings: MutableSet<String>
        get() = callSession.processedCandidateStrings
    private val localGatheredCandidates: java.util.concurrent.CopyOnWriteArrayList<String>
        get() = callSession.localGatheredCandidates

    private fun parseIceServersFromJson(jsonStr: String): List<PeerConnection.IceServer>? =
        Companion.parseIceServersFromJson(jsonStr)

    private fun saveCachedIceServers(jsonStr: String) =
        Companion.saveCachedIceServers(context, jsonStr)

    private fun loadCachedIceServers(): List<PeerConnection.IceServer>? =
        Companion.loadCachedIceServers(context)

    private fun ensureCachedIceServersLoaded() {
        if (iceCacheChecked) return
        synchronized(iceCacheLock) {
            if (iceCacheChecked) return
            loadCachedIceServers()?.let {
                iceServers = it
                Log.i("WebRtcEngine", "⚡ Loaded ${it.size} cached ICE servers (Cloudflare TURN + STUN) from storage")
            }
            iceCacheChecked = true
        }
    }

    private fun buildRtcConfiguration(servers: List<PeerConnection.IceServer>): PeerConnection.RTCConfiguration =
        IceTurnConfigManager.buildRtcConfiguration(servers)

    fun getIceServers(): List<PeerConnection.IceServer> = iceServers

    private val turnRefreshMutex = Mutex()

    @Volatile
    private var lastTurnWorkerRefreshTimeMs: Long = 0L

    /**
     * Suspend-friendly fresh TURN credentials fetch from Cloudflare Worker.
     * Uses Cloudflare TURN + STUN alone when credentials succeed; keeps openrelayproject
     * strictly as a fallback when fetch/cache fails.
     * IMPORTANT: Never call `pc.setConfiguration` with newly minted ephemeral TURN credentials
     * on an active PeerConnection that has already gathered TURN relay candidates, because
     * replacing TURN credentials mid-negotiation forces WebRTC's PortAllocator to tear down
     * the active TURN relay ports that were already sent to the remote peer.
     */
    suspend fun getFreshIceServers(): List<PeerConnection.IceServer> = withContext(Dispatchers.IO) {
        turnRefreshMutex.withLock {
            if (IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 90L) &&
                (System.currentTimeMillis() - lastTurnWorkerRefreshTimeMs) < 5_000L
            ) {
                return@withLock iceServers
            }
            val hadFreshCloudflareTurnBefore = IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 45L)
            val prevCfUsername = IceTurnConfigManager.getCloudflareTurnUsername(iceServers)
            val hadAnyTurnBefore = IceTurnConfigManager.hasRealActiveTurnServer(iceServers)
            val parsed = Companion.fetchFreshIceServersFromWorker(context)
            if (!parsed.isNullOrEmpty()) {
                val parsedHasFreshCloudflareTurn = IceTurnConfigManager.areIceServersFresh(parsed, minRemainingSec = 45L)
                val parsedCfUsername = IceTurnConfigManager.getCloudflareTurnUsername(parsed)
                iceServers = parsed
                lastTurnWorkerRefreshTimeMs = System.currentTimeMillis()
                val expSec = IceTurnConfigManager.extractCloudflareTurnExpiryEpochSec(parsed)
                val remSec = if (expSec != null) (expSec - (System.currentTimeMillis() / 1000L)) else -1L
                _state.value.activeCall?.callId?.takeIf { it.isNotBlank() }?.let { activeId ->
                    com.example.util.logging.LksLogger.mutateCallDiagnostic(activeId) { it.turnRefreshCount += 1 }
                }
                com.example.util.logging.LksLogger.event(
                    "WEBRTC_ICE",
                    "TURN_SERVERS_REFRESHED",
                    mapOf("totalPools" to parsed.size, "turnTtlSec" to remSec)
                )
                withContext(Dispatchers.Main) {
                    try {
                        val pc = peerConnection
                        val st = _state.value.callStatus
                        val isActiveCall = (st == CallStatus.CALLING || st == CallStatus.RINGING || st == CallStatus.ANSWERED)
                        // Apply refreshed TURN credentials whenever the active PC has NOT yet allocated a live
                        // relay candidate and either lacked TURN, had EXPIRED Cloudflare TURN, or got a rotated username.
                        val hasActiveRelayAllocations = localGatheredCandidates.any { it.contains("typ relay") }
                        val upgradedOrRotatedCloudflareTurn = parsedHasFreshCloudflareTurn &&
                            (!hadFreshCloudflareTurnBefore || parsedCfUsername != prevCfUsername)
                        val shouldApplyToActivePc = !isActiveCall || ((!hadAnyTurnBefore || upgradedOrRotatedCloudflareTurn) && !hasActiveRelayAllocations)
                        if (pc != null && pc.connectionState() != PeerConnection.PeerConnectionState.CLOSED && shouldApplyToActivePc) {
                            val updated = pc.setConfiguration(buildRtcConfiguration(parsed))
                            if (updated) {
                                callSession.lastAppliedTurnUsername = IceTurnConfigManager.getCloudflareTurnUsername(parsed)
                            }
                            Log.i("WebRtcEngine", "⚡ Applied refreshed ICE servers (${parsed.size}, ttl=${remSec}s) to PeerConnection: $updated")
                        } else if (isActiveCall) {
                            Log.d("WebRtcEngine", "🛡️ Cached refreshed ICE servers (${parsed.size}) for next call; preserved active mid-call TURN port allocations")
                        }
                    } catch (e: Exception) {
                        Log.w("WebRtcEngine", "Non-fatal setConfiguration error: ${e.message}")
                    }
                }
                return@withLock parsed
            }
            return@withLock iceServers
        }
    }

    /**
     * Fetch fresh TURN credentials when current credentials are missing or have < 90s remaining.
     * `speed.cloudflare.com` tokens have a 300s (5-min) TTL, so exact expiry checking is essential.
     */
    private fun fetchIceServersAsync(onDone: () -> Unit) {
        if (IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 90L)) {
            onDone()
            return
        }
        scope.launch(Dispatchers.IO) {
            getFreshIceServers()
            onDone()
        }
    }


    init {
        scope.launch(Dispatchers.IO) {
            ensureCachedIceServersLoaded()
            fetchIceServersAsync {}
        }
        scope.launch(Dispatchers.Default) {
            ensureWebRtcInitialized()
        }
    }

    private fun ensureWebRtcInitialized() {
        if (isWebRtcInitialized && peerConnectionFactory != null) return
        synchronized(webRtcInitLock) {
            if (isWebRtcInitialized && peerConnectionFactory != null) return
            initWebRtc()
            isWebRtcInitialized = (peerConnectionFactory != null)
        }
    }

    private val voiceIsolationProcessor = StudioVoiceIsolationProcessor().apply {
        // Leave live mic PCM linear for WebRTC HW/SW AEC3 + NS2 so non-linear noise gating
        // cannot disturb echo-path convergence or chop quiet Bluetooth/handset syllables.
        isEnabled = false
    }
    @Volatile
    private var controlDataChannel: DataChannel? = null

    private fun initWebRtc() {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .setFieldTrials("WebRTC-Audio-Red-For-Opus/Disabled/")
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )

        val options = PeerConnectionFactory.Options()
        val defaultVideoEncoderFactory = DefaultVideoEncoderFactory(eglBaseContext, true, true)
        val defaultVideoDecoderFactory = DefaultVideoDecoderFactory(eglBaseContext)
        
        // Hardware Acoustic Echo Cancellation (AEC) and Noise Suppression (NS)
        // Check OEM DSP hardware support and enable them to completely cancel speaker echo
        // and background noise on both parties' devices.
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
        Log.i("WebRtcEngine", "Hardware AEC Supported: $isAecSupported, Hardware NS Supported: $isNsSupported")

        val audioDeviceModule: JavaAudioDeviceModule = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(isAecSupported) // Uses HW DSP when supported, falls back to WebRTC software AEC3 cleanly
            .setUseHardwareNoiseSuppressor(false)              // Avoid flaky OEM HW NS muffling/blurring (esp. on BT ANC/ENC headsets); use clean WebRTC SW NS
            .setUseLowLatency(false)                           // Standard voice playout buffer avoids FastMixer underruns/crackling on cellular jitter
            .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseStereoInput(false)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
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
                    Log.e("WebRtcEngine", "AudioRecord Init Error: $errorMessage")
                }
                override fun onWebRtcAudioRecordStartError(errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?, errorMessage: String?) {
                    Log.e("WebRtcEngine", "AudioRecord Start Error: $errorCode - $errorMessage")
                }
                override fun onWebRtcAudioRecordError(errorMessage: String?) {
                    Log.e("WebRtcEngine", "AudioRecord Runtime Error: $errorMessage")
                }
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(errorMessage: String?) {
                    Log.e("WebRtcEngine", "AudioTrack Init Error: $errorMessage")
                }
                override fun onWebRtcAudioTrackStartError(errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode?, errorMessage: String?) {
                    Log.e("WebRtcEngine", "AudioTrack Start Error: $errorCode - $errorMessage")
                }
                override fun onWebRtcAudioTrackError(errorMessage: String?) {
                    Log.e("WebRtcEngine", "AudioTrack Runtime Error: $errorMessage")
                }
            })
            .setAudioRecordStateCallback(object : JavaAudioDeviceModule.AudioRecordStateCallback {
                override fun onWebRtcAudioRecordStart() {
                    voiceIsolationProcessor.reset()
                    val st = _state.value
                    if (st.callStatus == CallStatus.RINGING || com.example.util.LksIncomingRingtonePlayer.isRinging) {
                        try { audioDeviceModule?.setMicrophoneMute(true) } catch (_: Exception) {}
                    } else if (st.callStatus == CallStatus.ANSWERED && !st.isOnHold) {
                        try { audioDeviceModule?.setMicrophoneMute(st.isMuted) } catch (_: Exception) {}
                        try { localAudioTrack?.setEnabled(!st.isMuted) } catch (_: Exception) {}
                    }
                    Log.i("WebRtcEngine", "WebRTC AudioRecord started - clean single-pipeline audio DSP active")
                    attachHardwareDspAudioEffects()
                }
                override fun onWebRtcAudioRecordStop() {
                    Log.i("WebRtcEngine", "WebRTC AudioRecord stopped - releasing hardware DSP audio effects")
                    releaseHardwareDspAudioEffects()
                }
            })
            .setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                override fun onWebRtcAudioTrackStart() {
                    val isCalleeRinging = (!_state.value.isCaller && _state.value.callStatus == CallStatus.RINGING) ||
                        com.example.util.LksIncomingRingtonePlayer.isRinging
                    if (isCalleeRinging) {
                        Log.i("WebRtcEngine", "🛡️ WebRTC AudioTrack started during incoming CALLEE RINGING — keeping speaker/mic muted and preserving ringtone loudspeaker")
                        try { audioDeviceModule?.setSpeakerMute(true) } catch (_: Exception) {}
                        try { audioDeviceModule?.setMicrophoneMute(true) } catch (_: Exception) {}
                        try {
                            val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                            am.mode = android.media.AudioManager.MODE_NORMAL
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                                am.clearCommunicationDevice()
                            }
                            @Suppress("DEPRECATION")
                            am.isSpeakerphoneOn = true
                        } catch (_: Exception) {}
                        return
                    }
                    if (_state.value.isCaller && (_state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING)) {
                        Log.i("WebRtcEngine", "🛡️ WebRTC AudioTrack started during outgoing CALLER RINGING — muting early track while preserving selected audio route (${_state.value.selectedAudioDevice})")
                        try { audioDeviceModule?.setSpeakerMute(true) } catch (_: Exception) {}
                        try { audioDeviceModule?.setMicrophoneMute(true) } catch (_: Exception) {}
                        audioRouteManager.reassertCurrentRoute()
                        return
                    }
                    Log.i("WebRtcEngine", "WebRTC AudioTrack started - reasserting route & injecting recording tap")
                    val st = _state.value
                    if (st.callStatus == CallStatus.ANSWERED && !st.isOnHold) {
                        unmuteAllAudioTracks()
                    } else {
                        audioRouteManager.reassertCurrentRoute()
                        hookWebRtcAudioTrackPlayout()
                    }
                }
                override fun onWebRtcAudioTrackStop() {
                    Log.i("WebRtcEngine", "WebRTC AudioTrack stopped")
                }
            })
            .setSamplesReadyCallback { audioSamples ->
                try {
                    com.example.util.CallAudioRecorder.getInstance(context).onLocalPcmSamples(
                        audioSamples.sampleRate,
                        audioSamples.channelCount,
                        audioSamples.data
                    )
                } catch (_: Exception) {}
            }
            .createAudioDeviceModule()

        this.audioDeviceModule = audioDeviceModule
        peerConnectionFactory = PeerConnectionFactory.builder()
            .setOptions(options)
            .setAudioDeviceModule(audioDeviceModule)
            .setVideoEncoderFactory(defaultVideoEncoderFactory)
            .setVideoDecoderFactory(defaultVideoDecoderFactory)
            .createPeerConnectionFactory()
    }
    
    private fun createAudioTrack() {
        if (peerConnectionFactory == null) return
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
            // Note: Do NOT force googJitterBufferFastAccelerate=true or googJitterBufferMinDelayMs=0
            // because on cross-network cellular/TURN links with 20-60ms jitter, a 0ms buffer floor causes
            // constant NetEq buffer underruns, robotic time-stretching, and audio crackling/distortion.
        }
        audioSource = peerConnectionFactory?.createAudioSource(audioConstraints)
        localAudioTrack = peerConnectionFactory?.createAudioTrack("ARDAMSa0", audioSource)
        val shouldEnable = (_state.value.callStatus == CallStatus.ANSWERED)
        localAudioTrack?.setEnabled(shouldEnable && !_state.value.isMuted && !_state.value.isOnHold)
    }

    fun isLowDataModeEnabled(): Boolean {
        return try {
            context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
                .getBoolean("low_data_mode", false)
        } catch (_: Exception) {
            false
        }
    }

    fun refreshAudioSenderBitrate() {
        val pc = peerConnection ?: return
        configureAudioSenderForHdVoice(pc, _state.value.networkQualityBars)
    }

    /**
     * Configures the WebRTC RTP audio sender for crystal-clear 48kHz Opus + in-band FEC HD Voice
     * (up to 64 kbps on strong networks, stepping down to 16 kbps on weak 1-bar cellular links,
     * or capped at 16–20 kbps when Low Data Mode is enabled for congested BSNL 4G links).
     */
    private fun configureAudioSenderForHdVoice(pc: PeerConnection?, qualityBars: Int = 5) {
        val activePc = pc ?: peerConnection ?: return
        try {
            val audioSender = activePc.senders.find { it.track()?.kind() == "audio" } ?: return
            val params = audioSender.parameters
            if (params != null && params.encodings.isNotEmpty()) {
                val encoding = params.encodings[0]
                encoding.bitratePriority = 4.0
                encoding.networkPriority = org.webrtc.Priority.HIGH
                // Always keep crisp 20ms packetization (60-120ms coalescing sounds choppy/broken on voice)
                encoding.adaptiveAudioPacketTime = false
                encoding.maxBitrateBps = if (isLowDataModeEnabled()) {
                    if (qualityBars >= 4) 20_000 else 16_000
                } else {
                    when (qualityBars) {
                        5 -> 64_000    // Studio-grade 64 kbps 48kHz fullband Opus HD voice + in-band FEC
                        4 -> 48_000    // Fullband 48kHz HD voice balanced for cellular
                        3 -> 36_000    // Crisp fullband voice + in-band FEC
                        2 -> 24_000    // Smooth cellular voice without bufferbloat
                        else -> 16_000 // Compact resilient voice floor for weak 1-bar 4G links
                    }
                }
                audioSender.parameters = params
            }
        } catch (e: Exception) {
            Log.d("WebRtcEngine", "Non-fatal audio sender parameter tune: ${e.message}")
        }
    }

    private fun hasCameraPermission(): Boolean {
        return try {
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.CAMERA
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    private fun createVideoTrack(startCaptureNow: Boolean = true) {
        if (peerConnectionFactory == null) return
        if (!hasCameraPermission()) {
            Log.w("WebRtcEngine", "🛡️ Skipping createVideoTrack: CAMERA permission not yet granted")
            return
        }
        // Reuse existing healthy video track & capturer instead of tearing down an active track bound to SurfaceViewRenderer/RtpSender
        val existingTrack = _state.value.localVideoTrack
        if (existingTrack != null && videoCapturer != null && videoSource != null && surfaceTextureHelper != null) {
            if (startCaptureNow) {
                startVideoCaptureIfNeeded()
            } else {
                try { existingTrack.setEnabled(false) } catch (_: Throwable) {}
            }
            return
        }
        // Clean up any partial/stale video capturer/source/helper asynchronously after detaching from RtpSenders & UI state
        val prevCapturer = videoCapturer
        val prevSource = videoSource
        val prevHelper = surfaceTextureHelper
        val prevTrack = _state.value.localVideoTrack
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
            _state.value = _state.value.copy(localVideoTrack = null)
            mediaTeardownScope.launch {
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
            var cameraDeviceName: String? = null
            
            // Find front facing camera by default
            for (deviceName in deviceNames) {
                if (enumerator.isFrontFacing(deviceName)) {
                    cameraDeviceName = deviceName
                    break
                }
            }
            if (cameraDeviceName == null) {
                for (deviceName in deviceNames) {
                    if (enumerator.isBackFacing(deviceName)) {
                        cameraDeviceName = deviceName
                        break
                    }
                }
            }
            
            if (cameraDeviceName != null) {
                val capturer = enumerator.createCapturer(cameraDeviceName, null)
                videoCapturer = capturer
                if (capturer != null) {
                    surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBaseContext)
                    videoSource = peerConnectionFactory?.createVideoSource(capturer.isScreencast)
                    capturer.initialize(surfaceTextureHelper, context, videoSource?.capturerObserver)
                    if (startCaptureNow) {
                        try { capturer.startCapture(1280, 720, 30) } catch (_: Exception) {}
                    }
                    
                    val videoTrack = peerConnectionFactory?.createVideoTrack("ARDAMSv0", videoSource)
                    videoTrack?.setEnabled(startCaptureNow)
                    
                    _state.value = _state.value.copy(localVideoTrack = videoTrack)
                } else {
                    Log.w("WebRtcEngine", "createCapturer returned null for $cameraDeviceName")
                }
            }
        } catch (e: Throwable) {
            Log.e("WebRtcEngine", "Failed to create video track safely: ${e.message}", e)
        }
    }

    private fun startVideoCaptureIfNeeded() {
        if (!hasCameraPermission()) return
        try {
            videoCapturer?.startCapture(1280, 720, 30)
            _state.value.localVideoTrack?.setEnabled(true)
        } catch (_: Exception) {}
    }

    fun ensureLocalVideoTrackReady() {
        if (!hasCameraPermission() || _state.value.callType != CallType.VIDEO) return
        if (_state.value.localVideoTrack == null) {
            createVideoTrack(startCaptureNow = _state.value.isCameraOn)
            val pc = peerConnection
            val track = _state.value.localVideoTrack
            if (pc != null && track != null) {
                val hasExistingVideoTransceiver = try {
                    pc.transceivers.any { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO && !it.isStopped }
                } catch (_: Throwable) {
                    false
                }
                if (_state.value.isCaller || hasExistingVideoTransceiver) {
                    attachLocalVideoTrackToPeerConnection(pc, track)
                    adaptVideoQuality(_state.value.networkQualityBars)
                }
            }
        } else if (_state.value.isCameraOn) {
            startVideoCaptureIfNeeded()
        }
    }

    private val mediaTeardownScope = CoroutineScope(
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "WebRtcTeardownThread").apply { isDaemon = true }
        }.asCoroutineDispatcher() + SupervisorJob()
    )

    @Volatile
    private var preNegotiatingCallId: String? = null
    @Volatile
    private var lastAppliedPrAnswerSdp: String? = null

    /**
     * Dedicated non-blocking teardown for any active PeerConnection and media tracks.
     * Immediately clears UI state & references (<1ms on Main thread) so Compose SurfaceViewRenderers
     * detach their sinks cleanly, then disposes camera & native PeerConnection on a background thread.
     * Never calls remoteVideoTrack.dispose() manually because PeerConnection.dispose() owns remote receiver tracks.
     */
    private fun cleanupMediaAndPeerConnection() {
        unregisterNetworkHandoffCallback()

        val oldAudioTrack = localAudioTrack
        val oldAudioSource = audioSource
        val oldLocalVideoTrack = _state.value.localVideoTrack
        val oldCapturer = videoCapturer
        val oldVideoSource = videoSource
        val oldSurfaceHelper = surfaceTextureHelper
        val oldDataChannel = controlDataChannel
        val oldPc = peerConnection

        localAudioTrack = null
        audioSource = null
        videoCapturer = null
        videoSource = null
        surfaceTextureHelper = null
        controlDataChannel = null
        peerConnection = null
        preWarmedCallId = null
        prebuiltAnswerSdp = null
        prebuiltCallId = null
        preWarmDone = false
        preNegotiatingCallId = null
        lastAppliedPrAnswerSdp = null
        localGatheredCandidates.clear()

        // Immediately clear video tracks from UI state so Compose detaches SurfaceViewRenderer sinks right away
        if (_state.value.localVideoTrack != null || _state.value.remoteVideoTrack != null) {
            _state.value = _state.value.copy(localVideoTrack = null, remoteVideoTrack = null)
        }

        try { oldAudioTrack?.setEnabled(false) } catch (_: Throwable) {}
        try { oldLocalVideoTrack?.setEnabled(false) } catch (_: Throwable) {}

        if (oldAudioTrack != null || oldAudioSource != null || oldLocalVideoTrack != null ||
            oldCapturer != null || oldVideoSource != null || oldSurfaceHelper != null || oldPc != null || oldDataChannel != null
        ) {
            mediaTeardownScope.launch {
                // Allow 90ms for Compose AndroidView onRelease to call removeSink(view) on Main thread
                // before native MediaStreamTrack / PeerConnection objects are disposed
                delay(90)
                try {
                    oldDataChannel?.unregisterObserver()
                } catch (_: Throwable) {}
                try {
                    oldDataChannel?.close()
                } catch (_: Throwable) {}
                try {
                    oldCapturer?.stopCapture()
                } catch (_: Throwable) {}
                try {
                    oldCapturer?.dispose()
                } catch (_: Throwable) {}
                try {
                    oldPc?.close()
                } catch (_: Throwable) {}
                try {
                    oldLocalVideoTrack?.dispose()
                } catch (_: Throwable) {}
                try {
                    oldVideoSource?.dispose()
                } catch (_: Throwable) {}
                try {
                    oldSurfaceHelper?.dispose()
                } catch (_: Throwable) {}
                try {
                    oldAudioTrack?.dispose()
                } catch (_: Throwable) {}
                try {
                    oldAudioSource?.dispose()
                } catch (_: Throwable) {}
                try {
                    oldPc?.dispose()
                } catch (_: Throwable) {}
            }
        }
    }

    /**
     * Ensures all local and remote audio tracks are active, unmuted, and routed properly.
     * Crucial when calls are answered to resolve one-way audio where tracks received during
     * ringing/connecting were muted to volume 0.0.
     */
    fun unmuteAllAudioTracks() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            if (am != null) {
                try {
                    am.isMicrophoneMute = _state.value.isMuted
                } catch (_: Exception) {}
            }
            try { audioDeviceModule?.setSpeakerMute(false) } catch (_: Exception) {}
            if (!_state.value.isMuted) {
                try { audioDeviceModule?.setMicrophoneMute(false) } catch (_: Exception) {}
            }
            localAudioTrack?.setEnabled(!_state.value.isMuted && !_state.value.isOnHold)
            val receivers = peerConnection?.receivers ?: emptyList()
            val curCallId = _state.value.activeCall?.callId ?: activeCallSessionId ?: ""
            for (receiver in receivers) {
                val track = receiver.track()
                if (track is AudioTrack) {
                    track.setEnabled(true)
                    track.setVolume(1.0)
                    val trackKey = "$curCallId:${track.id()}"
                    if (callSession.lastLoggedUnmutedTrackKey != trackKey) {
                        callSession.lastLoggedUnmutedTrackKey = trackKey
                        Log.i("WebRtcEngine", "🔊 Unmuted remote AudioTrack: ${track.id()} to volume 1.0")
                    }
                }
            }
            audioRouteManager.reassertCurrentRoute()
            hookWebRtcAudioTrackPlayout()
        } catch (e: Exception) {
            Log.w("WebRtcEngine", "Error unmuting audio tracks: ${e.message}")
        }
    }

    /**
     * Guarantees zero-delay two-way voice audio immediately upon call answer.
     * Unmutes immediately (0ms) and re-asserts across 150ms, 450ms, and 1000ms to override any delayed
     * OEM AudioHAL or Bluetooth HFP SCO transition.
     */
    private fun scheduleZeroDelayPostAnswerAudioVerification(callId: String) {
        unmuteAllAudioTracks()
        scope.launch(Dispatchers.Main) {
            for (waitMs in longArrayOf(150L, 300L, 550L)) {
                delay(waitMs)
                if (_state.value.activeCall?.callId == callId &&
                    _state.value.callStatus == CallStatus.ANSWERED &&
                    !_state.value.isOnHold
                ) {
                    unmuteAllAudioTracks()
                }
            }
        }
    }

    fun cacheIncomingOffer(callId: String, offerSdp: String): Boolean {
        var triggeredNewOfferForAnsweredCall = false
        if (callId.isNotBlank() && offerSdp.isNotBlank()) {
            cachedIncomingOfferSdp = offerSdp
            val cur = _state.value.activeCall
            if (cur?.callId == callId) {
                val offerHasVideo = IceTurnConfigManager.hasVideoMediaSection(offerSdp)
                _state.value = _state.value.copy(
                    activeCall = cur.copy(
                        offerSdp = offerSdp,
                        callType = if (offerHasVideo) CallType.VIDEO else cur.callType
                    )
                )
                val isDuplicateOffer = hasProcessedOffer && IceTurnConfigManager.isSameSdpIceSession(
                    prevRawSdp = callSession.lastProcessedOfferSdp,
                    prevIceUfrag = callSession.lastProcessedOfferIceUfrag,
                    prevHasVideo = callSession.lastProcessedOfferHasVideo,
                    newRawSdp = offerSdp
                )
                if (_state.value.callStatus == CallStatus.ANSWERED && !isDuplicateOffer) {
                    triggeredNewOfferForAnsweredCall = true
                    Log.i("WebRtcEngine", "⚡ cacheIncomingOffer: processing new/pending offer SDP for answered call $callId (hasVideo=$offerHasVideo)")
                    if (offerHasVideo && _state.value.callType == CallType.AUDIO) {
                        executeVideoUpgrade(isCaller = false)
                    }
                    processOfferSdpIfAvailable()
                } else if (_state.value.callStatus == CallStatus.RINGING && !isDuplicateOffer) {
                    preNegotiateAnswerDuringRinging(callId)
                }
            }
            Log.i("WebRtcEngine", "⚡ In-band push SDP offer pre-cached in RAM for $callId (${offerSdp.length} chars, newForAnswered=$triggeredNewOfferForAnsweredCall)")
        }
        return triggeredNewOfferForAnsweredCall
    }

    /**
     * Triggered immediately when high-priority FCM 'call_ringing' push arrives.
     * Informs the caller that the callee's device is physically ringing right now,
     * and applies any in-band `preAnswerSdp` + TURN relay candidates so ICE/DTLS
     * connects during ringing for 0ms voice on Answer.
     */
    fun onCallRingingFromPush(
        callId: String,
        pushTuneTitle: String? = null,
        pushTuneUrl: String? = null,
        pushTuneStartMs: Long = 0L,
        preAnswerSdp: String? = null,
        candidatesStr: String? = null
    ) {
        val currentCall = _state.value.activeCall
        if (currentCall == null || currentCall.callId != callId) return
        if (!candidatesStr.isNullOrBlank()) {
            addCandidatesFromPush(candidatesStr)
        }
        if (_state.value.isCaller && _state.value.callStatus == CallStatus.CALLING) {
            Log.i("WebRtcEngine", "⚡ High-priority FCM 'call_ringing' received: callee phone is ringing right now! (tune=$pushTuneTitle, hasPreAnswer=${!preAnswerSdp.isNullOrBlank()})")
            com.example.util.logging.LksLogger.event("CALL_ENGINE", "CALLEE_RINGING_ACK", mapOf("callId" to callId))
            val resolvedTune = pushTuneTitle?.ifBlank { null } ?: currentCall.callerTuneTitle
            val resolvedUrl = pushTuneUrl?.ifBlank { null } ?: currentCall.callerTuneUrl
            val resolvedStart = if (pushTuneStartMs > 0) pushTuneStartMs else currentCall.callerTuneStartMs

            _state.value = _state.value.copy(
                callStatus = CallStatus.RINGING,
                connectionStatusText = "Ringing...",
                activeCall = currentCall.copy(
                    status = CallStatus.RINGING,
                    preAnswerSdp = preAnswerSdp?.ifBlank { null } ?: currentCall.preAnswerSdp,
                    callerTuneTitle = resolvedTune,
                    callerTuneUrl = resolvedUrl,
                    callerTuneStartMs = resolvedStart
                )
            )
            if (!resolvedTune.isNullOrBlank()) {
                _state.value = _state.value.copy(activeCallerTuneTitle = resolvedTune)
                com.example.util.CallSoundEffectsManager.startCallerTune(
                    context,
                    currentCall.callerTuneAudioBase64,
                    resolvedUrl,
                    resolvedTune,
                    resolvedStart
                )
            } else {
                com.example.util.CallSoundEffectsManager.onCallRinging(context)
            }
        }
        if (_state.value.isCaller && _state.value.callStatus != CallStatus.ANSWERED && !preAnswerSdp.isNullOrBlank()) {
            applyPreAnswerSdpDuringRinging(callId, preAnswerSdp)
        }
    }

    /**
     * ⚡ Caller-side Early ICE/DTLS Handshake During Ringing (RFC 8829 PRANSWER):
     * Applies the Callee's `preAnswerSdp` as a Provisional Answer (`SessionDescription.Type.PRANSWER`)
     * while the call is still in `CALLING`/`RINGING`, transitioning the Caller's PeerConnection to
     * `HAVE_REMOTE_PRANSWER` (NOT `STABLE`).
     * This starts STUN/TURN candidate pairing and DTLS handshake during ringing while still allowing
     * the final `SessionDescription.Type.ANSWER` to transition cleanly to `STABLE` when the Callee answers!
     */
    private fun applyPreAnswerSdpDuringRinging(callId: String, preAnswerSdp: String) {
        if (preAnswerSdp.isBlank() || isCallTerminated(callId)) return
        if (!_state.value.isCaller || _state.value.callStatus == CallStatus.ANSWERED || hasProcessedAnswer) return
        val pc = peerConnection ?: return
        val sigState = pc.signalingState()
        if (lastAppliedPrAnswerSdp == preAnswerSdp ||
            (sigState != PeerConnection.SignalingState.HAVE_LOCAL_OFFER &&
                sigState != PeerConnection.SignalingState.HAVE_REMOTE_PRANSWER)
        ) {
            return
        }
        Log.i("WebRtcEngine", "⚡ Early ICE Tunnel: Applying callee preAnswerSdp as PRANSWER during RINGING for $callId (0ms answer ready)")
        lastAppliedPrAnswerSdp = preAnswerSdp
        // Keep local & remote audio strictly muted while still ringing
        try { localAudioTrack?.setEnabled(false) } catch (_: Exception) {}
        val sessionDescription = SessionDescription(SessionDescription.Type.PRANSWER, preAnswerSdp)
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                Log.i("WebRtcEngine", "⚡ Early ICE Tunnel: Remote PRANSWER set during RINGING — STUN/TURN + DTLS handshaking in background!")
                drainQueuedRemoteIceCandidates()
                if (_state.value.callStatus == CallStatus.ANSWERED) {
                    unmuteAllAudioTracks()
                } else {
                    try {
                        for (receiver in pc.receivers) {
                            (receiver.track() as? AudioTrack)?.let {
                                it.setEnabled(false)
                                it.setVolume(0.0)
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
            override fun onSetFailure(error: String?) {
                Log.w("WebRtcEngine", "Early PRANSWER setRemoteDescription failed ($error) — will apply final ANSWER on pickup")
                lastAppliedPrAnswerSdp = null
            }
        }, sessionDescription)
    }

    fun onCallAnsweredFromPush(callId: String, answerSdp: String? = null, candidatesStr: String? = null) {
        val currentCall = _state.value.activeCall
        if (currentCall == null || currentCall.callId != callId) {
            Log.w("WebRtcEngine", "onCallAnsweredFromPush: ignored for non-matching callId $callId (active=${currentCall?.callId})")
            return
        }
        Log.i("WebRtcEngine", "⚡ High-priority FCM answer push received from callee for call $callId (hasPushAnswer=${!answerSdp.isNullOrBlank()}, hasCandidates=${!candidatesStr.isNullOrBlank()})")
        com.example.util.logging.LksLogger.event(
            "CALL_ENGINE",
            "CALL_ANSWERED_PUSH_RECEIVED",
            mapOf("callId" to callId, "hasInBandAnswerSdp" to (!answerSdp.isNullOrBlank()))
        )
        com.example.util.CallSoundEffectsManager.stopRingbackTone()

        if (!candidatesStr.isNullOrBlank()) {
            addCandidatesFromPush(candidatesStr)
        }

        val isPcConnected = isPeerOrIceConnected()
        val hasAnswer = !answerSdp.isNullOrBlank() || currentCall.answerSdp != null || isPcConnected

        if (_state.value.callStatus != CallStatus.ANSWERED) {
            _state.value = _state.value.copy(
                callStatus = CallStatus.ANSWERED,
                connectionStatusText = when {
                    isPcConnected -> "Connected"
                    hasAnswer -> "Connecting audio..."
                    else -> "Connecting P2P..."
                }
            )
            com.example.data.repository.FirebaseManager.getInstance(context).recordCallStarted(
                callId = currentCall.callId,
                direction = com.example.data.model.CallDirection.OUTGOING,
                otherPartyNumber = currentCall.calleeNumber,
                otherPartyName = currentCall.calleeName,
                callType = if (isDirectVideoCall) CallType.VIDEO else currentCall.callType
            )
            scheduleZeroDelayPostAnswerAudioVerification(callId)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                try {
                    com.example.services.LksConnectionService.setCallActive()
                } catch (_: Exception) {}
            }
            if (isPcConnected && (timerJob == null || _state.value.callStartedAtMillis == 0L)) {
                startCallTimer()
            }
            if (hasAnswer) {
                registerNetworkHandoffCallback()
            }
        } else if (isPcConnected && _state.value.connectionStatusText != "Connected") {
            _state.value = _state.value.copy(connectionStatusText = "Connected")
            if (timerJob == null || _state.value.callStartedAtMillis == 0L) {
                startCallTimer()
            }
        } else if (hasAnswer && !isPcConnected && _state.value.connectionStatusText == "Connecting P2P...") {
            _state.value = _state.value.copy(connectionStatusText = "Connecting audio...")
        }

        val pcForAnswer = peerConnection
        val answerHasVideoNow = IceTurnConfigManager.hasVideoMediaSection(answerSdp)
        val incomingAnswerUfrag = IceTurnConfigManager.extractIceUfrag(answerSdp)
        val isStalePreRestartAnswer = !answerSdp.isNullOrBlank() && (
            (!callSession.stalePreRestartAnswerSdp.isNullOrBlank() && answerSdp == callSession.stalePreRestartAnswerSdp) ||
            (!callSession.stalePreRestartAnswerIceUfrag.isNullOrBlank() &&
                !incomingAnswerUfrag.isNullOrBlank() &&
                incomingAnswerUfrag == callSession.stalePreRestartAnswerIceUfrag)
        )
        if (isStalePreRestartAnswer) {
            Log.d("WebRtcEngine", "🛡️ Ignoring stale pre-restart push answerSdp (ufrag=$incomingAnswerUfrag) while awaiting ICE restart answer")
        }
        val isStaleAudioOnlyAnswerDuringVideoUpgrade =
            (_state.value.callType == CallType.VIDEO || _state.value.videoUpgradePhase == VideoUpgradePhase.ACCEPTED) &&
                !answerHasVideoNow && callSession.lastProcessedAnswerSdp != null
        val isDuplicateAnswer = isStalePreRestartAnswer || isStaleAudioOnlyAnswerDuringVideoUpgrade || (
            hasProcessedAnswer && IceTurnConfigManager.isSameSdpIceSession(
                prevRawSdp = callSession.lastProcessedAnswerSdp,
                prevIceUfrag = callSession.lastProcessedAnswerIceUfrag,
                prevHasVideo = callSession.lastProcessedAnswerHasVideo,
                newRawSdp = answerSdp.orEmpty()
            )
        )
        val sigStateNow = pcForAnswer?.signalingState()
        val canApplyAnswerNow = (!isDuplicateAnswer) && (
            !hasProcessedAnswer ||
            sigStateNow == PeerConnection.SignalingState.HAVE_LOCAL_OFFER ||
            sigStateNow == PeerConnection.SignalingState.HAVE_REMOTE_PRANSWER ||
            sigStateNow == PeerConnection.SignalingState.STABLE
        )
        if (!answerSdp.isNullOrBlank() && canApplyAnswerNow && pcForAnswer != null) {
            Log.i("WebRtcEngine", "⚡ Fast-path answer: processing in-band push answerSdp immediately (<0ms, hasVideo=$answerHasVideoNow, sigState=$sigStateNow)")
            hasProcessedAnswer = true
            callSession.stalePreRestartAnswerSdp = null
            callSession.stalePreRestartAnswerIceUfrag = null
            callSession.lastProcessedAnswerSdp = answerSdp
            callSession.lastProcessedAnswerIceUfrag = incomingAnswerUfrag
            callSession.lastProcessedAnswerHasVideo = answerHasVideoNow
            com.example.util.logging.LksLogger.mutateCallDiagnostic(callId) {
                if (it.answeredAtMs == 0L) it.answeredAtMs = System.currentTimeMillis()
                if (it.answerTransport.isBlank()) it.answerTransport = "PUSH"
            }
            val updatedCall = currentCall.copy(status = CallStatus.ANSWERED, answerSdp = answerSdp)
            _state.value = _state.value.copy(activeCall = updatedCall)
            val sessionDescription = SessionDescription(SessionDescription.Type.ANSWER, answerSdp)
            val applyRemoteAnswerFn = {
                pcForAnswer.setRemoteDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    Log.i("WebRtcEngine", "⚡ Remote answer SDP set directly from push payload successfully!")
                    com.example.util.logging.LksLogger.mutateCallDiagnostic(callId) {
                        if (it.remoteAnswerSetAtMs == 0L) it.remoteAnswerSetAtMs = System.currentTimeMillis()
                    }
                    drainQueuedRemoteIceCandidates()
                    scheduleZeroDelayPostAnswerAudioVerification(callId)
                    if (isDirectVideoCall || answerHasVideoNow) {
                        _state.value = _state.value.copy(
                            callType = CallType.VIDEO,
                            videoUpgradePhase = VideoUpgradePhase.NONE,
                            activeCall = _state.value.activeCall?.copy(callType = CallType.VIDEO)
                        )
                    }
                    // ⚡ Caller -> Callee reverse candidate push & REST patch:
                    // Immediately send caller's gathered TURN relay & srflx candidates to callee via FCM + REST
                    // so cross-network calls (Home Wi-Fi <-> Mobile Network / Remote Wi-Fi) have bidirectional TURN pairs.
                    scope.launch(Dispatchers.IO) {
                        fun resolveCalleeTokens(calleeNum: String): Pair<String, String> {
                            var fcm = _state.value.activeCall?.calleeFcmToken?.takeIf { it.isNotBlank() }
                                ?: currentCall.calleeFcmToken.takeIf { it.isNotBlank() } ?: ""
                            var web = _state.value.activeCall?.calleeWebToken?.takeIf { it.isNotBlank() }
                                ?: currentCall.calleeWebToken.takeIf { it.isNotBlank() } ?: ""
                            if (fcm.isBlank() && web.isBlank() && calleeNum.isNotBlank()) {
                                for (v in com.example.util.ContactsHelper.generateNumberVariations(calleeNum)) {
                                    val pair = pushTokenCache[v]
                                    if (pair != null && (pair.first.isNotBlank() || pair.second.isNotBlank())) {
                                        fcm = pair.first
                                        web = pair.second
                                        break
                                    }
                                }
                            }
                            return Pair(fcm, web)
                        }

                        val callerImportantCands = localGatheredCandidates
                            .filter { it.contains("typ relay") || it.contains("typ srflx") }
                            .sortedBy { if (it.contains("typ relay")) 0 else 1 }
                        val alreadySent = callerImportantCands.toMutableSet()
                        if (callerImportantCands.isNotEmpty()) {
                            val candsStr = callerImportantCands.take(12).joinToString(";;;")
                            val calleeNum = _state.value.activeCall?.calleeNumber?.ifBlank { currentCall.calleeNumber } ?: currentCall.calleeNumber
                            val (tFcm, tWeb) = resolveCalleeTokens(calleeNum)
                            patchCallDocViaRest(
                                callId = currentCall.callId,
                                listFields = mapOf("callerCandidates" to localGatheredCandidates.toList())
                            )
                            Log.i("WebRtcEngine", "⚡ Pushing ${callerImportantCands.size} caller TURN/SRFLX candidates to callee via FCM + REST")
                            if (calleeNum.isNotBlank()) {
                                val myPhoneNum = getEffectivePhoneNumber()
                                triggerPushNotification(
                                    calleeNumber = calleeNum,
                                    callerName = myPhoneNum,
                                    callerNumber = myPhoneNum,
                                    callType = currentCall.callType.name,
                                    callId = currentCall.callId,
                                    type = "call_candidates",
                                    explicitFcmToken = tFcm,
                                    explicitWebToken = tWeb,
                                    candidates = candsStr
                                )
                            }
                        }
                        // Also watch for new TURN relay candidates gathered after answer (cellular / cross-ISP may take 200-800ms)
                        val watchEnd = System.currentTimeMillis() + 8000L
                        while (System.currentTimeMillis() < watchEnd && !isCallTerminated(currentCall.callId) && !isPeerOrIceConnected()) {
                            delay(150)
                            val newRelayOrSrflx = localGatheredCandidates
                                .filter { (it.contains("typ relay") || it.contains("typ srflx")) && alreadySent.add(it) }
                                .sortedBy { if (it.contains("typ relay")) 0 else 1 }
                            if (newRelayOrSrflx.isNotEmpty()) {
                                val newCandsStr = newRelayOrSrflx.take(12).joinToString(";;;")
                                val calleeNum2 = _state.value.activeCall?.calleeNumber?.ifBlank { currentCall.calleeNumber } ?: currentCall.calleeNumber
                                val (tFcm2, tWeb2) = resolveCalleeTokens(calleeNum2)
                                patchCallDocViaRest(
                                    callId = currentCall.callId,
                                    listFields = mapOf("callerCandidates" to localGatheredCandidates.toList())
                                )
                                Log.i("WebRtcEngine", "⚡ Pushing ${newRelayOrSrflx.size} newly gathered caller TURN/SRFLX candidates to callee via FCM + REST")
                                if (calleeNum2.isNotBlank()) {
                                    val myPhoneNum = getEffectivePhoneNumber()
                                    triggerPushNotification(
                                        calleeNumber = calleeNum2,
                                        callerName = myPhoneNum,
                                        callerNumber = myPhoneNum,
                                        callType = currentCall.callType.name,
                                        callId = currentCall.callId,
                                        type = "call_candidates",
                                        explicitFcmToken = tFcm2,
                                        explicitWebToken = tWeb2,
                                        candidates = newCandsStr
                                    )
                                }
                            }
                        }
                    }
                }
                override fun onSetFailure(error: String?) {
                    hasProcessedAnswer = false
                    callSession.lastProcessedAnswerSdp = null
                    callSession.lastProcessedAnswerIceUfrag = null
                    callSession.lastProcessedAnswerHasVideo = false
                    Log.w("WebRtcEngine", "Failed to set remote answer from push ($error) - will fallback to Firestore")
                }
                }, sessionDescription)
            }
            if (sigStateNow == PeerConnection.SignalingState.STABLE) {
                val localOfferDesc = pcForAnswer.localDescription
                    ?: _state.value.activeCall?.offerSdp?.takeIf { it.isNotBlank() }?.let {
                        SessionDescription(SessionDescription.Type.OFFER, it)
                    }
                if (localOfferDesc != null) {
                    Log.i("WebRtcEngine", "⚡ Re-applying local offer before setting updated remote answerSdp (was STABLE)")
                    pcForAnswer.setLocalDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            applyRemoteAnswerFn()
                        }
                        override fun onSetFailure(error: String?) {
                            applyRemoteAnswerFn()
                        }
                    }, localOfferDesc)
                } else {
                    applyRemoteAnswerFn()
                }
            } else {
                applyRemoteAnswerFn()
            }
            // Note: Do NOT return early. Launch background candidate sync to ingest any TURN relay candidates uploaded after initial push
        }

        // Aggressively race Source.SERVER + REST fallback from attempt 1 (skipping stale local cache).
        // CRITICAL FOR CROSS-NETWORK CALLS: Do NOT stop polling just because a STUN (typ srflx) candidate arrived!
        // Across Home Wi-Fi <-> Mobile Network (CGNAT) or different Home Wi-Fis, STUN (srflx) often fails
        // and TURN (typ relay) is required. Keep polling until ICE actually connects (`isPeerOrIceConnected()`)
        // or TURN relay candidates are ingested and verified.
        scope.launch(Dispatchers.IO) {
            for (attempt in 1..60) {
                if ((hasProcessedAnswer && isPeerOrIceConnected()) || isCallTerminated(callId)) break
                try {
                    val (call, doc) = fetchCallDocRaceServerAndRest(
                        callId = callId,
                        timeoutMs = 3200L
                    ) { dto ->
                        val hasRelayInDoc = dto.calleeCandidates.any { it.contains("typ relay") }
                        val hasUnseenCands = dto.calleeCandidates.any { it !in processedCandidateStrings }
                        (!dto.answerSdp.isNullOrBlank() && (!hasProcessedAnswer || hasRelayInDoc || hasUnseenCands)) ||
                            dto.status == CallStatus.ENDED ||
                            dto.status == CallStatus.DECLINED ||
                            dto.status == CallStatus.MISSED
                    }
                    if (call != null) {
                        withContext(Dispatchers.Main) {
                            handleCallDocumentUpdate(call, doc, isCaller = true)
                        }
                        if (!call.answerSdp.isNullOrBlank() && isPeerOrIceConnected()) {
                            Log.i("WebRtcEngine", "⚡ Cross-network ICE connected on attempt $attempt via push flow (server/REST race)")
                            break
                        }
                        if (call.status == CallStatus.ENDED || call.status == CallStatus.DECLINED || call.status == CallStatus.MISSED) {
                            break
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.w("WebRtcEngine", "onCallAnsweredFromPush fetch attempt $attempt failed: ${e.message}")
                }
                delay(if (attempt <= 12) 120L else 220L)
            }
        }
    }

    private fun isPeerOrIceConnected(): Boolean {
        val pc = peerConnection ?: return false
        return pc.connectionState() == PeerConnection.PeerConnectionState.CONNECTED ||
            pc.iceConnectionState() == PeerConnection.IceConnectionState.CONNECTED ||
            pc.iceConnectionState() == PeerConnection.IceConnectionState.COMPLETED
    }

    fun isTransportConnected(): Boolean = isPeerOrIceConnected()

    private var coalescedCandidateSyncJob: Job? = null
    private val coalescedSyncHasRelay = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val sentPushCandidatesByCall = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    private fun getSentPushCandidatesSet(callId: String): MutableSet<String> {
        if (sentPushCandidatesByCall.size > 50) sentPushCandidatesByCall.clear()
        return sentPushCandidatesByCall.getOrPut(callId) {
            java.util.concurrent.ConcurrentHashMap.newKeySet()
        }
    }

    /**
     * Coalesces rapid ICE candidate gathering bursts (e.g., 5 srflx + 2 relay candidates within 80ms)
     * into a single batched Firestore `arrayUnion`, a single REST PATCH, and a single batched FCM push.
     * Avoids debounce starvation by never resetting an active batch timer unless a brand-new `typ relay`
     * candidate arrives (which triggers an expedited 15ms leading-edge flush).
     */
    private fun scheduleCoalescedCandidateSync(callId: String, isCaller: Boolean) {
        val hasRelayNow = localGatheredCandidates.any { it.contains("typ relay") }
        val isFirstRelayFlush = hasRelayNow && coalescedSyncHasRelay.add(callId)
        if (coalescedCandidateSyncJob?.isActive == true && !isFirstRelayFlush) {
            return
        }
        coalescedCandidateSyncJob?.cancel()
        val batchDelayMs = if (isFirstRelayFlush) 15L else 75L
        coalescedCandidateSyncJob = scope.launch(Dispatchers.IO) {
            delay(batchDelayMs)
            if (isCallTerminated(callId)) return@launch
            val prioritizedLocalCands = localGatheredCandidates
                .sortedBy { c ->
                    when {
                        c.contains("typ relay") -> 0
                        c.contains("typ srflx") -> 1
                        else -> 2
                    }
                }
                .take(15)
            if (prioritizedLocalCands.isEmpty()) return@launch

            val fieldName = if (isCaller) "callerCandidates" else "calleeCandidates"
            try {
                firestore.collection("calls").document(callId)
                    .update(fieldName, com.google.firebase.firestore.FieldValue.arrayUnion(*prioritizedLocalCands.toTypedArray()))
                    .addOnFailureListener {
                        try {
                            firestore.collection("calls").document(callId)
                                .set(mapOf(fieldName to prioritizedLocalCands), com.google.firebase.firestore.SetOptions.merge())
                        } catch (_: Exception) {}
                    }
            } catch (_: Exception) {}

            val hasImportant = prioritizedLocalCands.any { it.contains("typ relay") || it.contains("typ srflx") }
            if (hasImportant) {
                patchCallDocViaRest(callId, listFields = mapOf(fieldName to prioritizedLocalCands))
            }

            if (!isPeerOrIceConnected()) {
                val sentSet = getSentPushCandidatesSet(callId)
                val newImportantCands = prioritizedLocalCands.filter {
                    (it.contains("typ relay") || it.contains("typ srflx")) && sentSet.add(it)
                }
                if (newImportantCands.isNotEmpty()) {
                    val batchedCandsStr = newImportantCands.joinToString(";;;")
                    val activeCall = _state.value.activeCall
                    if (isCaller) {
                        val calleeNum = activeCall?.calleeNumber ?: ""
                        if (calleeNum.isNotBlank() && !isCallTerminated(callId)) {
                            val tFcm = activeCall?.calleeFcmToken?.ifBlank { pushTokenCache[calleeNum]?.first ?: "" } ?: ""
                            val tWeb = activeCall?.calleeWebToken?.ifBlank { pushTokenCache[calleeNum]?.second ?: "" } ?: ""
                            val myPhoneNum = getEffectivePhoneNumber()
                            Log.i("WebRtcEngine", "⚡ Batched push of ${newImportantCands.size} caller TURN/SRFLX candidates to $calleeNum")
                            triggerPushNotification(
                                calleeNumber = calleeNum,
                                callerName = myPhoneNum,
                                callerNumber = myPhoneNum,
                                callType = (activeCall?.callType ?: CallType.AUDIO).name,
                                callId = callId,
                                type = "call_candidates",
                                explicitFcmToken = tFcm,
                                explicitWebToken = tWeb,
                                candidates = batchedCandsStr
                            )
                        }
                    } else {
                        val callerNum = resolveCallerNumberForCall(callId, activeCall?.callerNumber)
                        if (callerNum.isNotBlank() && !isCallTerminated(callId)) {
                            val (tFcm, tWeb) = resolveCallerTokensForCall(callId, callerNum, activeCall)
                            val myPhoneNum = getEffectivePhoneNumber()
                            Log.i("WebRtcEngine", "⚡ Batched push of ${newImportantCands.size} callee TURN/SRFLX candidates to $callerNum")
                            triggerPushNotification(
                                calleeNumber = callerNum,
                                callerName = myPhoneNum,
                                callerNumber = myPhoneNum,
                                callType = (activeCall?.callType ?: CallType.AUDIO).name,
                                callId = callId,
                                type = "call_candidates",
                                explicitFcmToken = tFcm,
                                explicitWebToken = tWeb,
                                candidates = batchedCandsStr
                            )
                        }
                    }
                }
            }
        }
    }

    private fun ensureMediaTracksAttachedForAnswer(pc: PeerConnection, callType: CallType) {
        if (callType == CallType.VIDEO) {
            if (_state.value.localVideoTrack == null) {
                createVideoTrack(startCaptureNow = true)
            } else {
                startVideoCaptureIfNeeded()
            }
            _state.value.localVideoTrack?.let { vTrack ->
                attachLocalVideoTrackToPeerConnection(pc, vTrack)
            }
        }
        if (localAudioTrack == null) {
            createAudioTrack()
        }
        localAudioTrack?.let { aTrack ->
            val shouldEnable = (_state.value.callStatus == CallStatus.ANSWERED || _state.value.callStatus == CallStatus.CALLING)
            aTrack.setEnabled(shouldEnable && !_state.value.isMuted && !_state.value.isOnHold)
            if (pc.senders.none { it.track()?.kind() == "audio" }) {
                try {
                    pc.addTrack(aTrack, listOf("ARDAMS"))
                    configureAudioSenderForHdVoice(pc, _state.value.networkQualityBars)
                } catch (e: Exception) {
                    Log.w("WebRtcEngine", "Failed to attach audio track to pre-warmed PC: ${e.message}")
                }
            }
        }
    }

    private fun reuseOrCreatePeerConnectionForAnswer(callId: String, callType: CallType) {
        ensureCachedIceServersLoaded()
        ensureWebRtcInitialized()
        val existingPc = peerConnection
        val state = try { existingPc?.connectionState() } catch (_: Exception) { null }
        val canReuse = existingPc != null &&
            preWarmedCallId == callId &&
            state != PeerConnection.PeerConnectionState.CLOSED &&
            state != PeerConnection.PeerConnectionState.FAILED
        if (canReuse && existingPc != null) {
            Log.i("WebRtcEngine", "⚡ Reusing existing PeerConnection + ICE/TURN pool for $callId")
            preWarmedCallId = callId
            preWarmDone = false
            ensureMediaTracksAttachedForAnswer(existingPc, callType)
        } else {
            createPeerConnection(isCaller = false, callId = callId, isPreWarm = false)
        }
    }

    private fun createPeerConnection(isCaller: Boolean, callId: String, isPreWarm: Boolean = false) {
        ensureCachedIceServersLoaded()
        ensureWebRtcInitialized()
        // Industry Standard: Guarantee complete cleanup of any previous native connection/tracks
        unregisterNetworkHandoffCallback()
        cleanupMediaAndPeerConnection()
        preWarmedCallId = callId
        preWarmDone = isPreWarm
        localGatheredCandidates.clear()
        coalescedSyncHasRelay.remove(callId)
        hasProcessedOffer = false
        callSession.lastProcessedOfferSdp = null
        callSession.lastProcessedOfferIceUfrag = null
        callSession.lastProcessedOfferHasVideo = false
        hasProcessedAnswer = false
        callSession.lastProcessedAnswerSdp = null
        callSession.lastProcessedAnswerIceUfrag = null
        callSession.lastProcessedAnswerHasVideo = false

        val rtcConfig = buildRtcConfiguration(iceServers)
        callSession.lastAppliedTurnUsername = IceTurnConfigManager.getCloudflareTurnUsername(iceServers)
        
        peerConnection = peerConnectionFactory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                if (_state.value.activeCall?.callId != callId) return
                Log.d("WebRtcEngine", "onConnectionChange: $newState (callId=$callId)")
                if (newState == PeerConnection.PeerConnectionState.CONNECTED) {
                    reconnectJob?.cancel()
                    reconnectJob = null
                    callSession.iceConnectedAtMs = System.currentTimeMillis()
                    callSession.iceRestartInFlight = false
                    callSession.consecutiveZeroInboundWindows = 0
                    callSession.consecutiveSevereLossWindows = 0
                    callSession.consecutiveWeakWindows = 0
                    val currentStatus = _state.value.callStatus
                    if (currentStatus == CallStatus.ANSWERED) {
                        _state.value = _state.value.copy(
                            connectionStatusText = "Connected"
                        )
                        scheduleZeroDelayPostAnswerAudioVerification(callId)
                        com.example.util.CallSoundEffectsManager.stopRingbackTone()
                        if (timerJob == null || _state.value.callStartedAtMillis == 0L) {
                            startCallTimer()
                        }
                        if (!isCaller) {
                            val localAns = try {
                                peerConnection?.localDescription?.takeIf { it.type == SessionDescription.Type.ANSWER }?.description
                            } catch (_: Exception) { null }
                            sendPeerAnsweredSignal(callId, localAns)
                        }
                    } else if (isCaller && currentStatus == CallStatus.RINGING) {
                        syncAnswerStateOnConnectedRinging(callId)
                    }
                } else if (newState == PeerConnection.PeerConnectionState.DISCONNECTED) {
                    Log.i("WebRtcEngine", "PeerConnectionState=DISCONNECTED for $callId — immediately checking if remote peer hung up")
                    verifyRemoteHangupOnTransportDisconnect(callId, isCaller)
                } else if (newState == PeerConnection.PeerConnectionState.CLOSED) {
                    Log.i("WebRtcEngine", "PeerConnectionState=CLOSED for $callId — checking remote hangup")
                    verifyRemoteHangupOnTransportDisconnect(callId, isCaller)
                } else if (newState == PeerConnection.PeerConnectionState.FAILED) {
                    // Check immediately if remote peer ended the call before attempting seamless ICE restart
                    verifyRemoteHangupOnTransportDisconnect(callId, isCaller)
                    Log.w("WebRtcEngine", "PeerConnectionState=FAILED for $callId — delegating to seamless ICE restart recovery")
                    triggerSeamlessIceRestart(callId, isCaller, isFatalOrHandoff = true)
                }
            }
            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                if (_state.value.activeCall?.callId != callId) return
                Log.d("WebRtcEngine", "onIceConnectionChange: $newState (callId=$callId)")
                when (newState) {
                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                        reconnectJob?.cancel()
                        reconnectJob = null
                        val nowConnected = System.currentTimeMillis()
                        callSession.iceConnectedAtMs = nowConnected
                        callSession.iceRestartInFlight = false
                        callSession.consecutiveZeroInboundWindows = 0
                        callSession.consecutiveSevereLossWindows = 0
                        callSession.consecutiveWeakWindows = 0
                        var postAnswerMs = -1L
                        var localSdpToIceMs = -1L
                        com.example.util.logging.LksLogger.mutateCallDiagnostic(callId) {
                            if (it.iceConnectedAtMs == 0L) it.iceConnectedAtMs = nowConnected
                            if (it.answeredAtMs > 0L) postAnswerMs = nowConnected - it.answeredAtMs
                            if (it.localAnswerSetAtMs > 0L) localSdpToIceMs = nowConnected - it.localAnswerSetAtMs
                        }
                        com.example.util.logging.LksLogger.event(
                            "WEBRTC_ICE",
                            "CALL_TALK_READY",
                            mapOf(
                                "callId" to callId,
                                "state" to newState.name,
                                "isCaller" to isCaller,
                                "postAnswerMs" to postAnswerMs,
                                "localSdpToIceMs" to localSdpToIceMs
                            )
                        )
                        val currentStatus = _state.value.callStatus
                        if (currentStatus == CallStatus.ANSWERED) {
                            _state.value = _state.value.copy(
                                connectionStatusText = "Connected"
                            )
                            scheduleZeroDelayPostAnswerAudioVerification(callId)
                            configureAudioSenderForHdVoice(peerConnection, _state.value.networkQualityBars)
                            com.example.util.CallSoundEffectsManager.stopRingbackTone()
                            if (timerJob == null || _state.value.callStartedAtMillis == 0L) {
                                startCallTimer()
                            }
                            if (!isCaller) {
                                val localAns = try {
                                    peerConnection?.localDescription?.takeIf { it.type == SessionDescription.Type.ANSWER }?.description
                                } catch (_: Exception) { null }
                                sendPeerAnsweredSignal(callId, localAns)
                            }
                        } else if (isCaller && currentStatus == CallStatus.RINGING) {
                            syncAnswerStateOnConnectedRinging(callId)
                        }
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        com.example.util.logging.LksLogger.event(
                            "WEBRTC_ICE",
                            "ICE_DISCONNECTED_RECOVERING",
                            mapOf("callId" to callId, "isCaller" to isCaller)
                        )
                        // Immediately check whether the peer just cut the call (0ms, 350ms, 900ms)
                        // so we hang up in <200ms instead of showing Reconnecting for 25s!
                        verifyRemoteHangupOnTransportDisconnect(callId, isCaller)
                        if (_state.value.callStatus == CallStatus.ANSWERED) {
                            _state.value = _state.value.copy(connectionStatusText = "Reconnecting...")
                        }
                        if (reconnectJob == null || reconnectJob?.isActive == false) {
                            reconnectJob = scope.launch {
                                // Proactive recovery: after 3.5s of disconnection, trigger proactive ICE restart
                                delay(3500)
                                if (isActive && _state.value.activeCall?.callId == callId &&
                                    _state.value.callStatus == CallStatus.ANSWERED &&
                                    (peerConnection?.iceConnectionState() == PeerConnection.IceConnectionState.DISCONNECTED ||
                                     peerConnection?.iceConnectionState() == PeerConnection.IceConnectionState.FAILED)) {
                                    verifyRemoteHangupOnTransportDisconnect(callId, isCaller)
                                    Log.i("WebRtcEngine", "ICE DISCONNECTED for 3.5s ── triggering proactive ICE restart")
                                    triggerSeamlessIceRestart(callId, isCaller, isFatalOrHandoff = true)
                                }
                                delay(18000)
                                if (_state.value.activeCall?.callId == callId &&
                                    _state.value.callStatus == CallStatus.ANSWERED &&
                                    peerConnection?.iceConnectionState() != PeerConnection.IceConnectionState.CONNECTED &&
                                    peerConnection?.iceConnectionState() != PeerConnection.IceConnectionState.COMPLETED) {
                                    Log.w("WebRtcEngine", "ICE DISCONNECTED 21.5s timeout — ending call")
                                    endCallInternalLocal(CallStatus.ENDED)
                                }
                            }
                        }
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        verifyRemoteHangupOnTransportDisconnect(callId, isCaller)
                        com.example.util.logging.LksLogger.mutateCallDiagnostic(callId) {
                            it.iceFailureCount += 1
                        }
                        com.example.util.logging.LksLogger.errorEvent(
                            subsystem = "WEBRTC_ICE",
                            errorName = "ICE_CONNECTION_FAILED_RESTARTING",
                            details = mapOf("callId" to callId, "isCaller" to isCaller, "localCandidates" to localGatheredCandidates.size),
                            autoUploadToCloud = true
                        )
                        if (_state.value.callStatus == CallStatus.ANSWERED) {
                            _state.value = _state.value.copy(connectionStatusText = "Connection Failed • Retrying...")
                        }
                        triggerSeamlessIceRestart(callId, isCaller, isFatalOrHandoff = true)
                        if (reconnectJob == null || reconnectJob?.isActive == false) {
                            reconnectJob = scope.launch {
                                delay(15000)
                                if (_state.value.activeCall?.callId == callId &&
                                    _state.value.callStatus == CallStatus.ANSWERED &&
                                    !isPeerOrIceConnected()) {
                                    Log.w("WebRtcEngine", "ICE FAILED timeout — ending call")
                                    endCallInternalLocal(CallStatus.FAILED)
                                }
                            }
                        }
                    }
                    PeerConnection.IceConnectionState.CLOSED -> {
                        reconnectJob?.cancel()
                        reconnectJob = null
                        verifyRemoteHangupOnTransportDisconnect(callId, isCaller)
                    }
                    else -> {}
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate != null) {
                    val compact = "${candidate.sdpMid}|${candidate.sdpMLineIndex}|${candidate.sdp}"
                    localGatheredCandidates.add(compact)
                    val candType = candidate.sdp.split(" ").getOrNull(7) ?: "unknown"
                    com.example.util.logging.LksLogger.mutateCallDiagnostic(callId) {
                        it.localCandsCount += 1
                        if (candType == "relay") it.localRelayCount += 1
                    }
                    Log.i("WebRtcEngine", "❄️ Local ICE candidate gathered: mid=${candidate.sdpMid} idx=${candidate.sdpMLineIndex} type=$candType sdp=${candidate.sdp}")
                    sendIceCandidate(callId, candidate, isCaller)
                    // Coalesce candidate bursts (85ms debounce) into 1 arrayUnion + 1 REST patch + 1 batched FCM push
                    scheduleCoalescedCandidateSync(callId, isCaller)
                }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {
                val shouldEnable = _state.value.callStatus == CallStatus.ANSWERED
                stream?.audioTracks?.forEach { audioTrack ->
                    try {
                        audioTrack.setEnabled(shouldEnable)
                        audioTrack.setVolume(if (shouldEnable) 1.0 else 0.0)
                        Log.i("WebRtcEngine", "Remote AudioTrack from stream: ${audioTrack.id()}, enabled=$shouldEnable")
                        if (shouldEnable) {
                            audioRouteManager.reassertCurrentRoute()
                            hookWebRtcAudioTrackPlayout()
                        }
                    } catch (e: Exception) {
                        Log.w("WebRtcEngine", "Failed to enable remote AudioTrack: ${e.message}")
                    }
                }
            }
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dataChannel: DataChannel?) {
                if (dataChannel != null) {
                    Log.i("WebRtcEngine", "⚡ P2P Control DataChannel received from peer: ${dataChannel.label()}")
                    registerControlDataChannel(dataChannel, callId)
                }
            }
            override fun onRenegotiationNeeded() {}
            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track() ?: return
                handleRemoteTrackAdded(track)
            }
            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                val track = receiver?.track() ?: return
                handleRemoteTrackAdded(track)
            }
        })

        if (isCaller) {
            try {
                val dcInit = DataChannel.Init().apply {
                    ordered = true
                }
                val dc = peerConnection?.createDataChannel("lks_control", dcInit)
                if (dc != null) {
                    registerControlDataChannel(dc, callId)
                }
            } catch (e: Exception) {
                Log.w("WebRtcEngine", "Failed to create lks_control DataChannel: ${e.message}")
            }
        }

        if (!isPreWarm) {
            if (_state.value.callType == CallType.VIDEO) {
                val startCapture = isCaller || _state.value.callStatus == CallStatus.ANSWERED
                createVideoTrack(startCaptureNow = startCapture)
                _state.value.localVideoTrack?.let {
                    peerConnection?.let { pc -> attachLocalVideoTrackToPeerConnection(pc, it) }
                }
            }

            createAudioTrack()
            localAudioTrack?.let {
                peerConnection?.addTrack(it, listOf("ARDAMS"))
                configureAudioSenderForHdVoice(peerConnection, _state.value.networkQualityBars)
            }
        } else {
            Log.i("WebRtcEngine", "🛡️ Pre-warm PeerConnection created for $callId (iceCandidatePoolSize=3, audio/remoteSDP deferred until Answer)")
        }
    }

    private fun handleRemoteTrackAdded(track: MediaStreamTrack) {
        scope.launch {
            val shouldEnable = _state.value.callStatus == CallStatus.ANSWERED
            val isPcConnectedNow = isPeerOrIceConnected()
            if (shouldEnable) {
                _state.value = _state.value.copy(
                    connectionStatusText = if (isPcConnectedNow) "Connected" else "Connecting audio..."
                )
            }
            if (track is VideoTrack) {
                Log.i("WebRtcEngine", "📹 Remote VideoTrack received (${track.id()}) — activating live video view")
                videoUpgradeWatchdogJob?.cancel()
                videoUpgradeWatchdogJob = null
                callSession.isVideoUpgradeInFlight = false
                _state.value = _state.value.copy(
                    remoteVideoTrack = track,
                    callType = CallType.VIDEO,
                    videoUpgradePhase = VideoUpgradePhase.NONE,
                    connectionStatusText = if (isPcConnectedNow) "Connected" else "Connecting video..."
                )
            } else if (track is AudioTrack) {
                try {
                    track.setEnabled(shouldEnable)
                    track.setVolume(if (shouldEnable) 1.0 else 0.0)
                    Log.i("WebRtcEngine", "Remote AudioTrack enabled=$shouldEnable: ${track.id()}")
                    if (shouldEnable) {
                        audioRouteManager.reassertCurrentRoute()
                        hookWebRtcAudioTrackPlayout()
                    }
                } catch (e: Exception) {
                    Log.w("WebRtcEngine", "Failed to configure remote AudioTrack: ${e.message}")
                }
            }
        }
    }

    private fun attachLocalVideoTrackToPeerConnection(pc: PeerConnection, track: VideoTrack) {
        try {
            val existingVideoTransceiver = try {
                pc.transceivers.lastOrNull { t ->
                    t.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO && !t.isStopped
                } ?: pc.transceivers.lastOrNull { t ->
                    t.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
                }
            } catch (_: Throwable) {
                null
            }
            if (existingVideoTransceiver != null) {
                existingVideoTransceiver.sender.setTrack(track, false)
                try {
                    existingVideoTransceiver.direction = RtpTransceiver.RtpTransceiverDirection.SEND_RECV
                } catch (_: Throwable) {}
                Log.i("WebRtcEngine", "Attached local VideoTrack to existing Unified Plan VIDEO transceiver (SEND_RECV)")
                return
            }
            val audioSender = pc.senders.find { it.track()?.kind() == "audio" }
            val vacantVideoSender = pc.senders.find { it != audioSender && (it.track() == null || it.track()?.kind() == "video") }
            if (vacantVideoSender != null && vacantVideoSender.setTrack(track, false)) {
                Log.i("WebRtcEngine", "Reused existing RtpSender for local VideoTrack")
                return
            }
            pc.addTrack(track, listOf("ARDAMS"))
            Log.i("WebRtcEngine", "Added new local VideoTrack to PeerConnection via addTrack")
        } catch (e: Exception) {
            Log.w("WebRtcEngine", "attachLocalVideoTrackToPeerConnection failed: ${e.message}")
        }
    }

    private fun registerControlDataChannel(dc: DataChannel, callId: String) {
        controlDataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                val st = dc.state()
                Log.d("WebRtcEngine", "Control DataChannel state=$st for $callId")
                if (st == DataChannel.State.OPEN &&
                    !_state.value.isCaller &&
                    _state.value.callStatus == CallStatus.ANSWERED &&
                    _state.value.activeCall?.callId == callId
                ) {
                    val localAns = try {
                        peerConnection?.localDescription?.takeIf { it.type == SessionDescription.Type.ANSWER }?.description
                    } catch (_: Exception) { null }
                    sendPeerAnsweredSignal(callId, localAns)
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null) return
                try {
                    val data = buffer.data
                    val bytes = ByteArray(data.remaining())
                    data.get(bytes)
                    val msg = String(bytes, Charsets.UTF_8)
                    handleControlChannelMessage(callId, msg)
                } catch (e: Exception) {
                    Log.w("WebRtcEngine", "Failed to parse DataChannel control message: ${e.message}")
                }
            }
        })
    }

    private fun sendControlSignal(type: String, payload: String = ""): Boolean {
        val dc = controlDataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        return try {
            val raw = "$type|$payload"
            val bytes = raw.toByteArray(Charsets.UTF_8)
            val buf = java.nio.ByteBuffer.allocateDirect(bytes.size).apply {
                put(bytes)
                flip()
            }
            val sent = dc.send(DataChannel.Buffer(buf, false))
            if (sent) {
                Log.i("WebRtcEngine", "⚡ Sent instant P2P DataChannel control signal: $type (${bytes.size} bytes)")
            }
            sent
        } catch (e: Exception) {
            Log.w("WebRtcEngine", "sendControlSignal failed for $type: ${e.message}")
            false
        }
    }

    /**
     * Sends an instant (<20ms) P2P DataChannel pickup notification to the Caller so the Caller's UI
     * never stays stuck on "Ringing..." when the early PRANSWER ICE tunnel connects before FCM/Firestore.
     */
    private fun sendPeerAnsweredSignal(callId: String, answerSdp: String? = null) {
        if (callId.isBlank()) return
        val payload = if (!answerSdp.isNullOrBlank()) "$callId|$answerSdp" else callId
        sendControlSignal("PEER_ANSWERED", payload)
    }

    /**
     * If Early ICE Tunnel (PRANSWER) finishes connecting on the caller while still in RINGING
     * (e.g. callee answered and ICE connected, but callee's push/REST write was delayed on mobile data),
     * perform one fast REST check against the call doc so the caller unmutes promptly instead of staying
     * stuck in RINGING with durationSec=0.
     */
    @Volatile
    private var lastConnectedRingingCheckCallId: String? = null
    @Volatile
    private var lastConnectedRingingCheckAtMs: Long = 0L

    private fun syncAnswerStateOnConnectedRinging(callId: String) {
        val now = System.currentTimeMillis()
        if (lastConnectedRingingCheckCallId == callId && (now - lastConnectedRingingCheckAtMs) < 3_000L) {
            return
        }
        lastConnectedRingingCheckCallId = callId
        lastConnectedRingingCheckAtMs = now
        scope.launch(Dispatchers.IO) {
            try {
                val freshDto = withTimeoutOrNull(2500L) {
                    restClient.fetchCallDocViaRestSuspend(callId)
                } ?: return@launch
                if (_state.value.activeCall?.callId == callId &&
                    _state.value.callStatus == CallStatus.RINGING &&
                    !isCallTerminated(callId)
                ) {
                    withContext(Dispatchers.Main) {
                        if (_state.value.activeCall?.callId == callId &&
                            _state.value.callStatus == CallStatus.RINGING &&
                            !isCallTerminated(callId)
                        ) {
                            handleCallDocumentUpdate(freshDto, null, true)
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun handleControlChannelMessage(callId: String, rawMessage: String) {
        val separatorIdx = rawMessage.indexOf('|')
        val type = if (separatorIdx >= 0) rawMessage.substring(0, separatorIdx) else rawMessage
        val payload = if (separatorIdx >= 0) rawMessage.substring(separatorIdx + 1) else ""
        Log.i("WebRtcEngine", "⚡ Received instant P2P DataChannel control signal: $type for $callId")
        scope.launch(Dispatchers.Main) {
            val activeId = _state.value.activeCall?.callId ?: activeCallSessionId
            if (activeId != null && activeId != callId) return@launch
            when (type) {
                "VIDEO_UPGRADE_REQ" -> {
                    if (_state.value.callType == CallType.AUDIO && !isDirectVideoCall) {
                        callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
                        val updatedCall = _state.value.activeCall?.copy(
                            videoUpgradeStatus = com.example.data.model.VideoUpgradeStatus.REQUESTED,
                            videoUpgradeRequestedBy = payload.ifBlank { _state.value.activeCall?.videoUpgradeRequestedBy }
                        )
                        _state.value = _state.value.copy(
                            activeCall = updatedCall,
                            videoUpgradePhase = VideoUpgradePhase.INCOMING_REQUESTED
                        )
                    }
                }
                "VIDEO_UPGRADE_ACC" -> {
                    callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
                    val updatedCall = _state.value.activeCall?.copy(
                        videoUpgradeStatus = com.example.data.model.VideoUpgradeStatus.ACCEPTED,
                        callType = CallType.VIDEO
                    )
                    _state.value = _state.value.copy(
                        activeCall = updatedCall,
                        videoUpgradePhase = VideoUpgradePhase.ACCEPTED
                    )
                    if (_state.value.callType == CallType.AUDIO) {
                        executeVideoUpgrade(_state.value.isCaller)
                    }
                }
                "VIDEO_UPGRADE_DEC" -> {
                    callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
                    if (_state.value.callType == CallType.VIDEO) {
                        revertToAudioCall("Video Declined • Switched to Audio")
                    }
                    if (_state.value.videoUpgradePhase == VideoUpgradePhase.OUTGOING_REQUESTED) {
                        _state.value = _state.value.copy(
                            connectionStatusText = "Video Request Declined",
                            videoUpgradePhase = VideoUpgradePhase.DECLINED
                        )
                        scope.launch {
                            delay(3000)
                            if (_state.value.callStatus == CallStatus.ANSWERED && _state.value.callType == CallType.AUDIO) {
                                _state.value = _state.value.copy(
                                    connectionStatusText = if (isPeerOrIceConnected()) "Connected" else "Connecting audio...",
                                    videoUpgradePhase = VideoUpgradePhase.NONE
                                )
                            }
                        }
                    }
                }
                "VIDEO_UPGRADE_CANCEL" -> {
                    callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
                    if (_state.value.videoUpgradePhase == VideoUpgradePhase.INCOMING_REQUESTED) {
                        _state.value = _state.value.copy(
                            activeCall = _state.value.activeCall?.copy(
                                videoUpgradeStatus = null,
                                videoUpgradeRequestedBy = null
                            ),
                            videoUpgradePhase = VideoUpgradePhase.NONE
                        )
                    }
                }
                "VIDEO_DOWNGRADE_AUDIO" -> {
                    callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
                    if (_state.value.callType == CallType.VIDEO) {
                        revertToAudioCall("Switched to Audio")
                    }
                }
                "VIDEO_RENEG_OFFER" -> {
                    if (payload.isNotBlank() && !_state.value.isCaller) {
                        callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
                        cachedIncomingOfferSdp = payload
                        val cur = _state.value.activeCall
                        if (cur != null) {
                            _state.value = _state.value.copy(
                                activeCall = cur.copy(offerSdp = payload, callType = CallType.VIDEO)
                            )
                        }
                        if (_state.value.callType == CallType.AUDIO) {
                            executeVideoUpgrade(isCaller = false)
                        }
                        hasProcessedOffer = false
                        processOfferSdpIfAvailable()
                    }
                }
                "VIDEO_RENEG_ANSWER" -> {
                    if (payload.isNotBlank() && _state.value.isCaller) {
                        callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
                        val pc = peerConnection
                        if (pc != null && pc.signalingState() == PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                            hasProcessedAnswer = true
                            callSession.lastProcessedAnswerSdp = payload
                            callSession.lastProcessedAnswerIceUfrag = IceTurnConfigManager.extractIceUfrag(payload)
                            callSession.lastProcessedAnswerHasVideo = IceTurnConfigManager.hasVideoMediaSection(payload)
                            val sessionDescription = SessionDescription(SessionDescription.Type.ANSWER, payload)
                            pc.setRemoteDescription(object : SimpleSdpObserver() {
                                override fun onSetSuccess() {
                                    Log.i("WebRtcEngine", "⚡ Video renegotiation ANSWER applied in 0ms via P2P DataChannel!")
                                    drainQueuedRemoteIceCandidates()
                                    unmuteAllAudioTracks()
                                }
                                override fun onSetFailure(error: String?) {
                                    Log.w("WebRtcEngine", "DataChannel video answer setRemoteDescription failed: $error")
                                    hasProcessedAnswer = false
                                }
                            }, sessionDescription)
                        }
                    }
                }
                "PEER_MUTE" -> {
                    val peerMuted = payload == "1" || payload.equals("true", ignoreCase = true)
                    _state.value = _state.value.copy(isRemoteMuted = peerMuted)
                }
                "PEER_CAM" -> {
                    val peerCamOn = payload != "0" && !payload.equals("false", ignoreCase = true)
                    _state.value = _state.value.copy(isRemoteCameraOn = peerCamOn)
                }
                "PEER_HOLD" -> {
                    val parts = payload.split("|", limit = 2)
                    val isPeerHold = parts.firstOrNull() == "1" || parts.firstOrNull().equals("true", ignoreCase = true)
                    val currentPhase = _state.value.holdPhase
                    val targetPhase = IceTurnConfigManager.resolveRemoteHoldPhase(
                        currentPhase = currentPhase,
                        remoteHold = isPeerHold,
                        isHeldByMe = false
                    )
                    if (currentPhase != targetPhase) {
                        val statusMsg = when (targetPhase) {
                            CallHoldPhase.ACTIVE -> if (isPeerOrIceConnected()) "Connected" else "Connecting audio..."
                            CallHoldPhase.REMOTE_HOLD -> "Call On Hold (Other Party)"
                            CallHoldPhase.LOCAL_HOLD -> "Call On Hold"
                            CallHoldPhase.CELLULAR_HOLD -> "On Hold (Cellular Call)"
                        }
                        _state.value = _state.value.copy(
                            holdPhase = targetPhase,
                            connectionStatusText = statusMsg
                        )
                        if (targetPhase != CallHoldPhase.ACTIVE) {
                            com.example.util.CallSoundEffectsManager.playHoldTone(context)
                            localAudioTrack?.setEnabled(false)
                            _state.value.localVideoTrack?.setEnabled(false)
                            try {
                                val receivers = peerConnection?.receivers ?: emptyList()
                                for (receiver in receivers) {
                                    (receiver.track() as? AudioTrack)?.setVolume(0.0)
                                }
                            } catch (_: Exception) {}
                        } else {
                            callSession.consecutiveZeroInboundWindows = 0
                            callSession.consecutiveSevereLossWindows = 0
                            callSession.hasSeededStatsBaseline = false
                            com.example.util.CallSoundEffectsManager.playUnholdTone(context)
                            _state.value.localVideoTrack?.setEnabled(_state.value.isCameraOn)
                            unmuteAllAudioTracks()
                            configureAudioSenderForHdVoice(peerConnection, _state.value.networkQualityBars)
                        }
                    } else if (currentPhase == CallHoldPhase.LOCAL_HOLD || currentPhase == CallHoldPhase.CELLULAR_HOLD) {
                        Log.d("WebRtcEngine", "🛡️ Ignoring PEER_HOLD=$isPeerHold while locally held ($currentPhase)")
                    }
                }
                "PEER_ANSWERED" -> {
                    val parts = payload.split("|", limit = 2)
                    val answeredCallId = parts.firstOrNull().orEmpty().ifBlank { callId }
                    val inBandAnswerSdp = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
                    val activeCall = _state.value.activeCall
                    if (_state.value.isCaller && activeCall?.callId == answeredCallId) {
                        Log.i("WebRtcEngine", "⚡ Received instant P2P DataChannel PEER_ANSWERED for $answeredCallId (hasAnswerSdp=${inBandAnswerSdp != null})")
                        com.example.util.logging.LksLogger.event(
                            "CALL_ENGINE",
                            "CALL_ANSWERED_DATACHANNEL",
                            mapOf("callId" to answeredCallId, "hasInBandAnswerSdp" to (inBandAnswerSdp != null))
                        )
                        onCallAnsweredFromPush(answeredCallId, inBandAnswerSdp, null)
                    }
                }
            }
        }
    }

    fun sendRingingAckPush(
        callerNumber: String,
        callId: String,
        callerFcmToken: String?,
        callerWebToken: String?,
        callerTuneTitle: String? = null,
        callerTuneUrl: String? = null,
        callerTuneStartMs: Long = 0L
    ) {
        val myNumber = getEffectivePhoneNumber()
        triggerPushNotification(
            calleeNumber = callerNumber,
            callerName = "LKS Callee",
            callerNumber = myNumber,
            callType = "AUDIO",
            callId = callId,
            type = "call_ringing",
            explicitFcmToken = callerFcmToken,
            explicitWebToken = callerWebToken,
            callerTuneTitle = callerTuneTitle,
            callerTuneUrl = callerTuneUrl,
            callerTuneStartMs = callerTuneStartMs
        )
    }

    fun sendBusyAckPush(
        callerNumber: String,
        callId: String,
        callerFcmToken: String?,
        callerWebToken: String?
    ) {
        val myNumber = getEffectivePhoneNumber()
        val currentName = FirebaseManager.getInstance(context).currentUser.value?.displayName ?: myNumber
        triggerPushNotification(
            calleeNumber = callerNumber,
            callerName = currentName,
            callerNumber = myNumber,
            callType = "AUDIO",
            callId = callId,
            type = "call_declined",
            reason = "busy",
            explicitFcmToken = callerFcmToken,
            explicitWebToken = callerWebToken
        )
    }

    private fun sendIceCandidate(callId: String, candidate: IceCandidate, isCaller: Boolean) {
        signalingManager.sendIceCandidate(callId, candidate, isCaller)
    }

    fun addCandidateDirect(compactStr: String) {
        if (compactStr.isBlank() || !processedCandidateStrings.add(compactStr)) return
        val parts = compactStr.split("|", limit = 3)
        if (parts.size == 3) {
            val activeCid = _state.value.activeCall?.callId ?: activeCallSessionId ?: ""
            if (activeCid.isNotBlank()) {
                val isRelay = parts[2].contains("typ relay")
                com.example.util.logging.LksLogger.mutateCallDiagnostic(activeCid) {
                    it.remoteCandsCount += 1
                    if (isRelay) it.remoteRelayCount += 1
                }
            }
            val lineIndex = parts[1].toIntOrNull() ?: 0
            val candidate = IceCandidate(parts[0], lineIndex, parts[2])
            val pc = peerConnection
            if (pc != null && pc.remoteDescription != null) {
                Log.i("WebRtcEngine", "❄️ Added remote candidate directly: mid=${parts[0]} sdp=${parts[2]}")
                pc.addIceCandidate(candidate)
            } else {
                synchronized(queuedRemoteIceCandidates) {
                    queuedRemoteIceCandidates.add(candidate)
                }
                Log.i("WebRtcEngine", "❄️ Queued remote candidate: mid=${parts[0]} (awaiting remoteDescription)")
                // Re-check immediately in case remoteDescription was set on the WebRTC signaling thread
                // concurrently while we were acquiring the queue lock
                val pcNow = peerConnection
                if (pcNow != null && pcNow.remoteDescription != null) {
                    drainQueuedRemoteIceCandidates()
                }
            }
        }
    }

    fun addCandidatesFromPush(candidatesStr: String) {
        if (candidatesStr.isBlank()) return
        Log.i("WebRtcEngine", "⚡ Ingesting in-band push ICE candidates: $candidatesStr")
        val list = candidatesStr.split(";;;")
        for (item in list) {
            addCandidateDirect(item)
        }
    }

    private fun listenForIceCandidates(callId: String, isCaller: Boolean) {
        signalingManager.listenForIceCandidates(callId, isCaller) { dto ->
            addCandidateDirect("${dto.sdpMid}|${dto.sdpMLineIndex}|${dto.sdpCandidate}")
        }
    }

    private fun drainQueuedRemoteIceCandidates() {
        val pc = peerConnection ?: return
        synchronized(queuedRemoteIceCandidates) {
            if (queuedRemoteIceCandidates.isNotEmpty()) {
                Log.i("WebRtcEngine", "⚡ Draining ${queuedRemoteIceCandidates.size} queued ICE candidates to PeerConnection")
                for (candidate in queuedRemoteIceCandidates) {
                    Log.d("WebRtcEngine", "❄️ Draining candidate: mid=${candidate.sdpMid} sdp=${candidate.sdp}")
                    pc.addIceCandidate(candidate)
                }
                queuedRemoteIceCandidates.clear()
            }
        }
    }

    /**
     * ⚡ Safe Ringing-Time Pre-Warm + Pre-Answer ICE/DTLS Handshake:
     * Called during RINGING (via snapshot or FCM attachToCall).
     * Initializes WebRTC, creates the PeerConnection with `iceCandidatePoolSize = 5` synchronously
     * (preventing duplicate PC creation races), and pre-negotiates `preAnswerSdp` while keeping
     * speaker, mic, and camera strictly muted so STUN/Cloudflare TURN pairing and DTLS handshake
     * finish during ringing without hijacking the incoming ringtone loudspeaker.
     */
    private fun preWarmForIncomingCall(call: com.example.data.model.CallDto) {
        val callId = call.callId
        if (callId.isBlank() || isCallTerminated(callId)) return
        if (_state.value.callStatus == CallStatus.ANSWERED) return
        val existingPc = peerConnection
        val existingState = try { existingPc?.connectionState() } catch (_: Exception) { null }
        if (preWarmedCallId == callId && existingPc != null &&
            existingState != PeerConnection.PeerConnectionState.CLOSED &&
            existingState != PeerConnection.PeerConnectionState.FAILED
        ) {
            preNegotiateAnswerDuringRinging(callId)
            return
        }
        val curCall = _state.value.activeCall
        if (curCall != null && curCall.callId != callId) return
        ensureCachedIceServersLoaded()
        ensureWebRtcInitialized()
        try { audioDeviceModule?.setSpeakerMute(true) } catch (_: Exception) {}
        try { audioDeviceModule?.setMicrophoneMute(true) } catch (_: Exception) {}

        fun createAndPreNegotiate() {
            if (callId.isBlank() || isCallTerminated(callId)) return
            if (_state.value.callStatus == CallStatus.ANSWERED) return
            val activeNow = _state.value.activeCall
            if (activeNow != null && activeNow.callId != callId) return
            val pcNow = peerConnection
            val pcStateNow = try { pcNow?.connectionState() } catch (_: Exception) { null }
            if (preWarmedCallId == callId && pcNow != null &&
                pcStateNow != PeerConnection.PeerConnectionState.CLOSED &&
                pcStateNow != PeerConnection.PeerConnectionState.FAILED
            ) {
                preNegotiateAnswerDuringRinging(callId)
                return
            }
            prebuiltAnswerSdp = null
            prebuiltCallId = null
            preWarmDone = true
            createPeerConnection(isCaller = false, callId = callId, isPreWarm = true)
            preNegotiateAnswerDuringRinging(callId)
        }

        if (!IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 60L)) {
            scope.launch(Dispatchers.IO) {
                try {
                    withTimeoutOrNull(1200L) { getFreshIceServers() }
                } catch (_: Exception) {}
                withContext(Dispatchers.Main) {
                    createAndPreNegotiate()
                }
            }
        } else {
            createAndPreNegotiate()
        }
    }

    /**
     * ⚡ Industry-Standard Early Media / ICE Tunnel Establishment During RINGING:
     * Negotiates the SDP answer (`preAnswerSdp`) and exchanges TURN relay candidates
     * while the callee's phone is ringing, keeping microphone, speaker, and camera
     * strictly muted/off until the user taps Answer.
     */
    private fun preNegotiateAnswerDuringRinging(callId: String) {
        if (callId.isBlank() || isCallTerminated(callId)) return
        if (_state.value.isCaller || _state.value.callStatus != CallStatus.RINGING) return
        val pc = peerConnection ?: return
        val activeCall = _state.value.activeCall?.takeIf { it.callId == callId }
        val offerSdp = activeCall?.offerSdp ?: cachedIncomingOfferSdp
        if (offerSdp.isNullOrBlank()) return

        val isAlreadyNegotiated = (prebuiltCallId == callId && !prebuiltAnswerSdp.isNullOrBlank() ||
            preNegotiatingCallId == callId) &&
            IceTurnConfigManager.isSameSdpIceSession(
                prevRawSdp = callSession.lastProcessedOfferSdp,
                prevIceUfrag = callSession.lastProcessedOfferIceUfrag,
                prevHasVideo = callSession.lastProcessedOfferHasVideo,
                newRawSdp = offerSdp
            )
        if (isAlreadyNegotiated || pc.signalingState() != PeerConnection.SignalingState.STABLE) {
            return
        }

        try { audioDeviceModule?.setSpeakerMute(true) } catch (_: Exception) {}
        try { audioDeviceModule?.setMicrophoneMute(true) } catch (_: Exception) {}

        preNegotiatingCallId = callId
        hasProcessedOffer = true
        callSession.lastProcessedOfferSdp = offerSdp
        callSession.lastProcessedOfferIceUfrag = IceTurnConfigManager.extractIceUfrag(offerSdp)
        callSession.lastProcessedOfferHasVideo = IceTurnConfigManager.hasVideoMediaSection(offerSdp)

        Log.i("WebRtcEngine", "⚡ Early ICE Tunnel: Pre-negotiating SDP answer during RINGING for $callId (ufrag=${callSession.lastProcessedOfferIceUfrag})")
        val sessionDescription = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                if (isCallTerminated(callId)) {
                    preNegotiatingCallId = null
                    return
                }
                drainQueuedRemoteIceCandidates()
                try { audioDeviceModule?.setSpeakerMute(true) } catch (_: Exception) {}
                try { audioDeviceModule?.setMicrophoneMute(true) } catch (_: Exception) {}

                if (localAudioTrack == null) {
                    createAudioTrack()
                }
                localAudioTrack?.setEnabled(_state.value.callStatus == CallStatus.ANSWERED && !_state.value.isMuted && !_state.value.isOnHold)
                if (pc.senders.none { it.track()?.kind() == "audio" }) {
                    localAudioTrack?.let { aTrack ->
                        try {
                            pc.addTrack(aTrack, listOf("ARDAMS"))
                            configureAudioSenderForHdVoice(pc, _state.value.networkQualityBars)
                        } catch (_: Exception) {}
                    }
                }

                val isVideo = _state.value.callType == CallType.VIDEO || activeCall?.callType == CallType.VIDEO || isDirectVideoCall
                if (offerSdp.contains("m=video") && isVideo) {
                    isDirectVideoCall = true
                    if (_state.value.localVideoTrack == null) {
                        // Do NOT turn on camera hardware during ringing (privacy-first until Answer!)
                        createVideoTrack(startCaptureNow = _state.value.callStatus == CallStatus.ANSWERED)
                    }
                    _state.value.localVideoTrack?.let { vTrack ->
                        attachLocalVideoTrackToPeerConnection(pc, vTrack)
                    }
                }

                val constraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (isVideo) "true" else "false"))
                }
                pc.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        if (desc == null || isCallTerminated(callId)) {
                            preNegotiatingCallId = null
                            return
                        }
                        val tunedSdp = preferOpusAndEnableFec(desc.description)
                        val tunedDesc = SessionDescription(desc.type, tunedSdp)
                        pc.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                prebuiltAnswerSdp = tunedSdp
                                prebuiltCallId = callId
                                preNegotiatingCallId = null
                                Log.i("WebRtcEngine", "⚡ Early ICE Tunnel: Local preAnswerSdp set during RINGING for $callId — publishing preAnswerSdp + TURN candidates!")
                                drainQueuedRemoteIceCandidates()
                                if (_state.value.callStatus == CallStatus.ANSWERED) {
                                    // User tapped Answer while pre-negotiation was in flight -> finalize immediately!
                                    answerCall()
                                    return
                                }
                                scope.launch(Dispatchers.IO) {
                                    var waitedMs = 0L
                                    while (waitedMs < 75L &&
                                        localGatheredCandidates.none { it.contains("typ relay") || it.contains("typ srflx") } &&
                                        !isCallTerminated(callId)
                                    ) {
                                        delay(10L)
                                        waitedMs += 10L
                                    }
                                    if (isCallTerminated(callId) || _state.value.callStatus == CallStatus.ANSWERED) return@launch
                                    val candidatesList = localGatheredCandidates
                                        .sortedBy { c ->
                                            when {
                                                c.contains("typ relay") -> 0
                                                c.contains("typ srflx") -> 1
                                                else -> 2
                                            }
                                        }
                                        .take(12)
                                        .toList()
                                    var hadRelayDuringRinging = candidatesList.any { it.contains("typ relay") }
                                    patchCallDocViaRest(
                                        callId = callId,
                                        stringFields = mapOf("preAnswerSdp" to tunedSdp),
                                        listFields = if (candidatesList.isNotEmpty()) mapOf("calleeCandidates" to candidatesList) else emptyMap()
                                    )
                                    val preMap = mutableMapOf<String, Any>("preAnswerSdp" to tunedSdp)
                                    if (candidatesList.isNotEmpty()) {
                                        preMap["calleeCandidates"] = com.google.firebase.firestore.FieldValue.arrayUnion(*candidatesList.toTypedArray())
                                    }
                                    try {
                                        firestore.collection("calls").document(callId)
                                            .set(preMap, com.google.firebase.firestore.SetOptions.merge())
                                    } catch (_: Exception) {}

                                    val curCallNow = _state.value.activeCall?.takeIf { it.callId == callId } ?: activeCall
                                    val callerNum = resolveCallerNumberForCall(callId, curCallNow?.callerNumber)
                                    if (callerNum.isNotBlank()) {
                                        val (tFcm, tWeb) = resolveCallerTokensForCall(callId, callerNum, curCallNow)
                                        val myPhoneNum = getEffectivePhoneNumber()
                                        val candsStr = candidatesList.joinToString(";;;").ifBlank { null }
                                        triggerPushNotification(
                                            calleeNumber = callerNum,
                                            callerName = myPhoneNum,
                                            callerNumber = myPhoneNum,
                                            callType = (curCallNow?.callType ?: _state.value.callType).name,
                                            callId = callId,
                                            type = "call_ringing",
                                            explicitFcmToken = tFcm,
                                            explicitWebToken = tWeb,
                                            answerSdp = tunedSdp,
                                            candidates = candsStr
                                        )
                                        Log.i("WebRtcEngine", "⚡ Early ICE Tunnel: Dispatched call_ringing push with preAnswerSdp + ${candidatesList.size} candidates to $callerNum")

                                        if (!hadRelayDuringRinging) {
                                            for (step in 1..30) {
                                                delay(80L)
                                                if (isCallTerminated(callId) || _state.value.callStatus != CallStatus.RINGING || isPeerOrIceConnected()) break
                                                val snapCands = localGatheredCandidates.toList()
                                                if (snapCands.any { it.contains("typ relay") }) {
                                                    hadRelayDuringRinging = true
                                                    val prioritizedRelay = snapCands.sortedBy { c ->
                                                        when {
                                                            c.contains("typ relay") -> 0
                                                            c.contains("typ srflx") -> 1
                                                            else -> 2
                                                        }
                                                    }.take(12)
                                                    patchCallDocViaRest(
                                                        callId = callId,
                                                        stringFields = mapOf("preAnswerSdp" to tunedSdp),
                                                        listFields = mapOf("calleeCandidates" to prioritizedRelay)
                                                    )
                                                    triggerPushNotification(
                                                        calleeNumber = callerNum,
                                                        callerName = myPhoneNum,
                                                        callerNumber = myPhoneNum,
                                                        callType = (curCallNow?.callType ?: _state.value.callType).name,
                                                        callId = callId,
                                                        type = "call_ringing",
                                                        explicitFcmToken = tFcm,
                                                        explicitWebToken = tWeb,
                                                        answerSdp = tunedSdp,
                                                        candidates = prioritizedRelay.joinToString(";;;")
                                                    )
                                                    Log.i("WebRtcEngine", "⚡ Early ICE Tunnel: Dispatched follow-up call_ringing push with newly gathered TURN relay candidates")
                                                    break
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            override fun onSetFailure(error: String?) {
                                Log.w("WebRtcEngine", "Early preAnswerSdp setLocalDescription failed ($error)")
                                preNegotiatingCallId = null
                                hasProcessedOffer = false
                            }
                        }, tunedDesc)
                    }
                    override fun onCreateFailure(error: String?) {
                        Log.w("WebRtcEngine", "Early preAnswerSdp createAnswer failed ($error)")
                        preNegotiatingCallId = null
                        hasProcessedOffer = false
                    }
                }, constraints)
            }
            override fun onSetFailure(error: String?) {
                Log.w("WebRtcEngine", "Early preAnswerSdp setRemoteDescription failed ($error)")
                preNegotiatingCallId = null
                hasProcessedOffer = false
                callSession.lastProcessedOfferSdp = null
                callSession.lastProcessedOfferIceUfrag = null
                callSession.lastProcessedOfferHasVideo = false
            }
        }, sessionDescription)
    }


    private fun preferOpusAndEnableFec(sdp: String): String =
        IceTurnConfigManager.preferOpusAndEnableFec(
            sdp = sdp,
            maxAverageBitrateBps = if (isLowDataModeEnabled()) 20_000 else 64_000
        )

    // ─── Network Handoff Watchdog (Seamless Wi-Fi <-> Cellular auto-reconnect) ───
    private var networkHandoffCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private var networkHandoffJob: Job? = null
    @Volatile
    private var lastIceRestartTriggerMs: Long = 0L

    private fun triggerSeamlessIceRestart(callId: String, isCaller: Boolean, isFatalOrHandoff: Boolean = false) {
        val activeCall = _state.value.activeCall ?: return
        if (activeCall.callId != callId || isCallTerminated(callId)) return
        if (_state.value.callStatus != CallStatus.ANSWERED) return
        val now = System.currentTimeMillis()
        val minCooldownMs = if (isFatalOrHandoff) 5_000L else 22_000L
        if (now - lastIceRestartTriggerMs < minCooldownMs) {
            Log.d("WebRtcEngine", "🛡️ Skipping ICE restart for $callId (cooldown ${(now - lastIceRestartTriggerMs)}ms < ${minCooldownMs}ms, fatal=$isFatalOrHandoff)")
            return
        }
        if (!isFatalOrHandoff && callSession.iceRestartInFlight && (now - callSession.iceRestartStartedAtMs) < 15_000L) {
            Log.d("WebRtcEngine", "🛡️ Skipping ICE restart for $callId — previous ICE restart still negotiating")
            return
        }
        lastIceRestartTriggerMs = now
        callSession.iceRestartInFlight = true
        callSession.iceRestartStartedAtMs = now
        callSession.iceRestartCountThisCall += 1
        callSession.consecutiveZeroInboundWindows = 0
        callSession.consecutiveSevereLossWindows = 0
        callSession.hasSeededStatsBaseline = false
        callSession.lastStatsPacketsReceived = 0L
        callSession.smoothedRttMs = -1.0

        scope.launch {
            delay(14_000L)
            if (_state.value.activeCall?.callId == callId &&
                callSession.iceRestartInFlight &&
                callSession.iceRestartStartedAtMs == now
            ) {
                callSession.iceRestartInFlight = false
            }
        }

        scope.launch {
            com.example.util.logging.LksLogger.mutateCallDiagnostic(callId) { it.iceRestartCount += 1 }
            // Guarantee fresh non-expired TURN credentials are BOTH fetched AND applied to the live
            // PeerConnection BEFORE restarting ICE (critical for 15–60 min calls where background pre-refresh
            // updated `iceServers` while the PeerConnection still holds an older expired TURN token).
            val targetServersForRestart = if (!IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 60L)) {
                try {
                    withTimeoutOrNull(1800L) { getFreshIceServers() } ?: iceServers
                } catch (_: Exception) {
                    iceServers
                }
            } else {
                iceServers
            }
            if (IceTurnConfigManager.shouldApplyTurnCredentialsOnRestart(
                    appliedTurnUsername = callSession.lastAppliedTurnUsername,
                    currentServers = targetServersForRestart,
                    minRemainingSec = 45L
                )
            ) {
                try {
                    val pc = peerConnection
                    if (pc != null && pc.connectionState() != PeerConnection.PeerConnectionState.CLOSED) {
                        val applied = pc.setConfiguration(buildRtcConfiguration(targetServersForRestart))
                        if (applied) {
                            callSession.lastAppliedTurnUsername = IceTurnConfigManager.getCloudflareTurnUsername(targetServersForRestart)
                            Log.i("WebRtcEngine", "🔄 Applied fresh TURN credentials to Caller PeerConnection before ICE restart ($callId)")
                        }
                        com.example.util.logging.LksLogger.event(
                            "WEBRTC_ICE",
                            "TURN_APPLIED_BEFORE_RESTART",
                            mapOf("callId" to callId, "role" to "CALLER", "appliedOk" to applied)
                        )
                    }
                } catch (_: Exception) {}
            }
            if (_state.value.activeCall?.callId != callId || isCallTerminated(callId) || _state.value.callStatus != CallStatus.ANSWERED) {
                callSession.iceRestartInFlight = false
                return@launch
            }
            if (isCaller) {
                try {
                    // Preserve pre-restart answer SDP/ufrag BEFORE clearing so REST polling or Firestore snapshots
                    // arriving before Callee uploads the restart answer cannot re-apply the old answer to our new offer!
                    val prevAns = callSession.lastProcessedAnswerSdp ?: _state.value.activeCall?.answerSdp
                    val prevUfrag = callSession.lastProcessedAnswerIceUfrag ?: IceTurnConfigManager.extractIceUfrag(prevAns)
                    if (!prevAns.isNullOrBlank()) {
                        callSession.stalePreRestartAnswerSdp = prevAns
                    }
                    if (!prevUfrag.isNullOrBlank()) {
                        callSession.stalePreRestartAnswerIceUfrag = prevUfrag
                    }
                    _state.value = _state.value.copy(
                        activeCall = _state.value.activeCall?.copy(
                            answerSdp = null,
                            calleeCandidates = emptyList()
                        )
                    )
                    // Allow processing of the Callee's new ICE-restart answer SDP and prioritize fresh network candidates
                    hasProcessedAnswer = false
                    callSession.lastProcessedAnswerSdp = null
                    callSession.lastProcessedAnswerIceUfrag = null
                    callSession.lastProcessedAnswerHasVideo = false
                    localGatheredCandidates.clear()
                    coalescedSyncHasRelay.remove(callId)
                    peerConnection?.restartIce()
                    val constraints = MediaConstraints().apply {
                        mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
                    }
                    peerConnection?.createOffer(object : SimpleSdpObserver() {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            if (desc != null && _state.value.activeCall?.callId == callId) {
                                val tunedSdp = preferOpusAndEnableFec(desc.description)
                                val tunedDesc = SessionDescription(desc.type, tunedSdp)
                                peerConnection?.setLocalDescription(object : SimpleSdpObserver() {
                                    override fun onSetSuccess() {
                                        configureAudioSenderForHdVoice(peerConnection, _state.value.networkQualityBars)
                                        _state.value = _state.value.copy(
                                            activeCall = _state.value.activeCall?.copy(
                                                offerSdp = tunedSdp,
                                                answerSdp = null,
                                                calleeCandidates = emptyList()
                                            )
                                        )
                                        // Reset stale pre-restart answer & remote candidates while preserving any fresh local candidates
                                        // gathered immediately after restartIce()
                                        val freshLocalCandidates = localGatheredCandidates.toList()
                                        patchCallDocViaRest(
                                            callId = callId,
                                            stringFields = mapOf("offerSdp" to tunedSdp, "answerSdp" to ""),
                                            listFields = mapOf(
                                                "callerCandidates" to freshLocalCandidates,
                                                "calleeCandidates" to emptyList()
                                            )
                                        )
                                        firestore.collection("calls").document(callId)
                                            .set(
                                                mapOf(
                                                    "offerSdp" to tunedSdp,
                                                    "answerSdp" to "",
                                                    "callerCandidates" to freshLocalCandidates,
                                                    "calleeCandidates" to emptyList<String>()
                                                ),
                                                com.google.firebase.firestore.SetOptions.merge()
                                            )
                                        if (activeCall.calleeNumber.isNotBlank()) {
                                            val cachedTokens = pushTokenCache[activeCall.calleeNumber]
                                                ?: com.example.util.ContactsHelper.generateNumberVariations(activeCall.calleeNumber)
                                                    .firstNotNullOfOrNull { pushTokenCache[it] }
                                            val myPhone = getEffectivePhoneNumber()
                                            triggerPushNotification(
                                                calleeNumber = activeCall.calleeNumber,
                                                callerName = activeCall.callerName.ifBlank { myPhone },
                                                callerNumber = activeCall.callerNumber.ifBlank { myPhone },
                                                callType = activeCall.callType.name,
                                                callId = callId,
                                                type = "call_offer",
                                                explicitFcmToken = cachedTokens?.first,
                                                explicitWebToken = cachedTokens?.second,
                                                offerSdp = tunedSdp
                                            )
                                        }
                                        Log.i("WebRtcEngine", "Caller uploaded & pushed ICE restart offerSdp for $callId (staleAnswerUfrag=${callSession.stalePreRestartAnswerIceUfrag ?: "-"})")
                                    }
                                    override fun onSetFailure(error: String?) {
                                        callSession.iceRestartInFlight = false
                                        Log.w("WebRtcEngine", "Caller ICE restart setLocalDescription failed ($error)")
                                    }
                                }, tunedDesc)
                            } else {
                                callSession.iceRestartInFlight = false
                            }
                        }
                        override fun onCreateFailure(error: String?) {
                            callSession.iceRestartInFlight = false
                            Log.w("WebRtcEngine", "Caller ICE restart createOffer failed ($error)")
                        }
                    }, constraints)
                } catch (e: Exception) {
                    callSession.iceRestartInFlight = false
                    Log.w("WebRtcEngine", "Caller ICE restart failed: ${e.message}")
                }
            } else {
                Log.i("WebRtcEngine", "Callee requesting ICE restart from caller for $callId")
                try {
                    val reqTs = System.currentTimeMillis()
                    patchCallDocViaRest(
                        callId = callId,
                        longFields = mapOf("iceRestartRequested" to reqTs)
                    )
                    firestore.collection("calls").document(callId)
                        .set(mapOf("iceRestartRequested" to reqTs), com.google.firebase.firestore.SetOptions.merge())
                } catch (e: Exception) {
                    callSession.iceRestartInFlight = false
                    Log.w("WebRtcEngine", "Failed to request ICE restart: ${e.message}")
                }
            }
        }
    }

    private fun registerNetworkHandoffCallback() {
        if (networkHandoffCallback != null) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return
        try {
            val callback = object : android.net.ConnectivityManager.NetworkCallback() {
                @Volatile private var activeNet: android.net.Network? = null
                @Volatile private var lostNet: android.net.Network? = null
                override fun onLost(network: android.net.Network) {
                    if (activeNet == network) {
                        lostNet = network
                    }
                }
                override fun onAvailable(network: android.net.Network) {
                    val prevNet = activeNet
                    activeNet = network
                    if (prevNet != null && prevNet != network && _state.value.callStatus == CallStatus.ANSWERED) {
                        val prevWasLost = (lostNet == prevNet)
                        if (prevWasLost) lostNet = null
                        val activeId = _state.value.activeCall?.callId ?: return
                        // Instant post-drop recovery: immediately pull the latest call doc so a peer coming back
                        // from a cellular outage (e.g. BSNL 4G reset) applies any waiting restart offer/answer right away
                        if (prevWasLost) {
                            scope.launch(Dispatchers.IO) {
                                try {
                                    val freshDto = withTimeoutOrNull(2500L) {
                                        restClient.fetchCallDocViaRestSuspend(activeId)
                                    }
                                    if (freshDto != null && _state.value.activeCall?.callId == activeId && !isCallTerminated(activeId)) {
                                        withContext(Dispatchers.Main) {
                                            handleCallDocumentUpdate(freshDto, null, _state.value.isCaller)
                                        }
                                    }
                                    if (activeCallListener == null && _state.value.activeCall?.callId == activeId && !isCallTerminated(activeId)) {
                                        withContext(Dispatchers.Main) {
                                            if (activeCallListener == null && _state.value.activeCall?.callId == activeId && !isCallTerminated(activeId)) {
                                                listenToActiveCall(activeId, _state.value.isCaller)
                                            }
                                        }
                                    }
                                } catch (_: Exception) {}
                            }
                        }
                        networkHandoffJob?.cancel()
                        networkHandoffJob = scope.launch {
                            delay(1200L)
                            if (!isActive || _state.value.activeCall?.callId != activeId ||
                                _state.value.callStatus != CallStatus.ANSWERED
                            ) return@launch
                            val iceHealthy = isPeerOrIceConnected()
                            if (prevWasLost || !iceHealthy) {
                                Log.i("WebRtcEngine", "Default network switch confirmed ($prevNet -> $network, prevLost=$prevWasLost, iceHealthy=$iceHealthy) ── initiating seamless ICE restart")
                                triggerSeamlessIceRestart(activeId, _state.value.isCaller, isFatalOrHandoff = true)
                            } else {
                                Log.d("WebRtcEngine", "Ignoring transient default network flap ($prevNet -> $network) — current ICE path is healthy")
                            }
                        }
                    }
                }
            }
            cm.registerDefaultNetworkCallback(callback)
            networkHandoffCallback = callback
            Log.d("WebRtcEngine", "Network handoff callback registered")
        } catch (e: Exception) {
            Log.w("WebRtcEngine", "Failed to register network handoff callback: ${e.message}")
        }
    }

    private fun unregisterNetworkHandoffCallback() {
        networkHandoffJob?.cancel()
        networkHandoffJob = null
        val callback = networkHandoffCallback ?: return
        networkHandoffCallback = null
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            cm?.unregisterNetworkCallback(callback)
            Log.d("WebRtcEngine", "Network handoff callback unregistered")
        } catch (_: Exception) {}
    }

    private val isInitiatingCall = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var lastInitiateCallTimestamp: Long = 0L

    fun initiateCall(calleeNumber: String, calleeName: String, callerNumber: String, callerName: String, callType: CallType) {
        com.example.util.logging.LksLogger.breadcrumb("CALL", "Initiating $callType call to $calleeNumber ($calleeName)")
        // Non-blocking re-entrance guard (industry standard: Signal/Opal use AtomicBoolean instead of @Synchronized)
        if (!isInitiatingCall.compareAndSet(false, true)) {
            Log.w("WebRtcEngine", "initiateCall dropped: another initiateCall is already in progress")
            return
        }
        try {
            val now = System.currentTimeMillis()
            if (now - lastInitiateCallTimestamp < 500L) {
                Log.w("WebRtcEngine", "initiateCall dropped: rapid call initiation debounce (${now - lastInitiateCallTimestamp}ms ago)")
                return
            }

            val currentCall = _state.value.activeCall
            val currentStatus = _state.value.callStatus
            if (currentCall != null && (currentStatus == CallStatus.CALLING || currentStatus == CallStatus.RINGING || currentStatus == CallStatus.ANSWERED)) {
                if (com.example.util.ContactsHelper.numbersMatch(currentCall.calleeNumber, calleeNumber)) {
                    Log.w("WebRtcEngine", "initiateCall dropped: already calling or in active call with $calleeNumber (status=$currentStatus)")
                    return
                } else {
                    Log.i("WebRtcEngine", "Switching call target: ending current call ${currentCall.callId} to call $calleeNumber")
                    endCall(currentCall.callId)
                }
            }

            lastInitiateCallTimestamp = now
            resetIdleJob?.cancel()
            resetIdleJob = null
            reconnectJob?.cancel()
            reconnectJob = null

            myPhoneNumber = callerNumber

            // Industry Standard: Guarantee complete cleanup of any previous native connection/tracks
            unregisterNetworkHandoffCallback()
            cleanupMediaAndPeerConnection()

            val myUser = FirebaseManager.getInstance(context).currentUser.value
            val myFcm = myUser?.fcmToken?.ifBlank { getCachedFcmToken(context) } ?: getCachedFcmToken(context)
            val myWeb = myUser?.webToken ?: ""

            val inMemoryCallee = FirebaseManager.getInstance(context).lookupUserByNumber(calleeNumber)
            val calleeTokens = pushTokenCache[calleeNumber]
            val calleeFcm = calleeTokens?.first?.ifBlank { inMemoryCallee?.fcmToken ?: "" } ?: inMemoryCallee?.fcmToken ?: ""
            val calleeWeb = calleeTokens?.second?.ifBlank { inMemoryCallee?.webToken ?: "" } ?: inMemoryCallee?.webToken ?: ""

            // Pre-seed Callee's custom caller tune if available in memory cache
            val calleeTuneTitle = inMemoryCallee?.callerTuneTitle?.takeIf { it.isNotBlank() }
            val calleeTuneAudio = inMemoryCallee?.callerTuneAudioBase64 ?: ""
            val calleeTuneUrl = inMemoryCallee?.callerTuneUrl ?: ""
            val calleeTuneStartMs = inMemoryCallee?.callerTuneStartMs ?: 0L
            val calleeTuneEndMs = inMemoryCallee?.callerTuneEndMs ?: 0L

            val newCall = CallDto(
                callId = UUID.randomUUID().toString(),
                callerNumber = callerNumber,
                callerName = callerName,
                calleeNumber = calleeNumber,
                calleeName = calleeName.ifBlank { calleeNumber },
                callType = callType,
                status = CallStatus.CALLING,
                createdAt = System.currentTimeMillis(),
                callerTuneTitle = calleeTuneTitle,
                callerTuneAudioBase64 = calleeTuneAudio,
                callerTuneUrl = calleeTuneUrl,
                callerTuneStartMs = calleeTuneStartMs,
                callerTuneEndMs = calleeTuneEndMs,
                callerFcmToken = myFcm,
                callerWebToken = myWeb,
                calleeFcmToken = calleeFcm,
                calleeWebToken = calleeWeb
            )

            callEpoch.incrementAndGet()
            callSession.reset(newCall.callId)
            com.example.util.logging.LksLogger.recordCallStart(
                callId = newCall.callId,
                role = "CALLER",
                peer = calleeNumber,
                callType = callType.name
            )
            isDirectVideoCall = (callType == CallType.VIDEO)
            _state.value = WebRtcState(
                activeCall = newCall,
                callStatus = CallStatus.CALLING,
                callType = callType,
                isCaller = true,
                isSpeakerOn = callType == CallType.VIDEO,
                connectionStatusText = "Calling ...",
                activeCallerTuneTitle = calleeTuneTitle
            )

            // CRITICAL FOR CROSS-NETWORK CALLS:
            // Never pass a full `CallDto` POJO to `.set(newCall)` without merge, because `CallDto` serializes
            // `offerSdp = null, answerSdp = null, callerCandidates = [], calleeCandidates = [], status = CALLING`.
            // If the Caller's gRPC connection flushes 2-8s late over mobile data after fast HTTPS REST patches
            // have already written `offerSdp`, `answerSdp`, and TURN `relay` candidates, `.set(newCall)` would wipe them all out!
            val initialIdentityMap = mutableMapOf<String, Any>(
                "callId" to newCall.callId,
                "callerNumber" to newCall.callerNumber,
                "callerName" to newCall.callerName,
                "calleeNumber" to newCall.calleeNumber,
                "calleeName" to newCall.calleeName,
                "callType" to newCall.callType.name,
                "status" to newCall.status.name,
                "createdAt" to newCall.createdAt,
                "callerFcmToken" to newCall.callerFcmToken,
                "callerWebToken" to newCall.callerWebToken,
                "calleeFcmToken" to newCall.calleeFcmToken,
                "calleeWebToken" to newCall.calleeWebToken
            ).apply {
                newCall.callerTuneTitle?.takeIf { it.isNotBlank() }?.let { put("callerTuneTitle", it) }
                newCall.callerTuneUrl?.takeIf { it.isNotBlank() }?.let { put("callerTuneUrl", it) }
                if (newCall.callerTuneStartMs > 0L) put("callerTuneStartMs", newCall.callerTuneStartMs)
            }
            patchCallDocViaRest(
                callId = newCall.callId,
                stringFields = mapOf(
                    "callId" to newCall.callId,
                    "callerNumber" to newCall.callerNumber,
                    "callerName" to newCall.callerName,
                    "calleeNumber" to newCall.calleeNumber,
                    "calleeName" to newCall.calleeName,
                    "callType" to newCall.callType.name,
                    "status" to newCall.status.name,
                    "callerFcmToken" to newCall.callerFcmToken,
                    "callerWebToken" to newCall.callerWebToken,
                    "calleeFcmToken" to newCall.calleeFcmToken,
                    "calleeWebToken" to newCall.calleeWebToken
                ),
                longFields = mapOf("createdAt" to newCall.createdAt)
            )
            firestore.collection("calls").document(newCall.callId)
                .set(initialIdentityMap, com.google.firebase.firestore.SetOptions.merge())
                .addOnFailureListener { e ->
                    Log.w("WebRtcEngine", "Initial call doc set failed: ${e.message}, retrying merge in 500ms...")
                    scope.launch {
                        delay(500)
                        if (_state.value.activeCall?.callId == newCall.callId) {
                            val retryIdentityMap = mapOf(
                                "callId" to newCall.callId,
                                "callerNumber" to newCall.callerNumber,
                                "callerName" to newCall.callerName,
                                "calleeNumber" to newCall.calleeNumber,
                                "calleeName" to newCall.calleeName,
                                "callType" to newCall.callType.name,
                                "createdAt" to newCall.createdAt,
                                "callerFcmToken" to newCall.callerFcmToken,
                                "callerWebToken" to newCall.callerWebToken
                            )
                            firestore.collection("calls").document(newCall.callId)
                                .set(retryIdentityMap, com.google.firebase.firestore.SetOptions.merge())
                        }
                    }
                }
            
            // ⚡ In-Band Push SDP Trigger (0ms setup): Embed local Offer SDP and prioritized TURN/SRFLX ICE candidates directly into FCM payload
            var offerPushPhase = OfferPushPhase.IDLE
            val pushLock = Any()

            val sendPushToCallee = { offer: String? ->
                var shouldSend = false
                var sendOfferPush = false
                synchronized(pushLock) {
                    if (offer != null) {
                        if (offerPushPhase != OfferPushPhase.OFFER_SENT) {
                            sendOfferPush = (offerPushPhase == OfferPushPhase.FALLBACK_SENT)
                            offerPushPhase = OfferPushPhase.OFFER_SENT
                            shouldSend = true
                        }
                    } else if (offerPushPhase == OfferPushPhase.IDLE) {
                        offerPushPhase = OfferPushPhase.FALLBACK_SENT
                        shouldSend = true
                    }
                }

                if (shouldSend) {
                    val sortedInitial = localGatheredCandidates
                        .sortedBy { c ->
                            when {
                                c.contains("typ relay") -> 0
                                c.contains("typ srflx") -> 1
                                else -> 2
                            }
                        }
                        .take(10)
                    val sentSet = getSentPushCandidatesSet(newCall.callId)
                    sortedInitial.filter { it.contains("typ relay") || it.contains("typ srflx") }.forEach { sentSet.add(it) }
                    val initialCandidates = sortedInitial.joinToString(";;;").ifBlank { null }
                    val pushType = if (sendOfferPush) "call_offer" else "incoming_call"
                    Log.i("WebRtcEngine", "⚡ Dispatching ${if (offer != null) "in-band offer SDP" else "fallback"} push to callee $calleeNumber (type=$pushType, cands=${sortedInitial.size})")
                    triggerPushNotification(
                        calleeNumber = calleeNumber,
                        callerName = callerName,
                        callerNumber = callerNumber,
                        callType = callType.name,
                        callId = newCall.callId,
                        type = pushType,
                        explicitFcmToken = calleeFcm,
                        explicitWebToken = calleeWeb,
                        offerSdp = offer,
                        candidates = initialCandidates
                    )
                }
            }

            val needsFreshTurnBeforePc = !IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 60L)

            // Safety fallback: Give createOffer (and optional 1200ms TURN refresh) time to finish local SDP synthesis.
            scope.launch {
                delay(if (needsFreshTurnBeforePc) 1450L else 450L)
                sendPushToCallee(null)
            }

            prewarmPushSocket()

            fun startPeerConnectionAndOffer() {
                if (_state.value.activeCall?.callId != newCall.callId || isCallTerminated(newCall.callId)) return
                try { audioDeviceModule?.setSpeakerMute(false) } catch (_: Exception) {}
                createPeerConnection(isCaller = true, callId = newCall.callId)

                val constraints = MediaConstraints()
                constraints.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                constraints.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (callType == CallType.VIDEO) "true" else "false"))

                peerConnection?.createOffer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc != null) {
                        val tunedSdp = preferOpusAndEnableFec(desc.description)
                        val tunedDesc = SessionDescription(desc.type, tunedSdp)
                        val curActive = _state.value.activeCall
                        if (curActive?.callId == newCall.callId) {
                            _state.value = _state.value.copy(activeCall = curActive.copy(offerSdp = tunedSdp))
                        }
                        // ⚡ Fast HTTPS REST PATCH for offerSdp bypasses stalled cellular gRPC stream immediately
                        patchCallDocViaRest(
                            callId = newCall.callId,
                            stringFields = mapOf("offerSdp" to tunedSdp)
                        )
                        val offerMap = mapOf("offerSdp" to tunedSdp)
                        firestore.collection("calls").document(newCall.callId)
                            .set(offerMap, com.google.firebase.firestore.SetOptions.merge())
                            .addOnSuccessListener {
                                Log.i("WebRtcEngine", "⚡ Caller offerSdp successfully stored in Firestore for ${newCall.callId}")
                            }
                            .addOnFailureListener { e ->
                                Log.w("WebRtcEngine", "Failed to update offerSdp, retrying in 250ms: ${e.message}")
                                scope.launch {
                                    delay(250)
                                    try {
                                        firestore.collection("calls").document(newCall.callId)
                                            .set(offerMap, com.google.firebase.firestore.SetOptions.merge())
                                    } catch (_: Exception) {}
                                }
                            }
                        peerConnection?.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                scope.launch(Dispatchers.IO) {
                                    // Wait up to 75ms specifically for pre-pooled STUN srflx / TURN relay candidates
                                    // (do NOT exit at 5ms on a private LAN `typ host` candidate!)
                                    var waitedMs = 0L
                                    while (waitedMs < 75L &&
                                        localGatheredCandidates.none { it.contains("typ relay") || it.contains("typ srflx") } &&
                                        !isCallTerminated(newCall.callId)
                                    ) {
                                        delay(10L)
                                        waitedMs += 10L
                                    }
                                    val candsNow = localGatheredCandidates.toList()
                                    if (candsNow.isNotEmpty()) {
                                        patchCallDocViaRest(
                                            callId = newCall.callId,
                                            stringFields = mapOf("offerSdp" to tunedSdp),
                                            listFields = mapOf("callerCandidates" to candsNow)
                                        )
                                    }
                                    var hadRelayOnInitialPush = candsNow.any { it.contains("typ relay") }
                                    sendPushToCallee(tunedSdp)

                                    // If TURN relay candidate arrived after the initial push, immediately patch REST
                                    // and dispatch a follow-up `call_offer` push carrying BOTH `offerSdp` and TURN relay candidates!
                                    if (!hadRelayOnInitialPush) {
                                        val watchEnd = System.currentTimeMillis() + 6000L
                                        while (System.currentTimeMillis() < watchEnd &&
                                            !isCallTerminated(newCall.callId) &&
                                            _state.value.activeCall?.callId == newCall.callId &&
                                            !isPeerOrIceConnected()
                                        ) {
                                            delay(80L)
                                            val snapCands = localGatheredCandidates.toList()
                                            if (snapCands.any { it.contains("typ relay") }) {
                                                hadRelayOnInitialPush = true
                                                val prioritized = snapCands
                                                    .sortedBy { c ->
                                                        when {
                                                            c.contains("typ relay") -> 0
                                                            c.contains("typ srflx") -> 1
                                                            else -> 2
                                                        }
                                                    }
                                                    .take(12)
                                                val sentSet = getSentPushCandidatesSet(newCall.callId)
                                                prioritized.filter { it.contains("typ relay") || it.contains("typ srflx") }.forEach { sentSet.add(it) }
                                                patchCallDocViaRest(
                                                    callId = newCall.callId,
                                                    stringFields = mapOf("offerSdp" to tunedSdp),
                                                    listFields = mapOf("callerCandidates" to prioritized)
                                                )
                                                triggerPushNotification(
                                                    calleeNumber = calleeNumber,
                                                    callerName = callerName,
                                                    callerNumber = callerNumber,
                                                    callType = callType.name,
                                                    callId = newCall.callId,
                                                    type = "call_offer",
                                                    explicitFcmToken = calleeFcm,
                                                    explicitWebToken = calleeWeb,
                                                    offerSdp = tunedSdp,
                                                    candidates = prioritized.joinToString(";;;")
                                                )
                                                Log.i("WebRtcEngine", "⚡ Dispatched follow-up call_offer push + REST patch with Caller TURN relay candidates for ${newCall.callId}")
                                                break
                                            }
                                        }
                                    }
                                }
                            }
                        }, tunedDesc)
                    }
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(p0: String?) {}
                override fun onSetFailure(p0: String?) {}
            }, constraints)
            }

            // Start Microphone/PhoneCall Foreground Service BEFORE PeerConnection creates AudioRecord
            // so Android 14+ (Samsung One UI / Xiaomi HyperOS) never blocks background mic capture.
            com.example.services.ActiveCallService.start(context, newCall.callId, callType.name)
            headsetButtonManager.startListening()

            // ⚡ CRITICAL FOR 0ms ONLINE RINGING & LIVE CELLULAR TURN:
            // If Cloudflare TURN credentials expired (>4 min old), mint fresh ones off-thread (capped at 1200ms
            // so even if Cloudflare Worker is blocked on BSNL 4G, direct speed.cloudflare.com TURN minting succeeds)
            // so the PeerConnection starts gathering live `typ relay` candidates immediately on symmetric CGNAT!
            if (needsFreshTurnBeforePc) {
                scope.launch(Dispatchers.IO) {
                    try {
                        withTimeoutOrNull(1200L) { getFreshIceServers() }
                    } catch (_: Exception) {}
                    // If network took >1200ms, keep refreshing in background so setConfiguration upgrades PC immediately
                    fetchIceServersAsync {}
                    startPeerConnectionAndOffer()
                }
            } else {
                fetchIceServersAsync {}
                startPeerConnectionAndOffer()
            }

            listenToActiveCall(newCall.callId, isCaller = true)
            listenForIceCandidates(newCall.callId, isCaller = true)

            scope.launch {
                try {
                    com.example.services.LksTelecomManager.reportOutgoingCall(context, newCall.callId, calleeName, calleeNumber, callType)
                } catch (_: Exception) {}
                configureAudio(callType)
                if (_state.value.activeCall?.callId == newCall.callId && _state.value.callStatus == CallStatus.CALLING) {
                    com.example.util.CallSoundEffectsManager.startConnectingTone(context)
                }
                if (!calleeTuneTitle.isNullOrBlank() && (calleeTuneAudio.isNotBlank() || calleeTuneUrl.isNotBlank())) {
                    com.example.util.CallSoundEffectsManager.prepareCallerTune(
                        context, calleeTuneAudio, calleeTuneUrl, calleeTuneTitle, calleeTuneStartMs
                    )
                } else {
                    resolveAndPrepareCalleeTune(calleeNumber)
                }
            }

            // Honest Signaling Progression & Push-Retry Watchdog:
            // NEVER fake "Ringing..." before the callee's device actually receives the call.
            // While still in CALLING, check Firestore + re-push with the latest live callee token
            // at 3.8s and 9.5s (handles freshly installed users whose FCM token just rotated and
            // transient push/network timeouts).
            scope.launch(Dispatchers.IO) {
                for (delayMs in longArrayOf(3800L, 5700L)) {
                    delay(delayMs)
                    val cur = _state.value
                    if (cur.callStatus != CallStatus.CALLING ||
                        cur.activeCall?.callId != newCall.callId ||
                        hasProcessedAnswer ||
                        isCallTerminated(newCall.callId)
                    ) {
                        return@launch
                    }

                    // 1. Direct server/REST read in case WatchStream missed callee's RINGING/ANSWERED update
                    try {
                        val (latestCall, snap) = fetchCallDocRaceServerAndRest(
                            callId = newCall.callId,
                            timeoutMs = 3500L
                        ) { it.status != CallStatus.CALLING }
                        if (latestCall != null && latestCall.status != CallStatus.CALLING) {
                            withContext(Dispatchers.Main) {
                                handleCallDocumentUpdate(latestCall, snap, isCaller = true)
                            }
                            if (latestCall.status != CallStatus.CALLING) return@launch
                        }
                    } catch (_: Exception) {}

                    // 2. Refresh callee's live FCM/Web token directly from Firestore (fresh-install safe)
                    try {
                        val variations = com.example.util.ContactsHelper.generateNumberVariations(calleeNumber)
                        val userQuery = firestore.collection("users")
                            .whereIn("phoneNumber", variations)
                            .get()
                            .await()
                        val userDoc = userQuery.documents.firstOrNull {
                            !it.getString("fcmToken").isNullOrEmpty() || !it.getString("webToken").isNullOrEmpty()
                        } ?: try {
                            firestore.collection("users").document(calleeNumber).get().await()
                        } catch (_: Exception) { null }

                        val latestFcm = userDoc?.getString("fcmToken") ?: calleeFcm
                        val latestWeb = userDoc?.getString("webToken") ?: calleeWeb
                        if (latestFcm.isNotBlank() || latestWeb.isNotBlank()) {
                            for (v in variations) {
                                pushTokenCache[v] = Pair(latestFcm, latestWeb)
                            }
                        }
                        val curOffer = peerConnection?.localDescription?.description ?: _state.value.activeCall?.offerSdp
                        val prioritizedCallerCands = localGatheredCandidates
                            .sortedBy { c ->
                                when {
                                    c.contains("typ relay") -> 0
                                    c.contains("typ srflx") -> 1
                                    else -> 2
                                }
                            }
                            .take(10)
                            .joinToString(";;;")
                            .ifBlank { null }
                        Log.i("WebRtcEngine", "🔄 Call still in CALLING state after wakeup wait — re-dispatching incoming_call push to callee $calleeNumber (fcmChanged=${latestFcm != calleeFcm})")
                        triggerPushNotification(
                            calleeNumber = calleeNumber,
                            callerName = callerName,
                            callerNumber = callerNumber,
                            callType = callType.name,
                            callId = newCall.callId,
                            type = "incoming_call",
                            explicitFcmToken = latestFcm.ifBlank { null },
                            explicitWebToken = latestWeb.ifBlank { null },
                            offerSdp = curOffer,
                            candidates = prioritizedCallerCands
                        )
                    } catch (e: Exception) {
                        Log.w("WebRtcEngine", "Calling retry watchdog failed: ${e.message}")
                    }
                }
            }
            
            // Timeout logic: if it stays in CALLING (offline) for 30s, or RINGING (no answer) for 45s, hang up.
            // Authoritative verification: ALWAYS run a fresh Server+REST check before declaring a call offline/missed,
            // so a callee who already accepted or rang over slow cellular is NEVER killed by a stale local timer.
            scope.launch {
                delay(30000) // Wait 30 seconds for recipient device to wake up and acknowledge RINGING
                if (_state.value.callStatus == CallStatus.CALLING && _state.value.activeCall?.callId == newCall.callId && !isCallTerminated(newCall.callId)) {
                    val (remoteNow, remoteSnap) = try {
                        withContext(Dispatchers.IO) {
                            fetchCallDocRaceServerAndRest(
                                callId = newCall.callId,
                                timeoutMs = 4500L
                            ) { it.status != CallStatus.CALLING }
                        }
                    } catch (_: Exception) { null to null }
                    if (remoteNow != null && (remoteNow.status != CallStatus.CALLING || !remoteNow.answerSdp.isNullOrBlank())) {
                        com.example.util.logging.LksLogger.event(
                            "CALL_ENGINE",
                            "TIMEOUT_AVERTED_REMOTE_STATE",
                            mapOf("callId" to newCall.callId, "remoteStatus" to remoteNow.status.name, "hasAns" to (!remoteNow.answerSdp.isNullOrBlank()))
                        )
                        handleCallDocumentUpdate(remoteNow, remoteSnap, isCaller = true)
                        if (_state.value.callStatus != CallStatus.CALLING) {
                            if (_state.value.callStatus != CallStatus.RINGING) {
                                return@launch
                            }
                        }
                    }
                    if (_state.value.callStatus == CallStatus.CALLING && _state.value.activeCall?.callId == newCall.callId) {
                        val hasLocalInternet = ResilientDns.isNetworkInternetValidated(context)
                        val timeoutText = if (!hasLocalInternet || _state.value.connectionStatusText.startsWith("No Internet")) {
                            "No Internet / Connection Lost"
                        } else {
                            "User Offline / Unavailable"
                        }
                        _state.value = _state.value.copy(connectionStatusText = timeoutText)
                        delay(2000)
                        if (_state.value.callStatus == CallStatus.CALLING && _state.value.activeCall?.callId == newCall.callId) {
                            endCall()
                        }
                        return@launch
                    }
                }
                
                // If it reached RINGING, give it another 45 seconds to answer
                delay(45000)
                if ((_state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING) && _state.value.activeCall?.callId == newCall.callId && !isCallTerminated(newCall.callId)) {
                    val (remoteNow, remoteSnap) = try {
                        withContext(Dispatchers.IO) {
                            fetchCallDocRaceServerAndRest(
                                callId = newCall.callId,
                                timeoutMs = 3500L
                            ) { it.status == CallStatus.ANSWERED || !it.answerSdp.isNullOrBlank() || it.status == CallStatus.DECLINED || it.status == CallStatus.ENDED }
                        }
                    } catch (_: Exception) { null to null }
                    if (remoteNow != null && (remoteNow.status == CallStatus.ANSWERED || !remoteNow.answerSdp.isNullOrBlank())) {
                        com.example.util.logging.LksLogger.event(
                            "CALL_ENGINE",
                            "RINGING_TIMEOUT_AVERTED_ANSWERED",
                            mapOf("callId" to newCall.callId)
                        )
                        handleCallDocumentUpdate(remoteNow, remoteSnap, isCaller = true)
                        return@launch
                    }
                    if ((_state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING) && _state.value.activeCall?.callId == newCall.callId) {
                        _state.value = _state.value.copy(connectionStatusText = "No Answer")
                        delay(2000)
                        if ((_state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING) && _state.value.activeCall?.callId == newCall.callId) endCall()
                    }
                }
            }
        } finally {
            isInitiatingCall.set(false)
        }
    } // end initiateCall

    private var idleIncomingCallRestWatchdogJob: Job? = null
    private var postCallIncomingWatchdogJob: Job? = null
    @Volatile
    private var lastCallEndedAtMs: Long = 0L

    private fun ensureIdleIncomingCallRestWatchdog(phoneNumber: String) {
        if (phoneNumber.isBlank()) return
        if (idleIncomingCallRestWatchdogJob?.isActive == true) return
        idleIncomingCallRestWatchdogJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val intervalMs = if (com.example.MainActivity.isForeground) 1500L else 3000L
                delay(intervalMs)
                val targetPhone = myPhoneNumber.ifBlank { phoneNumber }
                val st = _state.value.callStatus
                val withinPostCallGrace = (System.currentTimeMillis() - lastCallEndedAtMs) < 60_000L
                val isAppActiveOrRecentCall = com.example.MainActivity.isForeground || withinPostCallGrace
                val isReconnectingAfterDrop = st == CallStatus.ANSWERED && !isPeerOrIceConnected()
                if (targetPhone.isNotBlank() && (st == CallStatus.IDLE || isReconnectingAfterDrop) && (isAppActiveOrRecentCall || isReconnectingAfterDrop)) {
                    pollPendingIncomingCallsViaRest(targetPhone)
                }
            }
        }
    }

    private fun schedulePostCallIncomingWatchdog() {
        lastCallEndedAtMs = System.currentTimeMillis()
        val targetPhone = getEffectivePhoneNumber()
        if (targetPhone.isBlank()) return
        // Re-attach the Firestore incoming listener after every call so a stream that went stale
        // during a 15–60 minute conversation immediately receives rapid redials.
        listenForIncomingCalls(targetPhone)
        postCallIncomingWatchdogJob?.cancel()
        postCallIncomingWatchdogJob = scope.launch(Dispatchers.IO) {
            for (waitMs in longArrayOf(800L, 1700L, 2800L)) {
                delay(waitMs)
                if (_state.value.callStatus == CallStatus.IDLE) {
                    pollPendingIncomingCallsViaRest(targetPhone)
                }
            }
        }
    }

    /**
     * Concurrently verifies with Firestore Server/REST that an incoming call push is still live
     * (not already timed out, cancelled, or ended by the caller while FCM was delayed on cellular CGNAT).
     */
    fun verifyIncomingCallStillLiveOrAbortGhost(
        callId: String,
        callerNumber: String,
        callerName: String,
        callType: String,
        onGhostAborted: () -> Unit
    ) {
        if (callId.isBlank()) return
        scope.launch(Dispatchers.IO) {
            for (checkIdx in 0..1) {
                if (checkIdx > 0) delay(1600L)
                if (isCallTerminated(callId)) return@launch
                val cur = _state.value
                if (cur.activeCall?.callId == callId && cur.callStatus == CallStatus.ANSWERED) return@launch
                try {
                    val (remoteDoc, _) = fetchCallDocRaceServerAndRest(
                        callId = callId,
                        timeoutMs = 2800L
                    ) { dto ->
                        dto.status == CallStatus.ENDED ||
                            dto.status == CallStatus.DECLINED ||
                            dto.status == CallStatus.MISSED ||
                            !dto.offerSdp.isNullOrBlank()
                    }
                    if (remoteDoc != null) {
                        val isTerminatedRemotely = remoteDoc.status == CallStatus.ENDED ||
                            remoteDoc.status == CallStatus.DECLINED ||
                            remoteDoc.status == CallStatus.MISSED
                        val isStaleRemotely = IceTurnConfigManager.isIncomingCallPushStale(remoteDoc.createdAt)
                        if (isTerminatedRemotely || isStaleRemotely) {
                            Log.w(
                                "WebRtcEngine",
                                "🛡️ Live verification caught Ghost Call $callId (status=${remoteDoc.status}, createdAt=${remoteDoc.createdAt}) — aborting ring immediately"
                            )
                            com.example.util.logging.LksLogger.event(
                                "CALL_ENGINE",
                                "GHOST_CALL_ABORTED_LIVE_CHECK",
                                mapOf(
                                    "callId" to callId,
                                    "remoteStatus" to remoteDoc.status.name,
                                    "createdAt" to remoteDoc.createdAt,
                                    "caller" to callerNumber
                                )
                            )
                            withContext(Dispatchers.Main) {
                                onGhostAborted()
                            }
                            return@launch
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    fun listenForIncomingCalls(phoneNumber: String) {
        if (phoneNumber.isBlank()) return
        myPhoneNumber = phoneNumber
        ensureGlobalNetworkRecovery()
        ensureIdleIncomingCallRestWatchdog(phoneNumber)
        pollPendingIncomingCallsViaRest(phoneNumber)
        incomingListenerRetryJob?.cancel()
        incomingCallListener?.remove()

        val distinctVariations = com.example.util.ContactsHelper.generateNumberVariations(phoneNumber)

        incomingCallListener = firestore.collection("calls")
            .whereIn("calleeNumber", distinctVariations)
            .addSnapshotListener { snapshot, e ->
                if (e != null) {
                    Log.w("WebRtcEngine", "Incoming call snapshot listener error (${e.code}): ${e.message} — polling REST & scheduling re-attach")
                    pollPendingIncomingCallsViaRest(phoneNumber)
                    incomingListenerRetryJob?.cancel()
                    incomingListenerRetryJob = scope.launch {
                        delay(3000L)
                        listenForIncomingCalls(phoneNumber)
                        pollPendingIncomingCalls(phoneNumber)
                    }
                    return@addSnapshotListener
                }
                handleIncomingCallsSnapshot(snapshot, phoneNumber)
            }
    }

    private fun pollPendingIncomingCalls(phoneNumber: String) {
        if (phoneNumber.isBlank()) return
        val distinctVariations = com.example.util.ContactsHelper.generateNumberVariations(phoneNumber)
        firestore.collection("calls")
            .whereIn("calleeNumber", distinctVariations)
            .get()
            .addOnSuccessListener { snapshot ->
                handleIncomingCallsSnapshot(snapshot, phoneNumber)
            }
            .addOnFailureListener { e ->
                Log.w("WebRtcEngine", "One-shot pending incoming call poll failed: ${e.message} — trying REST fallback")
                pollPendingIncomingCallsViaRest(phoneNumber)
            }
    }

    private val isPollingIncomingRest = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun pollPendingIncomingCallsViaRest(phoneNumber: String) {
        if (phoneNumber.isBlank()) return
        val distinctVariations = com.example.util.ContactsHelper.generateNumberVariations(phoneNumber)
        if (distinctVariations.isEmpty()) return
        if (!isPollingIncomingRest.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                val restCalls = restClient.queryPendingIncomingCallsViaRest(distinctVariations)
                if (restCalls.isEmpty()) return@launch
                val statusMap = restCalls.associate { it.callId to it.status.name }
                withContext(Dispatchers.Main) {
                    handleIncomingCallsList(restCalls, phoneNumber, statusMap)
                }
            } finally {
                isPollingIncomingRest.set(false)
            }
        }
    }

    private fun handleIncomingCallsSnapshot(snapshot: com.google.firebase.firestore.QuerySnapshot?, phoneNumber: String) {
        val activeCalls = snapshot?.documents?.mapNotNull { doc ->
            doc.toObject(CallDto::class.java)?.let { if (it.callId.isBlank()) it.copy(callId = doc.id) else it }
        } ?: emptyList()
        val statusMap = snapshot?.documents?.mapNotNull { doc ->
            val st = doc.getString("status")
            if (st != null) doc.id to st else null
        }?.toMap() ?: emptyMap()
        handleIncomingCallsList(activeCalls, phoneNumber, statusMap)
    }

    private fun handleIncomingCallsList(
        activeCalls: List<CallDto>,
        phoneNumber: String,
        snapshotStatusById: Map<String, String>
    ) {
        val cleanDigits = phoneNumber.replace(Regex("[^0-9]"), "")
        val now = System.currentTimeMillis()

                // Auto-cleanup finished calls (>30s old) and abandoned zombie calls (>1h old) from Firestore to keep DB lean & fast
                for (call in activeCalls) {
                    val ageMs = now - call.createdAt
                    val isFinishedAndOld = (call.status == CallStatus.ENDED || call.status == CallStatus.DECLINED || call.status == CallStatus.MISSED) && (ageMs > 30_000L)
                    val isAbandonedZombie = call.createdAt > 0L && ageMs > 3_600_000L && _state.value.activeCall?.callId != call.callId
                    if (isFinishedAndOld || isAbandonedZombie) {
                        deleteCallAndCandidates(call.callId)
                    }
                }

                if (seenCallIds.size > 200) {
                    seenCallIds.clear()
                }

                // If we are currently ringing/calling on a call that the caller ended/cancelled, end it immediately
                val currentActive = _state.value.activeCall
                if (currentActive != null && (_state.value.callStatus == CallStatus.RINGING || _state.value.callStatus == CallStatus.CALLING)) {
                    val statusStr = snapshotStatusById[currentActive.callId]
                    if (statusStr == CallStatus.ENDED.name || statusStr == CallStatus.DECLINED.name || statusStr == CallStatus.MISSED.name) {
                        Log.d("WebRtcEngine", "Incoming call was terminated by caller: ${currentActive.callId} ($statusStr)")
                        endCallInternalLocal(try { CallStatus.valueOf(statusStr) } catch (_: Exception) { CallStatus.MISSED })
                    }
                }

                // Filter for FRESH incoming calls (<=32s old, preventing Ghost Calls from expired invites) not initiated by self
                val rawIncomingCall = activeCalls
                    .filter {
                        (it.status == CallStatus.CALLING || it.status == CallStatus.RINGING) &&
                            !IceTurnConfigManager.isIncomingCallPushStale(it.createdAt, now)
                    }
                    .filter { it.callerNumber != myPhoneNumber && it.callerNumber.replace(Regex("[^0-9]"), "") != cleanDigits }
                    .maxByOrNull { it.createdAt }

                val incomingCall = rawIncomingCall?.let { raw ->
                    val resolvedNum = resolveCallerNumberForCall(raw.callId, raw.callerNumber)
                    val resolvedNm = resolveCallerNameForCall(raw.callId, raw.callerName, resolvedNum)
                    val (fcm, web) = resolveCallerTokensForCall(raw.callId, resolvedNum, raw)
                    com.example.data.model.CallIdentitySanitizer.mergeCallPreservingIdentity(
                        incoming = raw.copy(
                            callerNumber = resolvedNum.ifBlank { raw.callerNumber },
                            callerName = resolvedNm.ifBlank { raw.callerName },
                            callerFcmToken = raw.callerFcmToken.ifBlank { fcm },
                            callerWebToken = raw.callerWebToken.ifBlank { web }
                        ),
                        existing = _state.value.activeCall?.takeIf { it.callId == raw.callId }
                    )
                }

                // 1. Industry Standard Telecom Call Glare / Collision Resolution (Both parties call each other simultaneously)
                if (incomingCall != null && currentActive != null &&
                    _state.value.isCaller &&
                    (_state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING) &&
                    com.example.util.ContactsHelper.numbersMatch(currentActive.calleeNumber, incomingCall.callerNumber) &&
                    !isCallTerminated(incomingCall.callId)
                ) {
                    Log.i("WebRtcEngine", "⚡ Call Glare detected: simultaneous calls between $myPhoneNumber and ${incomingCall.callerNumber}")
                    val myClean = myPhoneNumber.replace(Regex("[^0-9]"), "").takeLast(10)
                    val peerClean = incomingCall.callerNumber.replace(Regex("[^0-9]"), "").takeLast(10)
                    val weWinAsCaller = if (myClean != peerClean) myClean > peerClean else (currentActive.callId > incomingCall.callId)
                    if (weWinAsCaller) {
                        // We WIN tie-breaker as Caller. Maintain our outgoing call and mark peer's duplicate doc as merged.
                        Log.i("WebRtcEngine", "Glare resolved: We win as Caller. Continuing outgoing call ${currentActive.callId}")
                        markCallTerminated(incomingCall.callId)
                        firestore.collection("calls").document(incomingCall.callId).set(
                            mapOf(
                                "status" to CallStatus.DECLINED.name,
                                "reason" to "glare_merged",
                                "endedAt" to System.currentTimeMillis()
                            ),
                            com.google.firebase.firestore.SetOptions.merge()
                        )
                    } else {
                        // We YIELD tie-breaker as Callee. Silently cancel our outgoing call and auto-answer peer's incoming call!
                        Log.i("WebRtcEngine", "Glare resolved: We yield as Callee. Auto-answering ${incomingCall.callId} because both users dialed simultaneously!")
                        if (!incomingCall.offerSdp.isNullOrBlank()) {
                            cacheIncomingOffer(incomingCall.callId, incomingCall.offerSdp)
                        }
                        incomingCall.callerCandidates.forEach { addCandidateDirect(it) }
                        resolveGlareByYieldingAndAutoAnswering(
                            losingOutgoingCallId = currentActive.callId,
                            winningIncomingCallId = incomingCall.callId,
                            callerName = incomingCall.callerName.ifBlank { currentActive.calleeName },
                            callerNumber = incomingCall.callerNumber,
                            callTypeStr = incomingCall.callType.name
                        )
                    }
                    return
                }

                // 2. Industry Standard: Newer Call Upgrade from Same Caller (Caller retried while callee was already ringing)
                if (incomingCall != null && currentActive != null && _state.value.callStatus == CallStatus.RINGING &&
                    com.example.util.ContactsHelper.numbersMatch(currentActive.callerNumber, incomingCall.callerNumber) &&
                    incomingCall.callId != currentActive.callId &&
                    incomingCall.createdAt >= currentActive.createdAt &&
                    !isCallTerminated(incomingCall.callId)
                ) {
                    Log.i("WebRtcEngine", "Caller initiated a newer call ${incomingCall.callId} (replacing ${currentActive.callId}). Upgrading active ringing call.")
                    markCallTerminated(currentActive.callId)
                    recordSeenCall(incomingCall.callId)
                    // Update new call in Firestore to RINGING
                    firestore.collection("calls").document(incomingCall.callId).update("status", CallStatus.RINGING.name)
                    // Update local state to point to new call
                    _state.value = _state.value.copy(activeCall = incomingCall, isCaller = false)
                    prewarmPushSocket()
                    listenToActiveCall(incomingCall.callId, isCaller = false)
                    listenForIceCandidates(incomingCall.callId, isCaller = false)
                    return
                }

                // Guard against clobbering an active call with a different person, while allowing
                // a fresh redial from the SAME peer to cleanly supersede a stale/dropped call.
                val curStatusForIncoming = _state.value.callStatus
                val isCurStatusIdle = curStatusForIncoming == CallStatus.IDLE ||
                    curStatusForIncoming == CallStatus.ENDED ||
                    curStatusForIncoming == CallStatus.DECLINED ||
                    curStatusForIncoming == CallStatus.MISSED ||
                    currentActive == null
                val isSamePeerIncoming = incomingCall != null && currentActive != null && (
                    com.example.util.ContactsHelper.numbersMatch(currentActive.callerNumber, incomingCall.callerNumber) ||
                        com.example.util.ContactsHelper.numbersMatch(currentActive.calleeNumber, incomingCall.callerNumber)
                    )
                val shouldSupersedeInSnapshot = incomingCall != null && currentActive != null &&
                    IceTurnConfigManager.shouldSupersedeActiveCallForRedial(
                        activeCallId = currentActive.callId,
                        incomingCallId = incomingCall.callId,
                        isSamePeer = isSamePeerIncoming,
                        isSimultaneousGlare = false,
                        isActiveStatusBusy = !isCurStatusIdle,
                        activeCreatedAtMs = currentActive.createdAt,
                        incomingCreatedAtMs = incomingCall.createdAt,
                        isTransportConnected = isPeerOrIceConnected()
                    )
                val isReadyForNewCall = isCurStatusIdle || shouldSupersedeInSnapshot

                if (incomingCall != null && isReadyForNewCall && incomingCall.callId !in seenCallIds && !isCallAnsweredOrFinished(incomingCall.callId)) {
                    if (shouldSupersedeInSnapshot && currentActive != null) {
                        Log.i("WebRtcEngine", "🔄 Snapshot incoming redial ${incomingCall.callId} superseding stale/dropped call ${currentActive.callId}")
                        replaceStaleSamePeerCallForRedial(currentActive.callId)
                    }
                    recordSeenCall(incomingCall.callId)
                    cacheIncomingCallMeta(
                        callId = incomingCall.callId,
                        callerNumber = incomingCall.callerNumber,
                        callerName = incomingCall.callerName,
                        callType = incomingCall.callType.name,
                        callerFcmToken = incomingCall.callerFcmToken,
                        callerWebToken = incomingCall.callerWebToken
                    )

                    val firebaseMgr = com.example.data.repository.FirebaseManager.getInstance(context)
                    if (firebaseMgr.isDndEnabled() || firebaseMgr.isNumberBlocked(incomingCall.callerNumber)) {
                        Log.d("WebRtcEngine", "Incoming call auto-declined by DND or Blocklist: ${incomingCall.callId} from ${incomingCall.callerNumber}")
                        markCallTerminated(incomingCall.callId)
                        firestore.collection("calls").document(incomingCall.callId).update("status", CallStatus.DECLINED.name)
                        return
                    }
                    
                    if (!isCallTerminated(incomingCall.callId)) {
                        acknowledgeIncomingCallRingingImmediately(
                            callId = incomingCall.callId,
                            callerNumber = incomingCall.callerNumber,
                            callerName = incomingCall.callerName,
                            callerFcmToken = incomingCall.callerFcmToken,
                            callerWebToken = incomingCall.callerWebToken
                        )
                    }
                    headsetButtonManager.startListening()

                    // Register with Android Telecom to get system-call priority on all OEMs
                    // (same mechanism WhatsApp/Telegram use — bypasses battery saver, app kill, Doze)
                    try {
                        com.example.services.LksTelecomManager.reportIncomingCall(
                            context = context,
                            callId = incomingCall.callId,
                            callerName = incomingCall.callerName,
                            callerNumber = incomingCall.callerNumber,
                            callType = incomingCall.callType
                        )
                    } catch (e: Exception) {
                        Log.w("WebRtcEngine", "Telecom reportIncomingCall failed (non-fatal): ${e.message}")
                    }

                    resetIdleJob?.cancel()
                    resetIdleJob = null
                    _state.value = WebRtcState(
                        activeCall = incomingCall.copy(status = CallStatus.RINGING),
                        callStatus = CallStatus.RINGING,
                        callType = incomingCall.callType,
                        isCaller = false,
                        connectionStatusText = "Incoming Call"
                    )

                    // Wake screen and route to lockscreen activity or floating pill if unlocked
                    try {
                        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
                        val isLocked = km?.isKeyguardLocked == true
                        val isInteractive = pm?.isInteractive == true

                        // Start custom incoming ringtone immediately (<10ms)
                        com.example.util.LksIncomingRingtonePlayer.start(context, incomingCall.callerNumber, incomingCall.callId)

                        if (isLocked || !isInteractive) {
                            try {
                                if (incomingCallWakeLock?.isHeld == true) incomingCallWakeLock?.release()
                            } catch (_: Exception) {}
                            incomingCallWakeLock = pm?.newWakeLock(
                                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                                android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                                android.os.PowerManager.ON_AFTER_RELEASE,
                                "lksdialer:incoming_call_wake_engine"
                            )?.apply { acquire(15000) }

                            val launchIntent = Intent(context, com.example.MainActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                putExtra("incoming_call", true)
                                putExtra("call_id", incomingCall.callId)
                                putExtra("caller_name", incomingCall.callerName)
                                putExtra("caller_number", incomingCall.callerNumber)
                                putExtra("call_type", incomingCall.callType.name)
                            }
                            context.startActivity(launchIntent)
                        } else if (!com.example.MainActivity.isForeground) {
                            // Phone is UNLOCKED & user is outside the app:
                            val canDrawOverlays = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                                android.provider.Settings.canDrawOverlays(context)
                            } else true

                            if (canDrawOverlays) {
                                Log.i("WebRtcEngine", "Phone unlocked & outside app -> showing incoming call overlay pill")
                                com.example.services.FloatingCallBubbleService.showIncoming(
                                    context,
                                    incomingCall.callId,
                                    incomingCall.callerName,
                                    incomingCall.callerNumber,
                                    incomingCall.callType
                                )
                            } else {
                                Log.i("WebRtcEngine", "Overlay permission not granted -> launching call activity as fallback")
                                val launchIntent = Intent(context, com.example.MainActivity::class.java).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    putExtra("incoming_call", true)
                                    putExtra("call_id", incomingCall.callId)
                                    putExtra("caller_name", incomingCall.callerName)
                                    putExtra("caller_number", incomingCall.callerNumber)
                                    putExtra("call_type", incomingCall.callType.name)
                                }
                                context.startActivity(launchIntent)
                            }
                        }
                    } catch (_: Exception) {}

                    // Pre-warm: build PeerConnection + pool local TURN relay candidates FIRST during ringing
                    // BEFORE calling cacheIncomingOffer so preNegotiateAnswerDuringRinging has a ready PeerConnection
                    // and its prebuiltAnswerSdp is never wiped out!
                    incomingCall.callerCandidates.forEach { addCandidateDirect(it) }
                    preWarmForIncomingCall(incomingCall)
                    if (!incomingCall.offerSdp.isNullOrBlank()) {
                        cacheIncomingOffer(incomingCall.callId, incomingCall.offerSdp)
                    }

                    listenToActiveCall(incomingCall.callId, isCaller = false)
                    listenForIceCandidates(incomingCall.callId, isCaller = false)
                    startRingingOfferAndRelayPrefetch(incomingCall.callId)
                }
    }

    /**
     * ⚡ Telecom Simultaneous Call Glare Auto-Merge:
     * When User A and User B dial each other at the exact same moment, the side that yields the
     * deterministic tie-breaker calls this method to silently retire its own outgoing call document
     * and immediately auto-answer the winning incoming call (since both users already pressed Call!).
     */
    fun resolveGlareByYieldingAndAutoAnswering(
        losingOutgoingCallId: String,
        winningIncomingCallId: String,
        callerName: String? = null,
        callerNumber: String? = null,
        callTypeStr: String? = null
    ) {
        scope.launch(Dispatchers.Main) {
            if (isCallTerminated(winningIncomingCallId)) return@launch
            Log.i("WebRtcEngine", "⚡ resolveGlareByYieldingAndAutoAnswering: retiring losing outgoing call $losingOutgoingCallId -> auto-answering winning call $winningIncomingCallId")

            // 1. Preserve any cached offerSdp & remote candidates for the winning incoming call before tearing down the losing outgoing call
            val preservedOffer = cachedIncomingOfferSdp
            val preservedCandidates = synchronized(queuedRemoteIceCandidates) {
                queuedRemoteIceCandidates.toList()
            }

            // 2. Mark losing outgoing call terminated & retire its Firestore document so peer ignores it
            if (losingOutgoingCallId.isNotBlank() && losingOutgoingCallId != winningIncomingCallId) {
                markCallTerminated(losingOutgoingCallId)
                patchCallDocViaRest(
                    callId = losingOutgoingCallId,
                    stringFields = mapOf("status" to CallStatus.ENDED.name, "reason" to "glare_merged"),
                    longFields = mapOf("endedAt" to System.currentTimeMillis())
                )
                try {
                    firestore.collection("calls").document(losingOutgoingCallId).set(
                        mapOf(
                            "status" to CallStatus.ENDED.name,
                            "reason" to "glare_merged",
                            "endedAt" to System.currentTimeMillis()
                        ),
                        com.google.firebase.firestore.SetOptions.merge()
                    )
                } catch (_: Exception) {}
            }

            // 3. Silently tear down the losing outgoing PeerConnection and timers without flashing IDLE screen or playing end-call tone
            timerJob?.cancel()
            timerJob = null
            activeCallPollingJob?.cancel()
            activeCallPollingJob = null
            postAnswerSyncJob?.cancel()
            postAnswerSyncJob = null
            callerRingWatchdogJob?.cancel()
            callerRingWatchdogJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            activeCallListener?.remove()
            activeCallListener = null
            iceCandidateListener?.remove()
            iceCandidateListener = null
            cleanupMediaAndPeerConnection()
            signalingManager.cleanup()
            callSession.reset(winningIncomingCallId)

            // 4. Restore preserved offerSdp and remote ICE candidates for the winning incoming call
            if (!preservedOffer.isNullOrBlank()) {
                cachedIncomingOfferSdp = preservedOffer
            }
            if (preservedCandidates.isNotEmpty()) {
                synchronized(queuedRemoteIceCandidates) {
                    queuedRemoteIceCandidates.addAll(preservedCandidates)
                }
            }

            // 5. Auto-answer the winning incoming call immediately!
            answerIncomingCall(
                callId = winningIncomingCallId,
                callerName = callerName,
                callerNumber = callerNumber,
                callTypeStr = callTypeStr
            )
        }
    }

    /**
     * ⚡ Ultra-fast call answering entry point for Notification and Floating Bubble actions (<100ms).
     * Connects WebRTC audio immediately in the background without waiting for Activity lifecycle.
     */
    fun answerIncomingCall(
        callId: String,
        callerName: String? = null,
        callerNumber: String? = null,
        callTypeStr: String? = null
    ) {
        if (isCallTerminated(callId)) {
            Log.w("WebRtcEngine", "answerIncomingCall aborted: call $callId was already terminated locally")
            return
        }

        recordSeenCall(callId)
        markCallAnsweredLocally(callId)
        com.example.util.logging.LksLogger.recordCallStart(
            callId = callId,
            role = "CALLEE",
            peer = callerNumber ?: "",
            callType = callTypeStr ?: "AUDIO"
        )
        com.example.util.logging.LksLogger.mutateCallDiagnostic(callId) {
            if (it.answeredAtMs == 0L) it.answeredAtMs = System.currentTimeMillis()
        }
        callEpoch.incrementAndGet()
        activeCallSessionId = callId
        resetIdleJob?.cancel()
        resetIdleJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        fetchIceServersAsync {}

        val resolvedTypeStr = resolveCallTypeForCall(callId, callTypeStr)
        val type = try { CallType.valueOf(resolvedTypeStr) } catch (_: Exception) { CallType.AUDIO }
        if (type == CallType.VIDEO) {
            isDirectVideoCall = true
        }

        // 0. Prepare caller identity and tokens for instant in-band push and accurate call logs
        val fbMgr = com.example.data.repository.FirebaseManager.getInstance(context)
        val currentCall = _state.value.activeCall?.takeIf { it.callId == callId }
        val callerNum = resolveCallerNumberForCall(callId, callerNumber)
        val callerNm = resolveCallerNameForCall(callId, callerName, callerNum)
        cacheIncomingCallMeta(callId, callerNum, callerNm, type.name)
        val (targetFcm, targetWeb) = resolveCallerTokensForCall(callId, callerNum, currentCall)
        val myEffectiveNum = getEffectivePhoneNumber()
        val isPcConnected = peerConnection?.connectionState() == PeerConnection.PeerConnectionState.CONNECTED ||
            peerConnection?.iceConnectionState() == PeerConnection.IceConnectionState.CONNECTED ||
            peerConnection?.iceConnectionState() == PeerConnection.IceConnectionState.COMPLETED

        // 2. Ensure real-time active call & ICE listeners are attached immediately
        listenToActiveCall(callId, isCaller = false)
        listenForIceCandidates(callId, isCaller = false)

        // 3. Fast-path: Check if WebRtcEngine already has this call cached with offerSdp!
        val offerFromMem = currentCall?.offerSdp ?: cachedIncomingOfferSdp
        if (!offerFromMem.isNullOrBlank()) {
            val baseCall = CallDto(
                callId = callId,
                callerName = callerNm,
                callerNumber = callerNum,
                calleeNumber = myEffectiveNum,
                callType = type,
                status = CallStatus.ANSWERED,
                offerSdp = offerFromMem,
                callerFcmToken = targetFcm,
                callerWebToken = targetWeb
            )
            val mergedActive = com.example.data.model.CallIdentitySanitizer.mergeCallPreservingIdentity(
                incoming = baseCall,
                existing = _state.value.activeCall?.takeIf { it.callId == callId }
            ).copy(status = CallStatus.ANSWERED, offerSdp = offerFromMem)
            _state.value = _state.value.copy(
                activeCall = mergedActive,
                callStatus = CallStatus.ANSWERED,
                callType = if (mergedActive.callType == CallType.VIDEO) CallType.VIDEO else type,
                isCaller = false,
                connectionStatusText = if (isPcConnected) "Connected" else "Connecting audio..."
            )
            Log.i("WebRtcEngine", "⚡ Fast-path answer: call $callId already cached with offerSdp in RAM -> answering immediately")
            answerCall()
            return
        }

        // ⚡ Direct Fast-Ack FCM Push + REST Patch when offerSdp is not yet in RAM:
        // Immediately inform Caller that Callee pressed answer (<100ms) to stop ringing while fetching offer.
        patchCallDocViaRest(
            callId = callId,
            stringFields = mapOf("status" to CallStatus.ANSWERED.name),
            longFields = mapOf("answeredAt" to System.currentTimeMillis())
        )
        if (callerNum.isNotBlank()) {
            triggerPushNotification(
                calleeNumber = callerNum,
                callerName = myEffectiveNum,
                callerNumber = myEffectiveNum,
                callType = type.name,
                callId = callId,
                type = "call_answered",
                explicitFcmToken = targetFcm,
                explicitWebToken = targetWeb
            )
            Log.i("WebRtcEngine", "⚡ Fallback fast-ack 'call_answered' push dispatched to caller $callerNum (offer pending)")
        }

        // 4. Immediate background answer path (offerSdp being fetched or arriving):
        Log.i("WebRtcEngine", "⚡ Immediate answering in background for call $callId (offer pending)")
        val optimisticBase = CallDto(
            callId = callId,
            callerName = callerNm,
            callerNumber = callerNum,
            calleeNumber = myEffectiveNum,
            callType = type,
            status = CallStatus.ANSWERED
        )
        val optimisticCall = com.example.data.model.CallIdentitySanitizer.mergeCallPreservingIdentity(
            incoming = optimisticBase,
            existing = currentCall
        ).copy(status = CallStatus.ANSWERED)

        _state.value = _state.value.copy(
            activeCall = optimisticCall,
            callStatus = CallStatus.ANSWERED,
            callType = type,
            isCaller = false,
            connectionStatusText = if (isPcConnected) "Connected" else "Connecting audio..."
        )
        sendPeerAnsweredSignal(callId, null)
        if (isPcConnected && (timerJob == null || _state.value.callStartedAtMillis == 0L)) {
            startCallTimer()
        }

        fbMgr.recordCallStarted(
            callId = callId,
            direction = com.example.data.model.CallDirection.INCOMING,
            otherPartyNumber = optimisticCall.callerNumber,
            otherPartyName = optimisticCall.callerName,
            callType = type
        )

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.cancel(1001)
        com.example.util.LksIncomingRingtonePlayer.stop(callId)
        com.example.util.CallSoundEffectsManager.stopRingbackTone()
        com.example.services.FloatingCallBubbleService.silenceRingtone(context)

        com.example.services.ActiveCallService.start(context, callId, type.name)
        headsetButtonManager.startListening()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try { com.example.services.LksConnectionService.setCallActive() } catch (_: Exception) {}
        }
        try { audioDeviceModule?.setSpeakerMute(false) } catch (_: Exception) {}
        try { audioDeviceModule?.setMicrophoneMute(_state.value.isMuted) } catch (_: Exception) {}
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (!isCallTerminated(callId) &&
                _state.value.activeCall?.callId == callId &&
                _state.value.callStatus == CallStatus.ANSWERED
            ) {
                configureAudio(type)
            }
        }

        val needFreshTurnForNewPc = peerConnection == null &&
            !IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 60L)

        fun finishBackgroundAnswerSetup() {
            if (isCallTerminated(callId) || _state.value.activeCall?.callId != callId) return
            // Reuse pre-warmed PeerConnection (or create right away) so it is ready the moment offerSdp is resolved
            reuseOrCreatePeerConnectionForAnswer(callId = callId, callType = type)
            scheduleZeroDelayPostAnswerAudioVerification(callId)
            if (type == CallType.VIDEO) {
                startVideoCaptureIfNeeded()
            }
            val latestOffer = _state.value.activeCall?.offerSdp ?: cachedIncomingOfferSdp
            if (!latestOffer.isNullOrBlank()) {
                _state.value = _state.value.copy(
                    activeCall = _state.value.activeCall?.copy(offerSdp = latestOffer)
                )
                processOfferSdpIfAvailable()
            }
        }

        if (needFreshTurnForNewPc) {
            scope.launch(Dispatchers.IO) {
                try {
                    withTimeoutOrNull(1200L) { getFreshIceServers() }
                } catch (_: Exception) {}
                withContext(Dispatchers.Main) {
                    finishBackgroundAnswerSetup()
                }
            }
        } else {
            finishBackgroundAnswerSetup()
        }
        postAnswerSyncJob?.cancel()
        postAnswerSyncJob = scope.launch(Dispatchers.IO) {
            for (attempt in 1..80) {
                if (isCallTerminated(callId) || _state.value.callStatus == CallStatus.ENDED || _state.value.callStatus == CallStatus.DECLINED) break
                if (hasProcessedOffer && isPeerOrIceConnected()) break
                val currentMemOffer = _state.value.activeCall?.offerSdp ?: cachedIncomingOfferSdp
                if (!currentMemOffer.isNullOrBlank() && !hasProcessedOffer) {
                    cachedIncomingOfferSdp = currentMemOffer
                    Log.i("WebRtcEngine", "⚡ In-memory offerSdp ready in answerIncomingCall fetch for $callId -> processing SDP answer")
                    withContext(Dispatchers.Main) {
                        if (!isCallTerminated(callId) && !hasProcessedOffer) {
                            processOfferSdpIfAvailable()
                        }
                    }
                }
                try {
                    val (resolvedCall, _) = fetchCallDocRaceServerAndRest(
                        callId = callId,
                        timeoutMs = 3200L
                    ) { dto ->
                        val hasRelayInDoc = dto.callerCandidates.any { it.contains("typ relay") }
                        val hasUnseenInDoc = dto.callerCandidates.any { it !in processedCandidateStrings }
                        (!dto.offerSdp.isNullOrBlank() && (!hasProcessedOffer || hasRelayInDoc || hasUnseenInDoc)) ||
                            dto.status == CallStatus.ENDED ||
                            dto.status == CallStatus.DECLINED ||
                            dto.status == CallStatus.MISSED
                    }
                    val docOffer = resolvedCall?.offerSdp
                    resolvedCall?.callerCandidates?.forEach { addCandidateDirect(it) }
                    if (!docOffer.isNullOrBlank()) {
                        cachedIncomingOfferSdp = docOffer
                        withContext(Dispatchers.Main) {
                            if (!isCallTerminated(callId)) {
                                val existingActive = _state.value.activeCall?.takeIf { it.callId == callId }
                                val merged = com.example.data.model.CallIdentitySanitizer.mergeCallPreservingIdentity(
                                    incoming = resolvedCall ?: existingActive ?: CallDto(callId = callId),
                                    existing = existingActive
                                ).copy(status = CallStatus.ANSWERED, offerSdp = docOffer)
                                _state.value = _state.value.copy(activeCall = merged)
                                fbMgr.recordCallStarted(
                                    callId = callId,
                                    direction = com.example.data.model.CallDirection.INCOMING,
                                    otherPartyNumber = merged.callerNumber,
                                    otherPartyName = merged.callerName,
                                    callType = merged.callType
                                )
                                if (!hasProcessedOffer) {
                                    Log.i("WebRtcEngine", "⚡ Offer SDP retrieved via fast server/REST race (attempt $attempt) for $callId -> processing SDP answer")
                                    processOfferSdpIfAvailable()
                                }
                            }
                        }
                        if (hasProcessedOffer && isPeerOrIceConnected()) {
                            break
                        }
                    }
                    if (resolvedCall?.status == CallStatus.ENDED || resolvedCall?.status == CallStatus.DECLINED || resolvedCall?.status == CallStatus.MISSED) {
                        break
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.d("WebRtcEngine", "answerIncomingCall offer/candidate fetch attempt $attempt failed: ${e.message}")
                }
                delay(if (attempt <= 10) 100L else 200L)
            }
        }
        if (isPcConnected && (timerJob == null || _state.value.callStartedAtMillis == 0L)) {
            startCallTimer()
        }
        registerNetworkHandoffCallback()
    }

    /**
     * Aggressive offerSdp & callerCandidates pre-fetch during ringing:
     * Runs concurrently while user hears the ringtone (3-5s).
     * Even if offerSdp already arrived via the initial t=0ms FCM push, keeps polling until we
     * ALSO acquire the Caller's TURN `typ relay` candidates from `callerCandidates` so that
     * tapping Accept connects voice in 0ms across separate mobile networks.
     */
    private fun startRingingOfferAndRelayPrefetch(callId: String) {
        if (incomingOfferFetchJob?.isActive == true && currentListeningCallId == callId) {
            Log.d("WebRtcEngine", "startRingingOfferAndRelayPrefetch: job already active for $callId - preserving")
            return
        }
        incomingOfferFetchJob?.cancel()
        incomingOfferFetchJob = scope.launch(Dispatchers.IO) {
            for (attempt in 1..60) {
                if (isCallTerminated(callId) || _state.value.callStatus == CallStatus.ENDED || _state.value.callStatus == CallStatus.DECLINED) break
                if (hasProcessedOffer && isPeerOrIceConnected()) break
                val currentOffer = _state.value.activeCall?.offerSdp ?: cachedIncomingOfferSdp
                val hasCallerRelayCached = _state.value.activeCall?.callerCandidates?.any { it.contains("typ relay") } == true ||
                    processedCandidateStrings.any { it.contains("typ relay") }
                if (!currentOffer.isNullOrBlank()) {
                    cachedIncomingOfferSdp = currentOffer
                    if (_state.value.callStatus == CallStatus.ANSWERED && !hasProcessedOffer) {
                        withContext(Dispatchers.Main) { processOfferSdpIfAvailable() }
                    } else if (_state.value.callStatus == CallStatus.RINGING && !hasProcessedOffer) {
                        withContext(Dispatchers.Main) { preNegotiateAnswerDuringRinging(callId) }
                    }
                    if (hasCallerRelayCached && (hasProcessedOffer || _state.value.callStatus == CallStatus.RINGING)) {
                        Log.i("WebRtcEngine", "⚡ Callee has BOTH offerSdp and Caller TURN relay candidates cached for $callId (attempt $attempt)")
                        break
                    }
                }
                try {
                    val (snapCall, snap) = fetchCallDocRaceServerAndRest(
                        callId = callId,
                        timeoutMs = 3200L
                    ) { dto ->
                        val hasRelay = dto.callerCandidates.any { it.contains("typ relay") }
                        val hasUnseen = dto.callerCandidates.any { it !in processedCandidateStrings }
                        (!dto.offerSdp.isNullOrBlank() && (currentOffer.isNullOrBlank() || hasRelay || hasUnseen)) ||
                            dto.status == CallStatus.ENDED ||
                            dto.status == CallStatus.DECLINED ||
                            dto.status == CallStatus.MISSED
                    }
                    val offer = snap?.getString("offerSdp") ?: snapCall?.offerSdp
                    snapCall?.callerCandidates?.forEach { addCandidateDirect(it) }
                    if (!offer.isNullOrBlank()) {
                        cachedIncomingOfferSdp = offer
                        withContext(Dispatchers.Main) {
                            val cur = _state.value.activeCall
                            if (cur?.callId == callId && !isCallTerminated(callId)) {
                                val mergedCands = ((cur.callerCandidates) + (snapCall?.callerCandidates ?: emptyList())).distinct()
                                _state.value = _state.value.copy(
                                    activeCall = cur.copy(offerSdp = offer, callerCandidates = mergedCands)
                                )
                                if (_state.value.callStatus == CallStatus.ANSWERED && !hasProcessedOffer) {
                                    processOfferSdpIfAvailable()
                                } else if (_state.value.callStatus == CallStatus.RINGING && !hasProcessedOffer) {
                                    preNegotiateAnswerDuringRinging(callId)
                                }
                            }
                        }
                        val nowHasCallerRelay = snapCall?.callerCandidates?.any { it.contains("typ relay") } == true
                        if (nowHasCallerRelay) {
                            Log.i("WebRtcEngine", "⚡ Callee acquired offerSdp + Caller TURN relay candidates during ringing (attempt $attempt)")
                            break
                        }
                    }
                    if (snapCall?.status == CallStatus.ENDED || snapCall?.status == CallStatus.DECLINED || snapCall?.status == CallStatus.MISSED) {
                        break
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.d("WebRtcEngine", "Callee offer/candidate fetch attempt $attempt: ${e.message}")
                }
                delay(180)
            }
        }
    }

    /**
     * Immediately patches `status = RINGING` via direct HTTPS REST + Firestore gRPC and dispatches
     * a high-priority `call_ringing` FCM push ack to the Caller so the Caller transitions to
     * "Ringing..." in <300ms regardless of whether the call was received via FCM or Firestore listener.
     */
    private val ringingAckedCallIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private fun cachePeerTokensIfLive(
        phoneNumber: String,
        fcmToken: String,
        webToken: String,
        overwriteExisting: Boolean
    ) {
        if (phoneNumber.isBlank()) return
        val liveFcm = fcmToken.trim().takeIf { it.isNotBlank() && !pushSender.isTokenFlaggedDead(it) } ?: ""
        val liveWeb = webToken.trim()
        if (liveFcm.isBlank() && liveWeb.isBlank()) return
        val variations = com.example.util.ContactsHelper.generateNumberVariations(phoneNumber)
        if (!overwriteExisting) {
            val existing = variations.firstNotNullOfOrNull { pushTokenCache[it] }
            if (existing != null && existing.first.isNotBlank() && !pushSender.isTokenFlaggedDead(existing.first)) {
                return
            }
        }
        val pair = Pair(liveFcm, liveWeb)
        variations.forEach { if (it.isNotBlank()) pushTokenCache[it] = pair }
    }

    fun acknowledgeIncomingCallRingingImmediately(
        callId: String,
        callerNumber: String,
        callerName: String? = null,
        callerFcmToken: String? = null,
        callerWebToken: String? = null
    ) {
        if (callId.isBlank() || isCallTerminated(callId) || isCallAnsweredOrFinished(callId)) return
        if (ringingAckedCallIds.size > 100) ringingAckedCallIds.clear()
        if (!ringingAckedCallIds.add(callId)) return
        val myTune = com.example.services.CallMessagingService.resolveMyTune(context)
        val restRingStrings = mutableMapOf("status" to CallStatus.RINGING.name)
        val restRingLongs = mutableMapOf<String, Long>()
        val ringUpdates = mutableMapOf<String, Any>("status" to CallStatus.RINGING.name)
        if (callerNumber.isNotBlank()) {
            ringUpdates["callerNumber"] = callerNumber
            restRingStrings["callerNumber"] = callerNumber
        }
        if (!callerName.isNullOrBlank() && !com.example.data.model.CallIdentitySanitizer.isPlaceholderName(callerName)) {
            ringUpdates["callerName"] = callerName
            restRingStrings["callerName"] = callerName
        }
        if (myTune.isConfigured) {
            ringUpdates["callerTuneTitle"] = myTune.title
            restRingStrings["callerTuneTitle"] = myTune.title
            if (myTune.audioUrl.isNotBlank()) {
                ringUpdates["callerTuneUrl"] = myTune.audioUrl
                restRingStrings["callerTuneUrl"] = myTune.audioUrl
            }
            ringUpdates["callerTuneStartMs"] = myTune.startMs
            ringUpdates["callerTuneEndMs"] = myTune.endMs
            restRingLongs["callerTuneStartMs"] = myTune.startMs
            restRingLongs["callerTuneEndMs"] = myTune.endMs
        }
        patchCallDocViaRest(callId, stringFields = restRingStrings, longFields = restRingLongs)
        try {
            firestore.collection("calls").document(callId).update(ringUpdates)
        } catch (_: Exception) {}

        if (callerNumber.isNotBlank()) {
            val (resolvedFcm, resolvedWeb) = resolveCallerTokensForCall(callId, callerNumber, _state.value.activeCall)
            val effFcm = callerFcmToken?.takeIf { it.isNotBlank() } ?: resolvedFcm
            val effWeb = callerWebToken?.takeIf { it.isNotBlank() } ?: resolvedWeb
            sendRingingAckPush(
                callerNumber = callerNumber,
                callId = callId,
                callerFcmToken = effFcm,
                callerWebToken = effWeb,
                callerTuneTitle = if (myTune.isConfigured) myTune.title else null,
                callerTuneUrl = if (myTune.isConfigured && myTune.audioUrl.isNotBlank()) myTune.audioUrl else null,
                callerTuneStartMs = if (myTune.isConfigured) myTune.startMs else 0L
            )
        }
    }

    fun attachToCall(
        callId: String, 
        autoAnswer: Boolean = false,
        callerName: String? = null,
        callerNumber: String? = null,
        callTypeStr: String? = null
    ) {
        if (autoAnswer) {
            answerIncomingCall(callId, callerName, callerNumber, callTypeStr)
            return
        }

        recordSeenCall(callId)
        cacheIncomingCallMeta(callId, callerNumber, callerName, callTypeStr)

        resetIdleJob?.cancel()
        resetIdleJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        if (_state.value.activeCall?.callId != callId) {
            hasProcessedOffer = false
            hasProcessedAnswer = false
            if (prebuiltCallId != callId) {
                prebuiltAnswerSdp = null
            }
            preWarmDone = false
        }
        val resolvedCallerNum = resolveCallerNumberForCall(callId, callerNumber)
        val resolvedCallerNm = resolveCallerNameForCall(callId, callerName, resolvedCallerNum)
        val resolvedTypeStr = resolveCallTypeForCall(callId, callTypeStr)
        com.example.util.logging.LksLogger.recordCallStart(
            callId = callId,
            role = "CALLEE",
            peer = resolvedCallerNum.ifBlank { callerNumber ?: "" },
            callType = resolvedTypeStr
        )
        com.example.util.logging.LksLogger.mutateCallDiagnostic(callId) {
            if (it.ringingAtMs == 0L) it.ringingAtMs = System.currentTimeMillis()
        }
        val firebaseMgr = com.example.data.repository.FirebaseManager.getInstance(context)
        if (firebaseMgr.isDndEnabled() || (resolvedCallerNum.isNotBlank() && firebaseMgr.isNumberBlocked(resolvedCallerNum))) {
            Log.d("WebRtcEngine", "attachToCall auto-declined by DND or Blocklist: $callId from $resolvedCallerNum")
            try {
                firestore.collection("calls").document(callId).update("status", CallStatus.DECLINED.name)
            } catch (_: Exception) {}
            return
        }

        if (isCallTerminated(callId)) {
            Log.d("WebRtcEngine", "attachToCall aborted: call $callId was already terminated locally")
            return
        }

        if (wasCallAnsweredLocally(callId) || (_state.value.activeCall?.callId == callId && _state.value.callStatus == CallStatus.ANSWERED)) {
            Log.d("WebRtcEngine", "attachToCall skipped: call $callId is already ANSWERED locally")
            return
        }

        fetchIceServersAsync {}
        
        val isNotCurrentlyInCall = _state.value.activeCall == null || 
            _state.value.callStatus == CallStatus.IDLE || 
            _state.value.callStatus == CallStatus.ENDED || 
            _state.value.callStatus == CallStatus.DECLINED || 
            _state.value.callStatus == CallStatus.MISSED

        val isSameCall = _state.value.activeCall?.callId == callId

        if (!isNotCurrentlyInCall && !isSameCall) {
            Log.w("WebRtcEngine", "attachToCall rejected: already in call ${_state.value.activeCall?.callId} (status=${_state.value.callStatus}), cannot attach to new call $callId")
            return
        }

        val existingOfferSdp = if (isSameCall) {
            _state.value.activeCall?.offerSdp ?: cachedIncomingOfferSdp
        } else cachedIncomingOfferSdp

        // Optimistically show the call screen if we have the data
        if ((resolvedCallerNm.isNotBlank() || resolvedCallerNum.isNotBlank()) && isNotCurrentlyInCall) {
            callEpoch.incrementAndGet()
            val type = try { CallType.valueOf(resolvedTypeStr) } catch(e: Exception) { CallType.AUDIO }
            if (type == CallType.VIDEO) {
                isDirectVideoCall = true
            }
            val (fcm, web) = resolveCallerTokensForCall(callId, resolvedCallerNum, null)
            val ringingCall = CallDto(
                callId = callId,
                callerName = resolvedCallerNm.ifBlank { resolvedCallerNum },
                callerNumber = resolvedCallerNum,
                calleeNumber = getEffectivePhoneNumber(),
                callType = type,
                status = CallStatus.RINGING,
                offerSdp = existingOfferSdp,
                callerFcmToken = fcm,
                callerWebToken = web
            )
            _state.value = WebRtcState(
                activeCall = ringingCall,
                callStatus = CallStatus.RINGING,
                callType = type,
                isCaller = false,
                connectionStatusText = "Incoming Call"
            )
            acknowledgeIncomingCallRingingImmediately(
                callId = callId,
                callerNumber = resolvedCallerNum,
                callerName = resolvedCallerNm,
                callerFcmToken = fcm,
                callerWebToken = web
            )
            headsetButtonManager.startListening()
            listenToActiveCall(callId, isCaller = false)
            listenForIceCandidates(callId, isCaller = false)
            preWarmForIncomingCall(ringingCall)
        }

        startRingingOfferAndRelayPrefetch(callId)

        firestore.collection("calls").document(callId).get().addOnSuccessListener { doc ->
            if (isCallTerminated(callId)) {
                Log.d("WebRtcEngine", "attachToCall doc callback: call $callId was terminated locally. Aborting.")
                return@addOnSuccessListener
            }
            if (_state.value.activeCall?.callId == callId && (_state.value.callStatus == CallStatus.ENDED || _state.value.callStatus == CallStatus.DECLINED)) {
                Log.d("WebRtcEngine", "attachToCall doc callback: call $callId was already ended/declined locally. Aborting.")
                return@addOnSuccessListener
            }
            val rawCall = runCatching { doc.toObject(CallDto::class.java) }.getOrNull()
            val rawWithId = rawCall?.let { if (it.callId.isBlank()) it.copy(callId = doc.id.ifBlank { callId }) else it }
            if (rawWithId != null) {
                val call = com.example.data.model.CallIdentitySanitizer.mergeCallPreservingIdentity(
                    incoming = rawWithId,
                    existing = _state.value.activeCall?.takeIf { it.callId == callId }
                )
                call.callerCandidates.forEach { addCandidateDirect(it) }
                if (call.callType == CallType.VIDEO) {
                    isDirectVideoCall = true
                }
                if (call.status == CallStatus.ENDED || call.status == CallStatus.DECLINED || call.status == CallStatus.MISSED) {
                    Log.d("WebRtcEngine", "attachToCall: call $callId already finished with status ${call.status}")
                    markCallTerminated(callId)
                    endCallInternalLocal(call.status)
                    return@addOnSuccessListener
                }

                // Preserve non-null offerSdp: NEVER overwrite with null!
                val currentOffer = _state.value.activeCall?.offerSdp ?: cachedIncomingOfferSdp
                val mergedOffer = call.offerSdp ?: currentOffer
                if (!mergedOffer.isNullOrBlank()) {
                    cachedIncomingOfferSdp = mergedOffer
                }

                val isNewCallOrIdle = _state.value.activeCall?.callId != callId ||
                    _state.value.callStatus == CallStatus.IDLE ||
                    _state.value.callStatus == CallStatus.ENDED ||
                    _state.value.callStatus == CallStatus.DECLINED ||
                    _state.value.callStatus == CallStatus.MISSED

                if (_state.value.callStatus == CallStatus.ANSWERED && _state.value.activeCall?.callId == callId) {
                    val upgradedCall = call.copy(status = CallStatus.ANSWERED, offerSdp = mergedOffer)
                    _state.value = _state.value.copy(activeCall = upgradedCall)
                    com.example.data.repository.FirebaseManager.getInstance(context).recordCallStarted(
                        callId = callId,
                        direction = com.example.data.model.CallDirection.INCOMING,
                        otherPartyNumber = upgradedCall.callerNumber,
                        otherPartyName = upgradedCall.callerName,
                        callType = upgradedCall.callType
                    )
                    listenToActiveCall(callId, isCaller = false)
                    listenForIceCandidates(callId, isCaller = false)
                    if (mergedOffer != null && !hasProcessedOffer) {
                        processOfferSdpIfAvailable()
                    }
                } else if (isNewCallOrIdle || _state.value.callStatus == CallStatus.RINGING) {
                    resetIdleJob?.cancel()
                    resetIdleJob = null

                    val resolvedStatus = if (call.status == CallStatus.CALLING) CallStatus.RINGING else call.status
                                         
                    if (resolvedStatus == CallStatus.RINGING && call.status != CallStatus.RINGING && !isCallTerminated(callId)) {
                        acknowledgeIncomingCallRingingImmediately(
                            callId = callId,
                            callerNumber = call.callerNumber,
                            callerName = call.callerName,
                            callerFcmToken = call.callerFcmToken,
                            callerWebToken = call.callerWebToken
                        )
                    }

                    val updatedRingingCall = call.copy(status = resolvedStatus, offerSdp = mergedOffer)
                    _state.value = _state.value.copy(
                        activeCall = updatedRingingCall,
                        callType = call.callType,
                        callStatus = resolvedStatus,
                        isCaller = false,
                        connectionStatusText = "Incoming Call"
                    )
                    headsetButtonManager.startListening()
                    listenToActiveCall(callId, isCaller = false)
                    listenForIceCandidates(callId, isCaller = false)
                    if (resolvedStatus == CallStatus.RINGING) {
                        preWarmForIncomingCall(updatedRingingCall)
                    }
                }
            }
        }
    }

    fun answerCall() {
        val rawCall = _state.value.activeCall ?: return
        recordSeenCall(rawCall.callId)
        markCallAnsweredLocally(rawCall.callId)
        val resolvedCallerNum = resolveCallerNumberForCall(rawCall.callId, rawCall.callerNumber)
        val resolvedCallerNm = resolveCallerNameForCall(rawCall.callId, rawCall.callerName, resolvedCallerNum)
        val (targetFcm, targetWeb) = resolveCallerTokensForCall(rawCall.callId, resolvedCallerNum, rawCall)
        val call = rawCall.copy(
            callerNumber = resolvedCallerNum.ifBlank { rawCall.callerNumber },
            callerName = resolvedCallerNm.ifBlank { rawCall.callerName },
            callerFcmToken = rawCall.callerFcmToken.ifBlank { targetFcm },
            callerWebToken = rawCall.callerWebToken.ifBlank { targetWeb },
            status = CallStatus.ANSWERED
        )
        if (call.callType == CallType.VIDEO) {
            isDirectVideoCall = true
        }
        com.example.util.logging.LksLogger.breadcrumb("CALL", "Answering call ${call.callId} from ${call.callerNumber}")
        com.example.util.logging.LksLogger.mutateCallDiagnostic(call.callId) {
            if (it.answeredAtMs == 0L) it.answeredAtMs = System.currentTimeMillis()
        }
        com.example.util.logging.LksLogger.event(
            "CALL_ENGINE",
            "CALL_ANSWERED_LOCAL",
            mapOf("callId" to call.callId, "caller" to call.callerNumber, "callType" to call.callType.name)
        )

        val isPcConnected = isPeerOrIceConnected()

        _state.value = _state.value.copy(
            activeCall = call,
            callStatus = CallStatus.ANSWERED,
            isCaller = false,
            connectionStatusText = if (isPcConnected) "Connected" else "Connecting audio..."
        )
        if (isPcConnected && (timerJob == null || _state.value.callStartedAtMillis == 0L)) {
            startCallTimer()
        }

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.cancel(1001)
        com.example.util.LksIncomingRingtonePlayer.stop(call.callId)
        com.example.util.CallSoundEffectsManager.stopRingbackTone()

        // Dispatch answer SDP signaling (P2P DataChannel, REST PATCH, Firestore, FCM push) BEFORE
        // Telecom/AudioManager binder calls so AudioFlinger stalls (2.1-2.85s observed on POCO F1 &
        // Samsung One UI right after stopping ringtone) never delay the caller receiving answerSdp.
        // ⚡ INSTANT PATH: Pre-warm completed during ringing — just write the answer SDP to Firestore.
        // This is a single Firestore write (~100ms) vs. the normal 5-8s SDP negotiation chain.
        val cachedAnswer = (if (prebuiltCallId == call.callId) prebuiltAnswerSdp else null)
            ?: peerConnection?.localDescription?.takeIf { it.type == SessionDescription.Type.ANSWER }?.description
        if (cachedAnswer != null && peerConnection != null) {
            Log.i("WebRtcEngine", "⚡ INSTANT ANSWER: using pre-warmed SDP for ${call.callId}")
            // Snapshot & keep preWarmedCallId bound to call.callId so this active PeerConnection is never replaced!
            prebuiltAnswerSdp = null
            prebuiltCallId = null
            preWarmDone = false
            preWarmedCallId = call.callId
            ensureMediaTracksAttachedForAnswer(peerConnection!!, call.callType)
            if (call.callType == CallType.VIDEO) {
                adaptVideoQuality(_state.value.networkQualityBars)
            }
            sendPeerAnsweredSignal(call.callId, cachedAnswer)

            val nowAnsweredAt = System.currentTimeMillis()
            com.example.util.logging.LksLogger.mutateCallDiagnostic(call.callId) {
                if (it.localAnswerSetAtMs == 0L) it.localAnswerSetAtMs = nowAnsweredAt
            }
            val candidatesList = localGatheredCandidates.toList()
            // Write status + answerSdp + calleeCandidates atomically in one Firestore document set + direct HTTPS REST patch
            val prebuiltMap = mutableMapOf<String, Any>(
                "status" to CallStatus.ANSWERED.name,
                "answeredAt" to nowAnsweredAt,
                "answerSdp" to cachedAnswer
            )
            if (candidatesList.isNotEmpty()) {
                prebuiltMap["calleeCandidates"] = com.google.firebase.firestore.FieldValue.arrayUnion(*candidatesList.toTypedArray())
            }
            patchCallDocViaRest(
                callId = call.callId,
                stringFields = mapOf("status" to CallStatus.ANSWERED.name, "answerSdp" to cachedAnswer),
                longFields = mapOf("answeredAt" to nowAnsweredAt),
                listFields = if (candidatesList.isNotEmpty()) mapOf("calleeCandidates" to candidatesList) else emptyMap()
            )
            firestore.collection("calls").document(call.callId).set(
                prebuiltMap,
                com.google.firebase.firestore.SetOptions.merge()
            ).addOnFailureListener { e ->
                Log.w("WebRtcEngine", "Failed to set status and answerSdp, retrying: ${e.message}")
                scope.launch {
                    delay(300)
                    try {
                        firestore.collection("calls").document(call.callId).set(
                            prebuiltMap,
                            com.google.firebase.firestore.SetOptions.merge()
                        )
                    } catch (_: Exception) {}
                }
            }

            // ⚡ In-Band Push Answer: Forward complete pre-warmed answerSdp directly to Caller via high-priority push!
            if (call.callerNumber.isNotBlank()) {
                val myPhoneNum = getEffectivePhoneNumber()
                val sortedCands = candidatesList.sortedBy { cand ->
                    when {
                        cand.contains("typ relay") -> 0
                        cand.contains("typ srflx") -> 1
                        else -> 2
                    }
                }
                var hasSentAnsweredPushWithRelay = sortedCands.any { it.contains("typ relay") }
                val initialCands = sortedCands.take(12).joinToString(";;;").ifBlank { null }
                triggerPushNotification(
                    calleeNumber = call.callerNumber,
                    callerName = myPhoneNum,
                    callerNumber = myPhoneNum,
                    callType = call.callType.name,
                    callId = call.callId,
                    type = "call_answered",
                    explicitFcmToken = targetFcm,
                    explicitWebToken = targetWeb,
                    answerSdp = cachedAnswer,
                    candidates = initialCands
                )
                Log.i("WebRtcEngine", "⚡ Dispatched pre-warmed answerSdp push to caller ${call.callerNumber} (relayIncluded=$hasSentAnsweredPushWithRelay)")

                if (!hasSentAnsweredPushWithRelay) {
                    scope.launch(Dispatchers.IO) {
                        for (waitStep in 1..25) {
                            delay(120)
                            if (isCallTerminated(call.callId) || _state.value.activeCall?.callId != call.callId || isPeerOrIceConnected()) break
                            val currentSnap = localGatheredCandidates.toList()
                            if (currentSnap.any { it.contains("typ relay") } && !hasSentAnsweredPushWithRelay) {
                                hasSentAnsweredPushWithRelay = true
                                val prioritized = currentSnap.sortedBy { cand ->
                                    when {
                                        cand.contains("typ relay") -> 0
                                        cand.contains("typ srflx") -> 1
                                        else -> 2
                                    }
                                }.take(12).joinToString(";;;")
                                patchCallDocViaRest(
                                    callId = call.callId,
                                    stringFields = mapOf("status" to CallStatus.ANSWERED.name, "answerSdp" to cachedAnswer),
                                    listFields = mapOf("calleeCandidates" to currentSnap)
                                )
                                triggerPushNotification(
                                    calleeNumber = call.callerNumber,
                                    callerName = myPhoneNum,
                                    callerNumber = myPhoneNum,
                                    callType = call.callType.name,
                                    callId = call.callId,
                                    type = "call_answered",
                                    explicitFcmToken = targetFcm,
                                    explicitWebToken = targetWeb,
                                    answerSdp = cachedAnswer,
                                    candidates = prioritized
                                )
                                Log.i("WebRtcEngine", "⚡ Dispatched follow-up pre-warmed call_answered push with newly gathered TURN relay candidates")
                                break
                            }
                        }
                    }
                }
            }
        } else if (preNegotiatingCallId == call.callId && peerConnection != null) {
            // Pre-negotiation started during ringing is currently in flight (~10-20ms away from finishing setLocalDescription).
            // Do NOT reset hasProcessedOffer or call setRemoteDescription a second time; preNegotiateAnswerDuringRinging's
            // onSetSuccess sees callStatus == ANSWERED and will immediately re-enter answerCall() with cachedAnswer!
            Log.i("WebRtcEngine", "⚡ Answer tapped while preNegotiateAnswerDuringRinging is in flight for ${call.callId} — awaiting completion (<15ms)")
            ensureMediaTracksAttachedForAnswer(peerConnection!!, call.callType)
        } else {
            // 🔁 Fast In-Memory SDP Negotiation Path (reuses pre-warmed PeerConnection + pre-pooled TURN ports)
            prebuiltAnswerSdp = null
            prebuiltCallId = null
            preWarmDone = false
            hasProcessedOffer = false
            callSession.lastProcessedOfferSdp = null
            callSession.lastProcessedOfferIceUfrag = null

            val nowAnsweredAt = System.currentTimeMillis()
            val offerToProcess = call.offerSdp ?: cachedIncomingOfferSdp ?: _state.value.activeCall?.offerSdp
            val needFreshTurnForNewPc = peerConnection == null &&
                !IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 60L)

            fun finishDirectAnswer() {
                if (isCallTerminated(call.callId) || _state.value.activeCall?.callId != call.callId) return
                reuseOrCreatePeerConnectionForAnswer(callId = call.callId, callType = call.callType)

                val latestOffer = offerToProcess ?: cachedIncomingOfferSdp ?: _state.value.activeCall?.offerSdp
                if (!latestOffer.isNullOrBlank()) {
                    // When offerSdp is already in RAM (normal ringing call), setRemoteDescription + createAnswer + setLocalDescription
                    // takes only ~35ms on the pre-warmed PeerConnection. Do NOT send a dummy empty call_answered push first,
                    // so the Caller receives ONE atomic call_answered push carrying status=ANSWERED + answerSdp + TURN relay candidates!
                    Log.i("WebRtcEngine", "⚡ Fast-path answer: processing in-memory offerSdp immediately (<1ms)")
                    val current = _state.value.activeCall
                    if (current?.callId == call.callId) {
                        _state.value = _state.value.copy(
                            activeCall = current.copy(offerSdp = latestOffer)
                        )
                    }
                    processOfferSdpIfAvailable()
                } else {
                    // Only send empty 0ms fast-ack when offerSdp has not arrived in RAM yet
                    patchCallDocViaRest(
                        callId = call.callId,
                        stringFields = mapOf("status" to CallStatus.ANSWERED.name),
                        longFields = mapOf("answeredAt" to nowAnsweredAt)
                    )
                    if (call.callerNumber.isNotBlank()) {
                        val myPhoneNum = getEffectivePhoneNumber()
                        triggerPushNotification(
                            calleeNumber = call.callerNumber,
                            callerName = myPhoneNum,
                            callerNumber = myPhoneNum,
                            callType = call.callType.name,
                            callId = call.callId,
                            type = "call_answered",
                            explicitFcmToken = targetFcm,
                            explicitWebToken = targetWeb
                        )
                        Log.i("WebRtcEngine", "⚡ Dispatched 0ms fast-ack call_answered push to caller ${call.callerNumber} while awaiting offer SDP")
                    }
                    Log.w("WebRtcEngine", "offerSdp not yet in memory at answer time — polling offer while caller already notified")
                    try {
                        firestore.collection("calls").document(call.callId)
                            .set(mapOf("status" to CallStatus.ANSWERED.name, "answeredAt" to nowAnsweredAt), com.google.firebase.firestore.SetOptions.merge())
                    } catch (_: Exception) {}
                }
            }

            if (needFreshTurnForNewPc) {
                scope.launch(Dispatchers.IO) {
                    try {
                        withTimeoutOrNull(1200L) { getFreshIceServers() }
                    } catch (_: Exception) {}
                    withContext(Dispatchers.Main) {
                        finishDirectAnswer()
                    }
                }
            } else {
                fetchIceServersAsync {}
                finishDirectAnswer()
            }
        }

        // Bring up foreground call service, Telecom active state, unmute ADM, and configure AudioManager
        // AFTER signaling has already been dispatched so the caller hears audio ASAP.
        com.example.services.ActiveCallService.start(context, call.callId, call.callType.name)
        headsetButtonManager.startListening()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                com.example.services.LksConnectionService.setCallActive()
            } catch (_: Exception) {}
        }
        try { audioDeviceModule?.setSpeakerMute(false) } catch (_: Exception) {}
        try { audioDeviceModule?.setMicrophoneMute(_state.value.isMuted) } catch (_: Exception) {}
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (!isCallTerminated(call.callId) &&
                _state.value.activeCall?.callId == call.callId &&
                _state.value.callStatus == CallStatus.ANSWERED
            ) {
                configureAudio(call.callType)
            }
        }

        // CRITICAL FOR CROSS-NETWORK CALLS: Always run background server/REST race until ICE connects
        // (even on the pre-warmed cachedAnswer path!) so the Callee pulls any Caller TURN relay candidates!
        postAnswerSyncJob?.cancel()
        postAnswerSyncJob = scope.launch(Dispatchers.IO) {
            for (attempt in 1..80) {
                if (isCallTerminated(call.callId) || _state.value.callStatus == CallStatus.ENDED || _state.value.callStatus == CallStatus.DECLINED) break
                if (hasProcessedOffer && isPeerOrIceConnected()) break
                val currentMemOffer = _state.value.activeCall?.offerSdp ?: cachedIncomingOfferSdp
                if (!currentMemOffer.isNullOrBlank() && !hasProcessedOffer && preNegotiatingCallId != call.callId) {
                    cachedIncomingOfferSdp = currentMemOffer
                    withContext(Dispatchers.Main) {
                        if (!isCallTerminated(call.callId) && !hasProcessedOffer && preNegotiatingCallId != call.callId) {
                            processOfferSdpIfAvailable()
                        }
                    }
                }
                try {
                    val (snapCall, snap) = fetchCallDocRaceServerAndRest(
                        callId = call.callId,
                        timeoutMs = 3200L
                    ) { dto ->
                        val hasRelayInDoc = dto.callerCandidates.any { it.contains("typ relay") }
                        val hasUnseenInDoc = dto.callerCandidates.any { it !in processedCandidateStrings }
                        (!dto.offerSdp.isNullOrBlank() && (!hasProcessedOffer || hasRelayInDoc || hasUnseenInDoc)) ||
                            dto.status == CallStatus.ENDED ||
                            dto.status == CallStatus.DECLINED ||
                            dto.status == CallStatus.MISSED
                    }
                    val offer = snap?.getString("offerSdp") ?: snapCall?.offerSdp
                    snapCall?.callerCandidates?.forEach { addCandidateDirect(it) }
                    if (!offer.isNullOrBlank()) {
                        cachedIncomingOfferSdp = offer
                        withContext(Dispatchers.Main) {
                            val current = _state.value.activeCall
                            if (current?.callId == call.callId) {
                                _state.value = _state.value.copy(
                                    activeCall = current.copy(offerSdp = offer)
                                )
                                if (!hasProcessedOffer && preNegotiatingCallId != call.callId) {
                                    processOfferSdpIfAvailable()
                                }
                            }
                        }
                        if (hasProcessedOffer && isPeerOrIceConnected()) {
                            break
                        }
                    }
                    if (snapCall?.status == CallStatus.ENDED || snapCall?.status == CallStatus.DECLINED || snapCall?.status == CallStatus.MISSED) {
                        break
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Exception) {}
                delay(if (attempt <= 10) 100L else 200L)
            }
        }

        // Unmute local & remote audio tracks now that user tapped answer (plus 120ms & 400ms post-answer verification)
        scheduleZeroDelayPostAnswerAudioVerification(call.callId)

        // If video call, start camera capture if it was deferred during pre-warm
        if (call.callType == CallType.VIDEO) {
            startVideoCaptureIfNeeded()
        }

        val bubbleFallback = com.example.services.FloatingCallBubbleService.bubbleState.value.takeIf { it.activeCallId == call.callId }
        val logCallerNum = com.example.data.model.CallIdentitySanitizer.cleanNumber(call.callerNumber)
            .ifBlank { com.example.data.model.CallIdentitySanitizer.cleanNumber(bubbleFallback?.activeCallerNumber) }
        val logCallerNm = com.example.data.model.CallIdentitySanitizer.cleanName(call.callerName)
            .ifBlank { com.example.data.model.CallIdentitySanitizer.cleanName(bubbleFallback?.activeCallerName) }

        // Phase 3: Reliable call logs — record call start immediately on answer
        com.example.data.repository.FirebaseManager.getInstance(context).recordCallStarted(
            callId = call.callId,
            direction = com.example.data.model.CallDirection.INCOMING,
            otherPartyNumber = logCallerNum,
            otherPartyName = logCallerNm,
            callType = call.callType
        )

        listenForIceCandidates(call.callId, isCaller = false)
        if (isPcConnected && (timerJob == null || _state.value.callStartedAtMillis == 0L)) {
            startCallTimer()
        }
        registerNetworkHandoffCallback()
    }


    private fun processOfferSdpIfAvailable() {
        val call = _state.value.activeCall ?: return
        val offerSdp = call.offerSdp ?: cachedIncomingOfferSdp ?: return
        val pc = peerConnection ?: return
        val offerHasVideo = IceTurnConfigManager.hasVideoMediaSection(offerSdp)
        // If we are upgrading to video (CallType.VIDEO or VideoUpgradePhase.ACCEPTED), ignore stale 1-m-line audio-only offerSdp from initial call setup!
        if ((_state.value.callType == CallType.VIDEO || _state.value.videoUpgradePhase == VideoUpgradePhase.ACCEPTED) &&
            !offerHasVideo && callSession.lastProcessedOfferSdp != null
        ) {
            Log.d("WebRtcEngine", "🛡️ Waiting for video renegotiation offer containing m=video (skipping stale audio-only offerSdp)")
            return
        }
        val isDuplicateOffer = hasProcessedOffer && IceTurnConfigManager.isSameSdpIceSession(
            prevRawSdp = callSession.lastProcessedOfferSdp,
            prevIceUfrag = callSession.lastProcessedOfferIceUfrag,
            prevHasVideo = callSession.lastProcessedOfferHasVideo,
            newRawSdp = offerSdp
        )
        if (isDuplicateOffer) {
            com.example.util.logging.LksLogger.mutateCallDiagnostic(call.callId) { it.duplicateOfferSkippedCount += 1 }
            Log.d("WebRtcEngine", "🛡️ Skipping duplicate offer SDP for ${call.callId} (same ice-ufrag=${callSession.lastProcessedOfferIceUfrag}, hasVideo=$offerHasVideo)")
            return
        }
        val isIceRestart = hasProcessedOffer && IceTurnConfigManager.isIceRestartSdp(
            prevIceUfrag = callSession.lastProcessedOfferIceUfrag,
            newRawSdp = offerSdp
        )
        if (isIceRestart) {
            // Genuine mid-call ICE restart / renegotiation offer with NEW ice-ufrag: clear stale local candidates
            Log.i("WebRtcEngine", "🔄 Genuine remote ICE restart detected for ${call.callId} (new ufrag=${IceTurnConfigManager.extractIceUfrag(offerSdp)})")
            localGatheredCandidates.clear()
        }
        hasProcessedOffer = true
        callSession.lastProcessedOfferSdp = offerSdp
        callSession.lastProcessedOfferIceUfrag = IceTurnConfigManager.extractIceUfrag(offerSdp)
        callSession.lastProcessedOfferHasVideo = offerHasVideo
        com.example.util.logging.LksLogger.mutateCallDiagnostic(call.callId) {
            if (it.offerTransport.isBlank()) it.offerTransport = "SDP_APPLIED"
        }
        Log.i("WebRtcEngine", "⚡ processOfferSdpIfAvailable: setting remote offer description (ufrag=${callSession.lastProcessedOfferIceUfrag}, hasVideo=$offerHasVideo, isIceRestart=$isIceRestart)")
        val needsTurnRefreshForRestart = isIceRestart && (
            !IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 60L) ||
                IceTurnConfigManager.shouldApplyTurnCredentialsOnRestart(
                    appliedTurnUsername = callSession.lastAppliedTurnUsername,
                    currentServers = iceServers,
                    minRemainingSec = 45L
                )
            )
        val applyRemoteOffer = {
        val sessionDescription = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                Log.i("WebRtcEngine", "Remote offer SDP set successfully")
                drainQueuedRemoteIceCandidates()
                unmuteAllAudioTracks()
                
                if (localAudioTrack == null) {
                    createAudioTrack()
                }
                if (pc.senders.none { it.track()?.kind() == "audio" }) {
                    localAudioTrack?.let { aTrack ->
                        try {
                            pc.addTrack(aTrack, listOf("ARDAMS"))
                        } catch (e: Exception) {
                            Log.w("WebRtcEngine", "Failed to add audio track before createAnswer: ${e.message}")
                        }
                    }
                }

                val isVideo = offerHasVideo || _state.value.callType == CallType.VIDEO || call.callType == CallType.VIDEO || isDirectVideoCall || _state.value.videoUpgradePhase == VideoUpgradePhase.ACCEPTED
                if (offerHasVideo && isVideo) {
                    if (_state.value.callType != CallType.VIDEO) {
                        _state.value = _state.value.copy(
                            callType = CallType.VIDEO,
                            videoUpgradePhase = VideoUpgradePhase.NONE,
                            activeCall = _state.value.activeCall?.copy(callType = CallType.VIDEO)
                        )
                    }
                    if (_state.value.localVideoTrack == null) {
                        createVideoTrack(startCaptureNow = true)
                    } else {
                        startVideoCaptureIfNeeded()
                    }
                    _state.value.localVideoTrack?.let { track ->
                        attachLocalVideoTrackToPeerConnection(pc, track)
                        adaptVideoQuality(_state.value.networkQualityBars)
                    }
                }

                val constraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (_state.value.callType == CallType.VIDEO || isVideo) "true" else "false"))
                }
                
                pc.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        if (desc != null) {
                            val tunedSdp = preferOpusAndEnableFec(desc.description)
                            val tunedDesc = SessionDescription(desc.type, tunedSdp)
                            pc.setLocalDescription(object : SimpleSdpObserver() {
                                override fun onSetSuccess() {
                                    Log.i("WebRtcEngine", "⚡ Local answer SDP set successfully, preparing zero-delay in-band push & Firestore sync")
                                    sendPeerAnsweredSignal(call.callId, tunedSdp)
                                    if (offerHasVideo) {
                                        sendControlSignal("VIDEO_RENEG_ANSWER", tunedSdp)
                                    }
                                    com.example.util.logging.LksLogger.mutateCallDiagnostic(call.callId) {
                                        if (it.localAnswerSetAtMs == 0L) it.localAnswerSetAtMs = System.currentTimeMillis()
                                    }
                                    scope.launch(Dispatchers.IO) {
                                        // Wait up to 75ms specifically for pre-pooled STUN srflx / TURN relay candidates
                                        // (do NOT exit at 5ms on a private LAN `typ host` candidate!), then dispatch status=ANSWERED + answerSdp immediately!
                                        var waitedMs = 0L
                                        while (waitedMs < 75L &&
                                            localGatheredCandidates.none { it.contains("typ relay") || it.contains("typ srflx") } &&
                                            !isCallTerminated(call.callId)
                                        ) {
                                            delay(10L)
                                            waitedMs += 10L
                                        }
                                        val effectiveCallerNum = resolveCallerNumberForCall(call.callId, call.callerNumber)
                                        val effectiveCallerNm = resolveCallerNameForCall(call.callId, call.callerName, effectiveCallerNum)
                                        val (targetFcm, targetWeb) = resolveCallerTokensForCall(call.callId, effectiveCallerNum, call)
                                        val nowAnsweredAt = System.currentTimeMillis()

                                        val candidatesList = localGatheredCandidates
                                            .sortedBy { c ->
                                                when {
                                                    c.contains("typ relay") -> 0
                                                    c.contains("typ srflx") -> 1
                                                    else -> 2
                                                }
                                            }
                                            .take(12)
                                            .toList()
                                        val calleeCandidatesStr = candidatesList.joinToString(";;;").ifBlank { null }

                                        val answerMap = mutableMapOf<String, Any>(
                                            "answerSdp" to tunedSdp,
                                            "status" to CallStatus.ANSWERED.name,
                                            "answeredAt" to nowAnsweredAt
                                        )
                                        if (effectiveCallerNum.isNotBlank()) {
                                            answerMap["callerNumber"] = effectiveCallerNum
                                        }
                                        if (effectiveCallerNm.isNotBlank()) {
                                            answerMap["callerName"] = effectiveCallerNm
                                        }
                                        if (isVideo) {
                                            answerMap["callType"] = CallType.VIDEO.name
                                        }
                                        if (candidatesList.isNotEmpty()) {
                                            // CRITICAL: Use FieldValue.arrayUnion so a slow gRPC completion 800ms later
                                            // NEVER overwrites newer TURN relay/srflx candidates written via REST PATCH!
                                            answerMap["calleeCandidates"] = com.google.firebase.firestore.FieldValue.arrayUnion(*candidatesList.toTypedArray())
                                        }

                                        // ⚡ Direct HTTPS REST PATCH bypasses stalled mobile data gRPC sockets (<150ms)
                                        val restStrings = mutableMapOf(
                                            "answerSdp" to tunedSdp,
                                            "status" to CallStatus.ANSWERED.name
                                        ).apply {
                                            if (effectiveCallerNum.isNotBlank()) put("callerNumber", effectiveCallerNum)
                                            if (effectiveCallerNm.isNotBlank()) put("callerName", effectiveCallerNm)
                                            if (isVideo) put("callType", CallType.VIDEO.name)
                                        }
                                        val restLists = if (candidatesList.isNotEmpty()) mapOf("calleeCandidates" to candidatesList) else emptyMap()
                                        patchCallDocViaRest(
                                            callId = call.callId,
                                            stringFields = restStrings,
                                            longFields = mapOf("answeredAt" to nowAnsweredAt),
                                            listFields = restLists
                                        )

                                        try {
                                            firestore.collection("calls").document(call.callId)
                                                .set(answerMap, com.google.firebase.firestore.SetOptions.merge())
                                                .addOnSuccessListener {
                                                    Log.i("WebRtcEngine", "⚡ Callee answerSdp + candidates (${candidatesList.size}) uploaded to Firestore for ${call.callId}")
                                                }
                                                .addOnFailureListener { e ->
                                                    Log.w("WebRtcEngine", "Failed to update answerSdp, retrying: ${e.message}")
                                                    scope.launch {
                                                        delay(200)
                                                        try {
                                                            firestore.collection("calls").document(call.callId)
                                                                .set(answerMap, com.google.firebase.firestore.SetOptions.merge())
                                                        } catch (_: Exception) {}
                                                    }
                                                }
                                        } catch (_: Exception) {}

                                        // Use a dedicated local set for post-answer follow-up pushes so scheduleCoalescedCandidateSync
                                        // never steals newly gathered TURN relay candidates from this watcher!
                                        val postAnswerSentSet = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                                        val globalSentSet = getSentPushCandidatesSet(call.callId)
                                        candidatesList.filter { it.contains("typ relay") || it.contains("typ srflx") }.forEach {
                                            postAnswerSentSet.add(it)
                                            globalSentSet.add(it)
                                        }
                                        var hasSentAnsweredPushWithRelay = candidatesList.any { it.contains("typ relay") }

                                        // ⚡ In-Band Push Answer: Forward complete answerSdp AND initial candidates directly to Caller via high-priority push
                                        if (effectiveCallerNum.isNotBlank()) {
                                            val myPhoneNum = getEffectivePhoneNumber()
                                            triggerPushNotification(
                                                calleeNumber = effectiveCallerNum,
                                                callerName = myPhoneNum,
                                                callerNumber = myPhoneNum,
                                                callType = call.callType.name,
                                                callId = call.callId,
                                                type = "call_answered",
                                                explicitFcmToken = targetFcm,
                                                explicitWebToken = targetWeb,
                                                answerSdp = tunedSdp,
                                                candidates = calleeCandidatesStr
                                            )
                                            Log.i("WebRtcEngine", "⚡ Dispatched in-band answerSdp push to caller $effectiveCallerNum for ${call.callId} (hasRelay=$hasSentAnsweredPushWithRelay)")
                                        } else {
                                            Log.w("WebRtcEngine", "⚠️ Could not resolve callerNumber at answer time for ${call.callId}; relying on Firestore + REST patch")
                                        }
                                        // ⚡ Post-answer TURN relay + srflx guarantee:
                                        // If initial answer push at t=140ms did not yet have TURN relay candidates, as soon as the first
                                        // TURN relay candidates arrive (~250-600ms), send an atomic `call_answered` push carrying BOTH
                                        // `answerSdp` and the prioritized TURN relay/srflx candidates!
                                        scope.launch(Dispatchers.IO) {
                                            val watchEnd = System.currentTimeMillis() + 8000L // watch for up to 8s
                                            while (System.currentTimeMillis() < watchEnd && !isCallTerminated(call.callId) && !isPeerOrIceConnected()) {
                                                delay(80)
                                                val hasRelayNow = localGatheredCandidates.any { it.contains("typ relay") }
                                                val newImportantCands = localGatheredCandidates.filter {
                                                    (it.contains("typ relay") || it.contains("typ srflx")) && postAnswerSentSet.add(it)
                                                }
                                                newImportantCands.forEach { globalSentSet.add(it) }
                                                val shouldSendFollowUpAnsweredWithRelay = !hasSentAnsweredPushWithRelay && hasRelayNow
                                                if (shouldSendFollowUpAnsweredWithRelay || newImportantCands.isNotEmpty()) {
                                                    val callerNumNow = resolveCallerNumberForCall(call.callId, _state.value.activeCall?.callerNumber ?: call.callerNumber)
                                                    val prioritizedAll = localGatheredCandidates
                                                        .sortedBy { c ->
                                                            when {
                                                                c.contains("typ relay") -> 0
                                                                c.contains("typ srflx") -> 1
                                                                else -> 2
                                                            }
                                                        }
                                                        .take(15)
                                                    patchCallDocViaRest(
                                                        callId = call.callId,
                                                        stringFields = if (shouldSendFollowUpAnsweredWithRelay) mapOf(
                                                            "answerSdp" to tunedSdp,
                                                            "status" to CallStatus.ANSWERED.name
                                                        ) else emptyMap(),
                                                        listFields = mapOf("calleeCandidates" to prioritizedAll)
                                                    )
                                                    if (callerNumNow.isNotBlank()) {
                                                        val (tFcm, tWeb) = resolveCallerTokensForCall(call.callId, callerNumNow, _state.value.activeCall ?: call)
                                                        val myPhoneNum = getEffectivePhoneNumber()
                                                        if (shouldSendFollowUpAnsweredWithRelay) {
                                                            hasSentAnsweredPushWithRelay = true
                                                            val relayAndSrflxStr = prioritizedAll
                                                                .filter { it.contains("typ relay") || it.contains("typ srflx") }
                                                                .take(10)
                                                                .joinToString(";;;")
                                                            Log.i("WebRtcEngine", "⚡ Dispatching follow-up call_answered push with answerSdp + TURN relay candidates to $callerNumNow")
                                                            triggerPushNotification(
                                                                calleeNumber = callerNumNow,
                                                                callerName = myPhoneNum,
                                                                callerNumber = myPhoneNum,
                                                                callType = call.callType.name,
                                                                callId = call.callId,
                                                                type = "call_answered",
                                                                explicitFcmToken = tFcm,
                                                                explicitWebToken = tWeb,
                                                                answerSdp = tunedSdp,
                                                                candidates = relayAndSrflxStr
                                                            )
                                                        } else if (newImportantCands.isNotEmpty()) {
                                                            val newCandsStr = newImportantCands.joinToString(";;;")
                                                            Log.i("WebRtcEngine", "⚡ Pushing ${newImportantCands.size} new TURN/SRFLX candidates to caller $callerNumNow via FCM")
                                                            triggerPushNotification(
                                                                calleeNumber = callerNumNow,
                                                                callerName = myPhoneNum,
                                                                callerNumber = myPhoneNum,
                                                                callType = call.callType.name,
                                                                callId = call.callId,
                                                                type = "call_candidates",
                                                                explicitFcmToken = tFcm,
                                                                explicitWebToken = tWeb,
                                                                candidates = newCandsStr
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    drainQueuedRemoteIceCandidates()
                                    unmuteAllAudioTracks()
                                    configureAudioSenderForHdVoice(peerConnection, _state.value.networkQualityBars)
                                }
                                override fun onSetFailure(error: String?) {
                                    Log.e("WebRtcEngine", "Failed to set local answer: $error")
                                }
                            }, tunedDesc)
                        }
                    }
                    override fun onCreateFailure(error: String?) {
                        Log.e("WebRtcEngine", "Failed to create answer: $error")
                    }
                }, constraints)
            }
            override fun onSetFailure(error: String?) {
                Log.e("WebRtcEngine", "Failed to set remote offer SDP: $error")
                hasProcessedOffer = false
                callSession.lastProcessedOfferSdp = null
                callSession.lastProcessedOfferIceUfrag = null
                callSession.lastProcessedOfferHasVideo = false
            }
        }, sessionDescription)
        }
        if (needsTurnRefreshForRestart) {
            scope.launch {
                val targetServers = if (!IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 60L)) {
                    try {
                        withTimeoutOrNull(1800L) { getFreshIceServers() } ?: iceServers
                    } catch (_: Exception) {
                        iceServers
                    }
                } else {
                    iceServers
                }
                try {
                    if (targetServers.isNotEmpty() &&
                        pc.connectionState() != PeerConnection.PeerConnectionState.CLOSED &&
                        IceTurnConfigManager.shouldApplyTurnCredentialsOnRestart(
                            appliedTurnUsername = callSession.lastAppliedTurnUsername,
                            currentServers = targetServers,
                            minRemainingSec = 45L
                        )
                    ) {
                        val applied = pc.setConfiguration(buildRtcConfiguration(targetServers))
                        if (applied) {
                            callSession.lastAppliedTurnUsername = IceTurnConfigManager.getCloudflareTurnUsername(targetServers)
                            Log.i("WebRtcEngine", "🔄 Applied fresh TURN credentials on Callee before ICE restart answer for ${call.callId}")
                        }
                        com.example.util.logging.LksLogger.event(
                            "WEBRTC_ICE",
                            "TURN_APPLIED_BEFORE_RESTART",
                            mapOf("callId" to call.callId, "role" to "CALLEE", "appliedOk" to applied)
                        )
                    }
                } catch (_: Exception) {}
                applyRemoteOffer()
            }
        } else {
            applyRemoteOffer()
        }
    }

    private fun configureAudio(callType: CallType) {
        audioRouteManager.configureAudio(callType)
    }

    private fun listenToActiveCall(callId: String, isCaller: Boolean) {
        if (currentListeningCallId == callId && activeCallListener != null) {
            return
        }
        currentListeningCallId = callId
        activeCallListener?.remove()
        var hasSeenActiveDoc = false
        activeCallListener = firestore.collection("calls").document(callId)
            .addSnapshotListener { snapshot, e ->
                if (e != null) {
                    Log.w("WebRtcEngine", "listenToActiveCall error on $callId: ${e.message}")
                    if (currentListeningCallId == callId) {
                        activeCallListener = null
                        currentListeningCallId = null
                    }
                    return@addSnapshotListener
                }
                if (snapshot == null || !snapshot.exists()) {
                    // Ignore initial cache-miss snapshot when document is not in local Firestore cache yet
                    if (snapshot?.metadata?.isFromCache == true) {
                        Log.d("WebRtcEngine", "listenToActiveCall: cache miss for $callId, awaiting server response...")
                        return@addSnapshotListener
                    }
                    if (hasSeenActiveDoc) {
                        Log.i("WebRtcEngine", "Call doc $callId no longer exists in Firestore -> terminating call immediately")
                        markCallTerminated(callId)
                        endCallInternalLocal(CallStatus.ENDED)
                    }
                    return@addSnapshotListener
                }
                hasSeenActiveDoc = true
                val rawCall = runCatching { snapshot.toObject(CallDto::class.java) }.getOrNull()
                val call = rawCall?.let { if (it.callId.isBlank()) it.copy(callId = snapshot.id.ifBlank { callId }) else it }
                if (call != null) {
                    if (call.callerNumber.isNotBlank() && (call.callerFcmToken.isNotBlank() || call.callerWebToken.isNotBlank())) {
                        cachePeerTokensIfLive(call.callerNumber, call.callerFcmToken, call.callerWebToken, overwriteExisting = false)
                    }
                    if (call.calleeNumber.isNotBlank() && (call.calleeFcmToken.isNotBlank() || call.calleeWebToken.isNotBlank())) {
                        cachePeerTokensIfLive(call.calleeNumber, call.calleeFcmToken, call.calleeWebToken, overwriteExisting = false)
                    }
                    handleCallDocumentUpdate(call, snapshot, isCaller)
                }
            }

        // Active server-side polling watchdog:
        // Rapid 150-200ms polling ONLY while connecting/negotiating.
        // Once ANSWERED and ICE/DTLS is connected, drop to a single low-bandwidth 6s REST safety heartbeat
        // alongside the live snapshot listener & P2P DataChannel so signaling never competes with voice packets!
        activeCallPollingJob?.cancel()
        activeCallPollingJob = scope.launch(Dispatchers.IO) {
            delay(60)
            while (isActive && (_state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING || _state.value.callStatus == CallStatus.ANSWERED)) {
                try {
                    val curStatus = _state.value.callStatus
                    val connectedNow = isPeerOrIceConnected()
                    val useLightweightHeartbeat = (curStatus == CallStatus.ANSWERED && connectedNow)
                    val (serverCall, serverDoc) = if (useLightweightHeartbeat) {
                        val dto = withTimeoutOrNull(2500L) {
                            restClient.fetchCallDocViaRestSuspend(callId)
                        }
                        dto to null
                    } else {
                        fetchCallDocRaceServerAndRest(
                            callId = callId,
                            timeoutMs = 3200L
                        ) { dto ->
                            val isTerminal = dto.status == CallStatus.ENDED ||
                                dto.status == CallStatus.DECLINED ||
                                dto.status == CallStatus.MISSED
                            when {
                                isTerminal -> true
                                isCaller && curStatus != CallStatus.ANSWERED ->
                                    !dto.answerSdp.isNullOrBlank() || dto.status == CallStatus.ANSWERED ||
                                        (!hasProcessedAnswer && !dto.preAnswerSdp.isNullOrBlank()) ||
                                        (curStatus == CallStatus.CALLING && dto.status == CallStatus.RINGING)
                                isCaller && !hasProcessedAnswer ->
                                    (!dto.answerSdp.isNullOrBlank() && dto.answerSdp != callSession.lastProcessedAnswerSdp) ||
                                        (!dto.preAnswerSdp.isNullOrBlank() && dto.preAnswerSdp != lastAppliedPrAnswerSdp) ||
                                        dto.status == CallStatus.ANSWERED
                                !isCaller && !hasProcessedOffer ->
                                    !dto.offerSdp.isNullOrBlank() && dto.offerSdp != callSession.lastProcessedOfferSdp
                                isCaller && !connectedNow ->
                                    dto.calleeCandidates.any { it !in processedCandidateStrings } ||
                                        dto.calleeCandidates.any { it.contains("typ relay") }
                                !isCaller && !connectedNow ->
                                    dto.callerCandidates.any { it !in processedCandidateStrings } ||
                                        dto.callerCandidates.any { it.contains("typ relay") }
                                else -> true
                            }
                        }
                    }
                    if (serverCall != null) {
                        if (serverCall.callerNumber.isNotBlank() && (serverCall.callerFcmToken.isNotBlank() || serverCall.callerWebToken.isNotBlank())) {
                            cachePeerTokensIfLive(serverCall.callerNumber, serverCall.callerFcmToken, serverCall.callerWebToken, overwriteExisting = false)
                        }
                        if (serverCall.calleeNumber.isNotBlank() && (serverCall.calleeFcmToken.isNotBlank() || serverCall.calleeWebToken.isNotBlank())) {
                            cachePeerTokensIfLive(serverCall.calleeNumber, serverCall.calleeFcmToken, serverCall.calleeWebToken, overwriteExisting = false)
                        }
                        val sStatus = serverCall.status
                        withContext(Dispatchers.Main) {
                            handleCallDocumentUpdate(serverCall, serverDoc, isCaller)
                        }
                        if (sStatus == CallStatus.ENDED || sStatus == CallStatus.DECLINED || sStatus == CallStatus.MISSED) {
                            break
                        }
                    }
                    if (activeCallListener == null && _state.value.activeCall?.callId == callId && !isCallTerminated(callId)) {
                        withContext(Dispatchers.Main) {
                            if (activeCallListener == null && _state.value.activeCall?.callId == callId && !isCallTerminated(callId)) {
                                listenToActiveCall(callId, isCaller)
                            }
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    Log.d("WebRtcEngine", "Active call polling error: ${e.message}")
                }
                val pollDelay = when {
                    _state.value.callStatus == CallStatus.ANSWERED && isPeerOrIceConnected() -> 6_000L
                    _state.value.callStatus == CallStatus.ANSWERED -> 250L
                    else -> 200L
                }
                delay(pollDelay)
            }
        }
        if (isCaller) {
            // Hard 90-second watchdog scoped strictly to this callId
            callerRingWatchdogJob?.cancel()
            callerRingWatchdogJob = scope.launch {
                delay(90_000L)
                if (_state.value.activeCall?.callId == callId &&
                    !isCallTerminated(callId) &&
                    (_state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING)) {
                    Log.w("WebRtcEngine", "listenToActiveCall watchdog: caller stuck in ${_state.value.callStatus} for 90s on $callId ── force ending")
                    endCallInternalLocal(CallStatus.MISSED)
                }
            }
        }
    }

    private fun handleCallDocumentUpdate(call: CallDto, snapshot: com.google.firebase.firestore.DocumentSnapshot?, isCaller: Boolean) {
        val effectiveCallId = call.callId.takeIf { it.isNotBlank() } ?: snapshot?.id?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (effectiveCallId.isNotBlank()) {
            activeCallSessionId = effectiveCallId
        }
        val safeCall = if (call.callId.isBlank() && effectiveCallId.isNotBlank()) call.copy(callId = effectiveCallId) else call
        // ⚡ Priority Terminal Status Check: If the ACTIVE call was ended remotely, hang up immediately!
        // Never allow a delayed ENDED/DECLINED/MISSED update from a superseded old callId to kill a brand-new redial.
        if (safeCall.status == CallStatus.ENDED || safeCall.status == CallStatus.DECLINED || safeCall.status == CallStatus.MISSED) {
            val activeIdNow = _state.value.activeCall?.callId
            if (!activeIdNow.isNullOrBlank() && safeCall.callId.isNotBlank() && activeIdNow != safeCall.callId) {
                Log.d("WebRtcEngine", "🛡️ Ignoring stale terminal update (${safeCall.status}) for old call ${safeCall.callId} (active=$activeIdNow)")
                markCallTerminated(safeCall.callId)
                return
            }
            activeCallPollingJob?.cancel()
            activeCallPollingJob = null
            Log.i("WebRtcEngine", "⚡ handleCallDocumentUpdate: call ${safeCall.callId} remote status is ${safeCall.status} (reason=${safeCall.reason}) ── hanging up immediately!")
            markCallTerminated(safeCall.callId)
            if (_state.value.callStatus != CallStatus.ENDED && _state.value.callStatus != CallStatus.DECLINED) {
                endCallInternalLocal(safeCall.status, safeCall.reason)
            }
            return
        }

        val currentCall = _state.value.activeCall
        if (currentCall?.callId == call.callId || currentCall == null) {
            val oldCall = currentCall

            val currentOffer = currentCall?.offerSdp ?: cachedIncomingOfferSdp
            val mergedOffer = call.offerSdp ?: currentOffer
            if (!mergedOffer.isNullOrBlank()) {
                cachedIncomingOfferSdp = mergedOffer
            }

            // Strictly enforce monotonic call state progression:
            // IDLE -> CALLING -> RINGING -> ANSWERED -> ENDED.
            // If the local call is already ANSWERED, NEVER revert activeCall.status to RINGING or CALLING
            val baseCall = com.example.data.model.CallIdentitySanitizer.mergeCallPreservingIdentity(safeCall, currentCall)
            val effectiveCall = if (_state.value.callStatus == CallStatus.ANSWERED && 
                baseCall.status != CallStatus.ENDED && baseCall.status != CallStatus.DECLINED) {
                baseCall.copy(callId = baseCall.callId.ifBlank { effectiveCallId }, status = CallStatus.ANSWERED, offerSdp = mergedOffer)
            } else {
                baseCall.copy(callId = baseCall.callId.ifBlank { effectiveCallId }, offerSdp = mergedOffer)
            }
            val finalEffectiveCall = if (isDirectVideoCall) {
                effectiveCall.copy(callType = CallType.VIDEO)
            } else {
                effectiveCall
            }
            _state.value = _state.value.copy(activeCall = finalEffectiveCall)
            if (!isCaller && _state.value.callStatus == CallStatus.ANSWERED && lastRecordedCalleeCallId != finalEffectiveCall.callId) {
                lastRecordedCalleeCallId = finalEffectiveCall.callId
                com.example.data.repository.FirebaseManager.getInstance(context).recordCallStarted(
                    callId = finalEffectiveCall.callId,
                    direction = com.example.data.model.CallDirection.INCOMING,
                    otherPartyNumber = finalEffectiveCall.callerNumber,
                    otherPartyName = finalEffectiveCall.callerName,
                    callType = finalEffectiveCall.callType
                )
            }
            
            // Once the call is ANSWERED or ENDED, NEVER process RINGING or replay ringback tones!
            if (isCaller && call.status == CallStatus.RINGING &&
                _state.value.callStatus != CallStatus.ANSWERED &&
                _state.value.callStatus != CallStatus.ENDED &&
                _state.value.callStatus != CallStatus.DECLINED) {
                if (_state.value.callStatus == CallStatus.CALLING) {
                    com.example.util.logging.LksLogger.mutateCallDiagnostic(finalEffectiveCall.callId) {
                        if (it.ringingAtMs == 0L) it.ringingAtMs = System.currentTimeMillis()
                    }
                    _state.value = _state.value.copy(
                        callStatus = CallStatus.RINGING,
                        connectionStatusText = "Ringing..."
                    )
                    // Trigger sound feedback ONLY ONCE upon the transition from CALLING to RINGING
                    if (!call.callerTuneTitle.isNullOrBlank()) {
                        if (_state.value.activeCallerTuneTitle != call.callerTuneTitle) {
                            _state.value = _state.value.copy(activeCallerTuneTitle = call.callerTuneTitle)
                            val cachedTuneAudio = call.callerTuneAudioBase64?.takeIf { it.isNotBlank() }
                                ?: FirebaseManager.getInstance(context).lookupUserByNumber(call.calleeNumber)?.callerTuneAudioBase64
                            com.example.util.CallSoundEffectsManager.startCallerTune(context, cachedTuneAudio, call.callerTuneUrl, call.callerTuneTitle, call.callerTuneStartMs)
                        } else {
                            com.example.util.CallSoundEffectsManager.onCallRinging(context)
                        }
                    } else {
                        com.example.util.CallSoundEffectsManager.onCallRinging(context)
                    }
                } else if (_state.value.callStatus == CallStatus.RINGING &&
                    _state.value.activeCallerTuneTitle.isNullOrBlank() &&
                    !call.callerTuneTitle.isNullOrBlank()
                ) {
                    val cachedTuneAudio = call.callerTuneAudioBase64?.takeIf { it.isNotBlank() }
                        ?: FirebaseManager.getInstance(context).lookupUserByNumber(call.calleeNumber)?.callerTuneAudioBase64
                    if (!cachedTuneAudio.isNullOrBlank() || !call.callerTuneUrl.isNullOrBlank()) {
                        // Late-arriving caller tune metadata (when push ack lacked tune details): switch from beep to tune
                        _state.value = _state.value.copy(activeCallerTuneTitle = call.callerTuneTitle)
                        com.example.util.CallSoundEffectsManager.startCallerTune(context, cachedTuneAudio, call.callerTuneUrl, call.callerTuneTitle, call.callerTuneStartMs)
                    }
                }
            }

            // Video Upgrade Logic (explicit VideoUpgradePhase transition with anti-flicker cooldown)
            val requesterNumber = call.videoUpgradeRequestedBy
                ?: snapshot?.getString("videoUpgradeRequestedBy")
                ?: currentCall?.videoUpgradeRequestedBy
            val myNumber = getEffectivePhoneNumber()
            val didIRequest = _state.value.videoUpgradePhase == VideoUpgradePhase.OUTGOING_REQUESTED ||
                (!requesterNumber.isNullOrBlank() && com.example.util.ContactsHelper.numbersMatch(requesterNumber, myNumber))
            val msSinceLocalVideoAction = System.currentTimeMillis() - callSession.lastVideoUpgradeActionAtMs
            val isWithinVideoActionCooldown = msSinceLocalVideoAction < 5000L

            if (call.videoUpgradeStatus == com.example.data.model.VideoUpgradeStatus.REQUESTED && _state.value.callType == CallType.AUDIO && !isDirectVideoCall) {
                // Guard against an in-flight stale poll with status=REQUESTED arriving 200ms after the user just tapped Accept or Decline!
                val alreadyHandledLocally = isWithinVideoActionCooldown && (
                    _state.value.videoUpgradePhase == VideoUpgradePhase.ACCEPTED ||
                        _state.value.videoUpgradePhase == VideoUpgradePhase.DECLINED
                )
                if (!alreadyHandledLocally) {
                    if (didIRequest) {
                        // I am the requester: NEVER show accept dialog to myself!
                        _state.value = _state.value.copy(
                            videoUpgradePhase = VideoUpgradePhase.OUTGOING_REQUESTED,
                            connectionStatusText = "Requesting video..."
                        )
                    } else if (_state.value.videoUpgradePhase != VideoUpgradePhase.INCOMING_REQUESTED) {
                        // Remote party requested: show accept dialog only to recipient!
                        callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
                        _state.value = _state.value.copy(
                            videoUpgradePhase = VideoUpgradePhase.INCOMING_REQUESTED
                        )
                    }
                }
            } else if (call.videoUpgradeStatus == null || isDirectVideoCall) {
                // Do not let an out-of-order cached snapshot with videoUpgradeStatus==null flicker the dialog off within 5s of arrival
                val preserveActivePhase = !isDirectVideoCall && isWithinVideoActionCooldown && (
                    _state.value.videoUpgradePhase == VideoUpgradePhase.INCOMING_REQUESTED ||
                        _state.value.videoUpgradePhase == VideoUpgradePhase.OUTGOING_REQUESTED ||
                        _state.value.videoUpgradePhase == VideoUpgradePhase.ACCEPTED
                )
                if (!preserveActivePhase && _state.value.videoUpgradePhase != VideoUpgradePhase.NONE) {
                    _state.value = _state.value.copy(videoUpgradePhase = VideoUpgradePhase.NONE)
                }
            }

            val isStaleAcceptedAfterLocalDowngrade =
                isWithinVideoActionCooldown && _state.value.videoUpgradePhase == VideoUpgradePhase.NONE
            if (call.videoUpgradeStatus == com.example.data.model.VideoUpgradeStatus.ACCEPTED &&
                call.callType == CallType.VIDEO &&
                _state.value.callType == CallType.AUDIO &&
                !isStaleAcceptedAfterLocalDowngrade
            ) {
                callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
                _state.value = _state.value.copy(videoUpgradePhase = VideoUpgradePhase.ACCEPTED)
                executeVideoUpgrade(isCaller)
            }

            if (call.videoUpgradeStatus == com.example.data.model.VideoUpgradeStatus.DECLINED) {
                if (_state.value.callType == CallType.VIDEO) {
                    revertToAudioCall("Video Declined • Switched to Audio")
                }
                if (_state.value.videoUpgradePhase == VideoUpgradePhase.OUTGOING_REQUESTED) {
                    // Show status so the requester knows it was declined, then reset to NONE
                    _state.value = _state.value.copy(
                        connectionStatusText = "Video Request Declined",
                        videoUpgradePhase = VideoUpgradePhase.DECLINED
                    )
                    scope.launch {
                        delay(3000)
                        if (_state.value.callStatus == CallStatus.ANSWERED && _state.value.callType == CallType.AUDIO) {
                            _state.value = _state.value.copy(
                                connectionStatusText = if (isPeerOrIceConnected()) "Connected" else "Connecting audio...",
                                videoUpgradePhase = VideoUpgradePhase.NONE
                            )
                        }
                    }
                    // Reset the status so we can request again
                    firestore.collection("calls").document(call.callId).update(
                        mapOf(
                            "videoUpgradeStatus" to null,
                            "videoUpgradeRequestedBy" to null
                        )
                    )
                } else if (_state.value.videoUpgradePhase == VideoUpgradePhase.INCOMING_REQUESTED) {
                    _state.value = _state.value.copy(videoUpgradePhase = VideoUpgradePhase.NONE)
                }
            }

            // Fallback: If remote callType reverted to AUDIO while local is still in VIDEO
            // Guarded by cooldown after video upgrade action (3s once video is already live, 12s during initial upgrade handshake)
            val downgradeFallbackCooldownMs = if (_state.value.remoteVideoTrack != null) 3_000L else 12_000L
            if (call.callType == CallType.AUDIO && _state.value.callType == CallType.VIDEO &&
                call.videoUpgradeStatus != com.example.data.model.VideoUpgradeStatus.REQUESTED &&
                call.videoUpgradeStatus != com.example.data.model.VideoUpgradeStatus.ACCEPTED &&
                _state.value.videoUpgradePhase != VideoUpgradePhase.ACCEPTED &&
                msSinceLocalVideoAction >= downgradeFallbackCooldownMs
            ) {
                Log.i("WebRtcEngine", "Remote callType is AUDIO while local is VIDEO -> reverting to AUDIO")
                revertToAudioCall("Switched to Audio")
            }

            // ICE Restart Requested by Peer (e.g. mobile network dropped to No Service while on Wi-Fi)
            val iceRestartTs = snapshot?.getLong("iceRestartRequested") ?: call.iceRestartRequested
            if (isCaller && iceRestartTs > lastProcessedIceRestartTimestamp && _state.value.callStatus == CallStatus.ANSWERED) {
                lastProcessedIceRestartTimestamp = iceRestartTs
                Log.i("WebRtcEngine", "Peer requested ICE restart ($iceRestartTs) — initiating IceRestart as caller")
                triggerSeamlessIceRestart(call.callId, isCaller = true, isFatalOrHandoff = false)
            }

            // ⚡ Early ICE Tunnel: If Caller receives preAnswerSdp while still in CALLING/RINGING,
            // establish ICE/TURN + DTLS in the background without stopping ringback or switching UI to ANSWERED!
            if (isCaller && _state.value.callStatus != CallStatus.ANSWERED &&
                call.status != CallStatus.ANSWERED &&
                call.answerSdp.isNullOrBlank() &&
                !call.preAnswerSdp.isNullOrBlank()
            ) {
                applyPreAnswerSdpDuringRinging(finalEffectiveCall.callId, call.preAnswerSdp)
            }

            if (isCaller && (call.status == CallStatus.ANSWERED || !call.answerSdp.isNullOrBlank()) && _state.value.callStatus != CallStatus.ANSWERED) {
                com.example.util.CallSoundEffectsManager.stopRingbackTone()
                com.example.util.logging.LksLogger.mutateCallDiagnostic(finalEffectiveCall.callId) {
                    if (it.answeredAtMs == 0L) it.answeredAtMs = System.currentTimeMillis()
                    if (it.answerTransport.isBlank()) it.answerTransport = "FIRESTORE"
                }
                val isPcConnected = isPeerOrIceConnected()
                val hasAnswer = !call.answerSdp.isNullOrBlank() || isPcConnected
                _state.value = _state.value.copy(
                    callStatus = CallStatus.ANSWERED,
                    connectionStatusText = when {
                        isPcConnected -> "Connected"
                        hasAnswer -> "Connecting audio..."
                        else -> "Connecting P2P..."
                    }
                )
                scheduleZeroDelayPostAnswerAudioVerification(finalEffectiveCall.callId)
                // Phase 3: Reliable call logs — record outgoing call start immediately on answer
                com.example.data.repository.FirebaseManager.getInstance(context).recordCallStarted(
                    callId = finalEffectiveCall.callId,
                    direction = com.example.data.model.CallDirection.OUTGOING,
                    otherPartyNumber = finalEffectiveCall.calleeNumber,
                    otherPartyName = finalEffectiveCall.calleeName,
                    callType = if (isDirectVideoCall) CallType.VIDEO else finalEffectiveCall.callType
                )
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    try {
                        com.example.services.LksConnectionService.setCallActive()
                    } catch (_: Exception) {}
                }
                if (isPcConnected && (timerJob == null || _state.value.callStartedAtMillis == 0L)) {
                    startCallTimer()
                }
                if (hasAnswer) {
                    registerNetworkHandoffCallback()
                }
            }

            val answerSdpNow = call.answerSdp
            val answerHasVideoNow = IceTurnConfigManager.hasVideoMediaSection(answerSdpNow)
            val answerUfragNow = IceTurnConfigManager.extractIceUfrag(answerSdpNow)
            val isStalePreRestartAnswer = !answerSdpNow.isNullOrBlank() && (
                (!callSession.stalePreRestartAnswerSdp.isNullOrBlank() && answerSdpNow == callSession.stalePreRestartAnswerSdp) ||
                (!callSession.stalePreRestartAnswerIceUfrag.isNullOrBlank() &&
                    !answerUfragNow.isNullOrBlank() &&
                    answerUfragNow == callSession.stalePreRestartAnswerIceUfrag)
            )
            if (isStalePreRestartAnswer) {
                Log.d("WebRtcEngine", "🛡️ Ignoring stale pre-restart doc answerSdp (ufrag=$answerUfragNow) while awaiting ICE restart answer")
            }
            // Always compare against lastProcessedAnswerSdp even when hasProcessedAnswer was reset for video renegotiation,
            // AND when in VIDEO mode, ignore stale 1-m-line audio-only answerSdp sitting in Firestore from initial call setup!
            val isStaleAudioOnlyAnswerDuringVideoUpgrade =
                (_state.value.callType == CallType.VIDEO || _state.value.videoUpgradePhase == VideoUpgradePhase.ACCEPTED) &&
                    !answerHasVideoNow && callSession.lastProcessedAnswerSdp != null
            val isDuplicateAnswer = isStalePreRestartAnswer || isStaleAudioOnlyAnswerDuringVideoUpgrade || (
                hasProcessedAnswer && IceTurnConfigManager.isSameSdpIceSession(
                    prevRawSdp = callSession.lastProcessedAnswerSdp,
                    prevIceUfrag = callSession.lastProcessedAnswerIceUfrag,
                    prevHasVideo = callSession.lastProcessedAnswerHasVideo,
                    newRawSdp = answerSdpNow.orEmpty()
                )
            )
            if (isCaller && !answerSdpNow.isNullOrBlank() && !isDuplicateAnswer) {
                com.example.util.CallSoundEffectsManager.stopRingbackTone()
                val pcNow = peerConnection
                val sigState = pcNow?.signalingState()
                if (pcNow != null && (
                        sigState == PeerConnection.SignalingState.HAVE_LOCAL_OFFER ||
                            sigState == PeerConnection.SignalingState.HAVE_REMOTE_PRANSWER ||
                            sigState == PeerConnection.SignalingState.STABLE
                        )
                ) {
                    hasProcessedAnswer = true
                    callSession.stalePreRestartAnswerSdp = null
                    callSession.stalePreRestartAnswerIceUfrag = null
                    callSession.lastProcessedAnswerSdp = answerSdpNow
                    callSession.lastProcessedAnswerIceUfrag = answerUfragNow
                    callSession.lastProcessedAnswerHasVideo = answerHasVideoNow
                    com.example.util.logging.LksLogger.mutateCallDiagnostic(finalEffectiveCall.callId) {
                        if (it.answeredAtMs == 0L) it.answeredAtMs = System.currentTimeMillis()
                        if (it.answerTransport.isBlank()) it.answerTransport = "FIRESTORE"
                    }
                    val sessionDescription = SessionDescription(SessionDescription.Type.ANSWER, answerSdpNow)
                    val applyDocAnswerFn = {
                        pcNow.setRemoteDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                Log.i("WebRtcEngine", "Remote answer SDP set successfully (hasVideo=$answerHasVideoNow)")
                                com.example.util.logging.LksLogger.mutateCallDiagnostic(finalEffectiveCall.callId) {
                                    if (it.remoteAnswerSetAtMs == 0L) it.remoteAnswerSetAtMs = System.currentTimeMillis()
                                }
                                drainQueuedRemoteIceCandidates()
                                scheduleZeroDelayPostAnswerAudioVerification(finalEffectiveCall.callId)
                                if (isDirectVideoCall || answerHasVideoNow) {
                                    _state.value = _state.value.copy(
                                        callType = CallType.VIDEO,
                                        videoUpgradePhase = VideoUpgradePhase.NONE,
                                        activeCall = _state.value.activeCall?.copy(callType = CallType.VIDEO)
                                    )
                                }
                            }
                            override fun onSetFailure(error: String?) {
                                Log.e("WebRtcEngine", "Failed to set remote answer: $error")
                                hasProcessedAnswer = false
                                callSession.lastProcessedAnswerSdp = null
                                callSession.lastProcessedAnswerIceUfrag = null
                                callSession.lastProcessedAnswerHasVideo = false
                            }
                        }, sessionDescription)
                    }
                    if (sigState == PeerConnection.SignalingState.STABLE) {
                        val localOfferDesc = pcNow.localDescription
                            ?: _state.value.activeCall?.offerSdp?.takeIf { it.isNotBlank() }?.let {
                                SessionDescription(SessionDescription.Type.OFFER, it)
                            }
                        if (localOfferDesc != null) {
                            Log.i("WebRtcEngine", "⚡ Re-applying local offer before setting updated Firestore answerSdp (was STABLE)")
                            pcNow.setLocalDescription(object : SimpleSdpObserver() {
                                override fun onSetSuccess() {
                                    applyDocAnswerFn()
                                }
                                override fun onSetFailure(error: String?) {
                                    applyDocAnswerFn()
                                }
                            }, localOfferDesc)
                        } else {
                            applyDocAnswerFn()
                        }
                    } else {
                        applyDocAnswerFn()
                    }
                } else {
                    Log.w("WebRtcEngine", "Deferring setRemoteDescription until HAVE_LOCAL_OFFER (current state=$sigState)")
                }
                val isPcConnectedNow = isPeerOrIceConnected()
                _state.value = _state.value.copy(
                    callStatus = CallStatus.ANSWERED,
                    connectionStatusText = if (isPcConnectedNow) "Connected" else "Connecting audio...",
                    callType = if (isDirectVideoCall || answerHasVideoNow) CallType.VIDEO else _state.value.callType,
                    activeCall = if (isDirectVideoCall || answerHasVideoNow) (_state.value.activeCall ?: call).copy(callType = CallType.VIDEO) else (_state.value.activeCall ?: call)
                )
                scheduleZeroDelayPostAnswerAudioVerification(finalEffectiveCall.callId)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    try {
                        com.example.services.LksConnectionService.setCallActive()
                    } catch (_: Exception) {}
                }
                refreshAvailableAudioDevices(defaultCallType = null)
                if (isPcConnectedNow && (timerJob == null || _state.value.callStartedAtMillis == 0L)) {
                    startCallTimer()
                }
                registerNetworkHandoffCallback()
            }

            val offerCheck = call.offerSdp ?: cachedIncomingOfferSdp
            val offerCheckHasVideo = IceTurnConfigManager.hasVideoMediaSection(offerCheck)
            val isStaleAudioOnlyOfferDuringVideoUpgrade =
                (_state.value.callType == CallType.VIDEO || _state.value.videoUpgradePhase == VideoUpgradePhase.ACCEPTED) &&
                    !offerCheckHasVideo && callSession.lastProcessedOfferSdp != null
            val isDuplicateDocOffer = isStaleAudioOnlyOfferDuringVideoUpgrade || (
                hasProcessedOffer && IceTurnConfigManager.isSameSdpIceSession(
                    prevRawSdp = callSession.lastProcessedOfferSdp,
                    prevIceUfrag = callSession.lastProcessedOfferIceUfrag,
                    prevHasVideo = callSession.lastProcessedOfferHasVideo,
                    newRawSdp = offerCheck.orEmpty()
                )
            )
            if (!isCaller && !offerCheck.isNullOrBlank() && !isDuplicateDocOffer) {
                if (_state.value.callStatus == CallStatus.ANSWERED) {
                    processOfferSdpIfAvailable()
                } else if (_state.value.callStatus == CallStatus.RINGING) {
                    preNegotiateAnswerDuringRinging(finalEffectiveCall.callId)
                }
            }

            // ⚡ Fast Candidate Ingestion from main Call document (zero-latency across mobile cellular NAT)
            val remoteCandidates = if (isCaller) call.calleeCandidates else call.callerCandidates
            for (candStr in remoteCandidates) {
                addCandidateDirect(candStr)
            }

            // Hold State synchronization: never allow remote Firestore/REST snapshots to overwrite
            // locally-owned LOCAL_HOLD or CELLULAR_HOLD (e.g. when mobile data stalls during a SIM call).
            val remoteHold = snapshot?.getBoolean("isOnHold") == true || snapshot?.getBoolean("onHold") == true || call.isOnHold || call.onHold == true
            val heldBy = snapshot?.getString("heldBy") ?: call.heldBy ?: ""
            val myPhone = getEffectivePhoneNumber()
            val isHeldByMe = heldBy.isNotBlank() && (heldBy == myPhone || com.example.util.ContactsHelper.numbersMatch(heldBy, myPhone))
            val isWithinLocalHoldCooldown = (System.currentTimeMillis() - lastLocalHoldToggleTime) < 2500L
            val resolvedHoldPhase = IceTurnConfigManager.resolveRemoteHoldPhase(
                currentPhase = _state.value.holdPhase,
                remoteHold = remoteHold,
                isHeldByMe = isHeldByMe
            )

            if (!isWithinLocalHoldCooldown && resolvedHoldPhase != _state.value.holdPhase) {
                val statusMsg = when (resolvedHoldPhase) {
                    CallHoldPhase.ACTIVE -> if (isPeerOrIceConnected()) "Connected" else "Connecting audio..."
                    CallHoldPhase.CELLULAR_HOLD -> "On Hold (Cellular Call)"
                    CallHoldPhase.LOCAL_HOLD -> "Call On Hold"
                    CallHoldPhase.REMOTE_HOLD -> "Call On Hold (Other Party)"
                }
                Log.i("WebRtcEngine", "Hold state updated from remote: phase=$resolvedHoldPhase, heldBy=$heldBy")
                _state.value = _state.value.copy(
                    holdPhase = resolvedHoldPhase,
                    connectionStatusText = statusMsg
                )
                if (resolvedHoldPhase != CallHoldPhase.ACTIVE) {
                    com.example.util.CallSoundEffectsManager.playHoldTone(context)
                    localAudioTrack?.setEnabled(false)
                    _state.value.localVideoTrack?.setEnabled(false)
                    try {
                        val receivers = peerConnection?.receivers ?: emptyList()
                        for (receiver in receivers) {
                            (receiver.track() as? AudioTrack)?.setVolume(0.0)
                        }
                    } catch (_: Exception) {}
                } else {
                    callSession.consecutiveZeroInboundWindows = 0
                    callSession.consecutiveSevereLossWindows = 0
                    callSession.hasSeededStatsBaseline = false
                    com.example.util.CallSoundEffectsManager.playUnholdTone(context)
                    _state.value.localVideoTrack?.setEnabled(_state.value.isCameraOn)
                    unmuteAllAudioTracks()
                    configureAudioSenderForHdVoice(peerConnection, _state.value.networkQualityBars)
                }
            }

            // Peer Mute & Camera On/Off synchronization from Firestore document
            val remoteMutedNow = if (isCaller) {
                snapshot?.getBoolean("calleeMuted") ?: call.calleeMuted
            } else {
                snapshot?.getBoolean("callerMuted") ?: call.callerMuted
            }
            val remoteCamOnNow = if (isCaller) {
                snapshot?.getBoolean("calleeCameraOn") ?: call.calleeCameraOn
            } else {
                snapshot?.getBoolean("callerCameraOn") ?: call.callerCameraOn
            }
            if (remoteMutedNow != _state.value.isRemoteMuted || remoteCamOnNow != _state.value.isRemoteCameraOn) {
                _state.value = _state.value.copy(
                    isRemoteMuted = remoteMutedNow,
                    isRemoteCameraOn = remoteCamOnNow
                )
            }
            
            if (call.status == CallStatus.ENDED || call.status == CallStatus.DECLINED || call.status == CallStatus.MISSED) {
                activeCallPollingJob?.cancel()
                activeCallPollingJob = null
                Log.i("WebRtcEngine", "handleCallDocumentUpdate: call ${call.callId} remote status is ${call.status} (reason=${call.reason}) -> ending call immediately")
                markCallTerminated(call.callId)
                if (_state.value.callStatus != CallStatus.ENDED && _state.value.callStatus != CallStatus.DECLINED) {
                    endCallInternalLocal(call.status, call.reason)
                }
            }
        }
    }

    fun requestVideoUpgrade() {
        if (_state.value.callType != CallType.AUDIO) {
            Log.w("WebRtcEngine", "requestVideoUpgrade skipped: current callType is not AUDIO (is ${_state.value.callType})")
            return
        }
        val currentCall = _state.value.activeCall
        val callId = currentCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (callId.isBlank()) {
            Log.w("WebRtcEngine", "Cannot request video upgrade: callId is blank!")
            return
        }
        val myNumber = getEffectivePhoneNumber()
        callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
        _state.value = _state.value.copy(
            activeCall = currentCall?.copy(
                videoUpgradeStatus = com.example.data.model.VideoUpgradeStatus.REQUESTED,
                videoUpgradeRequestedBy = myNumber
            ),
            videoUpgradePhase = VideoUpgradePhase.OUTGOING_REQUESTED,
            connectionStatusText = "Requesting video..."
        )
        // 1. Instant P2P WebRTC DataChannel signal (<20ms)
        sendControlSignal("VIDEO_UPGRADE_REQ", myNumber)
        // 2. Direct HTTPS REST PATCH (~120ms, bypasses stalled mobile data gRPC sockets)
        patchCallDocViaRest(
            callId = callId,
            stringFields = mapOf(
                "videoUpgradeStatus" to com.example.data.model.VideoUpgradeStatus.REQUESTED.name,
                "videoUpgradeRequestedBy" to myNumber
            )
        )
        // 3. Firestore gRPC update
        try {
            firestore.collection("calls").document(callId)
                .update(
                    mapOf(
                        "videoUpgradeStatus" to com.example.data.model.VideoUpgradeStatus.REQUESTED.name,
                        "videoUpgradeRequestedBy" to myNumber
                    )
                )
                .addOnFailureListener { e ->
                    Log.w("WebRtcEngine", "Failed to update videoUpgradeStatus: ${e.message}")
                }
        } catch (e: Exception) {
            Log.e("WebRtcEngine", "Exception in requestVideoUpgrade: ${e.message}", e)
        }
    }

    fun acceptVideoUpgrade() {
        val currentCall = _state.value.activeCall
        val callId = currentCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (callId.isBlank()) {
            Log.w("WebRtcEngine", "Cannot accept video upgrade: callId is blank!")
            return
        }
        callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
        _state.value = _state.value.copy(
            activeCall = currentCall?.copy(
                videoUpgradeStatus = com.example.data.model.VideoUpgradeStatus.ACCEPTED,
                callType = CallType.VIDEO
            ),
            videoUpgradePhase = VideoUpgradePhase.ACCEPTED
        )
        // 1. Instant P2P WebRTC DataChannel signal (<20ms) so the requester starts video renegotiation immediately
        sendControlSignal("VIDEO_UPGRADE_ACC", getEffectivePhoneNumber())
        // 2. Direct HTTPS REST PATCH (~120ms)
        patchCallDocViaRest(
            callId = callId,
            stringFields = mapOf(
                "videoUpgradeStatus" to com.example.data.model.VideoUpgradeStatus.ACCEPTED.name,
                "callType" to CallType.VIDEO.name
            )
        )
        // 3. Firestore gRPC update
        try {
            firestore.collection("calls").document(callId)
                .update(
                    mapOf(
                        "videoUpgradeStatus" to com.example.data.model.VideoUpgradeStatus.ACCEPTED.name,
                        "callType" to CallType.VIDEO.name
                    )
                )
                .addOnFailureListener { e ->
                    Log.w("WebRtcEngine", "Failed to update videoUpgradeStatus: ${e.message}")
                }
        } catch (e: Exception) {
            Log.e("WebRtcEngine", "Exception in acceptVideoUpgrade: ${e.message}", e)
        }
        // 4. Immediately start local camera + transition UI to Video on the accepting device (0ms delay!)
        if (_state.value.callType == CallType.AUDIO) {
            executeVideoUpgrade(_state.value.isCaller)
        }
    }

    fun declineVideoUpgrade() {
        val currentCall = _state.value.activeCall
        val callId = currentCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (callId.isBlank()) {
            Log.w("WebRtcEngine", "Cannot decline video upgrade: callId is blank!")
            return
        }
        callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
        _state.value = _state.value.copy(
            activeCall = currentCall?.copy(videoUpgradeStatus = com.example.data.model.VideoUpgradeStatus.DECLINED),
            videoUpgradePhase = VideoUpgradePhase.DECLINED
        )
        sendControlSignal("VIDEO_UPGRADE_DEC", getEffectivePhoneNumber())
        patchCallDocViaRest(
            callId = callId,
            stringFields = mapOf("videoUpgradeStatus" to com.example.data.model.VideoUpgradeStatus.DECLINED.name)
        )
        try {
            firestore.collection("calls").document(callId)
                .update("videoUpgradeStatus", com.example.data.model.VideoUpgradeStatus.DECLINED.name)
                .addOnFailureListener { e ->
                    Log.w("WebRtcEngine", "Failed to update videoUpgradeStatus: ${e.message}")
                }
        } catch (e: Exception) {
            Log.e("WebRtcEngine", "Exception in declineVideoUpgrade: ${e.message}", e)
        }
    }

    private fun resolveAndPrepareCalleeTune(calleeNumber: String) {
        // Fast path: check in-memory cache first (0ms)
        val inMemory = FirebaseManager.getInstance(context).lookupUserByNumber(calleeNumber)
        if (inMemory != null && !inMemory.callerTuneTitle.isNullOrBlank()) {
            val title = inMemory.callerTuneTitle
            val audio = inMemory.callerTuneAudioBase64
            val url = inMemory.callerTuneUrl
            val startMs = inMemory.callerTuneStartMs
            _state.value = _state.value.copy(activeCallerTuneTitle = title)
            if (_state.value.callStatus == CallStatus.RINGING) {
                com.example.util.CallSoundEffectsManager.startCallerTune(context, audio, url, title, startMs)
            } else {
                com.example.util.CallSoundEffectsManager.prepareCallerTune(context, audio, url, title, startMs)
            }
            return
        }

        // Launch parallel OkHttp REST user tune lookup (fast & immune to gRPC stalls)
        scope.launch(Dispatchers.IO) {
            val restTune = fetchUserTuneViaRest(calleeNumber)
            if (restTune != null && _state.value.activeCallerTuneTitle.isNullOrBlank()) {
                withContext(Dispatchers.Main) {
                    val curStatus = _state.value.callStatus
                    if (_state.value.activeCallerTuneTitle.isNullOrBlank() && (curStatus == CallStatus.CALLING || curStatus == CallStatus.RINGING)) {
                        _state.value = _state.value.copy(activeCallerTuneTitle = restTune.title)
                        if (curStatus == CallStatus.RINGING) {
                            com.example.util.CallSoundEffectsManager.startCallerTune(context, restTune.audioBase64, restTune.audioUrl, restTune.title, restTune.startMs)
                        } else {
                            com.example.util.CallSoundEffectsManager.prepareCallerTune(context, restTune.audioBase64, restTune.audioUrl, restTune.title, restTune.startMs)
                        }
                    }
                }
            }
        }

        val cleanDigits = calleeNumber.replace(Regex("[^0-9]"), "")
        val variations = mutableListOf(calleeNumber)
        if (cleanDigits.isNotBlank()) {
            variations.add(cleanDigits)
            if (cleanDigits.length > 10) variations.add(cleanDigits.takeLast(10))
            if (!calleeNumber.startsWith("+")) variations.add("+$calleeNumber")
        }
        val distinctVars = variations.distinct().take(10)

        fun applyTuneFromDoc(doc: com.google.firebase.firestore.DocumentSnapshot?): Boolean {
            val title = doc?.getString("callerTuneTitle")
            val audio = doc?.getString("callerTuneAudioBase64")
            val url = doc?.getString("callerTuneUrl")
            val startMs = doc?.getLong("callerTuneStartMs") ?: 0L
            if (!title.isNullOrBlank() && (!audio.isNullOrBlank() || !url.isNullOrBlank())) {
                _state.value = _state.value.copy(activeCallerTuneTitle = title)
                if (_state.value.callStatus == CallStatus.RINGING) {
                    com.example.util.CallSoundEffectsManager.startCallerTune(context, audio, url, title, startMs)
                } else {
                    com.example.util.CallSoundEffectsManager.prepareCallerTune(context, audio, url, title, startMs)
                }
                return true
            }
            return false
        }

        fun tryDirectLookup(index: Int) {
            if (index >= distinctVars.size) return
            val docId = distinctVars[index]
            firestore.collection("users").document(docId).get()
                .addOnSuccessListener { doc ->
                    if (!applyTuneFromDoc(doc)) {
                        tryDirectLookup(index + 1)
                    }
                }
                .addOnFailureListener {
                    tryDirectLookup(index + 1)
                }
        }

        firestore.collection("users").whereIn("phoneNumber", distinctVars).get()
            .addOnSuccessListener { qs ->
                val docWithTune = qs.documents.firstOrNull { !it.getString("callerTuneTitle").isNullOrBlank() }
                if (docWithTune != null) {
                    applyTuneFromDoc(docWithTune)
                } else {
                    tryDirectLookup(0)
                }
            }
            .addOnFailureListener { e ->
                Log.w("WebRtcEngine", "whereIn query for caller tune failed: ${e.message}, falling back to direct lookup")
                tryDirectLookup(0)
            }
    }

    fun revertToAudioCall(reason: String = "Switched to Audio") {
        if (_state.value.callType != CallType.VIDEO && !callSession.isVideoUpgradeInFlight) return
        Log.i("WebRtcEngine", "reverting to audio call: reason=$reason")
        isDirectVideoCall = false
        callSession.isVideoUpgradeInFlight = false
        callSession.lastProcessedOfferHasVideo = false
        callSession.lastProcessedAnswerHasVideo = false
        videoUpgradeWatchdogJob?.cancel()
        videoUpgradeWatchdogJob = null

        val currentCall = _state.value.activeCall
        val oldCapturer = videoCapturer
        val oldVideoSource = videoSource
        val oldSurfaceHelper = surfaceTextureHelper
        val oldLocalVideoTrack = _state.value.localVideoTrack

        videoCapturer = null
        videoSource = null
        surfaceTextureHelper = null

        try { oldLocalVideoTrack?.setEnabled(false) } catch (_: Throwable) {}

        // 1. Remove video track from peer connection senders safely without disposing yet
        try {
            peerConnection?.senders?.find { it.track() is VideoTrack }?.let { sender ->
                sender.setTrack(null, false)
            }
        } catch (_: Throwable) {}

        // 2. Immediately update state back to AUDIO so UI detaches video renderers cleanly
        _state.value = _state.value.copy(
            callType = CallType.AUDIO,
            activeCall = currentCall?.copy(callType = CallType.AUDIO, videoUpgradeStatus = null),
            localVideoTrack = null,
            remoteVideoTrack = null,
            isCameraOn = false,
            videoUpgradePhase = VideoUpgradePhase.NONE,
            connectionStatusText = reason
        )

        // 3. Stop and dispose camera hardware asynchronously after UI detaches sinks
        mediaTeardownScope.launch {
            delay(90)
            try { oldCapturer?.stopCapture() } catch (_: Throwable) {}
            try { oldCapturer?.dispose() } catch (_: Throwable) {}
            try { oldLocalVideoTrack?.dispose() } catch (_: Throwable) {}
            try { oldVideoSource?.dispose() } catch (_: Throwable) {}
            try { oldSurfaceHelper?.dispose() } catch (_: Throwable) {}
        }

        // 4. Notify peer via P2P DataChannel (<20ms) + update Firestore (REST + gRPC)
        callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
        sendControlSignal("VIDEO_DOWNGRADE_AUDIO", reason)
        val callId = currentCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (callId.isNotBlank()) {
            patchCallDocViaRest(
                callId = callId,
                stringFields = mapOf(
                    "callType" to CallType.AUDIO.name,
                    "videoUpgradeStatus" to "",
                    "videoUpgradeRequestedBy" to ""
                )
            )
            try {
                firestore.collection("calls").document(callId).update(
                    mapOf(
                        "callType" to CallType.AUDIO.name,
                        "videoUpgradeStatus" to null,
                        "videoUpgradeRequestedBy" to null
                    )
                )
            } catch (_: Exception) {}
        }

        // 5. Reconfigure audio routing for audio call (re-enable earpiece and proximity sensor)
        configureAudio(CallType.AUDIO)
        refreshAvailableAudioDevices(defaultCallType = CallType.AUDIO)

        // 6. Restore connection status text after 3 seconds
        scope.launch {
            delay(3000)
            if (_state.value.callStatus == CallStatus.ANSWERED && _state.value.callType == CallType.AUDIO) {
                _state.value = _state.value.copy(
                    connectionStatusText = if (isPeerOrIceConnected()) "Connected" else "Connecting audio..."
                )
            }
        }
    }

    private fun executeVideoUpgrade(isCaller: Boolean) {
        val currentCall = _state.value.activeCall
        val callId = currentCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (callId.isBlank()) {
            Log.w("WebRtcEngine", "Cannot execute video upgrade: callId is blank!")
            return
        }
        if (callSession.isVideoUpgradeInFlight && _state.value.callType == CallType.VIDEO) {
            Log.d("WebRtcEngine", "🛡️ executeVideoUpgrade skipped: video upgrade already in flight for $callId")
            return
        }
        callSession.isVideoUpgradeInFlight = true
        callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
        
        // 1. Create local video track safely.
        // In Unified Plan, the Caller (offerer) attaches the track immediately before createOffer,
        // whereas the Callee (answerer) only attaches here if a VIDEO transceiver already exists from a prior session;
        // otherwise processOfferSdpIfAvailable() attaches it right after pc.setRemoteDescription(offerWithVideo) creates the associated transceiver!
        try {
            createVideoTrack(startCaptureNow = true)
            val pc = peerConnection
            val track = _state.value.localVideoTrack
            if (pc != null && track != null) {
                val hasExistingVideoTransceiver = try {
                    pc.transceivers.any { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO && !it.isStopped }
                } catch (_: Throwable) {
                    false
                }
                if (isCaller || hasExistingVideoTransceiver) {
                    attachLocalVideoTrackToPeerConnection(pc, track)
                    adaptVideoQuality(_state.value.networkQualityBars)
                }
            }
        } catch (e: Exception) {
            Log.e("WebRtcEngine", "Failed to create/add local video track: ${e.message}", e)
        }
        
        // 2. Update UI state to video
        _state.value = _state.value.copy(
            callType = CallType.VIDEO,
            activeCall = _state.value.activeCall?.copy(callType = CallType.VIDEO),
            isCameraOn = true,
            isRemoteCameraOn = true,
            connectionStatusText = "Connecting Video..."
        )
        if (_state.value.selectedAudioDevice != AudioDeviceType.BLUETOOTH && _state.value.selectedAudioDevice != AudioDeviceType.WIRED_HEADSET) {
            selectAudioDeviceType(AudioDeviceType.SPEAKERPHONE)
        }
        
        // 3. Start 15-second watchdog timer: If remote video is not received within 15s, auto-revert to audio!
        videoUpgradeWatchdogJob?.cancel()
        videoUpgradeWatchdogJob = scope.launch {
            delay(15000)
            if (_state.value.callType == CallType.VIDEO && _state.value.remoteVideoTrack == null && _state.value.callStatus == CallStatus.ANSWERED) {
                Log.w("WebRtcEngine", "Video renegotiation watchdog timed out after 15s — safely reverting to audio")
                revertToAudioCall("Video Timeout • Continued on Audio")
                try {
                    firestore.collection("calls").document(callId)
                        .update(
                            "videoUpgradeStatus", com.example.data.model.VideoUpgradeStatus.DECLINED.name,
                            "callType", CallType.AUDIO.name
                        )
                } catch (_: Exception) {}
            }
        }

        // 4. Caller creates new offer for renegotiation; Callee resets hasProcessedOffer to accept the new m=video offer
        if (isCaller) {
            hasProcessedAnswer = false
            val constraints = MediaConstraints()
            constraints.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            constraints.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
            
            try {
                peerConnection?.createOffer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        if (desc != null) {
                            val tunedSdp = preferOpusAndEnableFec(desc.description)
                            val tunedDesc = SessionDescription(desc.type, tunedSdp)
                            peerConnection?.setLocalDescription(object : SimpleSdpObserver() {
                                override fun onSetSuccess() {
                                    Log.i("WebRtcEngine", "⚡ Video renegotiation local OFFER set — dispatching via P2P DataChannel + REST + gRPC + Push")
                                    sendControlSignal("VIDEO_RENEG_OFFER", tunedSdp)
                                }
                            }, tunedDesc)
                            patchCallDocViaRest(
                                callId = callId,
                                stringFields = mapOf(
                                    "offerSdp" to tunedSdp,
                                    "callType" to CallType.VIDEO.name
                                )
                            )
                            try {
                                firestore.collection("calls").document(callId)
                                    .update(
                                        "offerSdp", tunedSdp,
                                        "callType", CallType.VIDEO.name
                                    )
                            } catch (_: Exception) {}
                            val active = _state.value.activeCall ?: currentCall
                            val calleeNum = active?.calleeNumber.orEmpty()
                            if (calleeNum.isNotBlank()) {
                                val cachedTokens = pushTokenCache[calleeNum]
                                    ?: com.example.util.ContactsHelper.generateNumberVariations(calleeNum)
                                        .firstNotNullOfOrNull { pushTokenCache[it] }
                                val myPhone = getEffectivePhoneNumber()
                                triggerPushNotification(
                                    calleeNumber = calleeNum,
                                    callerName = active?.callerName?.ifBlank { myPhone } ?: myPhone,
                                    callerNumber = active?.callerNumber?.ifBlank { myPhone } ?: myPhone,
                                    callType = CallType.VIDEO.name,
                                    callId = callId,
                                    type = "call_offer",
                                    explicitFcmToken = active?.calleeFcmToken?.ifBlank { cachedTokens?.first },
                                    explicitWebToken = active?.calleeWebToken?.ifBlank { cachedTokens?.second },
                                    offerSdp = tunedSdp
                                )
                            }
                        }
                    }
                    override fun onCreateFailure(error: String?) {
                        Log.e("WebRtcEngine", "createOffer for video renegotiation failed: $error")
                    }
                }, constraints)
            } catch (e: Exception) {
                Log.e("WebRtcEngine", "Failed to create offer for video upgrade: ${e.message}", e)
            }
        } else {
            // Callee: arm for incoming video renegotiation offer from Caller and process immediately if already in memory
            hasProcessedOffer = false
            val existingOffer = _state.value.activeCall?.offerSdp ?: cachedIncomingOfferSdp
            if (IceTurnConfigManager.hasVideoMediaSection(existingOffer)) {
                processOfferSdpIfAvailable()
            }
        }
    }

    private fun startCallTimer() {
        registerNetworkHandoffCallback()
        timerJob?.cancel()
        val startMillis = if (_state.value.callStartedAtMillis > 0L) {
            _state.value.callStartedAtMillis
        } else {
            System.currentTimeMillis()
        }
        _state.value = _state.value.copy(callStartedAtMillis = startMillis)

        timerJob = scope.launch {
            while (_state.value.callStatus == CallStatus.ANSWERED) {
                val iceState = peerConnection?.iceConnectionState()
                val pcState = try { peerConnection?.connectionState() } catch (_: Throwable) { null }
                val isTransportDisconnected = iceState == PeerConnection.IceConnectionState.DISCONNECTED ||
                    iceState == PeerConnection.IceConnectionState.CLOSED ||
                    iceState == PeerConnection.IceConnectionState.FAILED ||
                    pcState == PeerConnection.PeerConnectionState.DISCONNECTED ||
                    pcState == PeerConnection.PeerConnectionState.CLOSED ||
                    pcState == PeerConnection.PeerConnectionState.FAILED
                if (!isTransportDisconnected) {
                    val elapsed = ((System.currentTimeMillis() - startMillis) / 1000).toInt().coerceAtLeast(0)
                    _state.value = _state.value.copy(callDurationSeconds = elapsed)
                    monitorCallQuality()
                }
                // Proactively keep TURN credentials fresh in memory during long 15–60 min calls
                // (without disturbing active relay allocations) so any fluctuation reconnects instantly.
                val nowTurnCheck = System.currentTimeMillis()
                if ((nowTurnCheck - lastTurnWorkerRefreshTimeMs) >= 45_000L &&
                    !IceTurnConfigManager.areIceServersFresh(iceServers, minRemainingSec = 120L)
                ) {
                    lastTurnWorkerRefreshTimeMs = nowTurnCheck
                    scope.launch(Dispatchers.IO) {
                        try { getFreshIceServers() } catch (_: Exception) {}
                    }
                }
                delay(1000)
            }
        }
    }

    /**
     * Immediately queries Firestore Server + HTTP REST when WebRTC transport drops (DISCONNECTED / CLOSED / FAILED)
     * during an active call. When the remote peer cuts the call, their PeerConnection closes and sends a DTLS
     * close_notify / ICE disconnect packet over the live media path; verifying remote call status at 0ms, 350ms,
     * and 900ms terminates the local call screen in <200ms instead of lingering in "Connected"/"Reconnecting".
     */
    private fun verifyRemoteHangupOnTransportDisconnect(callId: String, isCaller: Boolean) {
        if (callId.isBlank() || isCallTerminated(callId)) return
        scope.launch(Dispatchers.IO) {
            val checkDelays = longArrayOf(0L, 350L, 900L)
            for (waitMs in checkDelays) {
                if (waitMs > 0L) delay(waitMs)
                if (_state.value.activeCall?.callId != callId ||
                    _state.value.callStatus == CallStatus.IDLE ||
                    _state.value.callStatus == CallStatus.ENDED ||
                    _state.value.callStatus == CallStatus.DECLINED ||
                    isCallTerminated(callId)
                ) {
                    return@launch
                }
                val (remoteCall, remoteDoc) = try {
                    fetchCallDocRaceServerAndRest(callId = callId, timeoutMs = 1400L) { dto ->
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
                    Log.i("WebRtcEngine", "⚡ verifyRemoteHangupOnTransportDisconnect: peer ended call $callId (${remoteCall.status}) — ending immediately!")
                    com.example.util.logging.LksLogger.selfHealEvent(
                        subsystem = "CALL_ENGINE",
                        actionName = "REMOTE_HANGUP_RECOVERED_ON_DISCONNECT",
                        details = mapOf("callId" to callId, "remoteStatus" to remoteCall.status.name, "waitMs" to waitMs)
                    )
                    withContext(Dispatchers.Main) {
                        handleCallDocumentUpdate(remoteCall, remoteDoc, isCaller)
                    }
                    return@launch
                }
            }
        }
    }

    private fun monitorCallQuality() {
        val pc = peerConnection ?: return
        try {
            pc.getStats(object : RTCStatsCollectorCallback {
                override fun onStatsDelivered(report: RTCStatsReport?) {
                    if (report == null) return
                    var selectedPairRttMs = -1.0
                    var nominatedPairRttMs = -1.0
                    var fallbackWritableRttMs = -1.0
                    var fallbackSucceededRttMs = -1.0
                    var remoteInboundRttMs = -1.0
                    var selectedPairId: String? = null
                    var activeCandidatePair: org.webrtc.RTCStats? = null
                    var nominatedCandidatePair: org.webrtc.RTCStats? = null
                    var writableCandidatePair: org.webrtc.RTCStats? = null
                    var succeededCandidatePair: org.webrtc.RTCStats? = null
                    var audioPacketsLost = 0L
                    var audioPacketsReceived = 0L
                    var totalPacketsReceived = 0L
                    var audioJitterMs = 0.0
                    var remoteAudioLossFraction = -1.0
                    var remoteAudioPacketsLost = 0L
                    var outboundAudioPacketsSent = 0L
                    var inboundAudioBytesReceived = 0L
                    var outboundAudioBytesSent = 0L
                    var detectedAudioCodec = _state.value.audioCodecName.ifBlank { "Opus" }

                    for (stat in report.statsMap.values) {
                        if (stat.type == "transport") {
                            val selId = stat.members["selectedCandidatePairId"]?.toString()?.ifBlank { null }
                            if (selId != null) selectedPairId = selId
                        }
                    }

                    for (stat in report.statsMap.values) {
                        if (stat.type == "codec") {
                            val mimeType = stat.members["mimeType"]?.toString()?.trim() ?: ""
                            if (mimeType.startsWith("audio/", ignoreCase = true)) {
                                val rawCodec = mimeType.substringAfter("/").trim()
                                if (rawCodec.isNotBlank()) {
                                    detectedAudioCodec = when {
                                        rawCodec.equals("opus", ignoreCase = true) -> "Opus"
                                        else -> rawCodec.uppercase()
                                    }
                                }
                            }
                        }
                        if (stat.type == "candidate-pair") {
                            val isSelected = selectedPairId != null && stat.id == selectedPairId
                            val isNominated = stat.members["nominated"] == true
                            val isWritable = stat.members["writable"] == true
                            val isSucceeded = stat.members["state"] == "succeeded"
                            if (isSelected) activeCandidatePair = stat
                            else if (isNominated && nominatedCandidatePair == null) nominatedCandidatePair = stat
                            else if (isWritable && writableCandidatePair == null) writableCandidatePair = stat
                            else if (isSucceeded && succeededCandidatePair == null) succeededCandidatePair = stat

                            val currentRtt = (stat.members["currentRoundTripTime"] as? Number)?.toDouble()
                            if (currentRtt != null && currentRtt > 0.0) {
                                val ms = currentRtt * 1000.0
                                if (isSelected) {
                                    selectedPairRttMs = ms
                                } else if (isNominated) {
                                    nominatedPairRttMs = ms
                                } else if (isWritable && fallbackWritableRttMs < 0.0) {
                                    fallbackWritableRttMs = ms
                                } else if (isSucceeded && fallbackSucceededRttMs < 0.0) {
                                    fallbackSucceededRttMs = ms
                                }
                            }
                        }
                        if (stat.type == "inbound-rtp") {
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
                        if (stat.type == "remote-inbound-rtp") {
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
                                val rLost = ((stat.members["packetsLost"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
                                remoteAudioPacketsLost += rLost
                                val rJitterSec = (stat.members["jitter"] as? Number)?.toDouble()
                                if (audioJitterMs <= 0.0 && rJitterSec != null && rJitterSec >= 0.0) {
                                    audioJitterMs = rJitterSec * 1000.0
                                }
                            }
                        }
                        if (stat.type == "outbound-rtp") {
                            val kind = (stat.members["kind"] ?: stat.members["mediaType"])?.toString()
                            if (kind == null || kind == "audio") {
                                outboundAudioPacketsSent += ((stat.members["packetsSent"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
                                outboundAudioBytesSent += ((stat.members["bytesSent"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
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

                    // Seed baselines on the first answered stats sample (or after an ICE restart counter reset)
                    // so cumulative pre-answer handshake packet drops never inflate initial call loss %.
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
                        if (remoteAudioLossFraction >= 0.0) {
                            callSession.lastAppliedRemoteFractionLost = remoteAudioLossFraction
                        }
                        deltaReceived = 0L
                        downlinkLossRate = 0.0
                        uplinkLossRate = 0.0
                    } else {
                        deltaReceived = (audioPacketsReceived - prevReceived).coerceAtLeast(0L)
                        val deltaLost = (audioPacketsLost - prevLost).coerceAtLeast(0L)
                        val windowTotal = deltaReceived + deltaLost
                        downlinkLossRate = if (windowTotal >= 15L) {
                            ((deltaLost.toDouble() / windowTotal) * 100.0).coerceIn(0.0, 100.0)
                        } else {
                            0.0
                        }

                        val deltaRemoteLost = (remoteAudioPacketsLost - prevRemoteLost).coerceAtLeast(0L)
                        val deltaSent = (outboundAudioPacketsSent - prevSent).coerceAtLeast(0L)
                        val prevFraction = callSession.lastAppliedRemoteFractionLost
                        val hasFreshFractionReport = remoteAudioLossFraction >= 0.0 && kotlin.math.abs(remoteAudioLossFraction - prevFraction) > 0.01
                        if (remoteAudioLossFraction >= 0.0) {
                            callSession.lastAppliedRemoteFractionLost = remoteAudioLossFraction
                        }
                        uplinkLossRate = when {
                            deltaSent >= 20L && deltaRemoteLost > 0L -> {
                                ((deltaRemoteLost.toDouble() / (deltaSent + deltaRemoteLost)) * 100.0).coerceIn(0.0, 100.0)
                            }
                            deltaSent >= 20L && hasFreshFractionReport -> remoteAudioLossFraction
                            else -> 0.0
                        }
                    }

                    val instantLossRate = maxOf(downlinkLossRate, uplinkLossRate)

                    // Exponential Moving Average smoothing avoids jarring single-sample cellular blips
                    val smoothedRtt = if (callSession.smoothedRttMs < 0.0) {
                        measuredRttMs
                    } else {
                        callSession.smoothedRttMs * 0.55 + measuredRttMs * 0.45
                    }
                    val smoothedLoss = if (callSession.smoothedLossRate < 0.0) {
                        instantLossRate
                    } else {
                        callSession.smoothedLossRate * 0.50 + instantLossRate * 0.50
                    }
                    val smoothedJitter = if (callSession.smoothedJitterMs < 0.0) {
                        audioJitterMs
                    } else {
                        callSession.smoothedJitterMs * 0.55 + audioJitterMs * 0.45
                    }
                    callSession.smoothedRttMs = smoothedRtt
                    callSession.smoothedLossRate = smoothedLoss
                    callSession.smoothedJitterMs = smoothedJitter

                    val now = System.currentTimeMillis()
                    if (callSession.iceRestartInFlight && (now - callSession.iceRestartStartedAtMs) >= 15_000L) {
                        callSession.iceRestartInFlight = false
                    }
                    val isIceConn = isPeerOrIceConnected()
                    val iceConnectedAgeMs = if (callSession.iceConnectedAtMs > 0L) {
                        now - callSession.iceConnectedAtMs
                    } else {
                        _state.value.callDurationSeconds * 1000L
                    }

                    // If real inbound RTP voice packets are actively flowing on an answered call,
                    // never leave the UI stuck on "Connecting audio..." or duration at 00:00.
                    if (_state.value.callStatus == CallStatus.ANSWERED &&
                        !_state.value.isOnHold &&
                        deltaReceived > 0L
                    ) {
                        if (_state.value.connectionStatusText.contains("Connecting", ignoreCase = true)) {
                            _state.value = _state.value.copy(connectionStatusText = "Connected")
                        }
                        if (timerJob == null || _state.value.callStartedAtMillis == 0L) {
                            startCallTimer()
                        }
                    }

                    // Silent UDP / CGNAT dead-air & sustained severe packet-loss auto-heal watchdog:
                    if (_state.value.callStatus == CallStatus.ANSWERED &&
                        !_state.value.isOnHold &&
                        isIceConn &&
                        !callSession.iceRestartInFlight &&
                        iceConnectedAgeMs >= 6_000L &&
                        !countersReset
                    ) {
                        if (deltaReceived == 0L && !_state.value.isRemoteMuted) {
                            callSession.consecutiveZeroInboundWindows += 1
                        } else {
                            callSession.consecutiveZeroInboundWindows = 0
                        }

                        val isSevereWindow = (smoothedLoss >= 25.0) ||
                            (smoothedLoss >= 12.0 && smoothedRtt >= 1100.0) ||
                            (smoothedRtt >= 1800.0)
                        if (isSevereWindow) {
                            callSession.consecutiveSevereLossWindows += 1
                        } else {
                            callSession.consecutiveSevereLossWindows = 0
                        }

                        val msSinceLastRestart = if (lastIceRestartTriggerMs > 0L) {
                            now - lastIceRestartTriggerMs
                        } else {
                            -1L
                        }
                        when (IceTurnConfigManager.evaluateQualityIceRestart(
                            isAnswered = true,
                            isOnHold = _state.value.isOnHold,
                            isRemoteMuted = _state.value.isRemoteMuted,
                            isIceConnected = isIceConn,
                            iceConnectedAgeMs = iceConnectedAgeMs,
                            iceRestartInFlight = callSession.iceRestartInFlight,
                            msSinceLastIceRestart = msSinceLastRestart,
                            iceRestartCountThisCall = callSession.iceRestartCountThisCall,
                            consecutiveZeroInboundWindows = callSession.consecutiveZeroInboundWindows,
                            consecutiveSevereLossWindows = callSession.consecutiveSevereLossWindows,
                            smoothedRttMs = smoothedRtt,
                            smoothedLossPercent = smoothedLoss
                        )) {
                            IceTurnConfigManager.QualityIceRestartReason.ZERO_INBOUND_RTP -> {
                                callSession.consecutiveZeroInboundWindows = 0
                                val activeId = _state.value.activeCall?.callId
                                if (!activeId.isNullOrBlank()) {
                                    Log.w("WebRtcEngine", "🛡️ Detected 6s of zero inbound RTP packets (silent CGNAT drop) ── triggering proactive seamless ICE restart")
                                    com.example.util.logging.LksLogger.selfHealEvent(
                                        subsystem = "CALL_AUDIO_QUALITY",
                                        actionName = "ZERO_INBOUND_RTP_ICE_RECOVERY",
                                        details = mapOf("callId" to activeId, "rttMs" to smoothedRtt.toInt())
                                    )
                                    triggerSeamlessIceRestart(activeId, _state.value.isCaller, isFatalOrHandoff = false)
                                }
                            }
                            IceTurnConfigManager.QualityIceRestartReason.SUSTAINED_LOSS -> {
                                callSession.consecutiveSevereLossWindows = 0
                                callSession.lastLossRecoveryRestartMs = now
                                val activeId = _state.value.activeCall?.callId
                                if (!activeId.isNullOrBlank()) {
                                    Log.w("WebRtcEngine", "🛡️ Sustained severe audio degradation (loss=${smoothedLoss.toInt()}%, rtt=${smoothedRtt.toInt()}ms) ── triggering seamless ICE route recovery")
                                    com.example.util.logging.LksLogger.selfHealEvent(
                                        subsystem = "CALL_AUDIO_QUALITY",
                                        actionName = "SUSTAINED_LOSS_ICE_RECOVERY",
                                        details = mapOf(
                                            "callId" to activeId,
                                            "lossPct" to smoothedLoss.toInt(),
                                            "rttMs" to smoothedRtt.toInt(),
                                            "jitterMs" to smoothedJitter.toInt()
                                        )
                                    )
                                    triggerSeamlessIceRestart(activeId, _state.value.isCaller, isFatalOrHandoff = false)
                                }
                            }
                            IceTurnConfigManager.QualityIceRestartReason.NONE -> {}
                        }
                    } else {
                        callSession.consecutiveZeroInboundWindows = 0
                        callSession.consecutiveSevereLossWindows = 0
                    }

                    val isQualityWarmingUp = !isIceConn ||
                        iceConnectedAgeMs < 3_500L ||
                        callSession.iceRestartInFlight ||
                        (rttMs < 0.0 && totalPacketsReceived < 5L)

                    val assessment = IceTurnConfigManager.assessCallQuality(
                        smoothedRttMs = smoothedRtt,
                        smoothedLossPercent = smoothedLoss,
                        smoothedJitterMs = smoothedJitter,
                        isVideoCall = _state.value.callType == CallType.VIDEO,
                        previousConsecutiveWeakWindows = if (isQualityWarmingUp) 0 else callSession.consecutiveWeakWindows
                    )
                    callSession.consecutiveWeakWindows = if (isQualityWarmingUp) 0 else assessment.nextConsecutiveWeakWindows

                    val bars = if (isQualityWarmingUp && assessment.bars < 2) 2 else assessment.bars
                    val badge = if (isQualityWarmingUp && assessment.bars < 2) "Fair Connection" else assessment.badge

                    // Compute real-time audio codec bitrate (kbps) from RTP byte deltas
                    val nowStatsMs = System.currentTimeMillis()
                    val prevStatsMs = callSession.lastStatsTimestampMs
                    val elapsedStatsMs = if (prevStatsMs > 0L) (nowStatsMs - prevStatsMs).coerceAtLeast(1L) else 0L
                    callSession.lastStatsTimestampMs = nowStatsMs

                    val prevBytesSent = callSession.lastAudioBytesSent
                    val prevBytesRecv = callSession.lastAudioBytesReceived
                    callSession.lastAudioBytesSent = outboundAudioBytesSent
                    callSession.lastAudioBytesReceived = inboundAudioBytesReceived

                    val deltaBytesSent = if (prevBytesSent > 0L && outboundAudioBytesSent >= prevBytesSent) outboundAudioBytesSent - prevBytesSent else 0L
                    val deltaBytesRecv = if (prevBytesRecv > 0L && inboundAudioBytesReceived >= prevBytesRecv) inboundAudioBytesReceived - prevBytesRecv else 0L
                    val activeBytesDelta = maxOf(deltaBytesSent, deltaBytesRecv)

                    val targetOpusKbps = if (isLowDataModeEnabled()) {
                        if (bars >= 4) 20.0 else 16.0
                    } else {
                        when {
                            bars >= 5 -> 64.0
                            bars == 4 -> 48.0
                            bars == 3 -> 36.0
                            bars == 2 -> 24.0
                            else -> 16.0
                        }
                    }
                    val measuredBitrateKbps = if (elapsedStatsMs in 500L..10_000L && activeBytesDelta > 0L) {
                        ((activeBytesDelta * 8.0) / elapsedStatsMs.toDouble()).coerceIn(8.0, 96.0)
                    } else if (callSession.smoothedAudioBitrateKbps > 0.0) {
                        callSession.smoothedAudioBitrateKbps
                    } else {
                        targetOpusKbps
                    }
                    val smoothedBitrateKbps = if (callSession.smoothedAudioBitrateKbps < 0.0) {
                        measuredBitrateKbps
                    } else {
                        callSession.smoothedAudioBitrateKbps * 0.55 + measuredBitrateKbps * 0.45
                    }
                    callSession.smoothedAudioBitrateKbps = smoothedBitrateKbps

                    val chosenPair = activeCandidatePair ?: nominatedCandidatePair ?: writableCandidatePair ?: succeededCandidatePair
                    val icePathLabel = if (chosenPair != null) {
                        val localCand = chosenPair.members["localCandidateId"]?.toString()?.let { report.statsMap[it] }
                        val remoteCand = chosenPair.members["remoteCandidateId"]?.toString()?.let { report.statsMap[it] }
                        val lType = localCand?.members?.get("candidateType")?.toString() ?: "?"
                        val rType = remoteCand?.members?.get("candidateType")?.toString() ?: "?"
                        val proto = (localCand?.members?.get("relayProtocol")
                            ?: localCand?.members?.get("protocol")
                            ?: remoteCand?.members?.get("protocol"))?.toString() ?: "?"
                        "$lType/$rType($proto)"
                    } else {
                        ""
                    }

                    scope.launch(Dispatchers.Main) {
                        if (_state.value.callStatus == CallStatus.ANSWERED) {
                            val oldBars = _state.value.networkQualityBars
                            val curRttInt = smoothedRtt.toInt().coerceAtLeast(1)
                            val curJitterInt = smoothedJitter.toInt().coerceAtLeast(0)
                            val curLossInt = smoothedLoss.toInt().coerceIn(0, 100)
                            val curBitrateInt = smoothedBitrateKbps.toInt().coerceAtLeast(8)
                            val curAudioRoute = _state.value.selectedAudioDevice.name
                            val curAudioMode = try { audioRouteManager.getAudioModeForLog() } catch (_: Throwable) { -99 }
                            _state.value = _state.value.copy(
                                networkQualityBars = bars,
                                callQualityBadge = badge,
                                roundTripTimeMs = curRttInt,
                                jitterMs = curJitterInt,
                                packetLossPercent = curLossInt,
                                audioBitrateKbps = curBitrateInt,
                                audioCodecName = detectedAudioCodec
                            )
                            _state.value.activeCall?.callId?.takeIf { it.isNotBlank() }?.let { activeId ->
                                com.example.util.logging.LksLogger.mutateCallDiagnostic(activeId) { rec ->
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
                                val snapshotDue = (logNow - callSession.lastStatsSnapshotLogAtMs) >= 10_000L
                                if (icePathChanged || snapshotDue) {
                                    if (icePathLabel.isNotBlank()) callSession.lastLoggedIcePath = icePathLabel
                                    callSession.lastStatsSnapshotLogAtMs = logNow
                                    com.example.util.logging.LksLogger.event(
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
                                            "muted" to _state.value.isMuted,
                                            "remoteMuted" to _state.value.isRemoteMuted,
                                            "onHold" to _state.value.isOnHold,
                                            "lowDataMode" to isLowDataModeEnabled()
                                        )
                                    )
                                }
                            }
                            if (oldBars != bars) {
                                configureAudioSenderForHdVoice(peerConnection, bars)
                                _state.value.activeCall?.callId?.takeIf { it.isNotBlank() }?.let { activeId ->
                                    com.example.util.logging.LksLogger.event(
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
                                            "lowDataMode" to isLowDataModeEnabled()
                                        )
                                    )
                                }
                                if (_state.value.callType == CallType.VIDEO) {
                                    adaptVideoQuality(bars)
                                }
                            }
                        }
                    }
                }
            })
        } catch (_: Exception) {}
    }

    private fun adaptVideoQuality(qualityBars: Int) {
        val pc = peerConnection ?: return
        try {
            val videoSender = pc.senders.find { it.track() is VideoTrack } ?: return
            val params = videoSender.parameters
            if (params.encodings.isNotEmpty()) {
                val encoding = params.encodings[0]
                val (maxBitrate, maxFps, scaleDown) = when (qualityBars) {
                    5 -> Triple(2_500_000, 30, 1.0) // Crystal-clear Google Meet 720p HD 30fps
                    4 -> Triple(1_600_000, 30, 1.0) // Crisp 720p 30fps
                    3 -> Triple(900_000, 24, 1.25)  // Smooth 24fps while protecting HD voice
                    2 -> Triple(350_000, 15, 2.0)   // Protect audio bandwidth aggressively on fair links
                    else -> Triple(140_000, 12, 3.0) // Ultra-low video bitrate so voice remains crystal clear
                }
                encoding.maxBitrateBps = maxBitrate
                encoding.maxFramerate = maxFps
                encoding.scaleResolutionDownBy = scaleDown
                encoding.bitratePriority = 1.0
                encoding.networkPriority = if (qualityBars <= 2) org.webrtc.Priority.LOW else org.webrtc.Priority.MEDIUM
                videoSender.parameters = params
                Log.d("WebRtcEngine", "Adaptive Video: quality=$qualityBars maxBitrate=$maxBitrate bps maxFps=$maxFps scaleDown=$scaleDown")
            }
        } catch (e: Exception) {
            Log.w("WebRtcEngine", "Failed to adapt video quality: ${e.message}")
        }
    }

    /**
     * Seamless Google Meet-style Audio <-> Video mode switch.
     * - When in AUDIO mode: if peer already requested video, accepts immediately; otherwise initiates video upgrade.
     * - When in VIDEO mode: switches cleanly back to AUDIO mode and turns off camera hardware.
     */
    fun setAudioVideoCallMode(enableVideo: Boolean) {
        if (enableVideo) {
            if (_state.value.callType == CallType.VIDEO) {
                if (!_state.value.isCameraOn) {
                    toggleCamera()
                }
                return
            }
            if (_state.value.videoUpgradePhase == VideoUpgradePhase.INCOMING_REQUESTED) {
                acceptVideoUpgrade()
            } else if (_state.value.videoUpgradePhase != VideoUpgradePhase.OUTGOING_REQUESTED) {
                requestVideoUpgrade()
            }
        } else {
            if (_state.value.callType == CallType.VIDEO) {
                isDirectVideoCall = false
                revertToAudioCall("Switched to Audio")
            } else if (_state.value.videoUpgradePhase == VideoUpgradePhase.OUTGOING_REQUESTED) {
                val callId = _state.value.activeCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
                callSession.lastVideoUpgradeActionAtMs = System.currentTimeMillis()
                _state.value = _state.value.copy(
                    activeCall = _state.value.activeCall?.copy(
                        videoUpgradeStatus = null,
                        videoUpgradeRequestedBy = null
                    ),
                    videoUpgradePhase = VideoUpgradePhase.NONE,
                    connectionStatusText = if (isPeerOrIceConnected()) "Connected" else "Connecting audio..."
                )
                sendControlSignal("VIDEO_UPGRADE_CANCEL", "")
                if (callId.isNotBlank()) {
                    patchCallDocViaRest(
                        callId = callId,
                        stringFields = mapOf(
                            "videoUpgradeStatus" to "",
                            "videoUpgradeRequestedBy" to ""
                        )
                    )
                    try {
                        firestore.collection("calls").document(callId).update(
                            mapOf(
                                "videoUpgradeStatus" to null,
                                "videoUpgradeRequestedBy" to null
                            )
                        )
                    } catch (_: Exception) {}
                }
            }
        }
    }


    fun setMicrophoneMute(muted: Boolean) {
        if (_state.value.isMuted == muted) return
        if (!_state.value.isOnHold) {
            localAudioTrack?.setEnabled(!muted)
            try { audioDeviceModule?.setMicrophoneMute(muted) } catch (_: Exception) {}
        }
        callSession.lastLocalOptionToggleAtMs = System.currentTimeMillis()
        val currentCall = _state.value.activeCall
        val isCaller = _state.value.isCaller
        val updatedCall = currentCall?.let {
            if (isCaller) it.copy(callerMuted = muted) else it.copy(calleeMuted = muted)
        }
        _state.value = _state.value.copy(
            isMuted = muted,
            activeCall = updatedCall
        )
        sendControlSignal("PEER_MUTE", if (muted) "1" else "0")
        val callId = currentCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (callId.isNotBlank()) {
            val fieldName = if (isCaller) "callerMuted" else "calleeMuted"
            patchCallDocViaRest(
                callId = callId,
                boolFields = mapOf(fieldName to muted)
            )
            try {
                firestore.collection("calls").document(callId).update(fieldName, muted)
            } catch (_: Exception) {}
        }
        Log.i("WebRtcEngine", "Microphone mute state changed to: $muted")
    }

    fun toggleMute() {
        setMicrophoneMute(!_state.value.isMuted)
    }

    private inline var lastLocalHoldToggleTime: Long
        get() = callSession.lastLocalHoldToggleTime
        set(value) { callSession.lastLocalHoldToggleTime = value }

    fun putCallOnHold(onHold: Boolean, isCellularInterruption: Boolean = false) {
        val currentCall = _state.value.activeCall ?: return
        val myNumber = getEffectivePhoneNumber()
        lastLocalHoldToggleTime = System.currentTimeMillis()

        val prevPhase = _state.value.holdPhase
        val targetPhase = when {
            !onHold -> CallHoldPhase.ACTIVE
            isCellularInterruption -> CallHoldPhase.CELLULAR_HOLD
            else -> CallHoldPhase.LOCAL_HOLD
        }
        com.example.util.logging.LksLogger.mutateCallDiagnostic(currentCall.callId) { rec ->
            when {
                !onHold -> rec.unholdCount += 1
                isCellularInterruption -> rec.cellularHoldCount += 1
                else -> rec.manualHoldCount += 1
            }
        }
        com.example.util.logging.LksLogger.event(
            "AUDIO_HOLD",
            "HOLD_PHASE_CHANGED",
            mapOf(
                "callId" to currentCall.callId,
                "fromPhase" to prevPhase.name,
                "toPhase" to targetPhase.name,
                "isCellular" to isCellularInterruption,
                "wasLocallyHeldBefore" to callSession.wasLocallyHeldBeforeCellular,
                "selectedDevice" to audioRouteManager.currentSelectedDevice.name,
                "qualityBars" to _state.value.networkQualityBars,
                "audioMode" to audioRouteManager.getAudioModeForLog(),
                "tmState" to audioRouteManager.getTelephonyCallStateForLog(),
                "msSinceConfigured" to audioRouteManager.msSinceAudioConfigured()
            )
        )

        // 1. Update local UI & state FIRST so unmuteAllAudioTracks() sees the updated holdPhase!
        val statusText = when (targetPhase) {
            CallHoldPhase.ACTIVE -> if (isPeerOrIceConnected()) "Connected" else "Connecting audio..."
            CallHoldPhase.CELLULAR_HOLD -> "On Hold (Cellular Call)"
            CallHoldPhase.LOCAL_HOLD -> "Call On Hold"
            CallHoldPhase.REMOTE_HOLD -> "Call On Hold (Other Party)"
        }
        _state.value = _state.value.copy(
            holdPhase = targetPhase,
            connectionStatusText = statusText
        )

        // 2. Mute or restore local and remote audio/video tracks + AudioManager mode/focus
        if (onHold) {
            if (!isCellularInterruption) {
                callSession.wasLocallyHeldBeforeCellular = false
            }
            localAudioTrack?.setEnabled(false)
            try { audioDeviceModule?.setMicrophoneMute(true) } catch (_: Exception) {}
            _state.value.localVideoTrack?.setEnabled(false)
            try {
                val receivers = peerConnection?.receivers ?: emptyList()
                for (receiver in receivers) {
                    (receiver.track() as? AudioTrack)?.setVolume(0.0)
                }
            } catch (_: Exception) {}
            com.example.util.CallSoundEffectsManager.playHoldTone(context)
        } else {
            callSession.wasLocallyHeldBeforeCellular = false
            callSession.consecutiveZeroInboundWindows = 0
            callSession.consecutiveSevereLossWindows = 0
            callSession.hasSeededStatsBaseline = false
            _state.value.localVideoTrack?.setEnabled(_state.value.isCameraOn)
            com.example.util.CallSoundEffectsManager.playUnholdTone(context)
            audioRouteManager.restoreActiveCallAudio(clearCellularInterruption = !isCellularInterruption)
            unmuteAllAudioTracks()
            configureAudioSenderForHdVoice(peerConnection, _state.value.networkQualityBars)
        }

        // 3. Sync hold state with Telecom Connection (Bluetooth Headsets, Smartwatches, Android Auto)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                com.example.services.LksConnectionService.setCallOnHold(onHold)
            } catch (_: Exception) {}
        }

        // 4. Sync hold state via instant P2P DataChannel (<20ms) + Firestore REST + gRPC
        if (isCallTerminated(currentCall.callId)) return
        sendControlSignal("PEER_HOLD", if (onHold) "1|$myNumber" else "0|")
        patchCallDocViaRest(
            callId = currentCall.callId,
            stringFields = mapOf("heldBy" to if (onHold) myNumber else ""),
            boolFields = mapOf("isOnHold" to onHold, "onHold" to onHold)
        )
        signalingManager.updateHoldState(currentCall.callId, onHold, if (onHold) myNumber else null)
    }

    /**
     * Cleanly tears down a stale/dropped call from the SAME peer so an immediate redial
     * rings and connects right away without delayed background teardown clobbering the new call.
     */
    fun replaceStaleSamePeerCallForRedial(oldCallId: String) {
        if (oldCallId.isBlank()) return
        com.example.util.logging.LksLogger.mutateCallDiagnostic(oldCallId) { rec ->
            rec.finalStatus = "SUPERSEDED"
            rec.endReason = "same_peer_redial"
            rec.endedAtMs = System.currentTimeMillis()
            rec.supersededByCallId = "redial"
        }
        com.example.util.logging.LksLogger.event(
            "CALL_REDIAL",
            "CALL_SUPERSEDED_BY_REDIAL",
            mapOf("oldCallId" to oldCallId)
        )
        markCallTerminated(oldCallId)
        callEpoch.incrementAndGet()
        if (activeCallSessionId == oldCallId) activeCallSessionId = null
        timerJob?.cancel()
        timerJob = null
        activeCallPollingJob?.cancel()
        activeCallPollingJob = null
        postAnswerSyncJob?.cancel()
        postAnswerSyncJob = null
        callerRingWatchdogJob?.cancel()
        callerRingWatchdogJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        videoUpgradeWatchdogJob?.cancel()
        videoUpgradeWatchdogJob = null
        incomingOfferFetchJob?.cancel()
        incomingOfferFetchJob = null
        coalescedCandidateSyncJob?.cancel()
        coalescedCandidateSyncJob = null
        coalescedSyncHasRelay.remove(oldCallId)
        activeCallListener?.remove()
        activeCallListener = null
        currentListeningCallId = null
        lastRecordedCalleeCallId = null
        iceCandidateListener?.remove()
        iceCandidateListener = null
        resetIdleJob?.cancel()
        resetIdleJob = null
        lastInitiateCallTimestamp = 0L
        cameraSwitchPhase.set(CameraSwitchPhase.IDLE)
        callSession.reset()
        releaseHardwareDspAudioEffects()
        cleanupMediaAndPeerConnection()
        signalingManager.cleanup()
        try { com.example.util.CallSoundEffectsManager.resetAll() } catch (_: Throwable) {}
        try { audioRouteManager.resetAudioRouting() } catch (_: Throwable) {}
        try { audioDeviceModule?.setSpeakerMute(false) } catch (_: Throwable) {}
        try { audioDeviceModule?.setMicrophoneMute(false) } catch (_: Throwable) {}
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try { com.example.services.LksConnectionService.disconnectCall(oldCallId) } catch (_: Throwable) {}
        }
        try { com.example.services.ActiveCallService.stop(context, oldCallId) } catch (_: Throwable) {}
        try { com.example.services.FloatingCallBubbleService.hide(context, oldCallId) } catch (_: Throwable) {}
        _state.value = WebRtcState(callStatus = CallStatus.IDLE)
    }

    fun toggleHold() {
        val current = _state.value.isOnHold
        putCallOnHold(!current)
    }


    fun refreshAvailableAudioDevices(defaultCallType: CallType? = null) {
        audioRouteManager.refreshAvailableAudioDevices(defaultCallType)
    }

    fun selectAudioDevice(device: AudioDeviceOption, updateDeviceList: Boolean = true) {
        audioRouteManager.selectAudioDevice(device, updateDeviceList)
    }

    fun selectAudioDeviceType(type: AudioDeviceType) {
        audioRouteManager.selectAudioDeviceType(type)
    }

    fun onTelecomAudioRouteChanged(targetType: AudioDeviceType) {
        val status = _state.value.callStatus
        if (status == CallStatus.RINGING || status == CallStatus.IDLE) {
            Log.d("WebRtcEngine", "🛡️ Suppressing onTelecomAudioRouteChanged($targetType) while callStatus is $status (ringing/idle)")
            return
        }
        audioRouteManager.onTelecomAudioRouteChanged(targetType)
    }

    fun toggleSpeaker() {
        audioRouteManager.toggleSpeaker()
    }

    fun toggleCamera() {
        val newCameraOn = !_state.value.isCameraOn
        if (!_state.value.isOnHold) {
            _state.value.localVideoTrack?.setEnabled(newCameraOn)
        }
        callSession.lastLocalOptionToggleAtMs = System.currentTimeMillis()
        val currentCall = _state.value.activeCall
        val isCaller = _state.value.isCaller
        val updatedCall = currentCall?.let {
            if (isCaller) it.copy(callerCameraOn = newCameraOn) else it.copy(calleeCameraOn = newCameraOn)
        }
        _state.value = _state.value.copy(
            isCameraOn = newCameraOn,
            activeCall = updatedCall
        )
        sendControlSignal("PEER_CAM", if (newCameraOn) "1" else "0")
        val callId = currentCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (callId.isNotBlank()) {
            val fieldName = if (isCaller) "callerCameraOn" else "calleeCameraOn"
            patchCallDocViaRest(
                callId = callId,
                boolFields = mapOf(fieldName to newCameraOn)
            )
            try {
                firestore.collection("calls").document(callId).update(fieldName, newCameraOn)
            } catch (_: Exception) {}
        }
    }

    private val cameraSwitchPhase = java.util.concurrent.atomic.AtomicReference(CameraSwitchPhase.IDLE)

    fun switchCamera() {
        val capturer = videoCapturer as? CameraVideoCapturer ?: return
        if (!cameraSwitchPhase.compareAndSet(CameraSwitchPhase.IDLE, CameraSwitchPhase.SWITCHING)) {
            Log.d("WebRtcEngine", "Camera switch already in progress, ignoring duplicate click")
            return
        }
        try {
            capturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                    cameraSwitchPhase.set(CameraSwitchPhase.IDLE)
                    _state.value = _state.value.copy(isFrontCamera = isFrontCamera)
                    Log.i("WebRtcEngine", "Camera switched successfully: isFrontCamera=$isFrontCamera")
                }

                override fun onCameraSwitchError(errorDescription: String?) {
                    cameraSwitchPhase.set(CameraSwitchPhase.IDLE)
                    Log.w("WebRtcEngine", "Camera switch error from HAL: $errorDescription")
                }
            })
        } catch (e: Exception) {
            cameraSwitchPhase.set(CameraSwitchPhase.IDLE)
            Log.w("WebRtcEngine", "Exception while switching camera: ${e.message}")
        }
    }

    fun endCall(targetCallId: String? = null) {
        val call = _state.value.activeCall
        val callId = targetCallId?.takeIf { it.isNotBlank() } ?: call?.callId
        val initialStatus = _state.value.callStatus
        val initialIsCaller = _state.value.isCaller
        val wasLocallyAnswered = !callId.isNullOrBlank() && (
            wasCallAnsweredLocally(callId) ||
                initialStatus == CallStatus.ANSWERED ||
                !call?.answerSdp.isNullOrBlank()
            )
        if (!callId.isNullOrBlank()) {
            markCallTerminated(callId)
            val isRingingOrCalling = !wasLocallyAnswered && (initialStatus == CallStatus.CALLING || initialStatus == CallStatus.RINGING)
            val currentPhone = getEffectivePhoneNumber()
            val isCaller = initialIsCaller || (call != null && currentPhone.isNotBlank() && (
                currentPhone == call.callerNumber ||
                currentPhone.replace(Regex("[^0-9]"), "") == call.callerNumber.replace(Regex("[^0-9]"), "")
            ))
            val endedAt = System.currentTimeMillis()

            if (isCaller && isRingingOrCalling) {
                // Verify authoritative remote state before ever marking an active call as MISSED.
                // Prevents a slow caller whose local timer/UI lagged behind an already-answered callee
                // from overwriting status=ANSWERED -> MISSED and spamming a false Missed Call notification.
                scope.launch(Dispatchers.IO) {
                    val (remoteDoc, _) = try {
                        fetchCallDocRaceServerAndRest(callId = callId, timeoutMs = 2000L) { dto ->
                            dto.status == CallStatus.ANSWERED ||
                                !dto.answerSdp.isNullOrBlank() ||
                                dto.status == CallStatus.ENDED ||
                                dto.status == CallStatus.DECLINED
                        }
                    } catch (_: Exception) { null to null }
                    val remoteAlreadyAnswered = remoteDoc?.status == CallStatus.ANSWERED || !remoteDoc?.answerSdp.isNullOrBlank()
                    val remoteAlreadyClosed = remoteDoc?.status == CallStatus.ENDED || remoteDoc?.status == CallStatus.DECLINED
                    val resolvedEndStatus = if (remoteAlreadyAnswered || remoteAlreadyClosed) CallStatus.ENDED else CallStatus.MISSED

                    patchCallDocViaRest(
                        callId = callId,
                        stringFields = mapOf("status" to resolvedEndStatus.name),
                        longFields = mapOf("endedAt" to endedAt)
                    )
                    firestore.collection("calls").document(callId).set(
                        mapOf(
                            "status" to resolvedEndStatus.name,
                            "endedAt" to endedAt
                        ),
                        com.google.firebase.firestore.SetOptions.merge()
                    ).addOnFailureListener {
                        firestore.collection("calls").document(callId).update(
                            "status", resolvedEndStatus.name,
                            "endedAt", endedAt
                        )
                    }

                    if (resolvedEndStatus == CallStatus.MISSED && call != null) {
                        FirebaseManager.getInstance(context).logMissedCallForOfflineUser(
                            calleeNumber = call.calleeNumber,
                            callerNumber = call.callerNumber.ifBlank { currentPhone },
                            callerName = call.callerName,
                            callType = call.callType,
                            callId = callId
                        )
                        val targetFcm = call.calleeFcmToken
                        val targetWeb = call.calleeWebToken
                        triggerPushNotification(
                            calleeNumber = call.calleeNumber,
                            callerName = call.callerName,
                            callerNumber = call.callerNumber,
                            callType = call.callType.name,
                            callId = callId,
                            type = "missed_call",
                            explicitFcmToken = targetFcm.ifBlank { pushTokenCache[call.calleeNumber]?.first },
                            explicitWebToken = targetWeb.ifBlank { pushTokenCache[call.calleeNumber]?.second }
                        )
                    } else if (call != null && !remoteAlreadyClosed) {
                        val currentName = FirebaseManager.getInstance(context).currentUser.value?.displayName ?: currentPhone
                        val targetFcm = call.calleeFcmToken
                        val targetWeb = call.calleeWebToken
                        if (call.calleeNumber.isNotBlank()) {
                            triggerPushNotification(
                                calleeNumber = call.calleeNumber,
                                callerName = currentName,
                                callerNumber = currentPhone,
                                callType = call.callType.name,
                                callId = callId,
                                type = "call_ended",
                                explicitFcmToken = targetFcm.ifBlank { pushTokenCache[call.calleeNumber]?.first },
                                explicitWebToken = targetWeb.ifBlank { pushTokenCache[call.calleeNumber]?.second }
                            )
                        }
                    }
                }
            } else {
                val endStatus = if (isRingingOrCalling && !wasLocallyAnswered) CallStatus.MISSED else CallStatus.ENDED
                patchCallDocViaRest(
                    callId = callId,
                    stringFields = mapOf("status" to endStatus.name),
                    longFields = mapOf("endedAt" to endedAt)
                )
                firestore.collection("calls").document(callId).set(
                    mapOf(
                        "status" to endStatus.name,
                        "endedAt" to endedAt
                    ),
                    com.google.firebase.firestore.SetOptions.merge()
                ).addOnFailureListener {
                    firestore.collection("calls").document(callId).update(
                        "status", endStatus.name,
                        "endedAt", endedAt
                    )
                }

                val otherPartyNumber = if (isCaller) {
                    call?.calleeNumber?.takeIf { it.isNotBlank() } ?: ""
                } else {
                    resolveCallerNumberForCall(callId, call?.callerNumber)
                }
                val currentName = FirebaseManager.getInstance(context).currentUser.value?.displayName ?: currentPhone
                val (resolvedFcm, resolvedWeb) = if (isCaller) {
                    var fcm = call?.calleeFcmToken ?: ""
                    var web = call?.calleeWebToken ?: ""
                    if ((fcm.isBlank() || web.isBlank()) && otherPartyNumber.isNotBlank()) {
                        for (v in com.example.util.ContactsHelper.generateNumberVariations(otherPartyNumber)) {
                            val cached = pushTokenCache[v]
                            if (cached != null) {
                                if (fcm.isBlank()) fcm = cached.first
                                if (web.isBlank()) web = cached.second
                            }
                        }
                    }
                    Pair(fcm, web)
                } else {
                    resolveCallerTokensForCall(callId, otherPartyNumber, call)
                }
                if (otherPartyNumber.isNotBlank()) {
                    triggerPushNotification(
                        calleeNumber = otherPartyNumber,
                        callerName = currentName,
                        callerNumber = currentPhone,
                        callType = (call?.callType ?: _state.value.callType).name,
                        callId = callId,
                        type = "call_ended",
                        explicitFcmToken = resolvedFcm.ifBlank { null },
                        explicitWebToken = resolvedWeb.ifBlank { null }
                    )
                }
            }

            val callIdToDelete = callId
            scope.launch {
                // Keep terminated call doc for 90s so any late carrier FCM push sees status=MISSED/ENDED instead of 404
                delay(90000)
                deleteCallAndCandidates(callIdToDelete)
            }
        }
        endCallInternalLocal(CallStatus.ENDED, isLocalHangup = true)
    }

    fun declineCall(targetCallId: String? = null, targetCallerNumber: String? = null, reason: String? = null) {
        val call = _state.value.activeCall
        val callId = targetCallId?.takeIf { it.isNotBlank() } ?: call?.callId
        val callerNumber = resolveCallerNumberForCall(callId ?: "", targetCallerNumber?.takeIf { it.isNotBlank() } ?: call?.callerNumber)
        val callType = call?.callType ?: CallType.VIDEO

        if (!callId.isNullOrBlank()) {
            markCallTerminated(callId)
            val nowDeclinedAt = System.currentTimeMillis()
            val restStrings = mutableMapOf("status" to CallStatus.DECLINED.name).apply {
                if (!reason.isNullOrBlank()) put("reason", reason)
            }
            patchCallDocViaRest(
                callId = callId,
                stringFields = restStrings,
                longFields = mapOf("endedAt" to nowDeclinedAt)
            )

            // 1. Update Firestore immediately with merge so it never fails
            val declineMap = mutableMapOf<String, Any>(
                "status" to CallStatus.DECLINED.name,
                "endedAt" to nowDeclinedAt
            )
            if (!reason.isNullOrBlank()) {
                declineMap["reason"] = reason
            }
            firestore.collection("calls").document(callId).set(
                declineMap,
                com.google.firebase.firestore.SetOptions.merge()
            ).addOnFailureListener {
                firestore.collection("calls").document(callId).update(
                    declineMap
                )
            }

            // 2. CRITICAL: Trigger instant push to caller so caller stops ringing in <200ms
            if (callerNumber.isNotBlank()) {
                val currentPhone = getEffectivePhoneNumber()
                val currentName = FirebaseManager.getInstance(context).currentUser.value?.displayName ?: currentPhone
                val (resolvedFcm, resolvedWeb) = resolveCallerTokensForCall(callId, callerNumber, call)
                triggerPushNotification(
                    calleeNumber = callerNumber,
                    callerName = currentName,
                    callerNumber = currentPhone,
                    callType = callType.name,
                    callId = callId,
                    type = "call_declined",
                    reason = reason,
                    explicitFcmToken = resolvedFcm.ifBlank { null },
                    explicitWebToken = resolvedWeb.ifBlank { null }
                )
            }

            val callIdToDelete = callId
            scope.launch {
                delay(90000)
                deleteCallAndCandidates(callIdToDelete)
            }
        }
        endCallInternalLocal(CallStatus.DECLINED, reason, isLocalHangup = true)
    }

    private fun deleteCallAndCandidates(callId: String) {
        signalingManager.deleteCallAndCandidates(callId)
        restClient.deleteCallDocViaRest(callId)
    }

    /**
     * Forces the engine to end the call immediately when a 'cancel_call', 'missed_call',
     * 'call_declined', or 'call_ended' push notification is received.
     */
    fun forceEndCallFromPush(callId: String, status: CallStatus = CallStatus.MISSED, reason: String? = null) {
        markCallTerminated(callId)
        scope.launch {
            val activeCallId = _state.value.activeCall?.callId?.takeIf { it.isNotBlank() }
            // Industry Standard: ONLY end the call if the push callId matches the active call.
            // Prevents stale pushes from a previous call killing a live call with a different person.
            if (activeCallId != null && activeCallId == callId) {
                Log.d("WebRtcEngine", "⚡ forceEndCallFromPush: ending active call $activeCallId for push $callId with status $status, reason $reason")
                endCallInternalLocal(status, reason)
            } else if (activeCallId == null && (currentListeningCallId == callId || activeCallSessionId == callId || _state.value.callStatus != CallStatus.IDLE)) {
                Log.d("WebRtcEngine", "⚡ forceEndCallFromPush: terminating unattached call (status=${_state.value.callStatus}) for push $callId")
                endCallInternalLocal(status, reason)
            } else {
                Log.w("WebRtcEngine", "forceEndCallFromPush: IGNORED stale push for $callId (active call is $activeCallId, status=${_state.value.callStatus})")
            }
        }
    }

    private fun endCallInternalLocal(status: CallStatus, reason: String? = null, isLocalHangup: Boolean = false) {
        val teardownEpoch = callEpoch.incrementAndGet()
        val prevCallId = _state.value.activeCall?.callId ?: activeCallSessionId
        activeCallSessionId = null
        // Guard: prevent double-cleanup
        if (_state.value.callStatus == CallStatus.IDLE && status != CallStatus.IDLE) return
        val endedAtMs = System.currentTimeMillis()
        if (!prevCallId.isNullOrBlank()) {
            com.example.util.logging.LksLogger.mutateCallDiagnostic(prevCallId) {
                it.endedAtMs = endedAtMs
                it.finalStatus = status.name
                it.endReason = reason ?: if (isLocalHangup) "local_hangup" else "remote_signal"
            }
            com.example.util.logging.LksLogger.event(
                "CALL_ENGINE",
                "CALL_ENDED_SUMMARY",
                mapOf(
                    "callId" to prevCallId,
                    "status" to status.name,
                    "isLocal" to isLocalHangup,
                    "reason" to (reason ?: ""),
                    "durationSec" to _state.value.callDurationSeconds
                )
            )
        }
        com.example.util.logging.LksLogger.breadcrumb("CALL", "Ending call locally with status: $status (isLocal=$isLocalHangup)")
        
        lastInitiateCallTimestamp = 0L // Reset debounce so user can redial immediately
        schedulePostCallIncomingWatchdog()

        val prevCall = _state.value.activeCall
        val prevIsCaller = _state.value.isCaller
        val prevDuration = _state.value.callDurationSeconds

        timerJob?.cancel()
        timerJob = null
        activeCallPollingJob?.cancel()
        activeCallPollingJob = null
        postAnswerSyncJob?.cancel()
        postAnswerSyncJob = null
        callerRingWatchdogJob?.cancel()
        callerRingWatchdogJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        videoUpgradeWatchdogJob?.cancel()
        videoUpgradeWatchdogJob = null
        incomingOfferFetchJob?.cancel()
        incomingOfferFetchJob = null
        coalescedCandidateSyncJob?.cancel()
        coalescedCandidateSyncJob = null
        if (!prevCallId.isNullOrBlank()) {
            coalescedSyncHasRelay.remove(prevCallId)
        } else {
            coalescedSyncHasRelay.clear()
        }
        activeCallListener?.remove()
        activeCallListener = null
        currentListeningCallId = null
        lastRecordedCalleeCallId = null
        iceCandidateListener?.remove()
        iceCandidateListener = null

        // Atomically reset all per-call SDP/signaling/candidate state for next call
        cameraSwitchPhase.set(CameraSwitchPhase.IDLE)
        callSession.reset()

        try {
            if (incomingCallWakeLock?.isHeld == true) incomingCallWakeLock?.release()
        } catch (_: Exception) {}
        incomingCallWakeLock = null
        
        // Non-blocking media & PeerConnection teardown (detaches tracks immediately, disposes hardware on background thread)
        releaseHardwareDspAudioEffects()
        cleanupMediaAndPeerConnection()
        signalingManager.cleanup()

        val effectiveReason = reason ?: prevCall?.reason
        val isBusy = effectiveReason.equals("busy", ignoreCase = true)

        // ⚡ Instant UI Dismissal when local user cuts/declines call; brief 550ms feedback when remote ends
        resetIdleJob?.cancel()
        if (isLocalHangup || status == CallStatus.IDLE) {
            _state.value = WebRtcState(callStatus = CallStatus.IDLE)
        } else {
            _state.value = _state.value.copy(
                callStatus = status,
                activeCall = prevCall,
                connectionStatusText = when {
                    isBusy -> "User Busy / On Another Call"
                    status == CallStatus.ENDED -> "Call Ended"
                    status == CallStatus.DECLINED -> "Call Declined"
                    status == CallStatus.MISSED -> "Call Missed"
                    else -> status.name
                },
                activeCallerTuneTitle = null,
                localVideoTrack = null,
                remoteVideoTrack = null
            )
            resetIdleJob = scope.launch {
                delay(550)
                if (_state.value.callStatus != CallStatus.ANSWERED &&
                    _state.value.callStatus != CallStatus.CALLING &&
                    _state.value.callStatus != CallStatus.RINGING
                ) {
                    _state.value = WebRtcState(callStatus = CallStatus.IDLE)
                }
            }
        }

        // Reset sound effects & audio routing synchronously so delayed teardown never clobbers a rapid next call
        com.example.util.LksIncomingRingtonePlayer.markCallHandled(prevCallId)
        try { com.example.util.CallSoundEffectsManager.resetAll() } catch (_: Throwable) {}
        try { audioRouteManager.resetAudioRouting() } catch (_: Throwable) {}
        try { audioDeviceModule?.setSpeakerMute(false) } catch (_: Throwable) {}
        try { audioDeviceModule?.setMicrophoneMute(false) } catch (_: Throwable) {}

        // Run remaining ringtone, service, and call log persistence asynchronously off the Main UI thread
        mediaTeardownScope.launch {
            if (callEpoch.get() == teardownEpoch) {
                try { com.example.util.LksIncomingRingtonePlayer.stop(prevCall?.callId) } catch (_: Throwable) {}
                try { com.example.services.LksKeepAliveService.stopRingtone(context) } catch (_: Throwable) {}
                try { com.example.util.SamsungVoiceFocusManager.stop() } catch (_: Throwable) {}
                try { headsetButtonManager.stopListening() } catch (_: Throwable) {}
            }

            val recordingFile = try {
                com.example.util.CallAudioRecorder.getInstance(context).stopRecording(prevCall?.callId)
            } catch (_: Throwable) { null }

            if (prevCall != null) {
                try {
                    val userPhone = getEffectivePhoneNumber()
                    val isCaller = prevIsCaller || (userPhone.isNotBlank() && (
                        userPhone == prevCall.callerNumber ||
                            userPhone.replace(Regex("[^0-9]"), "") == prevCall.callerNumber.replace(Regex("[^0-9]"), "")
                        ))
                    val direction = if (status == CallStatus.MISSED) {
                        com.example.data.model.CallDirection.MISSED
                    } else if (isCaller) {
                        com.example.data.model.CallDirection.OUTGOING
                    } else {
                        com.example.data.model.CallDirection.INCOMING
                    }
                    val otherNumber = com.example.data.model.CallIdentitySanitizer.cleanNumber(
                        if (isCaller) prevCall.calleeNumber else prevCall.callerNumber
                    )
                    val otherName = com.example.data.model.CallIdentitySanitizer.cleanName(
                        if (isCaller) prevCall.calleeName else prevCall.callerName
                    )
                    val reverseNumber = com.example.data.model.CallIdentitySanitizer.cleanNumber(
                        if (isCaller) prevCall.callerNumber else prevCall.calleeNumber
                    ).takeUnless { userPhone.isNotBlank() && com.example.util.ContactsHelper.numbersMatch(it, userPhone) } ?: ""
                    val reverseName = com.example.data.model.CallIdentitySanitizer.cleanName(
                        if (isCaller) prevCall.callerName else prevCall.calleeName
                    )
                    val bubbleEndFallback = com.example.services.FloatingCallBubbleService.bubbleState.value
                        .takeIf { it.activeCallId == prevCall.callId }
                    val effectiveOtherNumber = otherNumber
                        .ifBlank { reverseNumber }
                        .ifBlank { if (!isCaller) resolveCallerNumberForCall(prevCall.callId, prevCall.callerNumber) else "" }
                        .ifBlank { com.example.data.model.CallIdentitySanitizer.cleanNumber(bubbleEndFallback?.activeCallerNumber) }
                        .ifBlank {
                            val candidate = prevCall.callId.substringBefore('_')
                            if (candidate.matches(Regex("^[+]?[0-9]{7,15}$"))) candidate else ""
                        }
                    val effectiveOtherName = otherName
                        .ifBlank { reverseName }
                        .ifBlank { if (!isCaller) resolveCallerNameForCall(prevCall.callId, prevCall.callerName, effectiveOtherNumber) else "" }
                        .ifBlank { com.example.data.model.CallIdentitySanitizer.cleanName(bubbleEndFallback?.activeCallerName) }
                        .ifBlank { effectiveOtherNumber }
                    com.example.data.repository.FirebaseManager.getInstance(context).recordCallEnded(
                        callId = prevCall.callId,
                        status = status,
                        durationSeconds = prevDuration,
                        fallbackDirection = direction,
                        fallbackOtherNumber = effectiveOtherNumber,
                        fallbackOtherName = effectiveOtherName,
                        fallbackCallType = prevCall.callType,
                        recordingPath = recordingFile?.absolutePath
                    )
                } catch (_: Throwable) {}
            }

            try {
                val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                notificationManager.cancel(1001)
                notificationManager.cancel(2001)
                notificationManager.cancel(2002)
            } catch (_: Throwable) {}

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && callEpoch.get() == teardownEpoch) {
                try { com.example.services.LksConnectionService.disconnectCall(prevCall?.callId) } catch (_: Throwable) {}
            }
            try { com.example.services.ActiveCallService.stop(context, prevCall?.callId) } catch (_: Throwable) {}
            try { com.example.services.FloatingCallBubbleService.hide(context, prevCall?.callId) } catch (_: Throwable) {}

            if (status != CallStatus.IDLE && callEpoch.get() == teardownEpoch) {
                try {
                    if (isBusy) {
                        com.example.util.CallSoundEffectsManager.playBusyTone(context)
                    } else {
                        com.example.util.CallSoundEffectsManager.playCallEndedTone(context)
                    }
                } catch (_: Throwable) {}
            }
        }
    }

    private var hwNoiseSuppressor: android.media.audiofx.NoiseSuppressor? = null
    private var hwEchoCanceler: android.media.audiofx.AcousticEchoCanceler? = null

    /**
     * Attaches Android hardware DSP NoiseSuppressor and AcousticEchoCanceler only when not already
     * owned by JavaAudioDeviceModule.
     * Deliberately NEVER attaches Android's legacy hardware AutomaticGainControl, because hardware AGC
     * amplifies quiet ambient room/fan noise by +20dB during speech pauses (noise pumping), fighting
     * StudioVoiceIsolationProcessor and WebRTC's software adaptive digital gain controller (AGC2).
     */
    private fun attachHardwareDspAudioEffects() {
        // JavaAudioDeviceModule already enables built-in hardware AEC/NS cleanly when OEM-supported,
        // and uses WebRTC software AEC3 + NS2 otherwise. Manually attaching extra audiofx instances
        // alongside WebRTC software NS2/AEC3 causes double-filtering and broken/underwater audio.
        releaseHardwareDspAudioEffects()
        val admHasBuiltInNs = try { JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported() } catch (_: Exception) { false }
        val admHasBuiltInAec = try { JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported() } catch (_: Exception) { false }
        Log.i(
            "WebRtcEngine",
            "🎙️ Clean single-pipeline audio DSP active (admNS=$admHasBuiltInNs, admAEC=$admHasBuiltInAec, softwareFallback=AEC3/NS2)"
        )
    }

    private fun releaseHardwareDspAudioEffects() {
        try { hwNoiseSuppressor?.release() } catch (_: Throwable) {}
        hwNoiseSuppressor = null
        try { hwEchoCanceler?.release() } catch (_: Throwable) {}
        hwEchoCanceler = null
    }

    /**
     * Hooks WebRTC's internal WebRtcAudioTrack to tap remote playout PCM audio.
     * Replaces the private audioTrack field with a transparent RecordingAudioTrackWrapper.
     * Completely safe, zero impact on audio latency or routing.
     */
    fun hookWebRtcAudioTrackPlayout() {
        try {
            val recorder = com.example.util.CallAudioRecorder.getInstance(context)
            if (!recorder.isRecording.value) {
                return // Direct pristine hardware playout when not recording
            }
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
                val wrapper = RecordingAudioTrackWrapper(origTrack, context)
                audioTrackField.set(webRtcAudioTrack, wrapper)
                Log.i("WebRtcEngine", "✅ Successfully hooked WebRtcAudioTrack playout for dual-party recording!")
            }
        } catch (e: Throwable) {
            Log.w("WebRtcEngine", "Could not hook WebRtcAudioTrack playout: ${e.message}")
        }
    }

    /**
     * Toggles in-call audio recording for the active call.
     * Returns true if recording started, false if stopped or failed.
     */
    fun toggleCallRecording(): Boolean {
        val active = _state.value.activeCall ?: return false
        val recorder = com.example.util.CallAudioRecorder.getInstance(context)
        return if (recorder.isRecording.value) {
            recorder.stopRecording(active.callId)
            false
        } else {
            recorder.startRecording(
                callId = active.callId,
                otherPartyName = active.calleeName.ifBlank { active.callerName },
                otherPartyNumber = active.calleeNumber.ifBlank { active.callerNumber }
            )
            hookWebRtcAudioTrackPlayout()
            true
        }
    }

    private fun triggerPushNotification(
        calleeNumber: String,
        callerName: String,
        callerNumber: String,
        callType: String,
        callId: String,
        type: String = "incoming_call",
        explicitFcmToken: String? = null,
        explicitWebToken: String? = null,
        offerSdp: String? = null,
        answerSdp: String? = null,
        candidates: String? = null,
        callerTuneTitle: String? = null,
        callerTuneUrl: String? = null,
        callerTuneStartMs: Long = 0L,
        createdAt: Long = 0L,
        reason: String? = null
    ) {
        val isTerminalPush = type in setOf("call_ended", "call_declined", "missed_call", "cancel_call")
        val resolvedCreatedAt = if (createdAt > 0L) {
            createdAt
        } else {
            _state.value.activeCall?.takeIf { it.callId == callId }?.createdAt ?: 0L
        }
        pushSender.triggerPushNotification(
            calleeNumber = calleeNumber,
            callerName = callerName,
            callerNumber = callerNumber,
            callType = callType,
            callId = callId,
            type = type,
            explicitFcmToken = explicitFcmToken,
            explicitWebToken = explicitWebToken,
            offerSdp = offerSdp,
            answerSdp = answerSdp,
            candidates = candidates,
            callerTuneTitle = callerTuneTitle,
            callerTuneUrl = callerTuneUrl,
            callerTuneStartMs = callerTuneStartMs,
            createdAt = resolvedCreatedAt,
            reason = reason,
            workerUrl = getEffectiveWorkerUrl(),
            workerSecret = getEffectiveWorkerSecret(),
            cachedMyFcmFallback = getCachedFcmToken(context),
            isPushObsolete = { attemptIdx ->
                if (!isTerminalPush && isCallTerminated(callId)) return@triggerPushNotification true
                val cur = _state.value
                val isActiveMatch = cur.activeCall?.callId == callId
                when (type) {
                    "incoming_call" -> {
                        attemptIdx > 0 && isActiveMatch && (
                            cur.callStatus == CallStatus.RINGING ||
                                cur.callStatus == CallStatus.ANSWERED ||
                                hasProcessedAnswer
                            )
                    }
                    "call_offer" -> {
                        attemptIdx > 0 && isActiveMatch && hasProcessedAnswer
                    }
                    "call_ringing" -> {
                        isCallAnsweredOrFinished(callId) || (isActiveMatch && cur.callStatus == CallStatus.ANSWERED)
                    }
                    "call_answered" -> {
                        // Once the real answerSdp exists locally, do not retry an empty 0ms fast-ack call_answered push
                        attemptIdx > 0 && answerSdp.isNullOrBlank() && isActiveMatch && (
                            peerConnection?.localDescription != null ||
                                !prebuiltAnswerSdp.isNullOrBlank() ||
                                hasProcessedOffer
                            )
                    }
                    "call_candidates" -> {
                        isActiveMatch && isPeerOrIceConnected()
                    }
                    else -> false
                }
            },
            onTransportFailure = { failedType, failedCallId, hostUnreachable ->
                if ((failedType == "incoming_call" || failedType == "call_offer") && hostUnreachable) {
                    scope.launch(Dispatchers.Main) {
                        val cur = _state.value
                        if (cur.activeCall?.callId == failedCallId &&
                            cur.callStatus == CallStatus.CALLING &&
                            !ResilientDns.isNetworkInternetValidated(context)
                        ) {
                            _state.value = cur.copy(connectionStatusText = "No Internet / Weak Signal")
                        }
                    }
                }
            }
        )
    }

    fun formatDuration(seconds: Int): String {
        val mins = seconds / 60
        val secs = seconds % 60
        return String.format("%02d:%02d", mins, secs)
    }

    companion object {
        @Volatile
        private var INSTANCE: WebRtcEngine? = null

        const val DEFAULT_CALL_WORKER_URL = "https://lks-dialer-call-notifier.subhojit.workers.dev/call"
        const val DEFAULT_CALL_WORKER_SECRET = "LKS_DIALER_EsA2u7uNJMiE0ZhbtRUnzs7tkZPe4WvJ"

        internal fun buildDefaultGlobalIceServers(): List<PeerConnection.IceServer> =
            IceTurnConfigManager.buildDefaultGlobalIceServers()

        internal fun parseIceServersFromJson(jsonStr: String): List<PeerConnection.IceServer>? =
            IceTurnConfigManager.parseIceServersFromJson(jsonStr)

        internal fun saveCachedIceServers(context: Context, jsonStr: String) =
            IceTurnConfigManager.saveCachedIceServers(context, jsonStr)

        internal fun loadCachedIceServers(context: Context): List<PeerConnection.IceServer>? =
            IceTurnConfigManager.loadCachedIceServers(context)

        internal fun fetchFreshIceServersFromWorker(context: Context): List<PeerConnection.IceServer>? =
            IceTurnConfigManager.fetchFreshIceServersFromWorker(
                context = context,
                workerUrlProvider = { getEffectiveWorkerUrl() },
                workerSecretProvider = { getEffectiveWorkerSecret() }
            )

        fun getEffectiveWorkerUrl(): String {
            val url = try { com.example.BuildConfig.CALL_WORKER_URL.trim() } catch (_: Exception) { "" }
            if (url.isNotBlank() && !url.contains("YOUR_SUBDOMAIN", ignoreCase = true) && !url.contains("<your", ignoreCase = true)) {
                return url
            }
            return DEFAULT_CALL_WORKER_URL
        }

        fun getEffectiveWorkerSecret(): String {
            val sec = try { com.example.BuildConfig.CALL_WORKER_SECRET.trim() } catch (_: Exception) { "" }
            if (sec.isNotBlank() && !sec.contains("REPLACE_", ignoreCase = true) && !sec.contains("<your", ignoreCase = true)) {
                return sec
            }
            return DEFAULT_CALL_WORKER_SECRET
        }

        val pushTokenCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

        fun getCachedFcmToken(context: Context): String {
            return try {
                val dialerToken = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
                    .getString("fcm_token", "") ?: ""
                if (dialerToken.isNotBlank()) return dialerToken
                context.getSharedPreferences("lks_prefs", Context.MODE_PRIVATE)
                    .getString("fcm_token", "") ?: ""
            } catch (_: Exception) { "" }
        }

        private val terminatedCallIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        fun markCallTerminated(callId: String) {
            if (callId.isNotBlank()) {
                terminatedCallIds.add(callId)
                com.example.util.LksIncomingRingtonePlayer.markCallHandled(callId)
                if (terminatedCallIds.size > 200) {
                    val iterator = terminatedCallIds.iterator()
                    var count = 0
                    while (iterator.hasNext() && count < 100) {
                        iterator.next()
                        iterator.remove()
                        count++
                    }
                }
            }
        }

        fun isCallTerminated(callId: String): Boolean {
            return callId.isNotBlank() && terminatedCallIds.contains(callId)
        }

        fun getInstance(context: Context): WebRtcEngine {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: WebRtcEngine(context.applicationContext).also { INSTANCE = it }
            }
        }
        
        fun getInstanceIfCreated(): WebRtcEngine? {
            return INSTANCE
        }
    }
}
