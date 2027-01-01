package com.moviebox.tv.providers.moviebox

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
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/**
 * Pure Kotlin port of `moviebox/src/providers/moviebox/adapt.rs`.
 * Handles lenient JSON parsing, trap/deprecation/preview filtering,
 * CloudFront-Policy & Edge-Cache-Cookie DASH manifest derivation, and H.264 preference.
 */
object MovieBoxAdapter {
    private const val DEPRECATION_HASH = "aa348f2541d13ffe"
    private const val TRAP_MAX_DURATION_SECS = 30L
    private const val TRAP_MAX_SIZE_BYTES = 10L * 1024L * 1024L

    fun parseSubtitles(payload: JSONObject): List<SubtitleTrack> {
        val root = payload.optJSONObject("data") ?: payload
        val entries = mutableListOf<JSONObject>()
        for (key in listOf("extCaptions", "subTitleList", "captions")) {
            val arr = root.optJSONArray(key) ?: payload.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { entries.add(it) }
            }
        }
        val seen = HashSet<String>()
        val result = mutableListOf<SubtitleTrack>()
        for (cap in entries) {
            val url = cap.optString("url", cap.optString("subUrl", "")).trim()
            if (url.isEmpty() || url.contains(DEPRECATION_HASH, ignoreCase = true)) continue
            val size = cap.optLong("size", cap.optString("size", "0").toLongOrNull() ?: 0L)
            if (size in 1..50) continue
            val name = cap.optString("lanName", "")
                .ifBlank { cap.optString("language", "") }
                .ifBlank { cap.optString("name", "") }
                .ifBlank { cap.optString("lan", cap.optString("lang", "Unknown")) }
                .trim()
            if (name.equals("in", ignoreCase = true) && size <= 100) continue
            if (seen.add(url)) {
                result.add(SubtitleTrack(name = name, url = url, language = name))
            }
        }
        return result
    }

    fun parseSubjectCard(s: JSONObject): MediaCard? {
        val id = optIdString(s, "subjectId") ?: optIdString(s, "id") ?: return null
        if (id.isBlank()) return null
        val title = s.optString("title", s.optString("name", "Unknown")).trim().ifEmpty { "Unknown" }
        val stype = s.optInt("subjectType", s.optInt("stype", 1))
        val mediaType = if (stype == 2) MediaType.SERIES else MediaType.MOVIE
        val year = MetadataParser.extractYear(
            s.optString("releaseDate", s.optString("year", s.optString("releaseInfo", "")))
        )
        val cover = s.optJSONObject("cover")?.optString("url", "").orEmpty()
            .ifBlank { s.optString("coverUrl", s.optString("poster", s.optString("pic", ""))) }
        val rating = s.optString("imdbRatingValue", s.optString("score", "")).takeIf { it != "0" && it != "0.0" }.orEmpty()
        val seasons = s.optInt("season", 0)
        return MediaCard(
            provider = ProviderKind.MOVIEBOX.id,
            subjectId = id,
            title = title,
            mediaType = mediaType,
            year = year,
            posterUrl = cover,
            rating = rating,
            seasonCount = seasons
        )
    }

    fun parseHomeRows(payload: JSONObject): List<HomeRow> {
        val data = payload.optJSONObject("data") ?: payload
        val list = data.optJSONArray("operatingList")
            ?: data.optJSONArray("list")
            ?: data.optJSONArray("rows")
            ?: return emptyList()
        val rows = mutableListOf<HomeRow>()
        for (i in 0 until list.length()) {
            val section = list.optJSONObject(i) ?: continue
            val title = section.optString("title", section.optString("name", "")).trim()
            val subjects = section.optJSONArray("subjects")
                ?: section.optJSONArray("banner")?.let { extractBannerSubjects(it) }
                ?: section.optJSONArray("items")
                ?: continue
            val cards = mutableListOf<MediaCard>()
            for (j in 0 until subjects.length()) {
                val obj = subjects.optJSONObject(j) ?: continue
                parseSubjectCard(obj)?.let { cards.add(it) }
            }
            if (cards.isNotEmpty()) {
                rows.add(
                    HomeRow(
                        id = "mb_row_$i",
                        title = title.ifBlank { "Featured" },
                        items = cards
                    )
                )
            }
        }
        return rows
    }

    private fun extractBannerSubjects(arr: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val subj = item.optJSONObject("subject") ?: item
            out.put(subj)
        }
        return out
    }

    fun parseSearchResults(payload: JSONObject): List<MediaCard> {
        val data = payload.optJSONObject("data") ?: payload
        val items = data.optJSONArray("items")
            ?: data.optJSONArray("results")
            ?: data.optJSONArray("subjects")
            ?: return emptyList()
        val out = mutableListOf<MediaCard>()
        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            val inner = obj.optJSONArray("subjects")
            if (inner != null) {
                for (j in 0 until inner.length()) {
                    inner.optJSONObject(j)?.let { parseSubjectCard(it)?.let(out::add) }
                }
            } else {
                parseSubjectCard(obj)?.let(out::add)
            }
        }
        return out.distinctBy { it.subjectId }
    }

    fun parseDetails(subjectId: String, payload: JSONObject): MediaDetails {
        val data = payload.optJSONObject("data") ?: payload
        val subject = data.optJSONObject("subject") ?: data
        val title = subject.optString("title", subject.optString("name", "Unknown")).trim()
        val stype = subject.optInt("subjectType", subject.optInt("stype", 1))
        val mediaType = if (stype == 2) MediaType.SERIES else MediaType.MOVIE
        val year = MetadataParser.extractYear(
            subject.optString("releaseDate", subject.optString("year", ""))
        )
        val overview = subject.optString("description", subject.optString("intro", "")).trim()
        val poster = subject.optJSONObject("cover")?.optString("url", "").orEmpty()
            .ifBlank { subject.optString("coverUrl", "") }
        val backdrop = subject.optJSONObject("stills")?.optString("url", "").orEmpty().ifBlank { poster }
        val rating = subject.optString("imdbRatingValue", "").takeIf { it != "0" && it != "0.0" }.orEmpty()
        val genres = subject.optString("genre", "")
            .split(",", "/")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val seasons = mutableListOf<Season>()
        val resource = data.optJSONObject("resource")
        val seasonArr = resource?.optJSONArray("seasons") ?: data.optJSONArray("seasons")
        if (seasonArr != null) {
            for (i in 0 until seasonArr.length()) {
                val sObj = seasonArr.optJSONObject(i) ?: continue
                val sNum = sObj.optInt("se", sObj.optInt("season", i + 1)).coerceAtLeast(1)
                val maxEp = sObj.optInt("maxEp", sObj.optInt("episodes", 0))
                val eps = (1..maxEp).map { epNum ->
                    Episode(season = sNum, episode = epNum, title = "Episode $epNum")
                }
                if (eps.isNotEmpty()) {
                    seasons.add(Season(number = sNum, title = "Season $sNum", episodes = eps))
                }
            }
        }

        return MediaDetails(
            provider = ProviderKind.MOVIEBOX.id,
            subjectId = subjectId,
            title = title,
            mediaType = if (seasons.isNotEmpty()) MediaType.SERIES else mediaType,
            year = year,
            overview = overview,
            posterUrl = poster,
            backdropUrl = backdrop,
            rating = rating,
            genres = genres,
            seasons = seasons,
            subtitles = parseSubtitles(payload)
        )
    }

    /**
     * Parses streams from play-info/v2, resource/v2, H5 web, or legacy payloads.
     * - Strips deprecation hash, trap clips (<= 30s & < 10 MB), /preview/, /low/{h}p/
     * - Derives `{base}/index.mpd` from CloudFront-Policy or Edge-Cache-Cookie when needed
     * - Prefers H.264 over H.265 at equal resolution
     */
    fun parseStreams(payload: JSONObject, sourceLabel: String = "MovieBox"): List<StreamSource> {
        val data = payload.optJSONObject("data") ?: payload
        val subs = parseSubtitles(payload)
        val arr = data.optJSONArray("streams")
            ?: data.optJSONArray("downloads")
            ?: data.optJSONArray("list")
            ?: return emptyList()

        val result = mutableListOf<StreamSource>()
        val seenUrls = HashSet<String>()

        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            var rawUrl = s.optString("url", s.optString("playUrl", "")).trim()
            if (rawUrl.isEmpty()) {
                rawUrl = deriveDashUrlFromCookie(s.optString("cookie", s.optString("edgeCacheCookie", "")))
            }
            if (!rawUrl.startsWith("http", ignoreCase = true)) continue
            if (isTrapOrPreviewUrl(rawUrl, s)) continue
            if (!seenUrls.add(rawUrl)) continue

            val res = s.optInt("resolutions", s.optInt("resolution", 0))
            val sizeBytes = s.optLong("size", s.optString("size", "0").toLongOrNull() ?: 0L)
            val codecRaw = s.optString("codecName", s.optString("codec", ""))
            val formatRaw = s.optString("format", "")
            val filename = s.optString("fileName", s.optString("name", "")).ifBlank {
                rawUrl.substringAfterLast('/').substringBefore('?')
            }
            val parsed = MetadataParser.parse(
                text = "$filename $codecRaw $formatRaw ${if (res > 0) "${res}p" else ""}",
                explicitResolution = res,
                explicitSizeBytes = sizeBytes
            )
            val isDash = rawUrl.contains(".mpd", ignoreCase = true) || formatRaw.equals("DASH", ignoreCase = true)
            val isHls = rawUrl.contains(".m3u8", ignoreCase = true) || formatRaw.equals("HLS", ignoreCase = true)

            val headers = mutableMapOf<String, String>()
            headers["User-Agent"] = MovieBoxCrypto.PLAYBACK_USER_AGENT
            val cookie = s.optString("cookie", "").trim()
            if (cookie.isNotEmpty()) headers["Cookie"] = cookie

            result.add(
                StreamSource(
                    id = "mb_${result.size}_${rawUrl.hashCode()}",
                    url = rawUrl,
                    title = "${parsed.quality.ifBlank { "Stream" }} $sourceLabel",
                    filename = filename,
                    provider = ProviderKind.MOVIEBOX.id,
                    sourceName = sourceLabel,
                    quality = parsed.quality,
                    qualityScore = parsed.qualityScore,
                    codec = parsed.codec,
                    format = parsed.format.ifBlank { if (isDash) "DASH" else if (isHls) "HLS" else "MP4" },
                    language = parsed.language,
                    sizeBytes = sizeBytes,
                    sizeLabel = parsed.sizeLabel,
                    isDash = isDash,
                    isHls = isHls,
                    headers = headers,
                    subtitles = subs,
                    badges = parsed.badges
                )
            )
        }

        // Sort: higher quality first; prefer H.264 over H.265 at equal resolution
        return result.sortedWith(
            compareByDescending<StreamSource> { it.qualityScore }
                .thenByDescending { if (it.codec == "H.264") 2 else if (it.codec.isEmpty()) 1 else 0 }
                .thenByDescending { it.sizeBytes }
        )
    }

    fun isTrapOrPreviewUrl(url: String, item: JSONObject): Boolean {
        val lower = url.lowercase()
        if (lower.contains(DEPRECATION_HASH)) return true
        if (lower.contains("/preview/")) return true
        if (Regex("""/low/\d+p/""").containsMatchIn(lower)) return true

        val duration = item.optLong("duration", 0L)
        val size = item.optLong("size", item.optString("size", "0").toLongOrNull() ?: 0L)
        if (duration in 1..TRAP_MAX_DURATION_SECS && size in 1 until TRAP_MAX_SIZE_BYTES) {
            return true
        }
        return false
    }

    /**
     * Parses `Edge-Cache-Cookie=URLPrefix=...` or `CloudFront-Policy=` to derive `{base}/index.mpd`.
     */
    fun deriveDashUrlFromCookie(cookie: String): String {
        if (cookie.isBlank()) return ""
        val prefixMatch = Regex("""urlprefix=([^;:&\s]+)""", RegexOption.IGNORE_CASE).find(cookie)
        if (prefixMatch != null) {
            val encoded = prefixMatch.groupValues[1]
            val decoded = runCatching {
                val b64 = URLDecoder.decode(encoded, "UTF-8")
                String(java.util.Base64.getUrlDecoder().decode(b64), Charsets.UTF_8)
            }.getOrNull()
            if (!decoded.isNullOrBlank() && decoded.startsWith("http")) {
                return decoded.trimEnd('/') + "/index.mpd"
            }
        }
        return ""
    }

    private fun optIdString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.opt(key) ?: return null
        return v.toString().trim().takeIf { it.isNotEmpty() && it != "0" }
    }
}
