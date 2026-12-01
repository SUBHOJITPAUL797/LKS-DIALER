package com.example.webrtc

import android.content.Context
import android.util.Base64
import android.util.Log
import com.example.data.repository.FirebaseManager
import com.example.util.ContactsHelper
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/**
 * Dedicated HTTP/2 push notification sender for Cloudflare Worker signaling pushes
 * (`incoming_call`, `call_offer`, `call_ringing`, `call_answered`, `call_candidates`, `call_ended`, `call_declined`).
 * Handles GZIP SDP encoding, multi-tier token resolution (explicit -> RAM cache -> FirebaseManager -> Firestore),
 * and smart retry/obsolescence checks.
 */
internal class CallPushSender(
    private val context: Context,
    private val firestore: FirebaseFirestore,
    private val scope: CoroutineScope,
    private val pushTokenCache: ConcurrentHashMap<String, Pair<String, String>>
) {
    private val pushHttpClient = OkHttpClient.Builder()
        .dns(ResilientDns)
        .dispatcher(Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 12
        })
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .connectTimeout(3500, TimeUnit.MILLISECONDS)
        .readTimeout(4500, TimeUnit.MILLISECONDS)
        .writeTimeout(3500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun encodePushSdp(sdp: String?): String? {
        if (sdp.isNullOrBlank()) return null
        if (sdp.length < 3400) return sdp
        return try {
            val bos = ByteArrayOutputStream()
            GZIPOutputStream(bos).use { it.write(sdp.toByteArray(Charsets.UTF_8)) }
            val encoded = "GZ:" + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            if (encoded.length < 3300) encoded else null
        } catch (_: Exception) {
            null
        }
    }

    fun prewarmPushSocket(workerUrl: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(workerUrl)
                    .head()
                    .build()
                pushHttpClient.newCall(req).execute().close()
                Log.d("WebRtcEngine", "⚡ Pre-warmed push HTTP/2 socket to Cloudflare Worker")
            } catch (_: Exception) {}
        }
    }

    fun triggerPushNotification(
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
        reason: String? = null,
        workerUrl: String,
        workerSecret: String,
        cachedMyFcmFallback: String,
        isPushObsolete: (attemptIdx: Int) -> Boolean,
        onTransportFailure: ((type: String, callId: String, hostUnreachable: Boolean) -> Unit)? = null
    ) {
        val distinctVariations = ContactsHelper.generateNumberVariations(calleeNumber)

        fun cacheTokens(fcm: String, web: String) {
            if (fcm.isNotBlank() || web.isNotBlank()) {
                val pair = Pair(fcm, web)
                distinctVariations.forEach { pushTokenCache[it] = pair }
            }
        }

        fun sendPush(fcmToken: String, webToken: String) {
            scope.launch(Dispatchers.IO) {
                try {
                    val myUser = FirebaseManager.getInstance(context).currentUser.value
                    val myFcm = myUser?.fcmToken?.ifBlank { cachedMyFcmFallback } ?: cachedMyFcmFallback
                    val myWeb = myUser?.webToken ?: ""

                    val jsonObj = JSONObject().apply {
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
                    var abortedByObsolescence = false
                    var sawHostUnreachable = false

                    for (attempt in 0 until maxAttempts) {
                        if (retryDelays[attempt] > 0L) delay(retryDelays[attempt])
                        if (isPushObsolete(attempt)) {
                            Log.d("WebRtcEngine", "🛡️ Skipping obsolete push (type=$type, callId=$callId, attempt=${attempt + 1})")
                            abortedByObsolescence = true
                            break
                        }
                        try {
                            val request = Request.Builder()
                                .url(workerUrl)
                                .addHeader("Content-Type", "application/json")
                                .addHeader("X-Worker-Secret", workerSecret)
                                .post(body)
                                .build()

                            pushHttpClient.newCall(request).execute().use { response ->
                                val respBody = try { response.body?.string() ?: "" } catch (_: Exception) { "" }
                                Log.d("WebRtcEngine", "⚡ OkHttp Push Trigger Response: ${response.code} (type=$type, callId=$callId, attempt=${attempt + 1})")
                                if (response.isSuccessful && !respBody.contains("UNREGISTERED", ignoreCase = true) && !respBody.contains("Requested entity was not found", ignoreCase = true)) {
                                    delivered = true
                                } else if (respBody.contains("UNREGISTERED", ignoreCase = true) || respBody.contains("Requested entity was not found", ignoreCase = true)) {
                                    Log.w("WebRtcEngine", "Push token stale/unregistered for $calleeNumber; evicting cache")
                                    for (v in distinctVariations) pushTokenCache.remove(v)
                                }
                            }
                            if (delivered) break
                        } catch (uhe: UnknownHostException) {
                            sawHostUnreachable = true
                            Log.w("WebRtcEngine", "Push server host unreachable (attempt=${attempt + 1}): ${uhe.message}")
                        } catch (e: Exception) {
                            Log.w("WebRtcEngine", "Failed to trigger push (attempt=${attempt + 1}): ${e.message}")
                        }
                    }
                    if (!delivered && !abortedByObsolescence) {
                        onTransportFailure?.invoke(type, callId, sawHostUnreachable)
                    }
                } catch (e: Exception) {
                    Log.w("WebRtcEngine", "Unexpected error preparing push: ${e.message}")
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
        val inMemoryUser = FirebaseManager.getInstance(context).lookupUserByNumber(calleeNumber)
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
}
