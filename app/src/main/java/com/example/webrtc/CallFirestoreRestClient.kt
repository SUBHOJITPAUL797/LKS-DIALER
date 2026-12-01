package com.example.webrtc

import android.util.Log
import com.example.data.model.CallDto
import com.example.data.model.CallStatus
import com.example.data.model.CallType
import com.example.data.model.VideoUpgradeStatus
import com.example.util.CallerTuneInfo
import com.example.util.ContactsHelper
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Direct HTTPS REST signaling client for Firestore `calls/{callId}` documents.
 * Races Firestore `Source.SERVER` against direct HTTPS REST reads and provides
 * union-based candidate coalescing for `patchCallDocViaRest` so slow cellular gRPC streams
 * never delay cross-network call setup or overwrite newer TURN relay candidates.
 */
internal class CallFirestoreRestClient(
    private val firestore: FirebaseFirestore,
    private val scope: CoroutineScope,
    private val onCallerMetaDiscovered: (
        callId: String,
        callerNumber: String,
        callerName: String,
        callType: String,
        callerFcmToken: String,
        callerWebToken: String
    ) -> Unit
) {
    private val httpClient = OkHttpClient.Builder()
        .dns(ResilientDns)
        .dispatcher(Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        })
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .connectTimeout(2200, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .writeTimeout(2500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val restPatchMutex = Mutex()
    private val latestCandidatePatchMap = ConcurrentHashMap<String, List<String>>()

    fun parseCallDtoFromRestBody(callId: String, body: String): CallDto? {
        val dto = parseCallDtoFromDocJson(callId, JSONObject(body)) ?: return null
        if (dto.callerNumber.isNotBlank()) {
            onCallerMetaDiscovered(
                dto.callId,
                dto.callerNumber,
                dto.callerName,
                dto.callType.name,
                dto.callerFcmToken,
                dto.callerWebToken
            )
        }
        return dto
    }

    fun queryPendingIncomingCallsViaRest(calleeVariations: List<String>): List<CallDto> {
        val cleanVars = calleeVariations.filter { it.isNotBlank() }.distinct().take(10)
        if (cleanVars.isEmpty()) return emptyList()
        return try {
            val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents:runQuery"
            val payload = buildIncomingCallRunQueryBody(cleanVars)
            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body?.string() ?: return emptyList()
                val docs = parseRunQueryCallDocs(body)
                for (dto in docs) {
                    if (dto.callerNumber.isNotBlank()) {
                        onCallerMetaDiscovered(
                            dto.callId,
                            dto.callerNumber,
                            dto.callerName,
                            dto.callType.name,
                            dto.callerFcmToken,
                            dto.callerWebToken
                        )
                    }
                }
                docs
            }
        } catch (e: Exception) {
            Log.d("WebRtcEngine", "REST incoming calls query error: ${e.message}")
            emptyList()
        }
    }

    companion object {
        internal fun parseCallDtoFromDocJson(fallbackCallId: String, docObj: JSONObject): CallDto? {
            val fields = docObj.optJSONObject("fields") ?: return null
            val docNameId = docObj.optString("name").substringAfterLast('/').takeIf { it.isNotBlank() }
            val resolvedFallbackId = fallbackCallId.ifBlank { docNameId ?: "" }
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
                try { VideoUpgradeStatus.valueOf(it) } catch (_: Exception) { null }
            }
            return CallDto(
                callId = str("callId") ?: resolvedFallbackId,
                callerNumber = str("callerNumber") ?: "",
                calleeNumber = str("calleeNumber") ?: "",
                callerName = str("callerName") ?: "",
                calleeName = str("calleeName") ?: "",
                callType = ct,
                status = st,
                createdAt = num("createdAt"),
                endedAt = num("endedAt"),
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
        }

        internal fun buildIncomingCallRunQueryBody(calleeVariations: List<String>): String {
            val cleanVars = calleeVariations.filter { it.isNotBlank() }.distinct().take(10)
            val inValues = JSONArray().apply {
                cleanVars.forEach { put(JSONObject().put("stringValue", it)) }
            }
            val query = JSONObject().put(
                "structuredQuery",
                JSONObject()
                    .put("from", JSONArray().put(JSONObject().put("collectionId", "calls")))
                    .put(
                        "where",
                        JSONObject().put(
                            "fieldFilter",
                            JSONObject()
                                .put("field", JSONObject().put("fieldPath", "calleeNumber"))
                                .put("op", "IN")
                                .put("value", JSONObject().put("arrayValue", JSONObject().put("values", inValues)))
                        )
                    )
            )
            return query.toString()
        }

        internal fun parseRunQueryCallDocs(body: String): List<CallDto> {
            if (body.isBlank()) return emptyList()
            val results = JSONArray(body)
            val out = mutableListOf<CallDto>()
            for (i in 0 until results.length()) {
                val docObj = results.optJSONObject(i)?.optJSONObject("document") ?: continue
                val docId = docObj.optString("name").substringAfterLast('/')
                val dto = parseCallDtoFromDocJson(docId, docObj) ?: continue
                out.add(dto)
            }
            return out
        }
    }

    fun fetchCallDocViaRest(callId: String): CallDto? {
        return try {
            val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/calls/$callId"
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                parseCallDtoFromRestBody(callId, body)
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun fetchCallDocViaRestSuspend(callId: String): CallDto? =
        suspendCancellableCoroutine { cont ->
            val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/calls/$callId"
            val req = Request.Builder().url(url).get().build()
            val call = httpClient.newCall(req)
            cont.invokeOnCancellation {
                try { call.cancel() } catch (_: Exception) {}
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null) {}
                }
                override fun onResponse(call: Call, response: Response) {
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

    fun patchCallDocViaRest(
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
                            effectiveListFields[k] = latest
                        } else {
                            effectiveListFields[k] = list
                        }
                    }
                    if (isCandidateOnlyPatch && effectiveListFields.isEmpty()) return@withLock

                    val allKeys = mutableListOf<String>()
                    val fieldsObj = JSONObject()
                    for ((k, v) in stringFields) {
                        allKeys.add(k)
                        fieldsObj.put(k, JSONObject().put("stringValue", v))
                    }
                    for ((k, v) in longFields) {
                        allKeys.add(k)
                        fieldsObj.put(k, JSONObject().put("integerValue", v.toString()))
                    }
                    for ((k, list) in effectiveListFields) {
                        allKeys.add(k)
                        val arr = JSONArray()
                        for (item in list) {
                            arr.put(JSONObject().put("stringValue", item))
                        }
                        fieldsObj.put(k, JSONObject().put("arrayValue", JSONObject().put("values", arr)))
                    }
                    val maskQuery = allKeys.joinToString("&") { "updateMask.fieldPaths=${URLEncoder.encode(it, "UTF-8")}" }
                    val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/calls/$callId?$maskQuery"
                    val bodyJson = JSONObject().put("fields", fieldsObj).toString()
                    val req = Request.Builder()
                        .url(url)
                        .patch(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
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

    suspend fun fetchCallDocRaceServerAndRest(
        callId: String,
        timeoutMs: Long = 1400L,
        isDesired: (CallDto) -> Boolean = { true }
    ): Pair<CallDto?, DocumentSnapshot?> = coroutineScope {
        val serverDeferred = async(Dispatchers.IO) {
            try {
                withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<Pair<CallDto?, DocumentSnapshot?>?> { cont ->
                        firestore.collection("calls").document(callId)
                            .get(Source.SERVER)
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

    fun fetchUserTuneViaRest(calleeNumber: String): CallerTuneInfo? {
        for (variant in ContactsHelper.generateNumberVariations(calleeNumber)) {
            try {
                val encodedId = URLEncoder.encode(variant, "UTF-8")
                val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/users/$encodedId"
                val req = Request.Builder().url(url).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body?.string() ?: return@use
                    val fields = JSONObject(body).optJSONObject("fields") ?: return@use
                    fun str(k: String) = fields.optJSONObject(k)?.optString("stringValue") ?: ""
                    fun num(k: String) = fields.optJSONObject(k)?.optString("integerValue")?.toLongOrNull() ?: 0L
                    val title = str("callerTuneTitle")
                    val b64 = str("callerTuneAudioBase64")
                    val aUrl = str("callerTuneUrl")
                    if (title.isNotBlank() && (b64.isNotBlank() || aUrl.isNotBlank())) {
                        return CallerTuneInfo(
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
}
