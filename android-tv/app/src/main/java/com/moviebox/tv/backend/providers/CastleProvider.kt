package com.moviebox.tv.backend.providers

import android.util.Base64
import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderDub
import com.moviebox.tv.backend.ProviderSeason
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin Castle provider ported from AnyFilm (CastleNetworkClient).
 * Supports AES-CBC encrypted API responses, multi-host failover, multi-audio dubs,
 * multi-season series, 1080p CDN probing, and in-memory preview HLS playlist expansion.
 */
class CastleProvider : BackendProvider {
    override val label: String = "Castle"
    override val key: String = "castle"

    companion object {
        const val CASTLE_UA = "okhttp/4.9.0"

        private val BASE_URLS = listOf(
            "https://api.hwnou.com",
            "https://api.flucn.com",
            "https://api.fszcxy.com",
            "https://api.castlemov.in"
        )

        private const val CHANNEL = "IndiaA"
        private const val CLIENT_TYPE = "1"
        private const val LANG = "en-US"
        private const val PACKAGE_NAME = "com.external.castle"
        private const val APK_SIGN_KEY = "ED0955EB04E67A1D9F3305B95454FED485261475"
        private val JNI_SUFFIX = "T!BgJB".toByteArray(Charsets.UTF_8)
        private val JNI_SUFFIX_TV = "w4rQ=n".toByteArray(Charsets.UTF_8)

        private val SEGMENT_PATTERN = Pattern.compile("""(\d+)\.(jpg|ts|mp4|aac)(\?.*)?$""")

        val KNOWN_LANGUAGE_IDS = mapOf(
            "english" to "1003",
            "hindi" to "1018",
            "tamil" to "1033",
            "telugu" to "1037",
            "malayalam" to "1039",
            "kannada" to "1035",
            "marathi" to "1038",
            "punjabi" to "1063",
            "bengali" to "1041",
            "japanese" to "1004",
            "korean" to "1005",
            "chinese" to "1002"
        )

        private val httpClient by lazy {
            NetworkModule.sharedClient.newBuilder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        @Volatile
        private var activeBaseUrl: String? = null

        @Volatile
        private var activeAesKey: ByteArray? = null

        @Volatile
        private var activeTvAesKey: ByteArray? = null

        val inMemoryPlaylists = ConcurrentHashMap<String, ByteArray>()
        private val movieSegmentCountCache = ConcurrentHashMap<String, Int>()

        fun getInMemoryPlaylist(url: String?): ByteArray? {
            if (url.isNullOrBlank()) return null
            inMemoryPlaylists[url]?.let { return it }
            val stripped = url.substringBefore("?")
            inMemoryPlaylists[stripped]?.let { return it }
            return inMemoryPlaylists.entries.firstOrNull { (k, _) ->
                val kClean = k.substringBefore("?")
                kClean == stripped || (
                    kClean.contains("/hls_mps/") && stripped.contains("/hls_mps/") &&
                        kClean.takeLast(30) == stripped.takeLast(30)
                    )
            }?.value
        }

        fun hasInMemoryPlaylist(url: String?): Boolean = getInMemoryPlaylist(url) != null

        internal fun decodeBase64(input: String): ByteArray {
            return try {
                Base64.decode(input, Base64.DEFAULT)
                    ?: java.util.Base64.getMimeDecoder().decode(input)
            } catch (_: Throwable) {
                java.util.Base64.getMimeDecoder().decode(input)
            }
        }

        internal fun deriveAesKey(keyB64: String, suffix: ByteArray): ByteArray {
            val raw = decodeBase64(keyB64)
            val full = ByteArray(raw.size + suffix.size)
            System.arraycopy(raw, 0, full, 0, raw.size)
            System.arraycopy(suffix, 0, full, raw.size, suffix.size)
            val derived = ByteArray(16)
            System.arraycopy(full, 0, derived, 0, minOf(16, full.size))
            return derived
        }

        fun browsePresets(): List<String> = listOf("Trending", "Movies", "Web Series", "Anime")
    }

    @Synchronized
    private fun resetKeysIfMatching(failedHost: String?) {
        if (failedHost == null || activeBaseUrl == failedHost) {
            activeBaseUrl = null
            activeAesKey = null
            activeTvAesKey = null
        }
    }

    @Synchronized
    private fun ensureKeysInitialized(excludeHost: String? = null): Boolean {
        if (activeBaseUrl != null && activeAesKey != null && activeBaseUrl != excludeHost) return true

        val orderedHosts = if (excludeHost != null) {
            BASE_URLS.filter { it != excludeHost } + BASE_URLS.filter { it == excludeHost }
        } else {
            BASE_URLS
        }
        for (host in orderedHosts) {
            try {
                val urlMobile = "$host/v0.1/system/getSecurityKey/1?channel=$CHANNEL&clientType=$CLIENT_TYPE&lang=$LANG"
                val reqMobile = Request.Builder()
                    .url(urlMobile)
                    .header("User-Agent", CASTLE_UA)
                    .build()

                httpClient.newCall(reqMobile).execute().use { respMobile ->
                    if (respMobile.isSuccessful) {
                        val bodyMobile = respMobile.body?.string()
                        if (!bodyMobile.isNullOrBlank()) {
                            val jsonMobile = JSONObject(bodyMobile)
                            if (jsonMobile.optInt("code") == 200) {
                                activeBaseUrl = host
                                activeAesKey = deriveAesKey(jsonMobile.getString("data"), JNI_SUFFIX)
                            }
                        }
                    }
                }

                runCatching {
                    val urlTv = "$host/v0.1/system/getSecurityKey/6?channel=$CHANNEL&clientType=6&lang=$LANG"
                    val reqTv = Request.Builder()
                        .url(urlTv)
                        .header("User-Agent", CASTLE_UA)
                        .build()
                    httpClient.newCall(reqTv).execute().use { respTv ->
                        if (respTv.isSuccessful) {
                            val bodyTv = respTv.body?.string()
                            if (!bodyTv.isNullOrBlank()) {
                                val jsonTv = JSONObject(bodyTv)
                                if (jsonTv.optInt("code") == 200) {
                                    activeTvAesKey = deriveAesKey(jsonTv.getString("data"), JNI_SUFFIX_TV)
                                }
                            }
                        }
                    }
                }

                if (activeBaseUrl != null && activeAesKey != null) {
                    return true
                }
            } catch (_: Exception) {
                // Try next failover host.
            }
        }
        return false
    }

    private fun decryptPayload(encryptedB64: String, useTvKey: Boolean = false): JSONObject? {
        val primaryKey = (if (useTvKey) activeTvAesKey else activeAesKey) ?: activeAesKey ?: activeTvAesKey ?: return null
        val fallbackKey = if (primaryKey === activeTvAesKey) activeAesKey else activeTvAesKey

        val trimmed = encryptedB64.trim()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            return runCatching { JSONObject(trimmed) }.getOrNull()
        }

        fun tryKey(keyBytes: ByteArray): JSONObject? = runCatching {
            val ct = decodeBase64(trimmed)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(keyBytes))
            val pt = cipher.doFinal(ct)
            JSONObject(String(pt, Charsets.UTF_8))
        }.getOrNull()

        return tryKey(primaryKey) ?: fallbackKey?.let { tryKey(it) }
    }

    private fun buildUrl(base: String, endpoint: String, params: Map<String, String>): String? {
        val builder = "$base/$endpoint".toHttpUrlOrNull()?.newBuilder() ?: return null
        val allParams = params + mapOf(
            "channel" to CHANNEL,
            "clientType" to CLIENT_TYPE,
            "lang" to LANG,
            "packageName" to PACKAGE_NAME
        )
        for ((k, v) in allParams) {
            builder.addEncodedQueryParameter(
                URLEncoder.encode(k, "UTF-8"),
                URLEncoder.encode(v, "UTF-8")
            )
        }
        return builder.build().toString()
    }

    private fun executeGet(endpoint: String, params: Map<String, String>): JSONObject? {
        var failedHost: String? = null
        for (attempt in 0 until 2) {
            if (!ensureKeysInitialized(excludeHost = failedHost)) return null
            val base = activeBaseUrl ?: return null
            val url = buildUrl(base, endpoint, params) ?: return null
            val decoded = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", CASTLE_UA)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string() ?: return@use null
                    decryptPayload(body)
                }
            }.getOrNull()
            if (decoded != null) return decoded
            failedHost = base
            resetKeysIfMatching(base)
        }
        return null
    }

    private fun executePost(endpoint: String, params: Map<String, String>, bodyJson: JSONObject): JSONObject? {
        var failedHost: String? = null
        for (attempt in 0 until 2) {
            if (!ensureKeysInitialized(excludeHost = failedHost)) return null
            val base = activeBaseUrl ?: return null
            val url = buildUrl(base, endpoint, params) ?: return null
            val decoded = runCatching {
                val mediaType = "application/json; charset=utf-8".toMediaType()
                val req = Request.Builder()
                    .url(url)
                    .post(bodyJson.toString().toRequestBody(mediaType))
                    .header("User-Agent", CASTLE_UA)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string() ?: return@use null
                    decryptPayload(body)
                }
            }.getOrNull()
            if (decoded != null) return decoded
            failedHost = base
            resetKeysIfMatching(base)
        }
        return null
    }

    private fun expandPreviewPlaylistInMemory(previewUrl: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(previewUrl)
                .header("User-Agent", CASTLE_UA)
                .build()
            val rawContent = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            } ?: return null
            val lines = rawContent.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val segLines = lines.filter { !it.startsWith("#") }
            if (segLines.isEmpty()) return null

            val rawLastSegUrl = segLines.last()
            val lastSegUrl = previewUrl.toHttpUrlOrNull()?.resolve(rawLastSegUrl)?.toString() ?: rawLastSegUrl
            val matcher = SEGMENT_PATTERN.matcher(lastSegUrl)
            if (!matcher.find()) return null

            val lastNum = matcher.group(1)?.toIntOrNull() ?: return null
            val ext = matcher.group(2) ?: return null
            val query = matcher.group(3) ?: ""
            val baseUrlPart = lastSegUrl.substring(0, matcher.start(1))

            val movieKey = if (baseUrlPart.contains("/hls_mps/")) {
                baseUrlPart.substringAfter("/hls_mps/").substringBefore("/")
            } else {
                baseUrlPart.substringBeforeLast("/").substringAfterLast("/")
            }

            fun segmentExists(num: Int): Boolean {
                val segUrl = "$baseUrlPart$num.$ext$query"
                return runCatching {
                    val headReq = Request.Builder()
                        .url(segUrl)
                        .head()
                        .header("User-Agent", CASTLE_UA)
                        .build()
                    httpClient.newCall(headReq).execute().use { it.isSuccessful }
                }.getOrDefault(false)
            }

            var finalSeg = movieSegmentCountCache[movieKey]
            if (finalSeg == null) {
                if (!segmentExists(lastNum + 1)) return null
                val step = 500
                var low = lastNum
                var high = lastNum + step
                while (segmentExists(high)) {
                    low = high
                    high += step
                }
                while (low < high) {
                    val mid = (low + high + 1) / 2
                    if (segmentExists(mid)) {
                        low = mid
                    } else {
                        high = mid - 1
                    }
                }
                finalSeg = low
                movieSegmentCountCache[movieKey] = finalSeg
            }

            var sumDur = 0.0
            var countDur = 0
            for (line in lines) {
                if (line.startsWith("#EXTINF:")) {
                    val dur = line.substringAfter(":").substringBefore(",").toDoubleOrNull()
                    if (dur != null) {
                        sumDur += dur
                        countDur++
                    }
                }
            }
            val avgDur = if (countDur > 0) sumDur / countDur else 3.018
            val extinfLine = String.format(Locale.US, "#EXTINF:%.6f,", avgDur)

            val reconstructed = ArrayList<String>(lines.size + ((finalSeg - lastNum).coerceAtLeast(0) * 2) + 2)
            for (line in lines) {
                if (line == "#EXT-X-ENDLIST") continue
                reconstructed.add(line)
            }
            for (n in (lastNum + 1)..finalSeg) {
                reconstructed.add(extinfLine)
                reconstructed.add("$baseUrlPart$n.$ext$query")
            }
            reconstructed.add("#EXT-X-ENDLIST")

            val fullM3u8 = reconstructed.joinToString("\n")
            val bytes = fullM3u8.toByteArray(Charsets.UTF_8)
            inMemoryPlaylists[previewUrl] = bytes
            inMemoryPlaylists[previewUrl.substringBefore("?")] = bytes
            fullM3u8
        }.getOrNull()
    }

    private fun mapContentItem(item: JSONObject): ProviderCatalogItem? {
        val movieIdVal = item.optString("movieId", "").trim()
        val idVal = if (movieIdVal.isNotBlank() && movieIdVal != "null" && movieIdVal != "0") {
            movieIdVal
        } else {
            item.optString("id", item.optString("redirectId", "")).trim()
        }
        if (idVal.isBlank() || idVal == "null") return null

        val title = item.optString("title", item.optString("name", "")).trim()
        if (title.isEmpty()) return null
        val cover = item.optString("coverVerticalImage", "").ifBlank {
            item.optString("coverImage", "").ifBlank {
                item.optString("coverHorizontalImage", "")
            }
        }.ifBlank { null }
        val score = item.optDouble("score", 0.0)
        val scoreStr = if (score > 0.0) String.format(Locale.US, "%.1f", score) else null
        val movieType = item.optInt("movieType", 2)
        val isTv = movieType == 1 || movieType == 3 || movieType == 5

        val pubTime = item.optLong("publishTime", 0L)
        val yearStr = if (pubTime > 0L) {
            runCatching { SimpleDateFormat("yyyy", Locale.US).format(Date(pubTime)) }.getOrDefault("")
        } else {
            ""
        }

        return ProviderCatalogItem(
            id = idVal,
            provider = label,
            title = title,
            year = yearStr,
            series = isTv,
            image = cover,
            rating = scoreStr
        )
    }

    private fun fetchCategoryList(typeId: Int, page: Int, size: Int = 30): List<ProviderCatalogItem> {
        val params = mutableMapOf(
            "mode" to "0",
            "page" to page.toString(),
            "size" to size.toString()
        )
        if (typeId > 0) {
            params["items[0].level"] = "1"
            params["items[0].value"] = typeId.toString()
        }
        val json = executeGet("film-api/v1.1.0/movie/getMovieBySearchCondition", params) ?: return emptyList()
        val rows = json.optJSONObject("data")?.optJSONArray("rows") ?: return emptyList()
        val out = ArrayList<ProviderCatalogItem>(rows.length())
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            mapContentItem(item)?.let { out.add(it) }
        }
        return out.distinctBy { it.id }
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val preset = tabId.removePrefix("preset:").takeIf { tabId.startsWith("preset:") }?.toIntOrNull()
        return when (preset) {
            1 -> fetchCategoryList(2, page) // Movies
            2 -> fetchCategoryList(1, page) // Web Series
            3 -> fetchCategoryList(5, page) // Anime
            else -> {
                val params = mapOf(
                    "locationId" to "1001",
                    "mode" to "1",
                    "page" to page.toString(),
                    "size" to "30"
                )
                val json = executeGet("film-api/v0.1/category/home", params)
                val rows = json?.optJSONObject("data")?.optJSONArray("rows")
                if (rows == null || rows.length() == 0) {
                    return fetchCategoryList(0, page)
                }
                val out = mutableListOf<ProviderCatalogItem>()
                val seen = HashSet<String>()
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val contents = row.optJSONArray("contents") ?: continue
                    for (j in 0 until contents.length()) {
                        val obj = contents.optJSONObject(j) ?: continue
                        val mapped = mapContentItem(obj) ?: continue
                        if (seen.add(mapped.id)) out.add(mapped)
                    }
                }
                out
            }
        }
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        if (query.isBlank()) return emptyList()
        val params = mapOf(
            "keyword" to query.trim(),
            "mode" to "1",
            "page" to page.toString(),
            "size" to "30"
        )
        val json = executeGet("film-api/v1.1.0/movie/searchByKeyword", params) ?: return emptyList()
        val rows = json.optJSONObject("data")?.optJSONArray("rows") ?: return emptyList()
        val out = ArrayList<ProviderCatalogItem>(rows.length())
        for (i in 0 until rows.length()) {
            val obj = rows.optJSONObject(i) ?: continue
            mapContentItem(obj)?.let { out.add(it) }
        }
        return out.distinctBy { it.id }
    }

    private fun splitSubjectAndLang(subjectId: String): Pair<String, String?> {
        val raw = subjectId.removePrefix("castle_")
        val idx = raw.indexOf("|lang=")
        return if (idx >= 0) {
            raw.substring(0, idx) to raw.substring(idx + 6).ifBlank { null }
        } else {
            raw to null
        }
    }

    override fun details(subjectId: String): ProviderDetails {
        val (cleanId, selectedLangId) = splitSubjectAndLang(subjectId)
        val json = executeGet("film-api/v1.9.9/movie", mapOf("movieId" to cleanId))
            ?: throw IllegalStateException("Could not load Castle title details.")
        val dataObj = json.optJSONObject("data")
            ?: throw IllegalStateException("Castle title details were empty.")

        val idStr = dataObj.optString("id", cleanId).ifBlank { cleanId }
        val title = dataObj.optString("title", dataObj.optString("name", "Unknown"))
        val score = dataObj.optDouble("score", 0.0)
        val scoreStr = if (score > 0.0) String.format(Locale.US, "%.1f", score) else null
        val brief = dataObj.optString("briefIntroduction", dataObj.optString("introduction", "")).ifBlank { null }
        val movieType = dataObj.optInt("movieType", 2)
        val isTv = movieType == 1 || movieType == 3 || movieType == 5
        val coverV = dataObj.optString("coverVerticalImage", dataObj.optString("coverImage", "")).ifBlank { null }

        val pubTime = dataObj.optLong("publishTime", 0L)
        val yearStr = if (pubTime > 0L) {
            runCatching { SimpleDateFormat("yyyy", Locale.US).format(Date(pubTime)) }.getOrNull()
        } else null

        val genres = mutableListOf<String>()
        val tagsArr = dataObj.optJSONArray("tags")
        if (tagsArr != null) {
            for (i in 0 until tagsArr.length()) {
                val tagName = tagsArr.optJSONObject(i)?.optString("name")?.trim()
                if (!tagName.isNullOrBlank()) genres.add(tagName)
            }
        }

        val episodesArr = dataObj.optJSONArray("episodes")
        val currentEpNums = mutableListOf<Int>()
        if (episodesArr != null) {
            for (i in 0 until episodesArr.length()) {
                val epObj = episodesArr.optJSONObject(i) ?: continue
                currentEpNums.add(epObj.optInt("number", i + 1))
            }
        }

        val seasons = mutableListOf<ProviderSeason>()
        val seasonsArr = dataObj.optJSONArray("seasons")
        if (seasonsArr != null && seasonsArr.length() > 0) {
            var matchedCurrent = false
            for (i in 0 until seasonsArr.length()) {
                val sObj = seasonsArr.optJSONObject(i) ?: continue
                val sNum = sObj.optInt("number", i + 1)
                val sMovieId = sObj.optString("movieId", "")
                val isCurrent = (!matchedCurrent && sMovieId == idStr) ||
                    (!matchedCurrent && i == 0 && currentEpNums.isNotEmpty() &&
                        (0 until seasonsArr.length()).none { idx -> seasonsArr.optJSONObject(idx)?.optString("movieId") == idStr })
                if (isCurrent && currentEpNums.isNotEmpty()) {
                    matchedCurrent = true
                    seasons.add(ProviderSeason(sNum, currentEpNums))
                } else {
                    val sEpCount = sObj.optInt("episodeCount", 0)
                    val epNums = if (sEpCount > 0) (1..sEpCount).toList() else listOf(1)
                    seasons.add(ProviderSeason(sNum, epNums))
                }
            }
        } else if (currentEpNums.isNotEmpty()) {
            seasons.add(ProviderSeason(1, currentEpNums))
        }

        // Collect audio / language tracks as switchable dubs
        val dubs = mutableListOf<ProviderDub>()
        val seenLangIds = HashSet<String>()
        val seenLangNames = HashSet<String>()

        fun addLang(lId: String, lName: String) {
            val cleanName = lName.trim()
            val cleanLangId = lId.trim()
            if (cleanName.isEmpty() || cleanLangId.isEmpty()) return
            if (seenLangIds.add(cleanLangId) && seenLangNames.add(cleanName.lowercase(Locale.US))) {
                dubs.add(ProviderDub(label = cleanName, subjectId = "$idStr|lang=$cleanLangId"))
            }
        }

        val tracksArr = episodesArr?.optJSONObject(0)?.optJSONArray("tracks")
        if (tracksArr != null) {
            for (i in 0 until tracksArr.length()) {
                val tObj = tracksArr.optJSONObject(i) ?: continue
                addLang(tObj.optString("languageId"), tObj.optString("languageName"))
            }
        }
        val languagesArr = dataObj.optJSONArray("languages")
        if (languagesArr != null) {
            for (i in 0 until languagesArr.length()) {
                val lName = languagesArr.optString(i).trim()
                if (lName.isNotEmpty()) {
                    val lId = KNOWN_LANGUAGE_IDS[lName.lowercase(Locale.US)] ?: lName
                    addLang(lId, lName)
                }
            }
        }

        val effectiveId = if (!selectedLangId.isNullOrBlank()) {
            "$idStr|lang=$selectedLangId"
        } else {
            idStr
        }

        return ProviderDetails(
            id = effectiveId,
            provider = label,
            title = title,
            year = yearStr,
            rating = scoreStr,
            genres = genres,
            description = brief,
            image = coverV,
            series = isTv || seasons.size > 1 || currentEpNums.size > 1,
            seasons = seasons,
            dubs = dubs
        )
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val (cleanId, langHint) = splitSubjectAndLang(details.id)
        val detailJson = executeGet("film-api/v1.9.9/movie", mapOf("movieId" to cleanId))
            ?: return emptyList<ProviderStream>() to emptyList()
        val dataObj = detailJson.optJSONObject("data")
            ?: return emptyList<ProviderStream>() to emptyList()

        var targetMovieId = cleanId
        val seasonsArr = dataObj.optJSONArray("seasons")
        if (seasonsArr != null && seasonsArr.length() > 0 && season > 0) {
            for (i in 0 until seasonsArr.length()) {
                val sObj = seasonsArr.optJSONObject(i) ?: continue
                if (sObj.optInt("number") == season) {
                    targetMovieId = sObj.optString("movieId", cleanId).ifBlank { cleanId }
                    break
                }
            }
        }

        val targetDataObj = if (targetMovieId != cleanId) {
            executeGet("film-api/v1.9.9/movie", mapOf("movieId" to targetMovieId))
                ?.optJSONObject("data") ?: dataObj
        } else {
            dataObj
        }

        val episodesArr = targetDataObj.optJSONArray("episodes")
        var epId = targetMovieId
        var foundEp: JSONObject? = null
        if (episodesArr != null && episodesArr.length() > 0) {
            val targetEp = if (episode > 0) episode else 1
            for (i in 0 until episodesArr.length()) {
                val e = episodesArr.optJSONObject(i) ?: continue
                if (e.optInt("number") == targetEp) {
                    foundEp = e
                    break
                }
            }
            if (foundEp == null) foundEp = episodesArr.optJSONObject(0)
            epId = foundEp?.optString("id", targetMovieId)?.ifBlank { targetMovieId } ?: targetMovieId
        }

        var langId: String? = null
        var langDisplay: String? = null
        if (!langHint.isNullOrBlank()) {
            if (langHint.all { it.isDigit() }) {
                langId = langHint
                langDisplay = details.dubs.firstOrNull { it.subjectId.endsWith("|lang=$langHint") }?.label
            } else {
                val tracks = foundEp?.optJSONArray("tracks")
                if (tracks != null) {
                    for (i in 0 until tracks.length()) {
                        val t = tracks.optJSONObject(i) ?: continue
                        if (t.optString("languageName").equals(langHint, ignoreCase = true) ||
                            t.optString("languageId") == langHint ||
                            t.optString("abbreviate").equals(langHint, ignoreCase = true)
                        ) {
                            langId = t.optString("languageId")
                            langDisplay = t.optString("languageName").ifBlank { langHint }
                            break
                        }
                    }
                }
                if (langId == null) {
                    langId = KNOWN_LANGUAGE_IDS[langHint.lowercase(Locale.US)]
                    langDisplay = langHint
                }
            }
        }

        fun fetchVideoData(includeLangId: String?): JSONObject? {
            val body = JSONObject().apply {
                put("mode", "1")
                put("appMarket", "GuanWang")
                put("clientType", CLIENT_TYPE)
                put("woolUser", "false")
                put("apkSignKey", APK_SIGN_KEY)
                put("androidVersion", "13")
                put("movieId", targetMovieId)
                put("episodeId", epId)
                put("isNewUser", "true")
                put("resolution", "2")
                put("packageName", PACKAGE_NAME)
                if (!includeLangId.isNullOrBlank()) {
                    put("languageId", includeLangId)
                }
            }
            return executePost("film-api/v2.0.1/movie/getVideo2", emptyMap(), body)?.optJSONObject("data")
        }

        var streamData = fetchVideoData(langId)
        var baseVideoUrl = streamData?.optString("videoUrl", "")?.trim().orEmpty()
        if (baseVideoUrl.isEmpty() && !langId.isNullOrBlank()) {
            streamData = fetchVideoData(null)
            baseVideoUrl = streamData?.optString("videoUrl", "")?.trim().orEmpty()
        }
        if (streamData == null || baseVideoUrl.isEmpty()) return emptyList<ProviderStream>() to emptyList()

        val isSignedUrl = baseVideoUrl.contains("Signature=", ignoreCase = true) ||
            baseVideoUrl.contains("KeyName=", ignoreCase = true) ||
            baseVideoUrl.contains("Expires=", ignoreCase = true)

        val headers = listOf("User-Agent" to CASTLE_UA)
        val streams = mutableListOf<ProviderStream>()

        if (!isSignedUrl && baseVideoUrl.contains("/720/")) {
            val candidate1080 = baseVideoUrl.replace("/720/", "/1080/")
            val is1080Ok = runCatching {
                val probeReq = Request.Builder().url(candidate1080).head().header("User-Agent", CASTLE_UA).build()
                httpClient.newCall(probeReq).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (is1080Ok) {
                streams.add(
                    ProviderStream(
                        url = candidate1080,
                        server = "Castle 1080p",
                        addon = label,
                        resolution = 1080,
                        source = "HLS",
                        language = langDisplay,
                        headers = headers
                    )
                )
            }
        }

        streams.add(
            ProviderStream(
                url = baseVideoUrl,
                server = "Castle 720p",
                addon = label,
                resolution = 720,
                source = "HLS",
                language = langDisplay,
                headers = headers
            )
        )

        if (!isSignedUrl && baseVideoUrl.contains("/720/")) {
            val p480 = baseVideoUrl.replace("/720/", "/480/")
            streams.add(
                ProviderStream(
                    url = p480,
                    server = "Castle 480p",
                    addon = label,
                    resolution = 480,
                    source = "HLS",
                    language = langDisplay,
                    headers = headers
                )
            )
        }

        val subtitles = mutableListOf<ProviderSubtitle>()
        val subsArr = streamData.optJSONArray("subtitles")
        if (subsArr != null) {
            for (i in 0 until subsArr.length()) {
                val s = subsArr.optJSONObject(i) ?: continue
                val subUrl = s.optString("url", "").trim()
                val langTitle = s.optString("title", "English").ifBlank { "English" }
                if (subUrl.isNotEmpty()) {
                    subtitles.add(ProviderSubtitle(name = langTitle, url = subUrl))
                }
            }
        }

        return streams to subtitles
    }

    override fun resolveStream(stream: ProviderStream): ProviderStream {
        if (stream.url.contains("index_preview", ignoreCase = true) && !hasInMemoryPlaylist(stream.url)) {
            expandPreviewPlaylistInMemory(stream.url)
        }
        return stream
    }

    fun fetchSeasonEpisodes(subjectId: String, season: Int): List<Int>? {
        val (cleanId, _) = splitSubjectAndLang(subjectId)
        val detailJson = executeGet("film-api/v1.9.9/movie", mapOf("movieId" to cleanId)) ?: return null
        val dataObj = detailJson.optJSONObject("data") ?: return null
        var targetMovieId = cleanId
        val seasonsArr = dataObj.optJSONArray("seasons")
        if (seasonsArr != null && seasonsArr.length() > 0) {
            for (i in 0 until seasonsArr.length()) {
                val sObj = seasonsArr.optJSONObject(i) ?: continue
                if (sObj.optInt("number") == season) {
                    targetMovieId = sObj.optString("movieId", cleanId).ifBlank { cleanId }
                    break
                }
            }
        }
        val targetData = if (targetMovieId != cleanId) {
            executeGet("film-api/v1.9.9/movie", mapOf("movieId" to targetMovieId))?.optJSONObject("data") ?: dataObj
        } else {
            dataObj
        }
        val epsArr = targetData.optJSONArray("episodes") ?: return null
        val nums = mutableListOf<Int>()
        for (i in 0 until epsArr.length()) {
            val e = epsArr.optJSONObject(i) ?: continue
            nums.add(e.optInt("number", i + 1))
        }
        return nums.takeIf { it.isNotEmpty() }
    }
}
