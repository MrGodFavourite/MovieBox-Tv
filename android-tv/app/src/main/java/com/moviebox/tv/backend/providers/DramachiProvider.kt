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
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Dramachi provider matching `main`'s `dramachi/models.rs` and `dramachi/client.rs`:
 * - Homepage: merges parallel searches for ["love", "the", "my"], sorted newest first
 * - Search: `https://api.nodeobjects.com/?interface=search&q=...&filter=all&page=...`
 * - Details: `https://api.nodeobjects.com/?interface=title_v2&id=...` -> `{ album: [...], seasons: { key: { season_name, versions: [...] } } }`
 * - Episodes: `https://api.nodeobjects.com/?interface=eplist&season=...&id=...`
 * - Stream: `https://api.nodeobjects.com/?interface=getFile&fid=...&findex=...` -> `https://{host}/cdn/{url}`
 */
class DramachiProvider : BackendProvider {
    override val label: String = "Dramachi"
    override val key: String = "dramachi"

    companion object {
        private const val API_BASE = "https://api.nodeobjects.com/"
        private const val THUMB_BASE = "https://static.nodeobjects.com/thumbnail/"
        private val HOME_QUERIES = listOf("love", "the", "my")
        private val EP_NUM_REGEX = Regex("""(?i)(?:(?<![a-z])(?:episode|ep\.?|e)|(?<=\d)e)[\s._-]*(\d{1,4})""")
        private val LEADING_NUM_REGEX = Regex("""(\d+)""")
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
        val safePage = page.coerceAtLeast(1)
        val pool = Executors.newFixedThreadPool(HOME_QUERIES.size)
        val merged = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()
        try {
            val futures = HOME_QUERIES.map { q ->
                pool.submit<List<ProviderCatalogItem>> { search(q, safePage) }
            }
            for (f in futures) {
                val items = runCatching { f.get(15, TimeUnit.SECONDS) }.getOrDefault(emptyList())
                for (item in items) {
                    if (seen.add(item.id)) merged.add(item)
                }
            }
        } finally {
            pool.shutdownNow()
        }
        return merged.sortedByDescending { it.year }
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

    private fun parseEpisodeNum(fTitle: String, fallback: Int): Int {
        return EP_NUM_REGEX.find(fTitle)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 } ?: fallback
    }

    override fun details(subjectId: String): ProviderDetails {
        val baseId = subjectId.substringBefore("::")
        val json = fetchJson("${API_BASE}?interface=title_v2&id=${enc(baseId)}")
            ?: return ProviderDetails(id = subjectId, provider = label, title = "Dramachi #$baseId")

        val album = json.optJSONArray("album")?.optJSONObject(0)
        val title = album?.optString("title", "")?.trim().orEmpty()
            .ifBlank { json.optString("title", "Dramachi #$baseId") }
        val rawThumb = album?.optString("thumb", "")?.trim().orEmpty()
            .ifBlank { json.optString("thumb", "").trim() }
        val thumb = rawThumb.takeIf { it.isNotEmpty() }?.let {
            if (it.startsWith("http", true)) it else "$THUMB_BASE$it"
        }
        val desc = album?.optString("storyline", "")?.trim()?.ifBlank { null }
            ?: json.optString("overview", json.optString("description", "")).ifBlank { null }
        val year = MetadataParser.extractYear(
            album?.optString("year", "").orEmpty().ifBlank { json.optString("year", "") }
        ).ifBlank { null }
        val genres = album?.optString("genres", "")
            ?.split(',', '/', '|')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val contentType = album?.optString("content", "").orEmpty()
        val isMovieContent = contentType.equals("movie", true) || contentType.equals("movies", true)

        val dubs = mutableListOf<ProviderDub>()
        val seasons = mutableListOf<ProviderSeason>()
        val seasonsObj = json.optJSONObject("seasons") ?: json.optJSONObject("rips")
        if (seasonsObj != null) {
            val seasonKeys = mutableListOf<String>()
            val keyIter = seasonsObj.keys()
            while (keyIter.hasNext()) seasonKeys.add(keyIter.next())
            seasonKeys.sortBy { LEADING_NUM_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE }

            var seIdx = 1
            for (seKey in seasonKeys) {
                val groupObj = seasonsObj.optJSONObject(seKey)
                val seasonName = groupObj?.optString("season_name", seKey)?.trim()?.ifBlank { seKey } ?: seKey
                val seNum = LEADING_NUM_REGEX.find(seasonName)?.groupValues?.get(1)?.toIntOrNull()
                    ?: LEADING_NUM_REGEX.find(seKey)?.groupValues?.get(1)?.toIntOrNull()
                    ?: seIdx
                val versions = groupObj?.optJSONArray("versions") ?: seasonsObj.optJSONArray(seKey)
                val epNums = sortedSetOf<Int>()
                if (versions != null) {
                    for (i in 0 until versions.length()) {
                        val v = versions.optJSONObject(i) ?: continue
                        val rip = v.optString("rip", "").trim()
                        val vName = v.optString("version_name", v.optString("name", rip)).trim()
                        if (rip.isNotEmpty()) {
                            dubs.add(ProviderDub("S$seNum · $seasonName · $vName", "$baseId::$rip"))
                            if (epNums.isEmpty()) {
                                val eps = fetchEpisodes(baseId, rip)
                                eps.forEachIndexed { idx, ep ->
                                    val ft = ep.optString("f_title", ep.optString("title", ""))
                                    epNums.add(parseEpisodeNum(ft, idx + 1))
                                }
                            }
                        }
                    }
                }
                if (epNums.isNotEmpty()) {
                    seasons.add(ProviderSeason(seNum, epNums.toList()))
                } else {
                    seasons.add(ProviderSeason(seNum, listOf(1)))
                }
                seIdx++
            }
        }
        val isSeries = !isMovieContent && (seasons.size > 1 || (seasons.firstOrNull()?.episodes?.size ?: 0) > 1)
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = title,
            year = year,
            genres = genres,
            description = desc,
            image = MetadataParser.upgradePosterUrl(thumb),
            series = isSeries,
            seasons = if (isSeries) seasons else emptyList(),
            dubs = dubs
        )
    }

    private fun fetchEpisodes(titleId: String, rip: String): List<JSONObject> {
        val json = fetchJson("${API_BASE}?interface=eplist&season=${enc(rip)}&id=${enc(titleId)}") ?: return emptyList()
        val arr = json.optJSONArray("episode_list") ?: json.optJSONArray("episodeList") ?: return emptyList()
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
        val pickedRip = details.id.substringAfter("::", "")
        // A version picked for another season must not override the selected season.
        val pickedFits = season <= 0 || details.dubs.none {
            it.subjectId == details.id && !it.label.startsWith("S$season ")
        }
        val explicitRip = if (pickedFits) pickedRip else ""
        val candidateRips = if (explicitRip.isNotEmpty()) {
            listOf(explicitRip)
        } else {
            val seasonMatched = if (details.series && season > 0) {
                details.dubs.filter { d ->
                    d.label.startsWith("S$season ", ignoreCase = true) ||
                        LEADING_NUM_REGEX.find(d.label)?.groupValues?.get(1)?.toIntOrNull() == season
                }
            } else {
                details.dubs
            }
            val chosen = seasonMatched.ifEmpty { details.dubs }
            chosen.map { it.subjectId.substringAfter("::", "") }.filter { it.isNotEmpty() }.distinct().take(4)
        }
        if (candidateRips.isEmpty()) return emptyList<ProviderStream>() to emptyList()

        val out = mutableListOf<ProviderStream>()
        val seenUrls = HashSet<String>()
        val targetEp = episode.coerceAtLeast(1)

        for (rip in candidateRips) {
            val eps = fetchEpisodes(baseId, rip)
            if (eps.isEmpty()) continue
            val matched = eps.filterIndexed { idx, ep ->
                val ft = ep.optString("f_title", ep.optString("title", ""))
                parseEpisodeNum(ft, idx + 1) == targetEp
            }.ifEmpty {
                val numbered = eps.any { ep ->
                    EP_NUM_REGEX.containsMatchIn(ep.optString("f_title", ep.optString("title", "")))
                }
                if (numbered) emptyList() else listOfNotNull(eps.getOrNull(targetEp - 1))
            }
            for (epObj in matched.take(3)) {
                val fid = epObj.optString("fid", epObj.optString("id", "")).trim()
                val disk = epObj.optString("disk", epObj.optString("findex", "0")).trim()
                if (fid.isEmpty()) continue
                val fileJson = fetchJson("${API_BASE}?interface=getFile&fid=${enc(fid)}&findex=${enc(disk)}") ?: continue
                val host = fileJson.optJSONObject("hostInfo")?.optString("host", "")?.trim().orEmpty()
                val fileInfo = fileJson.optJSONArray("fileInfo")?.optJSONObject(0)
                val rawUrl = fileInfo?.optString("url", "")?.trim().orEmpty()
                if (host.isEmpty() || rawUrl.isEmpty()) continue

                val streamUrl = "https://${host.trimEnd('/')}/cdn/${rawUrl.trimStart('/')}"
                if (!seenUrls.add(streamUrl)) continue
                val filename = fileInfo?.optString("filename", "")?.trim().orEmpty()
                    .ifBlank { fileInfo?.optString("f_title", "")?.trim().orEmpty() }
                    .ifBlank { epObj.optString("f_title", "$fid.mkv").trim() }
                val badges = MetadataParser.parseBadges("$filename ${epObj.optString("quality", "")}")
                val sizeBytes = MetadataParser.parseSizeBytes(
                    fileInfo?.optString("size", "").orEmpty().ifBlank { epObj.optString("size", "") }
                )
                out.add(
                    ProviderStream(
                        url = streamUrl,
                        server = "Dramachi · ${rip.uppercase(Locale.US)}",
                        addon = "Dramachi",
                        filename = filename,
                        resolution = badges.resolution,
                        codec = badges.codec,
                        source = badges.source,
                        hdr = badges.hdr,
                        language = badges.language,
                        sizeBytes = sizeBytes
                    )
                )
            }
        }
        return out.sortedByDescending { it.resolution } to emptyList()
    }
}
