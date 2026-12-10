package com.example.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import com.example.MainActivity
import com.example.data.repository.FirebaseManager
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.*

class CallMessagingService : FirebaseMessagingService() {

    companion object {
        const val CHANNEL_ID = "incoming_call_channel"
        const val MISSED_CALL_CHANNEL_ID = "missed_call_channel"
        const val NOTIFICATION_ID = 1001

        // Bounded background scope so chat sync / update pushes never head-of-line block incoming calls on FCM thread
        private val fcmAsyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private fun decodePushSdp(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            if (!raw.startsWith("GZ:")) return raw
            return try {
                val compressed = android.util.Base64.decode(raw.removePrefix("GZ:"), android.util.Base64.NO_WRAP)
                java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(compressed)).bufferedReader(Charsets.UTF_8).use {
                    it.readText()
                }
            } catch (e: Exception) {
                Log.w("FCM", "Failed to decompress GZ push SDP: ${e.message}")
                ""
            }
        }

        internal fun resolveMyTune(ctx: Context): com.example.util.CallerTuneInfo {
            val local = com.example.util.LksCallerTuneManager.getMyCallerTune(ctx)
            if (local.isConfigured) return local
            val u = FirebaseManager.getInstance(ctx).currentUser.value
            if (u != null && u.callerTuneTitle.isNotBlank() && (u.callerTuneAudioBase64.isNotBlank() || u.callerTuneUrl.isNotBlank())) {
                return com.example.util.CallerTuneInfo(
                    title = u.callerTuneTitle,
                    artist = u.callerTuneArtist,
                    audioUrl = u.callerTuneUrl,
                    audioBase64 = u.callerTuneAudioBase64,
                    source = u.callerTuneSource,
                    startMs = u.callerTuneStartMs,
                    endMs = u.callerTuneEndMs
                )
            }
            return local
        }

        private val notifiedMissedCallIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    }

    private fun blockGhostCallAndNotifyMissed(
        callId: String,
        rawCallerNumber: String?,
        rawCallerName: String?,
        rawCallType: String?
    ) {
        com.example.webrtc.WebRtcEngine.markCallTerminated(callId)
        val engine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
        val currentActiveCallId = engine?.state?.value?.activeCall?.callId?.takeIf { it.isNotBlank() }
        if (currentActiveCallId == null || currentActiveCallId == callId) {
            try {
                val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                notificationManager.cancel(NOTIFICATION_ID)
                try { notificationManager.cancel(2001) } catch (_: Exception) {}
                try { notificationManager.cancel(2002) } catch (_: Exception) {}
            } catch (_: Exception) {}
            ActiveCallService.stop(this)
            engine?.forceEndCallFromPush(callId, com.example.data.model.CallStatus.MISSED, "caller_timeout_or_cancelled")
            FloatingCallBubbleService.silenceRingtone(this)
            FloatingCallBubbleService.hide(this, callId)
            com.example.util.LksIncomingRingtonePlayer.stop()
            com.example.util.CallSoundEffectsManager.stopRingbackTone()
            LksKeepAliveService.stopRingtone(this)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                try { LksConnectionService.disconnectCall() } catch (_: Exception) {}
            }
        }
        if (notifiedMissedCallIds.size > 200) {
            notifiedMissedCallIds.clear()
        }
        if (!notifiedMissedCallIds.add(callId)) {
            return
        }
        val fbMgrMissed = com.example.data.repository.FirebaseManager.getInstance(this)
        val callerNumber = com.example.data.model.CallIdentitySanitizer.cleanNumber(rawCallerNumber)
        val cleanedCallerName = com.example.data.model.CallIdentitySanitizer.cleanName(rawCallerName)
        val resolvedMissedName = cleanedCallerName.ifBlank {
            if (callerNumber.isNotBlank()) {
                fbMgrMissed.syncedContacts.value.find { com.example.util.ContactsHelper.numbersMatch(it.phoneNumber, callerNumber) }?.name
                    ?.let { com.example.data.model.CallIdentitySanitizer.cleanName(it) }
                    ?.ifBlank { null }
                    ?: fbMgrMissed.lookupUserByNumber(callerNumber)?.displayName
                        ?.let { com.example.data.model.CallIdentitySanitizer.cleanName(it) }
                        ?.ifBlank { null }
            } else null
        } ?: callerNumber.ifBlank { "Unknown Caller" }
        val callType = rawCallType ?: "AUDIO"
        val callTypeEnum = try { com.example.data.model.CallType.valueOf(callType) } catch (_: Exception) { com.example.data.model.CallType.AUDIO }

        try {
            fbMgrMissed.logCall(
                direction = com.example.data.model.CallDirection.MISSED,
                otherPartyNumber = callerNumber,
                otherPartyName = resolvedMissedName,
                callType = callTypeEnum,
                status = com.example.data.model.CallStatus.MISSED,
                durationSeconds = 0,
                callId = callId
            )
        } catch (e: Exception) {
            Log.w("FCM", "Failed to log missed call locally: ${e.message}")
        }

        fbMgrMissed.showMissedCallNotification(
            callerNumber = callerNumber,
            callerName = resolvedMissedName,
            callType = callTypeEnum,
            callId = callId
        )
    }

    private fun launchBoundedPushWork(
        timeoutMs: Long,
        wakeLock: android.os.PowerManager.WakeLock?,
        label: String,
        block: suspend () -> Unit
    ) {
        fcmAsyncScope.launch {
            try {
                withTimeoutOrNull(timeoutMs) {
                    block()
                }
            } catch (e: Exception) {
                Log.e("FCM", "Error handling $label push: ${e.message}", e)
            } finally {
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {}
            }
        }
    }

    override fun onNewToken(token: String) {
        Log.d("FCM", "New FCM token received - syncing to Firestore")
        FirebaseManager.getInstance(this).updateFcmToken(token)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        // 1. Immediately hold CPU awake for up to 45 seconds to prevent Battery Saver / Doze from freezing execution
        val powerManager = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val wakeLock = try {
            powerManager?.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "lksdialer:fcm_incoming_wakelock"
            )?.apply {
                setReferenceCounted(false)
                acquire(45_000L)
            }
        } catch (e: Exception) {
            Log.w("FCM", "Failed to acquire CPU wake lock: ${e.message}")
            null
        }

        Log.d("FCM", "Message received from: ${remoteMessage.from}")

        if (remoteMessage.data.isNotEmpty()) {
            val data = remoteMessage.data
            val type = data["type"]
            val summaryCallId = data["callId"] ?: "-"
            val offerLen = data["offerSdp"]?.length ?: 0
            val answerLen = data["answerSdp"]?.length ?: 0
            val candCount = data["candidates"]?.split(";;;")?.count { it.isNotBlank() } ?: 0
            Log.d(
                "FCM",
                "Push received: type=$type, callId=$summaryCallId, from=${data["callerNumber"] ?: "-"}, offerLen=$offerLen, answerLen=$answerLen, cands=$candCount, keys=${data.keys}"
            )
            com.example.util.logging.LksLogger.breadcrumb(
                "FCM",
                "Push received: type=$type, callId=$summaryCallId, offerLen=$offerLen, answerLen=$answerLen, cands=$candCount"
            )

            if (type == "chat_message") {
                Log.d("FCM", "Received chat_message push notification, dispatching async via ChatRepository")
                val pushData = HashMap(remoteMessage.data)
                val appCtx = applicationContext
                val isP2pOffer = pushData["mediaType"] == "P2P_OFFER"
                val timeoutMs = if (isP2pOffer) 40000L else 15000L
                launchBoundedPushWork(timeoutMs, wakeLock, "chat_message") {
                    com.example.data.repository.ChatRepository.getInstance(appCtx)
                        .handlePushMessageReceived(pushData)
                }
                return
            }

            if (type == "chat_receipt") {
                Log.d("FCM", "Received chat_receipt push notification, dispatching async via ChatRepository")
                val pushData = HashMap(remoteMessage.data)
                val appCtx = applicationContext
                launchBoundedPushWork(10000L, wakeLock, "chat_receipt") {
                    com.example.data.repository.ChatRepository.getInstance(appCtx)
                        .handlePushReceiptReceived(pushData)
                }
                return
            }

            if (type == "app_update" || type == "new_release" || remoteMessage.data["update_available"] == "true") {
                Log.d("FCM", "Received app update push notification from FCM")
                val appCtx = applicationContext
                launchBoundedPushWork(30000L, wakeLock, "app_update") {
                    val updater = com.example.util.GitHubUpdater(appCtx)
                    updater.checkForUpdates(force = false)
                }
                return
            }

            val callId = remoteMessage.data["callId"] ?: return

            // Cache peer tokens immediately into WebRtcEngine in-memory cache across all number formats for 0ms lookup on answer/hangup
            val callerNumber = remoteMessage.data["callerNumber"] ?: ""
            val callerFcm = remoteMessage.data["callerFcmToken"] ?: ""
            val callerWeb = remoteMessage.data["callerWebToken"] ?: ""
            if (callerNumber.isNotBlank() && (callerFcm.isNotBlank() || callerWeb.isNotBlank())) {
                val tokenPair = Pair(callerFcm, callerWeb)
                com.example.webrtc.WebRtcEngine.pushTokenCache[callerNumber] = tokenPair
                for (variation in com.example.util.ContactsHelper.generateNumberVariations(callerNumber)) {
                    if (variation.isNotBlank()) {
                        com.example.webrtc.WebRtcEngine.pushTokenCache[variation] = tokenPair
                    }
                }
            }

            if (type == "call_answered") {
                val answerSdp = decodePushSdp(remoteMessage.data["answerSdp"])
                val calleeCandidates = remoteMessage.data["candidates"]
                Log.i("FCM", "Received call_answered push notification for callId: $callId (hasPushAnswer=${answerSdp.isNotBlank()})")
                com.example.util.CallSoundEffectsManager.stopRingbackTone()
                val engine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
                    ?: com.example.webrtc.WebRtcEngine.getInstance(applicationContext)
                engine.onCallAnsweredFromPush(callId, answerSdp.ifBlank { null }, calleeCandidates)
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {}
                return
            }
            
            if (type == "call_candidates") {
                val candidatesStr = remoteMessage.data["candidates"]
                Log.i("FCM", "Received call_candidates push for callId: $callId (candidates=${candidatesStr?.take(60)})")
                if (!candidatesStr.isNullOrBlank() && !com.example.webrtc.WebRtcEngine.isCallTerminated(callId)) {
                    val engine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
                        ?: com.example.webrtc.WebRtcEngine.getInstance(applicationContext)
                    engine.addCandidatesFromPush(candidatesStr)
                }
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {}
                return
            }

            if (type == "call_offer") {
                if (com.example.webrtc.WebRtcEngine.isCallTerminated(callId)) {
                    Log.d("FCM", "call_offer ignored: call $callId already terminated locally.")
                    try {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    } catch (_: Exception) {}
                    return
                }
                val offerSdp = decodePushSdp(remoteMessage.data["offerSdp"])
                val callerCandidates = remoteMessage.data["candidates"] ?: ""
                Log.i("FCM", "Received call_offer push for callId: $callId (offerLen=${offerSdp.length})")
                val rtc = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
                    ?: com.example.webrtc.WebRtcEngine.getInstance(applicationContext)
                rtc.cacheIncomingCallMeta(
                    callId = callId,
                    callerNumber = callerNumber,
                    callerName = remoteMessage.data["callerName"],
                    callType = remoteMessage.data["callType"],
                    callerFcmToken = callerFcm,
                    callerWebToken = callerWeb
                )
                if (offerSdp.isNotBlank()) {
                    rtc.cacheIncomingOffer(callId, offerSdp)
                }
                if (callerCandidates.isNotBlank()) {
                    rtc.addCandidatesFromPush(callerCandidates)
                }
                if (rtc.resendAnsweredAckIfActive(
                        callId = callId,
                        callerNumber = callerNumber,
                        callerFcmToken = callerFcm,
                        callerWebToken = callerWeb
                    )
                ) {
                    try {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    } catch (_: Exception) {}
                    return
                }
                val curState = rtc.state.value
                val isAlreadyAttachedToThisCall = curState.activeCall?.callId == callId &&
                    (curState.callStatus == com.example.data.model.CallStatus.RINGING ||
                     curState.callStatus == com.example.data.model.CallStatus.ANSWERED ||
                     curState.callStatus == com.example.data.model.CallStatus.CALLING)
                if (isAlreadyAttachedToThisCall) {
                    try {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    } catch (_: Exception) {}
                    return
                }
                Log.i("FCM", "⚡ call_offer arrived before incoming_call for $callId — waking and ringing callee immediately")
            }

            if (type == "call_ringing") {
                val callerTuneTitle = remoteMessage.data["callerTuneTitle"]
                val callerTuneUrl = remoteMessage.data["callerTuneUrl"]
                val callerTuneStartMs = remoteMessage.data["callerTuneStartMs"]?.toLongOrNull() ?: 0L
                val preAnswerSdp = decodePushSdp(remoteMessage.data["answerSdp"]).ifBlank { null }
                val calleeCandidates = remoteMessage.data["candidates"]
                Log.d("FCM", "Received call_ringing push for callId: $callId (tune: $callerTuneTitle, hasPreAnswer=${preAnswerSdp != null})")
                val engine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
                    ?: com.example.webrtc.WebRtcEngine.getInstance(applicationContext)
                engine.onCallRingingFromPush(callId, callerTuneTitle, callerTuneUrl, callerTuneStartMs, preAnswerSdp, calleeCandidates)
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {}
                return
            }

            if (type == "cancel_call" || type == "missed_call" || type == "call_declined" || type == "call_ended") {
                val engine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
                val wasLocallyAnswered = engine?.wasCallAnsweredLocally(callId) == true
                val isFalseMissed = wasLocallyAnswered && (type == "missed_call" || type == "cancel_call")
                val endStatus = when {
                    isFalseMissed -> com.example.data.model.CallStatus.ENDED
                    type == "call_declined" -> com.example.data.model.CallStatus.DECLINED
                    type == "missed_call" || type == "cancel_call" -> com.example.data.model.CallStatus.MISSED
                    else -> com.example.data.model.CallStatus.ENDED
                }
                if (isFalseMissed) {
                    com.example.util.logging.LksLogger.event(
                        "CALL_ENGINE",
                        "SUPPRESSED_FALSE_MISSED_CALL",
                        mapOf("callId" to callId, "pushType" to type)
                    )
                }
                val reason = remoteMessage.data["reason"]
                val currentActiveCallId = engine?.state?.value?.activeCall?.callId?.takeIf { it.isNotBlank() }
                val isCurrentCall = currentActiveCallId == null || currentActiveCallId == callId

                if (isCurrentCall) {
                    Log.d("FCM", "Received $type for callId: $callId, ending call immediately with status $endStatus (reason=$reason)")
                    val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    notificationManager.cancel(NOTIFICATION_ID)
                    try { notificationManager.cancel(2001) } catch (_: Exception) {}
                    try { notificationManager.cancel(2002) } catch (_: Exception) {}
                    ActiveCallService.stop(this)
                    
                    // Force end the call in WebRtcEngine to drop the ringing / calling UI immediately
                    engine?.forceEndCallFromPush(callId, endStatus, reason)
                    com.example.webrtc.WebRtcEngine.markCallTerminated(callId)
                    FloatingCallBubbleService.silenceRingtone(this)
                    FloatingCallBubbleService.hide(this, callId)
                    com.example.util.LksIncomingRingtonePlayer.stop()
                    com.example.util.CallSoundEffectsManager.stopRingbackTone()
                    LksKeepAliveService.stopRingtone(this)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        try { LksConnectionService.disconnectCall() } catch (_: Exception) {}
                    }
                } else {
                    Log.d("FCM", "Received $type for non-active callId: $callId (current is $currentActiveCallId) - ignoring active call teardown")
                    com.example.webrtc.WebRtcEngine.markCallTerminated(callId)
                }
                
                if ((type == "cancel_call" || type == "missed_call") && !wasLocallyAnswered) {
                    blockGhostCallAndNotifyMissed(
                        callId = callId,
                        rawCallerNumber = remoteMessage.data["callerNumber"],
                        rawCallerName = remoteMessage.data["callerName"],
                        rawCallType = remoteMessage.data["callType"]
                    )
                }
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {}
                return
            }
            
            if (type == "incoming_call" || type == "call_offer") {
                if (com.example.webrtc.WebRtcEngine.isCallTerminated(callId)) {
                    Log.d("FCM", "Call $callId already terminated locally. Skipping incoming push.")
                    try {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    } catch (_: Exception) {}
                    return
                }
                val rawCallerNumber = com.example.data.model.CallIdentitySanitizer.cleanNumber(remoteMessage.data["callerNumber"])
                val rawIncomingName = com.example.data.model.CallIdentitySanitizer.cleanName(remoteMessage.data["callerName"])
                val callType = remoteMessage.data["callType"] ?: "AUDIO"
                val callerProfilePic = remoteMessage.data["callerProfilePic"] ?: ""
                val offerSdp = decodePushSdp(remoteMessage.data["offerSdp"])
                val callerCandidates = remoteMessage.data["candidates"] ?: ""
                val pushCreatedAt = remoteMessage.data["createdAt"]?.toLongOrNull() ?: 0L

                // 🛡️ Ghost Call Prevention: If carrier FCM delivered this incoming_call push >32s after the caller dialed
                // (after the caller already timed out at 30s), block the ghost ring and show a Missed Call notification instead.
                if (com.example.webrtc.IceTurnConfigManager.isIncomingCallPushStale(pushCreatedAt)) {
                    val ageMs = System.currentTimeMillis() - pushCreatedAt
                    Log.w("FCM", "🛡️ Blocked stale incoming call push (Ghost Call prevention): callId=$callId, ageMs=${ageMs}ms > 32000ms")
                    com.example.util.logging.LksLogger.event(
                        "CALL_ENGINE",
                        "GHOST_CALL_BLOCKED_STALE_PUSH",
                        mapOf("callId" to callId, "ageMs" to ageMs, "caller" to rawCallerNumber)
                    )
                    blockGhostCallAndNotifyMissed(
                        callId = callId,
                        rawCallerNumber = rawCallerNumber,
                        rawCallerName = rawIncomingName,
                        rawCallType = callType
                    )
                    try {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    } catch (_: Exception) {}
                    return
                }

                val engine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
                    ?: com.example.webrtc.WebRtcEngine.getInstance(applicationContext)
                if (offerSdp.isNotBlank()) {
                    engine.cacheIncomingOffer(callId, offerSdp)
                }
                if (callerCandidates.isNotBlank()) {
                    engine.addCandidatesFromPush(callerCandidates)
                }
                if (engine.resendAnsweredAckIfActive(
                        callId = callId,
                        callerNumber = rawCallerNumber,
                        callerFcmToken = remoteMessage.data["callerFcmToken"],
                        callerWebToken = remoteMessage.data["callerWebToken"]
                    )
                ) {
                    Log.i("FCM", "🛡️ Call $callId already answered/finished locally — re-acknowledged call_answered and skipping duplicate incoming_call")
                    try {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    } catch (_: Exception) {}
                    return
                }
                val engineState = engine.state.value
                if (engineState.activeCall?.callId == callId &&
                    (engineState.callStatus == com.example.data.model.CallStatus.ANSWERED ||
                     engineState.callStatus == com.example.data.model.CallStatus.ENDED ||
                     engineState.callStatus == com.example.data.model.CallStatus.DECLINED ||
                     engineState.callStatus == com.example.data.model.CallStatus.MISSED)
                ) {
                    Log.d("FCM", "Call $callId already answered/finished locally. Skipping duplicate incoming push.")
                    try {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    } catch (_: Exception) {}
                    return
                }

                // 1. Telecom Call Glare / Simultaneous Call Collision Resolution:
                // If User A and User B call each other at the exact same moment, our device is in CALLING/RINGING
                // state as an outgoing caller to the same peer who is now calling us.
                // Never reject a simultaneous call from the SAME peer with "User Busy"!
                // Apply deterministic RFC 3261 / WebRTC tie-breaker on normalized digits so one call wins and both connect immediately.
                val activeCall = engineState.activeCall
                val activeStatus = engineState.callStatus
                val isSimultaneousGlareWithSamePeer = activeCall != null &&
                    activeCall.callId != callId &&
                    engineState.isCaller &&
                    (activeStatus == com.example.data.model.CallStatus.CALLING || activeStatus == com.example.data.model.CallStatus.RINGING) &&
                    rawCallerNumber.isNotBlank() &&
                    com.example.util.ContactsHelper.numbersMatch(activeCall.calleeNumber, rawCallerNumber)

                if (isSimultaneousGlareWithSamePeer) {
                    val myClean = engine.getEffectivePhoneNumber().replace(Regex("[^0-9]"), "").takeLast(10)
                    val peerClean = rawCallerNumber.replace(Regex("[^0-9]"), "").takeLast(10)
                    val weWinAsCaller = if (myClean != peerClean) myClean > peerClean else (activeCall!!.callId > callId)
                    Log.i("FCM", "⚡ Simultaneous Call Glare in FCM between my=$myClean and peer=$peerClean (weWinAsCaller=$weWinAsCaller)")
                    if (weWinAsCaller) {
                        // We win the tie-breaker as Caller: keep our outgoing call alive and silently mark their duplicate call doc as merged
                        com.example.webrtc.WebRtcEngine.markCallTerminated(callId)
                        try {
                            com.google.firebase.firestore.FirebaseFirestore.getInstance()
                                .collection("calls").document(callId)
                                .set(
                                    mapOf(
                                        "status" to com.example.data.model.CallStatus.DECLINED.name,
                                        "reason" to "glare_merged",
                                        "endedAt" to System.currentTimeMillis()
                                    ),
                                    com.google.firebase.firestore.SetOptions.merge()
                                )
                        } catch (_: Exception) {}
                        try {
                            if (wakeLock?.isHeld == true) wakeLock.release()
                        } catch (_: Exception) {}
                        return
                    } else {
                        // We yield the tie-breaker as Callee: silently cancel our outgoing call and auto-answer their incoming call immediately!
                        engine.cacheIncomingCallMeta(
                            callId = callId,
                            callerNumber = rawCallerNumber,
                            callerName = rawIncomingName.ifBlank { activeCall?.calleeName },
                            callType = callType,
                            callerFcmToken = remoteMessage.data["callerFcmToken"],
                            callerWebToken = remoteMessage.data["callerWebToken"]
                        )
                        if (offerSdp.isNotBlank()) {
                            engine.cacheIncomingOffer(callId, offerSdp)
                        }
                        if (callerCandidates.isNotBlank()) {
                            engine.addCandidatesFromPush(callerCandidates)
                        }
                        engine.resolveGlareByYieldingAndAutoAnswering(
                            losingOutgoingCallId = activeCall!!.callId,
                            winningIncomingCallId = callId,
                            callerName = rawIncomingName.ifBlank { activeCall.calleeName },
                            callerNumber = rawCallerNumber,
                            callTypeStr = callType
                        )
                        try {
                            if (wakeLock?.isHeld == true) wakeLock.release()
                        } catch (_: Exception) {}
                        return
                    }
                }

                // 2. Third-Party Call Collision / Call Waiting Guard:
                // If user is already on an active or ringing/calling call with SOMEONE ELSE, auto-reject with 'busy'
                val isUserBusy = activeCall != null && activeCall.callId != callId &&
                    !isSimultaneousGlareWithSamePeer &&
                    (activeStatus == com.example.data.model.CallStatus.ANSWERED ||
                     activeStatus == com.example.data.model.CallStatus.CALLING ||
                     activeStatus == com.example.data.model.CallStatus.RINGING)

                if (!isUserBusy) {
                    // Attach WebRtcEngine immediately at incoming_call entry BEFORE tune resolution,
                    // Firestore RINGING update, Telecom registration, notification posting, or ringtone.
                    engine.cacheIncomingCallMeta(
                        callId = callId,
                        callerNumber = rawCallerNumber,
                        callerName = rawIncomingName.ifBlank { null },
                        callType = callType,
                        callerFcmToken = remoteMessage.data["callerFcmToken"],
                        callerWebToken = remoteMessage.data["callerWebToken"]
                    )
                    if (offerSdp.isNotBlank()) {
                        engine.cacheIncomingOffer(callId, offerSdp)
                    }
                    if (callerCandidates.isNotBlank()) {
                        engine.addCandidatesFromPush(callerCandidates)
                    }
                    engine.attachToCall(
                        callId = callId,
                        autoAnswer = false,
                        callerName = rawIncomingName.ifBlank { null },
                        callerNumber = rawCallerNumber.ifBlank { null },
                        callTypeStr = callType
                    )
                }

                val fbMgrIncoming = com.example.data.repository.FirebaseManager.getInstance(this)
                val resolvedIncomingName = rawIncomingName.ifBlank {
                    if (rawCallerNumber.isNotBlank()) {
                        fbMgrIncoming.syncedContacts.value.find { com.example.util.ContactsHelper.numbersMatch(it.phoneNumber, rawCallerNumber) }?.name
                            ?.let { com.example.data.model.CallIdentitySanitizer.cleanName(it) }
                            ?.ifBlank { null }
                            ?: fbMgrIncoming.lookupUserByNumber(rawCallerNumber)?.displayName
                                ?.let { com.example.data.model.CallIdentitySanitizer.cleanName(it) }
                                ?.ifBlank { null }
                    } else null
                }
                val callerName = resolvedIncomingName ?: rawCallerNumber.ifBlank { "Unknown Caller" }
                if (!isUserBusy && rawIncomingName.isBlank() && !resolvedIncomingName.isNullOrBlank()) {
                    engine.cacheIncomingCallMeta(
                        callId = callId,
                        callerNumber = rawCallerNumber,
                        callerName = resolvedIncomingName,
                        callType = callType
                    )
                }

                if (isUserBusy) {
                    val callTypeEnum = try { com.example.data.model.CallType.valueOf(callType) } catch (_: Exception) { com.example.data.model.CallType.AUDIO }
                    Log.i("FCM", "🛡️ User is BUSY on call ${activeCall?.callId} ($activeStatus). Auto-rejecting incoming call $callId from $rawCallerNumber with reason 'busy'.")

                    // 1. Mark call terminated locally
                    com.example.webrtc.WebRtcEngine.markCallTerminated(callId)

                    // 2. Update Firestore doc to DECLINED with reason: busy
                    try {
                        val db = com.google.firebase.firestore.FirebaseFirestore.getInstance()
                        db.collection("calls").document(callId).set(
                            mapOf(
                                "status" to com.example.data.model.CallStatus.DECLINED.name,
                                "reason" to "busy",
                                "endedAt" to System.currentTimeMillis()
                            ),
                            com.google.firebase.firestore.SetOptions.merge()
                        )
                    } catch (e: Exception) {
                        Log.w("FCM", "Failed to update busy status in Firestore for $callId: ${e.message}")
                    }

                    // 3. Fast-Ack call_declined push back to Caller with reason: busy
                    val fallbackFcm = com.example.webrtc.WebRtcEngine.pushTokenCache[rawCallerNumber]?.first
                        ?: fbMgrIncoming.lookupUserByNumber(rawCallerNumber)?.fcmToken ?: ""
                    val fallbackWeb = com.example.webrtc.WebRtcEngine.pushTokenCache[rawCallerNumber]?.second
                        ?: fbMgrIncoming.lookupUserByNumber(rawCallerNumber)?.webToken ?: ""
                    val callerFcm = remoteMessage.data["callerFcmToken"]?.ifBlank { null } ?: fallbackFcm
                    val callerWeb = remoteMessage.data["callerWebToken"]?.ifBlank { null } ?: fallbackWeb

                    if (rawCallerNumber.isNotBlank()) {
                        try {
                            engine.sendBusyAckPush(
                                callerNumber = rawCallerNumber,
                                callId = callId,
                                callerFcmToken = callerFcm,
                                callerWebToken = callerWeb
                            )
                            Log.i("FCM", "⚡ Dispatched busy ack push to caller $rawCallerNumber for call $callId")
                        } catch (e: Exception) {
                            Log.w("FCM", "Failed to dispatch busy ack push: ${e.message}")
                        }
                    }

                    // 4. Play gentle in-ear call waiting pip to the user
                    com.example.util.CallSoundEffectsManager.playCallWaitingBeep(applicationContext)

                    // 5. Log missed call locally and post non-intrusive missed call notification
                    try {
                        fbMgrIncoming.logCall(
                            direction = com.example.data.model.CallDirection.MISSED,
                            otherPartyNumber = rawCallerNumber,
                            otherPartyName = callerName,
                            callType = callTypeEnum,
                            status = com.example.data.model.CallStatus.MISSED,
                            durationSeconds = 0,
                            callId = callId
                        )
                    } catch (e: Exception) {
                        Log.w("FCM", "Failed to log busy missed call: ${e.message}")
                    }
                    fbMgrIncoming.showMissedCallNotification(
                        callerNumber = rawCallerNumber,
                        callerName = callerName,
                        callType = callTypeEnum,
                        callId = callId
                    )
                    return
                }

                // Check Do Not Disturb (DND) and Blocklist
                if (fbMgrIncoming.isDndEnabled() || fbMgrIncoming.isNumberBlocked(rawCallerNumber)) {
                    Log.i("FCM", "Incoming call auto-declined by DND or Blocklist: $callId from $rawCallerNumber")
                    try {
                        com.example.webrtc.WebRtcEngine.markCallTerminated(callId)
                        val db = com.google.firebase.firestore.FirebaseFirestore.getInstance()
                        db.collection("calls").document(callId).update("status", com.example.data.model.CallStatus.DECLINED.name)
                    } catch (e: Exception) {
                        Log.w("FCM", "Failed to decline blocked/DND call: ${e.message}")
                    }
                    return
                }

                val myTune = resolveMyTune(applicationContext)

                // Immediately update Firestore status to RINGING + callee's caller tune so caller can play it.
                // CRITICAL: NEVER use docRef.set(fallbackMerge, SetOptions.merge()) on update failure,
                // because if the call document was already deleted after caller timeout, SetOptions.merge()
                // resurrects a dead call document with status="RINGING" and causes an infinite Ghost Call!
                fun isCallAlreadyAnsweredOrDone(targetCallId: String): Boolean {
                    if (com.example.webrtc.WebRtcEngine.isCallTerminated(targetCallId)) return true
                    val eng = com.example.webrtc.WebRtcEngine.getInstanceIfCreated() ?: return false
                    if (eng.isCallAnsweredOrFinished(targetCallId)) return true
                    val s = eng.state.value
                    return s.activeCall?.callId == targetCallId && (
                        s.callStatus == com.example.data.model.CallStatus.ANSWERED ||
                        s.callStatus == com.example.data.model.CallStatus.ENDED ||
                        s.callStatus == com.example.data.model.CallStatus.DECLINED ||
                        s.callStatus == com.example.data.model.CallStatus.MISSED
                    )
                }
                if (!isCallAlreadyAnsweredOrDone(callId)) {
                    try {
                        engine.acknowledgeIncomingCallRingingImmediately(
                            callId = callId,
                            callerNumber = rawCallerNumber,
                            callerName = callerName
                        )
                    } catch (e: Exception) {
                        Log.w("FCM", "acknowledgeIncomingCallRingingImmediately error: ${e.message}")
                    }
                    try {
                        val db = com.google.firebase.firestore.FirebaseFirestore.getInstance()
                        val docRef = db.collection("calls").document(callId)
                        val myPhoneForDoc = com.example.data.model.CallIdentitySanitizer.cleanNumber(
                            fbMgrIncoming.currentUser.value?.phoneNumber
                        )
                        val ringUpdates = mutableMapOf<String, Any>("status" to "RINGING")
                        if (rawCallerNumber.isNotBlank()) ringUpdates["callerNumber"] = rawCallerNumber
                        if (!com.example.data.model.CallIdentitySanitizer.isPlaceholderName(callerName)) ringUpdates["callerName"] = callerName
                        if (myPhoneForDoc.isNotBlank()) ringUpdates["calleeNumber"] = myPhoneForDoc
                        if (myTune.isConfigured) {
                            ringUpdates["callerTuneTitle"] = myTune.title
                            if (myTune.audioBase64.isNotBlank()) ringUpdates["callerTuneAudioBase64"] = myTune.audioBase64
                            if (myTune.audioUrl.isNotBlank()) ringUpdates["callerTuneUrl"] = myTune.audioUrl
                            ringUpdates["callerTuneStartMs"] = myTune.startMs
                            ringUpdates["callerTuneEndMs"] = myTune.endMs
                            Log.i("FCM", "📻 Attaching caller tune '${myTune.title}' (start=${myTune.startMs}ms) to RINGING update (early)")
                        }
                        docRef.update(ringUpdates)
                            .addOnSuccessListener {
                                Log.i("FCM", "✅ Call status updated to RINGING in Firestore for callId=$callId")
                            }
                            .addOnFailureListener { err ->
                                Log.w("FCM", "RINGING update failed for $callId (${err.message}) — verifying live call status instead of resurrecting deleted doc")
                            }
                    } catch (e: Exception) {
                        Log.w("FCM", "Failed to update call status to RINGING: ${e.message}")
                    }
                }

                // Live Ghost-Call Guard: Concurrently verify with Firestore REST/Server that the call has not already
                // been cancelled/timed out by the caller while the FCM push was in flight over cellular CGNAT.
                engine.verifyIncomingCallStillLiveOrAbortGhost(
                    callId = callId,
                    callerNumber = rawCallerNumber,
                    callerName = callerName,
                    callType = callType
                ) {
                    blockGhostCallAndNotifyMissed(
                        callId = callId,
                        rawCallerNumber = rawCallerNumber,
                        rawCallerName = callerName,
                        rawCallType = callType
                    )
                }
                
                // ⚡ Direct Fast-Ack: Send high-priority 'call_ringing' push back to Caller so Caller screen updates to RINGING instantly
                val fallbackFcm = com.example.webrtc.WebRtcEngine.pushTokenCache[rawCallerNumber]?.first
                    ?: fbMgrIncoming.lookupUserByNumber(rawCallerNumber)?.fcmToken ?: ""
                val fallbackWeb = com.example.webrtc.WebRtcEngine.pushTokenCache[rawCallerNumber]?.second
                    ?: fbMgrIncoming.lookupUserByNumber(rawCallerNumber)?.webToken ?: ""
                val callerFcm = remoteMessage.data["callerFcmToken"]?.ifBlank { null } ?: fallbackFcm
                val callerWeb = remoteMessage.data["callerWebToken"]?.ifBlank { null } ?: fallbackWeb

                if (!isCallAlreadyAnsweredOrDone(callId) && rawCallerNumber.isNotBlank()) {
                    try {
                        engine.sendRingingAckPush(
                            callerNumber = rawCallerNumber,
                            callId = callId,
                            callerFcmToken = callerFcm,
                            callerWebToken = callerWeb,
                            callerTuneTitle = if (myTune.isConfigured) myTune.title else null,
                            callerTuneUrl = if (myTune.isConfigured && myTune.audioUrl.isNotBlank()) myTune.audioUrl else null,
                            callerTuneStartMs = if (myTune.isConfigured) myTune.startMs else 0L
                        )
                        Log.i("FCM", "⚡ Dispatched call_ringing push ack to caller $rawCallerNumber (tune=${myTune.title})")
                    } catch (e: Exception) {
                        Log.w("FCM", "Failed to dispatch call_ringing push ack: ${e.message}")
                    }
                }

                if (!isCallAlreadyAnsweredOrDone(callId)) {
                    showIncomingCallNotification(callerName, rawCallerNumber, callType, callId, callerProfilePic)
                }
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {}
            }
        }
    }

    private fun showIncomingCallNotification(
        callerName: String,
        callerNumber: String,
        callType: String,
        callId: String,
        callerProfilePic: String
    ) {
        if (com.example.webrtc.WebRtcEngine.isCallTerminated(callId)) {
            Log.d("FCM", "showIncomingCallNotification: call $callId was already terminated locally. Skipping.")
            return
        }
        // Prevent zombie notifications if Firestore already answered/declined the call via the active UI
        val engine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
        if (engine != null) {
            val rtcState = engine.state.value
            if (rtcState.activeCall?.callId == callId &&
                rtcState.callStatus != com.example.data.model.CallStatus.CALLING &&
                rtcState.callStatus != com.example.data.model.CallStatus.RINGING
            ) {
                Log.d("FCM", "Call already answered or ended locally. Skipping zombie notification.")
                return
            }
        }

        // ─── REGISTER WITH ANDROID TELECOM (same trick WhatsApp/Telegram use) ───
        // This gives our app system-call priority on ALL Android flavors —
        // Samsung sleeping apps, MIUI background kill, OxygenOS/ColorOS restrictions,
        // Doze mode, battery saver — ALL bypassed because the OS treats this as a phone call.
        val callTypeEnum = try { com.example.data.model.CallType.valueOf(callType) } catch (_: Exception) { com.example.data.model.CallType.AUDIO }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                com.example.services.LksTelecomManager.reportIncomingCall(
                    context = this,
                    callId = callId,
                    callerName = callerName,
                    callerNumber = callerNumber,
                    callType = callTypeEnum
                )
            } catch (e: Exception) {
                Log.w("FCM", "Telecom registration failed (non-fatal): ${e.message}")
            }
        }

        if (com.example.MainActivity.isForeground) {
            Log.d("FCM", "MainActivity is already in foreground. Forwarding intent to show call screen.")
            try {
                val directIntent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("incoming_call", true)
                    putExtra("call_id", callId)
                    putExtra("caller_name", callerName)
                    putExtra("caller_number", callerNumber)
                    putExtra("call_type", callType)
                }
                startActivity(directIntent)
            } catch (e: Exception) {
                Log.w("FCM", "Failed to forward incoming call intent: ${e.message}")
            }
        }

        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val reqBase = ((callId.hashCode() and 0x0FFFFFFF) % 1000000) * 4

        // 🔲 Full-screen intent - opens MainActivity (call screen) when tapped 🔲
        val fullScreenIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("incoming_call", true)
            putExtra("call_id", callId)
            putExtra("caller_name", callerName)
            putExtra("caller_number", callerNumber)
            putExtra("call_type", callType)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            this, reqBase, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 🟢 ACCEPT action - broadcasts to CallNotificationReceiver for instant background answer (<100ms) 🟢
        val acceptIntent = Intent(this, CallNotificationReceiver::class.java).apply {
            action = CallNotificationReceiver.ACTION_ACCEPT
            putExtra("call_id", callId)
            putExtra("caller_name", callerName)
            putExtra("caller_number", callerNumber)
            putExtra("call_type", callType)
        }
        val acceptPendingIntent = PendingIntent.getBroadcast(
            this, reqBase + 1, acceptIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // ── DECLINE action — declines in Firestore without opening the app ──
        val declineIntent = Intent(this, CallNotificationReceiver::class.java).apply {
            action = CallNotificationReceiver.ACTION_DECLINE
            putExtra("call_id", callId)
            putExtra("caller_number", callerNumber)
            putExtra("call_type", callType)
        }
        val declinePendingIntent = PendingIntent.getBroadcast(
            this, reqBase + 2, declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // ── Build the WhatsApp-style caller person for CallStyle notification ──
        val callerBuilder = Person.Builder()
            .setName(callerName)
            .setImportant(true)
            
        // Load Profile Picture fast in-memory if Base64; NEVER block notification with synchronous HTTP network requests
        if (callerProfilePic.isNotEmpty()) {
            try {
                if (!callerProfilePic.startsWith("http://") && !callerProfilePic.startsWith("https://")) {
                    val clean = if (callerProfilePic.contains(",")) callerProfilePic.substringAfter(",") else callerProfilePic
                    val decodedBytes = android.util.Base64.decode(clean, android.util.Base64.DEFAULT)
                    val originalBitmap = android.graphics.BitmapFactory.decodeByteArray(decodedBytes, 0, decodedBytes.size)
                    if (originalBitmap != null) {
                        val scaledBitmap = android.graphics.Bitmap.createScaledBitmap(originalBitmap, 128, 128, true)
                        callerBuilder.setIcon(androidx.core.graphics.drawable.IconCompat.createWithBitmap(scaledBitmap))
                    }
                }
            } catch (e: Exception) {
                Log.e("FCM", "Failed to decode profile picture for notification", e)
            }
        }
        val caller = callerBuilder.build()

        val callTypeLabel = if (callType.equals("VIDEO", ignoreCase = true)) "Video" else "Audio"

        val powerManager = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val isInteractive = powerManager?.isInteractive == true
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val isLocked = keyguardManager?.isKeyguardLocked == true
        val canDrawOverlays = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) android.provider.Settings.canDrawOverlays(this) else true
        // callTypeEnum already declared above (used for Telecom registration)


        val needsFullScreen = !isInteractive || isLocked

        // Keep the incoming call notification channel at IMPORTANCE_HIGH for heads-up / CallStyle / fullScreenIntent,
        // but silence notification STREAM_RING sound & vibration so it does not play concurrently with LksIncomingRingtonePlayer.
        val targetChannelId = "lks_incoming_call_v13"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Delete legacy channels only ONCE across app lifecycle, not on every incoming call
            val channelPrefs = getSharedPreferences("lks_channel_cleanup", Context.MODE_PRIVATE)
            if (!channelPrefs.getBoolean("cleaned_v13", false)) {
                val oldChannels = listOf(
                    "incoming_call_channel",
                    "incoming_call_silent_channel",
                    "lks_incoming_call_v1",
                    "lks_incoming_call_v2",
                    "lks_incoming_call_v3",
                    "lks_incoming_call_v4",
                    "lks_incoming_call_v5",
                    "lks_incoming_call_v6",
                    "lks_incoming_call_v7",
                    "lks_incoming_call_v8",
                    "lks_incoming_call_v9",
                    "lks_incoming_call_v10",
                    "lks_incoming_call_v11",
                    "lks_incoming_call_v12"
                )
                for (oldChannel in oldChannels) {
                    try { notificationManager.deleteNotificationChannel(oldChannel) } catch (_: Exception) {}
                }
                channelPrefs.edit().putBoolean("cleaned_v13", true).apply()
            }

            val highChannel = NotificationChannel(
                targetChannelId,
                "Incoming Calls",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Incoming VoIP call alerts"
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                setBypassDnd(true)
            }
            notificationManager.createNotificationChannel(highChannel)
        }

        // WhatsApp / Telegram style CallStyle notification for guaranteed lockscreen and heads-up visibility
        // CallStyle automatically creates Answer and Decline actions internally.
        val callStyle = NotificationCompat.CallStyle.forIncomingCall(
            caller,
            declinePendingIntent,
            acceptPendingIntent
        )

        val canUseFullScreen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            notificationManager.canUseFullScreenIntent()
        } else {
            true
        }

        fun buildBaseBuilder(useCallStyle: Boolean): NotificationCompat.Builder {
            val b = NotificationCompat.Builder(this, targetChannelId)
                .setSmallIcon(android.R.drawable.sym_action_call)
                .setContentTitle("Incoming $callTypeLabel Call")
                .setContentText("$callerName${if (callerNumber.isNotBlank()) " • $callerNumber" else ""}")
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setSound(null)
                .setVibrate(null)
                .setContentIntent(fullScreenPendingIntent)
                .setPriority(NotificationCompat.PRIORITY_MAX)

            if (useCallStyle) {
                b.setStyle(callStyle)
                b.setFullScreenIntent(fullScreenPendingIntent, true)
            } else {
                // Fallback for Android 14+ when USE_FULL_SCREEN_INTENT is not granted yet (e.g. fresh install):
                // NotificationManager rejects CallStyle without a fullScreenIntent or FGS, so provide explicit
                // Answer / Decline action buttons on a MAX-priority CATEGORY_CALL heads-up notification.
                b.setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText("$callerName${if (callerNumber.isNotBlank()) " • $callerNumber" else ""}")
                )
                b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Decline", declinePendingIntent)
                b.addAction(android.R.drawable.sym_action_call, "Answer", acceptPendingIntent)
                if (canUseFullScreen) {
                    b.setFullScreenIntent(fullScreenPendingIntent, true)
                }
            }
            return b
        }

        try {
            val notification = buildBaseBuilder(useCallStyle = canUseFullScreen).build()
            notificationManager.notify(NOTIFICATION_ID, notification)
            Log.i("FCM", "✅ Incoming call notification successfully posted (targetChannel=$targetChannelId, canUseFullScreen=$canUseFullScreen)")
        } catch (e: Exception) {
            Log.w("FCM", "Primary incoming call notification rejected (${e.message}); posting standard action notification fallback")
            try {
                val fallbackNotification = buildBaseBuilder(useCallStyle = false).build()
                notificationManager.notify(NOTIFICATION_ID, fallbackNotification)
                Log.i("FCM", "✅ Fallback incoming call notification posted successfully")
            } catch (e2: Exception) {
                Log.e("FCM", "Failed to post incoming call notification: ${e2.message}", e2)
            }
        }

        // Ensure keep-alive service is active to prevent process kill during incoming ring
        try {
            val keepAliveIntent = Intent(this, LksKeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(keepAliveIntent)
            } else {
                startService(keepAliveIntent)
            }
        } catch (e: Exception) {
            Log.w("FCM", "Failed to start keep alive from FCM: ${e.message}")
        }

        // Note: RINGING Firestore update is already dispatched once in onMessageReceived before showIncomingCallNotification
        // to avoid duplicate gRPC writes and race conditions with ANSWERED status on mobile networks.

        // Also trigger fallback in-app audio player in case system sound stream is ducked
        com.example.util.LksIncomingRingtonePlayer.start(this, callerNumber, callId)

        if (needsFullScreen) {
            // Screen is off or phone is locked: Aggressively wake display and launch full-screen UI
            try {
                val screenWake = powerManager?.newWakeLock(
                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    android.os.PowerManager.ON_AFTER_RELEASE,
                    "lksdialer:screen_wake_call"
                )
                screenWake?.acquire(25000L)
            } catch (e: Exception) {
                Log.w("FCM", "Screen WakeLock acquisition failed: ${e.message}")
            }

            try {
                fullScreenIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                applicationContext.startActivity(fullScreenIntent)
                Log.i("FCM", "Device is locked: Direct full-screen activity launched")
            } catch (e: Exception) {
                Log.w("FCM", "Direct activity start failed: ${e.message}")
            }
        } else {
            // Device is UNLOCKED:
            if (canDrawOverlays) {
                Log.i("FCM", "Device is unlocked & overlay permission granted -> showing single draggable floating pill")
                FloatingCallBubbleService.showIncoming(
                    this,
                    callId,
                    callerName,
                    callerNumber,
                    callTypeEnum
                )
            } else {
                Log.i("FCM", "Overlay permission not granted -> launching call activity as fallback")
                val directIntent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra("incoming_call", true)
                    putExtra("call_id", callId)
                    putExtra("caller_name", callerName)
                    putExtra("caller_number", callerNumber)
                    putExtra("call_type", callType)
                }
                try { applicationContext.startActivity(directIntent) } catch (_: Exception) {}
            }
        }

        // Safety fallback: Check status after 800ms
        val appCtx = applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try {
                val engine = com.example.webrtc.WebRtcEngine.getInstanceIfCreated()
                if (engine != null && (engine.state.value.callStatus == com.example.data.model.CallStatus.ENDED || 
                                       engine.state.value.callStatus == com.example.data.model.CallStatus.DECLINED || 
                                       engine.state.value.callStatus == com.example.data.model.CallStatus.MISSED)) {
                    return@postDelayed
                }
                if (com.example.MainActivity.isForeground) {
                    return@postDelayed
                }
                val km = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
                val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                val currentlyLocked = km?.isKeyguardLocked == true || pm?.isInteractive == false
                if (currentlyLocked) {
                    try { appCtx.startActivity(fullScreenIntent) } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
        }, 800)
    }
}
