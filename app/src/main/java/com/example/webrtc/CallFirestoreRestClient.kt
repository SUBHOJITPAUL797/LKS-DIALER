package com.example.webrtc

import android.util.Log
import com.example.data.model.CallDto
import com.example.data.model.CallStatus
import com.example.data.model.CallType
import com.example.data.model.UserDto
import com.example.data.model.VideoUpgradeStatus
import com.example.util.CallerTuneInfo
import com.example.util.ContactsHelper
import com.example.util.logging.LksLogger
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
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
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
        .eventListenerFactory {
            object : EventListener() {
                override fun connectFailed(
                    call: Call,
                    inetSocketAddress: InetSocketAddress,
                    proxy: Proxy,
                    protocol: Protocol?,
                    ioe: IOException
                ) {
                    ResilientDns.markAddressUnhealthy(call.request().url.host, inetSocketAddress.address)
                }
            }
        }
        .dispatcher(Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        })
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .connectTimeout(2200, TimeUnit.MILLISECONDS)
        .readTimeout(4500, TimeUnit.MILLISECONDS)
        .writeTimeout(4000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val priorityPatchMutex = Mutex()
    private val candidatePatchMutex = Mutex()
    private val latestCandidatePatchMap = ConcurrentHashMap<String, List<String>>()
    @Volatile
    private var lastRestWarnMs: Long = 0L

    private fun logRestWarningThrottled(callId: String, msg: String, countTimeout: Boolean = false) {
        if (countTimeout && callId.isNotBlank()) {
            LksLogger.recordCallRestTimeout(callId)
        }
        val now = System.currentTimeMillis()
        if (now - lastRestWarnMs >= 2500L) {
            lastRestWarnMs = now
            Log.w("WebRtcEngine", msg)
        }
    }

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
            fun boolVal(k: String, defaultVal: Boolean = false) =
                fields.optJSONObject(k)?.optBoolean("booleanValue", defaultVal) ?: defaultVal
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
                preAnswerSdp = str("preAnswerSdp"),
                answerSdp = str("answerSdp"),
                videoUpgradeStatus = vUpgradeStatus,
                videoUpgradeRequestedBy = str("videoUpgradeRequestedBy"),
                isOnHold = boolVal("isOnHold") || boolVal("onHold"),
                heldBy = str("heldBy"),
                callerMuted = boolVal("callerMuted", false),
                calleeMuted = boolVal("calleeMuted", false),
                callerCameraOn = boolVal("callerCameraOn", true),
                calleeCameraOn = boolVal("calleeCameraOn", true),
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

        private val CALL_SIGNALING_FIELDS = listOf(
            "callId", "callerNumber", "calleeNumber", "callerName", "calleeName",
            "callType", "status", "createdAt", "endedAt", "offerSdp", "preAnswerSdp",
            "answerSdp", "videoUpgradeStatus", "videoUpgradeRequestedBy", "isOnHold",
            "onHold", "heldBy", "callerMuted", "calleeMuted", "callerCameraOn",
            "calleeCameraOn", "callerCandidates", "calleeCandidates", "callerTuneTitle",
            "callerTuneUrl", "callerTuneStartMs", "callerTuneEndMs", "callerFcmToken",
            "callerWebToken", "calleeFcmToken", "calleeWebToken", "reason", "iceRestartRequested"
        )

        internal val CALL_DOC_MASK_QUERY: String = CALL_SIGNALING_FIELDS.joinToString("&") {
            "mask.fieldPaths=$it"
        }

        internal fun buildIncomingCallRunQueryBody(calleeVariations: List<String>): String {
            val cleanVars = calleeVariations.filter { it.isNotBlank() }.distinct().take(10)
            val inValues = JSONArray().apply {
                cleanVars.forEach { put(JSONObject().put("stringValue", it)) }
            }
            val selectFields = JSONArray().apply {
                CALL_SIGNALING_FIELDS.forEach { fieldName ->
                    put(JSONObject().put("fieldPath", fieldName))
                }
            }
            val query = JSONObject().put(
                "structuredQuery",
                JSONObject()
                    .put("select", JSONObject().put("fields", selectFields))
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
                    .put("limit", 20)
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
        private val sharedUserRestHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(ResilientDns)
                .eventListenerFactory {
                    object : okhttp3.EventListener() {
                        override fun connectFailed(
                            call: okhttp3.Call,
                            inetSocketAddress: java.net.InetSocketAddress,
                            proxy: java.net.Proxy,
                            protocol: okhttp3.Protocol?,
                            ioe: java.io.IOException
                        ) {
                            ResilientDns.markAddressUnhealthy(call.request().url.host, inetSocketAddress.address)
                        }
                    }
                }
                .connectionPool(ConnectionPool(4, 3, TimeUnit.MINUTES))
                .connectTimeout(2000, TimeUnit.MILLISECONDS)
                .readTimeout(4000, TimeUnit.MILLISECONDS)
                .writeTimeout(4000, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        internal fun parseUserDtoFromDocJson(fallbackPhone: String, docObj: JSONObject): UserDto? {
            val fields = docObj.optJSONObject("fields") ?: return null
            val docNameId = docObj.optString("name").substringAfterLast('/').takeIf { it.isNotBlank() }
            val resolvedFallbackPhone = fallbackPhone.ifBlank { docNameId ?: "" }
            fun str(k: String) = fields.optJSONObject(k)?.optString("stringValue") ?: ""
            fun num(k: String) = fields.optJSONObject(k)?.optString("integerValue")?.toLongOrNull() ?: 0L
            fun boolVal(k: String, defaultVal: Boolean = false) =
                fields.optJSONObject(k)?.optBoolean("booleanValue", defaultVal) ?: defaultVal
            fun strList(k: String): List<String> {
                val vals = fields.optJSONObject(k)?.optJSONObject("arrayValue")?.optJSONArray("values") ?: return emptyList()
                return (0 until vals.length()).mapNotNull { i ->
                    vals.optJSONObject(i)?.optString("stringValue")?.takeIf { it.isNotBlank() }
                }
            }
            val phone = str("phoneNumber").ifBlank { resolvedFallbackPhone }
            if (phone.isBlank()) return null
            val isOnlineVal = if (fields.has("isOnline")) boolVal("isOnline", true) else boolVal("online", true)
            return UserDto(
                phoneNumber = phone,
                displayName = str("displayName"),
                profilePictureUrl = str("profilePictureUrl"),
                statusMessage = str("statusMessage").ifBlank { "Available on RB DIALER" },
                fcmToken = str("fcmToken"),
                webToken = str("webToken"),
                isOnline = isOnlineVal,
                online = isOnlineVal,
                lastSeen = num("lastSeen"),
                createdAt = num("createdAt"),
                privacyWhoCanCall = str("privacyWhoCanCall").ifBlank { "EVERYONE" },
                registeredDeviceId = str("registeredDeviceId"),
                hardwareFingerprint = str("hardwareFingerprint"),
                blockedNumbers = strList("blockedNumbers"),
                isDndEnabled = boolVal("isDndEnabled", false),
                publicKey = str("publicKey"),
                callerTuneTitle = str("callerTuneTitle"),
                callerTuneArtist = str("callerTuneArtist"),
                callerTuneUrl = str("callerTuneUrl"),
                callerTuneAudioBase64 = str("callerTuneAudioBase64"),
                callerTuneSource = str("callerTuneSource").ifBlank { "DEFAULT" },
                callerTuneStartMs = num("callerTuneStartMs"),
                callerTuneEndMs = num("callerTuneEndMs"),
                invalidatedFcmToken = str("invalidatedFcmToken"),
                fcmTokenInvalidatedAt = num("fcmTokenInvalidatedAt")
            )
        }

        internal fun buildUserDocRestPayload(user: UserDto, targetPhone: String = user.phoneNumber): Pair<String, List<String>> {
            val fieldsObj = JSONObject()
            val maskKeys = mutableListOf<String>()
            fun putStr(k: String, v: String, onlyIfNonBlank: Boolean = false) {
                if (onlyIfNonBlank && v.isBlank()) return
                maskKeys.add(k)
                fieldsObj.put(k, JSONObject().put("stringValue", v))
            }
            fun putLong(k: String, v: Long, onlyIfPositive: Boolean = false) {
                if (onlyIfPositive && v <= 0L) return
                maskKeys.add(k)
                fieldsObj.put(k, JSONObject().put("integerValue", v.toString()))
            }
            fun putBool(k: String, v: Boolean) {
                maskKeys.add(k)
                fieldsObj.put(k, JSONObject().put("booleanValue", v))
            }
            fun putStrList(k: String, list: List<String>) {
                maskKeys.add(k)
                val arr = JSONArray()
                list.forEach { item -> arr.put(JSONObject().put("stringValue", item)) }
                fieldsObj.put(k, JSONObject().put("arrayValue", JSONObject().put("values", arr)))
            }

            putStr("phoneNumber", targetPhone.ifBlank { user.phoneNumber })
            putStr("displayName", user.displayName)
            putStr("statusMessage", user.statusMessage.ifBlank { "Available on RB DIALER" })
            putStr("profilePictureUrl", user.profilePictureUrl, onlyIfNonBlank = true)
            putStr("registeredDeviceId", user.registeredDeviceId)
            putStr("hardwareFingerprint", user.hardwareFingerprint, onlyIfNonBlank = true)
            putStr("fcmToken", user.fcmToken, onlyIfNonBlank = true)
            putStr("webToken", user.webToken, onlyIfNonBlank = true)
            putBool("isOnline", user.isOnline)
            putBool("online", user.isOnline)
            putLong("lastSeen", if (user.lastSeen > 0L) user.lastSeen else System.currentTimeMillis())
            putLong("createdAt", if (user.createdAt > 0L) user.createdAt else System.currentTimeMillis())
            putStr("privacyWhoCanCall", user.privacyWhoCanCall.ifBlank { "EVERYONE" })
            putStrList("blockedNumbers", user.blockedNumbers)
            putBool("isDndEnabled", user.isDndEnabled)
            putStr("publicKey", user.publicKey, onlyIfNonBlank = true)
            putStr("callerTuneTitle", user.callerTuneTitle, onlyIfNonBlank = true)
            putStr("callerTuneArtist", user.callerTuneArtist, onlyIfNonBlank = true)
            putStr("callerTuneUrl", user.callerTuneUrl, onlyIfNonBlank = true)
            putStr("callerTuneAudioBase64", user.callerTuneAudioBase64, onlyIfNonBlank = true)
            putStr("callerTuneSource", user.callerTuneSource.ifBlank { "DEFAULT" })
            putLong("callerTuneStartMs", user.callerTuneStartMs, onlyIfPositive = true)
            putLong("callerTuneEndMs", user.callerTuneEndMs, onlyIfPositive = true)

            val bodyJson = JSONObject().put("fields", fieldsObj).toString()
            return bodyJson to maskKeys
        }

        internal suspend fun fetchUserDocViaRestSuspend(phoneNumber: String): Pair<Int, UserDto?> =
            fetchUserDocViaRestWithMaskSuspend(phoneNumber, fieldMask = null)

        internal suspend fun fetchUserTokensViaRestSuspend(phoneNumber: String): Pair<Int, UserDto?> =
            fetchUserDocViaRestWithMaskSuspend(
                phoneNumber = phoneNumber,
                fieldMask = listOf("phoneNumber", "fcmToken", "webToken", "invalidatedFcmToken")
            )

        private suspend fun fetchUserDocViaRestWithMaskSuspend(
            phoneNumber: String,
            fieldMask: List<String>?
        ): Pair<Int, UserDto?> =
            suspendCancellableCoroutine { cont ->
                val clean = phoneNumber.trim()
                if (clean.isBlank()) {
                    cont.resume(-1 to null) {}
                    return@suspendCancellableCoroutine
                }
                val encodedId = URLEncoder.encode(clean, "UTF-8")
                val maskSuffix = if (!fieldMask.isNullOrEmpty()) {
                    "?" + fieldMask.joinToString("&") { "mask.fieldPaths=$it" }
                } else ""
                val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/users/$encodedId$maskSuffix"
                val req = Request.Builder().url(url).get().build()
                val call = sharedUserRestHttpClient.newCall(req)
                cont.invokeOnCancellation {
                    try { call.cancel() } catch (_: Exception) {}
                }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resume(-1 to null) {}
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = try {
                            response.use { resp ->
                                val code = resp.code
                                if (!resp.isSuccessful) {
                                    code to null
                                } else {
                                    val body = resp.body?.string()
                                    val dto = if (!body.isNullOrBlank()) {
                                        parseUserDtoFromDocJson(clean, JSONObject(body))
                                    } else null
                                    code to dto
                                }
                            }
                        } catch (_: Exception) {
                            -2 to null
                        }
                        if (cont.isActive) cont.resume(result) {}
                    }
                })
            }

        internal suspend fun upsertUserDocViaRestSuspend(user: UserDto, targetDocId: String = user.phoneNumber): Boolean =
            suspendCancellableCoroutine { cont ->
                val cleanDocId = targetDocId.trim()
                if (cleanDocId.isBlank()) {
                    cont.resume(false) {}
                    return@suspendCancellableCoroutine
                }
                val (bodyJson, maskKeys) = buildUserDocRestPayload(user, cleanDocId)
                val maskQuery = maskKeys.joinToString("&") {
                    "updateMask.fieldPaths=${URLEncoder.encode(it, "UTF-8")}"
                }
                val encodedId = URLEncoder.encode(cleanDocId, "UTF-8")
                val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/users/$encodedId?$maskQuery"
                val req = Request.Builder()
                    .url(url)
                    .patch(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                val call = sharedUserRestHttpClient.newCall(req)
                cont.invokeOnCancellation {
                    try { call.cancel() } catch (_: Exception) {}
                }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resume(false) {}
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val ok = try {
                            response.use { it.isSuccessful }
                        } catch (_: Exception) {
                            false
                        }
                        if (cont.isActive) cont.resume(ok) {}
                    }
                })
            }

        internal suspend fun patchUserFieldsViaRestSuspend(
            phoneNumber: String,
            stringFields: Map<String, String> = emptyMap(),
            boolFields: Map<String, Boolean> = emptyMap(),
            longFields: Map<String, Long> = emptyMap()
        ): Boolean = suspendCancellableCoroutine { cont ->
            val cleanDocId = phoneNumber.trim()
            if (cleanDocId.isBlank() || (stringFields.isEmpty() && boolFields.isEmpty() && longFields.isEmpty())) {
                cont.resume(false) {}
                return@suspendCancellableCoroutine
            }
            val fieldsObj = JSONObject()
            val maskKeys = mutableListOf<String>()
            for ((k, v) in stringFields) {
                maskKeys.add(k)
                fieldsObj.put(k, JSONObject().put("stringValue", v))
            }
            for ((k, v) in boolFields) {
                maskKeys.add(k)
                fieldsObj.put(k, JSONObject().put("booleanValue", v))
            }
            for ((k, v) in longFields) {
                maskKeys.add(k)
                fieldsObj.put(k, JSONObject().put("integerValue", v.toString()))
            }
            val maskQuery = maskKeys.joinToString("&") {
                "updateMask.fieldPaths=${URLEncoder.encode(it, "UTF-8")}"
            }
            val encodedId = URLEncoder.encode(cleanDocId, "UTF-8")
            val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/users/$encodedId?$maskQuery"
            val bodyJson = JSONObject().put("fields", fieldsObj).toString()
            val req = Request.Builder()
                .url(url)
                .patch(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            val call = sharedUserRestHttpClient.newCall(req)
            cont.invokeOnCancellation {
                try { call.cancel() } catch (_: Exception) {}
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(false) {}
                }

                override fun onResponse(call: Call, response: Response) {
                    val ok = try {
                        response.use { it.isSuccessful }
                    } catch (_: Exception) {
                        false
                    }
                    if (cont.isActive) cont.resume(ok) {}
                }
            })
        }

        internal suspend fun <T> raceWithGrace(
            firstDeferred: kotlinx.coroutines.Deferred<T?>,
            secondDeferred: kotlinx.coroutines.Deferred<T?>,
            isDesired: (T) -> Boolean,
            nonDesiredGraceMs: Long = 250L
        ): T? {
            return select {
                firstDeferred.onAwait { firstVal ->
                    if (firstVal != null && isDesired(firstVal)) {
                        secondDeferred.cancel()
                        firstVal
                    } else if (firstVal != null) {
                        val secondVal = withTimeoutOrNull(nonDesiredGraceMs) { secondDeferred.await() }
                        if (secondVal != null && isDesired(secondVal)) {
                            secondVal
                        } else {
                            secondDeferred.cancel()
                            firstVal
                        }
                    } else {
                        secondDeferred.await()
                    }
                }
                secondDeferred.onAwait { secondVal ->
                    if (secondVal != null && isDesired(secondVal)) {
                        firstDeferred.cancel()
                        secondVal
                    } else if (secondVal != null) {
                        val firstVal = withTimeoutOrNull(nonDesiredGraceMs) { firstDeferred.await() }
                        if (firstVal != null && isDesired(firstVal)) {
                            firstVal
                        } else {
                            firstDeferred.cancel()
                            secondVal
                        }
                    } else {
                        firstDeferred.await()
                    }
                }
            }
        }
    }

    fun fetchCallDocViaRest(callId: String): CallDto? {
        return try {
            val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/calls/$callId?$CALL_DOC_MASK_QUERY"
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
            val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/calls/$callId?$CALL_DOC_MASK_QUERY"
            val req = Request.Builder().url(url).get().build()
            val call = httpClient.newCall(req)
            val startMs = System.currentTimeMillis()
            cont.invokeOnCancellation {
                try { call.cancel() } catch (_: Exception) {}
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!call.isCanceled()) {
                        val ms = System.currentTimeMillis() - startMs
                        logRestWarningThrottled(callId, "REST GET failed for $callId in ${ms}ms: ${e.javaClass.simpleName}: ${e.message}", countTimeout = true)
                    }
                    if (cont.isActive) cont.resume(null) {}
                }
                override fun onResponse(call: Call, response: Response) {
                    val dto = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                val ms = System.currentTimeMillis() - startMs
                                logRestWarningThrottled(callId, "REST GET HTTP ${resp.code} for $callId in ${ms}ms", countTimeout = resp.code >= 500)
                                null
                            } else {
                                resp.body?.string()?.let { parseCallDtoFromRestBody(callId, it) }
                            }
                        }
                    } catch (e: Exception) {
                        logRestWarningThrottled(callId, "REST GET parse error for $callId: ${e.message}")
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
        boolFields: Map<String, Boolean> = emptyMap(),
        listFields: Map<String, List<String>> = emptyMap()
    ) {
        if (callId.isBlank() || (stringFields.isEmpty() && longFields.isEmpty() && boolFields.isEmpty() && listFields.isEmpty())) return
        val isCandidateOnlyPatch = stringFields.isEmpty() && longFields.isEmpty() && boolFields.isEmpty() &&
            listFields.keys.all { it == "callerCandidates" || it == "calleeCandidates" }
        val snapshotLists = listFields.mapValues { it.value.toList() }
        if (snapshotLists.isNotEmpty()) {
            if (latestCandidatePatchMap.size > 100) latestCandidatePatchMap.clear()
            for ((k, list) in snapshotLists) {
                if (k == "callerCandidates" || k == "calleeCandidates") {
                    val mapKey = "$callId:$k"
                    if (list.isEmpty()) {
                        latestCandidatePatchMap[mapKey] = emptyList()
                    } else {
                        latestCandidatePatchMap.compute(mapKey) { _, prev ->
                            mergeAndPrioritizeCandidateLists(prev, list)
                        }
                    }
                }
            }
        }
        val statusVal = stringFields["status"]
        val isTerminalStatusPatch = statusVal == CallStatus.ENDED.name ||
            statusVal == CallStatus.DECLINED.name ||
            statusVal == CallStatus.MISSED.name
        val isHighPrioritySignalingPatch = statusVal == CallStatus.ANSWERED.name ||
            stringFields.containsKey("answerSdp") ||
            stringFields.containsKey("offerSdp")
        val mutexToUse = when {
            isTerminalStatusPatch || isHighPrioritySignalingPatch -> null
            isCandidateOnlyPatch -> candidatePatchMutex
            else -> priorityPatchMutex
        }
        scope.launch(Dispatchers.IO) {
            suspend fun executePatchBlock() {
                val effectiveListFields = mutableMapOf<String, List<String>>()
                for ((k, list) in snapshotLists) {
                    if (k == "callerCandidates" || k == "calleeCandidates") {
                        val latest = latestCandidatePatchMap["$callId:$k"] ?: list
                        effectiveListFields[k] = latest
                    } else {
                        effectiveListFields[k] = list
                    }
                }
                if (isCandidateOnlyPatch && effectiveListFields.isEmpty()) return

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
                for ((k, v) in boolFields) {
                    allKeys.add(k)
                    fieldsObj.put(k, JSONObject().put("booleanValue", v))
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
                val maxAttempts = if (isTerminalStatusPatch || isHighPrioritySignalingPatch) 2 else 1
                var attempt = 0
                while (attempt < maxAttempts) {
                    attempt++
                    val startMs = System.currentTimeMillis()
                    var succeeded = false
                    try {
                        val req = Request.Builder()
                            .url(url)
                            .patch(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                            .build()
                        httpClient.newCall(req).execute().use { resp ->
                            val ms = System.currentTimeMillis() - startMs
                            if (resp.isSuccessful) {
                                succeeded = true
                                Log.d("WebRtcEngine", "⚡ REST PATCH succeeded in ${ms}ms for call $callId (fields=${allKeys.joinToString(",")})")
                            } else {
                                val errBody = try { resp.body?.string()?.take(200) ?: "" } catch (_: Exception) { "" }
                                Log.w("WebRtcEngine", "⚠️ REST PATCH HTTP ${resp.code} in ${ms}ms for $callId (fields=${allKeys.joinToString(",")}): $errBody")
                            }
                        }
                    } catch (e: Exception) {
                        val ms = System.currentTimeMillis() - startMs
                        logRestWarningThrottled(callId, "REST PATCH error in ${ms}ms for $callId: ${e.javaClass.simpleName}: ${e.message}", countTimeout = true)
                    }
                    if (succeeded || attempt >= maxAttempts) break
                    kotlinx.coroutines.delay(150L)
                }
            }
            if (mutexToUse != null) {
                mutexToUse.withLock { executePatchBlock() }
            } else {
                executePatchBlock()
            }
        }
    }

    fun deleteCallDocViaRest(callId: String) {
        if (callId.isBlank() || callId == "group_conference_hub") return
        scope.launch(Dispatchers.IO) {
            try {
                val encodedId = URLEncoder.encode(callId, "UTF-8")
                val url = "https://firestore.googleapis.com/v1/projects/lks-dialer/databases/(default)/documents/calls/$encodedId"
                val req = Request.Builder().url(url).delete().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful || resp.code == 404) {
                        Log.d("WebRtcEngine", "🧹 REST DELETE cleaned call doc $callId (HTTP ${resp.code})")
                    }
                }
            } catch (_: Exception) {}
        }
    }

    suspend fun fetchCallDocRaceServerAndRest(
        callId: String,
        timeoutMs: Long = 3200L,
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
                                        runCatching { snap.toObject(CallDto::class.java) }.getOrNull()?.let {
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
                    fetchCallDocViaRestSuspend(callId)?.let { it to null }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        }

        raceWithGrace(
            firstDeferred = serverDeferred,
            secondDeferred = restDeferred,
            isDesired = { pair -> pair.first?.let(isDesired) == true },
            nonDesiredGraceMs = 250L
        ) ?: (null to null)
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
