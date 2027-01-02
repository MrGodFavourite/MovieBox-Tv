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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * MovieBox provider with both Mobile BFF and full H5 Web API resolution
 * (ported from `main`'s `website.rs` and `H5StreamResolver` / `PlaybackRequestPatch`):
 * - Home: Mobile `tab-operating` with H5 `trending` + `h5-api/home` fallback
 * - Search: Mobile `subject-api/search/v2` with H5 `h5-api/subject/search` fallback
 * - Details: Mobile `subject-api/get` + `season-info` with H5 `web/subject/detail` fallback
 * - Streams: Mobile `play-info/v2`, `resource/v2`, `resource-position/v2`, full H5 `web/subject/play`
 *   + `web/subject/download` (using `detail_path`, SPA referer, `X-No-High-Risk-Restrict: 1`, and
 *   `(0,0) <-> (1,1)` fallback), and TV BFF `play-info/v2`
 * - Subtitles: Mobile `get-stream-captions` / `get-ext-captions` + H5 `web/subject/caption`
 */
class MovieBoxProvider(
    val client: MovieBoxClient = MovieBoxClient()
) : BackendProvider {
    override val label: String = "MovieBox"
    override val key: String = "moviebox"

    companion object {
        private const val H5_WEB_BASE = "https://h5.aoneroom.com"
        private const val H5_API_BASE = "https://h5-api.aoneroom.com"
        private const val H5_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        const val H5_CDN_PRIMARY_REFERER = "https://123movienow.cc/"
        const val H5_WEB_REFERER_ROOT = "https://h5.aoneroom.com/"
        private val LOW_PATH_RE = Regex("""/low/\d+p/""", RegexOption.IGNORE_CASE)
        private val PLACEHOLDER_MARKERS = listOf(
            "macdn.aoneroom.com",
            "b164fbfb4347792950bdfbfb563d39d9",
            "please_update",
            "update_app"
        )
    }

    private val detailPathCache = ConcurrentHashMap<String, String>()
    private val subjectTitleCache = ConcurrentHashMap<String, String>()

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

    private fun harvestSubjectMeta(o: JSONObject) {
        val sid = o.optString("subjectId", o.optString("id", "")).trim()
        if (sid.isEmpty()) return
        val dp = o.optString("detailPath", "").trim()
        if (dp.isNotEmpty()) detailPathCache[sid] = dp
        val title = o.optString("title", o.optString("name", "")).trim()
        if (title.isNotEmpty()) subjectTitleCache[sid] = title
    }

    private fun parseSubject(o: JSONObject): ProviderCatalogItem? {
        harvestSubjectMeta(o)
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

    private fun fetchH5Json(url: String, referer: String = H5_WEB_REFERER_ROOT): JSONObject? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", H5_MOBILE_UA)
            .header("Accept", "application/json")
            .header("Referer", referer)
            .header("Origin", H5_WEB_BASE)
            .header("X-No-High-Risk-Restrict", "1")
            .get()
            .build()
        return runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty().trim()
                if (!body.startsWith("{")) return@use null
                JSONObject(body)
            }
        }.getOrNull()
    }

    private fun postH5Json(url: String, bodyJson: JSONObject, referer: String = H5_WEB_REFERER_ROOT): JSONObject? {
        val mediaType = "application/json".toMediaType()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", H5_MOBILE_UA)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("Referer", referer)
            .header("Origin", H5_WEB_BASE)
            .header("X-No-High-Risk-Restrict", "1")
            .post(bodyJson.toString().toByteArray(Charsets.UTF_8).toRequestBody(mediaType))
            .build()
        return runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty().trim()
                if (!body.startsWith("{")) return@use null
                JSONObject(body)
            }
        }.getOrNull()
    }

    private fun resolveDetailPath(subjectId: String): String {
        detailPathCache[subjectId]?.takeIf { it.isNotBlank() }?.let { return it }

        // 1. Direct H5 detail lookup
        val detailJson = fetchH5Json("$H5_WEB_BASE/wefeed-h5-bff/web/subject/detail?subjectId=${enc(subjectId)}")
        val data = detailJson?.optJSONObject("data")
        val subj = data?.optJSONObject("subject") ?: data
        if (subj != null) {
            harvestSubjectMeta(subj)
            val dp = subj.optString("detailPath", "").trim()
            if (dp.isNotEmpty()) return dp
        }

        // 2. Search H5 by cached title if direct detail lacked detailPath
        val cachedTitle = subjectTitleCache[subjectId]
        if (!cachedTitle.isNullOrBlank()) {
            val payload = JSONObject().apply {
                put("keyword", cachedTitle)
                put("page", 1)
                put("perPage", 20)
                put("subjectType", 0)
            }
            val searchJson = postH5Json("$H5_API_BASE/wefeed-h5api-bff/subject/search", payload)
            val sData = searchJson?.optJSONObject("data")
            val items = sData?.optJSONArray("items")
                ?: sData?.optJSONArray("results")?.optJSONObject(0)?.optJSONArray("subjects")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    harvestSubjectMeta(obj)
                }
            }
            detailPathCache[subjectId]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return ""
    }

    private fun h5PageReferer(subjectId: String, detailPath: String): String {
        return if (detailPath.isNotBlank()) {
            "$H5_WEB_BASE/spa/videoPlayPage/movies/${enc(detailPath)}?id=${enc(subjectId)}&type=/movie/detail"
        } else {
            H5_WEB_REFERER_ROOT
        }
    }

    private fun collectHomepageItems(data: JSONObject): List<ProviderCatalogItem> {
        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()

        fun addSubject(s: JSONObject?) {
            val item = s?.let { parseSubject(it) } ?: return
            if (seen.add(item.id)) out.add(item)
        }

        data.optJSONArray("subjectList")?.let { arr ->
            for (i in 0 until arr.length()) addSubject(arr.optJSONObject(i))
        }
        val groups = data.optJSONArray("items")
            ?: data.optJSONArray("operatingList")
            ?: return out
        for (i in 0 until groups.length()) {
            val group = groups.optJSONObject(i) ?: continue
            if (group.has("subjectId") && group.has("title")) {
                addSubject(group)
            }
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

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val trimmedTab = tabId.trim()
        val safeTab = if (
            trimmedTab.isEmpty() ||
            trimmedTab.startsWith("preset:", ignoreCase = true)
        ) {
            "2"
        } else {
            trimmedTab
        }
        val safePage = page.coerceAtLeast(1)

        // 1. Primary Mobile BFF
        val raw = client.get("/wefeed-mobile-bff/tab-operating?page=$safePage&tabId=${enc(safeTab)}&version=")
        val data = client.unwrapData(raw)
        if (data != null) {
            val mobileItems = collectHomepageItems(data)
            if (mobileItems.isNotEmpty()) return mobileItems
        }

        // 2. Fallback: H5 Web Trending
        val h5Trend = fetchH5Json("$H5_WEB_BASE/wefeed-h5-bff/web/subject/trending?page=${safePage - 1}&perPage=36")
        val h5TrendData = h5Trend?.optJSONObject("data")
        if (h5TrendData != null) {
            val items = collectHomepageItems(h5TrendData)
            if (items.isNotEmpty()) return items
        }

        // 3. Fallback: H5 API Home
        if (safePage == 1) {
            val h5Home = fetchH5Json("$H5_API_BASE/wefeed-h5api-bff/home?host=moviebox.ph")
            val h5HomeData = h5Home?.optJSONObject("data")
            if (h5HomeData != null) {
                val items = collectHomepageItems(h5HomeData)
                if (items.isNotEmpty()) return items
            }
        }
        return emptyList()
    }

    private fun parseSearchPayload(data: JSONObject): List<ProviderCatalogItem> {
        val subjectsArr: JSONArray? = data.optJSONArray("results")
            ?.optJSONObject(0)
            ?.optJSONArray("subjects")
            ?: data.optJSONArray("items")
            ?: data.optJSONArray("list")
            ?: data.optJSONArray("subjectList")

        if (subjectsArr == null) return emptyList()
        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()
        for (i in 0 until subjectsArr.length()) {
            val item = subjectsArr.optJSONObject(i)?.let { parseSubject(it) } ?: continue
            if (seen.add(item.id)) out.add(item)
        }
        return out
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val body = JSONObject().apply {
            put("keyword", q)
            put("page", page.coerceAtLeast(1))
            put("perPage", 20)
            put("subjectType", 0)
        }

        // 1. Primary Mobile BFF search
        val raw = client.post("/wefeed-mobile-bff/subject-api/search/v2", body)
        val data = client.unwrapData(raw) ?: raw
        if (data != null) {
            val items = parseSearchPayload(data)
            if (items.isNotEmpty()) return items
        }

        // 2. Fallback: H5 API search
        val h5Raw = postH5Json("$H5_API_BASE/wefeed-h5api-bff/subject/search", body)
        val h5Data = h5Raw?.optJSONObject("data") ?: h5Raw
        if (h5Data != null) {
            val items = parseSearchPayload(h5Data)
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    override fun details(subjectId: String): ProviderDetails {
        val raw = client.get("/wefeed-mobile-bff/subject-api/get?subjectId=${enc(subjectId)}")
        var data = client.unwrapData(raw)
        var usedH5 = false
        if (data == null) {
            val h5Detail = fetchH5Json("$H5_WEB_BASE/wefeed-h5-bff/web/subject/detail?subjectId=${enc(subjectId)}")
            data = h5Detail?.optJSONObject("data")
            usedH5 = data != null
        }
        if (data == null) {
            return ProviderDetails(id = subjectId, provider = label, title = subjectTitleCache[subjectId] ?: "MovieBox #$subjectId")
        }
        val subj = data.optJSONObject("subject") ?: data
        harvestSubjectMeta(subj)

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
                harvestSubjectMeta(d)
                val dSid = d.optString("subjectId", "").trim()
                val dLang = d.optString("lanName", d.optString("language", "")).trim()
                if (dSid.isNotEmpty() && dLang.isNotEmpty()) {
                    dubs.add(ProviderDub(dLang, dSid))
                }
            }
        }

        val seasons = mutableListOf<ProviderSeason>()
        if (isSeries) {
            val inlineSeasons = data.optJSONObject("resource")?.optJSONArray("seasons")
            val sArr = if (!usedH5) {
                val seasonRaw = client.get("/wefeed-mobile-bff/subject-api/season-info?subjectId=${enc(subjectId)}")
                val sData = client.unwrapData(seasonRaw)
                sData?.optJSONArray("seasons") ?: sData?.optJSONArray("list") ?: inlineSeasons
            } else {
                inlineSeasons
            }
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
        if (details.title.isNotBlank()) subjectTitleCache.putIfAbsent(sid, details.title)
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
            val parsed = parsePlayInfo(data, "MovieBox", isH5 = false)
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
            val parsed = parsePlayInfo(data, "MovieBox Direct", isH5 = false)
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

        // 3. Full H5 Web API Resolver (matching H5StreamResolver.smali: detailPath + play + download + captions)
        if (allStreams.isEmpty()) {
            val (h5St, h5Subs) = fetchH5Streams(sid, se, ep)
            allStreams.addAll(h5St)
            allSubs.addAll(h5Subs)
        }

        // 4. TV BFF fallback
        if (allStreams.isEmpty()) {
            val tvPath = "/wefeed-tv-bff/subject/play-info/v2?subjectId=${enc(sid)}&se=$se&ep=$ep&vipLevel=1&isVip=true"
            client.get(tvPath, useTvPool = true)?.let { raw ->
                val data = client.unwrapData(raw) ?: raw
                val parsed = parsePlayInfo(data, "MovieBox TV", isH5 = false)
                allStreams.addAll(parsed.streams)
                allSubs.addAll(parsed.subs)
                streamIds.addAll(parsed.streamIds)
                resourceIds.addAll(parsed.resourceIds)
            }
        }

        // 5. Separate caption endpoints when inline captions were absent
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
            val parsed = parsePlayInfo(v2Data, "MovieBox Direct", isH5 = false)
            if (parsed.streams.isNotEmpty()) return parsed
        }
        val v1Raw = client.get("/wefeed-mobile-bff/subject-api/resource-position?$query")
        val v1Data = client.unwrapData(v1Raw)
        if (v1Data != null) {
            return parsePlayInfo(v1Data, "MovieBox Direct", isH5 = false)
        }
        return ParsedPlayResult(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
    }

    private fun fetchH5PlayOnce(subjectId: String, detailPath: String, se: Int, ep: Int, referer: String): ParsedPlayResult? {
        val url = "$H5_WEB_BASE/wefeed-h5-bff/web/subject/play?subjectId=${enc(subjectId)}&se=$se&ep=$ep&detail_path=${enc(detailPath)}"
        val root = fetchH5Json(url, referer) ?: return null
        val data = root.optJSONObject("data") ?: return null
        val parsed = parsePlayInfo(data, "MovieBox H5", isH5 = true)
        return parsed.takeIf { it.streams.isNotEmpty() }
    }

    private fun fetchH5DownloadOnce(subjectId: String, detailPath: String, se: Int, ep: Int, referer: String): ParsedPlayResult? {
        val url = "$H5_WEB_BASE/wefeed-h5-bff/web/subject/download?subjectId=${enc(subjectId)}&se=$se&ep=$ep&detail_path=${enc(detailPath)}"
        val root = fetchH5Json(url, referer) ?: return null
        val data = root.optJSONObject("data") ?: return null
        val parsed = parsePlayInfo(data, "MovieBox H5", isH5 = true)
        return parsed.takeIf { it.streams.isNotEmpty() }
    }

    private fun fetchH5Captions(subjectId: String, streamId: String, detailPath: String, referer: String): List<ProviderSubtitle> {
        val url = "$H5_WEB_BASE/wefeed-h5-bff/web/subject/caption?format=MP4&id=${enc(streamId)}&subjectId=${enc(subjectId)}&detail_path=${enc(detailPath)}"
        val root = fetchH5Json(url, referer) ?: return emptyList()
        val data = root.optJSONObject("data") ?: return emptyList()
        return extractCaptionsFromData(data)
    }

    private fun fetchH5Streams(subjectId: String, se: Int, ep: Int): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val detailPath = resolveDetailPath(subjectId)
        val referer = h5PageReferer(subjectId, detailPath)

        val seEpPairs = buildList {
            add(se to ep)
            if (se == 0 && ep == 0) add(1 to 1)
            else if (se == 1 && (ep == 0 || ep == 1)) add(0 to 0)
        }

        val streams = mutableListOf<ProviderStream>()
        val subs = mutableListOf<ProviderSubtitle>()
        var firstStreamId: String? = null

        for ((s, e) in seEpPairs) {
            val playRes = fetchH5PlayOnce(subjectId, detailPath, s, e, referer)
            if (playRes != null) {
                streams.addAll(playRes.streams)
                subs.addAll(playRes.subs)
                if (firstStreamId == null) firstStreamId = playRes.streamIds.firstOrNull()
                break
            }
        }

        if (streams.isEmpty()) {
            for ((s, e) in seEpPairs) {
                val dlRes = fetchH5DownloadOnce(subjectId, detailPath, s, e, referer)
                if (dlRes != null) {
                    streams.addAll(dlRes.streams)
                    subs.addAll(dlRes.subs)
                    if (firstStreamId == null) firstStreamId = dlRes.streamIds.firstOrNull()
                    break
                }
            }
        }

        if (subs.isEmpty() && !firstStreamId.isNullOrBlank()) {
            subs.addAll(fetchH5Captions(subjectId, firstStreamId, detailPath, referer))
        }

        return streams to subs
    }

    fun isTrapOrPreview(url: String, durationSec: Int, sizeBytes: Long): Boolean {
        val lower = url.lowercase()
        if (PLACEHOLDER_MARKERS.any { lower.contains(it) }) return true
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

    private fun parsePlayInfo(data: JSONObject, sourceLabel: String, isH5: Boolean): ParsedPlayResult {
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
                val headers = if (isH5) {
                    mutableListOf(
                        "User-Agent" to H5_MOBILE_UA,
                        "Referer" to H5_CDN_PRIMARY_REFERER
                    )
                } else {
                    mutableListOf(
                        "User-Agent" to MovieBoxCrypto.PLAYBACK_USER_AGENT,
                        "Referer" to H5_WEB_REFERER_ROOT
                    )
                }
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
