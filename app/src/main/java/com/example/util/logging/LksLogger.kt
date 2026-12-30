package com.example.util.logging

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LksLogger
 * Centralized, industry-grade diagnostic & telemetry logging engine for LKS Dialer.
 *
 * Features:
 * 1. Automatic real-time Logcat ingestion for the app process (captures WebRTC, Android Audio HAL, Telecom, FCM, UI)
 * 2. In-memory thread-safe Ring Buffer of recent 2500 log lines
 * 3. Dedicated Error/Warning Digest Ring Buffer (captures E/, W/, CRITICAL, ICE failures, Scheduler retries)
 * 4. Structured Subsystem Telemetry Events (`CALL_ENGINE`, `WEBRTC_ICE`, `AUDIO_HAL`, `SCHEDULED_MSG`, `CHAT_SYNC`)
 * 5. Persistent rolling disk log file (`filesDir/logs/lks_persistent_session.log`) so logs survive process restarts
 */
object LksLogger {

    private const val TAG = "LksLogger"
    private const val MAX_BUFFER_LINES = 2500
    private const val MAX_ERROR_DIGEST_LINES = 400
    private const val MAX_BREADCRUMB_LINES = 300
    private const val MAX_PERSISTENT_FILE_BYTES = 512 * 1024L // 512 KB rolling cap

    private val ringBuffer = ArrayDeque<String>(MAX_BUFFER_LINES)
    private val errorDigestBuffer = ArrayDeque<String>(MAX_ERROR_DIGEST_LINES)
    private val breadcrumbBuffer = ArrayDeque<String>(MAX_BREADCRUMB_LINES)
    private val pendingDiskFlush = ArrayList<String>(32)
    private val recentDirectSignatures = ArrayDeque<Pair<Long, String>>(64)
    private val callDiagnostics = LinkedHashMap<String, CallDiagnosticRecord>(16)
    private val bufferLock = Any()

    private val isLogcatCollectorRunning = AtomicBoolean(false)
    private var logcatJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var appContext: Context? = null
    private var persistentLogFile: File? = null

    data class CallDiagnosticRecord(
        val callId: String,
        var role: String = "UNKNOWN",
        var peer: String = "",
        var callType: String = "AUDIO",
        var startedAtMs: Long = 0L,
        var ringingAtMs: Long = 0L,
        var answeredAtMs: Long = 0L,
        var localAnswerSetAtMs: Long = 0L,
        var remoteAnswerSetAtMs: Long = 0L,
        var iceConnectedAtMs: Long = 0L,
        var endedAtMs: Long = 0L,
        var finalStatus: String = "IN_PROGRESS",
        var endReason: String = "",
        var offerTransport: String = "",
        var answerTransport: String = "",
        var localCandsCount: Int = 0,
        var localRelayCount: Int = 0,
        var remoteCandsCount: Int = 0,
        var remoteRelayCount: Int = 0,
        var pushSuccessCount: Int = 0,
        var pushErrorCount: Int = 0,
        var lastPushError: String = "",
        var restTimeoutCount: Int = 0,
        var iceFailureCount: Int = 0,
        var iceRestartCount: Int = 0,
        var duplicateOfferSkippedCount: Int = 0,
        var cellularHoldCount: Int = 0,
        var manualHoldCount: Int = 0,
        var unholdCount: Int = 0,
        var supersededByCallId: String = "",
        var turnRefreshCount: Int = 0,
        var minQualityBars: Int = 5,
        var lastAudioBitrateKbps: Int = 0,
        var lastRttMs: Int = 0,
        var maxRttMs: Int = 0,
        var maxJitterMs: Int = 0,
        var maxLossPct: Int = 0,
        var lastCodec: String = "",
        var icePath: String = "",
        var lastAudioRoute: String = "",
        var lastAudioMode: Int = -99
    ) {
        fun toSummaryMap(): Map<String, Any?> = mapOf(
            "callId" to callId,
            "role" to role,
            "peer" to peer,
            "callType" to callType,
            "startedAtMs" to startedAtMs,
            "ringDelayMs" to if (startedAtMs > 0L && ringingAtMs >= startedAtMs) (ringingAtMs - startedAtMs) else -1L,
            "answerDelayMs" to if (startedAtMs > 0L && answeredAtMs >= startedAtMs) (answeredAtMs - startedAtMs) else -1L,
            "postAnswerLocalSdpMs" to if (answeredAtMs > 0L && localAnswerSetAtMs >= answeredAtMs) (localAnswerSetAtMs - answeredAtMs) else -1L,
            "postAnswerRemoteSdpMs" to if (answeredAtMs > 0L && remoteAnswerSetAtMs >= answeredAtMs) (remoteAnswerSetAtMs - answeredAtMs) else -1L,
            "iceConnectDelayMs" to if (answeredAtMs > 0L && iceConnectedAtMs >= answeredAtMs) (iceConnectedAtMs - answeredAtMs) else -1L,
            "endedAtMs" to endedAtMs,
            "finalStatus" to finalStatus,
            "endReason" to endReason,
            "offerTransport" to offerTransport,
            "answerTransport" to answerTransport,
            "localCands" to "$localCandsCount (relay=$localRelayCount)",
            "remoteCands" to "$remoteCandsCount (relay=$remoteRelayCount)",
            "pushOk" to pushSuccessCount,
            "pushErr" to pushErrorCount,
            "lastPushError" to lastPushError,
            "restTimeouts" to restTimeoutCount,
            "iceFailures" to iceFailureCount,
            "iceRestarts" to iceRestartCount,
            "dupOffersSkipped" to duplicateOfferSkippedCount,
            "holds" to "cell=$cellularHoldCount manual=$manualHoldCount unhold=$unholdCount",
            "supersededBy" to supersededByCallId,
            "turnRefreshes" to turnRefreshCount,
            "quality" to "minBars=$minQualityBars lastBitrate=${lastAudioBitrateKbps}kbps lastRtt=${lastRttMs}ms maxRtt=${maxRttMs}ms maxJitter=${maxJitterMs}ms maxLoss=${maxLossPct}% codec=$lastCodec",
            "icePath" to icePath,
            "audioState" to "route=$lastAudioRoute mode=$lastAudioMode"
        )
    }

    fun recordCallStart(callId: String, role: String, peer: String, callType: String) {
        if (callId.isBlank()) return
        synchronized(bufferLock) {
            val existing = callDiagnostics[callId]
            if (existing != null) {
                if (existing.role == "UNKNOWN") existing.role = role
                if (existing.peer.isBlank() && peer.isNotBlank()) existing.peer = peer
                if (callType.isNotBlank()) existing.callType = callType
                return
            }
            if (callDiagnostics.size >= 10) {
                val oldestKey = callDiagnostics.keys.firstOrNull()
                if (oldestKey != null) callDiagnostics.remove(oldestKey)
            }
            callDiagnostics[callId] = CallDiagnosticRecord(
                callId = callId,
                role = role,
                peer = peer,
                callType = callType,
                startedAtMs = System.currentTimeMillis()
            )
        }
    }

    fun mutateCallDiagnostic(callId: String, mutator: (CallDiagnosticRecord) -> Unit) {
        if (callId.isBlank()) return
        synchronized(bufferLock) {
            val rec = callDiagnostics[callId] ?: CallDiagnosticRecord(
                callId = callId,
                startedAtMs = System.currentTimeMillis()
            ).also {
                if (callDiagnostics.size >= 10) {
                    val oldestKey = callDiagnostics.keys.firstOrNull()
                    if (oldestKey != null) callDiagnostics.remove(oldestKey)
                }
                callDiagnostics[callId] = it
            }
            mutator(rec)
        }
    }

    fun recordCallPushOutcome(callId: String, pushType: String, ok: Boolean, errorSummary: String? = null) {
        mutateCallDiagnostic(callId) { rec ->
            if (ok) {
                rec.pushSuccessCount += 1
            } else {
                rec.pushErrorCount += 1
                if (!errorSummary.isNullOrBlank()) {
                    rec.lastPushError = "$pushType:$errorSummary".take(120)
                }
            }
        }
    }

    fun recordCallRestTimeout(callId: String) {
        if (callId.isBlank()) return
        mutateCallDiagnostic(callId) { it.restTimeoutCount += 1 }
    }

    fun getRecentCallSummaries(): List<Map<String, Any?>> {
        synchronized(bufferLock) {
            return callDiagnostics.values.map { it.toSummaryMap() }.reversed()
        }
    }

    /**
     * Initializes the logger at app launch (called from Application.onCreate).
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        val pid = Process.myPid()

        val isUserUnlocked = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            try {
                val um = context.getSystemService(Context.USER_SERVICE) as? android.os.UserManager
                um?.isUserUnlocked ?: true
            } catch (_: Throwable) {
                false
            }
        } else {
            true
        }

        if (isUserUnlocked) try {
            val logsDir = File(context.applicationContext.filesDir, "logs").apply { mkdirs() }
            val sessionFile = File(logsDir, "lks_persistent_session.log")
            persistentLogFile = sessionFile
            // Pre-load tail of previous persistent session log if ringBuffer is empty
            if (sessionFile.exists() && sessionFile.length() > 0L) {
                val prevLines = sessionFile.readLines().takeLast(250)
                synchronized(bufferLock) {
                    if (ringBuffer.isEmpty() && prevLines.isNotEmpty()) {
                        ringBuffer.addLast("─── PREVIOUS SESSION LOG TAIL (${prevLines.size} lines) ───")
                        prevLines.forEach { line ->
                            if (ringBuffer.size >= MAX_BUFFER_LINES) ringBuffer.pollFirst()
                            ringBuffer.addLast(line)
                        }
                        ringBuffer.addLast("─── END OF PREVIOUS SESSION LOG TAIL ───")
                    }
                }
                // Rotate file if it exceeded 512 KB
                if (sessionFile.length() > MAX_PERSISTENT_FILE_BYTES) {
                    val backup = File(logsDir, "lks_persistent_prev.log")
                    try {
                        sessionFile.copyTo(backup, overwrite = true)
                        sessionFile.writeText(prevLines.joinToString("\n") + "\n")
                    } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed initializing persistent log file: ${e.message}")
        }

        i(TAG, "==================================================")
        i(TAG, "🚀 LKS DIALER LOGGING ENGINE STARTED (PID: $pid)")
        i(TAG, "Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.PRODUCT})")
        i(TAG, "Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        i(TAG, "App Version: ${com.example.BuildConfig.VERSION_NAME} (Code ${com.example.BuildConfig.VERSION_CODE})")
        i(TAG, "==================================================")

        startLogcatCollector(pid)
    }

    internal fun shouldFilterNoiseLine(line: String): Boolean {
        if (line.isBlank()) return true
        // Never re-ingest our own custom log tags that append directly to ringBuffer
        if (line.contains(" LksBreadcrumb:") || line.contains(" LksTelemetry:") ||
            line.contains(" LksBreadcrumb/") || line.contains(" LksTelemetry/") ||
            line.contains("LksLogger:")
        ) {
            return true
        }
        // High-frequency UI/OEM framework chatter that wastes ring buffer capacity
        val noiseTokens = arrayOf(
            "BLASTBufferQueue",
            "VRI[",
            "InsetsController",
            "InsetsSourceConsumer",
            "Choreographer",
            "OpenGLRenderer",
            "BufferQueueProducer",
            "ViewRootImpl",
            "SurfaceControl",
            "InputMethodManager",
            "ProfileInstaller",
            "NotificationManager: BOOTING",
            "AudioTrack: stop(",
            "AudioTrackShared: obtainBuffer",
            "MediaAnalytics",
            "logcat:"
        )
        if (noiseTokens.any { line.contains(it) }) return true

        // Verbose raw SDP attribute lines (allow m=audio/m=video/a=ice-ufrag/a=candidate/error lines)
        val trimmed = line.trimStart()
        val sdpNoisePrefixes = arrayOf(
            "a=rtpmap:",
            "a=fmtp:",
            "a=extmap:",
            "a=rtcp-fb:",
            "a=ssrc:",
            "a=msid:",
            "a=group:",
            "a=fingerprint:",
            "a=ice-options:",
            "a=setup:",
            "a=mid:",
            "a=rtcp:",
            "a=sendrecv",
            "a=extmap-allow-mixed"
        )
        if (sdpNoisePrefixes.any { trimmed.startsWith(it) || line.contains(": $it") }) return true
        return false
    }

    private fun extractLogcatTagAndPrefix(logcatLine: String): String? {
        // threadtime format: "MM-DD HH:MM:SS.mmm  PID  TID L TAG     : message"
        val colonIdx = logcatLine.indexOf(": ")
        if (colonIdx <= 0) return null
        val header = logcatLine.substring(0, colonIdx)
        val tagStart = header.lastIndexOf(' ')
        // Walk backwards skipping padding spaces before ':'
        val trimmedHeader = header.trimEnd()
        val lastSpace = trimmedHeader.lastIndexOf(' ')
        if (lastSpace < 0) return null
        val tag = trimmedHeader.substring(lastSpace + 1).trim()
        val msgPrefix = logcatLine.substring(colonIdx + 2).take(80)
        return "$tag|$msgPrefix"
    }

    /**
     * Spawns a background worker that streams logcat output of this process into the buffer.
     */
    private fun startLogcatCollector(pid: Int) {
        if (!isLogcatCollectorRunning.compareAndSet(false, true)) return

        logcatJob = scope.launch {
            var process: java.lang.Process? = null
            var reader: BufferedReader? = null
            try {
                try {
                    Runtime.getRuntime().exec(arrayOf("logcat", "-c")).waitFor()
                } catch (_: Exception) {}

                val cmd = arrayOf("logcat", "-v", "threadtime", "--pid=$pid", "*:V")
                process = Runtime.getRuntime().exec(cmd)
                reader = BufferedReader(InputStreamReader(process.inputStream), 8192)

                var line: String? = null
                while (isLogcatCollectorRunning.get() && reader.readLine().also { line = it } != null) {
                    val currentLine = line ?: continue
                    if (shouldFilterNoiseLine(currentLine)) continue
                    appendRawLine(currentLine, fromLogcat = true)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Logcat collector stream ended or not supported on this OEM: ${e.message}")
            } finally {
                try { reader?.close() } catch (_: Exception) {}
                try { process?.destroy() } catch (_: Exception) {}
                isLogcatCollectorRunning.set(false)
            }
        }
    }

    private fun recordDirectSignature(tag: String, message: String) {
        val now = System.currentTimeMillis()
        val sig = "$tag|${message.take(80)}"
        synchronized(bufferLock) {
            if (recentDirectSignatures.size >= 64) recentDirectSignatures.pollFirst()
            recentDirectSignatures.addLast(now to sig)
        }
    }

    private fun isDuplicateOfRecentDirectLog(logcatLine: String): Boolean {
        val sig = extractLogcatTagAndPrefix(logcatLine) ?: return false
        val cutoff = System.currentTimeMillis() - 2500L
        while (recentDirectSignatures.isNotEmpty() && (recentDirectSignatures.peekFirst()?.first ?: 0L) < cutoff) {
            recentDirectSignatures.pollFirst()
        }
        return recentDirectSignatures.any { it.second == sig }
    }

    internal fun redactSensitive(raw: String): String {
        if (raw.isEmpty()) return raw
        var safe = raw
        if (safe.contains("e2ee_v1:")) {
            safe = safe.replace(Regex("e2ee_v1:[A-Za-z0-9+/=:_\\-]+"), "e2ee_v1:[REDACTED]")
        }
        if (safe.contains("Bearer ", ignoreCase = true)) {
            safe = safe.replace(Regex("(?i)Bearer\\s+[A-Za-z0-9._\\-+/=]+"), "Bearer [REDACTED]")
        }
        if (safe.contains("X-Worker-Secret", ignoreCase = true) || safe.contains("LKS_DIALER_")) {
            safe = safe.replace(Regex("LKS_DIALER_[A-Za-z0-9_\\-]+"), "[REDACTED_SECRET]")
        }
        if (safe.contains("ec_private_key", ignoreCase = true) ||
            safe.contains("ciphertext", ignoreCase = true) ||
            safe.contains("privateKey", ignoreCase = true) ||
            safe.contains("fcmToken", ignoreCase = true) ||
            safe.contains("webToken", ignoreCase = true)
        ) {
            safe = safe.replace(Regex("(?i)(ec_private_key_pkcs8|ciphertext|privateKey|fcmToken|webToken)([\"'=:\\s]+)([A-Za-z0-9+/_:\\-=.]{12,})"), "$1$2[REDACTED]")
        }
        return safe
    }

    private fun appendRawLine(rawLine: String, isErrorOrWarn: Boolean = false, isBreadcrumb: Boolean = false, fromLogcat: Boolean = false) {
        val line = redactSensitive(rawLine)
        var shouldFlushChunk: List<String>? = null
        synchronized(bufferLock) {
            if (fromLogcat && isDuplicateOfRecentDirectLog(line)) {
                return
            }
            if (ringBuffer.size >= MAX_BUFFER_LINES) {
                ringBuffer.pollFirst()
            }
            ringBuffer.addLast(line)

            val detectedErr = isErrorOrWarn ||
                line.contains(" E/") ||
                line.contains(" E ") ||
                line.contains(" W/") ||
                line.contains(" W ") ||
                line.contains("CRITICAL") ||
                line.contains("Exception") ||
                line.contains("ICE FAILED")
            if (detectedErr) {
                if (errorDigestBuffer.size >= MAX_ERROR_DIGEST_LINES) {
                    errorDigestBuffer.pollFirst()
                }
                errorDigestBuffer.addLast(line)
            }

            if (isBreadcrumb || line.contains("BREADCRUMB/") || line.contains("EVENT/")) {
                if (breadcrumbBuffer.size >= MAX_BREADCRUMB_LINES) {
                    breadcrumbBuffer.pollFirst()
                }
                breadcrumbBuffer.addLast(line)
            }

            if (!fromLogcat || detectedErr || isBreadcrumb) {
                pendingDiskFlush.add(line)
                if (pendingDiskFlush.size >= 20 || isErrorOrWarn) {
                    shouldFlushChunk = pendingDiskFlush.toList()
                    pendingDiskFlush.clear()
                }
            }
        }

        if (shouldFlushChunk != null) {
            val toWrite = shouldFlushChunk
            scope.launch {
                appendLinesToPersistentDisk(toWrite)
            }
        }
    }

    private fun appendLinesToPersistentDisk(lines: List<String>?) {
        if (lines.isNullOrEmpty()) return
        val file = persistentLogFile ?: return
        try {
            FileOutputStream(file, true).bufferedWriter().use { writer ->
                for (l in lines) {
                    writer.write(l)
                    writer.newLine()
                }
            }
        } catch (_: Exception) {}
    }

    private fun formatLog(level: String, tag: String, message: String): String {
        val time = synchronized(dateFormat) { dateFormat.format(Date()) }
        val thread = Thread.currentThread().name
        return "$time [$thread] $level/$tag: $message"
    }

    fun v(tag: String, message: String) {
        recordDirectSignature(tag, message)
        Log.v(tag, message)
        appendRawLine(formatLog("V", tag, message))
    }

    fun d(tag: String, message: String) {
        recordDirectSignature(tag, message)
        Log.d(tag, message)
        appendRawLine(formatLog("D", tag, message))
    }

    fun i(tag: String, message: String) {
        recordDirectSignature(tag, message)
        Log.i(tag, message)
        appendRawLine(formatLog("I", tag, message))
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        recordDirectSignature(tag, message)
        if (throwable != null) {
            Log.w(tag, message, throwable)
            appendRawLine(formatLog("W", tag, "$message\n${Log.getStackTraceString(throwable)}"), isErrorOrWarn = true)
        } else {
            Log.w(tag, message)
            appendRawLine(formatLog("W", tag, message), isErrorOrWarn = true)
        }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        recordDirectSignature(tag, message)
        if (throwable != null) {
            Log.e(tag, message, throwable)
            appendRawLine(formatLog("E", tag, "$message\n${Log.getStackTraceString(throwable)}"), isErrorOrWarn = true)
        } else {
            Log.e(tag, message)
            appendRawLine(formatLog("E", tag, message), isErrorOrWarn = true)
        }
    }

    fun critical(tag: String, message: String, throwable: Throwable? = null) {
        recordDirectSignature(tag, "🚨 CRITICAL: $message")
        val formatted = if (throwable != null) {
            "$message\n${Log.getStackTraceString(throwable)}"
        } else message
        Log.e(tag, "🚨 CRITICAL: $formatted")
        appendRawLine(formatLog("CRITICAL", tag, formatted), isErrorOrWarn = true, isBreadcrumb = true)
    }

    /**
     * Records a high-level breadcrumb (e.g. user navigation, call action, audio mode change).
     */
    fun breadcrumb(category: String, message: String) {
        val line = formatLog("BREADCRUMB", category, message)
        Log.i("LksBreadcrumb", "[$category] $message")
        appendRawLine(line, isBreadcrumb = true)
    }

    /**
     * Records a structured subsystem telemetry event for AI cloud diagnostics.
     * Subsystems: CALL_ENGINE, WEBRTC_ICE, AUDIO_HAL, SCHEDULED_MSG, CHAT_SYNC, FCM_PUSH
     */
    fun event(subsystem: String, eventName: String, details: Map<String, Any?> = emptyMap()) {
        val detailStr = if (details.isEmpty()) "" else " | " + details.entries.joinToString(", ") { "${it.key}=${it.value}" }
        val line = formatLog("EVENT", subsystem, "$eventName$detailStr")
        Log.i("LksTelemetry", "[$subsystem] $eventName$detailStr")
        appendRawLine(line, isBreadcrumb = true)
    }

    /**
     * Records a structured subsystem error event for AI cloud diagnostics and optionally triggers auto-telemetry.
     */
    fun errorEvent(
        subsystem: String,
        errorName: String,
        details: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null,
        autoUploadToCloud: Boolean = false
    ) {
        val detailStr = if (details.isEmpty()) "" else " | " + details.entries.joinToString(", ") { "${it.key}=${it.value}" }
        val stackStr = if (throwable != null) "\n${Log.getStackTraceString(throwable).take(1200)}" else ""
        val line = formatLog("E", subsystem, "[$errorName]$detailStr$stackStr")
        Log.e("LksTelemetry", "[$subsystem] ERROR $errorName$detailStr", throwable)
        appendRawLine(line, isErrorOrWarn = true, isBreadcrumb = true)

        if (autoUploadToCloud) {
            val ctx = appContext
            if (ctx != null) {
                scope.launch {
                    LksLogUploader.uploadAutoTelemetryEvent(
                        context = ctx,
                        subsystem = subsystem,
                        eventType = errorName,
                        summary = redactSensitive("$errorName$detailStr"),
                        details = details.mapValues { (_, v) -> if (v is String) redactSensitive(v) else v }
                    )
                }
            }
        }
    }

    /**
     * Records an automatic self-healing recovery event (e.g., E2EE key mismatch repair,
     * push fallback recovery, transport-disconnect hangup recovery, ICE restart recovery)
     * and uploads a sanitized diagnostic telemetry report to developer logs.
     */
    fun selfHealEvent(
        subsystem: String,
        actionName: String,
        details: Map<String, Any?> = emptyMap(),
        autoUploadToCloud: Boolean = true
    ) {
        val safeDetails = details.mapValues { (_, v) -> if (v is String) redactSensitive(v) else v }
        val detailStr = if (safeDetails.isEmpty()) "" else " | " + safeDetails.entries.joinToString(", ") { "${it.key}=${it.value}" }
        val line = formatLog("SELF_HEAL", subsystem, "[$actionName]$detailStr")
        Log.i("LksTelemetry", "[$subsystem] SELF_HEAL $actionName$detailStr")
        appendRawLine(line, isErrorOrWarn = false, isBreadcrumb = true)

        if (autoUploadToCloud) {
            val ctx = appContext
            if (ctx != null) {
                scope.launch {
                    LksLogUploader.uploadAutoTelemetryEvent(
                        context = ctx,
                        subsystem = subsystem,
                        eventType = "SELF_HEAL_$actionName",
                        summary = "SELF_HEAL:$actionName$detailStr",
                        details = safeDetails
                    )
                }
            }
        }
    }

    /**
     * Retrieves the most recent logs from the buffer (up to [limit] lines).
     */
    fun getRecentLogs(limit: Int = 500): List<String> {
        synchronized(bufferLock) {
            val total = ringBuffer.size
            val skipCount = (total - limit).coerceAtLeast(0)
            return ringBuffer.drop(skipCount)
        }
    }

    /**
     * Retrieves the most recent Error and Warning lines for rapid AI root-cause diagnosis.
     */
    fun getErrorDigest(limit: Int = 100): List<String> {
        synchronized(bufferLock) {
            val total = errorDigestBuffer.size
            val skipCount = (total - limit).coerceAtLeast(0)
            return errorDigestBuffer.drop(skipCount)
        }
    }

    /**
     * Retrieves the most recent breadcrumbs and structured subsystem events.
     */
    fun getBreadcrumbs(limit: Int = 80): List<String> {
        synchronized(bufferLock) {
            val total = breadcrumbBuffer.size
            val skipCount = (total - limit).coerceAtLeast(0)
            return breadcrumbBuffer.drop(skipCount)
        }
    }

    /**
     * Returns the recent logs as a single formatted String.
     */
    fun getRecentLogsAsString(limit: Int = 500): String {
        return getRecentLogs(limit).joinToString("\n")
    }

    /**
     * Returns total count of log lines currently retained in memory.
     */
    fun getLogCount(): Int {
        synchronized(bufferLock) {
            return ringBuffer.size
        }
    }

    /**
     * Flushes current buffer to a local file for offline access or debugging.
     */
    fun exportLogsToFile(context: Context): File? {
        return try {
            val logsDir = File(context.filesDir, "logs").apply { mkdirs() }
            val file = File(logsDir, "lks_diag_${System.currentTimeMillis()}.log")
            val content = getRecentLogsAsString(MAX_BUFFER_LINES)
            file.writeText(content)
            file
        } catch (e: Exception) {
            Log.w(TAG, "Failed to export logs to file: ${e.message}")
            null
        }
    }

    fun clear() {
        synchronized(bufferLock) {
            ringBuffer.clear()
            errorDigestBuffer.clear()
            breadcrumbBuffer.clear()
            pendingDiskFlush.clear()
            recentDirectSignatures.clear()
        }
        try {
            persistentLogFile?.writeText("")
        } catch (_: Exception) {}
    }
}
