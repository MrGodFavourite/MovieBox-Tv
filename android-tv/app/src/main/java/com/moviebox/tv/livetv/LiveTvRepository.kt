package com.moviebox.tv.livetv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

internal val liveHttpClient: OkHttpClient by lazy {
    AppDohDns.sharedHttpClient.newBuilder()
        .dns(AppDohDns)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val original = chain.request()
            val builder = original.newBuilder()
            if (original.header("User-Agent").isNullOrBlank()) {
                builder.header("User-Agent", DEFAULT_USER_AGENT)
            }
            chain.proceed(builder.build())
        }
        .build()
}

/** Reads the body into memory and closes the connection, on success and failure. */
internal fun okhttp3.Call.executeClosed(): Response {
    return execute().use { r ->
        val body = r.body
        if (body == null) r
        else r.newBuilder().body(body.bytes().toResponseBody(body.contentType())).build()
    }
}

/** Streams a successful HTTP response line-by-line without buffering the entire playlist in RAM. */
private inline fun <T> okhttp3.Call.executeLines(block: (Sequence<String>) -> T): T? {
    return execute().use { resp ->
        if (!resp.isSuccessful) return null
        val body = resp.body ?: return null
        body.charStream().buffered().useLines(block)
    }
}

private val RAW_GITHUB_REGEX = Regex(
    """^https?://raw\.githubusercontent\.com/([^/]+)/([^/]+)/(?:refs/heads/)?([^/]+)/(.+)$"""
)

private val NO_CACHE_HEADERS = mapOf(
    "Cache-Control" to "no-cache, no-store, must-revalidate",
    "Pragma" to "no-cache"
)

internal const val JIOTV_PLUS_PLAYLIST_URL =
    "https://master.ranasufyan5205007.workers.dev/jiotvplus.m3u?token=jiotvplus"
private const val JIOTV_WORKER_PLAYLIST_URL =
    "https://master.ranasufyan5205007.workers.dev/jiotv.m3u?token=jiotv"

/** Converts a raw.githubusercontent.com URL to a jsDelivr CDN mirror URL. */
internal fun toJsDelivrMirror(url: String): String? {
    val cleanUrl = url.substringBefore("?")
    val match = RAW_GITHUB_REGEX.matchEntire(cleanUrl) ?: return null
    val (owner, repo, branch, path) = match.destructured
    return "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$path"
}

private fun candidateUrls(url: String): List<String> {
    val mirror = toJsDelivrMirror(url) ?: return listOf(url)
    // Prefer jsDelivr CDN first so blocked raw.githubusercontent.com IPs never stall playlist loads.
    return listOf(mirror, url)
}

private val playlistHttpClient: OkHttpClient by lazy {
    liveHttpClient.newBuilder()
        .callTimeout(25, TimeUnit.SECONDS)
        .build()
}

/**
 * Fetches a playlist URL line-by-line, preferring the jsDelivr CDN mirror for GitHub raw URLs
 * and falling back to raw.githubusercontent.com if the mirror fails.
 */
private inline fun <T> fetchLinesWithFallback(
    url: String,
    headers: Map<String, String> = emptyMap(),
    block: (Sequence<String>) -> T
): T? {
    for (candidate in candidateUrls(url)) {
        try {
            val reqBuilder = Request.Builder().url(candidate)
            for ((k, v) in headers) reqBuilder.header(k, v)
            val res = playlistHttpClient.newCall(reqBuilder.build()).executeLines(block)
            if (res != null) return res
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }
    return null
}

private fun JSONObject.optStr(key: String): String? =
    if (isNull(key)) null else optString(key, "").takeIf { it.isNotEmpty() }

internal fun serializeUnifiedChannels(channels: List<UnifiedChannel>): String {
    val arr = JSONArray()
    for (ch in channels) {
        val o = JSONObject()
        o.put("id", ch.id)
        o.put("name", ch.name)
        if (ch.logo != null) o.put("logo", ch.logo)
        o.put("category", ch.category)
        o.put("streamUrl", ch.streamUrl)
        if (ch.isJioTv) o.put("isJioTv", true)
        if (ch.directKeyId != null) o.put("directKeyId", ch.directKeyId)
        if (ch.directKey != null) o.put("directKey", ch.directKey)
        if (ch.directCookie != null) o.put("directCookie", ch.directCookie)
        if (ch.isDirectWorker) o.put("isDirectWorker", true)
        if (!ch.headers.isNullOrEmpty()) {
            val hObj = JSONObject()
            for ((k, v) in ch.headers) hObj.put(k, v)
            o.put("headers", hObj)
        }
        arr.put(o)
    }
    return arr.toString()
}

internal fun parseUnifiedChannels(json: String): List<UnifiedChannel> {
    if (json.isBlank()) return emptyList()
    val arr = JSONArray(json)
    val out = ArrayList<UnifiedChannel>(arr.length())
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val id = o.optStr("id") ?: ""
        val name = o.optStr("name") ?: continue
        val streamUrl = o.optStr("streamUrl") ?: continue
        val headersObj = o.optJSONObject("headers")
        val headers = if (headersObj != null && headersObj.length() > 0) {
            val map = LinkedHashMap<String, String>(headersObj.length())
            val keys = headersObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = headersObj.optStr(k)
                if (v != null) map[k] = v
            }
            map.takeIf { it.isNotEmpty() }
        } else null
        out.add(
            UnifiedChannel(
                id = id,
                name = name,
                logo = o.optStr("logo"),
                category = o.optStr("category") ?: "General",
                streamUrl = streamUrl,
                isJioTv = o.optBoolean("isJioTv", false),
                directKeyId = o.optStr("directKeyId"),
                directKey = o.optStr("directKey"),
                directCookie = o.optStr("directCookie"),
                isDirectWorker = o.optBoolean("isDirectWorker", false),
                headers = headers
            )
        )
    }
    return out
}

private fun parseFallbackKeys(json: String): List<FallbackChannelKey> {
    if (json.isBlank()) return emptyList()
    val arr = JSONArray(json)
    val out = ArrayList<FallbackChannelKey>(arr.length())
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val keysArr = o.optJSONArray("keys")
        val pairs = if (keysArr != null) {
            val list = ArrayList<ClearKeyPair>(keysArr.length())
            for (j in 0 until keysArr.length()) {
                val ko = keysArr.optJSONObject(j) ?: continue
                list.add(ClearKeyPair(keyId = ko.optStr("keyId"), key = ko.optStr("key")))
            }
            list
        } else null
        out.add(
            FallbackChannelKey(
                id = o.optStr("id"),
                keyId = o.optStr("keyId"),
                key = o.optStr("key"),
                keys = pairs
            )
        )
    }
    return out
}

private fun parseCountriesJson(json: String): List<CountryItem> {
    if (json.isBlank()) return emptyList()
    val arr = JSONArray(json)
    val out = ArrayList<CountryItem>(arr.length())
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val name = o.optStr("name") ?: continue
        val code = o.optStr("code") ?: continue
        out.add(CountryItem(name = name, code = code, flag = o.optStr("flag")))
    }
    return out
}

// Precompiled regexes for fast M3U parsing without per-line allocations
private val TVG_ID_REGEX = Regex("tvg-id=\"([^\"]*)\"")
private val TVG_NAME_REGEX = Regex("tvg-name=\"([^\"]*)\"")
private val TVG_LOGO_REGEX = Regex("tvg-logo=\"([^\"]*)\"")
private val GROUP_TITLE_REGEX = Regex("group-title=\"([^\"]*)\"")
private val CID_REGEX = Regex("""cid=([a-zA-Z0-9_-]+)""")
private val HDNEA_EXP_REGEX = Regex("""(?:^|[?&~])exp=(\d+)""")
internal val NON_ALNUM_REGEX = Regex("[^a-z0-9]")

internal var fallbackKeysCache: List<FallbackChannelKey>? = null
internal var cachedCountries: List<CountryItem>? = null

// General playlists cache for 6 hours; IN_GEO uses a shorter 90-minute TTL because JioTV Plus __hdnea__ tokens expire after 6h.
internal const val CHANNELS_CACHE_EXPIRY_MS = 6 * 60 * 60 * 1000L
internal const val IN_GEO_CACHE_EXPIRY_MS = 90 * 60 * 1000L

internal fun cacheExpiryMsForCountry(countryCode: String): Long =
    if (countryCode == "IN_GEO") IN_GEO_CACHE_EXPIRY_MS else CHANNELS_CACHE_EXPIRY_MS

internal fun isHdneaTokenExpired(
    url: String,
    cookie: String? = null,
    nowMs: Long = System.currentTimeMillis(),
    safetyMarginSec: Long = 5 * 60L
): Boolean {
    val expSec = HDNEA_EXP_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
        ?: cookie?.let { HDNEA_EXP_REGEX.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull() }
        ?: return false
    return (nowMs / 1000L) + safetyMarginSec >= expSec
}

private fun hasExpiredJioTokens(channels: List<UnifiedChannel>, nowMs: Long): Boolean =
    channels.any { it.isJioTv && isHdneaTokenExpired(it.streamUrl, it.directCookie, nowMs) }

// In-memory cache for instant tab/country switching
internal val cachedChannelsByCountry = ConcurrentHashMap<String, List<UnifiedChannel>>()
internal val channelsMemoryFetchTime = ConcurrentHashMap<String, Long>()

internal fun clearMemoryCaches() {
    cachedChannelsByCountry.clear()
    channelsMemoryFetchTime.clear()
}

internal data class CachedChannelsResult(
    val channels: List<UnifiedChannel>,
    val isFresh: Boolean
)

private fun getChannelsCacheFile(context: Context, countryCode: String): File =
    File(context.cacheDir, "channels_cache_v5_${countryCode.lowercase()}.json")

/**
 * Checks in-memory cache first, then disk cache, enforcing country-appropriate TTLs and __hdnea__ exp= checks.
 * Returns stale data with `isFresh = false` so the UI can display immediately while refreshing.
 */
internal fun getCachedChannels(context: Context, countryCode: String): CachedChannelsResult {
    val now = System.currentTimeMillis()
    val expiryMs = cacheExpiryMsForCountry(countryCode)
    val memList = cachedChannelsByCountry[countryCode]
    val memTime = channelsMemoryFetchTime[countryCode] ?: 0L
    if (!memList.isNullOrEmpty() && (now - memTime) <= expiryMs) {
        val tokensFresh = countryCode != "IN_GEO" || !hasExpiredJioTokens(memList, now)
        if (tokensFresh) {
            return CachedChannelsResult(memList, isFresh = true)
        }
    }

    val file = getChannelsCacheFile(context, countryCode)
    if (!file.exists() || file.length() == 0L) {
        return CachedChannelsResult(memList ?: emptyList(), isFresh = false)
    }
    return try {
        val json = file.readText()
        val parsed = parseUnifiedChannels(json)
        if (parsed.isEmpty()) {
            CachedChannelsResult(emptyList(), isFresh = false)
        } else {
            val fileTime = file.lastModified()
            val fresh = fileTime > 0L &&
                (now - fileTime) <= expiryMs &&
                (countryCode != "IN_GEO" || !hasExpiredJioTokens(parsed, now))
            cachedChannelsByCountry[countryCode] = parsed
            channelsMemoryFetchTime[countryCode] = if (fresh) fileTime else 0L
            CachedChannelsResult(parsed, isFresh = fresh)
        }
    } catch (_: Exception) {
        CachedChannelsResult(emptyList(), isFresh = false)
    }
}

internal fun saveChannelsToCache(context: Context, countryCode: String, channels: List<UnifiedChannel>) {
    if (channels.isEmpty()) return
    val now = System.currentTimeMillis()
    cachedChannelsByCountry[countryCode] = channels
    channelsMemoryFetchTime[countryCode] = now
    try {
        val file = getChannelsCacheFile(context, countryCode)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(serializeUnifiedChannels(channels))
        tmp.setLastModified(now)
        if (!tmp.renameTo(file)) {
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
        file.setLastModified(now)
    } catch (_: Exception) {
    }
}

internal enum class M3uParseMode {
    STANDARD,
    JIO,
    ANYFILM
}

private data class RawM3uEntry(
    val id: String,
    val name: String,
    val logo: String?,
    val group: String,
    val streamUrl: String,
    val licenseKey: String?,
    val hdneaToken: String?,
    val headers: Map<String, String>?
)

private fun isKidsChannel(name: String, group: String): Boolean {
    return name.contains("cartoon", ignoreCase = true) ||
        name.contains("pogo", ignoreCase = true) ||
        name.contains("hungama", ignoreCase = true) ||
        name.contains("disney", ignoreCase = true) ||
        name.contains("nick", ignoreCase = true) ||
        name.contains("sonic", ignoreCase = true) ||
        name.contains("animax", ignoreCase = true) ||
        name.contains("power kids", ignoreCase = true) ||
        name.contains("gubbare", ignoreCase = true) ||
        group.contains("kid", ignoreCase = true)
}

private fun normalizeRelayUrl(rawUrl: String): String {
    if (rawUrl.contains("cid=") && (rawUrl.contains("jp-primehome") || rawUrl.contains(":8000"))) {
        val cid = CID_REGEX.find(rawUrl)?.groupValues?.getOrNull(1)
        if (!cid.isNullOrBlank()) {
            return "http://103.255.250.188:5002/$cid.m3u8?channel=zhongying&gid=$cid&token=guoziyun"
        }
    } else if (rawUrl.startsWith("https://cdns.jp-primehome.com:8000")) {
        return rawUrl.replace("https://", "http://")
    }
    return rawUrl
}

/**
 * Unified M3U parser shared across IPTV-org, JioTV/India playlists, AnyFilm TV, and Zio playlists.
 * Handles #EXTINF metadata, #KODIPROP ClearKey licenses, #EXTVLCOPT headers, pipe headers, and tokens.
 */
private fun parseM3uEntries(
    content: String,
    preferTvgName: Boolean = false,
    resetDrmOnExtInf: Boolean = false
): List<RawM3uEntry> = parseM3uEntries(content.lineSequence(), preferTvgName, resetDrmOnExtInf)

private fun parseM3uEntries(
    lines: Sequence<String>,
    preferTvgName: Boolean = false,
    resetDrmOnExtInf: Boolean = false
): List<RawM3uEntry> {
    val entries = mutableListOf<RawM3uEntry>()
    var currentId = ""
    var currentName = ""
    var currentLogo: String? = null
    var currentGroup = "General"
    var currentKey: String? = null
    var currentToken: String? = null
    val currentHeaders = mutableMapOf<String, String>()

    for (line in lines) {
        val trimmed = line.trim()
        when {
            trimmed.startsWith("#EXTINF:") -> {
                currentId = TVG_ID_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                currentLogo = TVG_LOGO_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null }
                val rawGroup = GROUP_TITLE_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                currentGroup = rawGroup.split(";").firstOrNull()?.trim()?.ifBlank { "General" } ?: "General"
                val commaIdx = trimmed.lastIndexOf(',')
                val suffixName = if (commaIdx != -1) trimmed.substring(commaIdx + 1).trim() else ""
                currentName = if (preferTvgName) {
                    TVG_NAME_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null }
                        ?: suffixName.ifBlank { "Live Channel" }
                } else {
                    suffixName.ifBlank { "Live Channel" }
                }
                if (resetDrmOnExtInf) {
                    currentKey = null
                    currentToken = null
                    currentHeaders.clear()
                }
            }
            trimmed.startsWith("#KODIPROP:inputstream.adaptive.license_key=") -> {
                currentKey = trimmed.substringAfter("=").trim()
            }
            trimmed.startsWith("#EXTHTTP:") -> {
                val rawJson = trimmed.substringAfter("#EXTHTTP:").trim()
                if (rawJson.startsWith("{")) {
                    runCatching {
                        val obj = JSONObject(rawJson)
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = obj.optString(k, "").trim()
                            if (v.isNotEmpty()) {
                                val normalizedKey = when (k.lowercase()) {
                                    "user-agent", "useragent" -> "User-Agent"
                                    "referer", "referrer" -> "Referer"
                                    "origin" -> "Origin"
                                    "cookie" -> {
                                        if (v.contains("__hdnea__=") && currentToken == null) {
                                            currentToken = v.substringAfter("__hdnea__=")
                                                .substringBefore(";").substringBefore("&").trim()
                                        }
                                        "Cookie"
                                    }
                                    else -> k
                                }
                                currentHeaders[normalizedKey] = v
                            }
                        }
                    }
                }
            }
            trimmed.startsWith("#EXTVLCOPT:") -> {
                val opt = trimmed.substringAfter("#EXTVLCOPT:")
                val eqIdx = opt.indexOf('=')
                if (eqIdx > 0) {
                    val k = opt.substring(0, eqIdx).trim().lowercase()
                    val v = opt.substring(eqIdx + 1).trim()
                    when (k) {
                        "http-user-agent" -> currentHeaders["User-Agent"] = v
                        "http-referrer", "http-referer" -> currentHeaders["Referer"] = v
                        "http-origin" -> currentHeaders["Origin"] = v
                        else -> currentHeaders[k] = v
                    }
                }
            }
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> {
                if (currentName.isNotEmpty() || currentId.isNotEmpty()) {
                    val cleanUrl = trimmed.substringBefore("|").trim()
                    val pipePart = trimmed.substringAfter("|", "")
                    if (pipePart.isNotBlank()) {
                        pipePart.split("&").forEach { kv ->
                            val eqIdx = kv.indexOf('=')
                            if (eqIdx > 0) {
                                val k = kv.substring(0, eqIdx).trim()
                                val v = kv.substring(eqIdx + 1).trim()
                                if (k.isNotEmpty() && v.isNotEmpty()) {
                                    currentHeaders[k] = v
                                }
                            }
                        }
                    }
                    val urlToken = if (cleanUrl.contains("__hdnea__=")) {
                        cleanUrl.substringAfter("__hdnea__=").substringBefore("&").trim()
                    } else {
                        currentToken
                    }
                    entries.add(
                        RawM3uEntry(
                            id = currentId,
                            name = currentName,
                            logo = currentLogo,
                            group = currentGroup,
                            streamUrl = cleanUrl,
                            licenseKey = currentKey,
                            hdneaToken = urlToken,
                            headers = currentHeaders.takeIf { it.isNotEmpty() }?.toMap()
                        )
                    )
                }
                currentId = ""
                currentName = ""
                currentLogo = null
                currentGroup = "General"
                currentKey = null
                currentToken = null
                currentHeaders.clear()
            }
            trimmed.contains("__hdnea__=") -> {
                if (currentToken == null) {
                    currentToken = trimmed.substringAfter("__hdnea__=")
                        .substringBefore("\"")
                        .substringBefore("}")
                        .substringBefore(";")
                        .substringBefore("&")
                        .substringBefore(" ")
                        .trim()
                }
            }
        }
    }
    return entries
}

internal fun parseM3uPlaylist(content: String, mode: M3uParseMode): List<UnifiedChannel> =
    parseM3uPlaylist(content.lineSequence(), mode)

internal fun parseM3uPlaylist(lines: Sequence<String>, mode: M3uParseMode): List<UnifiedChannel> {
    val entries = parseM3uEntries(lines)
    val channels = ArrayList<UnifiedChannel>(entries.size)
    for (entry in entries) {
        if (entry.name.isEmpty()) continue
        when (mode) {
            M3uParseMode.JIO -> {
                val category = if (isKidsChannel(entry.name, entry.group)) "Kids" else entry.group
                channels.add(
                    UnifiedChannel(
                        id = entry.id.ifBlank { "jio-${entry.name.lowercase().replace(NON_ALNUM_REGEX, "-")}" },
                        name = entry.name,
                        logo = entry.logo
                            ?: "https://jiotv.catchup.cdn.jio.com/dare_images/images/${entry.name.replace(" ", "")}.png",
                        category = category,
                        streamUrl = entry.streamUrl,
                        isJioTv = true,
                        directKeyId = entry.licenseKey,
                        directCookie = entry.hdneaToken,
                        isDirectWorker = true,
                        headers = entry.headers
                    )
                )
            }
            M3uParseMode.ANYFILM -> {
                val streamUrl = normalizeRelayUrl(entry.streamUrl)
                channels.add(
                    UnifiedChannel(
                        id = if (entry.id.isNotBlank()) {
                            "af-${entry.id}"
                        } else {
                            "af-${entry.name.lowercase().replace(NON_ALNUM_REGEX, "-")}"
                        },
                        name = entry.name,
                        logo = entry.logo,
                        category = entry.group,
                        streamUrl = streamUrl,
                        isJioTv = false,
                        directKeyId = entry.licenseKey,
                        headers = entry.headers
                    )
                )
            }
            M3uParseMode.STANDARD -> {
                val streamUrl = normalizeRelayUrl(entry.streamUrl)
                channels.add(
                    UnifiedChannel(
                        id = streamUrl,
                        name = entry.name,
                        logo = entry.logo,
                        category = entry.group,
                        streamUrl = streamUrl,
                        isJioTv = false,
                        headers = entry.headers
                    )
                )
            }
        }
    }
    return channels
}

private fun isDeadTokenlessJioStream(ch: UnifiedChannel): Boolean {
    val lower = ch.streamUrl.lowercase()
    val isTokenRequiredJioHost = lower.contains("jiotvpllive.cdn.jio.com") ||
        lower.contains("jiotvmblive.cdn.jio.com") ||
        lower.contains("jiotvbpkstb.cdn.jio.com")
    if (!isTokenRequiredJioHost) return false
    val hasToken = lower.contains("__hdnea__=") ||
        (!ch.directCookie.isNullOrBlank() && !ch.directCookie.contains("error code", ignoreCase = true))
    return !hasToken
}

private fun mergeAndDeduplicateJioChannels(
    plusChannels: List<UnifiedChannel>,
    workerChannels: List<UnifiedChannel>
): List<UnifiedChannel> {
    val merged = ArrayList<UnifiedChannel>(plusChannels.size + workerChannels.size)
    val seenIds = HashSet<String>(plusChannels.size + 128)
    val seenNames = HashSet<String>(plusChannels.size + 128)

    fun tryAdd(ch: UnifiedChannel) {
        val normId = ch.id.trim().lowercase()
        val normName = ch.name.lowercase().replace(NON_ALNUM_REGEX, "")
        if ((normId.isNotEmpty() && normId in seenIds) || (normName.isNotEmpty() && normName in seenNames)) {
            return
        }
        if (normId.isNotEmpty()) seenIds.add(normId)
        if (normName.isNotEmpty()) seenNames.add(normName)
        merged.add(ch)
    }

    // Prioritize JioTV Plus (signed, 100% playable) over jiotv.m3u.
    for (ch in plusChannels) {
        tryAdd(ch)
    }
    // Keep working streams from jiotv.m3u; if jiotvplus returned very few channels (e.g. worker rate-limit),
    // keep all jiotv.m3u entries rather than leaving the user with an almost empty list.
    val allowFallbackWorker = plusChannels.size < 40
    for (ch in workerChannels) {
        if (allowFallbackWorker || !isDeadTokenlessJioStream(ch)) {
            tryAdd(ch)
        }
    }
    return merged
}

/** Re-fetches jiotvplus.m3u to obtain a fresh signed __hdnea__ URL and ClearKey for playback retries. */
internal fun refreshJioTvPlusChannel(channel: UnifiedChannel): UnifiedChannel? {
    val freshList = fetchLinesWithFallback(JIOTV_PLUS_PLAYLIST_URL, NO_CACHE_HEADERS) { lines ->
        parseM3uPlaylist(lines, M3uParseMode.JIO)
    } ?: return null
    val baseId = channel.id.removePrefix("sonyliv-").trim()
    val normTarget = channel.name.lowercase().replace(NON_ALNUM_REGEX, "")
    val match = freshList.firstOrNull { baseId.isNotEmpty() && it.id.equals(baseId, ignoreCase = true) }
        ?: freshList.firstOrNull { it.name.lowercase().replace(NON_ALNUM_REGEX, "") == normTarget }
        ?: return null
    return if (channel.category.equals("Sony LIV", ignoreCase = true)) {
        match.copy(
            id = channel.id,
            category = channel.category,
            logo = channel.logo?.takeIf { it.isNotBlank() } ?: match.logo
        )
    } else {
        match
    }
}

internal fun warmFallbackKeysIfNeeded() {
    if (fallbackKeysCache != null) return
    try {
        val fReq = Request.Builder().url("https://jjtvxweb.pages.dev/jstr4web.json").build()
        val fResp = liveHttpClient.newCall(fReq).executeClosed()
        val fBody = fResp.body?.string() ?: ""
        fallbackKeysCache = parseFallbackKeys(fBody)
    } catch (_: Exception) {
    }
}

internal fun fetchCountriesList(): List<CountryItem> {
    cachedCountries?.let { return it }
    val req = Request.Builder().url("https://iptv-org.github.io/api/countries.json").build()
    val resp = liveHttpClient.newCall(req).executeClosed()
    val body = resp.body?.string() ?: ""
    val rawList = parseCountriesJson(body)

    val result = mutableListOf<CountryItem>()
    result.add(CountryItem(name = "AnyFilm TV", code = "AF", flag = "🎬"))
    rawList.forEach { c ->
        if (c.code.equals("IN", ignoreCase = true)) {
            result.add(CountryItem(name = "India", code = "IN", flag = "🇮🇳"))
            result.add(CountryItem(name = "India Geo-Locked", code = "IN_GEO", flag = "🇮🇳"))
        } else if (!c.code.equals("AF", ignoreCase = true)) {
            result.add(c)
        }
    }
    val anyFilmItem = result.first { it.code == "AF" }
    val othersSorted = result.filter { it.code != "AF" }.sortedBy { it.name }
    val finalList = listOf(anyFilmItem) + othersSorted
    cachedCountries = finalList
    return finalList
}

private fun isLiveEventChannel(ch: UnifiedChannel): Boolean {
    val label = "${ch.name} ${ch.category}".lowercase()
    return ch.streamUrl.isNotBlank() &&
        !label.contains("upcoming") &&
        !label.contains("finished") &&
        !label.contains("ended") &&
        !label.contains("completed") &&
        !label.contains("not started") &&
        !label.contains("starts at") &&
        !label.contains("starts in")
}

internal fun getSonyChannelLogo(name: String): String {
    val n = name.lowercase()
    return when {
        "set hd" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/Sony_HD.png"
        "sab" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonySAB.png"
        "marathi" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyMarathi.png"
        "pal" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyPAL.png"
        "aath" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyAATH.png"
        "yay" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyYAYHin.png"
        "max 2" in n || "max2" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyMAX2.png"
        "max" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyMAX.png"
        "wah" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyWAH.png"
        "pix" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyPIX.png"
        "ten 1" in n -> "https://jiotvimages.cdn.jio.com/dare_images/images/Ten_HD.png"
        "ten 2" in n -> "https://jiotvimages.cdn.jio.com/dare_images/images/Ten2_HD.png"
        "ten 3" in n -> "https://jiotvimages.cdn.jio.com/dare_images/images/Ten3_HD.png"
        "ten 4" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyLivSports4Kan.png"
        "ten 5" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyLIV_Sports_5.png"
        "bbc" in n || "earth" in n -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/SonyBBCEarthEng.png"
        else -> "https://jiotv.catchup.cdn.jio.com/dare_images/images/Sony_HD.png"
    }
}

private fun fetchIndiaPlaylist(urls: List<String>, catName: String): List<UnifiedChannel> {
    for (u in urls) {
        val parsed = fetchLinesWithFallback(u, NO_CACHE_HEADERS) { lines ->
            parseM3uPlaylist(lines, M3uParseMode.JIO).map {
                it.copy(category = catName, isJioTv = false)
            }
        }
        if (!parsed.isNullOrEmpty()) return parsed
    }
    return emptyList()
}

private fun fetchGlobalCategory(url: String, catName: String): List<UnifiedChannel> {
    return try {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .build()
        liveHttpClient.newCall(req).executeLines { lines ->
            parseM3uPlaylist(lines, M3uParseMode.ANYFILM).map { it.copy(category = catName) }
        } ?: emptyList()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }
}

/**
 * Fetches channels for the given country code.
 * When `onPartialAppend` is provided (for initial empty loads), newly completed sources are
 * appended in completion order without reshuffling already-displayed items so D-pad focus stays put.
 */
internal suspend fun fetchChannelsForCountry(
    selectedCountryCode: String,
    selectedCountryName: String,
    onPartialAppend: ((List<UnifiedChannel>) -> Unit)? = null
): List<UnifiedChannel> = coroutineScope {
    when (selectedCountryCode) {
        "IN_GEO" -> {
            val jioPlusDeferred = async {
                try {
                    fetchLinesWithFallback(JIOTV_PLUS_PLAYLIST_URL, NO_CACHE_HEADERS) { lines ->
                        parseM3uPlaylist(lines, M3uParseMode.JIO)
                    } ?: emptyList()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }

            val jioWorkerDeferred = async {
                try {
                    fetchLinesWithFallback(JIOTV_WORKER_PLAYLIST_URL, NO_CACHE_HEADERS) { lines ->
                        parseM3uPlaylist(lines, M3uParseMode.JIO)
                    } ?: emptyList()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }

            val jioDeferred = async {
                mergeAndDeduplicateJioChannels(jioPlusDeferred.await(), jioWorkerDeferred.await())
            }

            // Populate Sony LIV from the working signed Sony channels in jiotvplus.m3u (sportlive18 is 100% expired/403).
            val sonyDeferred = async {
                jioPlusDeferred.await()
                    .filter { it.name.contains("sony", ignoreCase = true) }
                    .map { ch ->
                        val mappedLogo = ch.logo?.takeIf { it.isNotBlank() } ?: getSonyChannelLogo(ch.name)
                        ch.copy(
                            id = "sonyliv-${ch.id}",
                            category = "Sony LIV",
                            logo = mappedLogo,
                            isJioTv = true
                        )
                    }
            }

            val sunxtDeferred = async {
                try {
                    val timestamp = System.currentTimeMillis()
                    val sunUrl =
                        "https://raw.githubusercontent.com/alexandermail371/cricfytv/refs/heads/main/sunxt.m3u?t=$timestamp"
                    fetchLinesWithFallback(sunUrl, NO_CACHE_HEADERS) { lines ->
                        parseM3uPlaylist(lines, M3uParseMode.JIO).map {
                            it.copy(category = "SunXT", isJioTv = false)
                        }
                    } ?: emptyList()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }

            val cricketDeferred = async {
                fetchIndiaPlaylist(
                    listOf("https://raw.githubusercontent.com/abusaeeidx/CricHd-playlists-Auto-Update-permanent/refs/heads/main/ALL.m3u"),
                    "Cricket Live"
                ).filter(::isLiveEventChannel)
            }

            val dishtvDeferred = async {
                fetchIndiaPlaylist(
                    listOf("https://raw.githubusercontent.com/alex4528y/m3u/refs/heads/main/dishtv.m3u"),
                    "DishTV"
                )
            }

            val wavesDeferred = async {
                val w = fetchIndiaPlaylist(
                    listOf(
                        "https://playlists-by-playztv.pages.dev/wavesno.m3u",
                        "https://raw.githubusercontent.com/alex4528y/m3u/refs/heads/main/waves.m3u"
                    ),
                    "Waves"
                )
                val d = fetchIndiaPlaylist(listOf("https://playlists-by-playztv.pages.dev/dangalp.m3u"), "Waves")
                w + d
            }

            val lgtvDeferred = async {
                fetchIndiaPlaylist(
                    listOf("https://raw.githubusercontent.com/himanshu-temp/m3u/main/lgtv.m3u"),
                    "LG TV"
                )
            }

            val iptvOrgIndiaDeferred = async {
                try {
                    val req = Request.Builder()
                        .url("https://iptv-org.github.io/iptv/countries/in.m3u")
                        .build()
                    val allIndian = playlistHttpClient.newCall(req).executeLines { lines ->
                        parseM3uPlaylist(lines, M3uParseMode.STANDARD)
                    } ?: emptyList()
                    // Deduplicate against JioTV Plus/Worker so signed Jio streams stay primary
                    val jioNames = jioDeferred.await()
                        .mapTo(HashSet()) { it.name.lowercase().replace(NON_ALNUM_REGEX, "") }
                    allIndian.filter { ch ->
                        val norm = ch.name.lowercase().replace(NON_ALNUM_REGEX, "")
                        norm.isNotEmpty() && norm !in jioNames
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }

            val ordered = listOf(
                sonyDeferred, cricketDeferred, sunxtDeferred,
                dishtvDeferred, wavesDeferred, lgtvDeferred, jioDeferred, iptvOrgIndiaDeferred
            )

            if (onPartialAppend != null) {
                // Append-only partial updates so already-focused items never shift positions
                val accumulated = ArrayList<UnifiedChannel>()
                val lock = Any()
                val jobs = ordered.map { source ->
                    launch(Dispatchers.IO) {
                        val batch = source.await()
                        if (batch.isNotEmpty()) {
                            val snapshot = synchronized(lock) {
                                accumulated.addAll(batch)
                                accumulated.toList()
                            }
                            launch(Dispatchers.Main) {
                                onPartialAppend(snapshot)
                            }
                        }
                    }
                }
                jobs.forEach { it.join() }
                synchronized(lock) { accumulated.toList() }
            } else {
                ordered.flatMap { it.await() }
            }
        }
        "AF" -> {
            val primaryDeferred = async {
                val urls = listOf(
                    "https://raw.githubusercontent.com/dhasap/dhanytv/main/dhanytv.m3u",
                    "https://tv-api.isplay.my.id/api/v1/playlist.m3u"
                )
                for (u in urls) {
                    val parsed = fetchLinesWithFallback(u, mapOf("User-Agent" to "Mozilla/5.0")) { lines ->
                        parseM3uPlaylist(lines, M3uParseMode.ANYFILM)
                    }
                    if (!parsed.isNullOrEmpty()) return@async parsed
                }
                emptyList<UnifiedChannel>()
            }

            val localNowDeferred = async { fetchGlobalCategory("https://www.apsattv.com/localnow.m3u", "Local Now") }
            val vizioDeferred = async { fetchGlobalCategory("https://www.apsattv.com/vizio.m3u", "Vizio TV") }
            val fireTvDeferred = async { fetchGlobalCategory("https://www.apsattv.com/firetv.m3u", "Fire TV") }
            val tdtDeferred = async { fetchGlobalCategory("https://www.tdtchannels.com/lists/tv.m3u", "TDT Global") }

            val combined = primaryDeferred.await() +
                localNowDeferred.await() +
                vizioDeferred.await() +
                fireTvDeferred.await() +
                tdtDeferred.await()
            combined
        }
        else -> {
            val countryParam = selectedCountryCode.lowercase()
            val url = "https://iptv-org.github.io/iptv/countries/$countryParam.m3u"
            val req = Request.Builder().url(url).build()
            val parsed = liveHttpClient.newCall(req).executeLines { lines ->
                parseM3uPlaylist(lines, M3uParseMode.STANDARD)
            } ?: throw Exception("No playlist available for $selectedCountryName")
            parsed
        }
    }
}
