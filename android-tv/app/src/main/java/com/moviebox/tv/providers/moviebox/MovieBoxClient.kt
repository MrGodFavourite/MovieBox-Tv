package com.moviebox.tv.providers.moviebox

import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.core.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure Kotlin Coroutines MovieBox API client with full resilience ladder:
 * 1. CLASSIC_HOST_POOL (7 hosts) + TV_HOST_POOL (4 hosts) with 60s failure cooldowns
 * 2. 3s connect timeout, 12s per-host timeout, 15s deadline, redirects disabled
 * 3. Deprecation/upgrade notice -> rotate device_id once and retry
 * 4. Withheld links -> iterate LinkProfile (AddressWithheld, ViewerNl, ViewerDe, ViewerEs) with 10m cooldowns
 * 5. cdnThrottleLevel > 0 -> retry with BD IP prefix
 * 6. Region-block HTTP 403 -> escalate US -> SG -> GB
 * 7. Unpaced CDN racing -> launch healthy hosts in parallel (5s budget), take first unpaced winner, cancel losers
 */
class MovieBoxClient {
    companion object {
        private const val TAG = "MovieBoxClient"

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
        private const val UNPACED_RACE_BUDGET_MS = 5_000L
    }

    private val httpClient = NetworkModule.noRedirectClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var clientInfo: String = MovieBoxCrypto.defaultClientInfoJson()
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

    suspend fun getJson(
        pathAndQuery: String,
        useTvPool: Boolean = false
    ): JSONObject? = requestWithLadder("GET", pathAndQuery, null, useTvPool)

    suspend fun postJson(
        pathAndQuery: String,
        body: JSONObject,
        useTvPool: Boolean = false
    ): JSONObject? = requestWithLadder("POST", pathAndQuery, body.toString(), useTvPool)

    private suspend fun requestWithLadder(
        method: String,
        pathAndQuery: String,
        body: String?,
        useTvPool: Boolean
    ): JSONObject? = withContext(Dispatchers.IO) {
        val pool = if (useTvPool) TV_HOST_POOL else CLASSIC_HOST_POOL
        val isPlayInfo = pathAndQuery.contains("/play-info")
        val isLegacyList = pathAndQuery.contains("/resource/v") || pathAndQuery.contains("/resource?")
        val isResPos = pathAndQuery.contains("/resource-position")

        var baseOptions = MovieBoxCrypto.SignedHeaderOptions(
            forwardedFor = MovieBoxCrypto.spoofedIpForRegion(MovieBoxCrypto.DEFAULT_REGION, hostOctet),
            carrierOverride = if (isResPos) MovieBoxCrypto.DIRECT_FILE_CARRIER else null,
            versionCodeOverride = if (isLegacyList) MovieBoxCrypto.LEGACY_LIST_VERSION_CODE else null,
            region = MovieBoxCrypto.DEFAULT_REGION
        )

        var rotatedOnce = false
        val hosts = healthyHosts(pool)
        var bestPayload: JSONObject? = null

        for ((idx, host) in hosts.withIndex()) {
            val url = "$host$pathAndQuery"
            val result = executeOnce(method, url, body, baseOptions)

            if (result == null) {
                markHostFailed(host)
                continue
            }
            val (code, json) = result

            // Step 6: Region-block HTTP 403 -> escalate US -> SG -> GB
            if (code == 403) {
                for (region in FALLBACK_REGIONS) {
                    val regOpt = baseOptions.copy(
                        forwardedFor = MovieBoxCrypto.spoofedIpForRegion(region, hostOctet),
                        region = region,
                        sendRegionHeader = true
                    )
                    val regRes = executeOnce(method, url, body, regOpt)
                    if (regRes != null && regRes.first in 200..299 && regRes.second != null) {
                        activeHostIdx.set(pool.indexOf(host).coerceAtLeast(0))
                        return@withContext regRes.second
                    }
                }
                markHostFailed(host)
                continue
            }

            if (code in RETRY_STATUSES || code !in 200..299 || json == null) {
                markHostFailed(host)
                continue
            }

            // Step 3: Deprecation/upgrade notice -> rotate device_id once and retry
            if (!rotatedOnce && carriesUpgradeNotice(json)) {
                rotatedOnce = true
                clientInfo = MovieBoxCrypto.replaceClientInfoDeviceId(clientInfo, MovieBoxCrypto.randomDeviceId())
                val retryRes = executeOnce(method, url, body, baseOptions)
                if (retryRes != null && retryRes.first in 200..299 && retryRes.second != null) {
                    bestPayload = retryRes.second
                }
            } else {
                bestPayload = json
            }

            if (bestPayload != null) {
                activeHostIdx.set(pool.indexOf(host).coerceAtLeast(0))

                // Step 4 & 5: Play-info specific escalations (withheld links / CDN throttle / unpaced race)
                if (isPlayInfo) {
                    if (areLinksWithheld(bestPayload)) {
                        val escalated = tryLinkProfiles(method, url, body, baseOptions)
                        if (escalated != null) bestPayload = escalated
                    }
                    if (isCdnThrottled(bestPayload)) {
                        val bdOpt = baseOptions.copy(
                            forwardedFor = bdRetryIp,
                            withholdCarrier = true
                        )
                        val bdRes = executeOnce(method, url, body, bdOpt)
                        val bdJson = bdRes?.second
                        if (bdRes != null && bdRes.first in 200..299 && bdJson != null && !isCdnThrottled(bdJson)) {
                            bestPayload = bdJson
                        }
                    }
                    val currentPayload = bestPayload
                    if (currentPayload != null && shouldRaceUnpaced(currentPayload) && idx == 0) {
                        val raced = raceUnpacedHosts(method, pathAndQuery, body, pool, host, baseOptions)
                        if (raced != null) bestPayload = raced
                    }
                }
                return@withContext bestPayload
            }
        }
        bestPayload
    }

    private suspend fun tryLinkProfiles(
        method: String,
        url: String,
        body: String?,
        baseOptions: MovieBoxCrypto.SignedHeaderOptions
    ): JSONObject? {
        val now = System.currentTimeMillis()
        for (profile in MovieBoxCrypto.LinkProfile.entries) {
            if ((linkProfileCooldowns[profile] ?: 0L) > now) continue
            val opt = baseOptions.copy(
                forwardedFor = MovieBoxCrypto.WITHHELD_FORWARDED_FOR,
                viewerAddress = profile.viewerAddress(hostOctet),
                withholdCarrier = true
            )
            val res = executeOnce(method, url, body, opt)
            val resJson = res?.second
            if (res != null && res.first in 200..299 && resJson != null && !areLinksWithheld(resJson)) {
                return resJson
            } else {
                linkProfileCooldowns[profile] = now + LINK_PROFILE_COOLDOWN_MS
            }
        }
        return null
    }

    private suspend fun raceUnpacedHosts(
        method: String,
        pathAndQuery: String,
        body: String?,
        pool: List<String>,
        excludeHost: String,
        options: MovieBoxCrypto.SignedHeaderOptions
    ): JSONObject? = withTimeoutOrNull(UNPACED_RACE_BUDGET_MS) {
        val candidates = healthyHosts(pool).filter { it != excludeHost }.take(3)
        if (candidates.isEmpty()) return@withTimeoutOrNull null
        coroutineScope {
            val jobs = candidates.map { host ->
                async(Dispatchers.IO) {
                    val res = executeOnce(method, "$host$pathAndQuery", body, options)
                    val payload = res?.second
                    if (res != null && res.first in 200..299 && payload != null && isUnpacedPlayInfo(payload)) {
                        payload
                    } else null
                }
            }
            var winner: JSONObject? = null
            val remaining = jobs.toMutableList()
            while (remaining.isNotEmpty() && winner == null) {
                val (completedJob, value) = select<Pair<kotlinx.coroutines.Deferred<JSONObject?>, JSONObject?>> {
                    for (j in remaining) {
                        j.onAwait { j to it }
                    }
                }
                remaining.remove(completedJob)
                if (value != null) {
                    winner = value
                    for (loser in remaining) loser.cancel()
                }
            }
            winner
        }
    }

    private fun executeOnce(
        method: String,
        url: String,
        body: String?,
        options: MovieBoxCrypto.SignedHeaderOptions
    ): Pair<Int, JSONObject?>? {
        return try {
            val headers = MovieBoxCrypto.buildSignedHeaders(
                method = method,
                url = url,
                body = body,
                clientInfo = clientInfo,
                options = options
            )
            val reqBuilder = Request.Builder().url(url)
            for ((k, v) in headers) reqBuilder.header(k, v)
            if (method.equals("POST", ignoreCase = true)) {
                reqBuilder.post((body ?: "{}").toRequestBody("application/json; charset=utf-8".toMediaType()))
            } else {
                reqBuilder.get()
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val json = if (text.startsWith("{")) runCatching { JSONObject(text) }.getOrNull() else null
                resp.code to json
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Request failed $url: ${e.message}")
            null
        }
    }

    private fun carriesUpgradeNotice(json: JSONObject): Boolean {
        val raw = json.toString()
        return raw.contains("aa348f2541d13ffe", ignoreCase = true) ||
            raw.contains("please upgrade", ignoreCase = true) ||
            raw.contains("version is too low", ignoreCase = true)
    }

    private fun areLinksWithheld(json: JSONObject): Boolean {
        val data = json.optJSONObject("data") ?: json
        val streams = data.optJSONArray("streams") ?: data.optJSONArray("list")
        if (streams == null || streams.length() == 0) return true
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val u = s.optString("url", s.optString("playUrl", ""))
            if (u.startsWith("http")) return false
        }
        return true
    }

    private fun isCdnThrottled(json: JSONObject): Boolean {
        val data = json.optJSONObject("data") ?: json
        return data.optInt("cdnThrottleLevel", 0) > 0
    }

    private fun shouldRaceUnpaced(json: JSONObject): Boolean {
        val raw = json.toString()
        return raw.contains("Edge-Cache-Cookie", ignoreCase = true) && !isUnpacedPlayInfo(json)
    }

    private fun isUnpacedPlayInfo(json: JSONObject): Boolean {
        val raw = json.toString()
        return !raw.contains("rate=", ignoreCase = true) && !isCdnThrottled(json)
    }
}
