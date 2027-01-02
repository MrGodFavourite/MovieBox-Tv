package com.moviebox.tv.backend.providers

import com.moviebox.tv.backend.NetworkModule
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * MovieBox API client with real visitor-login auth, host pools, 60s cooldowns,
 * x-user token absorption, JSON body 401/403 handling, 403 region fallback (US -> SG -> GB),
 * LinkProfile rotation, and BD throttle retry.
 */
class MovieBoxClient {
    companion object {
        val CLASSIC_HOST_POOL = listOf(
            "https://api6.aoneroom.com",
            "https://api5.aoneroom.com",
            "https://api4.aoneroom.com",
            "https://api4sg.aoneroom.com",
            "https://api3.aoneroom.com",
            "https://api6sg.aoneroom.com",
            "https://api.inmoviebox.com"
        )

        val TV_HOST_POOL = listOf(
            "https://tv.aoneroom.com",
            "https://api6.aoneroom.com",
            "https://api4sg.aoneroom.com",
            "https://api.inmoviebox.com"
        )

        private val FALLBACK_REGIONS = listOf("US", "SG", "GB")
        private val RETRY_STATUSES = setOf(406, 407, 429, 500, 502, 503, 504)
        private const val HOST_COOLDOWN_MS = 60_000L
        private const val LINK_PROFILE_COOLDOWN_MS = 10 * 60_000L
    }

    private val httpClient = NetworkModule.noRedirectClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    var extendedCompat: Boolean = false

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var clientInfo: String = MovieBoxCrypto.defaultClientInfoJson()
    @Volatile
    private var mobileToken: String? = null
    @Volatile
    private var tvToken: String? = null

    private val sessionLock = Any()
    private val hostOctet = MovieBoxCrypto.randomHostOctet()
    private val bdRetryIp = "${MovieBoxCrypto.THROTTLE_RETRY_BD_PREFIX}.$hostOctet"
    private val activeHostIdx = AtomicInteger(0)
    private val hostCooldowns = ConcurrentHashMap<String, Long>()
    private val linkProfileCooldowns = ConcurrentHashMap<MovieBoxCrypto.LinkProfile, Long>()

    private fun healthyHosts(pool: List<String>): List<String> {
        val now = System.currentTimeMillis()
        val start = activeHostIdx.get() % pool.size
        val rotated = (0 until pool.size).map { pool[(start + it) % pool.size] }
        val healthy = rotated.filter { (hostCooldowns[it] ?: 0L) <= now }
        return healthy.ifEmpty { rotated }
    }

    private fun markHostFailed(host: String) {
        hostCooldowns[host] = System.currentTimeMillis() + HOST_COOLDOWN_MS
    }

    private fun absorbXUser(xUserHeader: String?, useTvPool: Boolean) {
        if (xUserHeader.isNullOrBlank()) return
        val json = runCatching { JSONObject(xUserHeader.trim()) }.getOrNull() ?: return
        val tok = json.optString("token", "").trim()
        if (tok.isEmpty()) return
        if (useTvPool) {
            if (tvToken != tok) tvToken = tok
        } else {
            if (mobileToken != tok) mobileToken = tok
        }
    }

    private fun extractApiCode(json: JSONObject?): Int {
        if (json == null || !json.has("code")) return 0
        val raw = json.opt("code") ?: return 0
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull() ?: 0
            else -> 0
        }
    }

    private fun ensureToken(useTvPool: Boolean): String? {
        val existing = if (useTvPool) tvToken else mobileToken
        if (!existing.isNullOrBlank()) return existing
        return synchronized(sessionLock) {
            val recheck = if (useTvPool) tvToken else mobileToken
            if (!recheck.isNullOrBlank()) return recheck
            val path = if (useTvPool) {
                "/wefeed-tv-bff/user/visitor-login"
            } else {
                "/wefeed-mobile-bff/user-api/visitor-login"
            }
            val resp = requestRaw("POST", path, "{}", useTvPool, authToken = null)
            val data = unwrapData(resp)
            val tok = data?.optString("token", "")?.trim()?.takeIf { it.isNotEmpty() }
                ?: (if (useTvPool) tvToken else mobileToken)
            if (tok != null) {
                if (useTvPool) tvToken = tok else mobileToken = tok
            }
            tok
        }
    }

    fun get(pathAndQuery: String, useTvPool: Boolean = false): JSONObject? {
        val token = ensureToken(useTvPool)
        return requestRaw("GET", pathAndQuery, null, useTvPool, token)
    }

    fun post(pathAndQuery: String, body: JSONObject, useTvPool: Boolean = false): JSONObject? {
        val token = ensureToken(useTvPool)
        return requestRaw("POST", pathAndQuery, body.toString(), useTvPool, token)
    }

    fun unwrapData(root: JSONObject?): JSONObject? {
        if (root == null) return null
        return root.optJSONObject("data") ?: root
    }

    private fun requestRaw(
        method: String,
        pathAndQuery: String,
        body: String?,
        useTvPool: Boolean,
        authToken: String?
    ): JSONObject? {
        val pool = when {
            useTvPool -> TV_HOST_POOL
            extendedCompat -> CLASSIC_HOST_POOL + "https://apig.inmoviebox.com"
            else -> CLASSIC_HOST_POOL
        }
        val isPlayInfo = pathAndQuery.contains("/play-info")
        val isLegacyList = pathAndQuery.contains("/resource?")
        val isResPos = pathAndQuery.contains("/resource-position")

        val baseOptions = MovieBoxCrypto.SignedHeaderOptions(
            forwardedFor = MovieBoxCrypto.spoofedIpForRegion(MovieBoxCrypto.DEFAULT_REGION, hostOctet),
            carrierOverride = if (isResPos) MovieBoxCrypto.DIRECT_FILE_CARRIER else null,
            versionCodeOverride = if (isLegacyList) MovieBoxCrypto.LEGACY_LIST_VERSION_CODE else null,
            region = MovieBoxCrypto.DEFAULT_REGION,
            extendedHeaders = extendedCompat
        )

        var rotatedOnce = false
        val hosts = healthyHosts(pool)
        var bestPayload: JSONObject? = null

        for (host in hosts) {
            val url = "$host$pathAndQuery"
            val result = executeOnce(method, url, body, baseOptions, authToken, useTvPool)
            if (result == null) {
                markHostFailed(host)
                continue
            }
            val (code, json) = result
            val apiCode = extractApiCode(json)

            if ((code == 401 || apiCode == 401) && authToken != null) {
                if (useTvPool) tvToken = null else mobileToken = null
                val fresh = ensureToken(useTvPool)
                val retry = executeOnce(method, url, body, baseOptions, fresh, useTvPool)
                if (retry != null && retry.first in 200..299 && retry.second != null &&
                    extractApiCode(retry.second) != 401 && extractApiCode(retry.second) != 403
                ) {
                    activeHostIdx.set(pool.indexOf(host).coerceAtLeast(0))
                    return retry.second
                }
                lastError = "HTTP $code / API $apiCode on $host"
            }

            if (code == 403 || apiCode == 403) {
                for (region in FALLBACK_REGIONS) {
                    val regOpt = baseOptions.copy(
                        forwardedFor = MovieBoxCrypto.spoofedIpForRegion(region, hostOctet),
                        region = region,
                        sendRegionHeader = true
                    )
                    val regRes = executeOnce(method, url, body, regOpt, authToken, useTvPool)
                    if (regRes != null && regRes.first in 200..299 && regRes.second != null &&
                        extractApiCode(regRes.second) != 403 && extractApiCode(regRes.second) != 401
                    ) {
                        activeHostIdx.set(pool.indexOf(host).coerceAtLeast(0))
                        return regRes.second
                    }
                }
                lastError = "HTTP $code / API $apiCode (region blocked) on $host"
                markHostFailed(host)
                continue
            }

            if (code in RETRY_STATUSES || code !in 200..299 || json == null) {
                lastError = "HTTP $code on $host"
                markHostFailed(host)
                continue
            }

            val data = unwrapData(json) ?: json

            if (isPlayInfo && hasDeprecationTrap(data) && !rotatedOnce) {
                rotatedOnce = true
                clientInfo = MovieBoxCrypto.replaceClientInfoDeviceId(clientInfo, MovieBoxCrypto.randomDeviceId())
                val retry = executeOnce(method, url, body, baseOptions, authToken, useTvPool)
                if (retry != null && retry.first in 200..299 && retry.second != null) {
                    activeHostIdx.set(pool.indexOf(host).coerceAtLeast(0))
                    return retry.second
                }
            }

            if (isPlayInfo && hasWithheldLinks(data)) {
                val now = System.currentTimeMillis()
                for (profile in MovieBoxCrypto.LinkProfile.values()) {
                    if ((linkProfileCooldowns[profile] ?: 0L) > now) continue
                    val pOpt = baseOptions.copy(
                        forwardedFor = if (profile == MovieBoxCrypto.LinkProfile.ADDRESS_WITHHELD) {
                            MovieBoxCrypto.WITHHELD_FORWARDED_FOR
                        } else {
                            baseOptions.forwardedFor
                        },
                        viewerAddress = profile.viewerAddress(hostOctet),
                        withholdCarrier = true
                    )
                    val pRes = executeOnce(method, url, body, pOpt, authToken, useTvPool)
                    val pJson = pRes?.second
                    if (pRes != null && pRes.first in 200..299 && pJson != null && !hasWithheldLinks(unwrapData(pJson) ?: pJson)) {
                        activeHostIdx.set(pool.indexOf(host).coerceAtLeast(0))
                        return pJson
                    } else {
                        linkProfileCooldowns[profile] = now + LINK_PROFILE_COOLDOWN_MS
                    }
                }
            }

            if (isPlayInfo && data.optInt("cdnThrottleLevel", 0) > 0) {
                val bdOpt = baseOptions.copy(forwardedFor = bdRetryIp, region = "BD", sendRegionHeader = true)
                val bdRes = executeOnce(method, url, body, bdOpt, authToken, useTvPool)
                if (bdRes != null && bdRes.first in 200..299 && bdRes.second != null) {
                    activeHostIdx.set(pool.indexOf(host).coerceAtLeast(0))
                    return bdRes.second
                }
            }

            bestPayload = json
            activeHostIdx.set(pool.indexOf(host).coerceAtLeast(0))
            return bestPayload
        }

        return bestPayload
    }

    private fun executeOnce(
        method: String,
        url: String,
        body: String?,
        options: MovieBoxCrypto.SignedHeaderOptions,
        authToken: String?,
        useTvPool: Boolean
    ): Pair<Int, JSONObject?>? {
        return try {
            val headers = MovieBoxCrypto.buildSignedHeaders(
                method = method,
                url = url,
                body = body,
                authToken = authToken,
                clientInfo = clientInfo,
                options = options
            )
            val reqBuilder = Request.Builder().url(url)
            for ((k, v) in headers) reqBuilder.header(k, v)
            if (method.equals("POST", ignoreCase = true)) {
                // ByteArray.toRequestBody preserves exact "application/json" without OkHttp appending "; charset=utf-8"
                // which would otherwise break x-tr-signature verification.
                val mediaType = "application/json".toMediaType()
                reqBuilder.post((body ?: "{}").toByteArray(Charsets.UTF_8).toRequestBody(mediaType))
            } else {
                reqBuilder.get()
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                absorbXUser(resp.header("x-user"), useTvPool)
                val text = resp.body?.string().orEmpty().trim()
                val json = if (text.startsWith("{")) runCatching { JSONObject(text) }.getOrNull() else null
                resp.code to json
            }
        } catch (e: Exception) {
            lastError = "${e.javaClass.simpleName}: ${e.message ?: "network error"}"
            null
        }
    }

    fun hasDeprecationTrap(data: JSONObject): Boolean {
        val raw = data.toString().lowercase()
        return raw.contains("please upgrade") || raw.contains("new version")
    }

    fun hasWithheldLinks(data: JSONObject): Boolean {
        if (data.has("hasResource") && !data.optBoolean("hasResource", true)) return true
        val streams = data.optJSONArray("streams") ?: return true
        if (streams.length() == 0) return true
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            if (s.optString("url", "").startsWith("http") || s.optString("signCookie", "").isNotBlank()) {
                return false
            }
        }
        return true
    }

    fun runSelfTest(): Pair<Boolean, String> {
        lastError = null
        val sb = StringBuilder()
        val token = ensureToken(false)
        sb.appendLine("Visitor Login: ${if (!token.isNullOrBlank()) "PASS" else "FAIL"}")
        val home = get("/wefeed-mobile-bff/tab-operating?page=1&tabId=2&version=")
        val homeOk = unwrapData(home)?.optJSONArray("items")?.length()?.let { it > 0 } == true
        sb.appendLine("Homepage API: ${if (homeOk) "PASS" else "FAIL"}")
        val search = post("/wefeed-mobile-bff/subject-api/search/v2", JSONObject().apply {
            put("keyword", "Inception")
            put("page", 1)
            put("perPage", 5)
            put("subjectType", 0)
        })
        val searchOk = unwrapData(search) != null
        sb.appendLine("Search API: ${if (searchOk) "PASS" else "FAIL"}")
        val passed = !token.isNullOrBlank() && homeOk && searchOk
        if (!passed && !lastError.isNullOrBlank()) {
            sb.appendLine("Last Error: $lastError")
        }
        return passed to sb.toString().trim()
    }
}
