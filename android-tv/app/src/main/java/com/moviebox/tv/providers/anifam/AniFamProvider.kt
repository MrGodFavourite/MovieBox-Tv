package com.moviebox.tv.providers.anifam

import com.moviebox.tv.core.model.Episode
import com.moviebox.tv.core.model.HomeRow
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.model.MediaDetails
import com.moviebox.tv.core.model.MediaType
import com.moviebox.tv.core.model.MetadataParser
import com.moviebox.tv.core.model.ProviderKind
import com.moviebox.tv.core.model.Season
import com.moviebox.tv.core.model.StreamSource
import com.moviebox.tv.core.model.SubtitleTrack
import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.providers.MediaProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * AniFam MediaProvider (`https://anifam.net/api/v1/app/{path}`) with required app headers
 * and subtitle URL extraction.
 */
class AniFamProvider : MediaProvider {
    override val kind: ProviderKind = ProviderKind.ANIFAM

    companion object {
        private const val API_BASE = "https://anifam.net/api/v1/app"
    }

    private suspend fun getJson(path: String): JSONObject? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$API_BASE/$path")
            .header("User-Agent", "okhttp/4.12.0")
            .header("x-app-version", "20")
            .header("x-app-platform", "android")
            .build()
        runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                if (body.startsWith("{")) JSONObject(body) else null
            }
        }.getOrNull()
    }

    private fun parseAnimeArray(arr: JSONArray): List<MediaCard> {
        val out = mutableListOf<MediaCard>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val aid = o.optString("id", o.optString("slug", "")).trim()
            val title = o.optString("title", o.optString("name", "")).trim()
            if (aid.isEmpty() || title.isEmpty()) continue
            out.add(
                MediaCard(
                    provider = id,
                    subjectId = aid,
                    title = title,
                    mediaType = MediaType.SERIES,
                    year = MetadataParser.extractYear(o.optString("year", "")),
                    posterUrl = o.optString("poster", o.optString("image", ""))
                )
            )
        }
        return out
    }

    override suspend fun getHomeRows(): List<HomeRow> {
        val json = getJson("home") ?: return emptyList()
        val data = json.optJSONObject("data") ?: json
        val rows = mutableListOf<HomeRow>()
        for (key in listOf("trending", "recent", "popular")) {
            val arr = data.optJSONArray(key) ?: continue
            val cards = parseAnimeArray(arr)
            if (cards.isNotEmpty()) {
                rows.add(HomeRow("anifam_$key", "AniFam ${key.replaceFirstChar { it.uppercase() }}", cards))
            }
        }
        return rows
    }

    override suspend fun search(query: String): List<MediaCard> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        if (enc.isEmpty()) return emptyList()
        val json = getJson("search?q=$enc") ?: return emptyList()
        val arr = json.optJSONArray("data") ?: json.optJSONArray("results") ?: return emptyList()
        return parseAnimeArray(arr)
    }

    override suspend fun getDetails(subjectId: String, mediaTypeHint: String): MediaDetails {
        val json = getJson("anime/$subjectId") ?: return MediaDetails(provider = id, subjectId = subjectId, title = subjectId)
        val data = json.optJSONObject("data") ?: json
        val epsArr = data.optJSONArray("episodes") ?: JSONArray()
        val eps = mutableListOf<Episode>()
        for (i in 0 until epsArr.length()) {
            val e = epsArr.optJSONObject(i) ?: continue
            val num = e.optInt("number", i + 1)
            eps.add(
                Episode(
                    season = 1,
                    episode = num,
                    title = e.optString("title", "Episode $num"),
                    episodeId = e.optString("id", "$subjectId-$num")
                )
            )
        }
        return MediaDetails(
            provider = id,
            subjectId = subjectId,
            title = data.optString("title", subjectId),
            mediaType = MediaType.SERIES,
            year = MetadataParser.extractYear(data.optString("year", "")),
            overview = data.optString("synopsis", data.optString("description", "")),
            posterUrl = data.optString("poster", data.optString("image", "")),
            seasons = if (eps.isNotEmpty()) listOf(Season(1, "Episodes", eps)) else emptyList()
        )
    }

    override suspend fun getStreams(details: MediaDetails, season: Int, episode: Int): List<StreamSource> {
        val ep = details.seasons.firstOrNull()?.episodes?.firstOrNull { it.episode == episode.coerceAtLeast(1) }
            ?: details.seasons.firstOrNull()?.episodes?.firstOrNull()
            ?: return emptyList()
        val json = getJson("episode/${ep.episodeId}/sources") ?: return emptyList()
        val data = json.optJSONObject("data") ?: json

        val subs = mutableListOf<SubtitleTrack>()
        data.optJSONArray("subtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val url = s.optString("url", s.optString("file", "")).trim()
                if (url.startsWith("http")) {
                    subs.add(SubtitleTrack(s.optString("lang", s.optString("label", "Sub")), url))
                }
            }
        }

        val sources = data.optJSONArray("sources") ?: return emptyList()
        val out = mutableListOf<StreamSource>()
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val url = s.optString("url", "").trim()
            if (!url.startsWith("http")) continue
            val qual = s.optString("quality", "1080p")
            val parsed = MetadataParser.parse("$qual $url")
            out.add(
                StreamSource(
                    id = "anifam_${i}_${url.hashCode()}",
                    url = url,
                    title = "${details.title} E${ep.episode} ($qual)",
                    filename = url.substringAfterLast('/').substringBefore('?'),
                    provider = id,
                    sourceName = "AniFam",
                    quality = parsed.quality.ifBlank { qual },
                    qualityScore = parsed.qualityScore.takeIf { it > 0 } ?: 720,
                    isHls = url.contains(".m3u8", true),
                    headers = mapOf("User-Agent" to "okhttp/4.12.0"),
                    subtitles = subs,
                    badges = parsed.badges
                )
            )
        }
        return out.sortedByDescending { it.qualityScore }
    }
}
