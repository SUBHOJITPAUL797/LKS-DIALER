package com.example.webrtc

import android.content.Context
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Manages STUN/TURN ICE server configurations, Cloudflare Anycast TURN credential rotation,
 * firewall-piercing port 80/443 synthesis, and Opus/FEC SDP tuning.
 */
internal object IceTurnConfigManager {

    private val turnHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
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
            .connectTimeout(1600, TimeUnit.MILLISECONDS)
            .readTimeout(2400, TimeUnit.MILLISECONDS)
            .writeTimeout(1800, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val turnWorkerFastClient: OkHttpClient by lazy {
        turnHttpClient.newBuilder()
            .connectTimeout(950, TimeUnit.MILLISECONDS)
            .readTimeout(1600, TimeUnit.MILLISECONDS)
            .writeTimeout(1400, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    const val MAX_INCOMING_CALL_PUSH_AGE_MS = 32_000L
    const val MAX_CLOCK_SKEW_TOLERANCE_MS = 300_000L

    fun buildDefaultGlobalIceServers(): List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
    )

    /**
     * Ranks ICE candidates so direct phone-to-phone paths are always signaled and paired FIRST:
     * host (0) -> srflx (1) -> prflx (2) -> relay fallback (3).
     */
    internal fun candidatePriorityRank(candidateStr: String): Int = when {
        candidateStr.contains("typ host") -> 0
        candidateStr.contains("typ srflx") -> 1
        candidateStr.contains("typ prflx") -> 2
        candidateStr.contains("typ relay") -> 3
        else -> 4
    }

    /**
     * Classifies the active ICE candidate pair into a concise human/log-friendly path label.
     */
    internal fun classifyIcePath(localType: String?, remoteType: String?): String {
        val l = localType?.trim()?.lowercase().orEmpty()
        val r = remoteType?.trim()?.lowercase().orEmpty()
        return when {
            l == "relay" || r == "relay" -> "RELAY_BACKUP"
            l == "host" && r == "host" -> "DIRECT_LAN"
            l.isNotBlank() && r.isNotBlank() && l != "?" && r != "?" -> "DIRECT_P2P"
            else -> ""
        }
    }

    /**
     * Evaluates whether an incoming call push timestamp is stale (>32s old) so delayed carrier FCM
     * deliveries after caller timeout are blocked from ghost-ringing.
     * Tolerates unreasonable future timestamps caused by device clock skew (falls back to live Firestore check).
     */
    internal fun isIncomingCallPushStale(
        createdAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = MAX_INCOMING_CALL_PUSH_AGE_MS
    ): Boolean {
        if (createdAtMs <= 0L) return false
        val ageMs = nowMs - createdAtMs
        // If ageMs is greater than maxAgeMs and within normal clock range (not massive multi-hour clock skew), it is stale
        return ageMs in (maxAgeMs + 1)..MAX_CLOCK_SKEW_TOLERANCE_MS
    }

    fun buildRtcConfiguration(servers: List<PeerConnection.IceServer>): PeerConnection.RTCConfiguration {
        // Filter out any shut-down static openrelayproject entries so ICE never wastes time on dead relays.
        val cleanServers = servers.filterNot { it.username.equals("openrelayproject", ignoreCase = true) }
        val effectiveServers = cleanServers.ifEmpty { buildDefaultGlobalIceServers() }
        return PeerConnection.RTCConfiguration(effectiveServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            // Direct-P2P-first low-latency tuning:
            // - presumeWritableWhenFullyRelayed = false: Always let direct host/srflx checks win over TURN relay
            // - pruneTurnPorts = true: Close unnecessary relay ports once a better direct path is active
            // - iceCandidatePoolSize = 2: Minimal pre-warm pool without flooding cellular radios
            // - audioJitterBufferMaxPackets = 50 & FastAccelerate = true: Keeps conversational delay tight
            //   (~1s max ceiling with smooth catch-up after spikes, instead of dragging 2.4s lag)
            // - enableDscp = true: Prioritizes speech packets on Wi-Fi WMM & supporting cellular networks
            // - iceUnwritableTimeMs = 5_000 & minChecks = 3: Responsive dead-path recovery without blip thrash
            iceCandidatePoolSize = 2
            pruneTurnPorts = true
            enableDscp = true
            audioJitterBufferMaxPackets = 50
            audioJitterBufferFastAccelerate = true
            suspendBelowMinBitrate = false
            presumeWritableWhenFullyRelayed = false
            iceBackupCandidatePairPingInterval = 25_000
            iceUnwritableTimeMs = 5_000
            iceUnwritableMinChecks = 3
        }
    }

    fun parseIceServersFromJson(jsonStr: String): List<PeerConnection.IceServer>? {
        return try {
            val json = JSONObject(jsonStr)
            if (!json.has("iceServers") && json.has("urls") && json.has("username") && json.has("credential")) {
                return parseDirectCloudflareTurnCredsJson(jsonStr)
            }
            val serversJson = json.getJSONArray("iceServers")
            val servers = mutableListOf<PeerConnection.IceServer>()
            for (i in 0 until serversJson.length()) {
                val s = serversJson.getJSONObject(i)
                val urls = s.getJSONArray("urls")
                val username = if (s.has("username")) s.getString("username").takeIf { it.isNotBlank() } else null
                val credential = if (s.has("credential")) s.getString("credential").takeIf { it.isNotBlank() } else null
                // Skip deprecated static openrelayproject entries (shut down with 400 Bad Request)
                if (username.equals("openrelayproject", ignoreCase = true)) {
                    continue
                }
                val urlList = mutableListOf<String>()
                for (j in 0 until urls.length()) {
                    urlList.add(urls.getString(j))
                }
                // Keep all 4 verified Cloudflare Anycast TURN transports (UDP 3478 fast-path,
                // TCP 3478, TLS 443 CGNAT/firewall bypass, TLS 5349 standard TURNS) so symmetric
                // Indian cellular CGNAT (Jio/BSNL/Airtel/Vi) always allocates a live relay candidate.
                if (username != null && credential != null && urlList.any { it.contains("turn.cloudflare.com", ignoreCase = true) }) {
                    val cfCore = listOf(
                        "turn:turn.cloudflare.com:3478?transport=udp",
                        "turn:turn.cloudflare.com:3478?transport=tcp",
                        "turns:turn.cloudflare.com:443?transport=tcp",
                        "turns:turn.cloudflare.com:5349?transport=tcp"
                    )
                    val nonCf = urlList.filterNot { it.contains("turn.cloudflare.com", ignoreCase = true) }
                    urlList.clear()
                    urlList.addAll(nonCf)
                    urlList.addAll(cfCore)
                }
                if (urlList.isNotEmpty()) {
                    val builder = PeerConnection.IceServer.builder(urlList)
                    if (username != null) builder.setUsername(username)
                    if (credential != null) builder.setPassword(credential)
                    servers.add(builder.createIceServer())
                }
            }
            if (servers.isEmpty()) return null
            val hasStun = servers.any { server ->
                server.urls.any { it.startsWith("stun:", ignoreCase = true) }
            }
            val withStun = if (hasStun) {
                servers + listOf(
                    PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
                )
            } else {
                servers + listOf(
                    PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
                    PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
                )
            }
            // Keep STUN + verified Cloudflare TURN (when provided) strictly as a quiet last-resort fallback.
            // Never inject the deprecated/shut-down static openrelayproject server.
            withStun
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Parses direct Cloudflare Anycast TURN credential JSON (`{"urls":[...],"username":"...","credential":"..."}`)
     * into normalized WebRTC IceServer objects with UDP 3478, TCP 3478, and TLS 443 CGNAT-piercing transports.
     */
    internal fun parseDirectCloudflareTurnCredsJson(jsonStr: String): List<PeerConnection.IceServer>? {
        return try {
            val json = JSONObject(jsonStr)
            val username = json.optString("username", "").trim()
            val credential = json.optString("credential", "").trim()
            if (username.isBlank() || credential.isBlank() || username.equals("openrelayproject", ignoreCase = true)) {
                return null
            }
            val cfTurnUrls = listOf(
                "turn:turn.cloudflare.com:3478?transport=udp",
                "turn:turn.cloudflare.com:3478?transport=tcp",
                "turns:turn.cloudflare.com:443?transport=tcp",
                "turns:turn.cloudflare.com:5349?transport=tcp"
            )
            listOf(
                PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder(cfTurnUrls)
                    .setUsername(username)
                    .setPassword(credential)
                    .createIceServer()
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Converts direct Cloudflare TURN credential JSON into standard `{"iceServers":[...]}` format for caching.
     */
    internal fun wrapDirectCloudflareTurnAsIceServersJson(directJsonStr: String): String? {
        return try {
            val json = JSONObject(directJsonStr)
            val username = json.optString("username", "").trim()
            val credential = json.optString("credential", "").trim()
            if (username.isBlank() || credential.isBlank()) return null
            val wrapper = JSONObject()
            val arr = org.json.JSONArray()
            arr.put(
                JSONObject().apply {
                    put(
                        "urls",
                        org.json.JSONArray().apply {
                            put("stun:stun.cloudflare.com:3478")
                            put("turn:turn.cloudflare.com:3478?transport=udp")
                            put("turn:turn.cloudflare.com:3478?transport=tcp")
                            put("turns:turn.cloudflare.com:443?transport=tcp")
                        }
                    )
                    put("username", username)
                    put("credential", credential)
                }
            )
            wrapper.put("iceServers", arr)
            wrapper.toString()
        } catch (_: Exception) {
            null
        }
    }

    internal fun hasActiveCloudflareTurnServer(servers: List<PeerConnection.IceServer>?): Boolean {
        if (servers.isNullOrEmpty()) return false
        return servers.any { server ->
            server.urls.any { it.contains("turn.cloudflare.com", ignoreCase = true) }
        }
    }

    internal fun hasRealActiveTurnServer(servers: List<PeerConnection.IceServer>?): Boolean {
        if (servers.isNullOrEmpty()) return false
        return servers.any { server ->
            !server.username.equals("openrelayproject", ignoreCase = true) &&
                server.urls.any {
                    it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true)
                }
        }
    }

    internal fun getCloudflareTurnUsername(servers: List<PeerConnection.IceServer>?): String? {
        if (servers.isNullOrEmpty()) return null
        return servers.firstOrNull { server ->
            server.urls.any { it.contains("turn.cloudflare.com", ignoreCase = true) } &&
                !server.username.isNullOrBlank()
        }?.username?.trim()
    }

    /**
     * Extracts the Unix epoch expiry (seconds) embedded in Cloudflare Realtime TURN usernames.
     * Cloudflare TURN usernames start with `g<version><8-hex-epoch-seconds>...` (e.g., `g16b1bb92c...`, `g26b20ffa7...`).
     * `speed.cloudflare.com/turn-creds` tokens expire in 300s (5 minutes), whereas paid Calls API
     * tokens expire in up to 86400s (24 hours). Decoding this exact timestamp prevents ever
     * constructing a PeerConnection with expired TURN credentials (which causes `relay=0` on CGNAT).
     */
    internal fun extractCloudflareTurnExpiryEpochSec(servers: List<PeerConnection.IceServer>?): Long? {
        val username = getCloudflareTurnUsername(servers) ?: return null
        if (username.length >= 10 && username[0] == 'g' && username[1].isDigit()) {
            val hexEpoch = username.substring(2, 10)
            val parsed = hexEpoch.toLongOrNull(16)
            if (parsed != null && parsed > 1_600_000_000L) {
                return parsed
            }
        }
        return null
    }

    /**
     * Returns true iff [servers] contains an active Cloudflare Anycast TURN server whose
     * credential is NOT expired and has at least [minRemainingSec] seconds remaining.
     */
    internal fun areIceServersFresh(
        servers: List<PeerConnection.IceServer>?,
        minRemainingSec: Long = 60L,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): Boolean {
        if (!hasActiveCloudflareTurnServer(servers)) return false
        val expirySec = extractCloudflareTurnExpiryEpochSec(servers) ?: return true
        return (expirySec - nowSec) >= minRemainingSec
    }

    private fun fetchDirectCloudflareTurnServers(context: Context): List<PeerConnection.IceServer>? {
        return try {
            val req = Request.Builder()
                .url("https://speed.cloudflare.com/turn-creds")
                .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                .addHeader("Origin", "https://speed.cloudflare.com")
                .addHeader("Referer", "https://speed.cloudflare.com/")
                .get()
                .build()
            turnHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string() ?: return null
                    val parsed = parseDirectCloudflareTurnCredsJson(body)
                    if (!parsed.isNullOrEmpty()) {
                        wrapDirectCloudflareTurnAsIceServersJson(body)?.let { wrapped ->
                            saveCachedIceServers(context, wrapped)
                        }
                        com.example.util.logging.LksLogger.i(
                            "WebRtcEngine",
                            "⚡ Auto-minted live Cloudflare Anycast TURN credentials (turn.cloudflare.com UDP/TCP/TLS 443)"
                        )
                        return parsed
                    }
                }
            }
            null
        } catch (e: Exception) {
            com.example.util.logging.LksLogger.w("WebRtcEngine", "Direct Cloudflare TURN mint fallback failed: ${e.message}")
            null
        }
    }

    fun saveCachedIceServers(context: Context, jsonStr: String) {
        try {
            val prefs = context.getSharedPreferences("lks_webrtc_cache", Context.MODE_PRIVATE)
            prefs.edit()
                .putString("cached_ice_servers", jsonStr)
                .putLong("cached_ice_servers_time", System.currentTimeMillis())
                .apply()
        } catch (_: Exception) {}
    }

    fun loadCachedIceServers(context: Context): List<PeerConnection.IceServer>? {
        return try {
            val prefs = context.getSharedPreferences("lks_webrtc_cache", Context.MODE_PRIVATE)
            val jsonStr = prefs.getString("cached_ice_servers", null) ?: return null
            val time = prefs.getLong("cached_ice_servers_time", 0L)
            // Hard ceiling 12h, PLUS exact per-token expiry validation so 5-min speed.cloudflare tokens
            // are NEVER returned after expiring.
            if (System.currentTimeMillis() - time > 12 * 60 * 60 * 1000L) return null
            val parsed = parseIceServersFromJson(jsonStr)
            if (areIceServersFresh(parsed, minRemainingSec = 60L)) parsed else null
        } catch (_: Exception) {
            null
        }
    }

    fun fetchFreshIceServersFromWorker(
        context: Context,
        workerUrlProvider: () -> String,
        workerSecretProvider: () -> String
    ): List<PeerConnection.IceServer>? {
        var workerParsed: List<PeerConnection.IceServer>? = null
        val workerUrl = workerUrlProvider()
            .removeSuffix("/").let { if (it.endsWith("/call")) it.dropLast(5) else it }
        val workerHost = try { java.net.URL(workerUrl).host ?: "" } catch (_: Exception) { "" }
        val skipWorkerForOutage = workerHost.isNotBlank() && ResilientDns.isHostCircuitOpen(workerHost)

        if (!skipWorkerForOutage) {
            try {
                val req = Request.Builder()
                    .url("$workerUrl/turn-credentials")
                    .addHeader("X-Worker-Secret", workerSecretProvider())
                    .addHeader("User-Agent", "LKS-Dialer-Android")
                    .get()
                    .build()
                turnWorkerFastClient.newCall(req).execute().use { resp ->
                    if (workerHost.isNotBlank()) ResilientDns.recordHostSuccess(workerHost)
                    if (resp.isSuccessful) {
                        val body = resp.body?.string() ?: ""
                        val parsed = parseIceServersFromJson(body)
                        if (areIceServersFresh(parsed, minRemainingSec = 75L)) {
                            saveCachedIceServers(context, body)
                            return parsed
                        } else if (hasActiveCloudflareTurnServer(parsed)) {
                            val exp = extractCloudflareTurnExpiryEpochSec(parsed)
                            val rem = if (exp != null) exp - (System.currentTimeMillis() / 1000L) else -999L
                            com.example.util.logging.LksLogger.w(
                                "WebRtcEngine",
                                "Worker returned stale/expired Cloudflare TURN credential (remaining=${rem}s) — minting fresh credential directly"
                            )
                        }
                        workerParsed = parsed
                    }
                }
            } catch (e: Exception) {
                val isTransportFailure = e is java.net.SocketTimeoutException ||
                    e is java.net.ConnectException ||
                    e is java.net.UnknownHostException
                if (isTransportFailure && workerHost.isNotBlank()) {
                    ResilientDns.markHostConnectFailure(workerHost)
                }
                com.example.util.logging.LksLogger.w("WebRtcEngine", "Worker TURN fetch failed, trying direct Cloudflare Anycast TURN minting: ${e.message}")
            }
        } else {
            com.example.util.logging.LksLogger.i(
                "WebRtcEngine",
                "⚡ Worker circuit open ($workerHost) — bypassing straight to direct Cloudflare Anycast TURN minting"
            )
        }

        // If the Worker is blocked/unreachable on cellular (e.g. BSNL 4G), returned STUN-only,
        // or returned a stale token, mint fresh live Cloudflare Anycast TURN credentials directly!
        val directCf = fetchDirectCloudflareTurnServers(context)
        if (!directCf.isNullOrEmpty() && areIceServersFresh(directCf, minRemainingSec = 45L)) {
            return directCf
        }
        return workerParsed
    }

    fun preferOpusAndEnableFec(sdp: String, maxAverageBitrateBps: Int = 32_000): String {
        val targetBitrate = maxAverageBitrateBps.coerceIn(12_000, 64_000)
        val lines = sdp.split("\r\n").toMutableList()
        var opusPayloadType: String? = null
        var redPayloadType: String? = null

        for (line in lines) {
            if (line.startsWith("a=rtpmap:") && line.contains("opus/48000", ignoreCase = true)) {
                opusPayloadType = line.substringAfter("a=rtpmap:").substringBefore(" ").trim()
            } else if (line.startsWith("a=rtpmap:") && line.contains("red/48000", ignoreCase = true)) {
                redPayloadType = line.substringAfter("a=rtpmap:").substringBefore(" ").trim()
            }
        }

        if (opusPayloadType == null) return sdp

        // 1. Prioritize Opus/48000 FIRST on the m=audio line.
        // Putting RFC 2198 RED ahead of Opus causes RED packet wrapping/duplication on any loss,
        // which inflates cellular TURN packet sizes and triggers bufferbloat + broken audio on 4G links.
        // Opus's native in-band FEC (useinbandfec=1) repairs packet drops cleanly without RED bloat.
        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("m=audio ")) {
                val parts = line.split(" ").toMutableList()
                if (parts.size > 3 && parts.contains(opusPayloadType)) {
                    val header = parts.subList(0, 3)
                    val payloads = parts.subList(3, parts.size).toMutableList()
                    if (redPayloadType != null && payloads.contains(redPayloadType)) {
                        payloads.remove(redPayloadType)
                        payloads.add(0, redPayloadType)
                    }
                    payloads.remove(opusPayloadType)
                    payloads.add(0, opusPayloadType)
                    lines[i] = (header + payloads).joinToString(" ")
                }
                break
            }
        }

        // 2. Configure Opus fmtp for crisp, low-latency, cellular-efficient voice (matching WhatsApp's profile):
        // - useinbandfec=1: Repairs isolated cellular packet drops cleanly without RED bloat
        // - usedtx=1: Discontinuous transmission suppresses silence packets, cutting 4G/5G uplink congestion & cracking
        // - minptime=10;ptime=20;maxptime=20: Strict 20ms real-time packetization (zero laggy 40/60ms coalescing)
        // - maxaveragebitrate=32000 (18000 in Low Data Mode); fullband 48kHz capture/playback with VBR mono
        var fmtpFound = false
        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("a=fmtp:$opusPayloadType")) {
                fmtpFound = true
                var newLine = line
                    .replace("usedtx=0", "usedtx=1")
                    .replace(Regex("maxaveragebitrate=\\d+"), "maxaveragebitrate=$targetBitrate")
                    .replace("maxptime=40", "maxptime=20")
                    .replace("maxptime=60", "maxptime=20")
                if (!newLine.contains("useinbandfec=")) newLine += ";useinbandfec=1"
                if (!newLine.contains("maxaveragebitrate=")) newLine += ";maxaveragebitrate=$targetBitrate"
                if (!newLine.contains("maxplaybackrate=")) newLine += ";maxplaybackrate=48000"
                if (!newLine.contains("sprop-maxcapturerate=")) newLine += ";sprop-maxcapturerate=48000"
                if (!newLine.contains("ptime=")) newLine += ";ptime=20"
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
                    lines.add(
                        i + 1,
                        "a=fmtp:$opusPayloadType minptime=10;ptime=20;maxptime=20;useinbandfec=1;maxaveragebitrate=$targetBitrate;maxplaybackrate=48000;sprop-maxcapturerate=48000;usedtx=1;stereo=0;sprop-stereo=0;cbr=0"
                    )
                    break
                }
            }
        }

        return lines.joinToString("\r\n")
    }

    internal data class QualityAssessment(
        val bars: Int,
        val badge: String,
        val nextConsecutiveWeakWindows: Int
    )

    internal enum class QualityIceRestartReason {
        NONE,
        ZERO_INBOUND_RTP,
        SUSTAINED_LOSS
    }

    /**
     * Evaluates whether active quality telemetry warrants a destructive mid-call ICE restart.
     * Enforces post-connect warmup grace, in-flight suppression, per-call restart caps,
     * remote-mute immunity, and high cooldowns so slow 4G/5G cross-carrier TURN calls do not
     * enter self-inflicted ICE restart storms that wipe SDP answers and break voice.
     */
    internal fun evaluateQualityIceRestart(
        isAnswered: Boolean,
        isOnHold: Boolean,
        isRemoteMuted: Boolean,
        isIceConnected: Boolean,
        iceConnectedAgeMs: Long,
        iceRestartInFlight: Boolean,
        msSinceLastIceRestart: Long,
        iceRestartCountThisCall: Int,
        consecutiveZeroInboundWindows: Int,
        consecutiveSevereLossWindows: Int,
        smoothedRttMs: Double,
        smoothedLossPercent: Double
    ): QualityIceRestartReason {
        if (!isAnswered || isOnHold || !isIceConnected || iceRestartInFlight) {
            return QualityIceRestartReason.NONE
        }
        if (iceConnectedAgeMs < 6_000L) {
            return QualityIceRestartReason.NONE
        }
        if (iceRestartCountThisCall >= 8) {
            return QualityIceRestartReason.NONE
        }
        if (msSinceLastIceRestart in 0L until 22_000L) {
            return QualityIceRestartReason.NONE
        }
        if (!isRemoteMuted && consecutiveZeroInboundWindows >= 6) {
            return QualityIceRestartReason.ZERO_INBOUND_RTP
        }
        val isSevereMediaDegradation = (smoothedLossPercent >= 25.0) ||
            (smoothedLossPercent >= 12.0 && smoothedRttMs >= 1100.0) ||
            (smoothedRttMs >= 1800.0)
        if (isSevereMediaDegradation &&
            consecutiveSevereLossWindows >= 10 &&
            (msSinceLastIceRestart < 0L || msSinceLastIceRestart >= 35_000L)
        ) {
            return QualityIceRestartReason.SUSTAINED_LOSS
        }
        return QualityIceRestartReason.NONE
    }

    /**
     * Evaluates call quality from smoothed audio RTT, packet loss %, and jitter (ms)
     * with hysteresis so momentary 1-window cellular hiccups or low-loss cellular TURN latency
     * spikes don't flash "Weak Network" or cause bitrate thrashing while real sustained loss
     * triggers fast adaptation.
     */
    internal fun assessCallQuality(
        smoothedRttMs: Double,
        smoothedLossPercent: Double,
        smoothedJitterMs: Double,
        isVideoCall: Boolean,
        previousConsecutiveWeakWindows: Int
    ): QualityAssessment {
        val isLowLossCellularLatencySpike = smoothedLossPercent < 16.0 && smoothedRttMs < 1500.0
        val rawBars = when {
            smoothedRttMs < 180.0 && smoothedLossPercent < 3.0 && smoothedJitterMs < 40.0 -> 5
            smoothedRttMs < 320.0 && smoothedLossPercent < 7.0 && smoothedJitterMs < 70.0 -> 4
            smoothedRttMs < 520.0 && smoothedLossPercent < 13.0 && smoothedJitterMs < 110.0 -> 3
            (smoothedRttMs < 850.0 || isLowLossCellularLatencySpike) && smoothedLossPercent < 22.0 -> 2
            else -> 1
        }

        val nextWeakWindows = if (rawBars == 1) previousConsecutiveWeakWindows + 1 else 0
        // Require 2 consecutive degraded windows (~4s) before showing "Weak Network" so transient cell spikes stay smooth
        val effectiveBars = if (rawBars == 1 && nextWeakWindows < 2) 2 else rawBars

        val prefix = if (isVideoCall) "HD Video" else "HD Audio"
        val rttInt = smoothedRttMs.toInt()
        val badge = when {
            effectiveBars >= 4 -> if (rttInt > 0) "$prefix • ${rttInt}ms" else prefix
            effectiveBars == 3 -> if (rttInt > 0) "Good • ${rttInt}ms" else "Good"
            effectiveBars == 2 -> "Fair Connection"
            else -> "Weak Network"
        }

        return QualityAssessment(
            bars = effectiveBars,
            badge = badge,
            nextConsecutiveWeakWindows = nextWeakWindows
        )
    }

    internal fun extractIceUfrag(sdp: String?): String? {
        if (sdp.isNullOrBlank()) return null
        val match = Regex("""(?m)^a=ice-ufrag:([^\r\n]+)""").find(sdp)
        return match?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null }
    }

    internal fun extractIcePwd(sdp: String?): String? {
        if (sdp.isNullOrBlank()) return null
        val match = Regex("""(?m)^a=ice-pwd:([^\r\n]+)""").find(sdp)
        return match?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null }
    }

    internal fun hasVideoMediaSection(sdp: String?): Boolean {
        if (sdp.isNullOrBlank()) return false
        return Regex("""(?m)^m=video\s""").containsMatchIn(sdp)
    }

    internal fun extractSdpOriginVersion(sdp: String?): String? {
        if (sdp.isNullOrBlank()) return null
        val match = Regex("""(?m)^o=\S+\s+\S+\s+(\S+)\s+""").find(sdp)
        return match?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null }
    }

    /**
     * Returns true if [newRawSdp] represents the SAME signaling offer/answer already processed
     * (either identical raw SDP, or identical `o=` session version, `a=ice-ufrag`, and media layout `m=video`).
     * Prevents normalized WebRTC `pc.remoteDescription.description` formatting diffs from
     * re-triggering `setRemoteDescription` or wiping gathered ICE candidates on push retries,
     * while ensuring subsequent mid-call renegotiations (which increment the `o=` session version) are always applied.
     */
    internal fun isSameSdpIceSession(
        prevRawSdp: String?,
        prevIceUfrag: String?,
        prevHasVideo: Boolean,
        newRawSdp: String
    ): Boolean {
        if (prevRawSdp != null && prevRawSdp == newRawSdp) return true
        val prevOriginVer = extractSdpOriginVersion(prevRawSdp)
        val newOriginVer = extractSdpOriginVersion(newRawSdp)
        if (prevOriginVer != null && newOriginVer != null && prevOriginVer != newOriginVer) {
            return false
        }
        val newUfrag = extractIceUfrag(newRawSdp)
        if (!prevIceUfrag.isNullOrBlank() && !newUfrag.isNullOrBlank()) {
            return prevIceUfrag == newUfrag && prevHasVideo == hasVideoMediaSection(newRawSdp)
        }
        return false
    }

    /**
     * Returns true strictly when [newRawSdp] carries a NEW `a=ice-ufrag` relative to [prevIceUfrag],
     * indicating an intentional ICE restart rather than an initial offer retry or video-only renegotiation.
     */
    internal fun isIceRestartSdp(prevIceUfrag: String?, newRawSdp: String): Boolean {
        if (prevIceUfrag.isNullOrBlank()) return false
        val newUfrag = extractIceUfrag(newRawSdp) ?: return false
        return newUfrag != prevIceUfrag
    }

    /**
     * Decides whether an AudioFocus loss callback (`AUDIOFOCUS_LOSS` = -1 or `AUDIOFOCUS_LOSS_TRANSIENT` = -2)
     * should place the active VoIP call into `CELLULAR_HOLD` (which mutes mic & remote playback).
     *
     * Prevents Bluetooth SCO negotiation, Telecom chimes, or AudioFocus refresh transients during call setup
     * or mid-call from silently muting the call into a false "On Hold (Cellular Call)" state.
     */
    internal fun shouldTriggerAudioFocusHold(
        focusChange: Int,
        msSinceFocusGrant: Long,
        isCellularCallActive: Boolean,
        telephonyCheckAvailable: Boolean,
        startupGraceMs: Long = 5_000L
    ): Boolean {
        // Only AUDIOFOCUS_LOSS (-1) and AUDIOFOCUS_LOSS_TRANSIENT (-2) can ever trigger hold
        if (focusChange != -1 && focusChange != -2) return false
        // Confirmed GSM/cellular call always takes precedence
        if (isCellularCallActive) return true
        // Suppress startup focus transients for both LOSS and LOSS_TRANSIENT
        if (msSinceFocusGrant in 0L until startupGraceMs) return false
        // If we verified TelephonyManager + AudioManager mode and NO cellular call is active,
        // do NOT drop a live VoIP call into "On Hold (Cellular Call)" on BT/notification focus blips
        if (telephonyCheckAvailable) return false
        // Fallback when READ_PHONE_STATE is unavailable: only hold on permanent LOSS outside grace
        return focusChange == -1
    }

    /**
     * Returns true when a fresh incoming call from the SAME peer with a different [incomingCallId]
     * should cleanly supersede the current local call (e.g., immediate redial after a technical drop
     * where the old call is still stuck in RINGING/DISCONNECTED/half-open ANSWERED).
     * Never returns true for a DIFFERENT peer (Call Waiting busy guard remains active).
     */
    internal fun shouldSupersedeActiveCallForRedial(
        activeCallId: String?,
        incomingCallId: String,
        isSamePeer: Boolean,
        isSimultaneousGlare: Boolean,
        isActiveStatusBusy: Boolean,
        activeCreatedAtMs: Long,
        incomingCreatedAtMs: Long,
        isTransportConnected: Boolean
    ): Boolean {
        if (activeCallId.isNullOrBlank() || incomingCallId.isBlank() || activeCallId == incomingCallId) {
            return false
        }
        if (!isSamePeer || isSimultaneousGlare || !isActiveStatusBusy) {
            return false
        }
        // Always allow superseding a stale/ringing/disconnected call from the same peer
        if (!isTransportConnected) return true
        // If transport still appears connected locally (e.g. half-open CGNAT socket after peer dropped & redialed 2s later),
        // allow a strictly newer call invite from the exact same peer (same number cannot legitimately speak + redial simultaneously).
        if (incomingCreatedAtMs > 0L && activeCreatedAtMs > 0L) {
            return incomingCreatedAtMs > activeCreatedAtMs
        }
        return incomingCreatedAtMs > 0L
    }

    /**
     * Returns true when the live PeerConnection should be updated with `pc.setConfiguration(...)`
     * before an ICE restart because its applied TURN credential username does not match the
     * currently cached fresh Cloudflare TURN credential username (critical for 15–60 min calls
     * where background pre-refresh updated `iceServers` before the restart fired).
     */
    internal fun shouldApplyTurnCredentialsOnRestart(
        appliedTurnUsername: String?,
        currentServers: List<PeerConnection.IceServer>?,
        minRemainingSec: Long = 60L,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): Boolean {
        if (!areIceServersFresh(currentServers, minRemainingSec = minRemainingSec, nowSec = nowSec)) {
            return false
        }
        val freshUsername = getCloudflareTurnUsername(currentServers)
        return appliedTurnUsername.isNullOrBlank() || freshUsername != appliedTurnUsername
    }

    /**
     * Resolves the resulting [CallHoldPhase] when a remote hold signal arrives via DataChannel
     * or Firestore/REST snapshot.
     * Local device states (`LOCAL_HOLD`, `CELLULAR_HOLD`) are ALWAYS authoritative on this device
     * and must NEVER be cleared or overwritten by a stale remote snapshot (e.g., when mobile data
     * stalls during a SIM call) or by a remote peer's hold toggle.
     */
    internal fun resolveRemoteHoldPhase(
        currentPhase: CallHoldPhase,
        remoteHold: Boolean,
        isHeldByMe: Boolean
    ): CallHoldPhase {
        if (currentPhase == CallHoldPhase.LOCAL_HOLD || currentPhase == CallHoldPhase.CELLULAR_HOLD) {
            return currentPhase
        }
        return when {
            !remoteHold -> CallHoldPhase.ACTIVE
            isHeldByMe -> CallHoldPhase.ACTIVE // Ignore stale self-authored hold echo if local state already resumed
            else -> CallHoldPhase.REMOTE_HOLD
        }
    }
}
