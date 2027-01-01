package com.moviebox.tv.backend.providers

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
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Exact Kotlin port of `main`'s `anifam.rs`.
 */
class AniFamProvider : BackendProvider {
    override val label: String = "AniFam"
    override val key: String = "anifam"

    companion object {
        private const val SITE = "https://anifam.net"
        private val HOME_ROWS = listOf(
            "spotlight", "trending", "latest", "new_releases",
            "top_airing", "most_popular", "completed", "top_movies"
        )
    }

    private fun call(
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: JSONObject? = null
    ): JSONObject? {
        val qStr = if (query.isEmpty()) "" else {
            "?" + query.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
        }
        val reqBuilder = Request.Builder()
            .url("$SITE/api/v1/app/$path$qStr")
            .header("Accept", "application/json")
            .header("User-Agent", "okhttp/4.12.0")
            .header("x-app-version", "20")
            .header("x-app-platform", "android")

        if (body != null) {
            reqBuilder.post(body.toString().toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
        } else {
            reqBuilder.get()
        }
        return runCatching {
            NetworkModule.sharedClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val text = resp.body?.string().orEmpty().trim()
                if (text.startsWith("{")) JSONObject(text) else null
            }
        }.getOrNull()
    }

    private fun absolute(path: String): String =
        if (path.startsWith("http", true)) path else "$SITE/${path.trimStart('/')}"

    private fun titleOf(o: JSONObject): String =
        listOf("title", "name", "title_romaji", "title_jp")
            .map { o.optString(it, "").trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()

    private fun isMovie(o: JSONObject): Boolean =
        o.optString("type", "").equals("movie", ignoreCase = true)

    private fun collect(arr: JSONArray?, out: MutableList<ProviderCatalogItem>, seen: MutableSet<String>) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optLong("id", 0L).takeIf { it > 0L }?.toString()
                ?: item.optString("id", "").trim()
            val title = titleOf(item)
            if (id.isEmpty() || title.isEmpty() || !seen.add(id)) continue
            val poster = item.optString("poster", "").trim().takeIf { it.isNotEmpty() }?.let { absolute(it) }
            out.add(
                ProviderCatalogItem(
                    id = id,
                    provider = label,
                    title = title,
                    series = !isMovie(item),
                    image = MetadataParser.upgradePosterUrl(poster)
                )
            )
        }
    }

    private fun fetchEpisodes(animeId: String): List<Pair<Int, Long>> {
        val data = call("anime/$animeId/episodes") ?: return emptyList()
        val arr = data.optJSONArray("data") ?: return emptyList()
        val raw = mutableListOf<Pair<Double, Long>>()
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val eid = e.optLong("id", 0L)
            if (eid <= 0L) continue
            val num = e.optDouble("number", (i + 1).toDouble())
            raw.add(num to eid)
        }
        raw.sortBy { it.first }
        val out = mutableListOf<Pair<Int, Long>>()
        val seenEp = HashSet<Int>()
        for ((num, eid) in raw) {
            val epInt = num.toInt().coerceAtLeast(1)
            if (seenEp.add(epInt)) out.add(epInt to eid)
        }
        return out
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()
        if (page <= 1) {
            val data = call("home") ?: return emptyList()
            for (row in HOME_ROWS) collect(data.optJSONArray(row), out, seen)
        } else {
            val data = call("browse", listOf("page" to (page - 1).toString())) ?: return emptyList()
            collect(data.optJSONArray("data"), out, seen)
        }
        return out
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val data = call("search", listOf("q" to q, "page" to page.coerceAtLeast(1).toString())) ?: return emptyList()
        val out = mutableListOf<ProviderCatalogItem>()
        collect(data.optJSONArray("data"), out, HashSet())
        return out
    }

    override fun details(subjectId: String): ProviderDetails {
        val item = call("anime/$subjectId")
            ?: return ProviderDetails(id = subjectId, provider = label, title = "AniFam #$subjectId")
        val movie = isMovie(item)
        val seasons = if (!movie) {
            val eps = fetchEpisodes(subjectId).map { it.first }
            listOf(ProviderSeason(1, eps.ifEmpty { listOf(1) }))
        } else emptyList()
        val genres = mutableListOf<String>()
        item.optJSONArray("genres")?.let { gArr ->
            for (i in 0 until gArr.length()) {
                val n = gArr.optJSONObject(i)?.optString("name", "")?.trim().orEmpty()
                if (n.isNotEmpty()) genres.add(n)
            }
        }
        val score = item.optDouble("score", 0.0).takeIf { it > 0.0 }?.let { "%.1f".format(it) }
        val poster = item.optString("poster", "").trim().takeIf { it.isNotEmpty() }?.let { absolute(it) }
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = titleOf(item).ifBlank { "AniFam" },
            duration = item.optString("duration", "").ifBlank { null },
            rating = score,
            genres = genres,
            description = item.optString("synopsis", "").ifBlank { null },
            image = MetadataParser.upgradePosterUrl(poster),
            series = !movie,
            seasons = seasons
        )
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val eps = fetchEpisodes(details.id)
        val epTarget = episode.coerceAtLeast(1)
        val epId = eps.firstOrNull { it.first == epTarget }?.second ?: eps.firstOrNull()?.second
            ?: return emptyList<ProviderStream>() to emptyList()

        val playPath = "episodes/$epId/play"
        val first = call(playPath, body = JSONObject().put("track", "sub"))
            ?: return emptyList<ProviderStream>() to emptyList()
        val tracks = mutableListOf("sub" to first)
        val tracksArr = first.optJSONArray("tracks")
        var hasDub = false
        if (tracksArr != null) {
            for (i in 0 until tracksArr.length()) {
                if (tracksArr.optString(i).equals("dub", true)) hasDub = true
            }
        }
        if (hasDub) {
            call(playPath, body = JSONObject().put("track", "dub"))?.let { tracks.add("dub" to it) }
        }

        val outStreams = mutableListOf<ProviderStream>()
        val outSubs = mutableListOf<ProviderSubtitle>()

        for ((track, playJson) in tracks) {
            val sources = playJson.optJSONArray("sources") ?: continue
            val limit = minOf(sources.length(), 4)
            for (i in 0 until limit) {
                var src = sources.optJSONObject(i) ?: continue
                if (src.optString("url", "").isBlank()) {
                    val serverId = src.optLong("server_id", 0L)
                    if (serverId <= 0L) continue
                    src = call(
                        "episodes/$epId/resolve",
                        body = JSONObject().put("server_id", serverId).put("track", track)
                    ) ?: continue
                }
                val kind = src.optString("kind", "").lowercase()
                if (kind.contains("embed") || kind.contains("iframe")) continue
                val rawUrl = src.optString("url", "").trim()
                if (rawUrl.isEmpty()) continue
                val url = absolute(rawUrl)

                val headers = mutableListOf<Pair<String, String>>()
                src.optJSONObject("media_headers")?.let { mh ->
                    val keys = mh.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = mh.optString(k)
                        if (v.isNotBlank()) headers.add(k to v)
                    }
                }
                if (headers.isEmpty()) headers.add("Referer" to "$SITE/")

                var chosenSubUrl: String? = null
                src.optJSONArray("subtitles")?.let { subsArr ->
                    for (j in 0 until subsArr.length()) {
                        val s = subsArr.optJSONObject(j) ?: continue
                        val sUrl = s.optString("url", "").trim()
                        if (sUrl.isEmpty()) continue
                        val absSub = absolute(sUrl)
                        val sLabel = s.optString("label", s.optString("lang", "English")).ifBlank { "Subtitle" }
                        outSubs.add(ProviderSubtitle(sLabel, absSub))
                        if (chosenSubUrl == null && (s.optBoolean("default", false) || sLabel.startsWith("en", true))) {
                            chosenSubUrl = absSub
                        }
                    }
                }

                var maxHeight = 0
                src.optJSONArray("qualities")?.let { qArr ->
                    for (j in 0 until qArr.length()) {
                        val h = qArr.optJSONObject(j)?.optInt("height", 0) ?: 0
                        if (h > maxHeight) maxHeight = h
                    }
                }
                val serverName = src.optString("server", "Server").ifBlank { "Server" }
                val trackLabel = track.uppercase()
                outStreams.add(
                    ProviderStream(
                        url = url,
                        server = "$serverName $trackLabel",
                        addon = "AniFam",
                        filename = "AniFam $serverName $trackLabel",
                        resolution = maxHeight,
                        language = trackLabel,
                        headers = headers,
                        subtitleUrl = chosenSubUrl
                    )
                )
            }
        }
        return outStreams to outSubs.distinctBy { it.url }
    }
}
