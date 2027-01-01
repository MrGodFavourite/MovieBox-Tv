package com.moviebox.tv.core.network

import android.util.Log
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Single shared networking module for the entire app.
 * - Defaults to Android system DNS (respecting Private DNS and VPNs).
 * - Optional Cloudflare/Google DoH toggleable at runtime in Settings.
 * - Includes SSRF public-IP validation and HTTPS->HTTP downgrade protection.
 */
object NetworkModule {
    private const val TAG = "NetworkModule"

    @Volatile
    var dohEnabled: Boolean = false

    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = true
    }

    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val cloudflareDoh: Dns by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("1.0.0.1")
            )
            .build()
    }

    private val googleDoh: Dns by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://dns.google/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("8.8.8.8"),
                InetAddress.getByName("8.8.4.4")
            )
            .build()
    }

    val dynamicDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return if (!dohEnabled) {
                Dns.SYSTEM.lookup(hostname)
            } else {
                try {
                    cloudflareDoh.lookup(hostname)
                } catch (_: Exception) {
                    try {
                        googleDoh.lookup(hostname)
                    } catch (_: Exception) {
                        Dns.SYSTEM.lookup(hostname)
                    }
                }
            }
        }
    }

    /** Blocks silent HTTPS -> HTTP protocol downgrades on redirects. */
    val redirectDowngradeBlocker = Interceptor { chain ->
        val req = chain.request()
        val resp = chain.proceed(req)
        if (resp.isRedirect && req.isHttps) {
            val location = resp.header("Location").orEmpty()
            if (location.startsWith("http://", ignoreCase = true)) {
                resp.close()
                throw IOException("Blocked insecure HTTPS->HTTP redirect to $location")
            }
        }
        resp
    }

    /** Single shared OkHttpClient reused across all providers, Live TV, Media3, and updater. */
    val sharedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(dynamicDns)
            .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addNetworkInterceptor(redirectDowngradeBlocker)
            .build()
    }

    /** Variant with redirects disabled (required by MovieBox host racing & SSRF checks). */
    val noRedirectClient: OkHttpClient by lazy {
        sharedClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /** Returns true if [addr] is a routable public IP (rejects loopback, LAN, link-local, multicast). */
    fun isPublicAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) return false

        val bytes = addr.address
        if (addr is Inet4Address && bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10 (CGNAT), 127.0.0.0/8, 169.254.0.0/16,
            // 172.16.0.0/12, 192.168.0.0/16, 224.0.0.0/4+
            if (b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 224) return false
            if (b0 == 100 && (b1 in 64..127)) return false
            if (b0 == 169 && b1 == 254) return false
            if (b0 == 172 && (b1 in 16..31)) return false
            if (b0 == 192 && b1 == 168) return false
        } else if (addr is Inet6Address && bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            // fc00::/7 Unique Local Address
            if ((b0 and 0xFE) == 0xFC) return false
        }
        return true
    }

    /** Validates that a URL resolves only to public IP addresses (SSRF guard). */
    fun isPublicUrl(url: String): Boolean {
        val parsed = runCatching { url.toHttpUrl() }.getOrNull() ?: return false
        if (parsed.scheme != "http" && parsed.scheme != "https") return false
        val host = parsed.host.lowercase()
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal")) {
            return false
        }
        return try {
            val addrs = dynamicDns.lookup(host)
            addrs.isNotEmpty() && addrs.all { isPublicAddress(it) }
        } catch (e: UnknownHostException) {
            Log.d(TAG, "DNS lookup failed for $host: ${e.message}")
            false
        }
    }

    /** Safely reads response body string and closes response. */
    fun Response.bodyStringOrEmpty(): String = use { it.body?.string().orEmpty() }
}
