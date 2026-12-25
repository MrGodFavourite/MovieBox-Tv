package com.moviebox.tv.livetv

import android.util.Base64
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * DNS-over-HTTPS resolver (Cloudflare 1.1.1.1) with automatic fallback to system DNS,
 * plus a shared base OkHttpClient so Coil, Live TV, and UpdateManager share one pool.
 */
object AppDohDns : Dns {
    val sharedHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .build()
    }

    private val bootstrapClient: OkHttpClient by lazy {
        sharedHttpClient.newBuilder()
            .dns(Dns.SYSTEM)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    private val cloudflareDoh: Dns? by lazy {
        try {
            DnsOverHttps.Builder()
                .client(bootstrapClient)
                .url("https://1.1.1.1/dns-query".toHttpUrl())
                .bootstrapDnsHosts(
                    InetAddress.getByName("1.1.1.1"),
                    InetAddress.getByName("1.0.0.1")
                )
                .build()
        } catch (_: Exception) {
            null
        }
    }

    private val googleDoh: Dns? by lazy {
        try {
            DnsOverHttps.Builder()
                .client(bootstrapClient)
                .url("https://dns.google/dns-query".toHttpUrl())
                .bootstrapDnsHosts(
                    InetAddress.getByName("8.8.8.8"),
                    InetAddress.getByName("8.8.4.4")
                )
                .build()
        } catch (_: Exception) {
            null
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        for (doh in listOfNotNull(cloudflareDoh, googleDoh)) {
            try {
                val res = doh.lookup(hostname)
                if (res.isNotEmpty()) return res
            } catch (_: Exception) {
                // Try next DoH provider or fall back to system DNS below
            }
        }
        return try {
            Dns.SYSTEM.lookup(hostname)
        } catch (e: UnknownHostException) {
            throw e
        }
    }
}

/**
 * Builds standard W3C ClearKey JSON license payloads for Media3 LocalMediaDrmCallback.
 * Accepts hex-encoded (32-char / UUID) or base64url-encoded keyId -> key mappings.
 */
object ClearKeyHelper {
    private val hexRegex = Regex("^[0-9a-fA-F]+$")

    private fun toBase64Url(raw: String): String {
        val cleaned = raw.trim().replace("-", "")
        return if (cleaned.isNotEmpty() && cleaned.length % 2 == 0 && hexRegex.matches(cleaned)) {
            val bytes = ByteArray(cleaned.length / 2)
            var i = 0
            while (i < cleaned.length) {
                bytes[i / 2] = cleaned.substring(i, i + 2).toInt(16).toByte()
                i += 2
            }
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        } else {
            raw.trim()
                .replace('+', '-')
                .replace('/', '_')
                .trimEnd('=')
        }
    }

    fun createClearKeyJson(keysMap: Map<String, String>): ByteArray {
        val keysArray = JSONArray()
        for ((kid, key) in keysMap) {
            if (kid.isBlank() || key.isBlank()) continue
            val entry = JSONObject().apply {
                put("kty", "oct")
                put("k", toBase64Url(key))
                put("kid", toBase64Url(kid))
            }
            keysArray.put(entry)
        }
        val root = JSONObject().apply {
            put("keys", keysArray)
            put("type", "temporary")
        }
        return root.toString().toByteArray(Charsets.UTF_8)
    }
}
