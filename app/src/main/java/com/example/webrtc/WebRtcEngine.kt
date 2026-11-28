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
    val packetLossPercent: Int = 0,
    val connectionStatusText: String = "Idle",
    val localVideoTrack: VideoTrack? = null,
    val remoteVideoTrack: VideoTrack? = null,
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

class WebRtcEngine private constructor(private val context: Context) {
    // ⚡ Dedicated HTTP/2 client for Cloudflare Worker push notifications (high concurrency, fast fail/retry)
    private val pushHttpClient = okhttp3.OkHttpClient.Builder()
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 12
        })
        .connectionPool(okhttp3.ConnectionPool(8, 5, java.util.concurrent.TimeUnit.MINUTES))
        .connectTimeout(3500, java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(4500, java.util.concurrent.TimeUnit.MILLISECONDS)
        .writeTimeout(3500, java.util.concurrent.TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // ⚡ Separate HTTP/2 client exclusively for Firestore REST reads/patches so push storms never stall signaling
    private val firestoreRestHttpClient = okhttp3.OkHttpClient.Builder()
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        })
        .connectionPool(okhttp3.ConnectionPool(8, 5, java.util.concurrent.TimeUnit.MINUTES))
        .connectTimeout(2200, java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(2500, java.util.concurrent.TimeUnit.MILLISECONDS)
        .writeTimeout(2500, java.util.concurrent.TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private fun encodePushSdp(sdp: String?): String? {
        if (sdp.isNullOrBlank()) return null
        if (sdp.length < 3400) return sdp
        return try {
            val bos = java.io.ByteArrayOutputStream()
            java.util.zip.GZIPOutputStream(bos).use { it.write(sdp.toByteArray(Charsets.UTF_8)) }
            val encoded = "GZ:" + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
            if (encoded.length < 3300) encoded else null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseCallDtoFromRestBody(callId: String, body: String): CallDto? {
        val fields = org.json.JSONObject(body).optJSONObject("fields") ?: return null
        fun str(k: String) = fields.optJSONObject(k)?.optString("stringValue")?.takeIf { it.isNotBlank() }
        fun num(k: String) = fields.optJSONObject(k)?.optString("integerValue")?.toLongOrNull() ?: 0L
        fun boolVal(k: String) = fields.optJSONObject(k)?.optBoolean("booleanValue", false) ?: false
        fun strList(k: String): List<String> {
            val vals = fields.optJSONObject(k)?.optJSONObject("arrayValue")?.optJSONArray("values") ?: return emptyList()
            return (0 until vals.length()).mapNotNull { i -> vals.optJSONObject(i)?.optString("stringValue")?.takeIf { it.isNotBlank() } }
        }
        val st = try { CallStatus.valueOf(str("status") ?: "IDLE") } catch (_: Exception) { CallStatus.IDLE }
        val ct = try { CallType.valueOf(str("callType") ?: "AUDIO") } catch (_: Exception) { CallType.AUDIO }
        val vUpgradeStatus = str("videoUpgradeStatus")?.let {
            try { com.example.data.model.VideoUpgradeStatus.valueOf(it) } catch (_: Exception) { null }
        }
        val dto = CallDto(
            callId = str("callId") ?: callId,
            callerNumber = str("callerNumber") ?: "",
            calleeNumber = str("calleeNumber") ?: "",
            callerName = str("callerName") ?: "",
            calleeName = str("calleeName") ?: "",
            callType = ct,
            status = st,
            offerSdp = str("offerSdp"),
            answerSdp = str("answerSdp"),
            videoUpgradeStatus = vUpgradeStatus,
            videoUpgradeRequestedBy = str("videoUpgradeRequestedBy"),
            isOnHold = boolVal("isOnHold") || boolVal("onHold"),
            heldBy = str("heldBy"),
            callerCandidates = strList("callerCandidates"),
            calleeCandidates = strList("calleeCandidates"),
            callerTuneTitle = str("callerTuneTitle"),
            callerTuneAudioBase64 = str("callerTuneAudioBase64"),
            callerTuneUrl = str("callerTuneUrl"),
            callerTuneStartMs = num("callerTuneStartMs"),
            callerTuneEndMs = num("callerTuneEndMs"),
            callerFcmToken = str("callerFcmToken") ?: "",
            callerWebToken = str("callerWebToken") ?: "",
            calleeFcmToken = str("calleeFcmToken") ?: "",
            calleeWebToken = str("calleeWebToken") ?: "",
            reason = str("reason"),
            iceRestartRequested = num("iceRestartRequested")
        )
        if (dto.callerNumber.isNotBlank()) {
            cacheIncomingCallMeta(
                callId = dto.callId,
                callerNumber = dto.callerNumber,
                callerName = dto.callerName,
                callType = dto.callType.name,
                callerFcmToken = dto.callerFcmToken,
                callerWebToken = dto.callerWebToken
            )
        }
        return dto
    }

    private fun fetchCallDocViaRest(callId: String): CallDto? {
        return try {
            val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/calls/$callId"
            val req = okhttp3.Request.Builder().url(url).get().build()
            firestoreRestHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                parseCallDtoFromRestBody(callId, body)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Non-blocking, immediately-cancellable async OkHttp REST read for `calls/{callId}`.
     * When the race coroutine is cancelled or times out, `call.cancel()` immediately aborts
     * the underlying socket in 0ms instead of blocking `coroutineScope` for readTimeout.
     */
    private suspend fun fetchCallDocViaRestSuspend(callId: String): CallDto? =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/calls/$callId"
            val req = okhttp3.Request.Builder().url(url).get().build()
            val call = firestoreRestHttpClient.newCall(req)
            cont.invokeOnCancellation {
                try { call.cancel() } catch (_: Exception) {}
            }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resume(null) {}
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val dto = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) null
                            else resp.body?.string()?.let { parseCallDtoFromRestBody(callId, it) }
                        }
                    } catch (_: Exception) {
                        null
                    }
                    if (cont.isActive) cont.resume(dto) {}
                }
            })
        }

    private val restPatchMutex = Mutex()
    private val latestCandidatePatchMap = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    private fun mergeAndPrioritizeCandidateLists(a: List<String>?, b: List<String>): List<String> {
        if (a.isNullOrEmpty()) return b
        return (a + b).distinct()
            .sortedBy { c ->
                when {
                    c.contains("typ relay") -> 0
                    c.contains("typ srflx") -> 1
                    else -> 2
                }
            }
            .take(15)
    }

    /**
     * Direct HTTPS REST PATCH to Firestore `calls/{callId}` with serialized execution
     * and union-based candidate-array coalescing so older/smaller candidate snapshots never overwrite newer relay candidates.
     */
    private fun patchCallDocViaRest(
        callId: String,
        stringFields: Map<String, String> = emptyMap(),
        longFields: Map<String, Long> = emptyMap(),
        listFields: Map<String, List<String>> = emptyMap()
    ) {
        if (callId.isBlank() || (stringFields.isEmpty() && longFields.isEmpty() && listFields.isEmpty())) return
        val isCandidateOnlyPatch = stringFields.isEmpty() && longFields.isEmpty() &&
            listFields.keys.all { it == "callerCandidates" || it == "calleeCandidates" }
        val snapshotLists = listFields.mapValues { it.value.toList() }
        if (snapshotLists.isNotEmpty()) {
            if (latestCandidatePatchMap.size > 100) latestCandidatePatchMap.clear()
            for ((k, list) in snapshotLists) {
                if (k == "callerCandidates" || k == "calleeCandidates") {
                    val mapKey = "$callId:$k"
                    latestCandidatePatchMap.compute(mapKey) { _, prev ->
                        mergeAndPrioritizeCandidateLists(prev, list)
                    }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            restPatchMutex.withLock {
                try {
                    val effectiveListFields = mutableMapOf<String, List<String>>()
                    for ((k, list) in snapshotLists) {
                        if (k == "callerCandidates" || k == "calleeCandidates") {
                            val latest = latestCandidatePatchMap["$callId:$k"] ?: list
                            // If this was a candidate-only patch and a newer superset was already patched, skip redundant patch
                            effectiveListFields[k] = latest
                        } else {
                            effectiveListFields[k] = list
                        }
                    }
                    if (isCandidateOnlyPatch && effectiveListFields.isEmpty()) return@withLock

                    val allKeys = mutableListOf<String>()
                    val fieldsObj = org.json.JSONObject()
                    for ((k, v) in stringFields) {
                        allKeys.add(k)
                        fieldsObj.put(k, org.json.JSONObject().put("stringValue", v))
                    }
                    for ((k, v) in longFields) {
                        allKeys.add(k)
                        fieldsObj.put(k, org.json.JSONObject().put("integerValue", v.toString()))
                    }
                    for ((k, list) in effectiveListFields) {
                        allKeys.add(k)
                        val arr = org.json.JSONArray()
                        for (item in list) {
                            arr.put(org.json.JSONObject().put("stringValue", item))
                        }
                        fieldsObj.put(k, org.json.JSONObject().put("arrayValue", org.json.JSONObject().put("values", arr)))
                    }
                    val maskQuery = allKeys.joinToString("&") { "updateMask.fieldPaths=${java.net.URLEncoder.encode(it, "UTF-8")}" }
                    val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/calls/$callId?$maskQuery"
                    val bodyJson = org.json.JSONObject().put("fields", fieldsObj).toString()
                    val req = okhttp3.Request.Builder()
                        .url(url)
                        .patch(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    firestoreRestHttpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            Log.d("WebRtcEngine", "⚡ REST PATCH succeeded for call $callId (fields=${allKeys.joinToString(",")})")
                        }
                    }
                } catch (e: Exception) {
                    Log.d("WebRtcEngine", "REST PATCH fallback non-fatal error for $callId: ${e.message}")
                }
            }
        }
    }

    /**
     * Races Firestore `Source.SERVER` against direct HTTPS REST (`fetchCallDocViaRestSuspend`)
     * on attempt 1, skipping stale local cache so SDP/status updates are never stalled.
     * Both branches are non-blocking and cancel immediately in 0ms when the winner finishes.
     */
    private suspend fun fetchCallDocRaceServerAndRest(
        callId: String,
        timeoutMs: Long = 1400L,
        isDesired: (CallDto) -> Boolean = { true }
    ): Pair<CallDto?, com.google.firebase.firestore.DocumentSnapshot?> = coroutineScope {
        val serverDeferred = async(Dispatchers.IO) {
            try {
                withTimeoutOrNull(timeoutMs) {
                    kotlinx.coroutines.suspendCancellableCoroutine<Pair<CallDto?, com.google.firebase.firestore.DocumentSnapshot?>?> { cont ->
                        firestore.collection("calls").document(callId)
                            .get(com.google.firebase.firestore.Source.SERVER)
                            .addOnSuccessListener { snap ->
                                if (cont.isActive) {
                                    val dto = if (snap != null && snap.exists()) {
                                        snap.toObject(CallDto::class.java)?.let {
                                            if (it.callId.isBlank()) it.copy(callId = snap.id.ifBlank { callId }) else it
                                        }
                                    } else null
                                    cont.resume(dto to snap) {}
                                }
                            }
                            .addOnFailureListener {
                                if (cont.isActive) cont.resume(null) {}
                            }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        }
        val restDeferred = async(Dispatchers.IO) {
            try {
                withTimeoutOrNull(timeoutMs) {
                    fetchCallDocViaRestSuspend(callId)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        }

        select {
            serverDeferred.onAwait { serverRes ->
                val serverDto = serverRes?.first
                if (serverDto != null && isDesired(serverDto)) {
                    restDeferred.cancel()
                    serverRes
                } else {
                    val restDto = restDeferred.await()
                    if (restDto != null && isDesired(restDto)) {
                        restDto to serverRes?.second
                    } else {
                        (serverDto ?: restDto) to serverRes?.second
                    }
                }
            }
            restDeferred.onAwait { restDto ->
                if (restDto != null && isDesired(restDto)) {
                    serverDeferred.cancel()
                    restDto to null
                } else {
                    val serverRes = serverDeferred.await()
                    val serverDto = serverRes?.first
                    if (serverDto != null && isDesired(serverDto)) {
                        serverRes
                    } else {
                        (restDto ?: serverDto) to serverRes?.second
                    }
                }
            }
        }
    }

    private fun fetchUserTuneViaRest(calleeNumber: String): com.example.util.CallerTuneInfo? {
        for (variant in com.example.util.ContactsHelper.generateNumberVariations(calleeNumber)) {
            try {
                val encodedId = java.net.URLEncoder.encode(variant, "UTF-8")
                val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/users/$encodedId"
                val req = okhttp3.Request.Builder().url(url).get().build()
                firestoreRestHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body?.string() ?: return@use
                    val fields = org.json.JSONObject(body).optJSONObject("fields") ?: return@use
                    fun str(k: String) = fields.optJSONObject(k)?.optString("stringValue") ?: ""
                    fun num(k: String) = fields.optJSONObject(k)?.optString("integerValue")?.toLongOrNull() ?: 0L
                    val title = str("callerTuneTitle")
                    val b64 = str("callerTuneAudioBase64")
                    val aUrl = str("callerTuneUrl")
                    if (title.isNotBlank() && (b64.isNotBlank() || aUrl.isNotBlank())) {
                        return com.example.util.CallerTuneInfo(
                            title = title,
                            artist = str("callerTuneArtist"),
                            audioUrl = aUrl,
                            audioBase64 = b64,
                            source = str("callerTuneSource").ifBlank { "LIBRARY" },
                            startMs = num("callerTuneStartMs"),
                            endMs = num("callerTuneEndMs")
                        )
                    }
                }
            } catch (_: Exception) {}
        }
        return null
    }

    fun prewarmPushSocket() {
        scope.launch(Dispatchers.IO) {
            try {
                val workerUrl = getEffectiveWorkerUrl()
                val req = okhttp3.Request.Builder()
                    .url(workerUrl)
                    .head()
                    .build()
                pushHttpClient.newCall(req).execute().close()
                Log.d("WebRtcEngine", "⚡ Pre-warmed push HTTP/2 socket to Cloudflare Worker")
            } catch (_: Exception) {}
        }
    }


    private enum class OfferPushPhase {
        IDLE,
        FALLBACK_SENT,
        OFFER_SENT
    }

    private enum class CameraSwitchPhase {
        IDLE,
        SWITCHING
    }

    /**
     * Explicit cohesive per-call signaling, SDP, and ICE candidate state container.
     * Replacing/resetting `callSession` atomically clears all per-call transient state.
     */
    private class ActiveCallSessionContext(
        @Volatile var sessionId: String? = null
    ) {
        @Volatile var hasProcessedOffer: Boolean = false
        @Volatile var hasProcessedAnswer: Boolean = false
        @Volatile var isDirectVideoCall: Boolean = false
        @Volatile var lastProcessedIceRestartTimestamp: Long = 0L
        @Volatile var prebuiltAnswerSdp: String? = null
        @Volatile var prebuiltCallId: String? = null
        @Volatile var preWarmedCallId: String? = null
        @Volatile var preWarmDone: Boolean = false
        @Volatile var cachedIncomingOfferSdp: String? = null
        @Volatile var lastLocalHoldToggleTime: Long = 0L
        val sentIceCandidateHashes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val processedCandidateStrings = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val localGatheredCandidates = java.util.concurrent.CopyOnWriteArrayList<String>()
        val queuedRemoteIceCandidates = mutableListOf<IceCandidate>()

        fun reset(newSessionId: String? = null) {
            sessionId = newSessionId
            hasProcessedOffer = false
            hasProcessedAnswer = false
            isDirectVideoCall = false
            lastProcessedIceRestartTimestamp = 0L
            prebuiltAnswerSdp = null
            prebuiltCallId = null
            preWarmedCallId = null
            preWarmDone = false
            cachedIncomingOfferSdp = null
            lastLocalHoldToggleTime = 0L
            sentIceCandidateHashes.clear()
            processedCandidateStrings.clear()
            localGatheredCandidates.clear()
            synchronized(queuedRemoteIceCandidates) {
                queuedRemoteIceCandidates.clear()
            }
        }
    }

    private val callSession = ActiveCallSessionContext()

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
                    putCallOnHold(isInterrupted, isCellularInterruption = isInterrupted)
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
    private var activeCallListener: ListenerRegistration? = null
    private var currentListeningCallId: String? = null
    private var iceCandidateListener: ListenerRegistration? = null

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
                    scope.launch {
                        val phone = myPhoneNumber.ifBlank { getEffectivePhoneNumber() }
                        if (phone.isNotBlank()) {
                            Log.d("WebRtcEngine", "🌐 Network available: refreshing incoming call listener & polling pending calls")
                            listenForIncomingCalls(phone)
                            pollPendingIncomingCalls(phone)
                        }
                        val activeCall = _state.value.activeCall
                        val st = _state.value.callStatus
                        if (activeCall != null && (st == CallStatus.CALLING || st == CallStatus.RINGING || st == CallStatus.ANSWERED)) {
                            listenToActiveCall(activeCall.callId, _state.value.isCaller)
                        }
                    }
                }
            })
        } catch (e: Exception) {
            globalNetworkCallbackRegistered = false
            Log.w("WebRtcEngine", "Failed to register global network recovery callback: ${e.message}")
        }
    }
    
    private data class IncomingCallerMeta(
        val callerNumber: String = "",
        val callerName: String = "",
        val callType: String = "AUDIO",
        val callerFcmToken: String = "",
        val callerWebToken: String = ""
    )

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

    private fun markCallAnsweredLocally(callId: String) {
        if (callId.isNotBlank()) {
            if (answeredOrFinishedCallIds.size > 200) answeredOrFinishedCallIds.clear()
            answeredOrFinishedCallIds.add(callId)
        }
    }

    /**
     * When a delayed/retry `incoming_call` or `call_offer` push arrives on the Callee device
     * AFTER the Callee has already answered the call, immediately re-send `call_answered`
     * (with answerSdp + prioritized TURN relay/srflx candidates) instead of sending a false `call_ringing`.
     */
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
            val pair = Pair(fcm, web)
            com.example.util.ContactsHelper.generateNumberVariations(cleanNum).forEach { pushTokenCache[it] = pair }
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

    private fun buildRtcConfiguration(servers: List<PeerConnection.IceServer>): PeerConnection.RTCConfiguration {
        return PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            iceCandidatePoolSize = 3
            pruneTurnPorts = true
        }
    }

    fun getIceServers(): List<PeerConnection.IceServer> = iceServers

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
        val parsed = Companion.fetchFreshIceServersFromWorker(context)
        if (!parsed.isNullOrEmpty()) {
            iceServers = parsed
            lastTurnWorkerRefreshTimeMs = System.currentTimeMillis()
            com.example.util.logging.LksLogger.event(
                "WEBRTC_ICE",
                "TURN_SERVERS_REFRESHED",
                mapOf("totalPools" to parsed.size)
            )
            withContext(Dispatchers.Main) {
                try {
                    val pc = peerConnection
                    val st = _state.value.callStatus
                    val hasActiveRelayAllocations = localGatheredCandidates.any { it.contains("typ relay") }
                    val isMidCallNegotiating = (st == CallStatus.CALLING || st == CallStatus.RINGING || st == CallStatus.ANSWERED) && hasActiveRelayAllocations
                    if (pc != null && pc.connectionState() != PeerConnection.PeerConnectionState.CLOSED && !isMidCallNegotiating) {
                        val updated = pc.setConfiguration(buildRtcConfiguration(parsed))
                        Log.i("WebRtcEngine", "⚡ Applied refreshed Cloudflare ICE servers (${parsed.size}) to PeerConnection: $updated")
                    } else if (isMidCallNegotiating) {
                        Log.d("WebRtcEngine", "🛡️ Cached refreshed Cloudflare ICE servers (${parsed.size}) for next call; preserved active mid-call TURN relay allocations")
                    }
                } catch (e: Exception) {
                    Log.w("WebRtcEngine", "Non-fatal setConfiguration error: ${e.message}")
                }
            }
            return@withContext parsed
        }
        return@withContext iceServers
    }

    /**
     * Fetch fresh TURN credentials from Cloudflare Worker when needed.
     * Credentials are valid for 24h; avoids spamming /turn-credentials multiple times
     * within the same call if already refreshed within the last 15 minutes.
     */
    private fun fetchIceServersAsync(onDone: () -> Unit) {
        val now = System.currentTimeMillis()
        val hasTurnConfigured = iceServers.any { server ->
            server.urls.any { it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true) }
        }
        if (hasTurnConfigured && (now - lastTurnWorkerRefreshTimeMs) in 1..(15 * 60 * 1000L)) {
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
        }
        scope.launch(Dispatchers.Default) {
            ensureWebRtcInitialized()
        }
        fetchIceServersAsync {}
    }

    private fun ensureWebRtcInitialized() {
        if (isWebRtcInitialized && peerConnectionFactory != null) return
        synchronized(webRtcInitLock) {
            if (isWebRtcInitialized && peerConnectionFactory != null) return
            initWebRtc()
            isWebRtcInitialized = (peerConnectionFactory != null)
        }
    }

    private fun initWebRtc() {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .setEnableInternalTracer(true)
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
            .setUseHardwareNoiseSuppressor(isNsSupported)      // Uses HW DSP when supported, falls back to WebRTC software NS cleanly
            .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseStereoInput(false)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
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
            .setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                override fun onWebRtcAudioTrackStart() {
                    Log.i("WebRtcEngine", "WebRTC AudioTrack started - reasserting route & injecting recording tap")
                    audioRouteManager.reassertCurrentRoute()
                    hookWebRtcAudioTrackPlayout()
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
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation2", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googDAEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl2", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression2", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAudioMirroring", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googJitterBufferFastAccelerate", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googJitterBufferMinDelayMs", "0"))
        }
        audioSource = peerConnectionFactory?.createAudioSource(audioConstraints)
        localAudioTrack = peerConnectionFactory?.createAudioTrack("ARDAMSa0", audioSource)
        val shouldEnable = (_state.value.callStatus == CallStatus.ANSWERED || _state.value.callStatus == CallStatus.CALLING)
        localAudioTrack?.setEnabled(shouldEnable && !_state.value.isMuted && !_state.value.isOnHold)
    }

    private fun createVideoTrack(startCaptureNow: Boolean = true) {
        if (peerConnectionFactory == null) return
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
        try {
            videoCapturer?.startCapture(1280, 720, 30)
            _state.value.localVideoTrack?.setEnabled(true)
        } catch (_: Exception) {}
    }

    private val mediaTeardownScope = CoroutineScope(
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "WebRtcTeardownThread").apply { isDaemon = true }
        }.asCoroutineDispatcher() + SupervisorJob()
    )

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
        val oldPc = peerConnection

        localAudioTrack = null
        audioSource = null
        videoCapturer = null
        videoSource = null
        surfaceTextureHelper = null
        peerConnection = null

        // Immediately clear video tracks from UI state so Compose detaches SurfaceViewRenderer sinks right away
        if (_state.value.localVideoTrack != null || _state.value.remoteVideoTrack != null) {
            _state.value = _state.value.copy(localVideoTrack = null, remoteVideoTrack = null)
        }

        try { oldAudioTrack?.setEnabled(false) } catch (_: Throwable) {}
        try { oldLocalVideoTrack?.setEnabled(false) } catch (_: Throwable) {}

        if (oldAudioTrack != null || oldAudioSource != null || oldLocalVideoTrack != null ||
            oldCapturer != null || oldVideoSource != null || oldSurfaceHelper != null || oldPc != null
        ) {
            mediaTeardownScope.launch {
                // Allow 90ms for Compose AndroidView onRelease to call removeSink(view) on Main thread
                // before native MediaStreamTrack / PeerConnection objects are disposed
                delay(90)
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
            try { audioDeviceModule?.setSpeakerMute(false) } catch (_: Exception) {}
            if (!_state.value.isMuted) {
                try { audioDeviceModule?.setMicrophoneMute(false) } catch (_: Exception) {}
            }
            localAudioTrack?.setEnabled(!_state.value.isMuted && !_state.value.isOnHold)
            val receivers = peerConnection?.receivers ?: emptyList()
            for (receiver in receivers) {
                val track = receiver.track()
                if (track is AudioTrack) {
                    track.setEnabled(true)
                    track.setVolume(1.0)
                    Log.i("WebRtcEngine", "🔊 Unmuted remote AudioTrack: ${track.id()} to volume 1.0")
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
     * Unmutes immediately (0ms) and re-asserts at 120ms and 400ms to override any delayed OEM AudioHAL transition.
     */
    private fun scheduleZeroDelayPostAnswerAudioVerification(callId: String) {
        unmuteAllAudioTracks()
        scope.launch(Dispatchers.Main) {
            for (waitMs in longArrayOf(120L, 400L)) {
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

    fun cacheIncomingOffer(callId: String, offerSdp: String) {
        if (callId.isNotBlank() && offerSdp.isNotBlank()) {
            cachedIncomingOfferSdp = offerSdp
            val cur = _state.value.activeCall
            if (cur?.callId == callId) {
                _state.value = _state.value.copy(
                    activeCall = cur.copy(offerSdp = offerSdp)
                )
                if (_state.value.callStatus == CallStatus.ANSWERED && !hasProcessedOffer) {
                    Log.i("WebRtcEngine", "⚡ cacheIncomingOffer: call is already answered, immediately processing offer SDP (<0ms)")
                    processOfferSdpIfAvailable()
                }
            }
            Log.i("WebRtcEngine", "⚡ In-band push SDP offer pre-cached in RAM (<0ms setup) for $callId (${offerSdp.length} chars)")
        }
    }

    /**
     * Triggered immediately when high-priority FCM 'call_answered' push arrives.
     * Bypasses any stalled gRPC listener on mobile data and connects the call in <200ms.
     */
    /**
     * Triggered immediately when high-priority FCM 'call_ringing' push arrives.
     * Informs the caller that the callee's device is physically ringing right now.
     */
    fun onCallRingingFromPush(
        callId: String,
        pushTuneTitle: String? = null,
        pushTuneUrl: String? = null,
        pushTuneStartMs: Long = 0L
    ) {
        val currentCall = _state.value.activeCall
        if (currentCall == null || currentCall.callId != callId) return
        if (_state.value.isCaller && _state.value.callStatus == CallStatus.CALLING) {
            Log.i("WebRtcEngine", "⚡ High-priority FCM 'call_ringing' received: callee phone is ringing right now! (tune=$pushTuneTitle)")
            com.example.util.logging.LksLogger.event("CALL_ENGINE", "CALLEE_RINGING_ACK", mapOf("callId" to callId))
            val resolvedTune = pushTuneTitle?.ifBlank { null } ?: currentCall.callerTuneTitle
            val resolvedUrl = pushTuneUrl?.ifBlank { null } ?: currentCall.callerTuneUrl
            val resolvedStart = if (pushTuneStartMs > 0) pushTuneStartMs else currentCall.callerTuneStartMs

            _state.value = _state.value.copy(
                callStatus = CallStatus.RINGING,
                connectionStatusText = "Ringing...",
                activeCall = currentCall.copy(
                    status = CallStatus.RINGING,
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
        if (!answerSdp.isNullOrBlank() && !hasProcessedAnswer && pcForAnswer != null) {
            Log.i("WebRtcEngine", "⚡ Fast-path answer: processing in-band push answerSdp immediately (<0ms)")
            hasProcessedAnswer = true
            val updatedCall = currentCall.copy(status = CallStatus.ANSWERED, answerSdp = answerSdp)
            _state.value = _state.value.copy(activeCall = updatedCall)
            val sessionDescription = SessionDescription(SessionDescription.Type.ANSWER, answerSdp)
            pcForAnswer.setRemoteDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    Log.i("WebRtcEngine", "⚡ Remote answer SDP set directly from push payload successfully!")
                    drainQueuedRemoteIceCandidates()
                    scheduleZeroDelayPostAnswerAudioVerification(callId)
                    if (isDirectVideoCall) {
                        _state.value = _state.value.copy(
                            callType = CallType.VIDEO,
                            activeCall = _state.value.activeCall?.copy(callType = CallType.VIDEO)
                        )
                    }
                    // ⚡ Caller -> Callee reverse candidate push:
                    // Immediately send caller's gathered TURN relay candidates to callee via FCM
                    // (callee on Wi-Fi has fast Firestore, but cellular caller's candidates must arrive fast)
                    scope.launch(Dispatchers.IO) {
                        val callerRelayCands = localGatheredCandidates.filter { it.contains("typ relay") }
                        if (callerRelayCands.isNotEmpty()) {
                            val candsStr = callerRelayCands.joinToString(";;;")
                            val callId = currentCall.callId
                            val calleeNum = currentCall.calleeNumber
                            val tFcm = currentCall.calleeFcmToken.ifBlank { pushTokenCache[calleeNum]?.first ?: "" }
                            val tWeb = currentCall.calleeWebToken.ifBlank { pushTokenCache[calleeNum]?.second ?: "" }
                            Log.i("WebRtcEngine", "⚡ Pushing ${callerRelayCands.size} caller TURN relay candidates to callee via FCM")
                            if (calleeNum.isNotBlank()) {
                                val myPhoneNum = getEffectivePhoneNumber()
                                triggerPushNotification(
                                    calleeNumber = calleeNum,
                                    callerName = myPhoneNum,
                                    callerNumber = myPhoneNum,
                                    callType = currentCall.callType.name,
                                    callId = callId,
                                    type = "call_candidates",
                                    explicitFcmToken = tFcm,
                                    explicitWebToken = tWeb,
                                    candidates = candsStr
                                )
                            }
                        }
                        // Also watch for new TURN relay candidates gathered after answer (cellular may be slower)
                        val alreadySent = localGatheredCandidates.toMutableSet()
                        val watchEnd = System.currentTimeMillis() + 8000L
                        while (System.currentTimeMillis() < watchEnd && !isCallTerminated(currentCall.callId)) {
                            delay(150)
                            val newRelay = localGatheredCandidates.filter { it.contains("typ relay") && !alreadySent.contains(it) }
                            if (newRelay.isNotEmpty()) {
                                alreadySent.addAll(newRelay)
                                val newCandsStr = newRelay.joinToString(";;;")
                                val calleeNum2 = _state.value.activeCall?.calleeNumber ?: currentCall.calleeNumber
                                val tFcm2 = pushTokenCache[calleeNum2]?.first ?: ""
                                val tWeb2 = pushTokenCache[calleeNum2]?.second ?: ""
                                Log.i("WebRtcEngine", "⚡ Pushing ${newRelay.size} new caller TURN relay candidates to callee via FCM")
                                if (calleeNum2.isNotBlank()) {
                                    triggerPushNotification(
                                        calleeNumber = calleeNum2,
                                        callerName = myPhoneNumber,
                                        callerNumber = myPhoneNumber,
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
                    Log.w("WebRtcEngine", "Failed to set remote answer from push ($error) - will fallback to Firestore")
                }
            }, sessionDescription)
            // Note: Do NOT return early. Launch background candidate sync to ingest any Cloudflare TURN relay candidates uploaded after initial push
        }

        // Aggressively race Source.SERVER + REST fallback from attempt 1 (skipping stale local cache)
        // Continues polling even after answerSdp is applied if the initial push only had local host candidates,
        // until TURN relay/srflx calleeCandidates arrive or ICE connects.
        scope.launch(Dispatchers.IO) {
            for (attempt in 1..60) {
                val hasRemoteRelayOrSrflx = processedCandidateStrings.any { it.contains("typ relay") || it.contains("typ srflx") }
                if ((hasProcessedAnswer && (isPeerOrIceConnected() || hasRemoteRelayOrSrflx)) || isCallTerminated(callId)) break
                try {
                    val (call, doc) = fetchCallDocRaceServerAndRest(
                        callId = callId,
                        timeoutMs = 1800L
                    ) { dto ->
                        val hasRelayOrSrflxInDoc = dto.calleeCandidates.any { it.contains("typ relay") || it.contains("typ srflx") }
                        (!dto.answerSdp.isNullOrBlank() && (!hasProcessedAnswer || hasRelayOrSrflxInDoc)) ||
                            dto.status == CallStatus.ENDED ||
                            dto.status == CallStatus.DECLINED ||
                            dto.status == CallStatus.MISSED
                    }
                    if (call != null) {
                        withContext(Dispatchers.Main) {
                            handleCallDocumentUpdate(call, doc, isCaller = true)
                        }
                        val hasRelayOrSrflxNow = call.calleeCandidates.any { it.contains("typ relay") || it.contains("typ srflx") } ||
                            processedCandidateStrings.any { it.contains("typ relay") || it.contains("typ srflx") }
                        if (!call.answerSdp.isNullOrBlank() && (isPeerOrIceConnected() || hasRelayOrSrflxNow)) {
                            Log.i("WebRtcEngine", "⚡ Retrieved answerSdp + relay/srflx candidates on attempt $attempt via push flow (server/REST race)")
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
                delay(if (attempt <= 10) 120L else 250L)
            }
        }
    }

    private fun isPeerOrIceConnected(): Boolean {
        val pc = peerConnection ?: return false
        return pc.connectionState() == PeerConnection.PeerConnectionState.CONNECTED ||
            pc.iceConnectionState() == PeerConnection.IceConnectionState.CONNECTED ||
            pc.iceConnectionState() == PeerConnection.IceConnectionState.COMPLETED
    }

    private var coalescedCandidateSyncJob: Job? = null
    private val sentPushCandidatesByCall = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    private fun getSentPushCandidatesSet(callId: String): MutableSet<String> {
        if (sentPushCandidatesByCall.size > 50) sentPushCandidatesByCall.clear()
        return sentPushCandidatesByCall.getOrPut(callId) {
            java.util.concurrent.ConcurrentHashMap.newKeySet()
        }
    }

    /**
     * Coalesces rapid ICE candidate gathering bursts (e.g., 5 srflx + 2 relay candidates within 84ms)
     * into a single batched Firestore `arrayUnion`, a single REST PATCH, and a single batched FCM push.
     * Eliminates the 14+ concurrent HTTP request storm that previously choked cellular uplink.
     */
    private fun scheduleCoalescedCandidateSync(callId: String, isCaller: Boolean) {
        coalescedCandidateSyncJob?.cancel()
        coalescedCandidateSyncJob = scope.launch(Dispatchers.IO) {
            delay(85L)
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
                if (pc.senders.none { it.track()?.kind() == "video" }) {
                    try {
                        pc.addTrack(vTrack, listOf("ARDAMS"))
                    } catch (e: Exception) {
                        Log.w("WebRtcEngine", "Failed to attach video track to pre-warmed PC: ${e.message}")
                    }
                }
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
            Log.i("WebRtcEngine", "⚡ Reusing pre-warmed PeerConnection + ICE/TURN pool for $callId")
            preWarmedCallId = null
            preWarmDone = false
            ensureMediaTracksAttachedForAnswer(existingPc, callType)
        } else {
            preWarmedCallId = null
            preWarmDone = false
            createPeerConnection(isCaller = false, callId = callId, isPreWarm = false)
        }
    }

    private fun createPeerConnection(isCaller: Boolean, callId: String, isPreWarm: Boolean = false) {
        ensureCachedIceServersLoaded()
        ensureWebRtcInitialized()
        // Industry Standard: Guarantee complete cleanup of any previous native connection/tracks
        unregisterNetworkHandoffCallback()
        cleanupMediaAndPeerConnection()
        preWarmedCallId = if (isPreWarm) callId else null

        val rtcConfig = buildRtcConfiguration(iceServers)
        
        peerConnection = peerConnectionFactory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                if (_state.value.activeCall?.callId != callId) return
                Log.d("WebRtcEngine", "onConnectionChange: $newState (callId=$callId)")
                if (newState == PeerConnection.PeerConnectionState.CONNECTED) {
                    reconnectJob?.cancel()
                    reconnectJob = null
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
                    }
                } else if (newState == PeerConnection.PeerConnectionState.FAILED) {
                    // Do NOT immediately drop the call on PeerConnectionState.FAILED:
                    // allow onIceConnectionChange(FAILED) to run triggerSeamlessIceRestart() and its 20s recovery window!
                    Log.w("WebRtcEngine", "PeerConnectionState=FAILED for $callId — delegating to seamless ICE restart recovery")
                    triggerSeamlessIceRestart(callId, isCaller)
                }
            }
            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                if (_state.value.activeCall?.callId != callId) return
                Log.d("WebRtcEngine", "onIceConnectionChange: $newState (callId=$callId)")
                when (newState) {
                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                        reconnectJob?.cancel()
                        reconnectJob = null
                        com.example.util.logging.LksLogger.event(
                            "WEBRTC_ICE",
                            "ICE_CONNECTED",
                            mapOf("callId" to callId, "state" to newState.name, "isCaller" to isCaller)
                        )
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
                        }
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        com.example.util.logging.LksLogger.event(
                            "WEBRTC_ICE",
                            "ICE_DISCONNECTED_RECOVERING",
                            mapOf("callId" to callId, "isCaller" to isCaller)
                        )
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
                                    Log.i("WebRtcEngine", "ICE DISCONNECTED for 3.5s ── triggering proactive ICE restart")
                                    triggerSeamlessIceRestart(callId, isCaller)
                                }
                                delay(21500)
                                if (_state.value.activeCall?.callId == callId &&
                                    _state.value.callStatus == CallStatus.ANSWERED &&
                                    peerConnection?.iceConnectionState() != PeerConnection.IceConnectionState.CONNECTED &&
                                    peerConnection?.iceConnectionState() != PeerConnection.IceConnectionState.COMPLETED) {
                                    Log.w("WebRtcEngine", "ICE DISCONNECTED 25s timeout — ending call")
                                    endCallInternalLocal(CallStatus.ENDED)
                                }
                            }
                        }
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        com.example.util.logging.LksLogger.errorEvent(
                            subsystem = "WEBRTC_ICE",
                            errorName = "ICE_CONNECTION_FAILED_RESTARTING",
                            details = mapOf("callId" to callId, "isCaller" to isCaller, "localCandidates" to localGatheredCandidates.size),
                            autoUploadToCloud = true
                        )
                        if (_state.value.callStatus == CallStatus.ANSWERED) {
                            _state.value = _state.value.copy(connectionStatusText = "Connection Failed • Retrying...")
                        }
                        triggerSeamlessIceRestart(callId, isCaller)
                        if (reconnectJob == null || reconnectJob?.isActive == false) {
                            reconnectJob = scope.launch {
                                delay(20000)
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
            override fun onDataChannel(dataChannel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                val track = receiver?.track()
                scope.launch {
                    val shouldEnable = _state.value.callStatus == CallStatus.ANSWERED
                    val isPcConnectedNow = isPeerOrIceConnected()
                    if (shouldEnable) {
                        _state.value = _state.value.copy(
                            connectionStatusText = if (isPcConnectedNow) "Connected" else "Connecting audio..."
                        )
                    }
                    if (track is VideoTrack) {
                        videoUpgradeWatchdogJob?.cancel()
                        videoUpgradeWatchdogJob = null
                        _state.value = _state.value.copy(
                            remoteVideoTrack = track,
                            callType = CallType.VIDEO,
                            connectionStatusText = if (isPcConnectedNow) "Connected" else "Connecting audio..."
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
        })

        if (!isPreWarm) {
            if (_state.value.callType == CallType.VIDEO) {
                val startCapture = isCaller || _state.value.callStatus == CallStatus.ANSWERED
                createVideoTrack(startCaptureNow = startCapture)
                _state.value.localVideoTrack?.let {
                    peerConnection?.addTrack(it, listOf("ARDAMS"))
                }
            }

            createAudioTrack()
            localAudioTrack?.let {
                peerConnection?.addTrack(it, listOf("ARDAMS"))
            }
        } else {
            Log.i("WebRtcEngine", "🛡️ Pre-warm PeerConnection created for $callId (iceCandidatePoolSize=3, audio/remoteSDP deferred until Answer)")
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
     * ⚡ Safe Ringing-Time Pre-Warm: Called during RINGING (via snapshot or FCM attachToCall).
     * Initializes WebRTC and creates the PeerConnection with `iceCandidatePoolSize = 3` and
     * `pruneTurnPorts = true` so STUN/Cloudflare TURN ports and DTLS certificates pre-allocate
     * while ringing, while keeping speaker muted and deferring audio tracks & setRemoteDescription
     * until Answer so Samsung/MIUI AudioPolicyService never hijacks the ringtone.
     */
    private fun preWarmForIncomingCall(call: com.example.data.model.CallDto) {
        val callId = call.callId
        if (callId.isBlank() || isCallTerminated(callId)) return
        if (_state.value.callStatus == CallStatus.ANSWERED) return
        if (preWarmedCallId == callId && peerConnection != null &&
            peerConnection?.connectionState() != PeerConnection.PeerConnectionState.CLOSED
        ) {
            return
        }
        scope.launch {
            withContext(Dispatchers.Default) {
                ensureCachedIceServersLoaded()
                ensureWebRtcInitialized()
            }
            if (isCallTerminated(callId) || _state.value.callStatus == CallStatus.ANSWERED) return@launch
            val curCall = _state.value.activeCall
            if (curCall != null && curCall.callId != callId) return@launch
            if (preWarmedCallId == callId && peerConnection != null &&
                peerConnection?.connectionState() != PeerConnection.PeerConnectionState.CLOSED
            ) {
                return@launch
            }
            try { audioDeviceModule?.setSpeakerMute(true) } catch (_: Exception) {}
            try { audioDeviceModule?.setMicrophoneMute(true) } catch (_: Exception) {}
            prebuiltAnswerSdp = null
            prebuiltCallId = null
            preWarmDone = true
            createPeerConnection(isCaller = false, callId = callId, isPreWarm = true)
        }
    }


    private fun preferOpusAndEnableFec(sdp: String): String {
        val lines = sdp.split("\r\n").toMutableList()
        var opusPayloadType: String? = null
        
        for (line in lines) {
            if (line.startsWith("a=rtpmap:") && line.contains("opus/48000", ignoreCase = true)) {
                opusPayloadType = line.substringAfter("a=rtpmap:").substringBefore(" ").trim()
                break
            }
        }
        
        if (opusPayloadType == null) return sdp
        
        var fmtpFound = false
        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("a=fmtp:$opusPayloadType")) {
                fmtpFound = true
                var newLine = line
                if (!newLine.contains("useinbandfec=")) newLine += ";useinbandfec=1"
                if (!newLine.contains("maxaveragebitrate=")) newLine += ";maxaveragebitrate=64000"
                if (!newLine.contains("minptime=")) newLine += ";minptime=10"
                if (!newLine.contains("maxptime=")) newLine += ";maxptime=20"
                if (!newLine.contains("usedtx=")) newLine += ";usedtx=1"
                if (!newLine.contains("stereo=")) newLine += ";stereo=0;sprop-stereo=0"
                if (!newLine.contains("cbr=")) newLine += ";cbr=0"
                lines[i] = newLine
                break
            }
        }
        
        if (!fmtpFound) {
            for (i in lines.indices) {
                if (lines[i].startsWith("a=rtpmap:$opusPayloadType")) {
                    lines.add(i + 1, "a=fmtp:$opusPayloadType minptime=10;useinbandfec=1;maxaveragebitrate=64000;usedtx=1;stereo=0;sprop-stereo=0;cbr=0")
                    break
                }
            }
        }
        
        return lines.joinToString("\r\n")
    }

    // ─── Network Handoff Watchdog (Seamless Wi-Fi <-> Cellular auto-reconnect) ───
    private var networkHandoffCallback: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastIceRestartTriggerMs: Long = 0L

    private fun triggerSeamlessIceRestart(callId: String, isCaller: Boolean) {
        val activeCall = _state.value.activeCall ?: return
        if (activeCall.callId != callId || isCallTerminated(callId)) return
        val now = System.currentTimeMillis()
        if (now - lastIceRestartTriggerMs < 1500L) return
        lastIceRestartTriggerMs = now

        scope.launch {
            if (isCaller) {
                try {
                    // Allow processing of the Callee's new ICE-restart answer SDP
                    hasProcessedAnswer = false
                    peerConnection?.restartIce()
                    val constraints = MediaConstraints().apply {
                        mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
                    }
                    peerConnection?.createOffer(object : SimpleSdpObserver() {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            if (desc != null && _state.value.activeCall?.callId == callId) {
                                val tunedSdp = preferOpusAndEnableFec(desc.description)
                                val tunedDesc = SessionDescription(desc.type, tunedSdp)
                                peerConnection?.setLocalDescription(SimpleSdpObserver(), tunedDesc)
                                patchCallDocViaRest(
                                    callId = callId,
                                    stringFields = mapOf("offerSdp" to tunedSdp)
                                )
                                firestore.collection("calls").document(callId)
                                    .set(mapOf("offerSdp" to tunedSdp), com.google.firebase.firestore.SetOptions.merge())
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
                                Log.i("WebRtcEngine", "Caller uploaded & pushed ICE restart offerSdp for $callId")
                            }
                        }
                    }, constraints)
                } catch (e: Exception) {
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
                private var activeNet: android.net.Network? = null
                override fun onAvailable(network: android.net.Network) {
                    if (activeNet != null && activeNet != network && _state.value.callStatus == CallStatus.ANSWERED) {
                        val activeId = _state.value.activeCall?.callId
                        if (activeId != null) {
                            Log.i("WebRtcEngine", "Default network switch detected ($activeNet -> $network) ── initiating seamless ICE restart")
                            triggerSeamlessIceRestart(activeId, _state.value.isCaller)
                        }
                    }
                    activeNet = network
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

            // Industry Standard: Initial call document set with retry for network resilience
            firestore.collection("calls").document(newCall.callId).set(newCall)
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
            
            // ⚡ In-Band Push SDP Trigger (0ms setup): Embed local Offer SDP and gathered ICE candidates directly into FCM payload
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
                    val initialCandidates = localGatheredCandidates.take(6).joinToString(";;;").ifBlank { null }
                    val pushType = if (sendOfferPush) "call_offer" else "incoming_call"
                    Log.i("WebRtcEngine", "⚡ Dispatching ${if (offer != null) "in-band offer SDP" else "fallback"} push to callee $calleeNumber (type=$pushType)")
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

            // Safety fallback: Give createOffer up to 550ms to finish local SDP synthesis.
            // If device is under extreme CPU pressure and exceeds 550ms, wake the callee anyway.
            scope.launch {
                delay(550)
                sendPushToCallee(null)
            }

            
            prewarmPushSocket()
            com.example.services.ActiveCallService.start(context, newCall.callId, callType.name)
            headsetButtonManager.startListening()
            try {
                com.example.services.LksTelecomManager.reportOutgoingCall(context, newCall.callId, calleeName, calleeNumber, callType)
            } catch (_: Exception) {}
            configureAudio(callType)
            com.example.util.CallSoundEffectsManager.startConnectingTone(context)
            if (!calleeTuneTitle.isNullOrBlank() && (calleeTuneAudio.isNotBlank() || calleeTuneUrl.isNotBlank())) {
                com.example.util.CallSoundEffectsManager.prepareCallerTune(
                    context, calleeTuneAudio, calleeTuneUrl, calleeTuneTitle, calleeTuneStartMs
                )
            } else {
                resolveAndPrepareCalleeTune(calleeNumber)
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
                            timeoutMs = 1500L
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
            
            // Timeout logic: if it stays in CALLING (offline) for 15s, or RINGING (no answer) for 45s, hang up.
            scope.launch {
                delay(30000) // Wait 30 seconds for recipient device to wake up and acknowledge RINGING
                if (_state.value.callStatus == CallStatus.CALLING && _state.value.activeCall?.callId == newCall.callId) {
                    _state.value = _state.value.copy(connectionStatusText = "User Offline / Unavailable")
                    delay(2000)
                    if (_state.value.callStatus == CallStatus.CALLING && _state.value.activeCall?.callId == newCall.callId) endCall()
                    return@launch
                }
                
                // If it reached RINGING, give it another 45 seconds to answer
                delay(45000)
                if ((_state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING) && _state.value.activeCall?.callId == newCall.callId) {
                    _state.value = _state.value.copy(connectionStatusText = "No Answer")
                    delay(2000)
                    if ((_state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING) && _state.value.activeCall?.callId == newCall.callId) endCall()
                }
            }
            
            // Refresh TURN credentials in background for future calls / reconnects (non-blocking)
            fetchIceServersAsync {}

            // Create PeerConnection and generate Offer IMMEDIATELY using cached ICE servers (no network stall)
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
                        peerConnection?.setLocalDescription(SimpleSdpObserver(), tunedDesc)
                        val curActive = _state.value.activeCall
                        if (curActive?.callId == newCall.callId) {
                            _state.value = _state.value.copy(activeCall = curActive.copy(offerSdp = tunedSdp))
                        }
                        // ⚡ Fast HTTPS REST PATCH for offerSdp bypasses stalled cellular gRPC stream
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
                        // ⚡ In-Band Push Offer: Embed offerSdp in FCM push payload (<0ms setup on Callee side)
                        sendPushToCallee(tunedSdp)
                    }
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(p0: String?) {}
                override fun onSetFailure(p0: String?) {}
            }, constraints)

            listenToActiveCall(newCall.callId, isCaller = true)
            listenForIceCandidates(newCall.callId, isCaller = true)
        } finally {
            isInitiatingCall.set(false)
        }
    } // end initiateCall

    fun listenForIncomingCalls(phoneNumber: String) {
        if (phoneNumber.isBlank()) return
        myPhoneNumber = phoneNumber
        ensureGlobalNetworkRecovery()
        incomingListenerRetryJob?.cancel()
        incomingCallListener?.remove()

        val distinctVariations = com.example.util.ContactsHelper.generateNumberVariations(phoneNumber)

        incomingCallListener = firestore.collection("calls")
            .whereIn("calleeNumber", distinctVariations)
            .addSnapshotListener { snapshot, e ->
                if (e != null) {
                    Log.w("WebRtcEngine", "Incoming call snapshot listener error (${e.code}): ${e.message} — scheduling re-attach")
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
                Log.w("WebRtcEngine", "One-shot pending incoming call poll failed: ${e.message}")
            }
    }

    private fun handleIncomingCallsSnapshot(snapshot: com.google.firebase.firestore.QuerySnapshot?, phoneNumber: String) {
        val cleanDigits = phoneNumber.replace(Regex("[^0-9]"), "")
        val now = System.currentTimeMillis()
        val activeCalls = snapshot?.documents?.mapNotNull { doc ->
            doc.toObject(CallDto::class.java)?.let { if (it.callId.isBlank()) it.copy(callId = doc.id) else it }
        } ?: emptyList()

                // Auto-cleanup finished calls (>5 minutes old) from Firestore to keep DB lean & fast
                for (call in activeCalls) {
                    if ((call.status == CallStatus.ENDED || call.status == CallStatus.DECLINED || call.status == CallStatus.MISSED) && (now - call.createdAt > 300_000L)) {
                        deleteCallAndCandidates(call.callId)
                    }
                }

                if (seenCallIds.size > 200) {
                    seenCallIds.clear()
                }

                // If we are currently ringing/calling on a call that the caller ended/cancelled, end it immediately
                val currentActive = _state.value.activeCall
                if (currentActive != null && (_state.value.callStatus == CallStatus.RINGING || _state.value.callStatus == CallStatus.CALLING)) {
                    val activeDoc = snapshot?.documents?.find { it.id == currentActive.callId }
                    if (activeDoc != null) {
                        val statusStr = activeDoc.getString("status")
                        if (statusStr == CallStatus.ENDED.name || statusStr == CallStatus.DECLINED.name || statusStr == CallStatus.MISSED.name) {
                            Log.d("WebRtcEngine", "Incoming call was terminated by caller: ${currentActive.callId} ($statusStr)")
                            endCallInternalLocal(try { CallStatus.valueOf(statusStr) } catch (_: Exception) { CallStatus.MISSED })
                        }
                    }
                }

                // Filter for FRESH incoming calls (<120s old, clock-skew tolerant) not initiated by self
                val rawIncomingCall = activeCalls
                    .filter { (it.status == CallStatus.CALLING || it.status == CallStatus.RINGING) && (Math.abs(now - it.createdAt) <= 120_000L || it.createdAt == 0L) }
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

                // 1. Industry Standard: Call Glare / Collision Resolution (Both parties call each other simultaneously)
                if (incomingCall != null && currentActive != null && _state.value.callStatus == CallStatus.CALLING &&
                    com.example.util.ContactsHelper.numbersMatch(currentActive.calleeNumber, incomingCall.callerNumber) &&
                    !isCallTerminated(incomingCall.callId)
                ) {
                    Log.i("WebRtcEngine", "⚡ Call Glare detected: simultaneous calls between $myPhoneNumber and ${incomingCall.callerNumber}")
                    val myClean = myPhoneNumber.replace(Regex("[^0-9]"), "")
                    val peerClean = incomingCall.callerNumber.replace(Regex("[^0-9]"), "")
                    if (myClean > peerClean) {
                        // We WIN tie-breaker as Caller. Maintain our outgoing call and decline peer's incoming call.
                        Log.i("WebRtcEngine", "Glare resolved: We win as Caller. Continuing outgoing call ${currentActive.callId}")
                        markCallTerminated(incomingCall.callId)
                        firestore.collection("calls").document(incomingCall.callId).update("status", CallStatus.DECLINED.name)
                    } else {
                        // We YIELD tie-breaker as Callee. Cancel our outgoing call and answer peer's incoming call!
                        Log.i("WebRtcEngine", "Glare resolved: We yield as Callee. Cancelling outgoing call ${currentActive.callId} and answering ${incomingCall.callId}")
                        endCallInternalLocal(CallStatus.ENDED)
                        seenCallIds.add(incomingCall.callId)
                        attachToCall(
                            callId = incomingCall.callId,
                            autoAnswer = false,
                            callerName = incomingCall.callerName,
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

                // CRITICAL FIX: Guard on callStatus being IDLE/ENDED/DECLINED/MISSED or new incoming callId
                val isReadyForNewCall = _state.value.callStatus == CallStatus.IDLE ||
                    _state.value.callStatus == CallStatus.ENDED ||
                    _state.value.callStatus == CallStatus.DECLINED ||
                    _state.value.callStatus == CallStatus.MISSED ||
                    _state.value.activeCall == null ||
                    (incomingCall != null && _state.value.activeCall?.callId != incomingCall.callId)

                if (incomingCall != null && isReadyForNewCall && incomingCall.callId !in seenCallIds && !isCallAnsweredOrFinished(incomingCall.callId)) {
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
                        val myTune = com.example.services.CallMessagingService.resolveMyTune(context)
                        val ringUpdates = mutableMapOf<String, Any>("status" to CallStatus.RINGING.name)
                        if (myTune.isConfigured) {
                            ringUpdates["callerTuneTitle"] = myTune.title
                            if (myTune.audioBase64.isNotBlank()) ringUpdates["callerTuneAudioBase64"] = myTune.audioBase64
                            if (myTune.audioUrl.isNotBlank()) ringUpdates["callerTuneUrl"] = myTune.audioUrl
                            ringUpdates["callerTuneStartMs"] = myTune.startMs
                            ringUpdates["callerTuneEndMs"] = myTune.endMs
                        }
                        firestore.collection("calls").document(incomingCall.callId).update(ringUpdates)

                        val callerFcm = incomingCall.callerFcmToken.ifBlank { pushTokenCache[incomingCall.callerNumber]?.first ?: "" }
                        val callerWeb = incomingCall.callerWebToken.ifBlank { pushTokenCache[incomingCall.callerNumber]?.second ?: "" }
                        if (incomingCall.callerNumber.isNotBlank() && (callerFcm.isNotBlank() || callerWeb.isNotBlank())) {
                            sendRingingAckPush(
                                callerNumber = incomingCall.callerNumber,
                                callId = incomingCall.callId,
                                callerFcmToken = callerFcm,
                                callerWebToken = callerWeb,
                                callerTuneTitle = if (myTune.isConfigured) myTune.title else null,
                                callerTuneUrl = if (myTune.isConfigured && myTune.audioUrl.isNotBlank()) myTune.audioUrl else null,
                                callerTuneStartMs = if (myTune.isConfigured) myTune.startMs else 0L
                            )
                        }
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

                    listenToActiveCall(incomingCall.callId, isCaller = false)
                    listenForIceCandidates(incomingCall.callId, isCaller = false)

                    // Pre-warm: build answer SDP NOW during ringing so Accept tap is instant
                    prebuiltAnswerSdp = null
                    preWarmDone = false
                    preWarmForIncomingCall(incomingCall)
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

        fbMgr.recordCallStarted(
            callId = callId,
            direction = com.example.data.model.CallDirection.INCOMING,
            otherPartyNumber = optimisticCall.callerNumber,
            otherPartyName = optimisticCall.callerName,
            callType = type
        )

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.cancel(1001)
        com.example.util.LksIncomingRingtonePlayer.stop()
        com.example.util.CallSoundEffectsManager.stopRingbackTone()
        com.example.services.FloatingCallBubbleService.silenceRingtone(context)

        com.example.services.ActiveCallService.start(context, callId, type.name)
        headsetButtonManager.startListening()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try { com.example.services.LksConnectionService.setCallActive() } catch (_: Exception) {}
        }
        try { audioDeviceModule?.setSpeakerMute(false) } catch (_: Exception) {}
        try { audioDeviceModule?.setMicrophoneMute(_state.value.isMuted) } catch (_: Exception) {}
        configureAudio(type)

        // Reuse pre-warmed PeerConnection (or create right away) so it is ready the moment offerSdp is resolved
        reuseOrCreatePeerConnectionForAnswer(callId = callId, callType = type)
        scheduleZeroDelayPostAnswerAudioVerification(callId)
        if (type == CallType.VIDEO) {
            startVideoCaptureIfNeeded()
        }

        // Concurrently race Source.SERVER + REST fallback from attempt 1 to acquire offerSdp immediately
        val initialOffer = currentCall?.offerSdp ?: cachedIncomingOfferSdp
        if (!initialOffer.isNullOrBlank()) {
            _state.value = _state.value.copy(
                activeCall = _state.value.activeCall?.copy(offerSdp = initialOffer)
            )
            processOfferSdpIfAvailable()
        } else {
            scope.launch(Dispatchers.IO) {
                for (attempt in 1..80) {
                    if (hasProcessedOffer || isCallTerminated(callId) || _state.value.callStatus == CallStatus.ENDED || _state.value.callStatus == CallStatus.DECLINED) break
                    val currentMemOffer = _state.value.activeCall?.offerSdp ?: cachedIncomingOfferSdp
                    if (!currentMemOffer.isNullOrBlank()) {
                        cachedIncomingOfferSdp = currentMemOffer
                        Log.i("WebRtcEngine", "⚡ In-memory offerSdp ready in answerIncomingCall fetch for $callId -> processing SDP answer")
                        withContext(Dispatchers.Main) {
                            if (!isCallTerminated(callId) && !hasProcessedOffer) {
                                processOfferSdpIfAvailable()
                            }
                        }
                        break
                    }
                    try {
                        val (resolvedCall, _) = fetchCallDocRaceServerAndRest(
                            callId = callId,
                            timeoutMs = 1400L
                        ) { dto ->
                            !dto.offerSdp.isNullOrBlank() ||
                                dto.status == CallStatus.ENDED ||
                                dto.status == CallStatus.DECLINED ||
                                dto.status == CallStatus.MISSED
                        }
                        val docOffer = resolvedCall?.offerSdp
                        resolvedCall?.callerCandidates?.forEach { addCandidateDirect(it) }
                        if (!docOffer.isNullOrBlank()) {
                            cachedIncomingOfferSdp = docOffer
                            Log.i("WebRtcEngine", "⚡ Offer SDP retrieved via fast server/REST race (attempt $attempt) for $callId -> processing SDP answer")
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
                                        processOfferSdpIfAvailable()
                                    }
                                }
                            }
                            break
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.d("WebRtcEngine", "answerIncomingCall offer fetch attempt $attempt failed: ${e.message}")
                    }
                    delay(if (attempt <= 10) 100L else 200L)
                }
            }
        }
        if (isPcConnected && (timerJob == null || _state.value.callStartedAtMillis == 0L)) {
            startCallTimer()
        }
        registerNetworkHandoffCallback()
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
            prebuiltAnswerSdp = null
            preWarmDone = false
        }
        val resolvedCallerNum = resolveCallerNumberForCall(callId, callerNumber)
        val resolvedCallerNm = resolveCallerNameForCall(callId, callerName, resolvedCallerNum)
        val resolvedTypeStr = resolveCallTypeForCall(callId, callTypeStr)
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
            headsetButtonManager.startListening()
            listenToActiveCall(callId, isCaller = false)
            listenForIceCandidates(callId, isCaller = false)
            preWarmForIncomingCall(ringingCall)
        }

        // ⚡ Aggressive offerSdp & callerCandidates pre-fetch during ringing:
        // Runs concurrently while user hears the ringtone (3-5s).
        // Resolves offerSdp & caller TURN candidates in RAM BEFORE user taps answer — 0ms wait on pickup!
        if (incomingOfferFetchJob?.isActive == true && currentListeningCallId == callId) {
            Log.d("WebRtcEngine", "attachToCall: incomingOfferFetchJob already active for $callId - preserving")
        } else {
            incomingOfferFetchJob?.cancel()
            incomingOfferFetchJob = scope.launch(Dispatchers.IO) {
                for (attempt in 1..60) {
                    if (hasProcessedOffer || isCallTerminated(callId) || _state.value.callStatus == CallStatus.ENDED || _state.value.callStatus == CallStatus.DECLINED) break
                    val currentOffer = _state.value.activeCall?.offerSdp ?: cachedIncomingOfferSdp
                    if (!currentOffer.isNullOrBlank()) {
                        cachedIncomingOfferSdp = currentOffer
                        Log.i("WebRtcEngine", "⚡ Callee has offerSdp cached for $callId (attempt $attempt)")
                        if (_state.value.callStatus == CallStatus.ANSWERED && !hasProcessedOffer) {
                            withContext(Dispatchers.Main) { processOfferSdpIfAvailable() }
                        }
                        break
                    }
                    try {
                        val (snapCall, snap) = fetchCallDocRaceServerAndRest(
                            callId = callId,
                            timeoutMs = 1400L
                        ) { dto ->
                            !dto.offerSdp.isNullOrBlank() ||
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
                                    _state.value = _state.value.copy(
                                        activeCall = cur.copy(offerSdp = offer)
                                    )
                                    Log.i("WebRtcEngine", "⚡ Callee acquired offerSdp in background during ringing (attempt $attempt)")
                                    if (_state.value.callStatus == CallStatus.ANSWERED && !hasProcessedOffer) {
                                        processOfferSdpIfAvailable()
                                    }
                                }
                            }
                            break
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.d("WebRtcEngine", "Callee offer fetch attempt $attempt: ${e.message}")
                    }
                    delay(150)
                }
            }
        }

        firestore.collection("calls").document(callId).get().addOnSuccessListener { doc ->
            if (isCallTerminated(callId)) {
                Log.d("WebRtcEngine", "attachToCall doc callback: call $callId was terminated locally. Aborting.")
                return@addOnSuccessListener
            }
            if (_state.value.activeCall?.callId == callId && (_state.value.callStatus == CallStatus.ENDED || _state.value.callStatus == CallStatus.DECLINED)) {
                Log.d("WebRtcEngine", "attachToCall doc callback: call $callId was already ended/declined locally. Aborting.")
                return@addOnSuccessListener
            }
            val rawCall = doc.toObject(CallDto::class.java)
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
                        firestore.collection("calls").document(callId).update("status", CallStatus.RINGING.name)
                    }

                    _state.value = _state.value.copy(
                        activeCall = call.copy(status = resolvedStatus, offerSdp = mergedOffer),
                        callType = call.callType,
                        callStatus = resolvedStatus,
                        isCaller = false,
                        connectionStatusText = "Incoming Call"
                    )
                    headsetButtonManager.startListening()
                    listenToActiveCall(callId, isCaller = false)
                    listenForIceCandidates(callId, isCaller = false)
                    if (resolvedStatus == CallStatus.RINGING) {
                        preWarmForIncomingCall(call)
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

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.cancel(1001)
        com.example.util.LksIncomingRingtonePlayer.stop()
        com.example.util.CallSoundEffectsManager.stopRingbackTone()

        com.example.services.ActiveCallService.start(context, call.callId, call.callType.name)
        headsetButtonManager.startListening()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                com.example.services.LksConnectionService.setCallActive()
            } catch (_: Exception) {}
        }
        try { audioDeviceModule?.setSpeakerMute(false) } catch (_: Exception) {}
        try { audioDeviceModule?.setMicrophoneMute(_state.value.isMuted) } catch (_: Exception) {}
        configureAudio(call.callType)

        // ⚡ INSTANT PATH: Pre-warm completed during ringing — just write the answer SDP to Firestore.
        // This is a single Firestore write (~100ms) vs. the normal 5-8s SDP negotiation chain.
        val cachedAnswer = if (prebuiltCallId == call.callId) prebuiltAnswerSdp else null
        if (cachedAnswer != null && peerConnection != null) {
            Log.i("WebRtcEngine", "⚡ INSTANT ANSWER: using pre-warmed SDP for ${call.callId}")
            // Snapshot & clear pre-warm state for the next call
            prebuiltAnswerSdp = null
            prebuiltCallId = null
            preWarmDone = false

            val nowAnsweredAt = System.currentTimeMillis()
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
                        for (waitStep in 1..20) {
                            delay(150)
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
        } else {
            // 🔁 FALLBACK PATH: Pre-warm not ready (e.g. offer arrived late, or pre-warm failed).
            // Reset pre-warm flags so processOfferSdpIfAvailable() runs the full negotiation.
            Log.d("WebRtcEngine", "Pre-warm miss for ${call.callId} — falling back to standard SDP negotiation")
            prebuiltAnswerSdp = null
            prebuiltCallId = null
            preWarmDone = false
            hasProcessedOffer = false

            // ⚡ 0ms Fast-Ack to Caller:
            // Immediately dispatch high-priority `call_answered` push + HTTPS REST status=ANSWERED patch
            // BEFORE createPeerConnection / createAnswer (~600-850ms on Android hardware) so the Caller's screen
            // exits "Ringing..." and stops the caller tune in <120ms!
            // Then `processOfferSdpIfAvailable()` sends the second `call_answered` push with `answerSdp` + candidates.
            val nowAnsweredAt = System.currentTimeMillis()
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
                Log.i("WebRtcEngine", "⚡ Dispatched 0ms fast-ack call_answered push to caller ${call.callerNumber} while creating answer SDP")
            }

            reuseOrCreatePeerConnectionForAnswer(callId = call.callId, callType = call.callType)

            val offerToProcess = call.offerSdp ?: cachedIncomingOfferSdp ?: _state.value.activeCall?.offerSdp
            if (!offerToProcess.isNullOrBlank()) {
                Log.i("WebRtcEngine", "⚡ Fast-path answer: processing in-memory offerSdp immediately (<1ms)")
                val current = _state.value.activeCall
                if (current?.callId == call.callId) {
                    _state.value = _state.value.copy(
                        activeCall = current.copy(offerSdp = offerToProcess)
                    )
                }
                processOfferSdpIfAvailable()
            } else {
                Log.w("WebRtcEngine", "offerSdp not yet in memory at answer time — polling offer while caller already notified")
                try {
                    firestore.collection("calls").document(call.callId)
                        .set(mapOf("status" to CallStatus.ANSWERED.name, "answeredAt" to nowAnsweredAt), com.google.firebase.firestore.SetOptions.merge())
                } catch (_: Exception) {}
                scope.launch(Dispatchers.IO) {
                    for (attempt in 1..80) {
                        if (hasProcessedOffer || isCallTerminated(call.callId) || _state.value.callStatus == CallStatus.ENDED || _state.value.callStatus == CallStatus.DECLINED) break
                        val currentMemOffer = _state.value.activeCall?.offerSdp ?: cachedIncomingOfferSdp
                        if (!currentMemOffer.isNullOrBlank()) {
                            cachedIncomingOfferSdp = currentMemOffer
                            withContext(Dispatchers.Main) {
                                if (!isCallTerminated(call.callId) && !hasProcessedOffer) {
                                    processOfferSdpIfAvailable()
                                }
                            }
                            break
                        }
                        try {
                            val (snapCall, snap) = fetchCallDocRaceServerAndRest(
                                callId = call.callId,
                                timeoutMs = 1400L
                            ) { dto ->
                                !dto.offerSdp.isNullOrBlank() ||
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
                                        if (!hasProcessedOffer) {
                                            processOfferSdpIfAvailable()
                                        }
                                    }
                                }
                                break
                            }
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (_: Exception) {}
                        delay(if (attempt <= 10) 100L else 200L)
                    }
                }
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
        if (hasProcessedOffer && pc.remoteDescription?.description == offerSdp) return
        
        hasProcessedOffer = true
        Log.i("WebRtcEngine", "⚡ processOfferSdpIfAvailable: setting remote offer description")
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

                val isVideo = _state.value.callType == CallType.VIDEO || call.callType == CallType.VIDEO || isDirectVideoCall
                if (offerSdp.contains("m=video") && isVideo) {
                    isDirectVideoCall = true
                    if (_state.value.callType != CallType.VIDEO) {
                        _state.value = _state.value.copy(
                            callType = CallType.VIDEO,
                            activeCall = _state.value.activeCall?.copy(callType = CallType.VIDEO)
                        )
                    }
                    if (_state.value.localVideoTrack == null) {
                        createVideoTrack(startCaptureNow = true)
                    } else {
                        startVideoCaptureIfNeeded()
                    }
                    _state.value.localVideoTrack?.let { track ->
                        val alreadyAdded = pc.senders.any { it.track()?.kind() == "video" }
                        if (!alreadyAdded) {
                            try {
                                pc.addTrack(track, listOf("ARDAMS"))
                                Log.i("WebRtcEngine", "Added video track to PeerConnection before createAnswer")
                            } catch (e: Exception) {
                                Log.w("WebRtcEngine", "Failed to add video track before createAnswer: ${e.message}")
                            }
                        }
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
                                    scope.launch(Dispatchers.IO) {
                                        var waitedMs = 0L
                                        while (waitedMs < 120L &&
                                            localGatheredCandidates.none { it.contains("typ relay") || it.contains("typ srflx") } &&
                                            !isCallTerminated(call.callId)
                                        ) {
                                            delay(20L)
                                            waitedMs += 20L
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

                                        val sentSet = getSentPushCandidatesSet(call.callId)
                                        candidatesList.filter { it.contains("typ relay") || it.contains("typ srflx") }.forEach { sentSet.add(it) }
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
                                        // If initial answer push at t=120ms only had local host candidates, as soon as the first
                                        // TURN relay candidates arrive (~350ms), send an atomic `call_answered` push carrying BOTH
                                        // `answerSdp` and the prioritized TURN relay/srflx candidates!
                                        scope.launch(Dispatchers.IO) {
                                            val watchEnd = System.currentTimeMillis() + 8000L // watch for up to 8s
                                            while (System.currentTimeMillis() < watchEnd && !isCallTerminated(call.callId) && !isPeerOrIceConnected()) {
                                                delay(180)
                                                val hasRelayNow = localGatheredCandidates.any { it.contains("typ relay") }
                                                val newImportantCands = localGatheredCandidates.filter {
                                                    (it.contains("typ relay") || it.contains("typ srflx")) && sentSet.add(it)
                                                }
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
            }
        }, sessionDescription)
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
                val rawCall = snapshot.toObject(CallDto::class.java)
                val call = rawCall?.let { if (it.callId.isBlank()) it.copy(callId = snapshot.id.ifBlank { callId }) else it }
                if (call != null) {
                    if (call.callerNumber.isNotBlank() && (call.callerFcmToken.isNotBlank() || call.callerWebToken.isNotBlank())) {
                        pushTokenCache[call.callerNumber] = Pair(call.callerFcmToken, call.callerWebToken)
                    }
                    if (call.calleeNumber.isNotBlank() && (call.calleeFcmToken.isNotBlank() || call.calleeWebToken.isNotBlank())) {
                        pushTokenCache[call.calleeNumber] = Pair(call.calleeFcmToken, call.calleeWebToken)
                    }
                    handleCallDocumentUpdate(call, snapshot, isCaller)
                }
            }

        // Active server-side polling watchdog (350ms rapid polling):
        // Only run on caller (who waits for callee to answer and update answerSdp)
        // When on mobile data outside the house, cellular towers switch and gRPC stream can stall
        // without dropping TCP. Polling Source.SERVER at 350ms ensures that answer status
        // and answerSdp are detected immediately even if the snapshot listener hung!
        // Active server-side polling watchdog (250-350ms rapid polling):
        // Runs on BOTH Caller (waiting for answerSdp/status) and Callee (waiting for offerSdp/status)
        // When on mobile data, cellular towers switch and gRPC stream can stall
        // without dropping TCP. Polling Source.SERVER at 250-350ms ensures that answer status
        // and SDP are detected immediately even if the realtime snapshot listener hung!
        activeCallPollingJob?.cancel()
        activeCallPollingJob = scope.launch(Dispatchers.IO) {
            delay(150)
            while (isActive && (_state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING || _state.value.callStatus == CallStatus.ANSWERED)) {
                try {
                    val curStatus = _state.value.callStatus
                    val (serverCall, serverDoc) = fetchCallDocRaceServerAndRest(
                        callId = callId,
                        timeoutMs = 2200L
                    ) { dto ->
                        val isTerminal = dto.status == CallStatus.ENDED ||
                            dto.status == CallStatus.DECLINED ||
                            dto.status == CallStatus.MISSED
                        when {
                            isTerminal -> true
                            isCaller && !hasProcessedAnswer ->
                                !dto.answerSdp.isNullOrBlank() || dto.status == CallStatus.ANSWERED ||
                                    (curStatus == CallStatus.CALLING && dto.status == CallStatus.RINGING)
                            !isCaller && !hasProcessedOffer ->
                                !dto.offerSdp.isNullOrBlank()
                            else -> true
                        }
                    }
                    if (serverCall != null) {
                        if (serverCall.callerNumber.isNotBlank() && (serverCall.callerFcmToken.isNotBlank() || serverCall.callerWebToken.isNotBlank())) {
                            pushTokenCache[serverCall.callerNumber] = Pair(serverCall.callerFcmToken, serverCall.callerWebToken)
                        }
                        if (serverCall.calleeNumber.isNotBlank() && (serverCall.calleeFcmToken.isNotBlank() || serverCall.calleeWebToken.isNotBlank())) {
                            pushTokenCache[serverCall.calleeNumber] = Pair(serverCall.calleeFcmToken, serverCall.calleeWebToken)
                        }
                        val sStatus = serverCall.status
                        withContext(Dispatchers.Main) {
                            handleCallDocumentUpdate(serverCall, serverDoc, isCaller)
                        }
                        if (sStatus == CallStatus.ENDED || sStatus == CallStatus.DECLINED || sStatus == CallStatus.MISSED) {
                            break
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    Log.d("WebRtcEngine", "Active call polling error: ${e.message}")
                }
                val pollDelay = if (_state.value.callStatus == CallStatus.ANSWERED) 250L else 350L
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
        // ⚡ Priority Terminal Status Check: If call was ended remotely, hang up immediately!
        if (call.status == CallStatus.ENDED || call.status == CallStatus.DECLINED || call.status == CallStatus.MISSED) {
            activeCallPollingJob?.cancel()
            activeCallPollingJob = null
            Log.i("WebRtcEngine", "⚡ handleCallDocumentUpdate: call ${call.callId} remote status is ${call.status} (reason=${call.reason}) ── hanging up immediately!")
            markCallTerminated(call.callId)
            if (_state.value.callStatus != CallStatus.ENDED && _state.value.callStatus != CallStatus.DECLINED) {
                endCallInternalLocal(call.status, call.reason)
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
            if (!isCaller && _state.value.callStatus == CallStatus.ANSWERED) {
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
                    _state.value = _state.value.copy(
                        callStatus = CallStatus.RINGING,
                        connectionStatusText = "Ringing..."
                    )
                    // Trigger sound feedback ONLY ONCE upon the transition from CALLING to RINGING
                    if (!call.callerTuneTitle.isNullOrBlank()) {
                        if (_state.value.activeCallerTuneTitle != call.callerTuneTitle) {
                            _state.value = _state.value.copy(activeCallerTuneTitle = call.callerTuneTitle)
                            com.example.util.CallSoundEffectsManager.startCallerTune(context, call.callerTuneAudioBase64, call.callerTuneUrl, call.callerTuneTitle, call.callerTuneStartMs)
                        } else {
                            com.example.util.CallSoundEffectsManager.onCallRinging(context)
                        }
                    } else {
                        com.example.util.CallSoundEffectsManager.onCallRinging(context)
                    }
                } else if (_state.value.callStatus == CallStatus.RINGING &&
                    _state.value.activeCallerTuneTitle.isNullOrBlank() &&
                    !call.callerTuneTitle.isNullOrBlank() &&
                    (!call.callerTuneAudioBase64.isNullOrBlank() || !call.callerTuneUrl.isNullOrBlank())
                ) {
                    // Late-arriving caller tune metadata (when push ack lacked tune details): switch from beep to tune
                    _state.value = _state.value.copy(activeCallerTuneTitle = call.callerTuneTitle)
                    com.example.util.CallSoundEffectsManager.startCallerTune(context, call.callerTuneAudioBase64, call.callerTuneUrl, call.callerTuneTitle, call.callerTuneStartMs)
                }
            }

            // Video Upgrade Logic (explicit VideoUpgradePhase transition)
            val requesterNumber = call.videoUpgradeRequestedBy ?: snapshot?.getString("videoUpgradeRequestedBy")
            val myNumber = getEffectivePhoneNumber()
            val didIRequest = _state.value.videoUpgradePhase == VideoUpgradePhase.OUTGOING_REQUESTED || (!requesterNumber.isNullOrBlank() && (
                requesterNumber == myNumber ||
                requesterNumber.replace(Regex("[^0-9]"), "") == myNumber.replace(Regex("[^0-9]"), "")
            ))

            if (call.videoUpgradeStatus == com.example.data.model.VideoUpgradeStatus.REQUESTED && _state.value.callType == CallType.AUDIO && !isDirectVideoCall) {
                if (didIRequest) {
                    // I am the requester: NEVER show accept dialog to myself!
                    _state.value = _state.value.copy(
                        videoUpgradePhase = VideoUpgradePhase.OUTGOING_REQUESTED,
                        connectionStatusText = "Requesting video..."
                    )
                } else if (_state.value.videoUpgradePhase != VideoUpgradePhase.INCOMING_REQUESTED) {
                    // Remote party requested: show accept dialog only to recipient!
                    _state.value = _state.value.copy(
                        videoUpgradePhase = VideoUpgradePhase.INCOMING_REQUESTED
                    )
                }
            } else {
                if (call.videoUpgradeStatus == null || isDirectVideoCall) {
                    _state.value = _state.value.copy(videoUpgradePhase = VideoUpgradePhase.NONE)
                } else if (_state.value.videoUpgradePhase == VideoUpgradePhase.INCOMING_REQUESTED) {
                    _state.value = _state.value.copy(videoUpgradePhase = VideoUpgradePhase.NONE)
                }
            }

            if (call.videoUpgradeStatus == com.example.data.model.VideoUpgradeStatus.ACCEPTED && _state.value.callType == CallType.AUDIO) {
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
                }
            }

            // Fallback: If remote callType reverted to AUDIO while local is still in VIDEO
            if (call.callType == CallType.AUDIO && _state.value.callType == CallType.VIDEO &&
                call.videoUpgradeStatus != com.example.data.model.VideoUpgradeStatus.REQUESTED &&
                call.videoUpgradeStatus != com.example.data.model.VideoUpgradeStatus.ACCEPTED &&
                !isDirectVideoCall) {
                Log.i("WebRtcEngine", "Remote callType is AUDIO while local is VIDEO -> reverting to AUDIO")
                revertToAudioCall("Switched to Audio")
            }

            // ICE Restart Requested by Peer (e.g. mobile network dropped to No Service while on Wi-Fi)
            val iceRestartTs = snapshot?.getLong("iceRestartRequested") ?: 0L
            if (isCaller && iceRestartTs > lastProcessedIceRestartTimestamp && _state.value.callStatus == CallStatus.ANSWERED) {
                lastProcessedIceRestartTimestamp = iceRestartTs
                Log.i("WebRtcEngine", "Peer requested ICE restart ($iceRestartTs) — initiating IceRestart as caller")
                triggerSeamlessIceRestart(call.callId, isCaller = true)
            }

            if (isCaller && (call.status == CallStatus.ANSWERED || !call.answerSdp.isNullOrBlank()) && _state.value.callStatus != CallStatus.ANSWERED) {
                com.example.util.CallSoundEffectsManager.stopRingbackTone()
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
                unmuteAllAudioTracks()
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

            if (isCaller && !call.answerSdp.isNullOrBlank() && (!hasProcessedAnswer || call.answerSdp != oldCall?.answerSdp)) {
                com.example.util.CallSoundEffectsManager.stopRingbackTone()
                val sigState = peerConnection?.signalingState()
                if (sigState == PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                    hasProcessedAnswer = true
                    val sessionDescription = SessionDescription(SessionDescription.Type.ANSWER, call.answerSdp)
                    peerConnection?.setRemoteDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            Log.i("WebRtcEngine", "Remote answer SDP set successfully")
                            drainQueuedRemoteIceCandidates()
                            unmuteAllAudioTracks()
                            if (isDirectVideoCall) {
                                _state.value = _state.value.copy(
                                    callType = CallType.VIDEO,
                                    activeCall = _state.value.activeCall?.copy(callType = CallType.VIDEO)
                                )
                            }
                        }
                        override fun onSetFailure(error: String?) {
                            Log.e("WebRtcEngine", "Failed to set remote answer: $error")
                            hasProcessedAnswer = false
                        }
                    }, sessionDescription)
                } else if (sigState == PeerConnection.SignalingState.STABLE) {
                    hasProcessedAnswer = true
                    Log.i("WebRtcEngine", "PeerConnection already STABLE with remote answer applied")
                    if (isDirectVideoCall) {
                        _state.value = _state.value.copy(
                            callType = CallType.VIDEO,
                            activeCall = _state.value.activeCall?.copy(callType = CallType.VIDEO)
                        )
                    }
                } else {
                    Log.w("WebRtcEngine", "Deferring setRemoteDescription until HAVE_LOCAL_OFFER (current state=$sigState)")
                }
                val isPcConnectedNow = isPeerOrIceConnected()
                _state.value = _state.value.copy(
                    callStatus = CallStatus.ANSWERED,
                    connectionStatusText = if (isPcConnectedNow) "Connected" else "Connecting audio...",
                    callType = if (isDirectVideoCall) CallType.VIDEO else _state.value.callType,
                    activeCall = if (isDirectVideoCall) (_state.value.activeCall ?: call).copy(callType = CallType.VIDEO) else (_state.value.activeCall ?: call)
                )
                unmuteAllAudioTracks()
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
            if (!isCaller && offerCheck != null && (!hasProcessedOffer || offerCheck != oldCall?.offerSdp)) {
                if (_state.value.callStatus == CallStatus.ANSWERED) {
                    processOfferSdpIfAvailable()
                }
            }

            // ⚡ Fast Candidate Ingestion from main Call document (zero-latency across mobile cellular NAT)
            val remoteCandidates = if (isCaller) call.calleeCandidates else call.callerCandidates
            for (candStr in remoteCandidates) {
                addCandidateDirect(candStr)
            }

            // Hold State synchronization (guarded by 2.5s cooldown after local hold/resume tap to prevent stale polling snapshots from reverting local resume)
            val remoteHold = snapshot?.getBoolean("isOnHold") == true || snapshot?.getBoolean("onHold") == true || call.isOnHold
            val heldBy = snapshot?.getString("heldBy") ?: call.heldBy ?: ""
            val myPhone = getEffectivePhoneNumber()
            val isHeldByMe = heldBy.isNotBlank() && (heldBy == myPhone || com.example.util.ContactsHelper.numbersMatch(heldBy, myPhone))
            val isWithinLocalHoldCooldown = (System.currentTimeMillis() - lastLocalHoldToggleTime) < 2500L
            val resolvedHoldPhase = when {
                !remoteHold -> CallHoldPhase.ACTIVE
                isHeldByMe && _state.value.holdPhase == CallHoldPhase.CELLULAR_HOLD -> CallHoldPhase.CELLULAR_HOLD
                isHeldByMe -> CallHoldPhase.LOCAL_HOLD
                else -> CallHoldPhase.REMOTE_HOLD
            }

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
                    com.example.util.CallSoundEffectsManager.playUnholdTone(context)
                    _state.value.localVideoTrack?.setEnabled(_state.value.isCameraOn)
                    unmuteAllAudioTracks()
                }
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
        if (currentCall?.callType == CallType.VIDEO || isDirectVideoCall) {
            Log.w("WebRtcEngine", "requestVideoUpgrade skipped: call is already VIDEO")
            return
        }
        val callId = currentCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (callId.isBlank()) {
            Log.w("WebRtcEngine", "Cannot request video upgrade: callId is blank!")
            return
        }
        val myNumber = getEffectivePhoneNumber()
        _state.value = _state.value.copy(
            videoUpgradePhase = VideoUpgradePhase.OUTGOING_REQUESTED,
            connectionStatusText = "Requesting video..."
        )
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
        _state.value = _state.value.copy(videoUpgradePhase = VideoUpgradePhase.ACCEPTED)
        try {
            firestore.collection("calls").document(callId)
                .update("videoUpgradeStatus", com.example.data.model.VideoUpgradeStatus.ACCEPTED.name)
                .addOnFailureListener { e ->
                    Log.w("WebRtcEngine", "Failed to update videoUpgradeStatus: ${e.message}")
                }
        } catch (e: Exception) {
            Log.e("WebRtcEngine", "Exception in acceptVideoUpgrade: ${e.message}", e)
        }
    }

    fun declineVideoUpgrade() {
        val currentCall = _state.value.activeCall
        val callId = currentCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (callId.isBlank()) {
            Log.w("WebRtcEngine", "Cannot decline video upgrade: callId is blank!")
            return
        }
        _state.value = _state.value.copy(videoUpgradePhase = VideoUpgradePhase.DECLINED)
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
        if (_state.value.callType != CallType.VIDEO) return
        Log.i("WebRtcEngine", "reverting to audio call: reason=$reason")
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

        // 4. Update Firestore so peer device immediately knows to revert to AUDIO
        val callId = currentCall?.callId?.takeIf { it.isNotBlank() } ?: activeCallSessionId ?: ""
        if (callId.isNotBlank()) {
            try {
                firestore.collection("calls").document(callId).update(
                    "callType", CallType.AUDIO.name,
                    "videoUpgradeStatus", null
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
        
        // 1. Create and add local video track safely
        try {
            createVideoTrack(startCaptureNow = true)
            _state.value.localVideoTrack?.let { track ->
                try {
                    peerConnection?.addTrack(track, listOf("ARDAMS"))
                } catch (e: Exception) {
                    Log.w("WebRtcEngine", "peerConnection.addTrack for video failed: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e("WebRtcEngine", "Failed to create/add local video track: ${e.message}", e)
        }
        
        // 2. Update UI state to video
        _state.value = _state.value.copy(
            callType = CallType.VIDEO,
            isCameraOn = true,
            connectionStatusText = "Connecting Video..."
        )
        if (_state.value.selectedAudioDevice != AudioDeviceType.BLUETOOTH && _state.value.selectedAudioDevice != AudioDeviceType.WIRED_HEADSET) {
            selectAudioDeviceType(AudioDeviceType.SPEAKERPHONE)
        }
        
        // 3. Start 10-second watchdog timer: If remote video is not received within 10s, auto-revert to audio!
        videoUpgradeWatchdogJob?.cancel()
        videoUpgradeWatchdogJob = scope.launch {
            delay(10000)
            if (_state.value.callType == CallType.VIDEO && _state.value.remoteVideoTrack == null && _state.value.callStatus == CallStatus.ANSWERED) {
                Log.w("WebRtcEngine", "Video renegotiation watchdog timed out after 10s — safely reverting to audio")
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

        // 4. Caller creates new offer for renegotiation
        if (isCaller) {
            val constraints = MediaConstraints()
            constraints.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            constraints.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
            
            try {
                peerConnection?.createOffer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        if (desc != null) {
                            val tunedSdp = preferOpusAndEnableFec(desc.description)
                            val tunedDesc = SessionDescription(desc.type, tunedSdp)
                            peerConnection?.setLocalDescription(SimpleSdpObserver(), tunedDesc)
                            try {
                                firestore.collection("calls").document(callId)
                                    .update(
                                        "offerSdp", tunedSdp,
                                        "callType", CallType.VIDEO.name
                                    )
                            } catch (_: Exception) {}
                        }
                    }
                    override fun onCreateFailure(error: String?) {
                        Log.e("WebRtcEngine", "createOffer for video renegotiation failed: $error")
                    }
                }, constraints)
            } catch (e: Exception) {
                Log.e("WebRtcEngine", "Failed to create offer for video upgrade: ${e.message}", e)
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
                val elapsed = ((System.currentTimeMillis() - startMillis) / 1000).toInt().coerceAtLeast(0)
                _state.value = _state.value.copy(callDurationSeconds = elapsed)
                if (elapsed % 2 == 0) {
                    monitorCallQuality()
                }
                delay(1000)
            }
        }
    }

    private fun monitorCallQuality() {
        val pc = peerConnection ?: return
        try {
            pc.getStats(object : RTCStatsCollectorCallback {
                override fun onStatsDelivered(report: RTCStatsReport?) {
                    if (report == null) return
                    var rttMs = 80.0
                    var packetsLost = 0L
                    var packetsReceived = 0L

                    for (stat in report.statsMap.values) {
                        if (stat.type == "candidate-pair" && (stat.members["nominated"] == true || stat.members["state"] == "succeeded")) {
                            val currentRtt = stat.members["currentRoundTripTime"] as? Double
                            if (currentRtt != null) {
                                rttMs = currentRtt * 1000.0
                            }
                        }
                        if (stat.type == "inbound-rtp") {
                            val lost = (stat.members["packetsLost"] as? Number)?.toLong() ?: 0L
                            val received = (stat.members["packetsReceived"] as? Number)?.toLong() ?: 0L
                            packetsLost += lost
                            packetsReceived += received
                        }
                    }

                    val lossRate = if (packetsReceived > 0) (packetsLost.toDouble() / (packetsReceived + packetsLost)) * 100.0 else 0.0

                    val bars = when {
                        rttMs < 120.0 && lossRate < 2.0 -> 5
                        rttMs < 220.0 && lossRate < 5.0 -> 4
                        rttMs < 350.0 && lossRate < 10.0 -> 3
                        rttMs < 550.0 && lossRate < 20.0 -> 2
                        else -> 1
                    }

                    val prefix = if (_state.value.callType == CallType.VIDEO) "HD Video" else "HD Audio"
                    val badge = when {
                        bars >= 4 -> if (rttMs > 0) "$prefix • ${rttMs.toInt()}ms" else prefix
                        bars == 3 -> if (rttMs > 0) "Good • ${rttMs.toInt()}ms" else "Good"
                        bars == 2 -> "Fair Connection"
                        else -> "Weak Network"
                    }

                    scope.launch(Dispatchers.Main) {
                        if (_state.value.callStatus == CallStatus.ANSWERED) {
                            val oldBars = _state.value.networkQualityBars
                            _state.value = _state.value.copy(
                                networkQualityBars = bars,
                                callQualityBadge = badge,
                                roundTripTimeMs = rttMs.toInt(),
                                packetLossPercent = lossRate.toInt()
                            )
                            if (oldBars != bars && _state.value.callType == CallType.VIDEO) {
                                adaptVideoQuality(bars)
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
                val (maxBitrate, maxFps) = when (qualityBars) {
                    5 -> 2_000_000 to 30 // 2 Mbps, 30fps
                    4 -> 1_200_000 to 30 // 1.2 Mbps, 30fps
                    3 -> 800_000 to 24   // 800 Kbps, 24fps
                    2 -> 400_000 to 15   // 400 Kbps, 15fps
                    else -> 200_000 to 15 // 200 Kbps, 15fps
                }
                encoding.maxBitrateBps = maxBitrate
                encoding.maxFramerate = maxFps
                videoSender.parameters = params
                Log.d("WebRtcEngine", "Adaptive Video: quality=$qualityBars maxBitrate=$maxBitrate bps maxFps=$maxFps")
            }
        } catch (e: Exception) {
            Log.w("WebRtcEngine", "Failed to adapt video quality: ${e.message}")
        }
    }


    fun setMicrophoneMute(muted: Boolean) {
        if (_state.value.isMuted == muted) return
        if (!_state.value.isOnHold) {
            localAudioTrack?.setEnabled(!muted)
        }
        _state.value = _state.value.copy(isMuted = muted)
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

        val targetPhase = when {
            !onHold -> CallHoldPhase.ACTIVE
            isCellularInterruption -> CallHoldPhase.CELLULAR_HOLD
            else -> CallHoldPhase.LOCAL_HOLD
        }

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

        // 2. Mute or restore local and remote audio/video tracks
        if (onHold) {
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
            _state.value.localVideoTrack?.setEnabled(_state.value.isCameraOn)
            com.example.util.CallSoundEffectsManager.playUnholdTone(context)
            unmuteAllAudioTracks()
        }

        // 3. Sync hold state with Telecom Connection (Bluetooth Headsets, Smartwatches, Android Auto)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                com.example.services.LksConnectionService.setCallOnHold(onHold)
            } catch (_: Exception) {}
        }

        // 4. Sync hold state to Firestore so remote party sees it immediately
        signalingManager.updateHoldState(currentCall.callId, onHold, if (onHold) myNumber else null)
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
        _state.value = _state.value.copy(isCameraOn = newCameraOn)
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
        if (!callId.isNullOrBlank()) {
            markCallTerminated(callId)
            val isRingingOrCalling = _state.value.callStatus == CallStatus.CALLING || _state.value.callStatus == CallStatus.RINGING
            val endStatus = if (isRingingOrCalling) CallStatus.MISSED else CallStatus.ENDED
            
            firestore.collection("calls").document(callId).set(
                mapOf(
                    "status" to endStatus.name,
                    "endedAt" to System.currentTimeMillis()
                ),
                com.google.firebase.firestore.SetOptions.merge()
            ).addOnFailureListener {
                firestore.collection("calls").document(callId).update(
                    "status", endStatus.name,
                    "endedAt", System.currentTimeMillis()
                )
            }
            
            val currentPhone = getEffectivePhoneNumber()
            val isCaller = _state.value.isCaller || (call != null && currentPhone.isNotBlank() && (
                currentPhone == call.callerNumber ||
                currentPhone.replace(Regex("[^0-9]"), "") == call.callerNumber.replace(Regex("[^0-9]"), "")
            ))
            if (isCaller && endStatus == CallStatus.MISSED && call != null) {
                FirebaseManager.getInstance(context).logMissedCallForOfflineUser(
                    calleeNumber = call.calleeNumber,
                    callerNumber = call.callerNumber.ifBlank { getEffectivePhoneNumber() },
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
            } else if (call != null) {
                // When ending an active/connected call, notify other party via push so they don't lag
                val otherPartyNumber = if (isCaller) call.calleeNumber else call.callerNumber
                val currentName = FirebaseManager.getInstance(context).currentUser.value?.displayName ?: currentPhone
                val targetFcm = if (isCaller) call.calleeFcmToken else call.callerFcmToken
                val targetWeb = if (isCaller) call.calleeWebToken else call.callerWebToken
                if (otherPartyNumber.isNotBlank()) {
                    triggerPushNotification(
                        calleeNumber = otherPartyNumber,
                        callerName = currentName,
                        callerNumber = currentPhone,
                        callType = call.callType.name,
                        callId = callId,
                        type = "call_ended",
                        explicitFcmToken = targetFcm.ifBlank { pushTokenCache[otherPartyNumber]?.first },
                        explicitWebToken = targetWeb.ifBlank { pushTokenCache[otherPartyNumber]?.second }
                    )
                }
            }

            val callIdToDelete = callId
            scope.launch {
                delay(30000)
                deleteCallAndCandidates(callIdToDelete)
            }
        }
        endCallInternalLocal(CallStatus.ENDED, isLocalHangup = true)
    }

    fun declineCall(targetCallId: String? = null, targetCallerNumber: String? = null, reason: String? = null) {
        val call = _state.value.activeCall
        val callId = targetCallId?.takeIf { it.isNotBlank() } ?: call?.callId
        val callerNumber = targetCallerNumber?.takeIf { it.isNotBlank() } ?: call?.callerNumber ?: ""
        val callType = call?.callType ?: CallType.VIDEO

        if (!callId.isNullOrBlank()) {
            markCallTerminated(callId)
            
            // 1. Update Firestore immediately with merge so it never fails
            val declineMap = mutableMapOf<String, Any>(
                "status" to CallStatus.DECLINED.name,
                "endedAt" to System.currentTimeMillis()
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
                val targetFcm = call?.callerFcmToken ?: ""
                val targetWeb = call?.callerWebToken ?: ""
                triggerPushNotification(
                    calleeNumber = callerNumber,
                    callerName = currentName,
                    callerNumber = currentPhone,
                    callType = callType.name,
                    callId = callId,
                    type = "call_declined",
                    reason = reason,
                    explicitFcmToken = targetFcm.ifBlank { pushTokenCache[callerNumber]?.first },
                    explicitWebToken = targetWeb.ifBlank { pushTokenCache[callerNumber]?.second }
                )
            }

            val callIdToDelete = callId
            scope.launch {
                delay(30000)
                deleteCallAndCandidates(callIdToDelete)
            }
        }
        endCallInternalLocal(CallStatus.DECLINED, reason, isLocalHangup = true)
    }

    private fun deleteCallAndCandidates(callId: String) {
        signalingManager.deleteCallAndCandidates(callId)
    }

    /**
     * Forces the engine to end the call immediately when a 'cancel_call', 'missed_call',
     * 'call_declined', or 'call_ended' push notification is received.
     */
    fun forceEndCallFromPush(callId: String, status: CallStatus = CallStatus.MISSED, reason: String? = null) {
        markCallTerminated(callId)
        scope.launch {
            val activeCallId = _state.value.activeCall?.callId
            // Industry Standard: ONLY end the call if the push callId matches the active call.
            // Prevents stale pushes from a previous call killing a live call with a different person.
            if (activeCallId != null && activeCallId == callId) {
                Log.d("WebRtcEngine", "⚡ forceEndCallFromPush: ending active call $activeCallId for push $callId with status $status, reason $reason")
                endCallInternalLocal(status, reason)
            } else if (activeCallId == null && (currentListeningCallId == callId || _state.value.callStatus != CallStatus.IDLE)) {
                Log.d("WebRtcEngine", "⚡ forceEndCallFromPush: terminating unattached call (status=${_state.value.callStatus}) for push $callId")
                endCallInternalLocal(status, reason)
            } else {
                Log.w("WebRtcEngine", "forceEndCallFromPush: IGNORED stale push for $callId (active call is $activeCallId, status=${_state.value.callStatus})")
            }
        }
    }

    private fun endCallInternalLocal(status: CallStatus, reason: String? = null, isLocalHangup: Boolean = false) {
        val teardownEpoch = callEpoch.incrementAndGet()
        activeCallSessionId = null
        // Guard: prevent double-cleanup
        if (_state.value.callStatus == CallStatus.IDLE && status != CallStatus.IDLE) return
        com.example.util.logging.LksLogger.breadcrumb("CALL", "Ending call locally with status: $status (isLocal=$isLocalHangup)")
        
        lastInitiateCallTimestamp = 0L // Reset debounce so user can redial immediately

        val prevCall = _state.value.activeCall
        val prevIsCaller = _state.value.isCaller
        val prevDuration = _state.value.callDurationSeconds

        timerJob?.cancel()
        timerJob = null
        activeCallPollingJob?.cancel()
        activeCallPollingJob = null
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
        activeCallListener?.remove()
        activeCallListener = null
        currentListeningCallId = null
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
        try { com.example.util.CallSoundEffectsManager.resetAll() } catch (_: Throwable) {}
        try { audioRouteManager.resetAudioRouting() } catch (_: Throwable) {}
        try { audioDeviceModule?.setSpeakerMute(false) } catch (_: Throwable) {}
        try { audioDeviceModule?.setMicrophoneMute(false) } catch (_: Throwable) {}

        // Run remaining ringtone, service, and call log persistence asynchronously off the Main UI thread
        mediaTeardownScope.launch {
            if (callEpoch.get() == teardownEpoch) {
                try { com.example.util.LksIncomingRingtonePlayer.stop() } catch (_: Throwable) {}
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

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                try { com.example.services.LksConnectionService.disconnectCall() } catch (_: Throwable) {}
            }
            try { com.example.services.ActiveCallService.stop(context) } catch (_: Throwable) {}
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
        reason: String? = null
    ) {
        val distinctVariations = com.example.util.ContactsHelper.generateNumberVariations(calleeNumber)

        fun cacheTokens(fcm: String, web: String) {
            if (fcm.isNotBlank() || web.isNotBlank()) {
                val pair = Pair(fcm, web)
                distinctVariations.forEach { pushTokenCache[it] = pair }
            }
        }

        fun sendPush(fcmToken: String, webToken: String) {
            val workerUrl = getEffectiveWorkerUrl()
            val workerSecret = getEffectiveWorkerSecret()
            
            scope.launch(Dispatchers.IO) {
                try {
                    val myUser = com.example.data.repository.FirebaseManager.getInstance(context).currentUser.value
                    val myFcm = myUser?.fcmToken?.ifBlank { getCachedFcmToken(context) } ?: getCachedFcmToken(context)
                    val myWeb = myUser?.webToken ?: ""

                    val jsonObj = org.json.JSONObject().apply {
                        put("token", fcmToken)
                        put("webToken", webToken)
                        put("callerName", callerName)
                        put("callerNumber", callerNumber)
                        put("callType", callType)
                        put("callId", callId)
                        put("type", type)
                        if (!reason.isNullOrBlank()) {
                            put("reason", reason)
                        }
                        put("callerFcmToken", myFcm)
                        put("callerWebToken", myWeb)
                        encodePushSdp(offerSdp)?.let { put("offerSdp", it) }
                        encodePushSdp(answerSdp)?.let { put("answerSdp", it) }
                        if (!candidates.isNullOrBlank() && candidates.length < 1500) {
                            put("candidates", candidates)
                        }
                        if (!callerTuneTitle.isNullOrBlank()) {
                            put("callerTuneTitle", callerTuneTitle)
                        }
                        if (!callerTuneUrl.isNullOrBlank()) {
                            put("callerTuneUrl", callerTuneUrl)
                        }
                        if (callerTuneStartMs > 0L) {
                            put("callerTuneStartMs", callerTuneStartMs)
                        }
                        val myPic = myUser?.profilePictureUrl ?: ""
                        // NEVER send Base64 image strings in FCM payload (hard 4096-byte limit will reject push).
                        // Only send external HTTP/HTTPS image URLs.
                        if (myPic.isNotBlank() && (myPic.startsWith("http://") || myPic.startsWith("https://")) && myPic.length < 500) {
                            put("callerProfilePic", myPic)
                        }
                    }
                    val json = jsonObj.toString()
                    val mediaType = "application/json; charset=utf-8".toMediaType()
                    val body = json.toRequestBody(mediaType)
                    val criticalTypes = setOf("incoming_call", "call_offer", "call_ringing", "call_answered", "call_ended", "call_declined")
                    val maxAttempts = if (type in criticalTypes) 3 else 1
                    val retryDelays = longArrayOf(0L, 450L, 1100L)
                    var delivered = false
                    val isTerminalPush = type in setOf("call_ended", "call_declined", "missed_call", "cancel_call")

                    fun isPushObsoleteForAttempt(attemptIdx: Int): Boolean {
                        if (!isTerminalPush && isCallTerminated(callId)) return true
                        val cur = _state.value
                        val isActiveMatch = cur.activeCall?.callId == callId
                        return when (type) {
                            "incoming_call", "call_offer" -> {
                                // Stop retrying incoming_call once callee has already acknowledged RINGING or ANSWERED
                                attemptIdx > 0 && isActiveMatch && (
                                    cur.callStatus == CallStatus.RINGING ||
                                        cur.callStatus == CallStatus.ANSWERED ||
                                        hasProcessedAnswer
                                )
                            }
                            "call_ringing" -> {
                                // Never send or retry call_ringing if callee has already answered or finished the call
                                isCallAnsweredOrFinished(callId) || (isActiveMatch && cur.callStatus == CallStatus.ANSWERED)
                            }
                            "call_candidates" -> {
                                isActiveMatch && isPeerOrIceConnected()
                            }
                            else -> false
                        }
                    }

                    for (attempt in 0 until maxAttempts) {
                        if (retryDelays[attempt] > 0L) delay(retryDelays[attempt])
                        if (isPushObsoleteForAttempt(attempt)) {
                            android.util.Log.d("WebRtcEngine", "🛡️ Skipping obsolete push (type=$type, callId=$callId, attempt=${attempt + 1})")
                            break
                        }
                        try {
                            val request = okhttp3.Request.Builder()
                                .url(workerUrl)
                                .addHeader("Content-Type", "application/json")
                                .addHeader("X-Worker-Secret", workerSecret)
                                .post(body)
                                .build()

                            pushHttpClient.newCall(request).execute().use { response ->
                                val respBody = try { response.body?.string() ?: "" } catch (_: Exception) { "" }
                                android.util.Log.d("WebRtcEngine", "⚡ OkHttp Push Trigger Response: ${response.code} (type=$type, callId=$callId, attempt=${attempt + 1})")
                                if (response.isSuccessful && !respBody.contains("UNREGISTERED", ignoreCase = true) && !respBody.contains("Requested entity was not found", ignoreCase = true)) {
                                    delivered = true
                                } else if (respBody.contains("UNREGISTERED", ignoreCase = true) || respBody.contains("Requested entity was not found", ignoreCase = true)) {
                                    android.util.Log.w("WebRtcEngine", "Push token stale/unregistered for $calleeNumber; evicting cache")
                                    for (v in distinctVariations) pushTokenCache.remove(v)
                                }
                            }
                            if (delivered) break
                        } catch (uhe: java.net.UnknownHostException) {
                            android.util.Log.w("WebRtcEngine", "Push server host unreachable (attempt=${attempt + 1}): ${uhe.message}")
                        } catch (e: Exception) {
                            android.util.Log.w("WebRtcEngine", "Failed to trigger push (attempt=${attempt + 1}): ${e.message}")
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.w("WebRtcEngine", "Unexpected error preparing push: ${e.message}")
                }
            }
        }

        // 0. Fast path: If caller passed explicit tokens directly (0ms)
        if (!explicitFcmToken.isNullOrBlank() || !explicitWebToken.isNullOrBlank()) {
            val fcm = explicitFcmToken ?: ""
            val web = explicitWebToken ?: ""
            cacheTokens(fcm, web)
            sendPush(fcm, web)
            return
        }

        // 1. Check local in-memory pushTokenCache first (0ms)
        for (variant in distinctVariations) {
            val cached = pushTokenCache[variant]
            if (cached != null && (cached.first.isNotBlank() || cached.second.isNotBlank())) {
                Log.d("WebRtcEngine", "Push token found in pushTokenCache for $calleeNumber")
                sendPush(cached.first, cached.second)
                return
            }
        }

        // 2. Check in-memory registered users in FirebaseManager (0ms)
        val inMemoryUser = com.example.data.repository.FirebaseManager.getInstance(context).lookupUserByNumber(calleeNumber)
        if (inMemoryUser != null && (inMemoryUser.fcmToken.isNotBlank() || inMemoryUser.webToken.isNotBlank())) {
            Log.d("WebRtcEngine", "Push token found in FirebaseManager cache for $calleeNumber")
            cacheTokens(inMemoryUser.fcmToken, inMemoryUser.webToken)
            sendPush(inMemoryUser.fcmToken, inMemoryUser.webToken)
            return
        }

        // 3. Fallback to Firestore lookup if not found in memory
        fun tryDirectLookup(index: Int) {
            if (index >= distinctVariations.size) return
            val docId = distinctVariations[index]
            firestore.collection("users").document(docId).get().addOnSuccessListener { doc ->
                val fcmToken = doc.getString("fcmToken") ?: ""
                val webToken = doc.getString("webToken") ?: ""
                if (fcmToken.isNotEmpty() || webToken.isNotEmpty()) {
                    cacheTokens(fcmToken, webToken)
                    sendPush(fcmToken, webToken)
                } else {
                    tryDirectLookup(index + 1)
                }
            }.addOnFailureListener {
                tryDirectLookup(index + 1)
            }
        }

        firestore.collection("users").whereIn("phoneNumber", distinctVariations).get().addOnSuccessListener { querySnapshot ->
            val userDoc = querySnapshot.documents.firstOrNull { 
                !it.getString("fcmToken").isNullOrEmpty() || !it.getString("webToken").isNullOrEmpty() 
            }
            val fcmToken = userDoc?.getString("fcmToken") ?: ""
            val webToken = userDoc?.getString("webToken") ?: ""
            
            if (fcmToken.isNotEmpty() || webToken.isNotEmpty()) {
                cacheTokens(fcmToken, webToken)
                sendPush(fcmToken, webToken)
            } else {
                tryDirectLookup(0)
            }
        }.addOnFailureListener {
            tryDirectLookup(0)
        }
    }

    fun formatDuration(seconds: Int): String {
        val mins = seconds / 60
        val secs = seconds % 60
        return String.format("%02d:%02d", mins, secs)
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }

    companion object {
        @Volatile
        private var INSTANCE: WebRtcEngine? = null

        const val DEFAULT_CALL_WORKER_URL = "https://lks-dialer-call-notifier.subhojit.workers.dev/call"
        const val DEFAULT_CALL_WORKER_SECRET = "LKS_DIALER_EsA2u7uNJMiE0ZhbtRUnzs7tkZPe4WvJ"

        internal fun buildDefaultGlobalIceServers(): List<PeerConnection.IceServer> = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun3.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun4.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
            PeerConnection.IceServer.builder(
                listOf(
                    "turn:a.relay.metered.ca:80",
                    "turn:a.relay.metered.ca:80?transport=tcp",
                    "turn:a.relay.metered.ca:443",
                    "turn:a.relay.metered.ca:443?transport=tcp",
                    "turns:a.relay.metered.ca:443?transport=tcp"
                )
            ).setUsername("openrelayproject").setPassword("openrelayproject").createIceServer(),
            PeerConnection.IceServer.builder(
                listOf(
                    "turn:openrelay.metered.ca:80",
                    "turn:openrelay.metered.ca:443",
                    "turn:openrelay.metered.ca:443?transport=tcp",
                    "turns:openrelay.metered.ca:443?transport=tcp"
                )
            ).setUsername("openrelayproject").setPassword("openrelayproject").createIceServer()
        )

        internal fun parseIceServersFromJson(jsonStr: String): List<PeerConnection.IceServer>? {
            return try {
                val json = org.json.JSONObject(jsonStr)
                val serversJson = json.getJSONArray("iceServers")
                val servers = mutableListOf<PeerConnection.IceServer>()
                for (i in 0 until serversJson.length()) {
                    val s = serversJson.getJSONObject(i)
                    val urls = s.getJSONArray("urls")
                    val username = if (s.has("username")) s.getString("username") else null
                    val credential = if (s.has("credential")) s.getString("credential") else null
                    val urlList = mutableListOf<String>()
                    for (j in 0 until urls.length()) {
                        urlList.add(urls.getString(j))
                    }
                    if (urlList.isNotEmpty()) {
                        val builder = PeerConnection.IceServer.builder(urlList)
                        if (username != null) builder.setUsername(username)
                        if (credential != null) builder.setPassword(credential)
                        servers.add(builder.createIceServer())
                    }
                }
                if (servers.isEmpty()) return null
                // Return Cloudflare TURN + STUN alone when Cloudflare credentials succeed;
                // ensure at least STUN is present without appending openrelayproject fallback.
                val hasStun = servers.any { server ->
                    server.urls.any { it.startsWith("stun:", ignoreCase = true) }
                }
                if (hasStun) {
                    servers
                } else {
                    servers + listOf(
                        PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
                        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
                    )
                }
            } catch (_: Exception) {
                null
            }
        }

        internal fun saveCachedIceServers(context: Context, jsonStr: String) {
            try {
                val prefs = context.getSharedPreferences("lks_webrtc_cache", Context.MODE_PRIVATE)
                prefs.edit()
                    .putString("cached_ice_servers", jsonStr)
                    .putLong("cached_ice_servers_time", System.currentTimeMillis())
                    .apply()
            } catch (_: Exception) {}
        }

        internal fun loadCachedIceServers(context: Context): List<PeerConnection.IceServer>? {
            return try {
                val prefs = context.getSharedPreferences("lks_webrtc_cache", Context.MODE_PRIVATE)
                val jsonStr = prefs.getString("cached_ice_servers", null) ?: return null
                val time = prefs.getLong("cached_ice_servers_time", 0L)
                // Cache valid for 12 hours
                if (System.currentTimeMillis() - time > 12 * 60 * 60 * 1000L) return null
                parseIceServersFromJson(jsonStr)
            } catch (_: Exception) {
                null
            }
        }

        internal fun fetchFreshIceServersFromWorker(context: Context): List<PeerConnection.IceServer>? {
            var conn: java.net.HttpURLConnection? = null
            return try {
                val workerUrl = getEffectiveWorkerUrl()
                    .removeSuffix("/").let { if (it.endsWith("/call")) it.dropLast(5) else it }
                val url = java.net.URL("$workerUrl/turn-credentials")
                conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("X-Worker-Secret", getEffectiveWorkerSecret())
                    setRequestProperty("User-Agent", "LKS-Dialer-Android")
                    connectTimeout = 5000
                    readTimeout = 5000
                }
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().readText()
                    val parsed = parseIceServersFromJson(body)
                    if (!parsed.isNullOrEmpty()) {
                        saveCachedIceServers(context, body)
                        return parsed
                    }
                }
                null
            } catch (e: Exception) {
                com.example.util.logging.LksLogger.w("WebRtcEngine", "TURN fetch failed, using cached + global fallback TURN relays: ${e.message}")
                null
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }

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
