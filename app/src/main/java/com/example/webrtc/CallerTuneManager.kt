package com.example.webrtc

import android.content.Context
import android.util.Log
import com.example.data.model.CallStatus
import com.example.data.repository.FirebaseManager
import com.example.util.CallSoundEffectsManager
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Resolves and prepares the callee's caller tune from memory cache,
 * OkHttp REST lookup, and Firestore fallback queries.
 */
internal class CallerTuneManager(
    private val context: Context,
    private val firestore: FirebaseFirestore,
    private val scope: CoroutineScope,
    private val restClient: CallFirestoreRestClient,
    private val stateProvider: () -> WebRtcState,
    private val stateUpdater: ((WebRtcState) -> WebRtcState) -> Unit
) {
    fun resolveAndPrepareCalleeTune(calleeNumber: String) {
        val inMemory = FirebaseManager.getInstance(context).lookupUserByNumber(calleeNumber)
        if (inMemory != null && !inMemory.callerTuneTitle.isNullOrBlank()) {
            applyTune(
                title = inMemory.callerTuneTitle,
                audioBase64 = inMemory.callerTuneAudioBase64,
                audioUrl = inMemory.callerTuneUrl,
                startMs = inMemory.callerTuneStartMs
            )
            return
        }

        scope.launch(Dispatchers.IO) {
            val restTune = restClient.fetchUserTuneViaRest(calleeNumber)
            if (restTune != null && stateProvider().activeCallerTuneTitle.isNullOrBlank()) {
                withContext(Dispatchers.Main) {
                    val curStatus = stateProvider().callStatus
                    if (stateProvider().activeCallerTuneTitle.isNullOrBlank() &&
                        (curStatus == CallStatus.CALLING || curStatus == CallStatus.RINGING)
                    ) {
                        applyTune(restTune.title, restTune.audioBase64, restTune.audioUrl, restTune.startMs)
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

        fun applyFromDoc(doc: DocumentSnapshot?): Boolean {
            val title = doc?.getString("callerTuneTitle")
            val audio = doc?.getString("callerTuneAudioBase64")
            val url = doc?.getString("callerTuneUrl")
            val startMs = doc?.getLong("callerTuneStartMs") ?: 0L
            if (!title.isNullOrBlank() && (!audio.isNullOrBlank() || !url.isNullOrBlank())) {
                applyTune(title, audio, url, startMs)
                return true
            }
            return false
        }

        fun tryDirectLookup(index: Int) {
            if (index >= distinctVars.size) return
            firestore.collection("users").document(distinctVars[index]).get()
                .addOnSuccessListener { doc ->
                    if (!applyFromDoc(doc)) tryDirectLookup(index + 1)
                }
                .addOnFailureListener { tryDirectLookup(index + 1) }
        }

        firestore.collection("users").whereIn("phoneNumber", distinctVars).get()
            .addOnSuccessListener { qs ->
                val docWithTune = qs.documents.firstOrNull { !it.getString("callerTuneTitle").isNullOrBlank() }
                if (docWithTune != null) applyFromDoc(docWithTune) else tryDirectLookup(0)
            }
            .addOnFailureListener { e ->
                Log.w("CallerTuneManager", "whereIn tune lookup failed: ${e.message}")
                tryDirectLookup(0)
            }
    }

    private fun applyTune(title: String, audioBase64: String?, audioUrl: String?, startMs: Long) {
        stateUpdater { it.copy(activeCallerTuneTitle = title) }
        if (stateProvider().callStatus == CallStatus.RINGING) {
            CallSoundEffectsManager.startCallerTune(context, audioBase64, audioUrl, title, startMs)
        } else {
            CallSoundEffectsManager.prepareCallerTune(context, audioBase64, audioUrl, title, startMs)
        }
    }
}
