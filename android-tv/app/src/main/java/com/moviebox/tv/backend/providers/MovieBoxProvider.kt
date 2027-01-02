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
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * MovieBox provider using the REAL endpoints from `main`:
 * - Home: `/wefeed-mobile-bff/tab-operating?page={page}&tabId={tabId}&version=`
 * - Search: POST `/wefeed-mobile-bff/subject-api/search/v2`
 * - Details: `/wefeed-mobile-bff/subject-api/get?subjectId={id}` + `season-info`
 * - Streams: `play-info/v2`, `resource/v2`, `resource-position/v2` (v1 fallback), H5 `/wefeed-h5api-bff/subject/play`, TV BFF `play-info/v2`
 * - Subtitles: `get-stream-captions` / `get-ext-captions` / inline captions
 */
class MovieBoxProvider(
    val client: MovieBoxClient = MovieBoxClient()
) : BackendProvider {
    override val label: String = "MovieBox"
    override val key: String = "moviebox"

    companion object {
        private val H5_HOSTS = listOf("https://h5.aoneroom.com", "https://h5-api.aoneroom.com")
        private val LOW_PATH_RE = Regex("""/low/\d+p/""", RegexOption.IGNORE_CASE)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun decodeBase64(input: String, urlSafe: Boolean): ByteArray? {
        val cleaned = input.trim()
        if (cleaned.isEmpty()) return null
        return try {
            val flags = if (urlSafe) {
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
            } else {
                android.util.Base64.DEFAULT
            }
            android.util.Base64.decode(cleaned, flags)
        } catch (_: Throwable) {
            runCatching {
                val pad = (4 - cleaned.length % 4) % 4
                val padded = cleaned + "=".repeat(pad)
                if (urlSafe) java.util.Base64.getUrlDecoder().decode(padded)
                else java.util.Base64.getDecoder().decode(padded)
            }.getOrNull()
        }
    }

    private fun parseSubject(o: JSONObject): ProviderCatalogItem? {
        val sid = o.optString("subjectId", o.optString("id", "")).trim()
        val title = o.optString("title", o.optString("name", "")).trim()
        if (sid.isEmpty() || title.isEmpty()) return null
        val stype = o.optInt("subjectType", o.optInt("stype", 1))
        val cover = o.optJSONObject("cover")?.optString("url")
            ?: o.optString("coverUrl", o.optString("poster", ""))
        val year = MetadataParser.extractYear(o.optString("releaseDate", o.optString("year", "")))
        val rating = o.optString("imdbRatingValue", o.optString("score", ""))
            .takeIf { it.isNotBlank() && it != "0" && it != "0.0" }
        return ProviderCatalogItem(
            id = sid,
            provider = label,
            title = title,
            year = year,
            series = stype == 2,
            image = MetadataParser.upgradePosterUrl(cover),
            rating = rating
        )
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val trimmedTab = tabId.trim()
        val safeTab = if (
            trimmedTab.isEmpty() ||
            trimmedTab.startsWith("preset:", ignoreCase = true) ||
            trimmedTab.startsWith("addon:", ignoreCase = true)
        ) {
            "2"
        } else {
            trimmedTab
        }
        val raw = client.get("/wefeed-mobile-bff/tab-operating?page=${page.coerceAtLeast(1)}&tabId=${enc(safeTab)}&version=")
        val data = client.unwrapData(raw) ?: return emptyList()
        val groups = data.optJSONArray("items") ?: return emptyList()

        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()

        fun addSubject(s: JSONObject?) {
            val item = s?.let { parseSubject(it) } ?: return
            if (seen.add(item.id)) out.add(item)
        }

        for (i in 0 until groups.length()) {
            val group = groups.optJSONObject(i) ?: continue
            group.optJSONObject("banner")?.optJSONArray("banners")?.let { banners ->
                for (j in 0 until banners.length()) addSubject(banners.optJSONObject(j)?.optJSONObject("subject"))
            }
            group.optJSONObject("customData")?.optJSONArray("items")?.let { cItems ->
                for (j in 0 until cItems.length()) addSubject(cItems.optJSONObject(j)?.optJSONObject("subject"))
            }
            group.optJSONArray("subjects")?.let { subs ->
                for (j in 0 until subs.length()) addSubject(subs.optJSONObject(j))
            }
        }
        return out
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val body = JSONObject().apply {
            put("keyword", q)
            put("page", page.coerceAtLeast(1))
            put("perPage", 15)
            put("subjectType", 0)
        }
        val raw = client.post("/wefeed-mobile-bff/subject-api/search/v2", body) ?: return emptyList()
        val data = client.unwrapData(raw) ?: raw

        val subjectsArr: JSONArray? = data.optJSONArray("results")
            ?.optJSONObject(0)
            ?.optJSONArray("subjects")
            ?: data.optJSONArray("items")
            ?: data.optJSONArray("list")

        if (subjectsArr == null) return emptyList()
        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()
        for (i in 0 until subjectsArr.length()) {
            val item = subjectsArr.optJSONObject(i)?.let { parseSubject(it) } ?: continue
            if (seen.add(item.id)) out.add(item)
        }
        return out
    }

    override fun details(subjectId: String): ProviderDetails {
        val raw = client.get("/wefeed-mobile-bff/subject-api/get?subjectId=${enc(subjectId)}")
        val data = client.unwrapData(raw)
            ?: return ProviderDetails(id = subjectId, provider = label, title = "MovieBox #$subjectId")
        val subj = data.optJSONObject("subject") ?: data

        val stype = subj.optInt("subjectType", subj.optInt("stype", 1))
        val isSeries = stype == 2
        val title = subj.optString("title", subj.optString("name", "MovieBox #$subjectId"))
        val year = MetadataParser.extractYear(subj.optString("releaseDate", subj.optString("year", ""))).ifBlank { null }
        val desc = subj.optString("description", "").ifBlank { null }
        val rating = subj.optString("imdbRatingValue", subj.optString("score", ""))
            .takeIf { it.isNotBlank() && it != "0" && it != "0.0" }
        val durSecs = subj.optInt("duration", 0)
        val duration = if (durSecs > 0) "${durSecs / 60}m" else null
        val cover = subj.optJSONObject("cover")?.optString("url")
            ?: subj.optString("coverUrl", "")
        val genres = subj.optString("genre", "")
            .split(',', '/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val dubs = mutableListOf<ProviderDub>()
        val dubArr = subj.optJSONArray("dubs") ?: data.optJSONArray("dubs")
        if (dubArr != null) {
            for (i in 0 until dubArr.length()) {
                val d = dubArr.optJSONObject(i) ?: continue
                val dSid = d.optString("subjectId", "").trim()
                val dLang = d.optString("lanName", d.optString("language", "")).trim()
                if (dSid.isNotEmpty() && dLang.isNotEmpty()) {
                    dubs.add(ProviderDub(dLang, dSid))
                }
            }
        }

        val seasons = mutableListOf<ProviderSeason>()
        if (isSeries) {
            val seasonRaw = client.get("/wefeed-mobile-bff/subject-api/season-info?subjectId=${enc(subjectId)}")
            val sData = client.unwrapData(seasonRaw)
            val sArr = sData?.optJSONArray("seasons") ?: sData?.optJSONArray("list")
            if (sArr != null) {
                for (i in 0 until sArr.length()) {
                    val sObj = sArr.optJSONObject(i) ?: continue
                    val seNum = sObj.optInt("se", sObj.optInt("season", i + 1)).coerceAtLeast(1)
                    val maxEp = sObj.optInt("maxEp", sObj.optInt("episodeCount", 1)).coerceAtLeast(1)
                    seasons.add(ProviderSeason(seNum, (1..maxEp).toList()))
                }
            }
            if (seasons.isEmpty()) {
                seasons.add(ProviderSeason(1, listOf(1)))
            }
        }

        val imdbId = subj.optString("imdbId", "").takeIf { it.startsWith("tt") }
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = title,
            year = year,
            duration = duration,
            rating = rating,
            genres = genres,
            description = desc,
            image = MetadataParser.upgradePosterUrl(cover),
            series = isSeries,
            seasons = seasons,
            dubs = dubs,
            imdbId = imdbId
        )
    }

    private data class ParsedPlayResult(
        val streams: List<ProviderStream>,
        val subs: List<ProviderSubtitle>,
        val streamIds: List<String>,
        val resourceIds: List<String>,
        val missingResources: List<Pair<String, String>>
    )

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val sid = details.id
        val se = if (details.series) season.coerceAtLeast(1) else 0
        val ep = if (details.series) episode.coerceAtLeast(1) else 0

        val allStreams = mutableListOf<ProviderStream>()
        val allSubs = mutableListOf<ProviderSubtitle>()
        val streamIds = LinkedHashSet<String>()
        val resourceIds = LinkedHashSet<String>()
        val missingResources = mutableListOf<Pair<String, String>>()

        // 1. Primary mobile play-info/v2
        val playPath = if (se == 0 && ep == 0) {
            "/wefeed-mobile-bff/subject-api/play-info/v2?subjectId=${enc(sid)}&isVip=true"
        } else {
            "/wefeed-mobile-bff/subject-api/play-info/v2?subjectId=${enc(sid)}&se=$se&ep=$ep&isVip=true"
        }
        client.get(playPath)?.let { raw ->
            val data = client.unwrapData(raw) ?: raw
            val parsed = parsePlayInfo(data, "MovieBox")
            allStreams.addAll(parsed.streams)
            allSubs.addAll(parsed.subs)
            streamIds.addAll(parsed.streamIds)
            resourceIds.addAll(parsed.resourceIds)
        }

        // 2. Mobile resource/v2 direct files
        val resPath = if (se == 0 && ep == 0) {
            "/wefeed-mobile-bff/subject-api/resource/v2?subjectId=${enc(sid)}&page=1&perPage=20&all=0&startPosition=1&endPosition=1&pagerMode=2&resolution=0&isVip=true"
        } else {
            "/wefeed-mobile-bff/subject-api/resource/v2?subjectId=${enc(sid)}&page=1&perPage=20&all=0&startPosition=1&endPosition=1&pagerMode=2&resolution=0&se=$se&epFrom=$ep&epTo=$ep&isVip=true"
        }
        client.get(resPath)?.let { raw ->
            val data = client.unwrapData(raw) ?: raw
            val parsed = parsePlayInfo(data, "MovieBox Direct")
            allStreams.addAll(parsed.streams)
            allSubs.addAll(parsed.subs)
            streamIds.addAll(parsed.streamIds)
            resourceIds.addAll(parsed.resourceIds)
            missingResources.addAll(parsed.missingResources)
        }

        // 2b. Recover missing/withheld direct resource URLs via resource-position/v2 (with v1 fallback)
        if (missingResources.isNotEmpty()) {
            for ((resId, failUrl) in missingResources.distinctBy { it.first }.take(3)) {
                val recovered = fetchResourcePosition(sid, resId, failUrl)
                allStreams.addAll(recovered.streams)
                allSubs.addAll(recovered.subs)
            }
        }

        // 3. Fallback: H5 Web API (/wefeed-h5api-bff/subject/play) & TV BFF
        if (allStreams.isEmpty()) {
            val (h5St, h5Subs) = fetchH5Streams(sid, se, ep)
            allStreams.addAll(h5St)
            allSubs.addAll(h5Subs)
        }
        if (allStreams.isEmpty()) {
            val tvPath = "/wefeed-tv-bff/subject/play-info/v2?subjectId=${enc(sid)}&se=$se&ep=$ep&vipLevel=1&isVip=true"
            client.get(tvPath, useTvPool = true)?.let { raw ->
                val data = client.unwrapData(raw) ?: raw
                val parsed = parsePlayInfo(data, "MovieBox TV")
                allStreams.addAll(parsed.streams)
                allSubs.addAll(parsed.subs)
                streamIds.addAll(parsed.streamIds)
                resourceIds.addAll(parsed.resourceIds)
            }
        }

        // 4. Separate caption endpoints when inline captions were absent
        if (allSubs.isEmpty()) {
            streamIds.firstOrNull()?.let { stId ->
                client.get("/wefeed-mobile-bff/subject-api/get-stream-captions?subjectId=${enc(sid)}&streamId=${enc(stId)}")
                    ?.let { raw ->
                        val data = client.unwrapData(raw) ?: raw
                        allSubs.addAll(extractCaptionsFromData(data))
                    }
            }
        }
        if (allSubs.isEmpty()) {
            resourceIds.firstOrNull()?.let { resId ->
                client.get("/wefeed-mobile-bff/subject-api/get-ext-captions?subjectId=${enc(sid)}&resourceId=${enc(resId)}")
                    ?.let { raw ->
                        val data = client.unwrapData(raw) ?: raw
                        allSubs.addAll(extractCaptionsFromData(data))
                    }
            }
        }

        // Sort: highest resolution first, prefer H.264 over HEVC at equal resolution
        val deduped = allStreams
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<ProviderStream> { it.resolution }
                    .thenByDescending { if (it.codec == "H.264") 1 else 0 }
                    .thenByDescending { it.sizeBytes }
            )
        val dedupSubs = allSubs.distinctBy { it.url }
        return deduped to dedupSubs
    }

    private fun fetchResourcePosition(subjectId: String, resourceId: String, failedUrl: String): ParsedPlayResult {
        val query = "subjectId=${enc(subjectId)}&resourceId=${enc(resourceId)}&failUrl=${enc(failedUrl)}&failCode=404&resourceNum=0&isVip=true"
        val v2Raw = client.get("/wefeed-mobile-bff/subject-api/resource-position/v2?$query")
        val v2Data = client.unwrapData(v2Raw)
        if (v2Data != null) {
            val parsed = parsePlayInfo(v2Data, "MovieBox Direct")
            if (parsed.streams.isNotEmpty()) return parsed
        }
        val v1Raw = client.get("/wefeed-mobile-bff/subject-api/resource-position?$query")
        val v1Data = client.unwrapData(v1Raw)
        if (v1Data != null) {
            return parsePlayInfo(v1Data, "MovieBox Direct")
        }
        return ParsedPlayResult(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
    }

    private fun fetchH5Streams(subjectId: String, se: Int, ep: Int): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        for (host in H5_HOSTS) {
            val url = "$host/wefeed-h5api-bff/subject/play?subjectId=${enc(subjectId)}&se=$se&ep=$ep"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .header("Referer", "$host/")
                .header("Origin", host)
                .build()
            val parsed = runCatching {
                NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty().trim()
                    if (!body.startsWith("{")) return@use null
                    val data = client.unwrapData(JSONObject(body)) ?: return@use null
                    val p = parsePlayInfo(data, "MovieBox H5")
                    p.streams to p.subs
                }
            }.getOrNull()
            if (parsed != null && parsed.first.isNotEmpty()) return parsed
        }
        return emptyList<ProviderStream>() to emptyList()
    }

    fun isTrapOrPreview(url: String, durationSec: Int, sizeBytes: Long): Boolean {
        val lower = url.lowercase()
        if (lower.contains("/preview/") || LOW_PATH_RE.containsMatchIn(lower)) return true
        if (durationSec in 1..30 && sizeBytes in 1L until 10L * 1024L * 1024L) return true
        return false
    }

    fun parseDashFromSignCookie(signCookie: String): String? {
        if (signCookie.isBlank()) return null
        val edgeMatch = Regex("""urlprefix=([^;&\s]+)""").find(signCookie)
        if (edgeMatch != null) {
            val raw = runCatching { URLDecoder.decode(edgeMatch.groupValues[1], "UTF-8") }.getOrDefault(edgeMatch.groupValues[1])
            val decoded = decodeBase64(raw, urlSafe = true)?.let { String(it, Charsets.UTF_8) } ?: raw
            if (decoded.startsWith("http")) return "${decoded.trimEnd('/')}/index.mpd"
        }
        val cfMatch = Regex("""CloudFront-Policy=([^;&\s]+)""").find(signCookie)
        if (cfMatch != null) {
            val raw = cfMatch.groupValues[1].replace('-', '+').replace('_', '=').replace('~', '/')
            val decoded = decodeBase64(raw, urlSafe = false)?.let { String(it, Charsets.UTF_8) }
            if (decoded != null) {
                val resMatch = Regex(""""Resource"\s*:\s*"(https?://[^"]+)"""").find(decoded)
                if (resMatch != null) {
                    val base = resMatch.groupValues[1].substringBefore("*").trimEnd('/')
                    return "$base/index.mpd"
                }
            }
        }
        return null
    }

    private fun extractCaptionsFromData(data: JSONObject): List<ProviderSubtitle> {
        val subs = mutableListOf<ProviderSubtitle>()
        fun collect(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val url = c.optString("url", "").trim()
                if (!url.startsWith("http")) continue
                if (url.contains("aa348f2541d13ffe")) continue
                val size = c.optString("size", "0").toLongOrNull() ?: c.optLong("size", 0L)
                if (size in 1L..50L) continue
                val name = c.optString("lanName", c.optString("lan", "Subtitle")).trim()
                if (name.equals("in", ignoreCase = true) && size in 1L..100L) continue
                subs.add(ProviderSubtitle(name.ifEmpty { "Subtitle" }, url))
            }
        }
        collect(data.optJSONArray("extCaptions"))
        collect(data.optJSONArray("subTitleList"))
        collect(data.optJSONArray("captions"))
        collect(data.optJSONArray("subtitles"))
        return subs
    }

    private fun parsePlayInfo(data: JSONObject, sourceLabel: String): ParsedPlayResult {
        val streams = mutableListOf<ProviderStream>()
        val subs = extractCaptionsFromData(data).toMutableList()
        val streamIds = mutableListOf<String>()
        val resourceIds = mutableListOf<String>()
        val missingResources = mutableListOf<Pair<String, String>>()

        val arrays = listOfNotNull(
            data.optJSONArray("streams"),
            data.optJSONArray("downloads"),
            data.optJSONArray("list")
        )
        for (arr in arrays) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val itemId = o.optString("id", "").trim()
                val streamId = o.optString("streamId", "").trim()
                val resourceId = o.optString("resourceId", "").trim()
                if (streamId.isNotEmpty()) streamIds.add(streamId)
                else if (itemId.isNotEmpty() && sourceLabel != "MovieBox Direct") streamIds.add(itemId)
                if (resourceId.isNotEmpty()) resourceIds.add(resourceId)
                else if (itemId.isNotEmpty() && sourceLabel == "MovieBox Direct") resourceIds.add(itemId)

                val signCookie = o.optString("signCookie", "")
                var url = o.optString("url", "").trim()
                if (url.isEmpty()) {
                    url = o.optString("resourceLink", "").trim()
                }
                if (url.isEmpty() && signCookie.isNotBlank()) {
                    url = parseDashFromSignCookie(signCookie).orEmpty()
                }

                val dur = o.optInt("duration", 0)
                val size = o.optString("size", "0").toLongOrNull() ?: o.optLong("size", 0L)
                val isBadUrl = !url.startsWith("http") || isTrapOrPreview(url, dur, size)
                if (isBadUrl) {
                    val rid = resourceId.ifEmpty { if (sourceLabel == "MovieBox Direct") itemId else "" }
                    if (rid.isNotEmpty()) {
                        missingResources.add(rid to url)
                    }
                    continue
                }

                val resStr = o.optString("resolutions", o.optString("resolution", "0"))
                val resNum = Regex("""(\d{3,4})""").find(resStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val codecRaw = o.optString("codecName", o.optString("codec", ""))
                val formatRaw = o.optString("format", "")
                val nameRaw = o.optString("name", o.optString("filename", ""))
                val combined = "$nameRaw $resStr $codecRaw $formatRaw"
                val badges = MetadataParser.parseBadges(combined, explicitResolution = resNum)
                val headers = mutableListOf(
                    "User-Agent" to MovieBoxCrypto.PLAYBACK_USER_AGENT,
                    "Referer" to "https://h5.aoneroom.com/"
                )
                if (signCookie.isNotBlank()) headers.add("Cookie" to signCookie)

                streams.add(
                    ProviderStream(
                        url = url,
                        server = "$sourceLabel · ${if (badges.resolution > 0) "${badges.resolution}p" else "Auto"}",
                        addon = sourceLabel,
                        filename = nameRaw.ifBlank { "${detailsLabel(badges)} · $sourceLabel" },
                        resolution = badges.resolution,
                        codec = badges.codec,
                        source = badges.source ?: formatRaw.ifBlank { null },
                        hdr = badges.hdr,
                        imax = badges.imax,
                        language = badges.language,
                        sizeBytes = size,
                        headers = headers
                    )
                )
            }
        }
        return ParsedPlayResult(streams, subs, streamIds, resourceIds, missingResources)
    }

    private fun detailsLabel(b: com.moviebox.tv.backend.ParsedBadges): String =
        listOfNotNull(
            b.resolution.takeIf { it > 0 }?.let { "${it}p" },
            b.codec,
            b.source
        ).joinToString(" ").ifBlank { "Stream" }
}
