package com.example.webrtc

import android.content.Context
import android.util.Log
import com.example.data.model.CallDto
import com.example.data.model.CallIdentitySanitizer
import com.example.data.model.CallStatus
import com.example.data.repository.FirebaseManager
import com.example.services.FloatingCallBubbleService
import com.example.util.ContactsHelper
import com.example.util.LksIncomingRingtonePlayer
import java.util.concurrent.ConcurrentHashMap

/**
 * Single source of truth for peer identity, caller metadata caching,
 * push-token resolution, and local answered/seen call guards.
 */
internal class CallPeerDirectory(
    private val context: Context,
    private val pushTokenCache: ConcurrentHashMap<String, Pair<String, String>>,
    private val stateProvider: () -> WebRtcState,
    private val stateUpdater: ((WebRtcState) -> WebRtcState) -> Unit,
    private val isCallTerminated: (String) -> Boolean
) {
    private var myPhoneNumber: String = ""
    private val incomingCallerMetaCache = ConcurrentHashMap<String, IncomingCallerMeta>()
    private val answeredOrFinishedCallIds = ConcurrentHashMap.newKeySet<String>()
    private val seenCallIds = ConcurrentHashMap.newKeySet<String>()

    fun setLocalPhoneNumber(phoneNumber: String) {
        if (phoneNumber.isNotBlank()) myPhoneNumber = phoneNumber
    }

    fun getLocalPhoneNumberRaw(): String = myPhoneNumber

    fun getEffectivePhoneNumber(): String {
        if (myPhoneNumber.isNotBlank()) return myPhoneNumber
        val fromUser = FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
        if (!fromUser.isNullOrBlank()) {
            myPhoneNumber = fromUser
            return fromUser
        }
        val fromPrefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
            .getString("user_phone", "") ?: ""
        if (fromPrefs.isNotBlank()) {
            myPhoneNumber = fromPrefs
            return fromPrefs
        }
        return ""
    }

    fun hasSeenCall(callId: String): Boolean = seenCallIds.contains(callId)

    fun recordSeenCall(callId: String) {
        if (callId.isBlank()) return
        if (seenCallIds.size > 200) {
            val it = seenCallIds.iterator()
            var removed = 0
            while (it.hasNext() && removed < 100) {
                it.next()
                it.remove()
                removed++
            }
        }
        seenCallIds.add(callId)
    }

    fun isCallAnsweredOrFinished(callId: String): Boolean {
        if (callId.isBlank()) return false
        if (isCallTerminated(callId) || answeredOrFinishedCallIds.contains(callId)) return true
        val cur = stateProvider()
        return cur.activeCall?.callId == callId && (
            cur.callStatus == CallStatus.ANSWERED ||
                cur.callStatus == CallStatus.ENDED ||
                cur.callStatus == CallStatus.DECLINED ||
                cur.callStatus == CallStatus.MISSED
            )
    }

    fun wasCallAnsweredLocally(callId: String): Boolean {
        if (callId.isBlank()) return false
        if (answeredOrFinishedCallIds.contains(callId)) return true
        val cur = stateProvider()
        return cur.activeCall?.callId == callId && cur.callStatus == CallStatus.ANSWERED
    }

    fun markCallAnsweredLocally(callId: String) {
        if (callId.isBlank()) return
        if (answeredOrFinishedCallIds.size > 200) answeredOrFinishedCallIds.clear()
        answeredOrFinishedCallIds.add(callId)
        LksIncomingRingtonePlayer.markCallHandled(callId)
    }

    fun clearCallMeta(callId: String) {
        if (callId.isNotBlank()) incomingCallerMetaCache.remove(callId)
    }

    fun cachePeerTokensIfLive(
        peerNumber: String,
        fcmToken: String?,
        webToken: String?,
        overwriteExisting: Boolean = false
    ) {
        val cleanNum = peerNumber.trim()
        val fcm = fcmToken?.trim() ?: ""
        val web = webToken?.trim() ?: ""
        if (cleanNum.isBlank() || (fcm.isBlank() && web.isBlank())) return
        val existing = pushTokenCache[cleanNum]
        if (!overwriteExisting && existing != null && (existing.first.isNotBlank() || existing.second.isNotBlank())) {
            return
        }
        for (variant in ContactsHelper.generateNumberVariations(cleanNum)) {
            if (variant.isBlank()) continue
            val prev = pushTokenCache[variant]
            pushTokenCache[variant] = Pair(
                fcm.ifBlank { prev?.first ?: "" },
                web.ifBlank { prev?.second ?: "" }
            )
        }
        Log.d("CallPeerDirectory", "Cached push tokens for $cleanNum (fcm=${fcm.isNotBlank()}, web=${web.isNotBlank()})")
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
        val cleanNum = CallIdentitySanitizer.cleanNumber(callerNumber)
        val cleanNm = CallIdentitySanitizer.cleanName(callerName)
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

        stateUpdater { curState ->
            val cur = curState.activeCall
            if (cur != null && cur.callId == callId) {
                val patchedNum = CallIdentitySanitizer.cleanNumber(cur.callerNumber).ifBlank { merged.callerNumber }
                val patchedNm = CallIdentitySanitizer.cleanName(cur.callerName)
                    .ifBlank { merged.callerName }
                    .ifBlank { patchedNum }
                val patchedFcm = cur.callerFcmToken.ifBlank { merged.callerFcmToken }
                val patchedWeb = cur.callerWebToken.ifBlank { merged.callerWebToken }
                if (patchedNum != cur.callerNumber || patchedNm != cur.callerName || patchedFcm != cur.callerFcmToken) {
                    curState.copy(
                        activeCall = cur.copy(
                            callerNumber = patchedNum,
                            callerName = patchedNm,
                            callerFcmToken = patchedFcm,
                            callerWebToken = patchedWeb
                        )
                    )
                } else {
                    curState
                }
            } else {
                curState
            }
        }
    }

    fun resolveCallerNumberForCall(callId: String, candidateNumber: String? = null): String {
        val direct = CallIdentitySanitizer.cleanNumber(candidateNumber)
        if (direct.isNotBlank()) return direct
        val fromActive = stateProvider().activeCall
            ?.takeIf { it.callId == callId || callId.isBlank() }?.callerNumber
            ?.let { CallIdentitySanitizer.cleanNumber(it) }
        if (!fromActive.isNullOrBlank()) return fromActive
        val fromCache = incomingCallerMetaCache[callId]?.callerNumber
            ?.let { CallIdentitySanitizer.cleanNumber(it) }
        if (!fromCache.isNullOrBlank()) return fromCache
        val fromBubble = FloatingCallBubbleService.bubbleState.value
            .takeIf { it.activeCallId == callId || callId.isBlank() }?.activeCallerNumber
            ?.let { CallIdentitySanitizer.cleanNumber(it) }
        return fromBubble ?: ""
    }

    fun resolveCallerNameForCall(
        callId: String,
        candidateName: String? = null,
        resolvedNumber: String = ""
    ): String {
        val direct = CallIdentitySanitizer.cleanName(candidateName)
        if (direct.isNotBlank()) return direct
        val fromActive = stateProvider().activeCall
            ?.takeIf { it.callId == callId || callId.isBlank() }?.callerName
            ?.let { CallIdentitySanitizer.cleanName(it) }
        if (!fromActive.isNullOrBlank()) return fromActive
        val fromCache = incomingCallerMetaCache[callId]?.callerName
            ?.let { CallIdentitySanitizer.cleanName(it) }
        if (!fromCache.isNullOrBlank()) return fromCache
        val fromBubble = FloatingCallBubbleService.bubbleState.value
            .takeIf { it.activeCallId == callId || callId.isBlank() }?.activeCallerName
            ?.let { CallIdentitySanitizer.cleanName(it) }
        if (!fromBubble.isNullOrBlank()) return fromBubble
        val num = resolvedNumber.ifBlank { resolveCallerNumberForCall(callId) }
        if (num.isNotBlank()) {
            val fbMgr = FirebaseManager.getInstance(context)
            val contactNm = fbMgr.syncedContacts.value
                .find { ContactsHelper.numbersMatch(it.phoneNumber, num) }?.name
                ?.let { CallIdentitySanitizer.cleanName(it) }
            if (!contactNm.isNullOrBlank()) return contactNm
            val userNm = fbMgr.lookupUserByNumber(num)?.displayName
                ?.let { CallIdentitySanitizer.cleanName(it) }
            if (!userNm.isNullOrBlank()) return userNm
            return num
        }
        return ""
    }

    fun resolveCallTypeForCall(callId: String, candidateType: String? = null): String {
        if (!candidateType.isNullOrBlank()) return candidateType
        stateProvider().activeCall?.takeIf { it.callId == callId }?.callType?.name?.let { return it }
        incomingCallerMetaCache[callId]?.callType?.takeIf { it.isNotBlank() }?.let { return it }
        return "AUDIO"
    }

    fun resolveCallerTokensForCall(
        callId: String,
        callerNumber: String,
        activeCall: CallDto? = stateProvider().activeCall
    ): Pair<String, String> {
        val meta = incomingCallerMetaCache[callId]
        var fcm = activeCall?.callerFcmToken?.takeIf { it.isNotBlank() }
            ?: meta?.callerFcmToken?.takeIf { it.isNotBlank() } ?: ""
        var web = activeCall?.callerWebToken?.takeIf { it.isNotBlank() }
            ?: meta?.callerWebToken?.takeIf { it.isNotBlank() } ?: ""
        if (fcm.isBlank() && web.isBlank() && callerNumber.isNotBlank()) {
            for (v in ContactsHelper.generateNumberVariations(callerNumber)) {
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

    fun resolveCalleeTokens(calleeNumber: String, activeCall: CallDto? = stateProvider().activeCall): Pair<String, String> {
        var fcm = activeCall?.calleeFcmToken?.takeIf { it.isNotBlank() } ?: ""
        var web = activeCall?.calleeWebToken?.takeIf { it.isNotBlank() } ?: ""
        if (fcm.isBlank() && web.isBlank() && calleeNumber.isNotBlank()) {
            for (v in ContactsHelper.generateNumberVariations(calleeNumber)) {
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
}
