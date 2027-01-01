package com.moviebox.tv.backend

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Single shared OkHttpClient for the entire app (providers, Live TV, Media3, updater).
 * Uses DoH (Cloudflare 1.1.1.1 -> Google 8.8.8.8 -> Quad9 9.9.9.9 -> System DNS) by default
 * to bypass ISP DNS blocking/poisoning while allowing local/BDIX hosts.
 */
object NetworkModule {
    @Volatile
    var dohEnabled: Boolean = true

    private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private val cloudflareDoh: Dns by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://1.1.1.1/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("1.0.0.1")
            )
            .build()
    }

    private val googleDoh: Dns by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://8.8.8.8/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("8.8.8.8"),
                InetAddress.getByName("8.8.4.4")
            )
            .build()
    }

    private val quad9Doh: Dns by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://9.9.9.9/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("9.9.9.9"),
                InetAddress.getByName("149.112.112.112")
            )
            .build()
    }

    private fun isLocalOrIpHost(hostname: String): Boolean {
        val h = hostname.trim().lowercase()
        if (h.isEmpty()) return true
        if (h == "localhost" || h.endsWith(".local") || h.endsWith(".internal") || h.endsWith(".lan")) return true
        if (IPV4_LITERAL.matches(h) || h.contains(':')) return true
        return false
    }

    private fun lookupPublicVia(resolver: Dns, hostname: String): List<InetAddress>? {
        return try {
            val addrs = resolver.lookup(hostname)
            val publicAddrs = addrs.filter { isPublicAddress(it) }
            publicAddrs.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    val dynamicDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (isLocalOrIpHost(hostname)) {
                return Dns.SYSTEM.lookup(hostname)
            }
            if (dohEnabled) {
                lookupPublicVia(cloudflareDoh, hostname)?.let { return it }
                lookupPublicVia(googleDoh, hostname)?.let { return it }
                lookupPublicVia(quad9Doh, hostname)?.let { return it }
                return Dns.SYSTEM.lookup(hostname)
            }
            val sysAddrs = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull()
            if (sysAddrs != null && sysAddrs.any { isPublicAddress(it) }) {
                return sysAddrs.filter { isPublicAddress(it) }
            }
            // If system DNS failed or returned ISP-poisoned non-public IPs, fall back to DoH.
            lookupPublicVia(cloudflareDoh, hostname)?.let { return it }
            lookupPublicVia(googleDoh, hostname)?.let { return it }
            lookupPublicVia(quad9Doh, hostname)?.let { return it }
            return sysAddrs ?: throw UnknownHostException("Unable to resolve $hostname")
        }
    }

    private val redirectDowngradeBlocker = Interceptor { chain ->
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

    val sharedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(dynamicDns)
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .addNetworkInterceptor(redirectDowngradeBlocker)
            .build()
    }

    val noRedirectClient: OkHttpClient by lazy {
        sharedClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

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
            if (b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 224) return false
            if (b0 == 100 && (b1 in 64..127)) return false
            if (b0 == 169 && b1 == 254) return false
            if (b0 == 172 && (b1 in 16..31)) return false
            if (b0 == 192 && b1 == 168) return false
        } else if (addr is Inet6Address && bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return false
        }
        return true
    }

    fun isPublicUrl(url: String): Boolean {
        val parsed = runCatching { url.toHttpUrl() }.getOrNull() ?: return false
        if (parsed.scheme != "http" && parsed.scheme != "https") return false
        val host = parsed.host.lowercase()
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal")) return false
        return try {
            val addrs = dynamicDns.lookup(host)
            addrs.isNotEmpty() && addrs.all { isPublicAddress(it) }
        } catch (_: UnknownHostException) {
            false
        }
    }
}
