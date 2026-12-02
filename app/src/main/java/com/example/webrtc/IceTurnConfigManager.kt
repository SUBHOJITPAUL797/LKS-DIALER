package com.example.webrtc

import android.content.Context
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.net.HttpURLConnection
import java.net.URL

/**
 * Manages STUN/TURN ICE server configurations, Cloudflare Anycast TURN credential rotation,
 * firewall-piercing port 80/443 synthesis, and Opus/FEC SDP tuning.
 */
internal object IceTurnConfigManager {

    fun buildDefaultGlobalIceServers(): List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder(
            listOf(
                "turn:a.relay.metered.ca:80",
                "turn:a.relay.metered.ca:443?transport=tcp",
                "turns:a.relay.metered.ca:443?transport=tcp"
            )
        ).setUsername("openrelayproject").setPassword("openrelayproject").createIceServer()
    )

    fun buildRtcConfiguration(servers: List<PeerConnection.IceServer>): PeerConnection.RTCConfiguration {
        return PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            iceCandidatePoolSize = 5
            pruneTurnPorts = true
        }
    }

    fun parseIceServersFromJson(jsonStr: String): List<PeerConnection.IceServer>? {
        return try {
            val json = JSONObject(jsonStr)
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
                // Keep 3 crisp Cloudflare Anycast TURN transports (UDP 3478 fast-path, TCP 3478, TLS 443 CGNAT bypass)
                // instead of allocating 6+ redundant ports (:80, :5349) that multiply ICE connectivity check latency.
                if (username != null && credential != null && urlList.any { it.contains("turn.cloudflare.com", ignoreCase = true) }) {
                    val cfCore = listOf(
                        "turn:turn.cloudflare.com:3478?transport=udp",
                        "turn:turn.cloudflare.com:3478?transport=tcp",
                        "turns:turn.cloudflare.com:443?transport=tcp"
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
            if (hasStun) {
                servers + listOf(
                    PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
                )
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
            // Cache valid for 2 hours so rotating TURN credentials are always fresh across networks
            if (System.currentTimeMillis() - time > 2 * 60 * 60 * 1000L) return null
            parseIceServersFromJson(jsonStr)
        } catch (_: Exception) {
            null
        }
    }

    fun fetchFreshIceServersFromWorker(
        context: Context,
        workerUrlProvider: () -> String,
        workerSecretProvider: () -> String
    ): List<PeerConnection.IceServer>? {
        var conn: HttpURLConnection? = null
        return try {
            val workerUrl = workerUrlProvider()
                .removeSuffix("/").let { if (it.endsWith("/call")) it.dropLast(5) else it }
            val url = URL("$workerUrl/turn-credentials")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("X-Worker-Secret", workerSecretProvider())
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

    fun preferOpusAndEnableFec(sdp: String): String {
        val lines = sdp.split("\r\n").toMutableList()
        var opusPayloadType: String? = null

        for (line in lines) {
            if (line.startsWith("a=rtpmap:") && line.contains("opus/48000", ignoreCase = true)) {
                opusPayloadType = line.substringAfter("a=rtpmap:").substringBefore(" ").trim()
                break
            }
        }

        if (opusPayloadType == null) return sdp

        // 1. Prioritize Opus as the #1 preferred codec on the m=audio line
        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("m=audio ")) {
                val parts = line.split(" ").toMutableList()
                if (parts.size > 3 && parts.contains(opusPayloadType)) {
                    val header = parts.subList(0, 3)
                    val payloads = parts.subList(3, parts.size).toMutableList()
                    payloads.remove(opusPayloadType)
                    payloads.add(0, opusPayloadType)
                    lines[i] = (header + payloads).joinToString(" ")
                }
                break
            }
        }

        // 2. Configure Opus fmtp for crystal-clear HD voice & long-distance resilience:
        // - useinbandfec=1 & packetlossperc=15: Pre-primes Opus LBRR Forward Error Correction so long-distance packet drops are reconstructed before voice breaks
        // - usedtx=0: Disable Discontinuous Transmission so quiet consonant syllables are NEVER clipped or robotic
        // - ptime=20;minptime=20;maxptime=60: Standard 20ms frame pacing with adaptive 40-60ms coalescing on high-RTT links
        // - maxaveragebitrate=64000;maxplaybackrate=48000: Full-band 48kHz HD Voice clarity
        var fmtpFound = false
        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("a=fmtp:$opusPayloadType")) {
                fmtpFound = true
                var newLine = line
                    .replace("usedtx=1", "usedtx=0")
                    .replace("minptime=10", "minptime=20")
                    .replace("maxptime=20", "maxptime=60")
                    .replace("maxptime=40", "maxptime=60")
                if (!newLine.contains("useinbandfec=")) newLine += ";useinbandfec=1"
                if (!newLine.contains("packetlossperc=")) newLine += ";packetlossperc=15"
                if (!newLine.contains("maxaveragebitrate=")) newLine += ";maxaveragebitrate=64000"
                if (!newLine.contains("maxplaybackrate=")) newLine += ";maxplaybackrate=48000"
                if (!newLine.contains("ptime=")) newLine += ";ptime=20"
                if (!newLine.contains("minptime=")) newLine += ";minptime=20"
                if (!newLine.contains("maxptime=")) newLine += ";maxptime=60"
                if (!newLine.contains("usedtx=")) newLine += ";usedtx=0"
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
                        "a=fmtp:$opusPayloadType minptime=20;ptime=20;maxptime=60;useinbandfec=1;packetlossperc=15;maxaveragebitrate=64000;maxplaybackrate=48000;usedtx=0;stereo=0;sprop-stereo=0;cbr=0"
                    )
                    break
                }
            }
        }

        return lines.joinToString("\r\n")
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

    /**
     * Returns true if [newRawSdp] represents the SAME signaling offer/answer already processed
     * (either identical raw SDP, or identical `a=ice-ufrag` and identical media layout `m=video`).
     * Prevents normalized WebRTC `pc.remoteDescription.description` formatting diffs from
     * re-triggering `setRemoteDescription` or wiping gathered ICE candidates on push retries.
     */
    internal fun isSameSdpIceSession(
        prevRawSdp: String?,
        prevIceUfrag: String?,
        prevHasVideo: Boolean,
        newRawSdp: String
    ): Boolean {
        if (prevRawSdp != null && prevRawSdp == newRawSdp) return true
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
}
