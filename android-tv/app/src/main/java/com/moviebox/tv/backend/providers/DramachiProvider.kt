package com.moviebox.tv.backend.providers

import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.MetadataParser
import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderDub
import com.moviebox.tv.backend.ProviderSeason
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Dramachi provider ported from `main`'s `dramachi/client.rs`:
 * - Search: `https://api.nodeobjects.com/?interface=search&q=...&filter=all&page=...`
 * - Details: `https://api.nodeobjects.com/?interface=title_v2&id=...`
 * - Episodes: `https://api.nodeobjects.com/?interface=eplist&season=...&id=...`
 * - Stream: `https://api.nodeobjects.com/?interface=getFile&fid=...&findex=...` -> `https://{host}/cdn/{url}`
 */
class DramachiProvider : BackendProvider {
    override val label: String = "Dramachi"
    override val key: String = "dramachi"

    companion object {
        private const val API_BASE = "https://api.nodeobjects.com/"
        private const val THUMB_BASE = "https://static.nodeobjects.com/thumbnail/"
        private val HOME_QUERIES = listOf("a", "love", "king")
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun fetchJson(url: String): JSONObject? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "okhttp/4.12.0")
            .header("Accept", "application/json")
            .build()
        return runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val text = resp.body?.string().orEmpty().trim()
                if (text.startsWith("{")) JSONObject(text) else null
            }
        }.getOrNull()
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()
        val q = HOME_QUERIES[(page - 1).coerceAtLeast(0) % HOME_QUERIES.size]
        for (item in search(q, page)) {
            if (seen.add(item.id)) out.add(item)
        }
        return out
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val json = fetchJson("${API_BASE}?interface=search&q=${enc(q)}&filter=all&page=${page.coerceAtLeast(1)}")
            ?: return emptyList()
        val arr = json.optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<ProviderCatalogItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            val title = o.optString("title", "").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            val content = o.optString("content", "")
            val isMovie = content.equals("movie", true) || content.equals("movies", true)
            val thumb = o.optString("thumb", "").trim().takeIf { it.isNotEmpty() }?.let { "$THUMB_BASE$it" }
            out.add(
                ProviderCatalogItem(
                    id = id,
                    provider = label,
                    title = title,
                    year = MetadataParser.extractYear(o.optString("year", "")),
                    series = !isMovie,
                    image = MetadataParser.upgradePosterUrl(thumb)
                )
            )
        }
        return out
    }

    override fun details(subjectId: String): ProviderDetails {
        val baseId = subjectId.substringBefore("::")
        val json = fetchJson("${API_BASE}?interface=title_v2&id=${enc(baseId)}")
            ?: return ProviderDetails(id = subjectId, provider = label, title = "Dramachi #$baseId")

        val title = json.optString("title", "Dramachi #$baseId")
        val thumb = json.optString("thumb", "").trim().takeIf { it.isNotEmpty() }?.let { "$THUMB_BASE$it" }
        val desc = json.optString("overview", json.optString("description", "")).ifBlank { null }
        val year = MetadataParser.extractYear(json.optString("year", "")).ifBlank { null }

        val dubs = mutableListOf<ProviderDub>()
        val seasons = mutableListOf<ProviderSeason>()
        val ripObj = json.optJSONObject("seasons") ?: json.optJSONObject("rips")
        if (ripObj != null) {
            val keys = ripObj.keys()
            var seIdx = 1
            while (keys.hasNext()) {
                val seKey = keys.next()
                val seNum = Regex("""(\d+)""").find(seKey)?.groupValues?.get(1)?.toIntOrNull() ?: seIdx
                val versions = ripObj.optJSONArray(seKey)
                var epCount = 1
                if (versions != null) {
                    for (i in 0 until versions.length()) {
                        val v = versions.optJSONObject(i) ?: continue
                        val rip = v.optString("rip", "").trim()
                        val vName = v.optString("version_name", v.optString("name", rip)).trim()
                        if (rip.isNotEmpty()) {
                            dubs.add(ProviderDub("$seKey: $vName", "$baseId::$rip"))
                            if (i == 0) {
                                val eps = fetchEpisodes(baseId, rip)
                                epCount = eps.size.coerceAtLeast(1)
                            }
                        }
                    }
                }
                seasons.add(ProviderSeason(seNum, (1..epCount).toList()))
                seIdx++
            }
        }
        val isSeries = seasons.isNotEmpty()
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = title,
            year = year,
            description = desc,
            image = MetadataParser.upgradePosterUrl(thumb),
            series = isSeries,
            seasons = seasons,
            dubs = dubs
        )
    }

    private fun fetchEpisodes(titleId: String, rip: String): List<JSONObject> {
        val json = fetchJson("${API_BASE}?interface=eplist&season=${enc(rip)}&id=${enc(titleId)}") ?: return emptyList()
        val arr = json.optJSONArray("episodeList") ?: json.optJSONArray("episode_list") ?: return emptyList()
        val out = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        return out
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val baseId = details.id.substringBefore("::")
        val targetRip = details.id.substringAfter("::", "")
            .ifBlank { details.dubs.firstOrNull()?.subjectId?.substringAfter("::", "") ?: "" }
        if (targetRip.isEmpty()) return emptyList<ProviderStream>() to emptyList()

        val eps = fetchEpisodes(baseId, targetRip)
        val idx = (episode.coerceAtLeast(1) - 1).coerceIn(0, (eps.size - 1).coerceAtLeast(0))
        val epObj = eps.getOrNull(idx) ?: return emptyList<ProviderStream>() to emptyList()
        val fid = epObj.optString("fid", epObj.optString("id", "")).trim()
        val disk = epObj.optString("disk", epObj.optString("findex", "0")).trim()
        if (fid.isEmpty()) return emptyList<ProviderStream>() to emptyList()

        val fileJson = fetchJson("${API_BASE}?interface=getFile&fid=${enc(fid)}&findex=${enc(disk)}")
            ?: return emptyList<ProviderStream>() to emptyList()
        val host = fileJson.optJSONObject("hostInfo")?.optString("host", "")?.trim().orEmpty()
        val fileInfo = fileJson.optJSONArray("fileInfo")?.optJSONObject(0)
        val rawUrl = fileInfo?.optString("url", "")?.trim().orEmpty()
        if (host.isEmpty() || rawUrl.isEmpty()) return emptyList<ProviderStream>() to emptyList()

        val filename = fileInfo?.optString("filename", fileInfo.optString("fTitle", "$fid.mkv"))
            .orEmpty().ifBlank { "$fid.mkv" }
        val streamUrl = "https://${host.trimEnd('/')}/cdn/${rawUrl.trimStart('/')}"
        val badges = MetadataParser.parseBadges(filename)
        return listOf(
            ProviderStream(
                url = streamUrl,
                server = "Dramachi · $filename",
                addon = "Dramachi",
                filename = filename,
                resolution = badges.resolution,
                codec = badges.codec,
                source = badges.source,
                hdr = badges.hdr,
                language = badges.language
            )
        ) to emptyList()
    }
}
