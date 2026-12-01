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

    private val cache = ConcurrentHashMap<String, CachedEntry>()

    // Direct-IP URLs require zero DNS resolution to reach Cloudflare / Google DoH endpoints
    private val dohHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1400, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .writeTimeout(1500, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname.isBlank()) throw UnknownHostException("Blank hostname")

        // If already a literal IP or valid via system DNS, return immediately (0ms extra overhead)
        val systemError: UnknownHostException = try {
            val resolved = Dns.SYSTEM.lookup(hostname)
            if (resolved.isNotEmpty()) {
                cache[hostname] = CachedEntry(resolved, System.currentTimeMillis())
                return resolved
            }
            UnknownHostException("System DNS returned empty list for $hostname")
        } catch (uhe: UnknownHostException) {
            uhe
        }

        // System DNS failed (e.g. cellular EAI_NODATA / Private DNS stall): try DoH endpoints
        val dohResolved = resolveViaDoh(hostname)
        if (dohResolved.isNotEmpty()) {
            cache[hostname] = CachedEntry(dohResolved, System.currentTimeMillis())
            Log.i(TAG, "Recovered DNS for $hostname via DoH (${dohResolved.size} addr)")
            return dohResolved
        }

        // Last-resort fallback: reuse recent known-good IP from this session
        val cached = cache[hostname]
        if (cached != null && cached.addresses.isNotEmpty() &&
            (System.currentTimeMillis() - cached.cachedAtMs) <= CACHE_TTL_MS
        ) {
            Log.w(TAG, "Using cached IP fallback for $hostname after system + DoH failure")
            return cached.addresses
        }

        throw systemError
    }

    private fun resolveViaDoh(hostname: String): List<InetAddress> {
        val encoded = URLEncoder.encode(hostname, "UTF-8")
        val endpoints = listOf(
            "https://1.1.1.1/dns-query?name=$encoded&type=A",
            "https://8.8.8.8/resolve?name=$encoded&type=A"
        )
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
                    if (ips.isNotEmpty()) {
                        return ips.mapNotNull { ip ->
                            try {
                                InetAddress.getByName(ip)
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Try next DoH endpoint
            }
        }
        return emptyList()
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
