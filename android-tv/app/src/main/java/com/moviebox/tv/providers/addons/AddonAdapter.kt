package com.moviebox.tv.providers.addons

import com.moviebox.tv.core.model.Episode
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.model.MediaDetails
import com.moviebox.tv.core.model.MediaType
import com.moviebox.tv.core.model.MetadataParser
import com.moviebox.tv.core.model.ProviderKind
import com.moviebox.tv.core.model.Season
import com.moviebox.tv.core.model.StreamSource
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Parses Stremio/Nuvio catalog, meta, and stream JSON payloads and sorts streams by:
 * Quality bracket -> HTTPS URLs -> good torrents (seeders > 0) -> bad torrents.
 */
object AddonAdapter {
    private val reSeeders = Regex("""(?:👤|👥|seeders?:?\s*|S:\s*)(\d+)""", RegexOption.IGNORE_CASE)

    fun parseCatalog(json: JSONObject, fallbackType: MediaType = MediaType.MOVIE): List<MediaCard> {
        val metas = json.optJSONArray("metas") ?: return emptyList()
        val out = mutableListOf<MediaCard>()
        for (i in 0 until metas.length()) {
            val m = metas.optJSONObject(i) ?: continue
            val id = m.optString("id", "").trim()
            val name = m.optString("name", "").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            val typeStr = m.optString("type", "")
            val mediaType = if (typeStr.equals("series", ignoreCase = true)) MediaType.SERIES
            else if (typeStr.equals("movie", ignoreCase = true)) MediaType.MOVIE
            else fallbackType
            val year = MetadataParser.extractYear(m.optString("releaseInfo", m.optString("year", "")))
            out.add(
                MediaCard(
                    provider = ProviderKind.ADDONS.id,
                    subjectId = "${if (mediaType == MediaType.SERIES) "series" else "movie"}:$id",
                    title = name,
                    mediaType = mediaType,
                    year = year,
                    posterUrl = m.optString("poster", ""),
                    backdropUrl = m.optString("background", ""),
                    rating = m.optString("imdbRating", "")
                )
            )
        }
        return out
    }

    fun parseMeta(subjectId: String, json: JSONObject): MediaDetails {
        val m = json.optJSONObject("meta") ?: json
        val typeStr = m.optString("type", "movie")
        val mediaType = if (typeStr.equals("series", ignoreCase = true)) MediaType.SERIES else MediaType.MOVIE
        val imdbId = m.optString("imdb_id", m.optString("id", subjectId.substringAfter(':')))
        val genres = mutableListOf<String>()
        m.optJSONArray("genres")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(genres::add)
        }

        val seasonMap = LinkedHashMap<Int, MutableList<Episode>>()
        m.optJSONArray("videos")?.let { videos ->
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val sNum = v.optInt("season", 1)
                val eNum = v.optInt("episode", v.optInt("number", i + 1))
                if (sNum <= 0 || eNum <= 0) continue
                seasonMap.getOrPut(sNum) { mutableListOf() }.add(
                    Episode(
                        season = sNum,
                        episode = eNum,
                        title = v.optString("name", v.optString("title", "Episode $eNum")),
                        overview = v.optString("overview", ""),
                        stillUrl = v.optString("thumbnail", ""),
                        episodeId = v.optString("id", "$imdbId:$sNum:$eNum")
                    )
                )
            }
        }
        val seasons = seasonMap.entries.sortedBy { it.key }.map { (num, eps) ->
            Season(number = num, title = "Season $num", episodes = eps.sortedBy { it.episode })
        }

        return MediaDetails(
            provider = ProviderKind.ADDONS.id,
            subjectId = subjectId,
            title = m.optString("name", "Unknown"),
            mediaType = if (seasons.isNotEmpty()) MediaType.SERIES else mediaType,
            year = MetadataParser.extractYear(m.optString("releaseInfo", m.optString("year", ""))),
            overview = m.optString("description", ""),
            posterUrl = m.optString("poster", ""),
            backdropUrl = m.optString("background", ""),
            rating = m.optString("imdbRating", ""),
            genres = genres,
            imdbId = imdbId,
            seasons = seasons
        )
    }

    fun parseStreams(json: JSONObject, addonName: String): List<StreamSource> {
        val arr = json.optJSONArray("streams") ?: return emptyList()
        val out = mutableListOf<StreamSource>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val directUrl = s.optString("url", s.optString("externalUrl", "")).trim()
            val infoHash = s.optString("infoHash", "").trim().lowercase()
            val isTorrent = directUrl.startsWith("magnet:", ignoreCase = true) ||
                (directUrl.isEmpty() && infoHash.length >= 32)
            val resolvedUrl = when {
                directUrl.isNotEmpty() -> directUrl
                infoHash.isNotEmpty() -> buildMagnetUrl(infoHash, s.optString("title", s.optString("name", addonName)))
                else -> continue
            }

            val rawName = s.optString("name", "").trim()
            val rawTitle = s.optString("title", s.optString("description", "")).trim()
            val behaviorHints = s.optJSONObject("behaviorHints")
            val filename = behaviorHints?.optString("filename", "").orEmpty()
                .ifBlank { rawTitle.lineSequence().firstOrNull()?.trim().orEmpty() }
                .ifBlank { rawName }
            val videoSize = behaviorHints?.optLong("videoSize", 0L) ?: 0L

            val combinedText = "$rawName $rawTitle $filename"
            val parsed = MetadataParser.parse(combinedText, explicitSizeBytes = videoSize)
            val seeders = if (isTorrent) {
                reSeeders.find(combinedText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            } else 0

            val headers = mutableMapOf<String, String>()
            behaviorHints?.optJSONObject("proxyHeaders")?.optJSONObject("request")?.let { reqH ->
                val keys = reqH.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = reqH.optString(k, "")
                    if (v.isNotEmpty()) headers[k] = v
                }
            }

            out.add(
                StreamSource(
                    id = "addon_${addonName.hashCode()}_${i}_${resolvedUrl.hashCode()}",
                    url = resolvedUrl,
                    title = rawTitle.ifBlank { rawName.ifBlank { addonName } },
                    filename = filename,
                    provider = ProviderKind.ADDONS.id,
                    sourceName = addonName,
                    quality = parsed.quality,
                    qualityScore = parsed.qualityScore,
                    codec = parsed.codec,
                    format = parsed.format,
                    language = parsed.language,
                    sizeBytes = videoSize,
                    sizeLabel = parsed.sizeLabel,
                    isTorrent = isTorrent,
                    infoHash = infoHash,
                    seeders = seeders,
                    isDash = resolvedUrl.contains(".mpd", ignoreCase = true),
                    isHls = resolvedUrl.contains(".m3u8", ignoreCase = true),
                    headers = headers,
                    badges = parsed.badges
                )
            )
        }
        return sortStreams(out)
    }

    /**
     * Sorts streams strictly by:
     * 1. Quality bracket (4K -> 1440p -> 1080p -> 720p -> 480p -> other)
     * 2. Transport tier: HTTPS direct URLs (2) > good torrents with seeders > 0 (1) > bad torrents (0)
     * 3. Seeders descending, then file size descending
     */
    fun sortStreams(streams: List<StreamSource>): List<StreamSource> {
        fun qualityBracket(score: Int): Int = when {
            score >= 2160 -> 5
            score >= 1440 -> 4
            score >= 1080 -> 3
            score >= 720 -> 2
            score >= 480 -> 1
            else -> 0
        }
        fun transportTier(s: StreamSource): Int = when {
            !s.isTorrent && s.url.startsWith("http", ignoreCase = true) -> 2
            s.isTorrent && s.seeders > 0 -> 1
            else -> 0
        }
        return streams.sortedWith(
            compareByDescending<StreamSource> { qualityBracket(it.qualityScore) }
                .thenByDescending { transportTier(it) }
                .thenByDescending { it.seeders }
                .thenByDescending { it.sizeBytes }
        )
    }

    private fun buildMagnetUrl(infoHash: String, displayName: String): String {
        val dn = runCatching { URLEncoder.encode(displayName.take(80), "UTF-8") }.getOrDefault("stream")
        return "magnet:?xt=urn:btih:$infoHash&dn=$dn"
    }
}
