package com.moviebox.tv.backend.providers

/*
 * MX Player provider. Ported from AnyFilm (MIT License, Copyright (c) 2026 solo12345689)
 * and aligned with MxPlayerNetworkClient season/SEO resolution.
 */

import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.MetadataParser
import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderSeason
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class MxPlayerProvider : BackendProvider {
    override val label: String = "MX Player"
    override val key: String = "mxplayer"

    companion object {
        private const val API = "https://api.mxplayer.in/v1/web"
        private const val SEO_API = "https://seo.mxplayer.in/v1/api/seo"
        private const val CDN = "https://d3sgzbosmwirao.cloudfront.net"
        private const val SITE = "https://www.mxplayer.in"
        private const val HOME_TAB = "87c3ddc974dcf12294e9412bec44b097"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
        private val SEASON_TITLE_RE = Regex("""(?i)(?:season|s)\s*(\d+)""")
        private val ANY_NUM_RE = Regex("""(\d+)""")
        private val HLS_LANG_RE = Regex("""LANGUAGE="([^"]+)"""")
        private val HLS_NAME_RE = Regex("""NAME="([^"]+)"""")
    }

    private val userId: String = UUID.randomUUID().toString()
    private val seenCache = ConcurrentHashMap<String, JSONObject>()
    // showRawId -> (seasonNumber -> seasonId)
    private val showSeasonIdMap = ConcurrentHashMap<String, Map<Int, String>>()
    // "showRawId_S{season}_E{ep}" -> Pair(hlsUrl, dashUrl)
    private val episodeStreamCache = ConcurrentHashMap<String, Pair<String?, String?>>()
    // "showRawId_S{season}_E{ep}" -> Pair(epRawId, epType)
    private val episodeIdCache = ConcurrentHashMap<String, Pair<String, String>>()

    private fun absolute(path: String): String {
        val p = path.trim()
        if (p.startsWith("http", true)) {
            return p.replace("https://isa-1.mxplay.com", CDN)
                .replace("https://isa-2.mxplay.com", CDN)
                .replace("https://qqcdn.mxplay.com", CDN)
        }
        return "$CDN/${p.trimStart('/')}"
    }

    private fun poster(v: JSONObject): String? {
        val images = v.optJSONArray("imageInfo") ?: return null
        var portrait: String? = null
        var fallback: String? = null
        for (i in 0 until images.length()) {
            val img = images.optJSONObject(i) ?: continue
            val url = img.optString("url", "").trim()
            if (url.isEmpty()) continue
            if (fallback == null) fallback = url
            val type = img.optString("type", "").lowercase()
            if (type == "portrait_large") return absolute(url)
            if (portrait == null && (type.contains("portrait") || url.contains("/2x3/"))) {
                portrait = url
            }
        }
        return (portrait ?: fallback)?.let { absolute(it) }
    }

    private fun parseStreamUrls(stream: JSONObject?): Pair<String?, String?> {
        if (stream == null) return null to null
        val hlsObj = stream.optJSONObject("hls")
        val dashObj = stream.optJSONObject("dash")
        val thirdParty = stream.optJSONObject("thirdParty")
        val altBalaji = stream.optJSONObject("altBalaji")
        val mxplay = stream.optJSONObject("mxplay")

        val hls = listOfNotNull(
            hlsObj?.optString("high"),
            hlsObj?.optString("base"),
            hlsObj?.optString("main"),
            thirdParty?.optString("hlsUrl"),
            altBalaji?.optString("hlsUrl"),
            mxplay?.optJSONObject("hls")?.optString("high")
        ).firstOrNull { it.isNotBlank() && it != "null" }?.let { absolute(it) }

        val dash = listOfNotNull(
            dashObj?.optString("high"),
            dashObj?.optString("base"),
            dashObj?.optString("main"),
            thirdParty?.optString("dashUrl"),
            altBalaji?.optString("dashUrl"),
            mxplay?.optJSONObject("dash")?.optString("high")
        ).firstOrNull { it.isNotBlank() && it != "null" }?.let { absolute(it) }

        return hls to dash
    }

    private fun callUrl(fullUrl: String, post: Boolean = false): JSONObject? {
        val reqBuilder = Request.Builder()
            .url(fullUrl)
            .header("User-Agent", UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Referer", "$SITE/")
            .header("Origin", SITE)
        if (post) {
            reqBuilder.post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
        } else {
            reqBuilder.get()
        }
        return runCatching {
            NetworkModule.sharedClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val text = resp.body?.string().orEmpty().trim()
                if (!text.startsWith("{")) return@use null
                val root = JSONObject(text)
                root.optJSONObject("data") ?: root
            }
        }.getOrNull()
    }

    private fun call(path: String, query: List<Pair<String, String>>, post: Boolean = false): JSONObject? {
        val params = mutableListOf(
            "device-density" to "2",
            "platform" to "com.mxplay.desktop",
            "content-languages" to "hi,en",
            "kids-mode-enabled" to "false",
            "userid" to userId
        )
        params.addAll(query)
        val qStr = params.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return callUrl("$API$path?$qStr", post = post)
    }

    private fun callSeo(webUrl: String): JSONObject? {
        val cleanPath = if (webUrl.startsWith("http", true)) {
            runCatching { URI(webUrl).path }.getOrNull() ?: webUrl
        } else webUrl
        val params = listOf(
            "url" to cleanPath,
            "device-density" to "2",
            "userid" to userId,
            "platform" to "com.mxplay.desktop",
            "content-languages" to "hi,en",
            "kids-mode-enabled" to "false"
        )
        val qStr = params.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return callUrl("$SEO_API/get-url-details?$qStr", post = false)
    }

    private fun isShow(kind: String, item: JSONObject? = null): Boolean {
        if (kind in setOf("tvshow", "show", "series", "season")) return true
        if (item == null) return false
        val webUrl = item.optString("webUrl", "")
        return webUrl.contains("/show/", true) ||
            webUrl.contains("/tvshow/", true) ||
            item.optInt("childCount", 0) > 0 ||
            item.optJSONObject("firstVideo") != null
    }

    private fun parseSeasonNumber(sObj: JSONObject, fallbackIndex: Int): Int {
        val direct = sObj.optInt("seasonNo", 0).takeIf { it > 0 }
            ?: sObj.optInt("season_no", 0).takeIf { it > 0 }
            ?: sObj.optInt("sequence", 0).takeIf { it > 0 }
        if (direct != null) return direct

        val title = sObj.optString("title", "").trim()
        val fromTitle = SEASON_TITLE_RE.find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: ANY_NUM_RE.find(title)?.groupValues?.get(1)?.toIntOrNull()
        if (fromTitle != null && fromTitle > 0) return fromTitle

        return fallbackIndex + 1
    }

    private fun catalog(items: List<JSONObject>): List<ProviderCatalogItem> {
        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()
        for (item in items) {
            val id = item.optString("id", "").trim()
            val title = item.optString("title", "").ifBlank { item.optString("name", "") }.trim()
            if (id.isEmpty() || title.isEmpty()) continue
            val kind = item.optString("type", "movie").lowercase()
            val value = "$kind~$id"
            val img = poster(item) ?: continue
            if (!seen.add(value)) continue
            seenCache[value] = item
            out.add(
                ProviderCatalogItem(
                    id = value,
                    provider = label,
                    title = title,
                    year = MetadataParser.extractYear(item.optString("releaseDate", "")),
                    series = isShow(kind, item),
                    image = MetadataParser.upgradePosterUrl(img)
                )
            )
        }
        return out
    }

    private fun fetchSeasons(kind: String, id: String, webUrl: String?): List<Pair<Int, String>> {
        if (kind == "season") {
            showSeasonIdMap[id] = mapOf(1 to id)
            return listOf(1 to id)
        }

        // Check cached season mapping first so details() and streams() always agree
        showSeasonIdMap[id]?.takeIf { it.isNotEmpty() }?.let { cached ->
            return cached.entries.sortedBy { it.key }.map { it.key to it.value }
        }

        val resolved = linkedMapOf<Int, String>()

        fun addSeason(num: Int, sid: String) {
            if (sid.isBlank()) return
            var key = num.coerceAtLeast(1)
            while (resolved.containsKey(key) && resolved[key] != sid) {
                key++
            }
            resolved[key] = sid
        }

        // 1. Primary: official tvshowseasons tab API
        val data = call("/detail/tab/tvshowseasons", listOf("type" to "tvshow", "id" to id))
        val arr = data?.optJSONArray("items")
        if (arr != null && arr.length() > 0) {
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val sid = s.optString("id", "").trim()
                if (sid.isEmpty()) continue
                addSeason(parseSeasonNumber(s, i), sid)
            }
        }

        // 2. Fallback: SEO get-url-details resolver (handles shows where tvshowseasons is empty)
        if (resolved.isEmpty() && !webUrl.isNullOrBlank()) {
            var seoData = callSeo(webUrl)
            var deps = seoData?.optJSONObject("dependencies")
            var seoSeasons = deps?.optJSONArray("seasons")
            if (seoSeasons == null || seoSeasons.length() == 0) {
                val redirect = seoData?.optString("redirect", "").orEmpty()
                if (redirect.contains("/seasons/", true)) {
                    seoData = callSeo(redirect)
                    deps = seoData?.optJSONObject("dependencies")
                    seoSeasons = deps?.optJSONArray("seasons")
                }
            }
            if (seoSeasons != null && seoSeasons.length() > 0) {
                for (i in 0 until seoSeasons.length()) {
                    val s = seoSeasons.optJSONObject(i) ?: continue
                    val sid = s.optString("id", "").trim()
                    if (sid.isEmpty()) continue
                    addSeason(parseSeasonNumber(s, i), sid)
                }
            } else {
                deps?.optJSONObject("season")?.let { single ->
                    val sid = single.optString("id", "").trim()
                    if (sid.isNotEmpty()) addSeason(parseSeasonNumber(single, 0), sid)
                }
            }
        }

        val sorted = resolved.entries.sortedBy { it.key }.map { it.key to it.value }
        if (sorted.isNotEmpty()) {
            showSeasonIdMap[id] = sorted.toMap()
        }
        return sorted
    }

    private fun fetchEpisodes(showId: String, seasonNum: Int, seasonId: String): List<Int> {
        val epNums = mutableListOf<Int>()
        val seenNums = HashSet<Int>()
        var next = ""
        var counter = 0
        for (pageIdx in 0 until 40) {
            val query = mutableListOf("type" to "season", "id" to seasonId, "sortOrder" to "0")
            if (next.isNotBlank()) {
                for (pair in next.split("&")) {
                    val idx = pair.indexOf('=')
                    if (idx > 0) query.add(
                        URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                            URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                    )
                }
            }
            val page = call("/detail/tab/tvshowepisodes", query) ?: break
            val arr = page.optJSONArray("items") ?: break
            if (arr.length() == 0) break
            for (i in 0 until arr.length()) {
                val ep = arr.optJSONObject(i) ?: continue
                counter++
                val epNo = ep.optInt("episodeNo", 0).takeIf { it > 0 }
                    ?: ep.optInt("episode_number", 0).takeIf { it > 0 }
                    ?: ep.optInt("sequence", 0).takeIf { it > 0 }
                    ?: counter
                val key = "${showId}_S${seasonNum}_E${epNo}"
                val epRawId = ep.optString("id", "").trim()
                if (epRawId.isNotEmpty()) {
                    episodeIdCache[key] = epRawId to ep.optString("type", "episode").ifBlank { "episode" }
                }
                val (hls, dash) = parseStreamUrls(ep.optJSONObject("stream"))
                if (hls != null || dash != null) {
                    episodeStreamCache[key] = hls to dash
                }
                if (seenNums.add(epNo)) epNums.add(epNo)
            }
            val nextTok = page.optString("next", "").trim()
            if (nextTok.isEmpty() || nextTok == "null" || nextTok == next) break
            next = nextTok
        }
        epNums.sort()
        return epNums
    }

    private fun parseHlsSubtitles(hlsUrl: String?): List<ProviderSubtitle> {
        if (hlsUrl.isNullOrBlank()) return emptyList()
        return runCatching {
            val req = Request.Builder()
                .url(hlsUrl)
                .header("User-Agent", UA)
                .header("Referer", "$SITE/")
                .build()
            val body = NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            } ?: return emptyList()

            val out = mutableListOf<ProviderSubtitle>()
            val seen = HashSet<String>()
            val uriRegex = Regex("""URI="([^"]+)"""")
            body.lineSequence().forEach { line ->
                if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=SUBTITLES")) {
                    val uri = uriRegex.find(line)?.groupValues?.get(1)?.trim().orEmpty()
                    if (uri.startsWith("http") && seen.add(uri)) {
                        val name = HLS_NAME_RE.find(line)?.groupValues?.get(1)?.trim()
                            ?: HLS_LANG_RE.find(line)?.groupValues?.get(1)?.trim()
                            ?: "Subtitle"
                        out.add(ProviderSubtitle(name, uri))
                    }
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        if (page > 1) return emptyList()
        val data = call("/home/tab/$HOME_TAB", listOf("pageSize" to "50")) ?: return emptyList()
        val items = mutableListOf<JSONObject>()
        data.optJSONArray("sections")?.let { sections ->
            for (i in 0 until sections.length()) {
                val secItems = sections.optJSONObject(i)?.optJSONArray("items") ?: continue
                for (j in 0 until secItems.length()) {
                    val it = secItems.optJSONObject(j) ?: continue
                    val t = it.optString("type", "")
                    if (t == "movie" || t == "tvshow" || t == "season" || t == "show") items.add(it)
                }
            }
        }
        return catalog(items)
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        if (page > 1 || query.isBlank()) return emptyList()
        val data = call("/search/resultv2", listOf("query" to query.trim()), post = true) ?: return emptyList()
        val items = mutableListOf<JSONObject>()
        data.optJSONArray("items")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { items.add(it) }
        }
        data.optJSONArray("sections")?.let { sections ->
            for (i in 0 until sections.length()) {
                val secItems = sections.optJSONObject(i)?.optJSONArray("items") ?: continue
                for (j in 0 until secItems.length()) secItems.optJSONObject(j)?.let { items.add(it) }
            }
        }
        return catalog(items)
    }

    override fun details(subjectId: String): ProviderDetails {
        val parts = subjectId.split("~", limit = 2)
        val kind = if (parts.size == 2) parts[0] else "movie"
        val id = if (parts.size == 2) parts[1] else subjectId
        val item = seenCache[subjectId]
            ?: call("/detail/video", listOf("type" to kind, "id" to id))
            ?: call("/detail/video", listOf("type" to "tvshow", "id" to id))
            ?: return ProviderDetails(id = subjectId, provider = label, title = "MX Player", series = isShow(kind))

        seenCache[subjectId] = item
        val show = isShow(kind, item)
        val webUrl = item.optString("webUrl", "").ifBlank { null }
        val seasons = mutableListOf<ProviderSeason>()
        if (show) {
            val seList = fetchSeasons(kind, id, webUrl)
            for ((seNum, seId) in seList) {
                val eps = fetchEpisodes(id, seNum, seId)
                seasons.add(ProviderSeason(seNum, eps.ifEmpty { listOf(1) }))
            }
            if (seasons.isEmpty()) {
                item.optJSONObject("firstVideo")?.let { fv ->
                    val fvId = fv.optString("id", "").trim()
                    if (fvId.isNotEmpty()) {
                        episodeIdCache["${id}_S1_E1"] = fvId to fv.optString("type", "episode").ifBlank { "episode" }
                    }
                }
                seasons.add(ProviderSeason(1, listOf(1)))
            }
        }
        val genres = mutableListOf<String>()
        item.optJSONArray("genres")?.let { g ->
            for (i in 0 until g.length()) {
                val s = g.optString(i).trim()
                if (s.isNotEmpty()) genres.add(s)
            }
        }
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = item.optString("title", "MX Player"),
            year = MetadataParser.extractYear(item.optString("releaseDate", "")).ifBlank { null },
            genres = genres,
            description = item.optString("description", "").ifBlank { null },
            image = MetadataParser.upgradePosterUrl(poster(item)),
            series = show,
            seasons = seasons
        )
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val parts = details.id.split("~", limit = 2)
        val kind = if (parts.size == 2) parts[0] else "movie"
        val id = if (parts.size == 2) parts[1] else details.id
        val cachedItem = seenCache[details.id]

        var hlsUrl: String? = null
        var dashUrl: String? = null

        if (details.series || isShow(kind, cachedItem)) {
            val seNum = season.coerceAtLeast(1)
            val epNum = episode.coerceAtLeast(1)
            val key = "${id}_S${seNum}_E${epNum}"

            var cachedPair = episodeStreamCache[key]
            if (cachedPair == null) {
                val webUrl = cachedItem?.optString("webUrl", "")?.ifBlank { null }
                val seList = fetchSeasons(kind, id, webUrl)
                val seId = seList.firstOrNull { it.first == seNum }?.second
                if (seId != null) {
                    fetchEpisodes(id, seNum, seId)
                    cachedPair = episodeStreamCache[key]
                }
            }
            hlsUrl = cachedPair?.first
            dashUrl = cachedPair?.second

            if (hlsUrl == null && dashUrl == null) {
                val epPair = episodeIdCache[key]
                if (epPair != null) {
                    val full = call("/detail/video", listOf("type" to epPair.second, "id" to epPair.first))
                    val parsed = parseStreamUrls(full?.optJSONObject("stream"))
                    hlsUrl = parsed.first
                    dashUrl = parsed.second
                }
            }
        } else {
            val cachedParsed = parseStreamUrls(cachedItem?.optJSONObject("stream"))
            hlsUrl = cachedParsed.first
            dashUrl = cachedParsed.second
            if (hlsUrl == null && dashUrl == null) {
                val full = call("/detail/video", listOf("type" to kind, "id" to id))
                    ?: call("/detail/video", listOf("type" to "video", "id" to id))
                val parsed = parseStreamUrls(full?.optJSONObject("stream"))
                hlsUrl = parsed.first
                dashUrl = parsed.second
            }
        }

        val out = mutableListOf<ProviderStream>()
        val headers = listOf("Referer" to "$SITE/", "User-Agent" to UA)
        if (!hlsUrl.isNullOrBlank()) {
            out.add(
                ProviderStream(
                    url = hlsUrl,
                    server = "MX Player · HLS",
                    addon = "MX Player",
                    filename = "MX Player Auto (HLS)",
                    headers = headers
                )
            )
        }
        if (!dashUrl.isNullOrBlank()) {
            out.add(
                ProviderStream(
                    url = dashUrl,
                    server = "MX Player · DASH",
                    addon = "MX Player",
                    filename = "MX Player Auto (DASH)",
                    headers = headers
                )
            )
        }
        val subs = parseHlsSubtitles(hlsUrl)
        return out to subs
    }
}
