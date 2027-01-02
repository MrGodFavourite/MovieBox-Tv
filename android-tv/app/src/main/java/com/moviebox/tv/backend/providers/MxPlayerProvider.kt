package com.moviebox.tv.backend.providers

/*
 * MX Player provider. Ported from AnyFilm (MIT License, Copyright (c) 2026 solo12345689).
 */

import java.net.URLDecoder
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
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class MxPlayerProvider : BackendProvider {
    override val label: String = "MX Player"
    override val key: String = "mxplayer"

    companion object {
        private const val API = "https://api.mxplayer.in/v1/web"
        private const val CDN = "https://d3sgzbosmwirao.cloudfront.net"
        private const val SITE = "https://www.mxplayer.in"
        private const val HOME_TAB = "87c3ddc974dcf12294e9412bec44b097"
    }

    private val seenCache = ConcurrentHashMap<String, JSONObject>()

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
        var fallback: String? = null
        for (i in 0 until images.length()) {
            val img = images.optJSONObject(i) ?: continue
            val url = img.optString("url", "").trim()
            if (url.isEmpty()) continue
            if (fallback == null) fallback = url
            if (img.optString("type", "").contains("portrait", true)) {
                return absolute(url)
            }
        }
        return fallback?.let { absolute(it) }
    }

    private fun extractStreamUrl(stream: JSONObject?): String? {
        if (stream == null) return null
        val paths = listOf(
            "hls" to "high", "hls" to "base", "hls" to "main",
            "thirdParty" to "hlsUrl", "altBalaji" to "hlsUrl",
            "dash" to "high", "dash" to "base", "thirdParty" to "dashUrl"
        )
        for ((parent, key) in paths) {
            val u = stream.optJSONObject(parent)?.optString(key, "")?.trim().orEmpty()
            if (u.isNotEmpty()) return absolute(u)
        }
        val mxHls = stream.optJSONObject("mxplay")?.optJSONObject("hls")?.optString("high", "")?.trim().orEmpty()
        if (mxHls.isNotEmpty()) return absolute(mxHls)
        return null
    }

    private fun call(path: String, query: List<Pair<String, String>>, post: Boolean = false): JSONObject? {
        val params = mutableListOf(
            "device-density" to "2",
            "platform" to "com.mxplay.desktop",
            "content-languages" to "hi,en",
            "kids-mode-enabled" to "false",
            "userid" to "8f1c2a4e-5b7d-4c9a-9e31-2d6f0a7b4c15"
        )
        params.addAll(query)
        val qStr = params.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val reqBuilder = Request.Builder()
            .url("$API$path?$qStr")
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

    private fun isShow(kind: String): Boolean = kind == "tvshow" || kind == "season"

    private fun catalog(items: List<JSONObject>): List<ProviderCatalogItem> {
        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()
        for (item in items) {
            val id = item.optString("id", "").trim()
            val title = item.optString("title", "").trim()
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
                    series = isShow(kind),
                    image = MetadataParser.upgradePosterUrl(img)
                )
            )
        }
        return out
    }

    private fun fetchSeasons(kind: String, id: String): List<Pair<Int, String>> {
        if (kind == "season") return listOf(1 to id)
        val data = call("/detail/tab/tvshowseasons", listOf("type" to "tvshow", "id" to id)) ?: return emptyList()
        val arr = data.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<Pair<Int, String>>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val sid = s.optString("id", "").trim()
            if (sid.isEmpty()) continue
            val num = s.optInt("seasonNo", i + 1).coerceAtLeast(1)
            out.add(num to sid)
        }
        out.sortBy { it.first }
        return out
    }

    private fun fetchEpisodes(seasonId: String): List<JSONObject> {
        val all = mutableListOf<JSONObject>()
        var next = ""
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
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { all.add(it) }
            val nextTok = page.optString("next", "").trim()
            if (nextTok.isEmpty() || nextTok == next) break
            next = nextTok
        }
        return all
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
                    if (t == "movie" || t == "tvshow" || t == "season") items.add(it)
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
        val item = seenCache[subjectId] ?: call("/detail/video", listOf("type" to kind, "id" to id))
            ?: return ProviderDetails(id = subjectId, provider = label, title = "MX Player", series = isShow(kind))

        val seasons = mutableListOf<ProviderSeason>()
        if (isShow(kind)) {
            for ((seNum, seId) in fetchSeasons(kind, id)) {
                val eps = fetchEpisodes(seId).mapIndexed { i, e ->
                    e.optInt("episodeNo", 0).takeIf { it > 0 } ?: (i + 1)
                }
                seasons.add(ProviderSeason(seNum, eps.ifEmpty { listOf(1) }))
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
            series = isShow(kind),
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

        val video: JSONObject = if (isShow(kind)) {
            val seList = fetchSeasons(kind, id)
            val seId = seList.firstOrNull { it.first == season.coerceAtLeast(1) }?.second
                ?: return emptyList<ProviderStream>() to emptyList()
            val eps = fetchEpisodes(seId)
            val epNum = episode.coerceAtLeast(1)
            eps.withIndex().firstOrNull { (i, e) ->
                (e.optInt("episodeNo", 0).takeIf { it > 0 } ?: (i + 1)) == epNum
            }?.value ?: return emptyList<ProviderStream>() to emptyList()
        } else {
            call("/detail/video", listOf("type" to kind, "id" to id)) ?: return emptyList<ProviderStream>() to emptyList()
        }

        var url = extractStreamUrl(video.optJSONObject("stream"))
        if (url == null) {
            val vt = video.optString("type", "").trim()
            val vi = video.optString("id", "").trim()
            if (vt.isNotEmpty() && vi.isNotEmpty()) {
                val full = call("/detail/video", listOf("type" to vt, "id" to vi))
                url = extractStreamUrl(full?.optJSONObject("stream"))
            }
        }
        if (url == null) return emptyList<ProviderStream>() to emptyList()

        return listOf(
            ProviderStream(
                url = url,
                server = "MX Player CDN",
                addon = "MX Player",
                filename = "MX Player Auto",
                headers = listOf("Referer" to "$SITE/")
            )
        ) to emptyList()
    }
}
