package com.moviebox.tv.providers.mxplayer

/*
 * MX Player API integration and CloudFront CDN rewrite adapted with attribution to AnyFilm (MIT License).
 */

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

class MxPlayerProvider : MediaProvider {
    override val kind: ProviderKind = ProviderKind.MXPLAYER

    companion object {
        private const val API_BASE = "https://api.mxplayer.in/v1/web"
        private const val CDN_HOST = "https://d3sgzbosmwirao.cloudfront.net"
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

        fun rewriteToCdn(rawUrl: String): String {
            val u = rawUrl.trim()
            if (u.isEmpty()) return ""
            if (u.startsWith("http://", true) || u.startsWith("https://", true)) {
                return u.replace(Regex("""https?://[^/]*mxplayer\.in"""), CDN_HOST)
            }
            return "$CDN_HOST/${u.trimStart('/')}"
        }
    }

    private suspend fun getJson(path: String): JSONObject? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$API_BASE$path")
            .header("User-Agent", UA)
            .header("Origin", "https://www.mxplayer.in")
            .header("Referer", "https://www.mxplayer.in/")
            .build()
        runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                if (body.startsWith("{")) JSONObject(body) else null
            }
        }.getOrNull()
    }

    private fun parseItems(arr: JSONArray): List<MediaCard> {
        val out = mutableListOf<MediaCard>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val cid = o.optString("id", "").trim()
            val title = o.optString("title", "").trim()
            if (cid.isEmpty() || title.isEmpty()) continue
            val type = o.optString("type", "movie")
            val poster = o.optJSONArray("imageInfo")?.let { imgs ->
                (0 until imgs.length()).mapNotNull { imgs.optJSONObject(it)?.optString("url") }
                    .firstOrNull { it.isNotBlank() }
            }.orEmpty()
            out.add(
                MediaCard(
                    provider = id,
                    subjectId = "$type:$cid",
                    title = title,
                    mediaType = if (type.equals("tvshow", true)) MediaType.SERIES else MediaType.MOVIE,
                    year = MetadataParser.extractYear(o.optString("releaseDate", "")),
                    posterUrl = if (poster.isNotBlank()) rewriteToCdn(poster) else ""
                )
            )
        }
        return out
    }

    override suspend fun getHomeRows(): List<HomeRow> {
        val json = getJson("/home/tab/movies?device-density=2&platform=com.mxplay.desktop") ?: return emptyList()
        val sections = json.optJSONArray("sections") ?: return emptyList()
        val rows = mutableListOf<HomeRow>()
        for (i in 0 until sections.length()) {
            val sec = sections.optJSONObject(i) ?: continue
            val items = parseItems(sec.optJSONArray("items") ?: continue)
            if (items.isNotEmpty()) {
                rows.add(HomeRow("mx_$i", sec.optString("name", "MX Player"), items))
            }
        }
        return rows
    }

    override suspend fun search(query: String): List<MediaCard> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        if (enc.isEmpty()) return emptyList()
        val json = getJson("/search/resultv2?query=$enc&platform=com.mxplay.desktop") ?: return emptyList()
        val sections = json.optJSONArray("sections") ?: return emptyList()
        val out = mutableListOf<MediaCard>()
        for (i in 0 until sections.length()) {
            val items = sections.optJSONObject(i)?.optJSONArray("items") ?: continue
            out.addAll(parseItems(items))
        }
        return out.distinctBy { it.subjectId }
    }

    override suspend fun getDetails(subjectId: String, mediaTypeHint: String): MediaDetails {
        val (type, rawId) = if (subjectId.contains(':')) {
            subjectId.substringBefore(':') to subjectId.substringAfter(':')
        } else "movie" to subjectId
        val json = getJson("/detail/video?type=$type&id=$rawId&platform=com.mxplay.desktop")
            ?: return MediaDetails(provider = id, subjectId = subjectId, title = rawId)
        val title = json.optString("title", rawId)
        val streamUrl = extractStreamUrl(json)
        val eps = if (streamUrl.isNotEmpty()) {
            listOf(Episode(1, 1, title, streamUrl = streamUrl))
        } else emptyList()
        return MediaDetails(
            provider = id,
            subjectId = subjectId,
            title = title,
            mediaType = if (type.equals("tvshow", true)) MediaType.SERIES else MediaType.MOVIE,
            year = MetadataParser.extractYear(json.optString("releaseDate", "")),
            overview = json.optString("description", ""),
            seasons = if (eps.isNotEmpty()) listOf(Season(1, "Stream", eps)) else emptyList()
        )
    }

    private fun extractStreamUrl(json: JSONObject): String {
        val stream = json.optJSONObject("stream") ?: return ""
        val hls = stream.optJSONObject("hls")?.optString("high", "")
            ?.ifBlank { stream.optJSONObject("hls")?.optString("base", "").orEmpty() }.orEmpty()
        if (hls.isNotBlank()) return rewriteToCdn(hls)
        val dash = stream.optJSONObject("dash")?.optString("high", "")
            ?.ifBlank { stream.optJSONObject("dash")?.optString("base", "").orEmpty() }.orEmpty()
        return if (dash.isNotBlank()) rewriteToCdn(dash) else ""
    }

    override suspend fun getStreams(details: MediaDetails, season: Int, episode: Int): List<StreamSource> {
        val url = details.seasons.firstOrNull()?.episodes?.firstOrNull()?.streamUrl.orEmpty()
        if (url.isBlank()) return emptyList()
        return listOf(
            StreamSource(
                id = "mx_${url.hashCode()}",
                url = url,
                title = "${details.title} (MX Player)",
                filename = url.substringAfterLast('/').substringBefore('?'),
                provider = id,
                sourceName = "MX Player",
                quality = "1080p",
                qualityScore = 1080,
                isHls = url.contains(".m3u8", true),
                isDash = url.contains(".mpd", true),
                headers = mapOf("User-Agent" to UA, "Referer" to "https://www.mxplayer.in/")
            )
        )
    }
}
