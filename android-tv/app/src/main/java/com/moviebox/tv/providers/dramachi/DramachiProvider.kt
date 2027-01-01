package com.moviebox.tv.providers.dramachi

import com.moviebox.tv.core.model.Episode
import com.moviebox.tv.core.model.HomeRow
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.model.MediaDetails
import com.moviebox.tv.core.model.MediaType
import com.moviebox.tv.core.model.MetadataParser
import com.moviebox.tv.core.model.ProviderKind
import com.moviebox.tv.core.model.Season
import com.moviebox.tv.core.model.StreamSource
import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.providers.MediaProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Dramachi MediaProvider (`https://api.nodeobjects.com/`, thumbnail base `static.nodeobjects.com/thumbnail/`).
 */
class DramachiProvider : MediaProvider {
    override val kind: ProviderKind = ProviderKind.DRAMACHI

    companion object {
        private const val API_BASE = "https://api.nodeobjects.com"
        private const val THUMB_BASE = "https://static.nodeobjects.com/thumbnail/"
    }

    private suspend fun getJson(path: String): String? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$API_BASE$path")
            .header("User-Agent", "okhttp/4.12.0")
            .header("Accept", "application/json")
            .build()
        runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    private fun resolveThumb(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http")) trimmed else "$THUMB_BASE${trimmed.trimStart('/')}"
    }

    private fun parseItemsArray(arr: JSONArray): List<MediaCard> {
        val out = mutableListOf<MediaCard>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val sid = o.optString("id", o.optString("slug", "")).trim()
            val title = o.optString("title", o.optString("name", "")).trim()
            if (sid.isEmpty() || title.isEmpty()) continue
            out.add(
                MediaCard(
                    provider = id,
                    subjectId = sid,
                    title = title,
                    mediaType = if (o.optString("type").equals("movie", true)) MediaType.MOVIE else MediaType.SERIES,
                    year = MetadataParser.extractYear(o.optString("year", o.optString("released", ""))),
                    posterUrl = resolveThumb(o.optString("thumbnail", o.optString("poster", "")))
                )
            )
        }
        return out
    }

    override suspend fun getHomeRows(): List<HomeRow> {
        val raw = getJson("/home") ?: getJson("/dramas?page=1") ?: return emptyList()
        val items = runCatching {
            if (raw.trimStart().startsWith("[")) parseItemsArray(JSONArray(raw))
            else {
                val obj = JSONObject(raw)
                val arr = obj.optJSONArray("data") ?: obj.optJSONArray("items") ?: JSONArray()
                parseItemsArray(arr)
            }
        }.getOrDefault(emptyList())
        return if (items.isNotEmpty()) listOf(HomeRow("dramachi_latest", "Latest on Dramachi", items)) else emptyList()
    }

    override suspend fun search(query: String): List<MediaCard> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        if (enc.isEmpty()) return emptyList()
        val raw = getJson("/search?q=$enc") ?: return emptyList()
        return runCatching {
            if (raw.trimStart().startsWith("[")) parseItemsArray(JSONArray(raw))
            else parseItemsArray(JSONObject(raw).optJSONArray("data") ?: JSONArray())
        }.getOrDefault(emptyList())
    }

    override suspend fun getDetails(subjectId: String, mediaTypeHint: String): MediaDetails {
        val raw = getJson("/drama/$subjectId") ?: return MediaDetails(provider = id, subjectId = subjectId, title = subjectId)
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return MediaDetails(provider = id, subjectId = subjectId, title = subjectId)
        val data = obj.optJSONObject("data") ?: obj
        val epsArr = data.optJSONArray("episodes") ?: JSONArray()
        val eps = mutableListOf<Episode>()
        for (i in 0 until epsArr.length()) {
            val e = epsArr.optJSONObject(i) ?: continue
            val epNum = e.optInt("episode", e.optInt("number", i + 1))
            eps.add(
                Episode(
                    season = 1,
                    episode = epNum,
                    title = e.optString("title", "Episode $epNum"),
                    episodeId = e.optString("id", "$subjectId:$epNum"),
                    streamUrl = e.optString("url", e.optString("streamUrl", ""))
                )
            )
        }
        return MediaDetails(
            provider = id,
            subjectId = subjectId,
            title = data.optString("title", subjectId),
            mediaType = if (eps.size > 1) MediaType.SERIES else MediaType.MOVIE,
            year = MetadataParser.extractYear(data.optString("year", "")),
            overview = data.optString("description", data.optString("synopsis", "")),
            posterUrl = resolveThumb(data.optString("thumbnail", data.optString("poster", ""))),
            seasons = if (eps.isNotEmpty()) listOf(Season(1, "Season 1", eps)) else emptyList()
        )
    }

    override suspend fun getStreams(details: MediaDetails, season: Int, episode: Int): List<StreamSource> {
        val ep = details.seasons.firstOrNull { it.number == season.coerceAtLeast(1) }
            ?.episodes?.firstOrNull { it.episode == episode.coerceAtLeast(1) }
            ?: details.seasons.firstOrNull()?.episodes?.firstOrNull()
        val direct = ep?.streamUrl.orEmpty()
        if (direct.startsWith("http")) {
            val parsed = MetadataParser.parse(direct)
            return listOf(
                StreamSource(
                    id = "dramachi_${direct.hashCode()}",
                    url = direct,
                    title = "${details.title} ${ep?.title.orEmpty()}".trim(),
                    filename = direct.substringAfterLast('/').substringBefore('?'),
                    provider = id,
                    sourceName = "Dramachi",
                    quality = parsed.quality.ifBlank { "720p" },
                    qualityScore = parsed.qualityScore.takeIf { it > 0 } ?: 720,
                    isHls = direct.contains(".m3u8", true),
                    badges = parsed.badges
                )
            )
        }
        return emptyList()
    }
}
