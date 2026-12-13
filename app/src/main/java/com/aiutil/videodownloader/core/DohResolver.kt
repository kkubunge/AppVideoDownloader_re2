package com.aiutil.videodownloader.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.IDN
import java.net.InetAddress
import java.net.Proxy
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * ISP DNS 변조/차단을 우회하기 위한 경량 DNS-over-HTTPS(DoH) 해석기.
 *
 * `1.1.1.1`(Cloudflare) 및 `8.8.8.8`(Google)의 IP 직결 엔드포인트를 사용하므로
 * 시스템 DNS가 차단·오염된 네트워크에서도 도메인 해석이 동작한다.
 * 두 DoH 서버에 모두 연결할 수 없는 특수 네트워크(사설망·캡티브 포털)에서는 시스템 DNS로 폴백한다.
 */
object DohResolver {

    private const val RECORD_TYPE_A = 1
    private const val RECORD_TYPE_AAAA = 28
    private const val MIN_TTL_SEC = 30L
    private const val MAX_TTL_SEC = 600L
    private const val MAX_CACHE_SIZE = 512

    private val ENDPOINTS = listOf(
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/resolve",
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** 자기 자신을 프록시로 타지 않도록 `NO_PROXY`와 시스템 DNS를 고정한 전용 클라이언트. */
    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(Dns.SYSTEM)
            .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .callTimeout(3500, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long,
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    @Serializable
    private data class DohResponse(
        val Status: Int = -1,
        val Answer: List<DohAnswer> = emptyList(),
    )

    @Serializable
    private data class DohAnswer(
        val type: Int = 0,
        val TTL: Long = 60L,
        val data: String = "",
    )

    /** 호스트명을 DoH(실패 시 시스템 DNS)로 해석한다. */
    @Throws(UnknownHostException::class)
    fun resolve(hostname: String): List<InetAddress> {
        val trimmed = hostname.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isBlank()) throw UnknownHostException("빈 호스트명")

        // 숫자 IP 리터럴이면 DNS 조회 없이 즉시 반환한다.
        if (isNumericIp(trimmed)) {
            return listOf(InetAddress.getByName(trimmed))
        }

        val asciiHost = runCatching { IDN.toASCII(trimmed).lowercase() }
            .getOrDefault(trimmed.lowercase())

        if (isLocalHost(asciiHost)) {
            return InetAddress.getAllByName(asciiHost).toList()
        }

        val now = System.currentTimeMillis()
        cache[asciiHost]?.let { entry ->
            if (entry.expiresAtMs > now && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
        }

        // IPv4(A)를 우선 조회하고, IPv4가 없을 때만 IPv6(AAAA)를 조회한다.
        val resolved = queryDoH(asciiHost, "A", RECORD_TYPE_A)
            ?: queryDoH(asciiHost, "AAAA", RECORD_TYPE_AAAA)

        if (resolved != null && resolved.first.isNotEmpty()) {
            putCache(asciiHost, resolved.first, resolved.second)
            return resolved.first
        }

        // DoH 접근이 막힌 네트워크(사설 Wi-Fi 등)에서는 시스템 DNS로 폴백한다.
        val fallback = InetAddress.getAllByName(asciiHost).toList()
        if (fallback.isNotEmpty()) {
            putCache(asciiHost, fallback, MIN_TTL_SEC)
            return fallback
        }
        throw UnknownHostException("호스트를 해석할 수 없습니다: $hostname")
    }

    fun clearCache() {
        cache.clear()
    }

    private fun queryDoH(host: String, typeName: String, expectedType: Int): Pair<List<InetAddress>, Long>? {
        val encoded = URLEncoder.encode(host, "UTF-8")
        for (base in ENDPOINTS) {
            val url = "$base?name=$encoded&type=$typeName"
            val result = runCatching {
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .get()
                    .build()
                dohClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return@use null
                    parseDohJson(body, expectedType)
                }
            }.getOrNull()
            if (result != null && result.first.isNotEmpty()) {
                return result
            }
        }
        return null
    }

    internal fun parseDohJson(rawJson: String, expectedType: Int): Pair<List<InetAddress>, Long>? {
        val parsed = runCatching { json.decodeFromString(DohResponse.serializer(), rawJson) }
            .getOrNull() ?: return null
        if (parsed.Status != 0) return null

        val matching = parsed.Answer.filter { it.type == expectedType && it.data.isNotBlank() }
        if (matching.isEmpty()) return null

        val addrs = matching.mapNotNull { ans ->
            val ip = ans.data.trim()
            if (isNumericIp(ip)) runCatching { InetAddress.getByName(ip) }.getOrNull() else null
        }.distinct()
        if (addrs.isEmpty()) return null

        val ttl = matching.minOf { it.TTL }.coerceIn(MIN_TTL_SEC, MAX_TTL_SEC)
        return addrs to ttl
    }

    private fun putCache(host: String, addresses: List<InetAddress>, ttlSec: Long) {
        if (cache.size >= MAX_CACHE_SIZE) {
            val now = System.currentTimeMillis()
            cache.entries.removeIf { it.value.expiresAtMs <= now }
            if (cache.size >= MAX_CACHE_SIZE) cache.clear()
        }
        cache[host] = CacheEntry(
            addresses = addresses,
            expiresAtMs = System.currentTimeMillis() + ttlSec * 1_000L,
        )
    }

    internal fun isNumericIp(host: String): Boolean {
        if (host.contains(':')) {
            // IPv6 리터럴
            return host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        }
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && (p.toIntOrNull() in 0..255)
        }
    }

    private fun isLocalHost(host: String): Boolean =
        host == "localhost" ||
            host.endsWith(".local") ||
            host.endsWith(".lan") ||
            host.endsWith(".internal") ||
            !host.contains('.')
}
