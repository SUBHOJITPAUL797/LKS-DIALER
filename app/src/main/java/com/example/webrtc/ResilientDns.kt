package com.example.webrtc

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Resilient OkHttp [Dns] resolver that uses [Dns.SYSTEM] first and automatically falls back
 * to direct-IP DNS-over-HTTPS (Cloudflare 1.1.1.1 -> Google 8.8.8.8) and stale-cached valid IPs
 * when carrier cellular DNS throws `EAI_NODATA` / `UnknownHostException` while raw HTTPS works.
 *
 * TLS SNI and certificate hostname verification stay strict because OkHttp still validates the
 * certificate against the original URL hostname regardless of which IP [lookup] returns.
 */
internal object ResilientDns : Dns {
    private const val TAG = "ResilientDns"
    private const val CACHE_TTL_MS = 10 * 60 * 1000L

    private data class CachedEntry(
        val addresses: List<InetAddress>,
        val cachedAtMs: Long
    )

    private const val UNHEALTHY_IP_TTL_MS = 120_000L
    private const val HOST_CIRCUIT_OPEN_MS = 20_000L
    private const val HOST_FAILURE_THRESHOLD = 4
    private const val DOH_DEGRADED_RETRY_COOLDOWN_MS = 15_000L
    private const val MAX_RETURNED_IPS = 3

    private val cache = ConcurrentHashMap<String, CachedEntry>()
    private val unhealthyAddresses = ConcurrentHashMap<String, Long>()
    private val hostFailureCounts = ConcurrentHashMap<String, Int>()
    private val hostCircuitOpenUntil = ConcurrentHashMap<String, Long>()
    private val lastDegradedDohAttemptMs = ConcurrentHashMap<String, Long>()

    // Direct-IP URLs require zero DNS resolution to reach Cloudflare / Google DoH endpoints
    private val dohHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1400, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .writeTimeout(1500, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun markAddressUnhealthy(hostname: String, address: InetAddress?) {
        val hostIp = address?.hostAddress ?: return
        if (hostname.isBlank()) return
        unhealthyAddresses["$hostname|$hostIp"] = System.currentTimeMillis()
        Log.w(TAG, "Demoted unreachable IP $hostIp for $hostname for ${UNHEALTHY_IP_TTL_MS / 1000}s")
    }

    fun markHostConnectFailure(hostname: String, nowMs: Long = System.currentTimeMillis()) {
        if (hostname.isBlank()) return
        val newCount = (hostFailureCounts[hostname] ?: 0) + 1
        hostFailureCounts[hostname] = newCount
        if (newCount >= HOST_FAILURE_THRESHOLD) {
            val prevOpenUntil = hostCircuitOpenUntil[hostname]
            val wasOpen = prevOpenUntil != null && nowMs < prevOpenUntil
            if (!wasOpen) {
                hostCircuitOpenUntil[hostname] = nowMs + HOST_CIRCUIT_OPEN_MS
                Log.w(TAG, "Opened host circuit breaker for $hostname for ${HOST_CIRCUIT_OPEN_MS / 1000}s after $newCount transport failures")
            }
        }
    }

    fun recordHostSuccess(hostname: String) {
        if (hostname.isBlank()) return
        hostFailureCounts.remove(hostname)
        hostCircuitOpenUntil.remove(hostname)
    }

    fun isHostCircuitOpen(hostname: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (hostname.isBlank()) return false
        val openUntil = hostCircuitOpenUntil[hostname] ?: return false
        if (nowMs >= openUntil) {
            hostCircuitOpenUntil.remove(hostname)
            hostFailureCounts.remove(hostname)
            return false
        }
        return true
    }

    internal fun sortHealthyFirst(hostname: String, addresses: List<InetAddress>, nowMs: Long = System.currentTimeMillis()): List<InetAddress> {
        if (addresses.size <= 1) return addresses
        val healthy = mutableListOf<InetAddress>()
        val degraded = mutableListOf<InetAddress>()
        for (addr in addresses) {
            val key = "$hostname|${addr.hostAddress}"
            val failedAt = unhealthyAddresses[key]
            if (failedAt != null && (nowMs - failedAt) < UNHEALTHY_IP_TTL_MS) {
                degraded.add(addr)
            } else {
                if (failedAt != null) unhealthyAddresses.remove(key)
                healthy.add(addr)
            }
        }
        return if (healthy.isNotEmpty()) healthy + degraded else degraded
    }

    internal fun clearHealthStateForTest() {
        unhealthyAddresses.clear()
        hostFailureCounts.clear()
        hostCircuitOpenUntil.clear()
        lastDegradedDohAttemptMs.clear()
        cache.clear()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname.isBlank()) throw UnknownHostException("Blank hostname")

        val now = System.currentTimeMillis()
        // If already a literal IP or valid via system DNS, return immediately (0ms extra overhead when healthy)
        val systemError: UnknownHostException = try {
            val resolved = Dns.SYSTEM.lookup(hostname)
            if (resolved.isNotEmpty()) {
                val hasHealthySystemIp = sortHealthyFirst(hostname, resolved, now).let { sorted ->
                    val firstKey = "$hostname|${sorted.firstOrNull()?.hostAddress}"
                    val failedAt = unhealthyAddresses[firstKey]
                    failedAt == null || (now - failedAt) >= UNHEALTHY_IP_TTL_MS
                }
                val combined = if (hasHealthySystemIp) {
                    resolved
                } else {
                    // System DNS only gave degraded IPs: try DoH A + AAAA for fresh alternate edge IPs
                    // at most once per cooldown window so concurrent lookups do not amplify a carrier outage.
                    val lastAttempt = lastDegradedDohAttemptMs[hostname] ?: 0L
                    if ((now - lastAttempt) >= DOH_DEGRADED_RETRY_COOLDOWN_MS) {
                        lastDegradedDohAttemptMs[hostname] = now
                        (resolved + resolveViaDoh(hostname)).distinctBy { it.hostAddress }
                    } else {
                        resolved
                    }
                }
                val ordered = sortHealthyFirst(hostname, combined, now)
                cache[hostname] = CachedEntry(ordered, now)
                return ordered.take(MAX_RETURNED_IPS)
            }
            UnknownHostException("System DNS returned empty list for $hostname")
        } catch (uhe: UnknownHostException) {
            uhe
        }

        // System DNS failed (e.g. cellular EAI_NODATA / Private DNS stall): try DoH endpoints
        val dohResolved = resolveViaDoh(hostname)
        if (dohResolved.isNotEmpty()) {
            val ordered = sortHealthyFirst(hostname, dohResolved, now)
            cache[hostname] = CachedEntry(ordered, now)
            Log.i(TAG, "Recovered DNS for $hostname via DoH (${ordered.size} addr)")
            return ordered.take(MAX_RETURNED_IPS)
        }

        // Last-resort fallback: reuse recent known-good IP from this session
        val cached = cache[hostname]
        if (cached != null && cached.addresses.isNotEmpty() &&
            (now - cached.cachedAtMs) <= CACHE_TTL_MS
        ) {
            Log.w(TAG, "Using cached IP fallback for $hostname after system + DoH failure")
            return sortHealthyFirst(hostname, cached.addresses, now).take(MAX_RETURNED_IPS)
        }

        throw systemError
    }

    private fun resolveViaDoh(hostname: String): List<InetAddress> {
        val encoded = URLEncoder.encode(hostname, "UTF-8")
        val endpoints = listOf(
            "https://1.1.1.1/dns-query?name=$encoded&type=A",
            "https://8.8.8.8/resolve?name=$encoded&type=A",
            "https://1.1.1.1/dns-query?name=$encoded&type=AAAA"
        )
        val collected = mutableListOf<InetAddress>()
        for (url in endpoints) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .addHeader("Accept", "application/dns-json")
                    .get()
                    .build()
                dohHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body?.string() ?: return@use
                    val ips = parseDohAnswerIps(body)
                    for (ip in ips) {
                        try {
                            collected.add(InetAddress.getByName(ip))
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
                // Try next DoH endpoint
            }
        }
        return collected.distinctBy { it.hostAddress }
    }

    internal fun parseDohAnswerIps(jsonBody: String): List<String> {
        if (jsonBody.isBlank()) return emptyList()
        return try {
            val root = JSONObject(jsonBody)
            val status = root.optInt("Status", 0)
            if (status != 0) return emptyList()
            val answers = root.optJSONArray("Answer") ?: return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until answers.length()) {
                val obj = answers.optJSONObject(i) ?: continue
                val type = obj.optInt("type", -1)
                // Accept A (1) and AAAA (28) literal address records; ignore CNAME (5)
                if (type == 1 || type == 28) {
                    val data = obj.optString("data").trim()
                    if (data.isNotBlank() && isIpLiteral(data)) {
                        out.add(data)
                    }
                }
            }
            out.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun isIpLiteral(value: String): Boolean {
        val ipv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        if (ipv4.matches(value)) return true
        return value.contains(':') && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    }

    fun isNetworkInternetValidated(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            true
        }
    }
}
