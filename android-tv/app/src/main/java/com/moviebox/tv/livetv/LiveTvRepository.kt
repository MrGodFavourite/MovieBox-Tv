package com.moviebox.tv.livetv

import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.core.storage.HttpCacheDao
import com.moviebox.tv.core.storage.HttpCacheEntity
import com.moviebox.tv.core.storage.LiveTvFavoriteDao
import com.moviebox.tv.core.storage.LiveTvFavoriteEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.Request
import org.json.JSONObject

/**
 * Clean Live TV Repository using the single shared OkHttpClient, Room cache & favorites,
 * jsDelivr CDN mirror fallback for GitHub raw URLs, and country-specific cache TTL
 * (90 min for IN_GEO, 6 hours for standard playlists).
 */
class LiveTvRepository(
    private val cacheDao: HttpCacheDao,
    private val favoriteDao: LiveTvFavoriteDao
) {
    companion object {
        private const val TTL_IN_GEO_MS = 90L * 60L * 1000L
        private const val TTL_DEFAULT_MS = 6L * 60L * 60L * 1000L

        private val RAW_GH_REGEX = Regex(
            """^https?://raw\.githubusercontent\.com/([^/]+)/([^/]+)/(?:refs/heads/)?([^/]+)/(.+)$"""
        )

        val COUNTRIES: List<LiveTvCountry> = listOf(
            LiveTvCountry(
                "IN", "India",
                listOf(
                    "https://iptv-org.github.io/iptv/countries/in.m3u",
                    "https://master.ranasufyan5205007.workers.dev/jiotvplus.m3u?token=jiotvplus"
                )
            ),
            LiveTvCountry(
                "IN_GEO", "India (JioTV+)",
                listOf(
                    "https://master.ranasufyan5205007.workers.dev/jiotvplus.m3u?token=jiotvplus",
                    "https://master.ranasufyan5205007.workers.dev/jiotv.m3u?token=jiotv"
                )
            ),
            LiveTvCountry("US", "United States", listOf("https://iptv-org.github.io/iptv/countries/us.m3u")),
            LiveTvCountry("GB", "United Kingdom", listOf("https://iptv-org.github.io/iptv/countries/uk.m3u")),
            LiveTvCountry("CA", "Canada", listOf("https://iptv-org.github.io/iptv/countries/ca.m3u")),
            LiveTvCountry("AU", "Australia", listOf("https://iptv-org.github.io/iptv/countries/au.m3u")),
            LiveTvCountry("DE", "Germany", listOf("https://iptv-org.github.io/iptv/countries/de.m3u")),
            LiveTvCountry("FR", "France", listOf("https://iptv-org.github.io/iptv/countries/fr.m3u")),
            LiveTvCountry("ES", "Spain", listOf("https://iptv-org.github.io/iptv/countries/es.m3u")),
            LiveTvCountry("JP", "Japan", listOf("https://iptv-org.github.io/iptv/countries/jp.m3u")),
            LiveTvCountry("KR", "South Korea", listOf("https://iptv-org.github.io/iptv/countries/kr.m3u")),
            LiveTvCountry("INTL", "International", listOf("https://iptv-org.github.io/iptv/languages/eng.m3u"))
        )

        /** Always use country-specific cache expiry (90m for IN_GEO, 6h otherwise). */
        fun cacheExpiryMsForCountry(countryCode: String): Long =
            if (countryCode.equals("IN_GEO", ignoreCase = true)) TTL_IN_GEO_MS else TTL_DEFAULT_MS

        fun toJsDelivrMirror(url: String): String? {
            val clean = url.substringBefore("?")
            val m = RAW_GH_REGEX.matchEntire(clean) ?: return null
            val (owner, repo, branch, path) = m.destructured
            return "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$path"
        }
    }

    suspend fun loadChannels(countryCode: String, forceRefresh: Boolean = false): List<LiveTvChannel> =
        withContext(Dispatchers.IO) {
            val cacheKey = "livetv_channels:${countryCode.uppercase()}"
            val now = System.currentTimeMillis()
            val ttlMs = cacheExpiryMsForCountry(countryCode)

            if (!forceRefresh) {
                val cached = cacheDao.get(cacheKey)
                if (cached != null && cached.expiresAtMs > now && (now - cached.storedAtMs) < ttlMs) {
                    val decoded = runCatching {
                        NetworkModule.json.decodeFromString<List<LiveTvChannel>>(cached.payload)
                    }.getOrNull()
                    if (!decoded.isNullOrEmpty()) return@withContext decoded
                }
            }

            val country = COUNTRIES.firstOrNull { it.code.equals(countryCode, ignoreCase = true) }
                ?: COUNTRIES.first()

            val allChannels = mutableListOf<LiveTvChannel>()
            val seenIds = HashSet<String>()
            for (playlistUrl in country.playlistUrls) {
                val candidates = listOfNotNull(toJsDelivrMirror(playlistUrl), playlistUrl)
                var fetched: List<LiveTvChannel>? = null
                for (u in candidates) {
                    fetched = fetchAndParseM3u(u, country.code)
                    if (!fetched.isNullOrEmpty()) break
                }
                fetched?.forEach { ch ->
                    if (seenIds.add(ch.id)) allChannels.add(ch)
                }
            }

            if (allChannels.isNotEmpty()) {
                val payload = NetworkModule.json.encodeToString(allChannels)
                cacheDao.put(HttpCacheEntity(cacheKey, payload, now, now + ttlMs))
            }
            allChannels
        }

    suspend fun getFavorites(): List<LiveTvChannel> = favoriteDao.getAll().map { entity ->
        val headers = runCatching {
            val o = JSONObject(entity.headersJson)
            buildMap {
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, o.optString(k))
                }
            }
        }.getOrDefault(emptyMap())
        LiveTvChannel(
            id = entity.channelId,
            name = entity.name,
            logoUrl = entity.logoUrl,
            category = entity.groupTitle.ifBlank { "Favorites" },
            streamUrl = entity.streamUrl,
            countryCode = entity.countryCode,
            headers = headers,
            drmScheme = entity.drmScheme,
            drmLicenseUrl = entity.drmLicenseUrl
        )
    }

    suspend fun toggleFavorite(channel: LiveTvChannel): Boolean {
        return if (favoriteDao.isFavorite(channel.id)) {
            favoriteDao.delete(channel.id)
            false
        } else {
            val hObj = JSONObject()
            for ((k, v) in channel.headers) hObj.put(k, v)
            favoriteDao.upsert(
                LiveTvFavoriteEntity(
                    channelId = channel.id,
                    name = channel.name,
                    logoUrl = channel.logoUrl,
                    streamUrl = channel.streamUrl,
                    groupTitle = channel.category,
                    countryCode = channel.countryCode,
                    headersJson = hObj.toString(),
                    drmScheme = channel.drmScheme,
                    drmLicenseUrl = channel.drmLicenseUrl
                )
            )
            true
        }
    }

    private fun fetchAndParseM3u(url: String, countryCode: String): List<LiveTvChannel>? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            .build()
        return runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                body.charStream().buffered().useLines { lines ->
                    parseM3uLines(lines, countryCode)
                }
            }
        }.getOrNull()
    }

    fun parseM3uLines(lines: Sequence<String>, countryCode: String): List<LiveTvChannel> {
        val result = mutableListOf<LiveTvChannel>()
        var name = ""
        var logo = ""
        var group = "General"
        var tvgId = ""
        var drmScheme = ""
        var drmKeyId = ""
        var drmKey = ""
        var drmLicenseUrl = ""
        val headers = LinkedHashMap<String, String>()

        fun resetPending() {
            name = ""
            logo = ""
            group = "General"
            tvgId = ""
            drmScheme = ""
            drmKeyId = ""
            drmKey = ""
            drmLicenseUrl = ""
            headers.clear()
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    resetPending()
                    tvgId = extractAttr(line, "tvg-id")
                    logo = extractAttr(line, "tvg-logo")
                    group = extractAttr(line, "group-title").ifBlank { "General" }
                    name = line.substringAfterLast(',').trim()
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=", ignoreCase = true) -> {
                    headers["User-Agent"] = line.substringAfter('=').trim()
                }
                line.startsWith("#EXTVLCOPT:http-referrer=", ignoreCase = true) -> {
                    headers["Referer"] = line.substringAfter('=').trim()
                }
                line.startsWith("#EXTHTTP:", ignoreCase = true) -> {
                    runCatching {
                        val obj = JSONObject(line.substringAfter(':').trim())
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            headers[k] = obj.optString(k)
                        }
                    }
                }
                line.startsWith("#KODIPROP:inputstream.adaptive.license_type=", ignoreCase = true) -> {
                    drmScheme = line.substringAfter('=').trim().lowercase()
                }
                line.startsWith("#KODIPROP:inputstream.adaptive.license_key=", ignoreCase = true) -> {
                    val v = line.substringAfter('=').trim()
                    if (v.startsWith("http")) {
                        drmLicenseUrl = v
                    } else if (v.contains(':')) {
                        drmKeyId = v.substringBefore(':').trim()
                        drmKey = v.substringAfter(':').trim()
                    }
                }
                !line.startsWith("#") && (line.startsWith("http://", true) || line.startsWith("https://", true)) -> {
                    val streamPart = line.substringBefore('|').trim()
                    val pipePart = line.substringAfter('|', "")
                    if (pipePart.isNotEmpty()) {
                        for (kv in pipePart.split('&')) {
                            val eq = kv.indexOf('=')
                            if (eq > 0) {
                                headers[kv.substring(0, eq).trim()] = kv.substring(eq + 1).trim()
                            }
                        }
                    }
                    val chName = name.ifBlank { "Channel ${result.size + 1}" }
                    val chId = tvgId.ifBlank { "${countryCode}_${chName.lowercase().hashCode()}" }
                    result.add(
                        LiveTvChannel(
                            id = chId,
                            name = chName,
                            logoUrl = logo,
                            category = group,
                            streamUrl = streamPart,
                            countryCode = countryCode,
                            headers = headers.toMap(),
                            drmScheme = drmScheme,
                            drmKeyId = drmKeyId,
                            drmKey = drmKey,
                            drmLicenseUrl = drmLicenseUrl
                        )
                    )
                    resetPending()
                }
            }
        }
        return result
    }

    private fun extractAttr(line: String, attr: String): String {
        val m = Regex("""$attr="([^"]*)"""", RegexOption.IGNORE_CASE).find(line)
        return m?.groupValues?.get(1)?.trim().orEmpty()
    }
}
