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
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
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

private fun parseManishWorkerChannels(json: String): List<ManishWorkerChannelItem> {
    if (json.isBlank()) return emptyList()
    val arr = JSONArray(json)
    val out = ArrayList<ManishWorkerChannelItem>(arr.length())
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        out.add(
            ManishWorkerChannelItem(
                id = o.optStr("id"),
                name = o.optStr("name"),
                url = o.optStr("url"),
                logo = o.optStr("logo"),
                category = o.optStr("category"),
                cat = o.optStr("cat"),
                keyId = o.optStr("keyId"),
                key = o.optStr("key"),
                cookie = o.optStr("cookie")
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
internal val NON_ALNUM_REGEX = Regex("[^a-z0-9]")

internal var fallbackKeysCache: List<FallbackChannelKey>? = null
internal var cachedCountries: List<CountryItem>? = null
private var cachedDynamicJioCookie: String? = null
private var jioCookieFetchTime: Long = 0L

// 6 Hours Cache Expiration Policy
internal const val CHANNELS_CACHE_EXPIRY_MS = 6 * 60 * 60 * 1000L

// In-memory cache for instant tab/country switching
internal val cachedChannelsByCountry = ConcurrentHashMap<String, List<UnifiedChannel>>()
internal val channelsMemoryFetchTime = ConcurrentHashMap<String, Long>()

internal fun clearMemoryCaches() {
    cachedChannelsByCountry.clear()
    channelsMemoryFetchTime.clear()
    cachedZioChannels = null
    cachedZioChannelsByName = null
    cachedManishChannels = null
    cachedManishById = null
    cachedManishByName = null
}

internal data class CachedChannelsResult(
    val channels: List<UnifiedChannel>,
    val isFresh: Boolean
)

private fun getChannelsCacheFile(context: Context, countryCode: String): File =
    File(context.cacheDir, "channels_cache_${countryCode.lowercase()}.json")

/**
 * Checks in-memory cache first, then disk cache, enforcing the 6-hour expiration window.
 * Returns stale disk data with `isFresh = false` so the UI can display immediately while refreshing.
 */
internal fun getCachedChannels(context: Context, countryCode: String): CachedChannelsResult {
    val now = System.currentTimeMillis()
    val memList = cachedChannelsByCountry[countryCode]
    val memTime = channelsMemoryFetchTime[countryCode] ?: 0L
    if (!memList.isNullOrEmpty() && (now - memTime) <= CHANNELS_CACHE_EXPIRY_MS) {
        return CachedChannelsResult(memList, isFresh = true)
    }

    val file = getChannelsCacheFile(context, countryCode)
    if (!file.exists() || file.length() == 0L) {
        return CachedChannelsResult(emptyList(), isFresh = false)
    }
    return try {
        val json = file.readText()
        val parsed = parseUnifiedChannels(json)
        if (parsed.isEmpty()) {
            CachedChannelsResult(emptyList(), isFresh = false)
        } else {
            val fileTime = file.lastModified()
            val fresh = fileTime > 0L && (now - fileTime) <= CHANNELS_CACHE_EXPIRY_MS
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
    return channels.distinctBy { it.id to it.name }
}

internal fun invalidateDynamicJioCookie() {
    cachedDynamicJioCookie = null
    jioCookieFetchTime = 0L
}

internal fun getActiveDynamicJioCookie(): String? {
    val now = System.currentTimeMillis()
    if (!cachedDynamicJioCookie.isNullOrBlank() && (now - jioCookieFetchTime < 15 * 60 * 1000L)) {
        return cachedDynamicJioCookie
    }
    return try {
        val cReq = Request.Builder()
            .url("https://allinonereborn2.online/jstrweb2/cookies.json?t=$now")
            .header("User-Agent", "Mozilla/5.0")
            .build()
        val cResp = liveHttpClient.newCall(cReq).executeClosed()
        val cBody = cResp.body?.string() ?: ""
        val cookieArr = if (cBody.isNotBlank()) JSONArray(cBody) else null
        var fullCookie: String? = null
        if (cookieArr != null) {
            for (i in 0 until cookieArr.length()) {
                val c = cookieArr.optJSONObject(i)?.optStr("cookie")
                if (!c.isNullOrBlank()) {
                    fullCookie = c
                    break
                }
            }
        }
        val token = if (!fullCookie.isNullOrBlank()) {
            fullCookie.substringAfter("__hdnea__=").trim()
        } else {
            null
        }
        if (!token.isNullOrBlank()) {
            cachedDynamicJioCookie = token
            jioCookieFetchTime = now
        }
        cachedDynamicJioCookie
    } catch (_: Exception) {
        cachedDynamicJioCookie
    }
}

internal data class ZioChannelInfo(
    val id: String,
    val name: String,
    val url: String,
    val keysMap: Map<String, String>,
    val token: String?,
    val logo: String? = null,
    val category: String = "General"
)

private var cachedZioChannels: Map<String, ZioChannelInfo>? = null
private var cachedZioChannelsByName: Map<String, ZioChannelInfo>? = null
private var zioCacheFetchTime: Long = 0L

internal fun fetchZioChannels(): Pair<Map<String, ZioChannelInfo>, Map<String, ZioChannelInfo>> {
    val now = System.currentTimeMillis()
    val existingById = cachedZioChannels
    val existingByName = cachedZioChannelsByName
    if (existingById != null && existingByName != null && (now - zioCacheFetchTime < 10 * 60 * 1000L)) {
        return Pair(existingById, existingByName)
    }

    val byId = mutableMapOf<String, ZioChannelInfo>()
    val byName = mutableMapOf<String, ZioChannelInfo>()

    try {
        val req = Request.Builder()
            .url("https://raw.githubusercontent.com/sportlive18/sportlink-update/main/zio.m3u?t=$now")
            .header("Cache-Control", "no-cache")
            .build()
        val entries = liveHttpClient.newCall(req).executeLines { lines ->
            parseM3uEntries(lines, preferTvgName = true, resetDrmOnExtInf = true)
        }
        if (entries != null) {
            for (entry in entries) {
                val keysMap = mutableMapOf<String, String>()
                entry.licenseKey?.split(",")?.forEach { pair ->
                    val parts = pair.split(":")
                    if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                        keysMap[parts[0].trim()] = parts[1].trim()
                    }
                }
                val info = ZioChannelInfo(
                    id = entry.id,
                    name = entry.name,
                    url = entry.streamUrl,
                    keysMap = keysMap,
                    token = entry.hdneaToken,
                    logo = entry.logo,
                    category = entry.group
                )
                if (entry.id.isNotBlank()) byId[entry.id] = info
                if (entry.name.isNotBlank()) {
                    byName[entry.name.lowercase().replace(NON_ALNUM_REGEX, "")] = info
                }
            }
            cachedZioChannels = byId
            cachedZioChannelsByName = byName
            zioCacheFetchTime = now
        }
    } catch (_: Exception) {
    }

    return Pair(cachedZioChannels ?: emptyMap(), cachedZioChannelsByName ?: emptyMap())
}

private var cachedManishChannels: List<ManishWorkerChannelItem>? = null
private var cachedManishById: Map<String, ManishWorkerChannelItem>? = null
private var cachedManishByName: Map<String, ManishWorkerChannelItem>? = null
private var manishCacheFetchTime: Long = 0L

internal fun fetchManishWorkerChannels(): Triple<List<ManishWorkerChannelItem>, Map<String, ManishWorkerChannelItem>, Map<String, ManishWorkerChannelItem>> {
    val now = System.currentTimeMillis()
    val existingList = cachedManishChannels
    val existingById = cachedManishById
    val existingByName = cachedManishByName
    if (existingList != null && existingById != null && existingByName != null && (now - manishCacheFetchTime < 10 * 60 * 1000L)) {
        return Triple(existingList, existingById, existingByName)
    }

    try {
        val req = Request.Builder()
            .url("https://jiotv-api.manishjaiswal.workers.dev/?t=$now")
            .header("Cache-Control", "no-cache")
            .build()
        val resp = liveHttpClient.newCall(req).executeClosed()
        if (resp.isSuccessful) {
            val body = resp.body?.string() ?: ""
            val list = parseManishWorkerChannels(body)
            val byId = mutableMapOf<String, ManishWorkerChannelItem>()
            val byName = mutableMapOf<String, ManishWorkerChannelItem>()
            for (item in list) {
                val itemId = item.id?.trim()
                if (!itemId.isNullOrBlank()) byId[itemId] = item
                val itemName = item.name?.trim()
                if (!itemName.isNullOrBlank()) {
                    byName[itemName.lowercase().replace(NON_ALNUM_REGEX, "")] = item
                }
            }
            cachedManishChannels = list
            cachedManishById = byId
            cachedManishByName = byName
            manishCacheFetchTime = now
            return Triple(list, byId, byName)
        }
    } catch (_: Exception) {
    }

    return Triple(
        cachedManishChannels ?: emptyList(),
        cachedManishById ?: emptyMap(),
        cachedManishByName ?: emptyMap()
    )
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
        try {
            val req = Request.Builder()
                .url(u)
                .header("Cache-Control", "no-cache, no-store, must-revalidate")
                .header("Pragma", "no-cache")
                .build()
            val parsed = liveHttpClient.newCall(req).executeLines { lines ->
                parseM3uPlaylist(lines, M3uParseMode.JIO).map {
                    it.copy(category = catName, isJioTv = false)
                }
            }
            if (!parsed.isNullOrEmpty()) return parsed
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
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
            val jioDeferred = async {
                try {
                    val timestamp = System.currentTimeMillis()
                    val jioUrls = listOf(
                        "https://master.ranasufyan5205007.workers.dev/jiotvplus.m3u?token=jiotvplus",
                        "https://master.ranasufyan5205007.workers.dev/jiotv.m3u?token=jiotv",
                        "https://tghub.lindahicks827.workers.dev/",
                        "https://still-haze-50d5.lindahicks827.workers.dev/playlist.m3u?t=$timestamp"
                    )
                    var parsedChannels = emptyList<UnifiedChannel>()
                    for (jUrl in jioUrls) {
                        try {
                            val req = Request.Builder()
                                .url(jUrl)
                                .header("Cache-Control", "no-cache, no-store, must-revalidate")
                                .header("Pragma", "no-cache")
                                .build()
                            val res = liveHttpClient.newCall(req).executeLines { lines ->
                                parseM3uPlaylist(lines, M3uParseMode.JIO)
                            }
                            if (!res.isNullOrEmpty()) {
                                parsedChannels = res
                                break
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }

                    if (parsedChannels.isEmpty()) {
                        try {
                            val (manishList, _, _) = fetchManishWorkerChannels()
                            parsedChannels = manishList.mapNotNull { item ->
                                val name = item.name?.trim() ?: return@mapNotNull null
                                val id = item.id?.trim()?.ifBlank { null }
                                    ?: "mw-${name.lowercase().replace(NON_ALNUM_REGEX, "-")}"
                                val url = item.url?.trim() ?: ""
                                if (url.isBlank()) return@mapNotNull null
                                val rawCategory = item.category?.trim()?.ifBlank { null }
                                    ?: item.cat?.trim()?.ifBlank { null }
                                    ?: "General"
                                UnifiedChannel(
                                    id = id,
                                    name = name,
                                    logo = item.logo?.trim(),
                                    category = rawCategory,
                                    streamUrl = url,
                                    isJioTv = true,
                                    directKeyId = item.keyId?.trim(),
                                    directKey = item.key?.trim(),
                                    directCookie = item.cookie?.trim(),
                                    isDirectWorker = true
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                    if (parsedChannels.isEmpty()) {
                        try {
                            val (zioById, _) = fetchZioChannels()
                            parsedChannels = zioById.values.mapNotNull { info ->
                                if (info.url.isBlank()) return@mapNotNull null
                                val joinedKeys = info.keysMap.entries.joinToString(",") { "${it.key}:${it.value}" }
                                UnifiedChannel(
                                    id = info.id,
                                    name = info.name,
                                    logo = info.logo,
                                    category = info.category.ifBlank { "General" },
                                    streamUrl = info.url,
                                    isJioTv = true,
                                    directKeyId = joinedKeys.takeIf { it.isNotBlank() },
                                    directCookie = info.token,
                                    isDirectWorker = true
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                    parsedChannels
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }

            val fancodeDeferred = async {
                try {
                    val timestamp = System.currentTimeMillis()
                    val fcUrls = listOf(
                        "https://fancodeyash.mehengipadegi.workers.dev/",
                        "https://raw.githubusercontent.com/sayanpal514-hue/FANCODE-AUTO-UPDATED-PLAYLIST/main/fancode.m3u?t=$timestamp",
                        "https://raw.githubusercontent.com/drmlive/fancode-live-events/refs/heads/main/fancode.m3u?t=$timestamp"
                    )
                    var fcList = emptyList<UnifiedChannel>()
                    for (fcUrl in fcUrls) {
                        try {
                            val fcReq = Request.Builder()
                                .url(fcUrl)
                                .header("Cache-Control", "no-cache, no-store, must-revalidate")
                                .header("Pragma", "no-cache")
                                .build()
                            val parsed = liveHttpClient.newCall(fcReq).executeLines { lines ->
                                parseM3uPlaylist(lines, M3uParseMode.STANDARD)
                                    .filter(::isLiveEventChannel)
                                    .map { it.copy(category = "Fancode", isJioTv = false) }
                            }
                            if (!parsed.isNullOrEmpty()) {
                                fcList = parsed
                                break
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                    fcList
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }

            val sonyDeferred = async {
                try {
                    val timestamp = System.currentTimeMillis()
                    val sonyUrl =
                        "https://raw.githubusercontent.com/sportlive18/Sonyliv-Playlist-Autoupdate/main/sony.m3u?t=$timestamp"
                    val sonyReq = Request.Builder()
                        .url(sonyUrl)
                        .header("Cache-Control", "no-cache, no-store, must-revalidate")
                        .header("Pragma", "no-cache")
                        .build()
                    liveHttpClient.newCall(sonyReq).executeLines { lines ->
                        parseM3uPlaylist(lines, M3uParseMode.STANDARD).map { ch ->
                            val mappedLogo = ch.logo?.takeIf { it.isNotBlank() } ?: getSonyChannelLogo(ch.name)
                            ch.copy(category = "Sony LIV", logo = mappedLogo, isJioTv = false)
                        }
                    } ?: emptyList()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }

            val sunxtDeferred = async {
                try {
                    val timestamp = System.currentTimeMillis()
                    val sunUrl =
                        "https://raw.githubusercontent.com/alexandermail371/cricfytv/refs/heads/main/sunxt.m3u?t=$timestamp"
                    val sunReq = Request.Builder()
                        .url(sunUrl)
                        .header("Cache-Control", "no-cache, no-store, must-revalidate")
                        .header("Pragma", "no-cache")
                        .build()
                    liveHttpClient.newCall(sunReq).executeLines { lines ->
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
                val parts = listOf(
                    async { fetchIndiaPlaylist(listOf("https://raw.githubusercontent.com/srhady/willow-event/refs/heads/main/primevideo_sports.m3u"), "Cricket Live") },
                    async { fetchIndiaPlaylist(listOf("https://raw.githubusercontent.com/srhady/willow-event/refs/heads/main/live_sports.m3u"), "Cricket Live") },
                    async { fetchIndiaPlaylist(listOf("https://raw.githubusercontent.com/abusaeeidx/CricHd-playlists-Auto-Update-permanent/refs/heads/main/ALL.m3u"), "Cricket Live") }
                )
                parts.flatMap { it.await() }
                    .filter(::isLiveEventChannel)
                    .distinctBy { it.name.lowercase() to it.streamUrl }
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
                (w + d).distinctBy { it.name.lowercase() to it.streamUrl }
            }

            val lgtvDeferred = async {
                fetchIndiaPlaylist(
                    listOf("https://raw.githubusercontent.com/himanshu-temp/m3u/main/lgtv.m3u"),
                    "LG TV"
                )
            }

            val ordered = listOf(
                sonyDeferred, fancodeDeferred, cricketDeferred, sunxtDeferred,
                dishtvDeferred, wavesDeferred, lgtvDeferred, jioDeferred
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
                    "https://tv-api.isplay.my.id/api/v1/playlist.m3u",
                    "https://raw.githubusercontent.com/dhasap/dhanytv/main/dhanytv.m3u"
                )
                for (u in urls) {
                    try {
                        val req = Request.Builder().url(u).header("User-Agent", "Mozilla/5.0").build()
                        val parsed = liveHttpClient.newCall(req).executeLines { lines ->
                            parseM3uPlaylist(lines, M3uParseMode.ANYFILM)
                        }
                        if (!parsed.isNullOrEmpty()) return@async parsed
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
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
            combined.distinctBy { it.name.lowercase() to it.streamUrl }
        }
        else -> {
            val countryParam = selectedCountryCode.lowercase()
            val url = "https://iptv-org.github.io/iptv/countries/$countryParam.m3u"
            val req = Request.Builder().url(url).build()
            val parsed = liveHttpClient.newCall(req).executeLines { lines ->
                parseM3uPlaylist(lines, M3uParseMode.STANDARD).distinctBy { it.id to it.name }
            } ?: throw Exception("No playlist available for $selectedCountryName")
            parsed
        }
    }
}
