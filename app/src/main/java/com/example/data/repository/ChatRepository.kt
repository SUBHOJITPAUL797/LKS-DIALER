package com.example.data.repository

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.app.KeyguardManager
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import com.example.MainActivity
import com.example.data.crypto.ChatCryptoManager
import com.example.data.local.*
import com.example.data.model.ChatMessageDto
import com.example.data.model.ChatReceiptDto
import com.example.data.model.GroupDto
import com.example.data.model.UserDto
import com.example.data.p2p.FileTransferProgress
import com.example.data.p2p.P2pFileTransfer
import com.example.data.p2p.TransferMode
import com.example.data.p2p.TransferStatus
import com.example.util.ContactsHelper
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

/**
 * ChatRepository
 *
 * Coordinates End-to-End Encrypted (E2EE) messaging with an Ephemeral Store-and-Forward Relay:
 *
 * 1. Messages are encrypted locally on the sender device via ChatCryptoManager (ECDH + AES-256-GCM).
 * 2. Sent to Firestore under `inboxes/{recipientPhone}/messages/{messageId}`.
 * 3. When recipient receives the message, it is immediately decrypted and persisted to local Room DB.
 * 4. CRITICAL ZERO-RETENTION: The message document is IMMEDIATELY DELETED from Firestore.
 * 5. Recipient posts an ACK to `receipts/{senderPhone}/acks/{ackId}`.
 * 6. Sender receives ACK, updates local Room status to DELIVERED (✓✓) or READ (blue ✓✓),
 *    and IMMEDIATELY DELETES the ACK from Firestore as well.
 */
class ChatRepository private constructor(private val context: Context) {

    companion object {
        private const val TAG = "ChatRepository"
        const val CHAT_NOTIFICATION_CHANNEL_ID = "chat_messages_channel"
        const val KEY_TEXT_REPLY = "key_text_reply"

        @Volatile
        private var INSTANCE: ChatRepository? = null

        fun getInstance(context: Context): ChatRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: ChatRepository(context.applicationContext).also { INSTANCE = it }
            }
        }

        fun extractGifUrl(rawText: String): String? {
            val text = rawText.trim()
            if (text.startsWith("[gif:") && text.endsWith("]")) {
                val inner = text.substring(5, text.length - 1).trim()
                val protocolEnd = if (inner.startsWith("https://", ignoreCase = true)) 8
                                  else if (inner.startsWith("http://", ignoreCase = true)) 7
                                  else 0
                val delimiterIdx = if (protocolEnd > 0) {
                    val colonIdx = inner.indexOf(':', startIndex = protocolEnd)
                    val pipeIdx = inner.indexOf('|', startIndex = protocolEnd)
                    when {
                        colonIdx > 0 && pipeIdx > 0 -> minOf(colonIdx, pipeIdx)
                        colonIdx > 0 -> colonIdx
                        pipeIdx > 0 -> pipeIdx
                        else -> -1
                    }
                } else -1
                return if (delimiterIdx > 0) inner.substring(0, delimiterIdx).trim() else inner
            } else if (text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true)) {
                return text
            }
            return null
        }

        fun extractCleanText(rawText: String): String {
            if (rawText.isBlank()) return ""
            val trimmed = rawText.trim()
            if (trimmed.startsWith("[gif:")) {
                return "🎬 GIF"
            }
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                return if (trimmed.contains("tenor.com", ignoreCase = true) || trimmed.endsWith(".gif", ignoreCase = true)) {
                    "🎬 GIF"
                } else {
                    trimmed
                }
            }
            return try {
                val obj = JSONObject(trimmed)
                when (obj.optString("__wa_type")) {
                    "location" -> {
                        val name = obj.optString("name").ifBlank { obj.optString("address") }
                        if (name.isNotBlank()) "📍 Location: $name" else "📍 Shared Location"
                    }
                    "contact" -> {
                        val name = obj.optString("name")
                        if (name.isNotBlank()) "👤 Contact: $name" else "👤 Shared Contact"
                    }
                    "poll" -> {
                        val question = obj.optString("question")
                        if (question.isNotBlank()) "📊 Poll: $question" else "📊 Poll"
                    }
                    else -> {
                        if (obj.has("text")) {
                            val innerText = obj.optString("text", trimmed)
                            if (innerText != trimmed && innerText.startsWith("{")) {
                                extractCleanText(innerText)
                            } else {
                                innerText
                            }
                        } else {
                            trimmed
                        }
                    }
                }
            } catch (_: Exception) {
                rawText
            }
        }

        fun getCircularBitmap(bitmap: Bitmap): Bitmap {
            val size = Math.min(bitmap.width, bitmap.height)
            val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            val paint = Paint().apply {
                isAntiAlias = true
                shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            val radius = size / 2f
            canvas.drawCircle(radius, radius, radius, paint)
            return output
        }
    }

    private val db = ChatDatabase.getInstance(context)
    private val messageDao = db.messageDao()
    private val conversationDao = db.conversationDao()
    private val cryptoManager = ChatCryptoManager.getInstance(context)
    private val firestore = FirebaseFirestore.getInstance()

    private val repositoryScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Tracks currently open chat screen to suppress notifications & auto-mark READ
    private val _activeChatPeerNumber = MutableStateFlow<String?>(null)
    val activeChatPeerNumber: StateFlow<String?> = _activeChatPeerNumber.asStateFlow()

    @Volatile
    private var isAppInForeground: Boolean = false

    fun setAppForeground(foreground: Boolean) {
        isAppInForeground = foreground
        if (foreground) {
            _activeChatPeerNumber.value?.let { activePeer ->
                if (isUserActivelyViewingPeer(activePeer)) {
                    repositoryScope.launch {
                        markConversationAsRead(activePeer)
                    }
                }
            }
        }
    }

    @Volatile
    private var isUserNearBottom: Boolean = true

    fun setIsAtBottom(atBottom: Boolean) {
        isUserNearBottom = atBottom
    }

    fun muteChat(peerNumber: String, durationMillis: Long = 8 * 60 * 60 * 1000L) {
        val norm = ContactsHelper.normalizePhoneNumber(peerNumber)
        val prefs = context.getSharedPreferences("muted_chats_prefs", Context.MODE_PRIVATE)
        val expiry = if (durationMillis <= 0L) Long.MAX_VALUE else System.currentTimeMillis() + durationMillis
        prefs.edit().putLong("mute_$norm", expiry).apply()
        Log.d(TAG, "Chat muted: $norm until $expiry")
    }

    fun unmuteChat(peerNumber: String) {
        val norm = ContactsHelper.normalizePhoneNumber(peerNumber)
        val prefs = context.getSharedPreferences("muted_chats_prefs", Context.MODE_PRIVATE)
        prefs.edit().remove("mute_$norm").apply()
        Log.d(TAG, "Chat unmuted: $norm")
    }

    fun isChatMuted(peerNumber: String): Boolean {
        val norm = ContactsHelper.normalizePhoneNumber(peerNumber)
        val prefs = context.getSharedPreferences("muted_chats_prefs", Context.MODE_PRIVATE)
        val expiry = prefs.getLong("mute_$norm", 0L)
        if (expiry == 0L) return false
        if (expiry < System.currentTimeMillis()) {
            prefs.edit().remove("mute_$norm").apply()
            return false
        }
        return true
    }

    /**
     * Returns true if the user is in this conversation screen, app is in foreground,
     * screen is on, and device is unlocked.
     */
    fun isUserInConversation(peerNumber: String): Boolean {
        if (!isAppInForeground) return false
        val currentPeer = _activeChatPeerNumber.value ?: return false
        if (!ContactsHelper.numbersMatch(currentPeer, peerNumber)) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == false) return false
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) return false
        return true
    }

    /**
     * Returns true if the user is in this conversation in the foreground.
     */
    fun isUserActivelyViewingPeer(peerNumber: String): Boolean {
        return isUserInConversation(peerNumber)
    }

    /**
     * Checks if the device screen is physically on and unlocked.
     */
    fun isScreenInteractiveAndUnlocked(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == false) return false
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) return false
        return true
    }

    // Real-time typing indicators: peerPhoneNumber -> isTyping
    private val _typingStatus = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val typingStatus: StateFlow<Map<String, Boolean>> = _typingStatus.asStateFlow()

    // Active P2P / relay file transfer progress: messageId -> FileTransferProgress
    private val _activeTransfers = MutableStateFlow<Map<String, FileTransferProgress>>(emptyMap())
    val activeTransfers: StateFlow<Map<String, FileTransferProgress>> = _activeTransfers.asStateFlow()

    enum class TransferSessionStage {
        CONNECTING,
        TRANSFERRING_P2P,
        TRANSFERRING_RELAY,
        COMPLETED,
        CANCELLED,
        FAILED
    }

    private data class TransferSessionRecord(
        val messageId: String,
        val isIncoming: Boolean,
        val stage: TransferSessionStage = TransferSessionStage.CONNECTING,
        val p2p: P2pFileTransfer? = null,
        val job: kotlinx.coroutines.Job? = null
    )

    // Unified per-message transfer FSM tracking active P2P instance, coroutine job, and cancellation
    private val transferSessions = java.util.concurrent.ConcurrentHashMap<String, TransferSessionRecord>()

    private val activeInboxListeners = mutableListOf<ListenerRegistration>()
    private val activeReceiptsListeners = mutableListOf<ListenerRegistration>()
    private val activeTypingListeners = mutableListOf<ListenerRegistration>()
    private val activeGroupListeners = mutableListOf<ListenerRegistration>()
    private var currentListeningPhone: String? = null

    init {
        createNotificationChannel()
        ensureMediaDirectory()
        registerNetworkCallback()
        com.example.ui.screens.chat.ScheduledMessageManager.ensureStarted(context)
        repositoryScope.launch {
            syncOutdatedConversationStatuses()
        }
        // Wire activeTransfers to persistent system notification drawer progress bar
        repositoryScope.launch {
            _activeTransfers.collect { transfersMap ->
                transfersMap.values.forEach { progress ->
                    com.example.services.FileTransferNotificationManager.updateProgress(context, progress)
                }
            }
        }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm?.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.d(TAG, "🌐 Network became available: refreshing chat listeners and pending messages")
                    repositoryScope.launch {
                        val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
                        val phone = currentListeningPhone
                            ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
                            ?: prefs.getString("user_phone", null)
                        if (phone != null) {
                            attachChatListeners(phone, force = true)
                        }
                        fetchPendingMessagesAndReceipts()
                    }
                    try {
                        FirebaseManager.getInstance(context).updateUserPresence(true)
                    } catch (_: Exception) {}
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    /** Returns true if there is any file transfer actively connecting or in progress */
    fun hasActiveTransfers(): Boolean {
        return _activeTransfers.value.values.any {
            it.status == com.example.data.p2p.TransferStatus.CONNECTING ||
            it.status == com.example.data.p2p.TransferStatus.TRANSFERRING
        }
    }

    fun setActiveChatPeer(phoneNumber: String?) {
        val normalized = phoneNumber?.let { ContactsHelper.normalizePhoneNumber(it) }
        _activeChatPeerNumber.value = normalized
        // Only mark as read (and send READ receipt) if the user is ACTIVELY viewing
        // this conversation — app must be in foreground, screen on, device unlocked.
        // This prevents false READ receipts when the composable is recreated in the background
        // (e.g. notification tap reconstructs the screen before the user actually sees it).
        if (normalized != null && isUserInConversation(normalized)) {
            repositoryScope.launch {
                markConversationAsRead(normalized)
            }
        }
    }

    /** Cancel an active P2P or relay file transfer immediately via explicit session transition. */
    fun cancelTransfer(messageId: String) {
        Log.d(TAG, "Transfer cancellation requested for messageId=$messageId")
        val existing = transferSessions[messageId]
        transferSessions[messageId] = TransferSessionRecord(
            messageId = messageId,
            isIncoming = existing?.isIncoming ?: false,
            stage = TransferSessionStage.CANCELLED,
            p2p = existing?.p2p,
            job = existing?.job
        )
        existing?.p2p?.cancel(messageId)
        com.example.services.FileTransferNotificationManager.dismiss(context, messageId)
        _activeTransfers.value = _activeTransfers.value - messageId
        existing?.job?.cancel()
        repositoryScope.launch {
            messageDao.updateMessageStatus(messageId, MessageStatus.FAILED.name)
        }
        Log.d(TAG, "Transfer cancelled: $messageId")
    }

    private fun isTransferCancelled(messageId: String): Boolean {
        return transferSessions[messageId]?.stage == TransferSessionStage.CANCELLED
    }

    private fun updateTransferSession(
        messageId: String,
        isIncoming: Boolean = false,
        stage: TransferSessionStage? = null,
        p2p: P2pFileTransfer? = null,
        clearP2p: Boolean = false,
        job: kotlinx.coroutines.Job? = null
    ) {
        transferSessions.compute(messageId) { _, prev ->
            if (prev?.stage == TransferSessionStage.CANCELLED && stage != TransferSessionStage.COMPLETED && stage != TransferSessionStage.FAILED) {
                prev
            } else {
                TransferSessionRecord(
                    messageId = messageId,
                    isIncoming = prev?.isIncoming ?: isIncoming,
                    stage = stage ?: prev?.stage ?: TransferSessionStage.CONNECTING,
                    p2p = if (clearP2p) null else (p2p ?: prev?.p2p),
                    job = job ?: prev?.job
                )
            }
        }
    }

    private fun finishAndClearTransferSession(messageId: String, clearProgressNow: Boolean = true) {
        transferSessions.remove(messageId)
        if (clearProgressNow) {
            _activeTransfers.value = _activeTransfers.value - messageId
        }
    }

    private fun ensureMediaDirectory(): File {
        val mediaDir = File(context.filesDir, "chat_media")
        if (!mediaDir.exists()) {
            mediaDir.mkdirs()
        }
        return mediaDir
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHAT_NOTIFICATION_CHANNEL_ID,
                "Chat Messages",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "End-to-End Encrypted chat notifications"
                enableVibration(true)
                enableLights(true)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.createNotificationChannel(channel)
        }
    }

    /**
     * Connects real-time listeners for the logged-in user across all number variations.
     */
    @Synchronized
    fun attachChatListeners(myPhoneNumber: String, force: Boolean = false) {
        val normalizedMyPhone = ContactsHelper.normalizePhoneNumber(myPhoneNumber)
        if (!force && currentListeningPhone == normalizedMyPhone && activeInboxListeners.isNotEmpty()) return

        currentListeningPhone = normalizedMyPhone
        detachChatListeners()

        val variations = ContactsHelper.generateNumberVariations(normalizedMyPhone)
        Log.d(TAG, "Attaching ephemeral chat listeners for: $normalizedMyPhone with variations: $variations")

        for (variant in variations) {
            // 1. Inbox Listener: listens for incoming encrypted messages
            val inboxL = firestore.collection("inboxes")
                .document(variant)
                .collection("messages")
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null) return@addSnapshotListener

                    for (change in snapshot.documentChanges) {
                        if (change.type == com.google.firebase.firestore.DocumentChange.Type.ADDED) {
                            val doc = change.document
                            val messageDto = runCatching { doc.toObject(ChatMessageDto::class.java) }.getOrNull()
                            if (messageDto == null) {
                                try { doc.reference.delete() } catch (_: Exception) {}
                                continue
                            }
                            repositoryScope.launch {
                                processIncomingMessage(messageDto, doc.reference)
                            }
                        }
                    }
                }
            activeInboxListeners.add(inboxL)

            // 2. Receipts Listener: listens for DELIVERED and READ receipts
            val recL = firestore.collection("receipts")
                .document(variant)
                .collection("acks")
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null) return@addSnapshotListener

                    for (change in snapshot.documentChanges) {
                        if (change.type == com.google.firebase.firestore.DocumentChange.Type.ADDED) {
                            val doc = change.document
                            val receiptDto = runCatching { doc.toObject(ChatReceiptDto::class.java) }.getOrNull()
                            if (receiptDto == null) {
                                try { doc.reference.delete() } catch (_: Exception) {}
                                continue
                            }
                            repositoryScope.launch {
                                processIncomingReceipt(receiptDto, doc.reference)
                            }
                        }
                    }
                }
            activeReceiptsListeners.add(recL)

            // 3. Typing Status Listener
            val typL = firestore.collection("typingStatus")
                .document(variant)
                .collection("peers")
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null) return@addSnapshotListener
                    val current = _typingStatus.value.toMutableMap()
                    val now = System.currentTimeMillis()

                    snapshot.documents.forEach { doc ->
                        val peer = doc.id
                        val isTyping = doc.getBoolean("isTyping") ?: false
                        val timestamp = doc.getLong("timestamp") ?: 0L
                        // If typing ping is older than 5 seconds, treat as false
                        current[peer] = isTyping && (now - timestamp < 5000)
                    }
                    _typingStatus.value = current
                }
            activeTypingListeners.add(typL)
        }

        // 4. Groups Listener: Real-time listener on Firestore groups where current user is a member
        activeGroupListeners.forEach { try { it.remove() } catch (_: Exception) {} }
        activeGroupListeners.clear()
        for (variant in variations) {
            val grpL = firestore.collection("groups")
                .whereArrayContains("members", variant)
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null) return@addSnapshotListener
                    repositoryScope.launch(Dispatchers.IO) {
                        for (doc in snapshot.documents) {
                            val groupDto = runCatching { doc.toObject(GroupDto::class.java) }.getOrNull() ?: continue
                            syncGroupLocally(groupDto)
                        }
                    }
                }
            activeGroupListeners.add(grpL)
        }

        // 5. Proactively direct-fetch pending messages in case snapshot listener missed anything while backgrounded
        fetchPendingMessagesAndReceipts()

        // 6. Reconcile any existing conversation statuses
        repositoryScope.launch {
            syncOutdatedConversationStatuses()
        }
    }

    @Synchronized
    fun detachChatListeners() {
        activeInboxListeners.forEach { try { it.remove() } catch (_: Exception) {} }
        activeInboxListeners.clear()
        activeReceiptsListeners.forEach { try { it.remove() } catch (_: Exception) {} }
        activeReceiptsListeners.clear()
        activeTypingListeners.forEach { try { it.remove() } catch (_: Exception) {} }
        activeTypingListeners.clear()
        activeGroupListeners.forEach { try { it.remove() } catch (_: Exception) {} }
        activeGroupListeners.clear()
    }

    /**
     * Proactively direct-fetches any pending ephemeral messages and receipts across all phone number variations.
     * Guaranteed to process messages even if snapshot listener was sleeping or app just reconnected.
     */
    fun fetchPendingMessagesAndReceipts() {
        val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
        val myPhone = currentListeningPhone
            ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
            ?: prefs.getString("user_phone", null)
            ?: return

        val variations = ContactsHelper.generateNumberVariations(myPhone)
        repositoryScope.launch {
            for (variant in variations) {
                // Fetch inboxes
                try {
                    val msgSnapshot = firestore.collection("inboxes")
                        .document(variant)
                        .collection("messages")
                        .get()
                        .await()
                    if (!msgSnapshot.isEmpty) {
                        Log.d(TAG, "📥 Proactive fetch found ${msgSnapshot.size()} pending messages for $variant")
                        for (doc in msgSnapshot.documents) {
                            val dto = runCatching { doc.toObject(ChatMessageDto::class.java) }.getOrNull()
                            if (dto != null) {
                                processIncomingMessage(dto, doc.reference)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Proactive message fetch error for $variant: ${e.message}")
                }

                // Fetch receipts
                try {
                    val recSnapshot = firestore.collection("receipts")
                        .document(variant)
                        .collection("acks")
                        .get()
                        .await()
                    if (!recSnapshot.isEmpty) {
                        Log.d(TAG, "📥 Proactive fetch found ${recSnapshot.size()} pending receipts for $variant")
                        for (doc in recSnapshot.documents) {
                            val rDto = runCatching { doc.toObject(ChatReceiptDto::class.java) }.getOrNull()
                            if (rDto != null) {
                                processIncomingReceipt(rDto, doc.reference)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Proactive receipt fetch error for $variant: ${e.message}")
                }
            }
        }
    }

    /**
     * Processes an incoming encrypted message:
     * 1. Decrypts payload
     * 2. Saves to local Room database
     * 3. IMMEDIATELY DELETES document from Firestore (Zero Server Retention)
     * 4. Sends ACK receipt back to sender
     * 5. Displays notification if not in foreground
     */
    private suspend fun processIncomingMessage(
        dto: ChatMessageDto,
        docRef: com.google.firebase.firestore.DocumentReference
    ) {
        if (dto.messageId.isBlank() || dto.ciphertext.isBlank()) {
            try { docRef.delete() } catch (_: Exception) {}
            return
        }

        // Deduplication guard: if already processed and saved in Room DB with valid media on disk, delete ephemeral relay document and skip
        val existingMsg = messageDao.getMessageById(dto.messageId)
        if (existingMsg != null) {
            val isMediaExpected = dto.mediaType in listOf(ChatMediaType.IMAGE.name, ChatMediaType.AUDIO.name, ChatMediaType.DOCUMENT.name, ChatMediaType.STICKER.name)
            val hasValidMedia = !existingMsg.mediaPath.isNullOrBlank() && File(existingMsg.mediaPath).exists()
            if (!isMediaExpected || hasValidMedia) {
                try { docRef.delete().await() } catch (_: Exception) {}
                return
            }
        }

        try {
            // STEP 1: Decrypt message payload (with E2EE public key self-healing if peer used a stale key after reinstall)
            val decryptedRaw = try {
                cryptoManager.decrypt(dto.ciphertext, dto.iv, dto.senderPublicKey)
            } catch (decryptErr: Exception) {
                Log.e(TAG, "E2EE decrypt failed for msg ${dto.messageId}: ${decryptErr.javaClass.simpleName}. Triggering publicKey self-heal.")
                try {
                    val myKey = cryptoManager.getMyPublicKeyBase64()
                    if (myKey.isNotBlank()) {
                        FirebaseManager.getInstance(context).syncChatPublicKey(myKey)
                    }
                    com.example.util.logging.LksLogger.selfHealEvent(
                        subsystem = "CHAT_E2EE",
                        actionName = "INBOX_DECRYPT_KEY_MISMATCH_SELF_HEALED",
                        details = mapOf("messageId" to dto.messageId, "error" to decryptErr.javaClass.simpleName)
                    )
                } catch (_: Exception) {}
                throw decryptErr
            }
            val senderNorm = ContactsHelper.normalizePhoneNumber(dto.senderNumber)
            if (FirebaseManager.getInstance(context).isNumberBlocked(senderNorm)) {
                Log.d(TAG, "🚫 Suppressing incoming message from blocked/spam sender: $senderNorm")
                try { docRef.delete().await() } catch (_: Exception) {}
                return
            }
            val senderLast10 = senderNorm.filter { it.isDigit() }.takeLast(10)
            val isGroupMsg = !dto.groupId.isNullOrBlank()
            val groupTargetId = dto.groupId ?: senderNorm
            val targetConvId = if (isGroupMsg) groupTargetId else senderNorm
            val isCurrentPeer = isUserActivelyViewingPeer(targetConvId)
            var isViewOnce = dto.isViewOnce

            val firebaseManager = FirebaseManager.getInstance(context)
            val registeredUser = firebaseManager.lookupUserByNumber(senderNorm)
            val contactInfo = firebaseManager.contacts.value.find { ContactsHelper.numbersMatch(it.phoneNumber, senderNorm) }
            val resolvedName = registeredUser?.displayName?.ifBlank { null }
                ?: contactInfo?.name?.ifBlank { null }
                ?: senderNorm
            val profilePic = registeredUser?.profilePictureUrl ?: contactInfo?.profilePictureUrl ?: ""

            val existingConv = if (isGroupMsg) conversationDao.getConversation(groupTargetId) else conversationDao.getConversation(senderNorm, senderLast10)
            val targetConvPhone = existingConv?.phoneNumber ?: groupTargetId
            val finalContactName = if (isGroupMsg) (dto.groupName ?: existingConv?.contactName ?: "Group") else resolvedName
            val previewPrefix = if (isGroupMsg) "${dto.senderName ?: resolvedName}: " else ""

            // When peer sends a message to us, all our prior outgoing messages sent up to this message are marked as READ
            val msgTimestamp = maxOf(dto.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis(), System.currentTimeMillis() + 60_000L)
            messageDao.markDeliveredMessagesAsReadUpTo(senderNorm, senderLast10, msgTimestamp, MessageStatus.READ.name)
            val lastOutgoing = messageDao.getLastMessageForConversation(senderNorm, senderLast10)
            if (lastOutgoing != null && lastOutgoing.isOutgoing && lastOutgoing.status == MessageStatus.READ.name) {
                conversationDao.updateLastMessageStatus(senderNorm, senderLast10, MessageStatus.READ.name)
            }

            // Handle incoming Message Edit packets
            if (dto.mediaType == ChatMediaType.EDIT.name) {
                try {
                    val json = JSONObject(decryptedRaw)
                    val originalMessageId = json.optString("originalMessageId", "")
                    val newText = json.optString("newText", "")
                    if (originalMessageId.isNotBlank()) {
                        val existing = messageDao.getMessageById(originalMessageId)
                        val textToUpdate = if (existing != null) {
                            try {
                                val existingJson = JSONObject(existing.text)
                                if (existingJson.has("replyTo")) {
                                    existingJson.put("text", newText)
                                    existingJson.toString()
                                } else newText
                            } catch (_: Exception) { newText }
                        } else newText

                        messageDao.updateMessageText(originalMessageId, textToUpdate)
                        val lastMsg = messageDao.getLastMessageForConversation(targetConvPhone)
                        if (lastMsg != null && lastMsg.id == originalMessageId) {
                            conversationDao.updateLastMessageText(targetConvPhone, newText)
                        }
                        Log.d(TAG, "Message $originalMessageId updated via edit packet from $senderNorm in $targetConvPhone")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse message edit packet: ${e.message}")
                }
                // Zero retention: delete ephemeral edit doc immediately
                try { docRef.delete().await() } catch (_: Exception) {}
                return
            }

            // Handle incoming Message Delete packets
            if (dto.mediaType == ChatMediaType.DELETE.name) {
                try {
                    val json = JSONObject(decryptedRaw)
                    val targetMessageId = json.optString("targetMessageId", "")
                    if (targetMessageId.isNotBlank()) {
                        val existing = messageDao.getMessageById(targetMessageId)
                        if (existing != null) {
                            existing.mediaPath?.let { p -> try { File(p).delete() } catch (_: Exception) {} }
                            val tombstone = "🚫 This message was deleted"
                            messageDao.markMessageDeletedForEveryone(targetMessageId, tombstone)
                            val lastMsg = messageDao.getLastMessageForConversation(targetConvPhone)
                            if (lastMsg != null && lastMsg.id == targetMessageId) {
                                conversationDao.updateLastMessageText(targetConvPhone, tombstone)
                            }
                            Log.d(TAG, "Message $targetMessageId marked deleted for everyone from $senderNorm in $targetConvPhone")
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse message delete packet: ${e.message}")
                }
                try { docRef.delete().await() } catch (_: Exception) {}
                return
            }

            // Handle incoming File Chunks (Large documents / files)
            if (dto.mediaType == ChatMediaType.CHUNK.name) {
                try {
                    val json = JSONObject(decryptedRaw)
                    val parentId = json.getString("parentMessageId")
                    val fileName = json.getString("fileName")
                    val chunkIndex = json.getInt("chunkIndex")
                    val totalChunks = json.getInt("totalChunks")
                    val base64Chunk = json.getString("bytes")
                    val fileSize = json.optLong("fileSize", 0L)

                    val ext = fileName.substringAfterLast('.', "").lowercase()
                    val isAudio = ext in listOf("m4a", "mp3", "aac", "wav", "ogg", "opus")
                    val isImg = ext in listOf("jpg", "jpeg", "png", "webp", "gif")
                    val inferredType = when {
                        isAudio -> ChatMediaType.AUDIO.name
                        isImg -> ChatMediaType.IMAGE.name
                        else -> ChatMediaType.DOCUMENT.name
                    }
                    val placeholderText = when {
                        isAudio -> "Voice message"
                        isImg -> "Photo"
                        else -> fileName
                    }

                    // 1. Insert a placeholder message in Room DB if first chunk arrives so recipient sees card immediately
                    val existingMsg = messageDao.getMessageById(parentId)
                    if (existingMsg == null) {
                        val placeholder = MessageEntity(
                            id = parentId,
                            conversationId = targetConvPhone,
                            senderNumber = dto.senderNumber,
                            recipientNumber = if (isGroupMsg) targetConvPhone else dto.recipientNumber,
                            text = placeholderText,
                            mediaType = inferredType,
                            mediaPath = null,
                            mediaDurationMs = 0L,
                            timestamp = dto.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis(),
                            status = MessageStatus.DELIVERED.name,
                            isOutgoing = false,
                            senderName = if (isGroupMsg) (dto.senderName ?: resolvedName) else null
                        )
                        messageDao.insertMessage(placeholder)
                    }

                    val chunksDir = File(context.cacheDir, "chunks_$parentId")
                    if (!chunksDir.exists()) chunksDir.mkdirs()
                    val partFile = File(chunksDir, "part_$chunkIndex")
                    val bytes = Base64.decode(base64Chunk, Base64.NO_WRAP)
                    partFile.writeBytes(bytes)

                    // 2. Count received chunks and emit incoming progress for progressive unblur
                    var receivedCount = 0
                    for (i in 0 until totalChunks) {
                        if (File(chunksDir, "part_$i").exists()) receivedCount++
                    }

                    val calcTotalBytes = if (fileSize > 0L) fileSize else (totalChunks * 128L * 1024L)
                    val calcTransferredBytes = (receivedCount.toFloat() / totalChunks.coerceAtLeast(1) * calcTotalBytes).toLong()
                    val calcPercent = (receivedCount * 100 / totalChunks.coerceAtLeast(1)).coerceIn(0, 100)

                    _activeTransfers.value = _activeTransfers.value + (parentId to FileTransferProgress(
                        messageId = parentId,
                        fileName = fileName,
                        totalBytes = calcTotalBytes,
                        transferredBytes = calcTransferredBytes,
                        status = if (receivedCount == totalChunks) TransferStatus.DONE else TransferStatus.TRANSFERRING,
                        mode = TransferMode.RELAY,
                        isIncoming = true
                    ))

                    // Check if all chunks have arrived
                    var allPresent = (receivedCount == totalChunks)

                    if (allPresent) {
                        val prefix = when {
                            isAudio -> "voice_"
                            isImg -> "img_"
                            else -> "doc_"
                        }
                        val finalFile = File(ensureMediaDirectory(), "${prefix}${parentId}.$ext")
                        FileOutputStream(finalFile).use { fos ->
                            for (i in 0 until totalChunks) {
                                val part = File(chunksDir, "part_$i")
                                if (part.exists()) {
                                    fos.write(part.readBytes())
                                    part.delete()
                                }
                            }
                        }
                        try { chunksDir.delete() } catch (_: Exception) {}

                        val resolvedType = when {
                            isAudio -> ChatMediaType.AUDIO.name
                            isImg -> ChatMediaType.IMAGE.name
                            else -> ChatMediaType.DOCUMENT.name
                        }
                        val resolvedText = when {
                            isAudio -> "Voice message"
                            isImg -> if (fileName.startsWith("img_")) "Photo" else fileName
                            else -> fileName
                        }
                        val summaryText = when {
                            isAudio -> "🎤 Voice message"
                            isImg -> "📷 Photo"
                            else -> "📄 $fileName"
                        }

                        // Update placeholder with assembled file path and resolved media type
                        messageDao.updateMessageMediaAndType(parentId, finalFile.absolutePath, resolvedType)
                        val messageEntity = messageDao.getMessageById(parentId) ?: MessageEntity(
                            id = parentId,
                            conversationId = targetConvPhone,
                            senderNumber = dto.senderNumber,
                            recipientNumber = if (isGroupMsg) targetConvPhone else dto.recipientNumber,
                            text = resolvedText,
                            mediaType = resolvedType,
                            mediaPath = finalFile.absolutePath,
                            mediaDurationMs = 0L,
                            timestamp = dto.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis(),
                            status = MessageStatus.DELIVERED.name,
                            isOutgoing = false,
                            senderName = if (isGroupMsg) (dto.senderName ?: resolvedName) else null
                        )
                        repositoryScope.launch {
                            delay(3000)
                            _activeTransfers.value = _activeTransfers.value - parentId
                        }

                        // Update conversation summary
                        val unreadCount = if (isCurrentPeer) 0 else ((existingConv?.unreadCount ?: 0) + 1)
                        val convEntity = ConversationEntity(
                            phoneNumber = targetConvPhone,
                            contactName = finalContactName,
                            profilePicUrl = if (isGroupMsg) existingConv?.profilePicUrl ?: "" else profilePic,
                            lastMessageText = "$previewPrefix$summaryText",
                            lastMessageType = resolvedType,
                            lastMessageTimestamp = messageEntity.timestamp,
                            lastMessageStatus = messageEntity.status,
                            lastMessageIsOutgoing = false,
                            unreadCount = unreadCount,
                            isPinned = existingConv?.isPinned ?: false,
                            disappearingDuration = existingConv?.disappearingDuration ?: 0L,
                            isGroup = isGroupMsg || (existingConv?.isGroup ?: false),
                            groupAdminPhone = existingConv?.groupAdminPhone
                        )
                        conversationDao.upsertConversation(convEntity)

                        // Send DELIVERED receipt for the parent message
                        sendReceipt(dto.senderNumber, parentId, MessageStatus.DELIVERED.name)
                        if (isCurrentPeer) {
                            sendReceipt(dto.senderNumber, parentId, MessageStatus.READ.name)
                        }

                        // Show notification if in background
                        if (!isCurrentPeer) {
                            showIncomingMessageNotification(
                                senderNumber = targetConvPhone,
                                senderName = finalContactName,
                                messageText = "$previewPrefix$summaryText",
                                messageType = resolvedType,
                                profilePicUrl = if (isGroupMsg) existingConv?.profilePicUrl ?: "" else profilePic
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to process file chunk: ${e.message}")
                }
                // Zero retention: delete chunk doc from Firestore immediately
                try { docRef.delete().await() } catch (_: Exception) {}
                return
            }

            // Handle incoming P2P file transfer offer (WebRTC DataChannel)
            if (dto.mediaType == ChatMediaType.P2P_OFFER.name) {
                try {
                    val json = JSONObject(decryptedRaw)
                    val sessionId = json.getString("sessionId")
                    val fileName = json.optString("fileName", "file")
                    val fileSize = json.optLong("fileSize", 0L)
                    val parentMessageId = json.optString("messageId", sessionId)
                    val offerSdp = json.optString("offerSdp", "").takeIf { it.isNotBlank() }
                    val offerMediaType = json.optString("mediaType", ChatMediaType.DOCUMENT.name)
                    val caption = json.optString("caption", "")
                    val duration = json.optLong("duration", 0L)

                    Log.d(TAG, "P2P_OFFER received for sessionId=$sessionId mediaType=$offerMediaType fileName=$fileName hasOfferSdp=${offerSdp != null}")

                    val displayMsgText = when (offerMediaType) {
                        ChatMediaType.IMAGE.name -> if (caption.isNotBlank()) caption else ""
                        ChatMediaType.AUDIO.name -> "Voice message"
                        ChatMediaType.STICKER.name -> if (caption.isNotBlank()) caption else "Sticker"
                        else -> fileName
                    }
                    val summaryText = when (offerMediaType) {
                        ChatMediaType.IMAGE.name -> if (caption.isNotBlank()) "📷 $caption" else "📷 Photo"
                        ChatMediaType.AUDIO.name -> "🎤 Voice message"
                        ChatMediaType.STICKER.name -> if (caption.isNotBlank()) "🦄 $caption" else "🦄 Sticker"
                        else -> "📄 $fileName"
                    }
                    val filePrefix = when (offerMediaType) {
                        ChatMediaType.IMAGE.name -> "img_"
                        ChatMediaType.AUDIO.name -> "voice_"
                        ChatMediaType.STICKER.name -> "sticker_"
                        else -> "doc_"
                    }

                    // Insert a placeholder message into Room DB if not already present with assembled file
                    val existing = messageDao.getMessageById(parentMessageId)
                    val receivingPlaceholder = existing ?: MessageEntity(
                        id = parentMessageId,
                        conversationId = targetConvPhone,
                        senderNumber = dto.senderNumber,
                        recipientNumber = if (isGroupMsg) targetConvPhone else dto.recipientNumber,
                        text = displayMsgText,
                        mediaType = offerMediaType,
                        mediaPath = null,
                        mediaDurationMs = duration,
                        timestamp = dto.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis(),
                        status = MessageStatus.DELIVERED.name,
                        isOutgoing = false,
                        senderName = if (isGroupMsg) (dto.senderName ?: resolvedName) else null
                    )
                    if (existing == null || existing.mediaPath.isNullOrBlank()) {
                        messageDao.insertMessage(receivingPlaceholder)
                    }

                    // Emit progress: CONNECTING
                    val initProgress = FileTransferProgress(
                        messageId = parentMessageId, fileName = fileName,
                        totalBytes = fileSize, status = TransferStatus.CONNECTING,
                        mode = TransferMode.P2P, isIncoming = true
                    )
                    _activeTransfers.value = _activeTransfers.value + (parentMessageId to initProgress)

                    // Spin up receiver DataChannel transfer under unified transfer session FSM
                    val p2p = P2pFileTransfer(context)
                    updateTransferSession(
                        messageId = parentMessageId,
                        isIncoming = true,
                        stage = TransferSessionStage.CONNECTING,
                        p2p = p2p
                    )
                    p2p.receiveFile(
                        sessionId = sessionId,
                        initialOfferSdp = offerSdp,
                        initialFileName = fileName,
                        initialFileSize = fileSize,
                        filePrefix = filePrefix,
                        outputDir = ensureMediaDirectory(),
                        onProgress = { progress ->
                            if (!isTransferCancelled(parentMessageId)) {
                                updateTransferSession(parentMessageId, isIncoming = true, stage = TransferSessionStage.TRANSFERRING_P2P)
                                repositoryScope.launch(Dispatchers.Main) {
                                    _activeTransfers.value = _activeTransfers.value + (parentMessageId to progress)
                                }
                            }
                        },
                        onComplete = { assembledFile, _ ->
                            repositoryScope.launch {
                                finishAndClearTransferSession(parentMessageId, clearProgressNow = false)
                                if (assembledFile != null) {
                                    // Update Room DB with the real file path
                                    messageDao.updateMessageMedia(parentMessageId, assembledFile.absolutePath)
                                    // Send DELIVERED receipt to sender so sender tick turns double
                                    sendReceipt(dto.senderNumber, parentMessageId, MessageStatus.DELIVERED.name)
                                    if (isCurrentPeer) {
                                        sendReceipt(dto.senderNumber, parentMessageId, MessageStatus.READ.name)
                                    }

                                    // Update conversation summary in Room DB
                                    val unreadCount = if (isCurrentPeer) 0 else ((existingConv?.unreadCount ?: 0) + 1)
                                    val convEntity = ConversationEntity(
                                        phoneNumber = targetConvPhone,
                                        contactName = finalContactName,
                                        profilePicUrl = if (isGroupMsg) existingConv?.profilePicUrl ?: "" else profilePic,
                                        lastMessageText = "$previewPrefix$summaryText",
                                        lastMessageType = offerMediaType,
                                        lastMessageTimestamp = receivingPlaceholder.timestamp,
                                        lastMessageStatus = MessageStatus.DELIVERED.name,
                                        lastMessageIsOutgoing = false,
                                        unreadCount = unreadCount,
                                        isPinned = existingConv?.isPinned ?: false,
                                        disappearingDuration = existingConv?.disappearingDuration ?: 0L,
                                        isGroup = isGroupMsg || (existingConv?.isGroup ?: false),
                                        groupAdminPhone = existingConv?.groupAdminPhone
                                    )
                                    conversationDao.upsertConversation(convEntity)

                                    if (!isCurrentPeer) {
                                        showIncomingMessageNotification(
                                            senderNumber = targetConvPhone,
                                            senderName = finalContactName,
                                            messageText = "$previewPrefix$summaryText",
                                            messageType = offerMediaType,
                                            profilePicUrl = if (isGroupMsg) existingConv?.profilePicUrl ?: "" else profilePic
                                        )
                                    }

                                    // Remove from active transfers after short delay (UI sees DONE state)
                                    delay(3000)
                                    _activeTransfers.value = _activeTransfers.value - parentMessageId
                                    Log.d(TAG, "P2P $offerMediaType received: ${assembledFile.absolutePath}")
                                } else {
                                    Log.w(TAG, "P2P receive failed for $parentMessageId")
                                    _activeTransfers.value = _activeTransfers.value - parentMessageId
                                    val currentMsg = messageDao.getMessageById(parentMessageId)
                                    if (currentMsg != null && currentMsg.mediaPath.isNullOrBlank()) {
                                        messageDao.updateMessageStatus(parentMessageId, MessageStatus.FAILED.name)
                                    }
                                }
                            }
                        }
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to handle P2P_OFFER: ${e.message}")
                }
                // Zero retention: delete P2P_OFFER signal doc immediately
                try { docRef.delete().await() } catch (_: Exception) {}
                return
            }

            var displayText = decryptedRaw
            var localMediaPath: String? = null
            var durationMs = dto.mediaDurationMs

            // Handle structured JSON payloads (Images, Stickers, and Audio Notes)
            if (dto.mediaType == ChatMediaType.IMAGE.name) {
                try {
                    val json = JSONObject(decryptedRaw)
                    if (json.has("isViewOnce")) {
                        isViewOnce = isViewOnce || json.optBoolean("isViewOnce", false)
                    }
                    displayText = json.optString("caption", "Photo")
                    val ext = json.optString("ext", "jpg")
                    val base64Data = json.optString("bytes", "")
                    if (base64Data.isNotBlank()) {
                        val imgFile = File(ensureMediaDirectory(), "img_${dto.messageId}.$ext")
                        val bytes = Base64.decode(base64Data, Base64.NO_WRAP)
                        FileOutputStream(imgFile).use { it.write(bytes) }
                        localMediaPath = imgFile.absolutePath
                    }
                } catch (_: Exception) {
                    // Non-JSON image: can be a GIF payload "[gif:url]" or direct URL "http..."
                    displayText = decryptedRaw.ifBlank { "Photo" }
                    val gifUrl = extractGifUrl(decryptedRaw)
                    if (!gifUrl.isNullOrBlank()) {
                        repositoryScope.launch(Dispatchers.IO) {
                            try {
                                val targetFile = File(ensureMediaDirectory(), "gif_${dto.messageId}.gif")
                                if (!targetFile.exists()) {
                                    val url = java.net.URL(gifUrl)
                                    val conn = url.openConnection() as java.net.HttpURLConnection
                                    conn.connectTimeout = 10000
                                    conn.readTimeout = 10000
                                    if (conn.responseCode == 200) {
                                        conn.inputStream.use { input ->
                                            FileOutputStream(targetFile).use { output ->
                                                input.copyTo(output)
                                            }
                                        }
                                        messageDao.updateMessageMedia(dto.messageId, targetFile.absolutePath)
                                    }
                                }
                            } catch (_: Exception) {}
                        }
                    }
                }
            } else if (dto.mediaType == ChatMediaType.STICKER.name) {
                try {
                    val json = JSONObject(decryptedRaw)
                    displayText = json.optString("caption", "Sticker")
                    val ext = json.optString("ext", "png")
                    val base64Data = json.optString("bytes", "")
                    if (base64Data.isNotBlank()) {
                        val stickerFile = File(ensureMediaDirectory(), "sticker_${dto.messageId}.$ext")
                        val bytes = Base64.decode(base64Data, Base64.NO_WRAP)
                        FileOutputStream(stickerFile).use { it.write(bytes) }
                        localMediaPath = stickerFile.absolutePath
                    }
                } catch (_: Exception) {
                    displayText = decryptedRaw.ifBlank { "Sticker" }
                }
            } else if (dto.mediaType == ChatMediaType.AUDIO.name) {
                try {
                    val json = JSONObject(decryptedRaw)
                    displayText = "Voice message"
                    durationMs = json.optLong("duration", dto.mediaDurationMs)
                    val base64Data = json.optString("bytes", "")
                    if (base64Data.isNotBlank()) {
                        val audioFile = File(ensureMediaDirectory(), "voice_${dto.messageId}.m4a")
                        val bytes = Base64.decode(base64Data, Base64.NO_WRAP)
                        FileOutputStream(audioFile).use { it.write(bytes) }
                        localMediaPath = audioFile.absolutePath
                    }
                } catch (_: Exception) {
                    displayText = "Voice message"
                }
            } else if (dto.mediaType == ChatMediaType.DOCUMENT.name) {
                try {
                    val json = JSONObject(decryptedRaw)
                    val fileName = json.optString("fileName", "Document")
                    displayText = fileName
                    val base64Data = json.optString("bytes", "")
                    if (base64Data.isNotBlank()) {
                        val ext = fileName.substringAfterLast('.', "bin")
                        val docFile = File(ensureMediaDirectory(), "doc_${dto.messageId}.$ext")
                        val bytes = Base64.decode(base64Data, Base64.NO_WRAP)
                        FileOutputStream(docFile).use { it.write(bytes) }
                        localMediaPath = docFile.absolutePath
                    }
                } catch (_: Exception) {
                    displayText = "Document"
                }
            }

            // Messages upon arrival are ALWAYS DELIVERED first so the sender sees double grey ticks.
            // Only if user is actively watching this conversation right now in the foreground,
            // we upgrade TEXT messages to READ.
            val initialStatus = MessageStatus.DELIVERED.name
            val unreadCount = if (isCurrentPeer) 0 else ((existingConv?.unreadCount ?: 0) + 1)

            // STEP 2: Save to local Room DB
            val messageEntity = MessageEntity(
                id = dto.messageId,
                conversationId = targetConvPhone,
                senderNumber = dto.senderNumber,
                recipientNumber = targetConvPhone,
                text = displayText,
                mediaType = dto.mediaType,
                mediaPath = localMediaPath,
                mediaDurationMs = durationMs,
                timestamp = dto.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis(),
                status = if (isCurrentPeer && !isViewOnce) MessageStatus.READ.name else initialStatus,
                isOutgoing = false,
                expiresAt = dto.expiresAt,
                senderName = if (isGroupMsg) (dto.senderName ?: resolvedName) else null,
                isViewOnce = isViewOnce,
                isViewOnceOpened = false
            )
            messageDao.insertMessage(messageEntity)

            // For TEXT messages that contain reply metadata (JSON), extract just the visible text
            // so notifications and conversation previews show plain text, not raw JSON
            val notificationDisplayText = if (dto.mediaType == ChatMediaType.TEXT.name) {
                try {
                    val obj = JSONObject(displayText)
                    obj.optString("text", displayText)
                } catch (_: Exception) { displayText }
            } else displayText

            val convEntity = ConversationEntity(
                phoneNumber = targetConvPhone,
                contactName = finalContactName,
                profilePicUrl = if (isGroupMsg) existingConv?.profilePicUrl ?: "" else profilePic,
                lastMessageText = if (isViewOnce) {
                    "$previewPrefix① Photo"
                } else when (dto.mediaType) {
                    ChatMediaType.IMAGE.name -> "$previewPrefix${if (displayText.startsWith("[gif:")) "🎬 GIF" else "📷 Photo"}"
                    ChatMediaType.AUDIO.name -> "$previewPrefix🎤 Voice message"
                    ChatMediaType.DOCUMENT.name -> "$previewPrefix📄 $displayText"
                    ChatMediaType.STICKER.name -> "$previewPrefix🦄 Sticker"
                    else -> "$previewPrefix$notificationDisplayText"
                },
                lastMessageType = dto.mediaType,
                lastMessageTimestamp = messageEntity.timestamp,
                lastMessageStatus = messageEntity.status,
                lastMessageIsOutgoing = false,
                unreadCount = unreadCount,
                isPinned = existingConv?.isPinned ?: false,
                disappearingDuration = existingConv?.disappearingDuration ?: 0L,
                isGroup = isGroupMsg || (existingConv?.isGroup ?: false),
                groupAdminPhone = existingConv?.groupAdminPhone
            )
            conversationDao.upsertConversation(convEntity)

            // STEP 3: Delete ephemeral message from Firestore
            docRef.delete().await()

            // STEP 4: Send ACK back to sender (always confirms DELIVERED first)
            sendReceipt(
                recipientNumber = dto.senderNumber,
                messageId = dto.messageId,
                status = MessageStatus.DELIVERED.name
            )

            if (isCurrentPeer && !isViewOnce) {
                // If user is actively watching this conversation right now in the foreground,
                // auto-mark message as READ and send the READ receipt to the peer for standard messages
                sendReceipt(
                    recipientNumber = dto.senderNumber,
                    messageId = dto.messageId,
                    status = MessageStatus.READ.name
                )
            } else {
                // STEP 5: Always show notification if conversation is NOT open in foreground
                showIncomingMessageNotification(
                    senderNumber = targetConvPhone,
                    senderName = finalContactName,
                    messageText = if (isViewOnce) {
                        "$previewPrefix① Photo"
                    } else when (dto.mediaType) {
                        ChatMediaType.IMAGE.name -> "$previewPrefix${if (displayText.startsWith("[gif:")) "🎬 GIF" else if (displayText.isNotBlank()) "📷 $displayText" else "📷 Photo"}"
                        ChatMediaType.AUDIO.name -> "$previewPrefix🎤 Voice message"
                        ChatMediaType.DOCUMENT.name -> "$previewPrefix📄 $displayText"
                        ChatMediaType.STICKER.name -> "$previewPrefix🦄 Sticker"
                        else -> "$previewPrefix$notificationDisplayText"
                    },
                    messageType = dto.mediaType
                )
            }

        } catch (e: Exception) {
            Log.e(TAG, "Failed to decrypt/process incoming message: ${e.message}", e)
            // Even if decryption fails, delete corrupted message from relay so it doesn't loop
            try { docRef.delete() } catch (_: Exception) {}
        }
    }

    /**
     * Processes an incoming delivery / read receipt:
     * 1. Updates message status in Room DB
     * 2. Updates conversation summary
     * 3. IMMEDIATELY DELETES receipt from Firestore
     */
    private suspend fun processIncomingReceipt(
        receipt: ChatReceiptDto,
        docRef: com.google.firebase.firestore.DocumentReference
    ) {
        if (receipt.messageId.isBlank()) {
            try { docRef.delete() } catch (_: Exception) {}
            return
        }

        try {
            val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
            val myPhone = currentListeningPhone
                ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
                ?: prefs.getString("user_phone", null)
                ?: ""

            val isSenderMe = ContactsHelper.numbersMatch(receipt.senderNumber, myPhone)
            val peerRaw = if (!isSenderMe && receipt.senderNumber.isNotBlank()) {
                receipt.senderNumber
            } else {
                receipt.recipientNumber
            }
            val peerNorm = ContactsHelper.normalizePhoneNumber(peerRaw)
            val last10 = peerNorm.filter { it.isDigit() }.takeLast(10)

            val specificMsg = if (receipt.messageId != "all") messageDao.getMessageById(receipt.messageId) else null
            val cId = specificMsg?.conversationId ?: peerNorm
            val cLast10 = cId.filter { it.isDigit() }.takeLast(10)

            if (receipt.messageId != "all") {
                if (receipt.status == "VIEW_ONCE_OPENED") {
                    messageDao.markViewOnceOpened(receipt.messageId)
                    messageDao.updateMessageStatus(receipt.messageId, MessageStatus.READ.name)
                } else {
                    messageDao.updateMessageStatus(receipt.messageId, receipt.status)
                }
                if (specificMsg != null) {
                    if (receipt.status == MessageStatus.READ.name || receipt.status == "VIEW_ONCE_OPENED") {
                        // Mark messages sent up to this message's timestamp as READ (with clock skew buffer)
                        val upTo = maxOf(specificMsg.timestamp, receipt.timestamp, System.currentTimeMillis() + 60_000L)
                        messageDao.markDeliveredMessagesAsReadUpTo(cId, cLast10, upTo, MessageStatus.READ.name)
                        conversationDao.updateLastMessageStatus(cId, cLast10, MessageStatus.READ.name)
                    } else if (receipt.status == MessageStatus.DELIVERED.name) {
                        conversationDao.updateLastMessageStatus(cId, cLast10, MessageStatus.DELIVERED.name)
                    }
                }
            } else if (receipt.status == MessageStatus.READ.name) {
                // If "all" READ receipt, mark messages sent up to receipt timestamp with clock skew tolerance
                val upToTs = maxOf(receipt.timestamp, System.currentTimeMillis() + 60_000L)
                messageDao.markDeliveredMessagesAsReadUpTo(peerNorm, last10, upToTs, MessageStatus.READ.name)
                conversationDao.updateLastMessageStatus(peerNorm, last10, MessageStatus.READ.name)
            }

            // Sync the conversation entity's lastMessageStatus so the Chat tab list
            // reflects the updated ticks (Delivered or Read double blue ticks)
            val lastMsg = messageDao.getLastMessageForConversation(cId, cLast10)
                ?: messageDao.getLastMessageForConversation(peerNorm, last10)
            if (lastMsg != null && lastMsg.isOutgoing) {
                conversationDao.updateLastMessageStatus(cId, cLast10, lastMsg.status)
                conversationDao.updateLastMessageStatus(peerNorm, last10, lastMsg.status)
            }

            // Delete receipt from Firestore immediately
            docRef.delete()
            Log.d(TAG, "Receipt for ${receipt.messageId} (${receipt.status}) processed and deleted from Firestore")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to process receipt: ${e.message}")
        }
    }

    /**
     * Sends an ephemeral receipt (DELIVERED or READ) to peer's receipts inbox.
     * Writes across recipient variations and triggers instant high-priority FCM receipt push.
     */
    private fun sendReceipt(recipientNumber: String, messageId: String, status: String) {
        val normalized = ContactsHelper.normalizePhoneNumber(recipientNumber)
        val targetUser = FirebaseManager.getInstance(context).lookupUserByNumber(recipientNumber)
        val canonicalRecipient = targetUser?.phoneNumber?.takeIf { it.isNotBlank() } ?: normalized

        val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
        val myPhone = currentListeningPhone
            ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
            ?: prefs.getString("user_phone", null)
            ?: return

        if (currentListeningPhone == null) {
            currentListeningPhone = ContactsHelper.normalizePhoneNumber(myPhone)
        }

        val receiptId = UUID.randomUUID().toString()

        val receiptDto = ChatReceiptDto(
            receiptId = receiptId,
            messageId = messageId,
            senderNumber = myPhone,
            recipientNumber = canonicalRecipient,
            status = status,
            timestamp = System.currentTimeMillis()
        )

        // Write to canonical recipient and variations so receipt is guaranteed to be received
        val targetVariants = ContactsHelper.generateNumberVariations(canonicalRecipient).take(4)
        for (variant in targetVariants) {
            firestore.collection("receipts")
                .document(variant)
                .collection("acks")
                .document(receiptId)
                .set(receiptDto)
                .addOnSuccessListener {
                    Log.d(TAG, "Receipt sent successfully to $variant: msgId=$messageId, status=$status")
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Failed to send receipt to $variant: ${e.message}")
                }
        }

        // Send instant high-priority FCM push receipt so sender immediately sees double tick / blue tick
        sendFcmReceipt(
            recipientPhone = canonicalRecipient,
            senderPhone = myPhone,
            messageId = messageId,
            status = status
        )
    }

    /**
     * Sends a high-priority FCM receipt notification back to the message sender.
     */
    private fun sendFcmReceipt(
        recipientPhone: String,
        senderPhone: String,
        messageId: String,
        status: String
    ) {
        val workerUrl = com.example.webrtc.WebRtcEngine.getEffectiveWorkerUrl()
        val workerSecret = com.example.webrtc.WebRtcEngine.getEffectiveWorkerSecret()
        if (workerUrl.isBlank()) return

        val firebaseManager = FirebaseManager.getInstance(context)
        repositoryScope.launch(Dispatchers.IO) {
            try {
                var recipientUser = firebaseManager.lookupUserByNumber(recipientPhone)
                var token = recipientUser?.fcmToken ?: ""
                var webToken = recipientUser?.webToken ?: ""

                // Fallback: query Firestore directly if token is missing from in-memory cache
                if (token.isBlank() && webToken.isBlank()) {
                    val cleanDigits = ContactsHelper.normalizePhoneNumber(recipientPhone)
                    val variations = ContactsHelper.generateNumberVariations(cleanDigits)
                    for (variant in variations) {
                        try {
                            val doc = firestore.collection("users").document(variant).get().await()
                            val u = doc.toObject(UserDto::class.java)
                            if (u != null && (!u.fcmToken.isNullOrBlank() || !u.webToken.isNullOrBlank())) {
                                token = u.fcmToken ?: ""
                                webToken = u.webToken ?: ""
                                break
                            }
                        } catch (_: Exception) {}
                    }
                }

                if (token.isBlank() && webToken.isBlank()) {
                    Log.d(TAG, "sendFcmReceipt: No FCM token for $recipientPhone, skipping receipt push")
                    return@launch
                }

                var conn: java.net.HttpURLConnection? = null
                try {
                    val url = java.net.URL(workerUrl)
                    conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("X-Worker-Secret", workerSecret)
                        connectTimeout = 5000
                        readTimeout = 5000
                        doOutput = true
                    }
                    val json = JSONObject().apply {
                        if (token.isNotBlank()) put("token", token)
                        if (webToken.isNotBlank()) put("webToken", webToken)
                        put("type", "chat_receipt")
                        put("callerNumber", senderPhone)
                        put("recipientNumber", recipientPhone)
                        put("messageId", messageId)
                        put("mediaType", status)
                        put("reason", status)
                    }.toString()

                    conn.outputStream.use { it.write(json.toByteArray()) }
                    Log.d(TAG, "Receipt FCM push sent: msgId=$messageId, status=$status to $recipientPhone, code=${conn.responseCode}")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to send receipt FCM push: ${e.message}")
                } finally {
                    conn?.disconnect()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error in sendFcmReceipt: ${e.message}")
            }
        }
    }

    /**
     * Public API: Sends an End-to-End Encrypted message.
     */
    suspend fun sendMessage(
        recipientNumber: String,
        recipientName: String,
        text: String,
        mediaType: ChatMediaType = ChatMediaType.TEXT,
        mediaFile: File? = null,
        mediaDurationMs: Long = 0L,
        isViewOnce: Boolean = false,
        customTimestampMs: Long? = null
    ): Result<MessageEntity> = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
        val myPhone = currentListeningPhone
            ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
            ?: prefs.getString("user_phone", null)
            ?: return@withContext Result.failure(IllegalStateException("Current user not logged in"))

        val isGroup = recipientNumber.startsWith("group_") || (conversationDao.getConversation(recipientNumber)?.isGroup == true)
        val normRecipient = if (isGroup) recipientNumber else ContactsHelper.normalizePhoneNumber(recipientNumber)
        val recipientLast10 = if (isGroup) "" else normRecipient.filter { it.isDigit() }.takeLast(10)
        val firebaseManager = FirebaseManager.getInstance(context)
        val targetUser = if (isGroup) null else firebaseManager.lookupUserByNumber(recipientNumber)
        val canonicalRecipient = if (isGroup) recipientNumber else (targetUser?.phoneNumber?.takeIf { it.isNotBlank() } ?: normRecipient)

        val messageId = UUID.randomUUID().toString()
        val now = customTimestampMs ?: System.currentTimeMillis()

        // Replying or sending to a recipient confirms user has read all prior incoming messages from them
        try {
            markConversationAsRead(canonicalRecipient)
        } catch (_: Exception) {}

        // 1. Resolve Recipient's Public Key
        val recipientPublicKey = if (!isGroup) {
            targetUser?.publicKey?.takeIf { it.isNotBlank() }
                ?: resolvePeerPublicKey(canonicalRecipient)
                ?: return@withContext Result.failure(IllegalStateException("Recipient does not have E2EE key registered"))
        } else ""

        // 2. Prepare Payload and Media
        var payloadToEncrypt = text
        var localSavedPath: String? = null

        if (!isGroup && mediaFile != null && mediaFile.exists()) {
            val isAudio = mediaType == ChatMediaType.AUDIO
            val isImage = mediaType == ChatMediaType.IMAGE
            val isSticker = mediaType == ChatMediaType.STICKER

            val savedFile = when {
                isImage -> {
                    val isAnimatedOrLossless = mediaFile.extension.equals("gif", ignoreCase = true) ||
                                               mediaFile.extension.equals("webp", ignoreCase = true) ||
                                               mediaFile.extension.equals("png", ignoreCase = true)
                    if (isAnimatedOrLossless) {
                        val ext = mediaFile.extension.ifBlank { "gif" }
                        val target = File(ensureMediaDirectory(), "img_$messageId.$ext")
                        mediaFile.copyTo(target, overwrite = true)
                        target
                    } else {
                        val target = File(ensureMediaDirectory(), "img_$messageId.jpg")
                        com.example.util.ImageUtils.compressAndSaveChatImage(
                            inputFile = mediaFile,
                            outputFile = target,
                            maxDimension = 1600,
                            targetMaxBytes = 450 * 1024
                        )
                        target
                    }
                }
                isSticker -> {
                    val ext = mediaFile.extension.ifBlank { "png" }
                    val target = File(ensureMediaDirectory(), "sticker_$messageId.$ext")
                    mediaFile.copyTo(target, overwrite = true)
                    target
                }
                isAudio -> {
                    val target = File(ensureMediaDirectory(), "voice_$messageId.m4a")
                    mediaFile.copyTo(target, overwrite = true)
                    target
                }
                else -> {
                    val ext = mediaFile.extension.ifBlank { "bin" }
                    val target = File(ensureMediaDirectory(), "doc_${messageId}.$ext")
                    mediaFile.copyTo(target, overwrite = true)
                    target
                }
            }
            localSavedPath = savedFile.absolutePath

            if (isGroup) {
                val bytes = savedFile.readBytes()
                val base64Data = Base64.encodeToString(bytes, Base64.NO_WRAP)
                payloadToEncrypt = when {
                    isImage -> JSONObject().apply {
                        put("caption", text)
                        put("bytes", base64Data)
                        put("ext", savedFile.extension.ifBlank { "jpg" })
                        put("isViewOnce", isViewOnce)
                    }.toString()
                    isSticker -> JSONObject().apply {
                        put("caption", text.ifBlank { "Sticker" })
                        put("bytes", base64Data)
                        put("ext", savedFile.extension.ifBlank { "png" })
                    }.toString()
                    isAudio -> JSONObject().apply {
                        put("duration", mediaDurationMs)
                        put("bytes", base64Data)
                        put("isViewOnce", isViewOnce)
                    }.toString()
                    else -> JSONObject().apply {
                        put("fileName", text.ifBlank { mediaFile.name })
                        put("bytes", base64Data)
                        put("isViewOnce", isViewOnce)
                    }.toString()
                }
            }

            val displayNameText = when {
                isAudio -> "Voice message"
                isSticker -> "Sticker"
                isImage -> text
                else -> text.ifBlank { mediaFile.name }
            }
            val displaySummaryText = if (isViewOnce) "① Photo" else when {
                isAudio -> "🎤 Voice message"
                isSticker -> "🦄 Sticker"
                isImage -> if (mediaFile.extension.equals("gif", ignoreCase = true)) "🎬 GIF" else if (text.isNotBlank()) "📷 $text" else "📷 Photo"
                else -> "📄 ${text.ifBlank { mediaFile.name }}"
            }
            val fileNameToSend = when {
                isAudio -> "voice_$messageId.m4a"
                isSticker -> "sticker_$messageId.${mediaFile.extension.ifBlank { "png" }}"
                isImage -> "img_$messageId.${savedFile.extension}"
                else -> text.ifBlank { mediaFile.name }
            }

            if (!isGroup) {
                // Save message entity for display immediately (Sending state)
                val existingConv = conversationDao.getConversation(normRecipient, recipientLast10)
                val targetConvPhone = existingConv?.phoneNumber ?: normRecipient

            val messageEntity = MessageEntity(
                id = messageId,
                conversationId = targetConvPhone,
                senderNumber = myPhone,
                recipientNumber = canonicalRecipient,
                text = displayNameText,
                mediaType = mediaType.name,
                mediaPath = localSavedPath,
                mediaDurationMs = mediaDurationMs,
                timestamp = now,
                status = MessageStatus.SENT.name,
                isOutgoing = true,
                isViewOnce = isViewOnce,
                isViewOnceOpened = false
            )
            messageDao.insertMessage(messageEntity)

            val convEntity = ConversationEntity(
                phoneNumber = targetConvPhone,
                contactName = recipientName.ifBlank { targetUser?.displayName ?: existingConv?.contactName ?: normRecipient },
                profilePicUrl = targetUser?.profilePictureUrl ?: existingConv?.profilePicUrl ?: "",
                lastMessageText = displaySummaryText,
                lastMessageType = mediaType.name,
                lastMessageTimestamp = now,
                lastMessageStatus = MessageStatus.SENT.name,
                lastMessageIsOutgoing = true,
                unreadCount = existingConv?.unreadCount ?: 0,
                isPinned = existingConv?.isPinned ?: false
            )
            conversationDao.upsertConversation(convEntity)

            // Register outbound transfer session under unified state machine
            updateTransferSession(
                messageId = messageId,
                isIncoming = false,
                stage = TransferSessionStage.CONNECTING,
                job = coroutineContext[kotlinx.coroutines.Job]
            )

            suspend fun trySendInlineMedia(): Result<MessageEntity>? {
                return try {
                    val fileBytes = savedFile.readBytes()
                    val base64Data = Base64.encodeToString(fileBytes, Base64.NO_WRAP)
                    val json = when {
                        isImage -> JSONObject().apply {
                            put("caption", text)
                            put("bytes", base64Data)
                            put("ext", savedFile.extension.ifBlank { "jpg" })
                            put("isViewOnce", isViewOnce)
                        }
                        isSticker -> JSONObject().apply {
                            put("caption", text.ifBlank { "Sticker" })
                            put("bytes", base64Data)
                            put("ext", savedFile.extension.ifBlank { "png" })
                        }
                        else -> JSONObject().apply {
                            put("duration", mediaDurationMs)
                            put("bytes", base64Data)
                            put("isViewOnce", isViewOnce)
                        }
                    }
                    val (ciphertext, iv) = cryptoManager.encrypt(json.toString(), recipientPublicKey)
                    val chatDto = ChatMessageDto(
                        messageId = messageId,
                        senderNumber = myPhone,
                        recipientNumber = canonicalRecipient,
                        senderPublicKey = cryptoManager.getMyPublicKeyBase64(),
                        ciphertext = ciphertext,
                        iv = iv,
                        mediaType = if (isSticker) ChatMediaType.STICKER.name else if (isAudio) ChatMediaType.AUDIO.name else ChatMediaType.IMAGE.name,
                        mediaDurationMs = if (isAudio) mediaDurationMs else 0L,
                        timestamp = now,
                        isViewOnce = isViewOnce
                    )
                    firestore.collection("inboxes")
                        .document(canonicalRecipient)
                        .collection("messages")
                        .document(messageId)
                        .set(chatDto)
                        .await()

                    Log.d(TAG, "${mediaType.name} delivered directly via encrypted relay for $messageId ⚡")
                    finishAndClearTransferSession(messageId)
                    sendFcmWakeup(canonicalRecipient, myPhone, displaySummaryText, chatDto.mediaType, messageId, recipientPublicKey = recipientPublicKey)
                    Result.success(messageEntity)
                } catch (ce: CancellationException) {
                    finishAndClearTransferSession(messageId)
                    throw ce
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to send inline media: ${e.message}", e)
                    null
                }
            }

            suspend fun attemptP2pTransfer(): Boolean {
                val p2p = P2pFileTransfer(context)
                updateTransferSession(
                    messageId = messageId,
                    isIncoming = false,
                    stage = TransferSessionStage.TRANSFERRING_P2P,
                    p2p = p2p
                )
                _activeTransfers.value = _activeTransfers.value + (messageId to FileTransferProgress(
                    messageId = messageId, fileName = fileNameToSend,
                    totalBytes = savedFile.length(), status = TransferStatus.CONNECTING, mode = TransferMode.P2P
                ))
                val success = p2p.sendFile(
                    sessionId = messageId,
                    myPhone = myPhone,
                    recipientPhone = canonicalRecipient,
                    file = savedFile,
                    fileName = fileNameToSend,
                    onOfferReady = { offerSdp ->
                        val offerPayload = JSONObject().apply {
                            put("sessionId", messageId)
                            put("messageId", messageId)
                            put("fileName", fileNameToSend)
                            put("fileSize", savedFile.length())
                            put("mediaType", mediaType.name)
                            put("caption", text)
                            put("duration", mediaDurationMs)
                            put("offerSdp", offerSdp)
                            put("isViewOnce", isViewOnce)
                        }.toString()
                        try {
                            val (offerCiphertext, offerIv) = cryptoManager.encrypt(offerPayload, recipientPublicKey)
                            val offerDto = ChatMessageDto(
                                messageId = "${messageId}_p2p_offer",
                                senderNumber = myPhone,
                                recipientNumber = canonicalRecipient,
                                senderPublicKey = cryptoManager.getMyPublicKeyBase64(),
                                ciphertext = offerCiphertext,
                                iv = offerIv,
                                mediaType = ChatMediaType.P2P_OFFER.name,
                                timestamp = now,
                                isViewOnce = isViewOnce
                            )
                            val offerTargets = linkedSetOf(canonicalRecipient, normRecipient).filter { it.isNotBlank() }
                            offerTargets.forEach { targetInbox ->
                                firestore.collection("inboxes")
                                    .document(targetInbox)
                                    .collection("messages")
                                    .document("${messageId}_p2p_offer")
                                    .set(offerDto)
                                    .await()
                            }
                            Log.d(TAG, "P2P_OFFER (${mediaType.name}) sent to $offerTargets for sessionId=$messageId")

                            sendFcmWakeup(
                                recipientPhone = canonicalRecipient,
                                senderPhone = myPhone,
                                previewText = displaySummaryText,
                                mediaType = ChatMediaType.P2P_OFFER.name,
                                messageId = messageId,
                                recipientPublicKey = recipientPublicKey
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to send P2P_OFFER signal: ${e.message}")
                        }
                    },
                    onProgress = { progress ->
                        if (!isTransferCancelled(messageId) && coroutineContext.isActive) {
                            _activeTransfers.value = _activeTransfers.value + (messageId to progress)
                        }
                    }
                )
                updateTransferSession(messageId = messageId, clearP2p = true)
                return success
            }

            // Explicit outbound transport pipeline:
            //   DirectInline (small image/sticker/audio) -> [fallback on error: P2P -> ChunkedRelay]
            //   Large media/document -> P2P DataChannel -> [fallback on failure: InlineSmall or ChunkedRelay]
            val isDirectMedia = isImage || isSticker || (isAudio && savedFile.length() <= 600 * 1024L)
            if (isDirectMedia) {
                trySendInlineMedia()?.let { return@withContext it }
            }

            Log.d(TAG, "Attempting P2P DataChannel transfer for $messageId (${mediaType.name}) to $canonicalRecipient ⚡")
            val p2pSuccess = attemptP2pTransfer()

            if (isTransferCancelled(messageId) || !coroutineContext.isActive) {
                Log.d(TAG, "Transfer $messageId was cancelled by user during P2P — aborting without fallback to relay")
                finishAndClearTransferSession(messageId)
                messageDao.updateMessageStatus(messageId, MessageStatus.FAILED.name)
                return@withContext Result.failure(CancellationException("Cancelled by user"))
            }

            if (p2pSuccess) {
                Log.d(TAG, "⚡ P2P Direct transfer SUCCEEDED for $messageId (${mediaType.name})")
                updateTransferSession(messageId, stage = TransferSessionStage.COMPLETED, clearP2p = true)
                messageDao.updateMessageStatus(messageId, MessageStatus.DELIVERED.name)
                delay(3000)
                finishAndClearTransferSession(messageId)
                return@withContext Result.success(messageEntity)
            }

            Log.w(TAG, "P2P transfer FAILED or timed out for $messageId (${mediaType.name}) — falling back to Firestore relay ☁")
            updateTransferSession(messageId, stage = TransferSessionStage.TRANSFERRING_RELAY, clearP2p = true)
            _activeTransfers.value = _activeTransfers.value + (messageId to FileTransferProgress(
                messageId = messageId, fileName = fileNameToSend,
                totalBytes = savedFile.length(), transferredBytes = 0L,
                status = TransferStatus.TRANSFERRING, mode = TransferMode.RELAY
            ))

            // ── INLINE RELAY FALLBACK FOR SMALL MEDIA AFTER P2P MISS ──
            val eligibleForInlineFallback =
                ((isImage || isSticker) && savedFile.length() <= 450 * 1024L) ||
                (isAudio && savedFile.length() <= 500 * 1024L)
            if (eligibleForInlineFallback) {
                trySendInlineMedia()?.let { return@withContext it }
            }

            // ── FAST PARALLEL CHUNKED RELAY STAGE (Firestore 384KB E2EE Chunks, 4x Parallel) ──
            val chunkSize = 384 * 1024
            val fileLength = savedFile.length()
            if (fileLength > 60 * 1024 * 1024L) {
                Log.w(TAG, "File size ($fileLength bytes) exceeds Firestore relay limit (60MB) and P2P failed")
                finishAndClearTransferSession(messageId)
                messageDao.updateMessageStatus(messageId, MessageStatus.FAILED.name)
                return@withContext Result.failure(Exception("File exceeds 60MB relay limit without P2P"))
            }
            val totalChunks = ((fileLength + chunkSize - 1) / chunkSize).toInt()
            val myPublicKey = cryptoManager.getMyPublicKeyBase64()

            fun readChunk(index: Int): ByteArray {
                java.io.RandomAccessFile(savedFile, "r").use { raf ->
                    val offset = index.toLong() * chunkSize
                    raf.seek(offset)
                    val bytesToRead = minOf(chunkSize.toLong(), fileLength - offset).toInt()
                    val dest = ByteArray(bytesToRead)
                    raf.readFully(dest)
                    return dest
                }
            }

            fun cleanupUploadedChunks(indices: Collection<Int>) {
                repositoryScope.launch {
                    for (c in indices) {
                        try {
                            firestore.collection("inboxes")
                                .document(canonicalRecipient)
                                .collection("messages")
                                .document("${messageId}_chunk_$c")
                                .delete()
                        } catch (_: Exception) {}
                    }
                }
            }

            val uploadedIndices = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
            try {
                val relayUploadedBytes = java.util.concurrent.atomic.AtomicLong(0L)
                val speedLock = Any()
                var relayLastSpeedTs = System.currentTimeMillis()
                var relayLastSpeedBytes = 0L
                var relayLastProgressEmitTs = relayLastSpeedTs
                var relayCurrentSpeed = 0L

                _activeTransfers.value = _activeTransfers.value + (messageId to FileTransferProgress(
                    messageId = messageId, fileName = fileNameToSend,
                    totalBytes = savedFile.length(), transferredBytes = 0L,
                    speedBytesPerSec = 0L,
                    mode = TransferMode.RELAY, status = TransferStatus.TRANSFERRING
                ))

                val uploadSemaphore = kotlinx.coroutines.sync.Semaphore(4)
                coroutineScope {
                    val jobs = (0 until totalChunks).map { i ->
                        async(Dispatchers.IO) {
                            uploadSemaphore.acquire()
                            try {
                                if (isTransferCancelled(messageId) || !isActive) {
                                    throw CancellationException("Cancelled by user")
                                }

                                val slice = readChunk(i)
                                val base64Chunk = Base64.encodeToString(slice, Base64.NO_WRAP)

                                val chunkPayload = JSONObject().apply {
                                    put("type", "FILE_CHUNK")
                                    put("parentMessageId", messageId)
                                    put("fileName", fileNameToSend)
                                    put("fileSize", savedFile.length())
                                    put("chunkIndex", i)
                                    put("totalChunks", totalChunks)
                                    put("bytes", base64Chunk)
                                    put("isViewOnce", isViewOnce)
                                }.toString()

                                val (chunkCiphertext, chunkIv) = cryptoManager.encrypt(chunkPayload, recipientPublicKey)
                                val chunkDocId = "${messageId}_chunk_$i"
                                val chunkDto = ChatMessageDto(
                                    messageId = chunkDocId,
                                    senderNumber = myPhone,
                                    recipientNumber = canonicalRecipient,
                                    senderPublicKey = myPublicKey,
                                    ciphertext = chunkCiphertext,
                                    iv = chunkIv,
                                    mediaType = ChatMediaType.CHUNK.name,
                                    timestamp = now + i,
                                    isViewOnce = isViewOnce
                                )

                                firestore.collection("inboxes")
                                    .document(canonicalRecipient)
                                    .collection("messages")
                                    .document(chunkDocId)
                                    .set(chunkDto)
                                    .await()
                                uploadedIndices.add(i)

                                if (isTransferCancelled(messageId) || !isActive) {
                                    throw CancellationException("Cancelled by user")
                                }

                                val totalUploaded = relayUploadedBytes.addAndGet(slice.size.toLong())
                                var shouldEmit = false
                                var speedSnap = 0L
                                synchronized(speedLock) {
                                    val nowSpeed = System.currentTimeMillis()
                                    val dt = nowSpeed - relayLastSpeedTs
                                    if (dt >= 200L) {
                                        relayCurrentSpeed = ((totalUploaded - relayLastSpeedBytes) * 1000L) / dt.coerceAtLeast(1)
                                        relayLastSpeedTs = nowSpeed
                                        relayLastSpeedBytes = totalUploaded
                                    }
                                    if (nowSpeed - relayLastProgressEmitTs >= 150L || totalUploaded >= savedFile.length()) {
                                        relayLastProgressEmitTs = nowSpeed
                                        shouldEmit = true
                                    }
                                    speedSnap = relayCurrentSpeed
                                }

                                if (shouldEmit && !isTransferCancelled(messageId) && isActive) {
                                    _activeTransfers.value = _activeTransfers.value + (messageId to FileTransferProgress(
                                        messageId = messageId, fileName = fileNameToSend,
                                        totalBytes = savedFile.length(), transferredBytes = totalUploaded,
                                        speedBytesPerSec = speedSnap,
                                        mode = TransferMode.RELAY,
                                        status = if (totalUploaded >= savedFile.length()) TransferStatus.DONE else TransferStatus.TRANSFERRING
                                    ))
                                }
                            } finally {
                                uploadSemaphore.release()
                            }
                        }
                    }
                    jobs.awaitAll()
                }
                Log.d(TAG, "Uploaded $totalChunks chunks (384KB x4 parallel) for message $messageId to $canonicalRecipient")
            } catch (e: Exception) {
                if (e is CancellationException || isTransferCancelled(messageId)) {
                    finishAndClearTransferSession(messageId)
                    messageDao.updateMessageStatus(messageId, MessageStatus.FAILED.name)
                    cleanupUploadedChunks(uploadedIndices.toList())
                    return@withContext Result.failure(CancellationException("Cancelled by user"))
                }
                Log.e(TAG, "Failed to upload file chunks: ${e.message}", e)
                messageDao.updateMessageStatus(messageId, MessageStatus.FAILED.name)
                finishAndClearTransferSession(messageId)
                return@withContext Result.failure(e)
            }

            updateTransferSession(messageId, stage = TransferSessionStage.COMPLETED, clearP2p = true)
            repositoryScope.launch {
                delay(3000)
                finishAndClearTransferSession(messageId)
            }

            sendFcmWakeup(
                recipientPhone = canonicalRecipient,
                senderPhone = myPhone,
                previewText = displaySummaryText,
                mediaType = mediaType.name,
                messageId = messageId,
                recipientPublicKey = recipientPublicKey
            )

            return@withContext Result.success(messageEntity)
            }
        }

        if (isGroup) {
            val group = getGroup(canonicalRecipient)
            val groupName = group?.name ?: recipientName.ifBlank { "Group" }
            val myDisplayName = firebaseManager.currentUser.value?.displayName ?: myPhone
            val members = (group?.members ?: emptyList())
                .map { ContactsHelper.normalizePhoneNumber(it) }
                .filter { it.isNotBlank() && !ContactsHelper.numbersMatch(it, myPhone) }

            val existingConv = conversationDao.getConversation(canonicalRecipient)
            val disappearingDuration = existingConv?.disappearingDuration ?: 0L
            val expiresAt = if (disappearingDuration > 0L) now + disappearingDuration else 0L

            val isAudio = mediaType == ChatMediaType.AUDIO
            val isImage = mediaType == ChatMediaType.IMAGE
            val isSticker = mediaType == ChatMediaType.STICKER

            if (mediaFile != null && mediaFile.exists()) {
                val savedFile = when {
                    isImage -> {
                        val isAnimatedOrLossless = mediaFile.extension.equals("gif", ignoreCase = true) ||
                                mediaFile.extension.equals("webp", ignoreCase = true) ||
                                mediaFile.extension.equals("png", ignoreCase = true)
                        if (isAnimatedOrLossless) {
                            val ext = mediaFile.extension.ifBlank { "gif" }
                            val target = File(ensureMediaDirectory(), "img_$messageId.$ext")
                            mediaFile.copyTo(target, overwrite = true)
                            target
                        } else {
                            val target = File(ensureMediaDirectory(), "img_$messageId.jpg")
                            com.example.util.ImageUtils.compressAndSaveChatImage(
                                inputFile = mediaFile,
                                outputFile = target,
                                maxDimension = 1600,
                                targetMaxBytes = 450 * 1024
                            )
                            target
                        }
                    }
                    isSticker -> {
                        val ext = mediaFile.extension.ifBlank { "png" }
                        val target = File(ensureMediaDirectory(), "sticker_$messageId.$ext")
                        mediaFile.copyTo(target, overwrite = true)
                        target
                    }
                    isAudio -> {
                        val target = File(ensureMediaDirectory(), "voice_$messageId.m4a")
                        mediaFile.copyTo(target, overwrite = true)
                        target
                    }
                    else -> {
                        val ext = mediaFile.extension.ifBlank { "bin" }
                        val target = File(ensureMediaDirectory(), "doc_${messageId}.$ext")
                        mediaFile.copyTo(target, overwrite = true)
                        target
                    }
                }
                localSavedPath = savedFile.absolutePath

                val fileBytes = savedFile.readBytes()
                val base64Data = Base64.encodeToString(fileBytes, Base64.NO_WRAP)
                val json = when {
                    isImage -> JSONObject().apply {
                        put("caption", text)
                        put("bytes", base64Data)
                        put("ext", savedFile.extension.ifBlank { "jpg" })
                        put("isViewOnce", isViewOnce)
                    }
                    isSticker -> JSONObject().apply {
                        put("caption", text.ifBlank { "Sticker" })
                        put("bytes", base64Data)
                        put("ext", savedFile.extension.ifBlank { "png" })
                    }
                    isAudio -> JSONObject().apply {
                        put("duration", mediaDurationMs)
                        put("bytes", base64Data)
                        put("isViewOnce", isViewOnce)
                    }
                    else -> JSONObject().apply {
                        put("fileName", mediaFile.name)
                        put("fileSize", mediaFile.length())
                        put("bytes", base64Data)
                    }
                }
                payloadToEncrypt = json.toString()
            }

            val displayText = when {
                mediaFile != null -> when {
                    isAudio -> "Voice message"
                    isSticker -> "Sticker"
                    isImage -> text.ifBlank { "Photo" }
                    else -> text.ifBlank { mediaFile.name }
                }
                else -> text
            }

            val displaySummaryText = when {
                mediaFile != null -> when {
                    isAudio -> "🎤 Voice message"
                    isSticker -> "🦄 Sticker"
                    isImage -> if (mediaFile.extension.equals("gif", ignoreCase = true)) "🎬 GIF" else if (text.isNotBlank()) "📷 $text" else "📷 Photo"
                    else -> "📄 ${text.ifBlank { mediaFile.name }}"
                }
                else -> extractCleanText(text)
            }

            val messageEntity = MessageEntity(
                id = messageId,
                conversationId = canonicalRecipient,
                senderNumber = myPhone,
                recipientNumber = canonicalRecipient,
                text = displayText,
                mediaType = mediaType.name,
                mediaPath = localSavedPath,
                mediaDurationMs = mediaDurationMs,
                timestamp = now,
                status = MessageStatus.SENT.name,
                isOutgoing = true,
                expiresAt = expiresAt,
                senderName = myDisplayName
            )
            messageDao.insertMessage(messageEntity)

            val convEntity = ConversationEntity(
                phoneNumber = canonicalRecipient,
                contactName = groupName,
                profilePicUrl = group?.iconUrl ?: existingConv?.profilePicUrl ?: "",
                lastMessageText = "$myDisplayName: $displaySummaryText",
                lastMessageType = mediaType.name,
                lastMessageTimestamp = now,
                lastMessageStatus = MessageStatus.SENT.name,
                lastMessageIsOutgoing = true,
                unreadCount = existingConv?.unreadCount ?: 0,
                isPinned = existingConv?.isPinned ?: false,
                disappearingDuration = disappearingDuration,
                isGroup = true,
                groupAdminPhone = group?.adminPhone ?: existingConv?.groupAdminPhone
            )
            conversationDao.upsertConversation(convEntity)

            val myPublicKey = cryptoManager.getMyPublicKeyBase64()

            // Fan out pairwise to each group member
            for (memberPhone in members) {
                try {
                    val memberKey = resolvePeerPublicKey(memberPhone)
                    if (memberKey.isNullOrBlank()) {
                        Log.w(TAG, "Group member $memberPhone has no public key registered, skipping")
                        continue
                    }
                    val (ciphertext, iv) = cryptoManager.encrypt(payloadToEncrypt, memberKey)
                    val chatDto = ChatMessageDto(
                        messageId = messageId,
                        senderNumber = myPhone,
                        recipientNumber = memberPhone,
                        senderPublicKey = myPublicKey,
                        ciphertext = ciphertext,
                        iv = iv,
                        mediaType = mediaType.name,
                        mediaDurationMs = mediaDurationMs,
                        timestamp = now,
                        expiresAt = expiresAt,
                        groupId = canonicalRecipient,
                        groupName = groupName,
                        senderName = myDisplayName
                    )

                    firestore.collection("inboxes")
                        .document(memberPhone)
                        .collection("messages")
                        .document(messageId)
                        .set(chatDto)
                        .addOnFailureListener { e ->
                            Log.w(TAG, "Failed fanout message to $memberPhone: ${e.message}")
                        }

                    sendFcmWakeup(
                        recipientPhone = memberPhone,
                        senderPhone = myPhone,
                        previewText = "$myDisplayName: $displaySummaryText",
                        mediaType = mediaType.name,
                        messageId = messageId,
                        groupId = canonicalRecipient,
                        groupName = groupName,
                        recipientPublicKey = memberKey
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Error fanning out to member $memberPhone: ${e.message}")
                }
            }

            return@withContext Result.success(messageEntity)
        }

        // 3. Encrypt via ChatCryptoManager
        val (ciphertext, iv) = cryptoManager.encrypt(payloadToEncrypt, recipientPublicKey)
        val myPublicKey = cryptoManager.getMyPublicKeyBase64()

        val existingConv = conversationDao.getConversation(normRecipient, recipientLast10)
        val targetConvPhone = existingConv?.phoneNumber ?: normRecipient
        val disappearingDuration = existingConv?.disappearingDuration ?: 0L
        val expiresAt = if (disappearingDuration > 0L) now + disappearingDuration else 0L

        // 4. Save to local Room DB immediately as SENT
        val messageEntity = MessageEntity(
            id = messageId,
            conversationId = targetConvPhone,
            senderNumber = myPhone,
            recipientNumber = canonicalRecipient,
            text = text,
            mediaType = mediaType.name,
            mediaPath = localSavedPath,
            mediaDurationMs = mediaDurationMs,
            timestamp = now,
            status = MessageStatus.SENT.name,
            isOutgoing = true,
            expiresAt = expiresAt,
            isViewOnce = isViewOnce,
            isViewOnceOpened = false
        )
        messageDao.insertMessage(messageEntity)

        // Upsert Conversation summary
        val convEntity = ConversationEntity(
            phoneNumber = targetConvPhone,
            contactName = recipientName.ifBlank { targetUser?.displayName ?: existingConv?.contactName ?: normRecipient },
            profilePicUrl = targetUser?.profilePictureUrl ?: existingConv?.profilePicUrl ?: "",
            lastMessageText = if (isViewOnce) "① Photo" else when (mediaType) {
                ChatMediaType.IMAGE -> if (text.startsWith("[gif:")) "🎬 GIF" else if (text.isNotBlank()) "📷 $text" else "📷 Photo"
                ChatMediaType.AUDIO -> "🎤 Voice message"
                ChatMediaType.DOCUMENT -> "📄 ${text.ifBlank { "Document" }}"
                ChatMediaType.STICKER -> if (text.startsWith("[sticker")) "🦄 Sticker" else if (text.isNotBlank()) "🦄 $text" else "🦄 Sticker"
                else -> extractCleanText(text)
            },
            lastMessageType = mediaType.name,
            lastMessageTimestamp = now,
            lastMessageStatus = MessageStatus.SENT.name,
            lastMessageIsOutgoing = true,
            unreadCount = existingConv?.unreadCount ?: 0,
            isPinned = existingConv?.isPinned ?: false,
            disappearingDuration = disappearingDuration
        )
        conversationDao.upsertConversation(convEntity)

        // 5. Post to ephemeral Firestore inbox: `inboxes/{recipient}/messages/{messageId}`
        val chatDto = ChatMessageDto(
            messageId = messageId,
            senderNumber = myPhone,
            recipientNumber = canonicalRecipient,
            senderPublicKey = myPublicKey,
            ciphertext = ciphertext,
            iv = iv,
            mediaType = mediaType.name,
            mediaDurationMs = mediaDurationMs,
            timestamp = now,
            expiresAt = expiresAt,
            isViewOnce = isViewOnce
        )

        val inboxTargets = linkedSetOf(canonicalRecipient, normRecipient).filter { it.isNotBlank() }
        val writeJobs = inboxTargets.map { targetInbox ->
            repositoryScope.launch(Dispatchers.IO) {
                try {
                    firestore.collection("inboxes")
                        .document(targetInbox)
                        .collection("messages")
                        .document(messageId)
                        .set(chatDto)
                        .await()
                    Log.d(TAG, "Message $messageId delivered to ephemeral inbox for $targetInbox")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to upload message to inbox $targetInbox: ${e.message}")
                    if (targetInbox == canonicalRecipient) {
                        messageDao.updateMessageStatus(messageId, MessageStatus.FAILED.name)
                    }
                }
            }
        }
        // Wait briefly (up to 1.2s) for the Firestore write to commit before firing FCM push
        // so the recipient's push handler finds the document immediately on first fetch.
        kotlinx.coroutines.withTimeoutOrNull(1200L) {
            writeJobs.firstOrNull()?.join()
        }

        // Send high-priority FCM notification wakeup if recipient has token
        val preview = when (mediaType) {
            ChatMediaType.IMAGE -> if (text.isNotBlank()) text else "📷 Photo"
            ChatMediaType.AUDIO -> "🎤 Voice message"
            ChatMediaType.DOCUMENT -> "📄 ${text.ifBlank { "Document" }}"
            ChatMediaType.STICKER -> if (text.isNotBlank()) "🦄 $text" else "🦄 Sticker"
            else -> text
        }
        sendFcmWakeup(
            recipientPhone = canonicalRecipient,
            senderPhone = myPhone,
            previewText = preview,
            mediaType = mediaType.name,
            messageId = messageId,
            recipientPublicKey = recipientPublicKey
        )

        Result.success(messageEntity)
    }

    /**
     * Sends an expressive sticker (emoji sticker or graphic sticker) to the recipient.
     */
    suspend fun sendSticker(
        recipientNumber: String,
        recipientName: String,
        stickerCode: String,
        stickerName: String,
        stickerUrl: String? = null
    ): Result<MessageEntity> = withContext(Dispatchers.IO) {
        val payload = if (stickerUrl.isNullOrBlank()) {
            "[sticker:$stickerCode:$stickerName]"
        } else {
            "[sticker_url:$stickerUrl:$stickerName]"
        }
        sendMessage(
            recipientNumber = recipientNumber,
            recipientName = recipientName,
            text = payload,
            mediaType = ChatMediaType.STICKER
        )
    }

    /**
     * Sends an animated GIF via lightweight URL payload.
     * Caches file to disk in background for offline viewing and sharing.
     */
    suspend fun sendGif(
        recipientNumber: String,
        recipientName: String,
        gifUrl: String,
        gifTitle: String = ""
    ): Result<MessageEntity> = withContext(Dispatchers.IO) {
        val payload = "[gif:$gifUrl]"
        val result = sendMessage(
            recipientNumber = recipientNumber,
            recipientName = recipientName,
            text = payload,
            mediaType = ChatMediaType.IMAGE
        )
        // Background cache download so the GIF is stored locally on disk
        result.onSuccess { msgEntity ->
            repositoryScope.launch(Dispatchers.IO) {
                try {
                    val targetFile = File(ensureMediaDirectory(), "gif_${msgEntity.id}.gif")
                    if (!targetFile.exists()) {
                        val url = java.net.URL(gifUrl)
                        val conn = url.openConnection() as java.net.HttpURLConnection
                        conn.connectTimeout = 10000
                        conn.readTimeout = 10000
                        if (conn.responseCode == 200) {
                            conn.inputStream.use { input ->
                                FileOutputStream(targetFile).use { output ->
                                    input.copyTo(output)
                                }
                            }
                            messageDao.updateMessageMedia(msgEntity.id, targetFile.absolutePath)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Background GIF cache download failed: ${e.message}")
                }
            }
        }
        result
    }

    /**
     * Public API: Edits an outgoing message within 10 minutes of sending.
     * Updates local Room DB immediately, then sends an ephemeral edit packet to peer.
     */
    suspend fun editMessage(
        originalMessageId: String,
        newText: String,
        recipientNumber: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val originalMsg = messageDao.getMessageById(originalMessageId)
            ?: return@withContext Result.failure(IllegalArgumentException("Message not found"))

        if (!originalMsg.isOutgoing) {
            return@withContext Result.failure(IllegalStateException("Cannot edit incoming messages"))
        }

        val elapsed = System.currentTimeMillis() - originalMsg.timestamp
        val tenMinutesMs = 10 * 60 * 1000L
        if (originalMsg.timestamp > 0L && elapsed > tenMinutesMs) {
            return@withContext Result.failure(IllegalStateException("Message can only be edited within 10 minutes of sending"))
        }

        val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
        val myPhone = currentListeningPhone
            ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
            ?: prefs.getString("user_phone", null)
            ?: return@withContext Result.failure(IllegalStateException("Current user not logged in"))

        val isGroup = recipientNumber.startsWith("group_")
        val normRecipient = if (isGroup) recipientNumber else ContactsHelper.normalizePhoneNumber(recipientNumber)

        // 1. Update Room DB locally (preserve replyTo if present)
        val textToSave = try {
            val json = JSONObject(originalMsg.text)
            if (json.has("replyTo")) {
                json.put("text", newText)
                json.toString()
            } else {
                newText
            }
        } catch (_: Exception) {
            newText
        }
        messageDao.updateMessageText(originalMessageId, textToSave)

        // 2. If it was the last message, update conversation summary
        val lastMsg = messageDao.getLastMessageForConversation(normRecipient)
        if (lastMsg != null && lastMsg.id == originalMessageId) {
            conversationDao.updateLastMessageText(normRecipient, newText)
        }

        if (isGroup) {
            val group = getGroup(recipientNumber)
            val members = (group?.members ?: emptyList()).filter { it != myPhone }
            val payload = JSONObject().apply {
                put("type", "MESSAGE_EDIT")
                put("originalMessageId", originalMessageId)
                put("newText", newText)
                put("editedAt", System.currentTimeMillis())
            }.toString()
            val myPublicKey = cryptoManager.getMyPublicKeyBase64()
            for (memberPhone in members) {
                try {
                    val memberKey = resolvePeerPublicKey(memberPhone) ?: continue
                    val (ciphertext, iv) = cryptoManager.encrypt(payload, memberKey)
                    val editPacketId = UUID.randomUUID().toString()
                    val chatDto = ChatMessageDto(
                        messageId = editPacketId,
                        senderNumber = myPhone,
                        recipientNumber = memberPhone,
                        senderPublicKey = myPublicKey,
                        ciphertext = ciphertext,
                        iv = iv,
                        mediaType = ChatMediaType.EDIT.name,
                        timestamp = System.currentTimeMillis(),
                        groupId = recipientNumber,
                        groupName = group?.name
                    )
                    firestore.collection("inboxes")
                        .document(memberPhone)
                        .collection("messages")
                        .document(editPacketId)
                        .set(chatDto)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to fanout edit to $memberPhone: ${e.message}")
                }
            }
            return@withContext Result.success(Unit)
        }

        // 3. Resolve recipient public key and encrypt edit packet
        val targetUser = FirebaseManager.getInstance(context).lookupUserByNumber(recipientNumber)
        val canonicalRecipient = targetUser?.phoneNumber?.takeIf { it.isNotBlank() } ?: normRecipient
        val recipientPublicKey = targetUser?.publicKey?.takeIf { it.isNotBlank() } ?: resolvePeerPublicKey(canonicalRecipient)
        if (recipientPublicKey != null) {
            val payload = JSONObject().apply {
                put("type", "MESSAGE_EDIT")
                put("originalMessageId", originalMessageId)
                put("newText", newText)
                put("editedAt", System.currentTimeMillis())
            }.toString()

            val (ciphertext, iv) = cryptoManager.encrypt(payload, recipientPublicKey)
            val myPublicKey = cryptoManager.getMyPublicKeyBase64()
            val editPacketId = UUID.randomUUID().toString()

            val chatDto = ChatMessageDto(
                messageId = editPacketId,
                senderNumber = myPhone,
                recipientNumber = canonicalRecipient,
                senderPublicKey = myPublicKey,
                ciphertext = ciphertext,
                iv = iv,
                mediaType = ChatMediaType.EDIT.name,
                timestamp = System.currentTimeMillis()
            )

            try {
                firestore.collection("inboxes")
                    .document(canonicalRecipient)
                    .collection("messages")
                    .document(editPacketId)
                    .set(chatDto)
                    .await()
                Log.d(TAG, "Edit packet $editPacketId delivered to ephemeral inbox for $canonicalRecipient")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to upload edit packet: ${e.message}")
            }

            // Send FCM wakeup push
            sendFcmWakeup(
                recipientPhone = canonicalRecipient,
                senderPhone = myPhone,
                previewText = newText,
                mediaType = ChatMediaType.EDIT.name,
                messageId = editPacketId
            )
        }

        Result.success(Unit)
    }

    /**
     * Public API: Deletes an outgoing message for everyone (WhatsApp style).
     * Replaces local message text with tombstone, clears mediaPath and deletes local media file,
     * updates conversation summary, and sends an encrypted ephemeral DELETE packet to the peer.
     */
    suspend fun deleteMessageForEveryone(
        messageId: String,
        recipientNumber: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val originalMsg = messageDao.getMessageById(messageId)
            ?: return@withContext Result.failure(IllegalArgumentException("Message not found"))

        if (!originalMsg.isOutgoing) {
            return@withContext Result.failure(IllegalStateException("Cannot delete incoming messages for everyone"))
        }

        // 1. Delete local media file if present
        originalMsg.mediaPath?.let { path ->
            try { File(path).delete() } catch (_: Exception) {}
        }

        // 2. Mark local message with tombstone text and clear mediaPath in Room
        val tombstone = "🚫 You deleted this message"
        messageDao.markMessageDeletedForEveryone(messageId, tombstone)

        val isGroup = recipientNumber.startsWith("group_")
        val normRecipient = if (isGroup) recipientNumber else ContactsHelper.normalizePhoneNumber(recipientNumber)
        val targetUser = if (isGroup) null else FirebaseManager.getInstance(context).lookupUserByNumber(recipientNumber)
        val canonicalRecipient = if (isGroup) recipientNumber else (targetUser?.phoneNumber?.takeIf { it.isNotBlank() } ?: normRecipient)

        // 3. Update conversation summary if this was the last message
        val lastMsg = messageDao.getLastMessageForConversation(normRecipient)
        if (lastMsg != null && lastMsg.id == messageId) {
            conversationDao.updateLastMessageText(normRecipient, tombstone)
        }

        // 4. Send ephemeral DELETE packet to peer / group
        val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
        val myPhone = currentListeningPhone
            ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
            ?: prefs.getString("user_phone", null)

        if (myPhone != null && isGroup) {
            val group = getGroup(recipientNumber)
            val members = (group?.members ?: emptyList()).filter { it != myPhone }
            val payload = JSONObject().apply {
                put("type", "MESSAGE_DELETE")
                put("targetMessageId", messageId)
                put("deletedAt", System.currentTimeMillis())
            }.toString()
            val myPublicKey = cryptoManager.getMyPublicKeyBase64()
            for (memberPhone in members) {
                try {
                    val memberKey = resolvePeerPublicKey(memberPhone) ?: continue
                    val (ciphertext, iv) = cryptoManager.encrypt(payload, memberKey)
                    val deletePacketId = UUID.randomUUID().toString()
                    val chatDto = ChatMessageDto(
                        messageId = deletePacketId,
                        senderNumber = myPhone,
                        recipientNumber = memberPhone,
                        senderPublicKey = myPublicKey,
                        ciphertext = ciphertext,
                        iv = iv,
                        mediaType = ChatMediaType.DELETE.name,
                        timestamp = System.currentTimeMillis(),
                        groupId = recipientNumber,
                        groupName = group?.name
                    )
                    firestore.collection("inboxes")
                        .document(memberPhone)
                        .collection("messages")
                        .document(deletePacketId)
                        .set(chatDto)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to fanout delete to $memberPhone: ${e.message}")
                }
            }
            return@withContext Result.success(Unit)
        }

        if (myPhone != null) {
            val recipientPublicKey = targetUser?.publicKey?.takeIf { it.isNotBlank() } ?: resolvePeerPublicKey(canonicalRecipient)
            if (recipientPublicKey != null) {
                val payload = JSONObject().apply {
                    put("type", "MESSAGE_DELETE")
                    put("targetMessageId", messageId)
                    put("deletedAt", System.currentTimeMillis())
                }.toString()

                val (ciphertext, iv) = cryptoManager.encrypt(payload, recipientPublicKey)
                val myPublicKey = cryptoManager.getMyPublicKeyBase64()
                val deletePacketId = UUID.randomUUID().toString()

                val chatDto = ChatMessageDto(
                    messageId = deletePacketId,
                    senderNumber = myPhone,
                    recipientNumber = canonicalRecipient,
                    senderPublicKey = myPublicKey,
                    ciphertext = ciphertext,
                    iv = iv,
                    mediaType = ChatMediaType.DELETE.name,
                    timestamp = System.currentTimeMillis()
                )

                try {
                    firestore.collection("inboxes")
                        .document(canonicalRecipient)
                        .collection("messages")
                        .document(deletePacketId)
                        .set(chatDto)
                        .await()
                    Log.d(TAG, "Delete packet $deletePacketId sent to $canonicalRecipient")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to upload delete packet: ${e.message}")
                }

                sendFcmWakeup(
                    recipientPhone = canonicalRecipient,
                    senderPhone = myPhone,
                    previewText = "",
                    mediaType = ChatMediaType.DELETE.name,
                    messageId = deletePacketId
                )
            }
        }

        Result.success(Unit)
    }

    private suspend fun resolvePeerPublicKey(phoneNumber: String): String? {
        val firebaseManager = FirebaseManager.getInstance(context)
        val cached = firebaseManager.lookupUserByNumber(phoneNumber)
        val cachedPk = cached?.publicKey
        if (!cachedPk.isNullOrBlank()) {
            return cachedPk
        }

        // Fetch from Firestore checking all variations
        val variations = ContactsHelper.generateNumberVariations(phoneNumber)
        for (variant in variations) {
            try {
                val doc = firestore.collection("users").document(variant).get().await()
                val user = doc.toObject(UserDto::class.java)
                val userPk = user?.publicKey
                if (!userPk.isNullOrBlank()) {
                    return userPk
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error looking up public key for variant $variant: ${e.message}")
            }
        }
        return null
    }

    private fun sendFcmWakeup(
        recipientPhone: String,
        senderPhone: String,
        previewText: String,
        mediaType: String = "TEXT",
        messageId: String = "",
        groupId: String? = null,
        groupName: String? = null,
        recipientPublicKey: String? = null
    ) {
        val workerUrl = com.example.webrtc.WebRtcEngine.getEffectiveWorkerUrl()
        val workerSecret = com.example.webrtc.WebRtcEngine.getEffectiveWorkerSecret()
        if (workerUrl.isBlank()) return

        val firebaseManager = FirebaseManager.getInstance(context)
        val recipientUser = firebaseManager.lookupUserByNumber(recipientPhone)
        val myName = firebaseManager.currentUser.value?.displayName ?: senderPhone
        val myPic = firebaseManager.currentUser.value?.profilePictureUrl ?: ""
        val effectivePubKey = recipientPublicKey?.takeIf { it.isNotBlank() }
            ?: recipientUser?.publicKey?.takeIf { it.isNotBlank() }
        // Zero-Knowledge Push: Encrypt the preview payload end-to-end before it touches Cloudflare Worker / FCM.
        // Never transmit plaintext chat message text through any push relay.
        val opaqueEncryptedPreview = try {
            val clean = extractCleanText(previewText).take(900)
            if (clean.isNotBlank() && !effectivePubKey.isNullOrBlank()) {
                cryptoManager.encryptPushEnvelope(clean, effectivePubKey)
            } else {
                ""
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not encrypt push preview envelope, omitting preview text: ${e.javaClass.simpleName}")
            ""
        }

        fun postPush(token: String, webToken: String = "") {
            if (token.isBlank() && webToken.isBlank()) return
            Thread {
                var conn: java.net.HttpURLConnection? = null
                try {
                    val url = java.net.URL(workerUrl)
                    conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("X-Worker-Secret", workerSecret)
                        connectTimeout = 5000
                        readTimeout = 5000
                        doOutput = true
                    }
                    val json = JSONObject().apply {
                        if (token.isNotBlank()) put("token", token)
                        if (webToken.isNotBlank()) put("webToken", webToken)
                        put("callerName", if (!groupName.isNullOrBlank()) groupName else myName)
                        put("callerNumber", senderPhone)
                        put("type", "chat_message")
                        put("messageText", opaqueEncryptedPreview)
                        put("mediaType", mediaType)
                        put("messageId", messageId)
                        if (!groupId.isNullOrBlank()) {
                            put("groupId", groupId)
                            put("groupName", groupName ?: "Group")
                            put("senderName", myName)
                        }
                        if (myPic.isNotBlank()) put("callerProfilePic", myPic)
                    }.toString()

                    conn.outputStream.use { it.write(json.toByteArray()) }
                    Log.d(TAG, "Chat push notification triggered, response code: ${conn.responseCode}")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to send chat push trigger: ${e.message}")
                } finally {
                    conn?.disconnect()
                }
            }.start()
        }

        val fcmToken = recipientUser?.fcmToken ?: ""
        val webToken = recipientUser?.webToken ?: ""
        if (fcmToken.isNotBlank() || webToken.isNotBlank()) {
            postPush(fcmToken, webToken)
        } else {
            val variations = ContactsHelper.generateNumberVariations(recipientPhone)
            firestore.collection("users").whereIn("phoneNumber", variations).get().addOnSuccessListener { querySnapshot ->
                val userDoc = querySnapshot.documents.firstOrNull {
                    !it.getString("fcmToken").isNullOrEmpty() || !it.getString("webToken").isNullOrEmpty()
                }
                val fToken = userDoc?.getString("fcmToken") ?: ""
                val wToken = userDoc?.getString("webToken") ?: ""
                if (fToken.isNotBlank() || wToken.isNotBlank()) {
                    postPush(fToken, wToken)
                }
            }.addOnFailureListener {
                firestore.collection("users").document(recipientPhone).get().addOnSuccessListener { doc ->
                    val fetchedToken = doc.getString("fcmToken") ?: ""
                    val fetchedWebToken = doc.getString("webToken") ?: ""
                    if (fetchedToken.isNotBlank() || fetchedWebToken.isNotBlank()) {
                        postPush(fetchedToken, fetchedWebToken)
                    }
                }
            }
        }
    }

    /**
     * Marks all unread messages from this peer as READ and notifies sender.
     */
    suspend fun markConversationAsRead(peerPhoneNumber: String) {
        val isGroup = peerPhoneNumber.startsWith("group_")
        val norm = if (isGroup) peerPhoneNumber else ContactsHelper.normalizePhoneNumber(peerPhoneNumber)
        val last10 = if (isGroup) "" else norm.filter { it.isDigit() }.takeLast(10)
        messageDao.updateIncomingMessagesStatus(norm, last10, MessageStatus.READ.name)
        conversationDao.resetUnreadCount(norm, last10)
        if (!isGroup) {
            val targetUser = FirebaseManager.getInstance(context).lookupUserByNumber(peerPhoneNumber)
            val canonicalRecipient = targetUser?.phoneNumber?.takeIf { it.isNotBlank() } ?: norm
            sendReceipt(recipientNumber = canonicalRecipient, messageId = "all", status = MessageStatus.READ.name)
        }
    }

    /**
     * Sets real-time typing status for this user visible to the peer.
     */
    fun setTyping(peerPhoneNumber: String, isTyping: Boolean) {
        val myPhone = currentListeningPhone ?: return
        val norm = if (peerPhoneNumber.startsWith("group_")) peerPhoneNumber else ContactsHelper.normalizePhoneNumber(peerPhoneNumber)

        firestore.collection("typingStatus")
            .document(norm)
            .collection("peers")
            .document(myPhone)
            .set(mapOf("isTyping" to isTyping, "timestamp" to System.currentTimeMillis()))
    }

    /** Called by UI when user actually plays a voice note or taps an image — upgrades status to READ */
    fun markMessageRead(messageId: String, peerNumber: String) {
        repositoryScope.launch {
            try {
                messageDao.updateMessageStatus(messageId, MessageStatus.READ.name)
                sendReceipt(peerNumber, messageId, MessageStatus.READ.name)
            } catch (e: Exception) {
                Log.w(TAG, "markMessageRead failed: ${e.message}")
            }
        }
    }

    /**
     * Called when a View Once photo or message is opened and then closed/dismissed.
     * Permanently deletes the local file from disk, updates Room DB to isViewOnceOpened = true,
     * and sends a VIEW_ONCE_OPENED receipt so the sender's view also updates to "Opened".
     */
    fun markViewOnceOpened(messageId: String, peerNumber: String) {
        repositoryScope.launch(Dispatchers.IO) {
            try {
                val msg = messageDao.getMessageById(messageId)
                if (msg != null) {
                    msg.mediaPath?.let { path ->
                        try {
                            val f = File(path)
                            if (f.exists()) {
                                f.delete()
                                Log.d(TAG, "🔥 View Once media shredded & deleted from storage: $path")
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to delete view once file: ${e.message}")
                        }
                    }
                    messageDao.markViewOnceOpened(messageId)
                    messageDao.updateMessageStatus(messageId, MessageStatus.READ.name)
                    sendReceipt(peerNumber, messageId, "VIEW_ONCE_OPENED")
                }
            } catch (e: Exception) {
                Log.e(TAG, "markViewOnceOpened error: ${e.message}", e)
            }
        }
    }

    /**
     * Displays a rich Android MessagingStyle notification with direct reply.
     */
    private suspend fun showIncomingMessageNotification(
        senderNumber: String,
        senderName: String,
        messageText: String,
        messageType: String,
        profilePicUrl: String? = null
    ) {
        if (isChatMuted(senderNumber)) {
            Log.d(TAG, "Chat with $senderNumber is muted. Suppressing notification.")
            return
        }

        val notifId = senderNumber.hashCode()

        // Tap opens MainActivity directly into this chat conversation
        val tapIntent = Intent(context, MainActivity::class.java).apply {
            action = "com.example.ACTION_OPEN_CHAT_$notifId"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", "CHATS")
            putExtra("chat_peer_number", senderNumber)
            putExtra("chat_peer_name", senderName)
            putExtra("notification_id", notifId)
        }
        val tapPendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 1. Direct Reply RemoteInput (WhatsApp style)
        val remoteInput = RemoteInput.Builder(KEY_TEXT_REPLY)
            .setLabel("Reply to $senderName...")
            .build()

        val replyIntent = Intent(context, com.example.services.ChatReplyReceiver::class.java).apply {
            action = "com.example.ACTION_REPLY_CHAT"
            putExtra("chat_peer_number", senderNumber)
            putExtra("chat_peer_name", senderName)
            putExtra("notification_id", notifId)
        }
        val replyPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 1000,
            replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        )

        val replyAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            "Reply",
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()

        // 2. Mark as read Action (WhatsApp style)
        val markReadIntent = Intent(context, com.example.services.ChatReplyReceiver::class.java).apply {
            action = "com.example.ACTION_MARK_AS_READ"
            putExtra("chat_peer_number", senderNumber)
            putExtra("notification_id", notifId)
        }
        val markReadPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 2000,
            markReadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val markReadAction = NotificationCompat.Action.Builder(
            android.R.drawable.checkbox_on_background,
            "Mark as read",
            markReadPendingIntent
        )
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()

        // 3. Mute Chat Action (WhatsApp style)
        val muteIntent = Intent(context, com.example.services.ChatReplyReceiver::class.java).apply {
            action = "com.example.ACTION_MUTE_CHAT"
            putExtra("chat_peer_number", senderNumber)
            putExtra("chat_peer_name", senderName)
            putExtra("notification_id", notifId)
        }
        val mutePendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 3000,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val muteAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_lock_silent_mode,
            "Mute",
            mutePendingIntent
        )
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MUTE)
            .setShowsUserInterface(false)
            .build()

        val firebaseManager = FirebaseManager.getInstance(context)
        val registeredUser = firebaseManager.lookupUserByNumber(senderNumber)
        val contactInfo = firebaseManager.contacts.value.find { ContactsHelper.numbersMatch(it.phoneNumber, senderNumber) }
        var rawAvatar = profilePicUrl?.takeIf { it.isNotBlank() }
            ?: registeredUser?.profilePictureUrl?.takeIf { it.isNotBlank() }
            ?: contactInfo?.profilePictureUrl?.takeIf { it.isNotBlank() }
            ?: ""

        if (rawAvatar.isBlank()) {
            val sLast10 = senderNumber.filter { it.isDigit() }.takeLast(10)
            val conv = conversationDao.getConversation(senderNumber, sLast10)
            rawAvatar = conv?.profilePicUrl?.takeIf { it.isNotBlank() } ?: ""
        }

        if (rawAvatar.isBlank()) {
            try {
                val doc = firestore.collection("users").document(senderNumber).get().await()
                rawAvatar = doc.getString("profilePictureUrl") ?: ""
            } catch (_: Exception) {}
        }

        var avatarBitmap: Bitmap? = null
        if (rawAvatar.isNotBlank()) {
            avatarBitmap = try {
                if (rawAvatar.startsWith("http://") || rawAvatar.startsWith("https://")) {
                    val url = java.net.URL(rawAvatar)
                    val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 3000
                        readTimeout = 3000
                        doInput = true
                    }
                    val bmp = try {
                        conn.inputStream.use { stream ->
                            BitmapFactory.decodeStream(stream)
                        }
                    } finally {
                        conn.disconnect()
                    }
                    if (bmp != null) getCircularBitmap(bmp) else null
                } else {
                    val clean = if (rawAvatar.contains(",")) rawAvatar.substringAfter(",") else rawAvatar
                    val bytes = Base64.decode(clean, Base64.DEFAULT)
                    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (decoded != null) getCircularBitmap(decoded) else null
                }
            } catch (_: Exception) {
                try {
                    val decoded = BitmapFactory.decodeFile(rawAvatar)
                    if (decoded != null) getCircularBitmap(decoded) else null
                } catch (_: Exception) { null }
            }
        }

        val myUser = Person.Builder()
            .setName("You")
            .setKey("me")
            .build()

        val senderPersonBuilder = Person.Builder()
            .setName(senderName)
            .setKey(senderNumber)
        if (avatarBitmap != null) {
            senderPersonBuilder.setIcon(androidx.core.graphics.drawable.IconCompat.createWithBitmap(avatarBitmap))
        }
        val senderPerson = senderPersonBuilder.build()

        val cleanContent = extractCleanText(messageText)
        val displayContent = when {
            cleanContent.isNotBlank() -> cleanContent
            messageType == ChatMediaType.IMAGE.name -> "📷 Photo"
            messageType == ChatMediaType.AUDIO.name -> "🎤 Voice message"
            messageType == ChatMediaType.DOCUMENT.name -> "📄 Document"
            messageType == ChatMediaType.STICKER.name -> "🦄 Sticker"
            else -> "New message"
        }

        val messagingStyle = NotificationCompat.MessagingStyle(myUser)
            .setConversationTitle(null)
            .setGroupConversation(false)
            .addMessage(displayContent, System.currentTimeMillis(), senderPerson)

        val builder = NotificationCompat.Builder(context, CHAT_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .apply {
                if (avatarBitmap != null) {
                    setLargeIcon(avatarBitmap)
                }
            }
            .setContentTitle(senderName)
            .setContentText(displayContent)
            .setTicker("$senderName: $displayContent")
            .setStyle(messagingStyle)
            .setContentIntent(tapPendingIntent)
            .addAction(replyAction)
            .addAction(markReadAction)
            .addAction(muteAction)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.notify(notifId, builder.build())
    }

    /**
     * Reconciles conversation lastMessageStatus with the latest outgoing message in Room DB.
     * Ensures that any conversations with outdated ticks (e.g. single tick when read)
     * are healed immediately.
     */
    suspend fun syncOutdatedConversationStatuses() = withContext(Dispatchers.IO) {
        try {
            val convs = conversationDao.getConversationsList()
            for (conv in convs) {
                if (conv.lastMessageIsOutgoing) {
                    val last10 = conv.phoneNumber.filter { it.isDigit() }.takeLast(10)
                    val lastMsg = messageDao.getLastMessageForConversation(conv.phoneNumber, last10)
                    if (lastMsg != null && lastMsg.status != conv.lastMessageStatus) {
                        conversationDao.updateLastMessageStatus(conv.phoneNumber, last10, lastMsg.status)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error syncing conversation statuses: ${e.message}")
        }
    }

    // Exposed Flows for UI
    fun getConversationsFlow(): Flow<List<ConversationEntity>> {
        repositoryScope.launch {
            syncOutdatedConversationStatuses()
        }
        return conversationDao.getConversationsFlow()
    }
    fun getMessagesFlow(phoneNumber: String): Flow<List<MessageEntity>> {
        if (phoneNumber.startsWith("group_")) {
            return messageDao.getMessagesFlow(phoneNumber)
        }
        val norm = ContactsHelper.normalizePhoneNumber(phoneNumber)
        val last10 = norm.filter { it.isDigit() }.takeLast(10)
        return messageDao.getMessagesFlow(norm, last10)
    }
    fun getMessagesPagedFlow(phoneNumber: String, limit: Int): Flow<List<MessageEntity>> {
        repositoryScope.launch { purgeExpiredMessages() }
        if (phoneNumber.startsWith("group_")) {
            return messageDao.getMessagesPagedFlow(phoneNumber, limit)
        }
        val norm = ContactsHelper.normalizePhoneNumber(phoneNumber)
        val last10 = norm.filter { it.isDigit() }.takeLast(10)
        return messageDao.getMessagesPagedFlow(norm, last10, limit)
    }
    fun getMessageCountFlow(phoneNumber: String): Flow<Int> {
        if (phoneNumber.startsWith("group_")) {
            return messageDao.getMessageCountFlow(phoneNumber)
        }
        val norm = ContactsHelper.normalizePhoneNumber(phoneNumber)
        val last10 = norm.filter { it.isDigit() }.takeLast(10)
        return messageDao.getMessageCountFlow(norm, last10)
    }
    fun getTotalUnreadCountFlow(): Flow<Int> = conversationDao.getTotalUnreadCountFlow()

    suspend fun clearChat(phoneNumber: String, mode: ClearChatMode = ClearChatMode.BOTH): Long = withContext(Dispatchers.IO) {
        clearConversationStorage(phoneNumber, mode)
    }

    suspend fun getStorageUsageSummary(): StorageUsageSummary = withContext(Dispatchers.IO) {
        val statFs = android.os.StatFs(android.os.Environment.getDataDirectory().path)
        val blockSize = statFs.blockSizeLong
        val totalBlocks = statFs.blockCountLong
        val availableBlocks = statFs.availableBlocksLong
        val totalDeviceBytes = totalBlocks * blockSize
        val freeDeviceBytes = availableBlocks * blockSize
        val usedDeviceBytes = (totalDeviceBytes - freeDeviceBytes).coerceAtLeast(0L)

        val messages = messageDao.getAllMessages()
        var videoBytes = 0L
        var photoBytes = 0L
        var audioBytes = 0L
        var docBytes = 0L
        var textBytes = 0L

        val processedFiles = mutableSetOf<String>()

        messages.forEach { msg ->
            textBytes += (msg.text.length * 2L)
            val path = msg.mediaPath
            if (!path.isNullOrBlank() && !processedFiles.contains(path)) {
                processedFiles.add(path)
                try {
                    val file = File(path)
                    if (file.exists()) {
                        val length = file.length()
                        val lower = path.lowercase()
                        when {
                            (msg.mediaType == ChatMediaType.DOCUMENT.name && (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".mov") || lower.endsWith(".3gp"))) || lower.endsWith(".mp4") || lower.endsWith(".mkv") -> videoBytes += length
                            msg.mediaType == ChatMediaType.IMAGE.name || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") -> photoBytes += length
                            msg.mediaType == ChatMediaType.AUDIO.name || lower.endsWith(".m4a") || lower.endsWith(".mp3") || lower.endsWith(".aac") || lower.endsWith(".wav") -> audioBytes += length
                            else -> docBytes += length
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        val mediaDir = ensureMediaDirectory()
        mediaDir.listFiles()?.forEach { file ->
            val absPath = file.absolutePath
            if (!processedFiles.contains(absPath)) {
                val length = file.length()
                val lower = absPath.lowercase()
                when {
                    lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".mov") -> videoBytes += length
                    lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") -> photoBytes += length
                    lower.endsWith(".m4a") || lower.endsWith(".mp3") || lower.endsWith(".aac") || lower.endsWith(".wav") -> audioBytes += length
                    else -> docBytes += length
                }
            }
        }

        val totalChat = videoBytes + photoBytes + audioBytes + docBytes + textBytes
        StorageUsageSummary(
            totalDeviceBytes = totalDeviceBytes,
            freeDeviceBytes = freeDeviceBytes,
            usedDeviceBytes = usedDeviceBytes,
            totalChatBytes = totalChat,
            totalChatVideoBytes = videoBytes,
            totalChatPhotoBytes = photoBytes,
            totalChatAudioBytes = audioBytes,
            totalChatDocumentBytes = docBytes,
            totalChatTextBytes = textBytes
        )
    }

    suspend fun getRankedChatStorageList(): List<ConversationStorageItem> = withContext(Dispatchers.IO) {
        val conversations = conversationDao.getConversationsList()
        val allMessages = messageDao.getAllMessages()

        val messagesByPeer = allMessages.groupBy { msg ->
            ContactsHelper.normalizePhoneNumber(msg.conversationId)
        }

        val items = conversations.map { conv ->
            val norm = ContactsHelper.normalizePhoneNumber(conv.phoneNumber)
            val last10 = norm.filter { it.isDigit() }.takeLast(10)
            val convMessages = messagesByPeer[norm] ?: allMessages.filter { msg ->
                val msgNorm = ContactsHelper.normalizePhoneNumber(msg.conversationId)
                msgNorm == norm || (last10.length >= 7 && msgNorm.endsWith(last10))
            }

            var videoBytes = 0L
            var videoCount = 0
            var photoBytes = 0L
            var photoCount = 0
            var audioBytes = 0L
            var audioCount = 0
            var docBytes = 0L
            var docCount = 0
            var textBytes = 0L

            convMessages.forEach { msg ->
                textBytes += (msg.text.length * 2L)
                val path = msg.mediaPath
                if (!path.isNullOrBlank()) {
                    try {
                        val file = File(path)
                        if (file.exists()) {
                            val length = file.length()
                            val lower = path.lowercase()
                            val isVideo = (msg.mediaType == ChatMediaType.DOCUMENT.name && (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".mov") || lower.endsWith(".3gp"))) || lower.endsWith(".mp4") || lower.endsWith(".mkv")
                            val isPhoto = msg.mediaType == ChatMediaType.IMAGE.name || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp")
                            val isAudio = msg.mediaType == ChatMediaType.AUDIO.name || lower.endsWith(".m4a") || lower.endsWith(".mp3") || lower.endsWith(".aac") || lower.endsWith(".wav")

                            when {
                                isVideo -> {
                                    videoBytes += length
                                    videoCount++
                                }
                                isPhoto -> {
                                    photoBytes += length
                                    photoCount++
                                }
                                isAudio -> {
                                    audioBytes += length
                                    audioCount++
                                }
                                else -> {
                                    docBytes += length
                                    docCount++
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            }

            val totalBytes = videoBytes + photoBytes + audioBytes + docBytes + textBytes
            ConversationStorageItem(
                phoneNumber = conv.phoneNumber,
                displayName = conv.contactName.ifBlank { conv.phoneNumber },
                profilePicUrl = conv.profilePicUrl,
                totalBytes = totalBytes,
                videoBytes = videoBytes,
                videoCount = videoCount,
                photoBytes = photoBytes,
                photoCount = photoCount,
                audioBytes = audioBytes,
                audioCount = audioCount,
                documentBytes = docBytes,
                documentCount = docCount,
                messageCount = convMessages.size
            )
        }

        items.sortedByDescending { it.totalBytes }
    }

    suspend fun clearConversationStorage(phoneNumber: String, mode: ClearChatMode): Long = withContext(Dispatchers.IO) {
        val isGroup = phoneNumber.startsWith("group_")
        val norm = if (isGroup) phoneNumber else ContactsHelper.normalizePhoneNumber(phoneNumber)
        val last10 = if (isGroup) "" else norm.filter { it.isDigit() }.takeLast(10)
        val messages = messageDao.getMessagesForConversationList(norm, last10)
        var bytesFreed = 0L

        when (mode) {
            ClearChatMode.MEDIA_ONLY -> {
                messages.forEach { msg ->
                    val path = msg.mediaPath
                    if (!path.isNullOrBlank()) {
                        try {
                            val f = File(path)
                            if (f.exists()) {
                                bytesFreed += f.length()
                                f.delete()
                            }
                        } catch (_: Exception) {}
                    }
                }
                messageDao.clearMediaForConversation(norm, last10)
            }
            ClearChatMode.TEXT_ONLY -> {
                messageDao.clearTextOnlyForConversation(norm, last10)
            }
            ClearChatMode.BOTH -> {
                messages.forEach { msg ->
                    val path = msg.mediaPath
                    if (!path.isNullOrBlank()) {
                        try {
                            val f = File(path)
                            if (f.exists()) {
                                bytesFreed += f.length()
                                f.delete()
                            }
                        } catch (_: Exception) {}
                    }
                }
                messageDao.clearMessagesForConversation(norm, last10)
                conversationDao.deleteConversation(norm, last10)
            }
        }
        bytesFreed
    }

    suspend fun clearConversationSpecificMedia(
        phoneNumber: String,
        deleteVideos: Boolean,
        deletePhotos: Boolean,
        deleteAudio: Boolean,
        deleteDocs: Boolean,
        deleteText: Boolean
    ): Long = withContext(Dispatchers.IO) {
        val isGroup = phoneNumber.startsWith("group_")
        val norm = if (isGroup) phoneNumber else ContactsHelper.normalizePhoneNumber(phoneNumber)
        val last10 = if (isGroup) "" else norm.filter { it.isDigit() }.takeLast(10)
        val messages = messageDao.getMessagesForConversationList(norm, last10)
        var bytesFreed = 0L

        val msgIdsToClearMedia = mutableListOf<String>()
        val msgIdsToDelete = mutableListOf<String>()

        messages.forEach { msg ->
            val path = msg.mediaPath
            val isMedia = !path.isNullOrBlank()

            if (isMedia && path != null) {
                val lower = path.lowercase()
                val isVideo = (msg.mediaType == ChatMediaType.DOCUMENT.name && (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".mov") || lower.endsWith(".3gp"))) || lower.endsWith(".mp4") || lower.endsWith(".mkv")
                val isPhoto = msg.mediaType == ChatMediaType.IMAGE.name || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp")
                val isAudio = msg.mediaType == ChatMediaType.AUDIO.name || lower.endsWith(".m4a") || lower.endsWith(".mp3") || lower.endsWith(".aac") || lower.endsWith(".wav")
                val isDoc = !isVideo && !isPhoto && !isAudio

                val shouldDelete = (isVideo && deleteVideos) || (isPhoto && deletePhotos) || (isAudio && deleteAudio) || (isDoc && deleteDocs)

                if (shouldDelete) {
                    try {
                        val f = File(path)
                        if (f.exists()) {
                            bytesFreed += f.length()
                            f.delete()
                        }
                    } catch (_: Exception) {}
                    msgIdsToClearMedia.add(msg.id)
                }
            } else if (deleteText) {
                msgIdsToDelete.add(msg.id)
            }
        }

        msgIdsToClearMedia.forEach { id ->
            messageDao.updateMessageMedia(id, "")
        }
        msgIdsToDelete.forEach { id ->
            messageDao.deleteMessage(id)
        }

        bytesFreed
    }

    suspend fun clearAllChatMedia(): Long = withContext(Dispatchers.IO) {
        var bytesFreed = 0L
        val mediaDir = ensureMediaDirectory()
        try {
            mediaDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    bytesFreed += file.length()
                    file.delete()
                }
            }
        } catch (_: Exception) {}

        try {
            context.cacheDir.listFiles()?.forEach { file ->
                if (file.name.startsWith("chunks_") || file.name.startsWith("gallery_")) {
                    bytesFreed += file.length()
                    file.delete()
                }
            }
        } catch (_: Exception) {}

        messageDao.clearAllMedia()
        bytesFreed
    }

    suspend fun clearAllChats() = withContext(Dispatchers.IO) {
        clearAllChatMedia()
        messageDao.deleteAllMessages()
        conversationDao.deleteAllConversations()
    }

    suspend fun deleteMessage(messageId: String) {
        messageDao.deleteMessage(messageId)
    }

    /**
     * Called directly by CallMessagingService when an FCM 'chat_message' push arrives.
     * 1. If not currently viewing the conversation, INSTANTLY posts the rich notification
     *    with sound, vibration, and Direct Reply so aggressive OEM task-killers cannot drop it.
     * 2. Direct-fetches any pending messages in inboxes/{myPhone}/messages, decrypts them,
     *    stores them in local Room DB, deletes them from Firestore (zero retention),
     *    and sends DELIVERED receipts back to the sender.
     */
    suspend fun handlePushMessageReceived(data: Map<String, String>) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
        val myPhone = currentListeningPhone
            ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
            ?: prefs.getString("user_phone", null)
            ?: return@withContext

        val senderNumber = data["callerNumber"] ?: data["senderNumber"] ?: ""
        val senderName = data["callerName"] ?: data["senderName"] ?: senderNumber
        val rawPushPayload = data["messageText"] ?: data["messagePreview"] ?: ""
        val pushMessageIdEarly = data["messageId"]?.trim() ?: ""
        val decryptedPushText = if (rawPushPayload.startsWith(ChatCryptoManager.PUSH_ENVELOPE_PREFIX)) {
            try {
                cryptoManager.decryptPushEnvelope(rawPushPayload) ?: ""
            } catch (decryptErr: Exception) {
                Log.w(TAG, "E2EE push envelope decrypt failed (${decryptErr.javaClass.simpleName}) — self-healing public key")
                try {
                    val myKey = cryptoManager.getMyPublicKeyBase64()
                    if (myKey.isNotBlank()) {
                        FirebaseManager.getInstance(context).syncChatPublicKey(myKey)
                    }
                    com.example.util.logging.LksLogger.selfHealEvent(
                        subsystem = "CHAT_E2EE",
                        actionName = "PUSH_DECRYPT_KEY_MISMATCH_SELF_HEALED",
                        details = mapOf("messageId" to pushMessageIdEarly, "error" to decryptErr.javaClass.simpleName)
                    )
                } catch (_: Exception) {}
                ""
            }
        } else {
            rawPushPayload
        }
        val messageText = extractCleanText(decryptedPushText)
        val mediaType = data["mediaType"] ?: "TEXT"
        val callerProfilePic = data["callerProfilePic"] ?: data["profilePictureUrl"] ?: ""
        val senderNorm = ContactsHelper.normalizePhoneNumber(senderNumber)
        if (FirebaseManager.getInstance(context).isNumberBlocked(senderNorm)) {
            Log.d(TAG, "🚫 Suppressing push message from blocked/spam sender: $senderNorm")
            return@withContext
        }

        val groupId = data["groupId"]?.takeIf { it.startsWith("group_") }
        val groupName = data["groupName"]
        val isGroupPush = groupId != null
        val targetConvId = groupId ?: senderNorm

        // Privacy-safe log: never log plaintext chat body to Logcat or cloud diagnostics
        Log.d(TAG, "⚡ handlePushMessageReceived: targetConvId=$targetConvId, encrypted=${rawPushPayload.startsWith(ChatCryptoManager.PUSH_ENVELOPE_PREFIX)}, textLen=${messageText.length}, media=$mediaType, isGroup=$isGroupPush")

        val isWatchingConversation = isUserInConversation(targetConvId)
        if (!isWatchingConversation && senderNorm.isNotBlank() &&
            mediaType != ChatMediaType.EDIT.name &&
            mediaType != ChatMediaType.DELETE.name &&
            mediaType != ChatMediaType.CHUNK.name &&
            mediaType != ChatMediaType.P2P_OFFER.name) {
            val firebaseManager = FirebaseManager.getInstance(context)
            val registeredUser = firebaseManager.lookupUserByNumber(senderNorm)
            val contactInfo = firebaseManager.contacts.value.find { ContactsHelper.numbersMatch(it.phoneNumber, senderNorm) }
            val resolvedSenderName = registeredUser?.displayName?.ifBlank { null }
                ?: contactInfo?.name?.ifBlank { null }
                ?: (data["senderName"] ?: senderName).ifBlank { senderNorm }

            val notifTitle = if (isGroupPush) (groupName?.ifBlank { null } ?: "Group") else resolvedSenderName
            val displayPreview = when (mediaType) {
                ChatMediaType.IMAGE.name -> if (messageText.isNotBlank()) "📷 $messageText" else "📷 Photo"
                ChatMediaType.AUDIO.name -> "🎤 Voice message"
                ChatMediaType.DOCUMENT.name -> if (messageText.isNotBlank()) "📄 $messageText" else "📄 Document"
                ChatMediaType.STICKER.name -> if (messageText.isNotBlank()) "🦄 $messageText" else "🦄 Sticker"
                else -> messageText.ifBlank { "🔒 New encrypted message" }
            }
            val prefix = if (isGroupPush) "$resolvedSenderName: " else ""
            showIncomingMessageNotification(
                senderNumber = targetConvId,
                senderName = notifTitle,
                messageText = prefix + displayPreview,
                messageType = mediaType,
                profilePicUrl = if (isGroupPush) null else callerProfilePic
            )
        }

        // Also ensure snapshot listener is attached for continuous updates
        attachChatListeners(myPhone)

        // Step 2 & 3: Direct-fetch ephemeral messages and receipts across all variations while FCM holds the process alive
        val pushMessageId = data["messageId"]?.trim() ?: ""
        val variations = ContactsHelper.generateNumberVariations(myPhone)
        suspend fun fetchInboxesPass(): Int {
            var count = 0
            for (variant in variations) {
                try {
                    val snapshot = firestore.collection("inboxes")
                        .document(variant)
                        .collection("messages")
                        .get()
                        .await()

                    if (!snapshot.isEmpty) {
                        Log.d(TAG, "📥 Direct fetch found ${snapshot.size()} pending messages for $variant")
                        for (doc in snapshot.documents) {
                            val dto = doc.toObject(ChatMessageDto::class.java)
                            if (dto != null) {
                                count++
                                processIncomingMessage(dto, doc.reference)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Direct fetch messages failed on push message for $variant: ${e.message}")
                }
            }
            return count
        }

        val firstPassCount = fetchInboxesPass()
        val savedAfterFirstPass = pushMessageId.isNotBlank() && messageDao.getMessageById(pushMessageId) != null
        if (!savedAfterFirstPass && firstPassCount == 0) {
            // Sender's Firestore write may have been slightly behind the fast FCM wakeup; retry once after 450ms
            delay(450L)
            fetchInboxesPass()
        }

        // Step 4: Guaranteed Room DB persistence fallback for incoming push messages.
        // If Firestore gRPC was stalled, inbox doc hasn't arrived yet, or E2EE key changed after reinstall,
        // persist the message directly from the verified push payload so any message shown in the notification
        // is 100% guaranteed to appear in the Chat screen and Chat list immediately.
        val isControlPacket = mediaType in listOf(
            ChatMediaType.EDIT.name,
            ChatMediaType.DELETE.name,
            ChatMediaType.CHUNK.name,
            ChatMediaType.P2P_OFFER.name
        )
        val effectiveMsgId = pushMessageId.ifBlank { "push_${System.currentTimeMillis()}_${senderNorm.takeLast(4)}" }
        val alreadyPersisted = messageDao.getMessageById(effectiveMsgId) != null
        if (!alreadyPersisted && !isControlPacket && senderNorm.isNotBlank() && (messageText.isNotBlank() || decryptedPushText.isNotBlank())) {
            try {
                val senderLast10 = senderNorm.filter { it.isDigit() }.takeLast(10)
                val firebaseManager = FirebaseManager.getInstance(context)
                val registeredUser = firebaseManager.lookupUserByNumber(senderNorm)
                val contactInfo = firebaseManager.contacts.value.find { ContactsHelper.numbersMatch(it.phoneNumber, senderNorm) }
                val resolvedSenderName = registeredUser?.displayName?.ifBlank { null }
                    ?: contactInfo?.name?.ifBlank { null }
                    ?: (data["senderName"] ?: senderName).ifBlank { senderNorm }
                val profilePic = registeredUser?.profilePictureUrl?.ifBlank { null }
                    ?: contactInfo?.profilePictureUrl?.ifBlank { null }
                    ?: callerProfilePic

                val existingConv = if (isGroupPush) {
                    conversationDao.getConversation(targetConvId)
                } else {
                    conversationDao.getConversation(senderNorm, senderLast10)
                }
                val targetConvPhone = existingConv?.phoneNumber ?: targetConvId
                val finalContactName = if (isGroupPush) {
                    groupName?.ifBlank { null } ?: existingConv?.contactName ?: "Group"
                } else {
                    resolvedSenderName
                }
                val previewPrefix = if (isGroupPush) "$resolvedSenderName: " else ""
                val nowTs = System.currentTimeMillis()
                val isCurrentPeer = isUserActivelyViewingPeer(targetConvId)
                val msgStatus = if (isCurrentPeer) MessageStatus.READ.name else MessageStatus.DELIVERED.name
                val cleanBody = messageText.ifBlank { decryptedPushText }

                val fallbackEntity = MessageEntity(
                    id = effectiveMsgId,
                    conversationId = targetConvPhone,
                    senderNumber = senderNumber.ifBlank { senderNorm },
                    recipientNumber = targetConvPhone,
                    text = cleanBody,
                    mediaType = mediaType,
                    mediaPath = null,
                    mediaDurationMs = 0L,
                    timestamp = nowTs,
                    status = msgStatus,
                    isOutgoing = false,
                    expiresAt = 0L,
                    senderName = if (isGroupPush) resolvedSenderName else null,
                    isViewOnce = false,
                    isViewOnceOpened = false
                )
                messageDao.insertMessage(fallbackEntity)

                val summaryText = when (mediaType) {
                    ChatMediaType.IMAGE.name -> "$previewPrefix${if (cleanBody.startsWith("[gif:")) "🎬 GIF" else if (cleanBody.isNotBlank() && cleanBody != "📷 Photo") "📷 $cleanBody" else "📷 Photo"}"
                    ChatMediaType.AUDIO.name -> "${previewPrefix}🎤 Voice message"
                    ChatMediaType.DOCUMENT.name -> "$previewPrefix📄 ${cleanBody.removePrefix("📄 ").ifBlank { "Document" }}"
                    ChatMediaType.STICKER.name -> "${previewPrefix}🦄 Sticker"
                    else -> "$previewPrefix$cleanBody"
                }
                val unreadCount = if (isCurrentPeer) 0 else ((existingConv?.unreadCount ?: 0) + 1)
                val convEntity = ConversationEntity(
                    phoneNumber = targetConvPhone,
                    contactName = finalContactName,
                    profilePicUrl = if (isGroupPush) (existingConv?.profilePicUrl ?: "") else profilePic,
                    lastMessageText = summaryText,
                    lastMessageType = mediaType,
                    lastMessageTimestamp = nowTs,
                    lastMessageStatus = msgStatus,
                    lastMessageIsOutgoing = false,
                    unreadCount = unreadCount,
                    isPinned = existingConv?.isPinned ?: false,
                    disappearingDuration = existingConv?.disappearingDuration ?: 0L,
                    isGroup = isGroupPush || (existingConv?.isGroup ?: false),
                    groupAdminPhone = existingConv?.groupAdminPhone
                )
                conversationDao.upsertConversation(convEntity)
                Log.i(TAG, "✅ Persisted incoming message $effectiveMsgId directly from E2EE push fallback into conversation $targetConvPhone")
                com.example.util.logging.LksLogger.selfHealEvent(
                    subsystem = "CHAT_SYNC",
                    actionName = "PUSH_FALLBACK_PERSISTED_MESSAGE",
                    details = mapOf("messageId" to effectiveMsgId, "mediaType" to mediaType)
                )

                if (pushMessageId.isNotBlank()) {
                    sendReceipt(
                        recipientNumber = senderNumber.ifBlank { senderNorm },
                        messageId = pushMessageId,
                        status = MessageStatus.DELIVERED.name
                    )
                    if (isCurrentPeer) {
                        sendReceipt(
                            recipientNumber = senderNumber.ifBlank { senderNorm },
                            messageId = pushMessageId,
                            status = MessageStatus.READ.name
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed push fallback Room DB persistence: ${e.message}", e)
            }
        }

        for (variant in variations) {
            try {
                val receiptsSnapshot = firestore.collection("receipts")
                    .document(variant)
                    .collection("acks")
                    .get()
                    .await()

                if (!receiptsSnapshot.isEmpty) {
                    Log.d(TAG, "📥 Direct fetch found ${receiptsSnapshot.size()} pending receipts for $variant")
                    for (doc in receiptsSnapshot.documents) {
                        val rDto = doc.toObject(ChatReceiptDto::class.java)
                        if (rDto != null) {
                            processIncomingReceipt(rDto, doc.reference)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Direct fetch receipts failed on push message for $variant: ${e.message}")
            }
        }
    }

    /**
     * Handles instant incoming FCM push receipts (DELIVERED, READ, VIEW_ONCE_OPENED).
     * Directly updates local Room DB so UI ticks update immediately even if backgrounded.
     */
    suspend fun handlePushReceiptReceived(data: Map<String, String>) = withContext(Dispatchers.IO) {
        val messageId = data["messageId"] ?: ""
        val status = data["mediaType"] ?: data["reason"] ?: MessageStatus.DELIVERED.name
        val senderNumber = data["callerNumber"] ?: data["senderNumber"] ?: ""
        val senderNorm = ContactsHelper.normalizePhoneNumber(senderNumber)
        val last10 = senderNorm.filter { it.isDigit() }.takeLast(10)

        Log.d(TAG, "⚡ handlePushReceiptReceived: msgId=$messageId, status=$status, sender=$senderNorm")

        if (messageId.isNotBlank()) {
            if (messageId != "all") {
                if (status == "VIEW_ONCE_OPENED") {
                    messageDao.markViewOnceOpened(messageId)
                    messageDao.updateMessageStatus(messageId, MessageStatus.READ.name)
                } else {
                    messageDao.updateMessageStatus(messageId, status)
                }
                val specificMsg = messageDao.getMessageById(messageId)
                if (specificMsg != null) {
                    val cId = specificMsg.conversationId
                    val cLast10 = cId.filter { it.isDigit() }.takeLast(10)
                    if (status == MessageStatus.READ.name || status == "VIEW_ONCE_OPENED") {
                        val upTo = maxOf(specificMsg.timestamp, System.currentTimeMillis() + 60_000L)
                        messageDao.markDeliveredMessagesAsReadUpTo(cId, cLast10, upTo, MessageStatus.READ.name)
                        conversationDao.updateLastMessageStatus(cId, cLast10, MessageStatus.READ.name)
                    } else if (status == MessageStatus.DELIVERED.name) {
                        conversationDao.updateLastMessageStatus(cId, cLast10, MessageStatus.DELIVERED.name)
                    }
                }
            } else if (status == MessageStatus.READ.name) {
                val upToTs = System.currentTimeMillis() + 60_000L
                messageDao.markDeliveredMessagesAsReadUpTo(senderNorm, last10, upToTs, MessageStatus.READ.name)
                conversationDao.updateLastMessageStatus(senderNorm, last10, MessageStatus.READ.name)
            }

            val lastMsg = messageDao.getLastMessageForConversation(senderNorm, last10)
            if (lastMsg != null && lastMsg.isOutgoing) {
                conversationDao.updateLastMessageStatus(senderNorm, last10, lastMsg.status)
            }
        }

        // Direct-fetch any pending receipts from Firestore as well
        val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
        val myPhone = currentListeningPhone
            ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
            ?: prefs.getString("user_phone", null)
            ?: return@withContext

        val variations = ContactsHelper.generateNumberVariations(myPhone)
        for (variant in variations) {
            try {
                val receiptsSnapshot = firestore.collection("receipts")
                    .document(variant)
                    .collection("acks")
                    .get()
                    .await()

                if (!receiptsSnapshot.isEmpty) {
                    for (doc in receiptsSnapshot.documents) {
                        val rDto = doc.toObject(ChatReceiptDto::class.java)
                        if (rDto != null) {
                            processIncomingReceipt(rDto, doc.reference)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Direct fetch receipts failed on push receipt for $variant: ${e.message}")
            }
        }
    }

    // ── Starred Messages ─────────────────────────────────────────────────────

    suspend fun starMessage(messageId: String) = withContext(Dispatchers.IO) {
        messageDao.starMessage(messageId)
    }

    suspend fun unstarMessage(messageId: String) = withContext(Dispatchers.IO) {
        messageDao.unstarMessage(messageId)
    }

    fun getStarredMessagesFlow(): kotlinx.coroutines.flow.Flow<List<MessageEntity>> =
        messageDao.getStarredMessagesFlow()

    suspend fun getStarredMessages(): List<MessageEntity> = withContext(Dispatchers.IO) {
        messageDao.getStarredMessages()
    }

    // ── Pinned Conversations ──────────────────────────────────────────────────

    suspend fun pinConversation(phoneNumber: String, isPinned: Boolean) = withContext(Dispatchers.IO) {
        val norm = if (phoneNumber.startsWith("group_")) phoneNumber else ContactsHelper.normalizePhoneNumber(phoneNumber)
        conversationDao.setPinned(norm, isPinned)
    }

    suspend fun deleteConversation(phoneNumber: String): Long = withContext(Dispatchers.IO) {
        clearConversationStorage(phoneNumber, ClearChatMode.BOTH)
    }

    // ── Disappearing Messages ─────────────────────────────────────────────────

    suspend fun purgeExpiredMessages(): Int = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val expired = messageDao.getExpiredMessages(now)
        expired.forEach { msg ->
            if (!msg.mediaPath.isNullOrBlank()) {
                try {
                    val f = File(msg.mediaPath)
                    if (f.exists()) f.delete()
                } catch (_: Exception) {}
            }
        }
        messageDao.purgeExpiredMessages(now)
    }

    fun getDisappearingDurationFlow(phoneNumber: String): Flow<Long> {
        val norm = if (phoneNumber.startsWith("group_")) phoneNumber else ContactsHelper.normalizePhoneNumber(phoneNumber)
        return conversationDao.getDisappearingDurationFlow(norm).map { it ?: 0L }
    }

    suspend fun setDisappearingDuration(phoneNumber: String, duration: Long) = withContext(Dispatchers.IO) {
        val norm = if (phoneNumber.startsWith("group_")) phoneNumber else ContactsHelper.normalizePhoneNumber(phoneNumber)
        val existing = conversationDao.getConversation(norm)
        if (existing != null) {
            conversationDao.setDisappearingDuration(norm, duration)
        } else {
            conversationDao.upsertConversation(
                ConversationEntity(
                    phoneNumber = norm,
                    contactName = norm,
                    disappearingDuration = duration
                )
            )
        }
    }

    // ── Group Chat Management (E2EE Pairwise Fanout) ─────────────────────────

    /**
     * Creates a new E2EE group with pairwise fanout messaging.
     */
    suspend fun createGroup(name: String, members: List<String>, iconUrl: String = ""): Result<GroupDto> = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
        val myPhone = currentListeningPhone
            ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
            ?: prefs.getString("user_phone", null)
            ?: return@withContext Result.failure(IllegalStateException("Current user not logged in"))

        val groupId = "group_" + UUID.randomUUID().toString()
        val normMyPhone = ContactsHelper.normalizePhoneNumber(myPhone)
        val allMembers = (members.map { ContactsHelper.normalizePhoneNumber(it) } + normMyPhone).filter { it.isNotBlank() }.distinct()
        val groupDto = GroupDto(
            groupId = groupId,
            name = name,
            adminPhone = normMyPhone,
            members = allMembers,
            createdTimestamp = System.currentTimeMillis(),
            iconUrl = iconUrl
        )

        try {
            firestore.collection("groups").document(groupId).set(groupDto).await()

            // Save conversation locally
            val conv = ConversationEntity(
                phoneNumber = groupId,
                contactName = name,
                profilePicUrl = iconUrl,
                lastMessageText = "Group created",
                lastMessageType = "SYSTEM",
                lastMessageTimestamp = System.currentTimeMillis(),
                isGroup = true,
                groupAdminPhone = normMyPhone
            )
            conversationDao.upsertConversation(conv)

            // Send initial notification message to group so all members see it in their conversation list
            val myDisplayName = FirebaseManager.getInstance(context).currentUser.value?.displayName ?: normMyPhone
            sendMessage(
                recipientNumber = groupId,
                recipientName = name,
                text = "$myDisplayName created group \"$name\""
            )

            Result.success(groupDto)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create group: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun getGroup(groupId: String): GroupDto? = withContext(Dispatchers.IO) {
        try {
            val snap = firestore.collection("groups").document(groupId).get().await()
            if (snap.exists()) {
                snap.toObject(GroupDto::class.java)
            } else null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get group $groupId: ${e.message}")
            null
        }
    }

    fun getGroupFlow(groupId: String): Flow<GroupDto?> = kotlinx.coroutines.flow.callbackFlow {
        if (groupId.isBlank()) {
            trySend(null)
            close()
            return@callbackFlow
        }
        val listener = firestore.collection("groups").document(groupId)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null || !snapshot.exists()) {
                    trySend(null)
                } else {
                    trySend(snapshot.toObject(GroupDto::class.java))
                }
            }
        awaitClose { listener.remove() }
    }

    suspend fun updateGroupIcon(groupId: String, iconUrl: String): Result<Unit> = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("dialer_prefs", Context.MODE_PRIVATE)
        val myPhone = currentListeningPhone
            ?: FirebaseManager.getInstance(context).currentUser.value?.phoneNumber
            ?: prefs.getString("user_phone", null)
            ?: return@withContext Result.failure(IllegalStateException("Current user not logged in"))

        val normMyPhone = ContactsHelper.normalizePhoneNumber(myPhone)

        try {
            val groupRef = firestore.collection("groups").document(groupId)
            val snap = groupRef.get().await()
            if (!snap.exists()) {
                return@withContext Result.failure(IllegalStateException("Group not found"))
            }
            val groupDto = snap.toObject(GroupDto::class.java)

            groupRef.update("iconUrl", iconUrl).await()

            // Update local Room database
            val existing = conversationDao.getConversation(groupId)
            if (existing != null) {
                conversationDao.upsertConversation(existing.copy(profilePicUrl = iconUrl))
            }

            // Send system announcement to group members
            val myDisplayName = FirebaseManager.getInstance(context).currentUser.value?.displayName ?: normMyPhone
            sendMessage(
                recipientNumber = groupId,
                recipientName = groupDto?.name ?: "Group",
                text = "$myDisplayName updated the group photo"
            )

            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update group icon: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun getGroupMembers(groupId: String): List<String> = withContext(Dispatchers.IO) {
        getGroup(groupId)?.members ?: emptyList()
    }

    suspend fun syncGroupLocally(groupDto: GroupDto) = withContext(Dispatchers.IO) {
        if (groupDto.groupId.isBlank()) return@withContext
        val existing = conversationDao.getConversation(groupDto.groupId)
        if (existing == null) {
            val conv = ConversationEntity(
                phoneNumber = groupDto.groupId,
                contactName = groupDto.name.ifBlank { "Group" },
                profilePicUrl = groupDto.iconUrl,
                lastMessageText = "Group created",
                lastMessageType = "SYSTEM",
                lastMessageTimestamp = if (groupDto.createdTimestamp > 0) groupDto.createdTimestamp else System.currentTimeMillis(),
                lastMessageStatus = MessageStatus.READ.name,
                lastMessageIsOutgoing = false,
                unreadCount = 0,
                isGroup = true,
                groupAdminPhone = groupDto.adminPhone
            )
            conversationDao.upsertConversation(conv)
            Log.d(TAG, "Synced new group locally: ${groupDto.name} (${groupDto.groupId})")
        } else {
            val updatedIcon = if (groupDto.iconUrl.isNotBlank()) groupDto.iconUrl else existing.profilePicUrl
            if (existing.contactName != groupDto.name || existing.profilePicUrl != updatedIcon || !existing.isGroup) {
                val updated = existing.copy(
                    contactName = groupDto.name.ifBlank { existing.contactName },
                    profilePicUrl = updatedIcon,
                    isGroup = true,
                    groupAdminPhone = groupDto.adminPhone.ifBlank { existing.groupAdminPhone }
                )
                conversationDao.upsertConversation(updated)
            }
        }
    }

    /**
     * Leave group:
     * - Removes current user from Firestore group members list.
     * - If current user was admin, transfers admin rights to the next remaining member.
     * - If no members remain, deletes the group document from Firestore.
     * - Sends E2EE announcement to remaining members: "$displayName left the group".
     * - Cleans up local conversation and media.
     */
    suspend fun leaveGroup(groupId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val myPhone = FirebaseManager.getInstance(context).currentUser.value?.phoneNumber ?: ""
            val normMyPhone = ContactsHelper.normalizePhoneNumber(myPhone)
            val myDisplayName = FirebaseManager.getInstance(context).currentUser.value?.displayName?.ifBlank { normMyPhone } ?: normMyPhone

            val groupDocRef = firestore.collection("groups").document(groupId)
            val snap = groupDocRef.get().await()
            if (!snap.exists()) {
                clearConversationStorage(groupId, ClearChatMode.BOTH)
                return@withContext Result.success(Unit)
            }

            val groupDto = snap.toObject(GroupDto::class.java)
            val rawMembers = groupDto?.members ?: emptyList()
            val remainingMembers = rawMembers.filter { !ContactsHelper.numbersMatch(it, normMyPhone) }

            // Announce exit to remaining members BEFORE removing from Firestore so fanout reaches them
            if (remainingMembers.isNotEmpty()) {
                try {
                    sendMessage(
                        recipientNumber = groupId,
                        recipientName = groupDto?.name ?: "Group",
                        text = "$myDisplayName left the group"
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Error sending group exit announcement: ${e.message}")
                }
            }

            if (remainingMembers.isEmpty()) {
                groupDocRef.delete().await()
            } else {
                val wasAdmin = ContactsHelper.numbersMatch(groupDto?.adminPhone ?: "", normMyPhone)
                val updates = mutableMapOf<String, Any>("members" to remainingMembers)
                if (wasAdmin) {
                    updates["adminPhone"] = remainingMembers.first()
                }
                groupDocRef.update(updates).await()
            }

            clearConversationStorage(groupId, ClearChatMode.BOTH)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to leave group $groupId: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Delete group (Admin only):
     * - Sends announcement to group.
     * - Deletes group document from Firestore.
     * - Clears local conversation and messages.
     */
    suspend fun deleteGroup(groupId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val myPhone = FirebaseManager.getInstance(context).currentUser.value?.phoneNumber ?: ""
            val normMyPhone = ContactsHelper.normalizePhoneNumber(myPhone)
            val myDisplayName = FirebaseManager.getInstance(context).currentUser.value?.displayName?.ifBlank { normMyPhone } ?: normMyPhone

            val groupDocRef = firestore.collection("groups").document(groupId)
            val snap = groupDocRef.get().await()
            val groupDto = if (snap.exists()) snap.toObject(GroupDto::class.java) else null

            try {
                sendMessage(
                    recipientNumber = groupId,
                    recipientName = groupDto?.name ?: "Group",
                    text = "$myDisplayName deleted the group"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Error announcing group deletion: ${e.message}")
            }

            groupDocRef.delete().await()
            clearConversationStorage(groupId, ClearChatMode.BOTH)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete group $groupId: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Remove member from group (Admin only)
     */
    suspend fun removeMemberFromGroup(groupId: String, memberPhone: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val groupDocRef = firestore.collection("groups").document(groupId)
            val snap = groupDocRef.get().await()
            if (!snap.exists()) return@withContext Result.failure(Exception("Group not found"))

            val groupDto = snap.toObject(GroupDto::class.java)
            val remaining = (groupDto?.members ?: emptyList()).filter { !ContactsHelper.numbersMatch(it, memberPhone) }
            groupDocRef.update("members", remaining).await()

            val myPhone = FirebaseManager.getInstance(context).currentUser.value?.phoneNumber ?: ""
            val myDisplayName = FirebaseManager.getInstance(context).currentUser.value?.displayName?.ifBlank { myPhone } ?: "Admin"
            try {
                sendMessage(
                    recipientNumber = groupId,
                    recipientName = groupDto?.name ?: "Group",
                    text = "$myDisplayName removed $memberPhone"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Error announcing member removal: ${e.message}")
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove member: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Add members to group
     */
    suspend fun addMembersToGroup(groupId: String, newMembers: List<String>): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val groupDocRef = firestore.collection("groups").document(groupId)
            val snap = groupDocRef.get().await()
            if (!snap.exists()) return@withContext Result.failure(Exception("Group not found"))

            val groupDto = snap.toObject(GroupDto::class.java)
            val existing = groupDto?.members ?: emptyList()
            val normalizedNew = newMembers.map { ContactsHelper.normalizePhoneNumber(it) }
            val merged = (existing + normalizedNew).distinct()
            groupDocRef.update("members", merged).await()

            val myPhone = FirebaseManager.getInstance(context).currentUser.value?.phoneNumber ?: ""
            val myDisplayName = FirebaseManager.getInstance(context).currentUser.value?.displayName?.ifBlank { myPhone } ?: "Admin"
            try {
                sendMessage(
                    recipientNumber = groupId,
                    recipientName = groupDto?.name ?: "Group",
                    text = "$myDisplayName added new members"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Error announcing member addition: ${e.message}")
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add members: ${e.message}", e)
            Result.failure(e)
        }
    }
}
