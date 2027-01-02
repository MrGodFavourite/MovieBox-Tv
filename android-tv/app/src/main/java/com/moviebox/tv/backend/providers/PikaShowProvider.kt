package com.moviebox.tv.backend.providers

import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.MetadataParser
import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderSeason
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin PikaShow provider ported from AnyFilm (PikaShowNetworkClient).
 * Connects to `manoda.co` HMAC-SHA256 signed catalogs (`bollywood`, `hollywood`, `series`)
 * with 8-hour disk + memory caching, Layer A XOR link decoding, and Layer B embed/Streamtape resolution.
 */
class PikaShowProvider(private val cacheDir: File) : BackendProvider {
    override val label: String = "PikaShow"
    override val key: String = "pikashow"

    companion object {
        private const val BASE_URL = "https://manoda.co"
        private const val API_KEY = "picashow-api-secret-key"
        private const val BUILD_VER = "2611111"
        private const val CACHE_TTL_MS = 8L * 60 * 60 * 1000L

        private const val WEBVIEW_UA =
            "Mozilla/5.0 (Linux; Android 13; sdk_gphone_x86_64 Build/TE1A.220922.010; wv) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/103.0.5060.71 Mobile Safari/537.36"
        private const val SAFARI_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 13_5_1 like Mac OS X) " +
                "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/13.1.1 Mobile/15E148 Safari/604.1"
        private const val EXOPLAYER_UA = "null/2611111 (Linux;Android 13) ExoPlayerLib/2.18.1"

        private val STREAMTAPE_TOKEN_RE = Regex(
            """document\.getElementById\(['"](?:robotlink|norobotlink)['"]\)\.innerHTML\s*=\s*['"]([^'"]+)['"]\s*\+\s*\(['"]([^'"]+)['"]\)(?:\.substring\((\d+)\))?"""
        )

        private val PLAYER_CFG_PATTERNS = listOf(
            Regex("""let\s+p3\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL),
            Regex("""var\s+p3\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL),
            Regex("""pcData\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL),
            Regex("""new\s+HDVBPlayer\s*\(\s*(\{.*?\})\s*\)""", RegexOption.DOT_MATCHES_ALL)
        )

        fun browsePresets(): List<String> = listOf("Trending", "Bollywood", "Hollywood", "Web Series")

        internal fun hmacSha256Hex(canonical: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(API_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return mac.doFinal(canonical.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        internal fun decodeLayerA(encrypted: String): List<Pair<String, String>> {
            val xorKey = intArrayOf(12425, 12327)
            val sb = StringBuilder(encrypted.length)
            for (i in encrypted.indices) {
                sb.append((encrypted[i].code xor xorKey[i % 2]).toChar())
            }
            var decoded = sb.toString()
            val idx = decoded.indexOf("/v/")
            if (idx >= 0) {
                decoded = decoded.replaceRange(idx, idx + 3, "/e/")
            }
            val parts = decoded.split("$").map { it.trim().replace("\n", "") }.filter { it.isNotEmpty() }
            val result = mutableListOf<Pair<String, String>>()
            var server1Found = false
            var serverIdx = 2
            for (u in parts) {
                if (!server1Found && u.contains("pikachu.app&?sinku")) {
                    result.add("Server1" to u)
                    server1Found = true
                } else {
                    result.add("Server$serverIdx" to u)
                    serverIdx++
                }
            }
            return if (result.size > 1) result.filterNot { it.second.contains("/watch/") } else result
        }

        internal fun parseCookieHeaders(cookie: String, defaultUa: String): List<Pair<String, String>> {
            val headers = linkedMapOf("User-Agent" to defaultUa)
            if (cookie.isNotBlank()) {
                val extraCookies = mutableListOf<String>()
                cookie.split(";").forEach { rawPair ->
                    val pair = rawPair.trim()
                    if (pair.isNotEmpty()) {
                        val lower = pair.lowercase(Locale.US)
                        when {
                            lower.startsWith("user-agent=") -> headers["User-Agent"] = pair.substringAfter("=").trim()
                            lower.startsWith("referer=") -> headers["Referer"] = pair.substringAfter("=").trim()
                            lower.startsWith("origin=") -> headers["Origin"] = pair.substringAfter("=").trim()
                            else -> extraCookies.add(pair)
                        }
                    }
                }
                if (extraCookies.isNotEmpty()) {
                    headers["Cookie"] = extraCookies.joinToString("; ")
                }
            }
            return headers.entries.map { it.key to it.value }
        }
    }

    private val gaid: String = UUID.randomUUID().toString()
    private val uuid: String = UUID.randomUUID().toString()

    @Volatile
    private var hasReportedInit = false

    private val sectionCache = ConcurrentHashMap<String, Pair<Long, List<ProviderCatalogItem>>>()
    private val sectionLocks = ConcurrentHashMap<String, Any>()
    private val rawItemMap = ConcurrentHashMap<String, Pair<Boolean, JSONObject>>()
    private val pool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "pikashow-io").apply { isDaemon = true }
    }

    fun prefetchInBackground() {
        pool.execute { runCatching { getSectionCatalog("series", isTvShow = true) } }
        pool.execute { runCatching { getSectionCatalog("bollywood", isTvShow = false) } }
        pool.execute { runCatching { getSectionCatalog("hollywood", isTvShow = false) } }
    }

    private val httpClient by lazy {
        NetworkModule.sharedClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun buildV1Headers(method: String, path: String): Map<String, String> {
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val canonical = "${method.uppercase(Locale.US)}\n$path\n$ts\n"
        val sig = hmacSha256Hex(canonical)
        val ua = "Pikashow/$BUILD_VER (Android 13; sdk_gphone_x86_64; Channel/pikashow; gaid/$gaid); Uuid/$uuid"
        return mapOf(
            "User-Agent" to ua,
            "X-API-Key" to API_KEY,
            "X-Timestamp" to ts,
            "X-Signature" to sig,
            "Connection" to "Keep-Alive"
        )
    }

    private fun ensureReportInit() {
        if (hasReportedInit) return
        runCatching {
            val path = "/v1/api/report"
            val url = "$BASE_URL$path?event=init&uuid=$uuid&gaid=$gaid&version=$BUILD_VER&channel=pikashow"
            val req = Request.Builder().url(url).apply {
                buildV1Headers("GET", path).forEach { (k, v) -> header(k, v) }
            }.build()
            httpClient.newCall(req).execute().use {
                hasReportedInit = true
            }
        }
    }

    private fun getSectionCatalog(section: String, isTvShow: Boolean): List<ProviderCatalogItem> {
        val now = System.currentTimeMillis()
        val memCached = sectionCache[section]
        if (memCached != null && memCached.second.isNotEmpty() && (now - memCached.first) < CACHE_TTL_MS) {
            return memCached.second
        }
        val lock = sectionLocks.computeIfAbsent(section) { Any() }
        synchronized(lock) {
            return loadSectionCatalogLocked(section, isTvShow)
        }
    }

    private fun loadSectionCatalogLocked(section: String, isTvShow: Boolean): List<ProviderCatalogItem> {
        val now = System.currentTimeMillis()
        val memCached = sectionCache[section]
        if (memCached != null && memCached.second.isNotEmpty() && (now - memCached.first) < CACHE_TTL_MS) {
            return memCached.second
        }

        val diskFile = File(cacheDir, "pikashow_${section}_cache.json")
        if (diskFile.exists()) {
            val age = now - diskFile.lastModified()
            if (age in 0 until CACHE_TTL_MS && diskFile.length() > 100) {
                val parsed = runCatching { parseCatalog(section, isTvShow, diskFile.readText(Charsets.UTF_8)) }.getOrNull()
                if (!parsed.isNullOrEmpty()) {
                    sectionCache[section] = diskFile.lastModified() to parsed
                    return parsed
                }
            }
        }

        val fetched = runCatching {
            ensureReportInit()
            val path = "/v1/api/videos"
            val url = "$BASE_URL$path?type=$section&channel=pikashow"
            val req = Request.Builder().url(url).apply {
                buildV1Headers("GET", path).forEach { (k, v) -> header(k, v) }
            }.build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        }.getOrNull()

        if (!fetched.isNullOrBlank()) {
            val parsed = runCatching { parseCatalog(section, isTvShow, fetched) }.getOrNull()
            if (!parsed.isNullOrEmpty()) {
                sectionCache[section] = System.currentTimeMillis() to parsed
                runCatching {
                    diskFile.parentFile?.mkdirs()
                    diskFile.writeText(fetched, Charsets.UTF_8)
                }
                return parsed
            }
        }

        if (diskFile.exists()) {
            val stale = runCatching { parseCatalog(section, isTvShow, diskFile.readText(Charsets.UTF_8)) }.getOrNull()
            if (!stale.isNullOrEmpty()) {
                sectionCache[section] = diskFile.lastModified() to stale
                return stale
            }
        }

        return memCached?.second.orEmpty()
    }

    private fun parseCatalog(section: String, isTvShow: Boolean, rawJson: String): List<ProviderCatalogItem> {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("series") ?: root.optJSONArray("records") ?: return emptyList()
        val list = ArrayList<ProviderCatalogItem>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val title = obj.optString("t").trim()
            if (title.isEmpty()) continue
            val so = obj.opt("so")?.toString()?.takeIf { it.isNotBlank() && it != "null" } ?: i.toString()
            val id = if (section == "series") "pikashow_$so" else "pikashow_${section}_$so"
            val year = obj.opt("y")?.toString()?.takeIf { it.isNotBlank() && it != "0" && it != "null" }.orEmpty()
            val poster = obj.optString("c").trim().ifBlank { null }?.let { MetadataParser.upgradePosterUrl(it) }

            rawItemMap[id] = isTvShow to obj
            list.add(
                ProviderCatalogItem(
                    id = id,
                    provider = label,
                    title = title,
                    year = year,
                    series = isTvShow,
                    image = poster
                )
            )
        }
        return list
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val preset = tabId.removePrefix("preset:").takeIf { tabId.startsWith("preset:") }?.toIntOrNull()
        val all = when (preset) {
            1 -> getSectionCatalog("bollywood", isTvShow = false)
            2 -> getSectionCatalog("hollywood", isTvShow = false)
            3 -> getSectionCatalog("series", isTvShow = true)
            else -> {
                val fBolly = pool.submit(Callable { getSectionCatalog("bollywood", isTvShow = false) })
                val fHolly = pool.submit(Callable { getSectionCatalog("hollywood", isTvShow = false) })
                val fSeries = pool.submit(Callable { getSectionCatalog("series", isTvShow = true) })
                val bolly = runCatching { fBolly.get(30, TimeUnit.SECONDS) }.getOrDefault(emptyList())
                val holly = runCatching { fHolly.get(30, TimeUnit.SECONDS) }.getOrDefault(emptyList())
                val series = runCatching { fSeries.get(30, TimeUnit.SECONDS) }.getOrDefault(emptyList())
                val mixed = ArrayList<ProviderCatalogItem>()
                val maxLen = maxOf(bolly.size, holly.size, series.size)
                for (i in 0 until minOf(maxLen, 60)) {
                    bolly.getOrNull(i)?.let { mixed.add(it) }
                    holly.getOrNull(i)?.let { mixed.add(it) }
                    series.getOrNull(i)?.let { mixed.add(it) }
                }
                mixed
            }
        }
        val pageSize = 36
        val start = ((page - 1).coerceAtLeast(0)) * pageSize
        if (start >= all.size) return emptyList()
        return all.subList(start, minOf(all.size, start + pageSize))
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return emptyList()
        val fBolly = pool.submit(Callable { getSectionCatalog("bollywood", isTvShow = false) })
        val fHolly = pool.submit(Callable { getSectionCatalog("hollywood", isTvShow = false) })
        val fSeries = pool.submit(Callable { getSectionCatalog("series", isTvShow = true) })
        val all = runCatching { fBolly.get(30, TimeUnit.SECONDS) }.getOrDefault(emptyList()) +
            runCatching { fHolly.get(30, TimeUnit.SECONDS) }.getOrDefault(emptyList()) +
            runCatching { fSeries.get(30, TimeUnit.SECONDS) }.getOrDefault(emptyList())
        val matched = all.filter { item ->
            if (item.title.lowercase(Locale.US).contains(q)) return@filter true
            val raw = rawItemMap[item.id]?.second
            raw?.optString("g")?.lowercase(Locale.US)?.contains(q) == true
        }.distinctBy { it.id }

        val pageSize = 36
        val start = ((page - 1).coerceAtLeast(0)) * pageSize
        if (start >= matched.size) return emptyList()
        return matched.subList(start, minOf(matched.size, start + pageSize))
    }

    private fun ensureLoadedForId(subjectId: String) {
        if (rawItemMap.containsKey(subjectId)) return
        when {
            subjectId.startsWith("pikashow_bollywood_") -> getSectionCatalog("bollywood", isTvShow = false)
            subjectId.startsWith("pikashow_hollywood_") -> getSectionCatalog("hollywood", isTvShow = false)
            else -> getSectionCatalog("series", isTvShow = true)
        }
    }

    override fun details(subjectId: String): ProviderDetails {
        ensureLoadedForId(subjectId)
        val (isTvShow, obj) = rawItemMap[subjectId]
            ?: throw IllegalStateException("PikaShow title not found in catalog.")
        val title = obj.optString("t").trim().ifEmpty { "Unknown" }
        val year = obj.opt("y")?.toString()?.takeIf { it.isNotBlank() && it != "0" && it != "null" }
        val genres = obj.optString("g").split(",", "/").map { it.trim() }.filter { it.isNotEmpty() }
        val poster = obj.optString("c").trim().ifBlank { null }?.let { MetadataParser.upgradePosterUrl(it) }
        val desc = obj.optString("tg").trim().ifBlank { null }

        val seasons = mutableListOf<ProviderSeason>()
        if (isTvShow) {
            val detailArr = obj.optJSONArray("detail")
            if (detailArr != null) {
                for (i in 0 until detailArr.length()) {
                    val sObj = detailArr.optJSONObject(i) ?: continue
                    val sNum = sObj.opt("season")?.toString()?.filter { it.isDigit() }?.toIntOrNull() ?: (i + 1)
                    val epsArr = sObj.optJSONArray("episodes")
                    val epNums = mutableListOf<Int>()
                    if (epsArr != null && epsArr.length() > 0) {
                        for (j in 0 until epsArr.length()) {
                            val eObj = epsArr.optJSONObject(j) ?: continue
                            val eNum = eObj.opt("e")?.toString()?.filter { it.isDigit() }?.toIntOrNull() ?: (j + 1)
                            epNums.add(eNum)
                        }
                    } else {
                        val epCount = sObj.optInt("episodes_count", 0).coerceAtLeast(0)
                        for (eNum in 1..epCount) epNums.add(eNum)
                    }
                    if (epNums.isNotEmpty()) {
                        seasons.add(ProviderSeason(sNum, epNums))
                    }
                }
            }
        }

        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = title,
            year = year,
            genres = genres,
            description = desc,
            image = poster,
            series = isTvShow,
            seasons = seasons
        )
    }

    private fun extractRawLinks(targetNode: JSONObject?, isTvShow: Boolean): List<Pair<String, String>> {
        if (targetNode == null) return emptyList()
        val rawLinks = mutableListOf<Pair<String, String>>()
        val seenUrls = HashSet<String>()

        val clientUrls = targetNode.optJSONArray("clientUrls")
        if (clientUrls != null) {
            for (k in 0 until clientUrls.length()) {
                val linkObj = clientUrls.optJSONObject(k) ?: continue
                val lbl = linkObj.optString("label", "Server ${k + 1}")
                val u = linkObj.optString("url", "").trim()
                if (u.isNotEmpty() && seenUrls.add(u)) rawLinks.add(lbl to u)
            }
        }

        val encU = targetNode.optString("encU").ifBlank { targetNode.optString("encUrl") }
        if (encU.isNotBlank()) {
            for ((lbl, u) in decodeLayerA(encU)) {
                if (u.isNotBlank() && seenUrls.add(u)) {
                    val uniqueLabel = if (rawLinks.any { it.first.equals(lbl, ignoreCase = true) }) {
                        "Server${rawLinks.size + 1}"
                    } else lbl
                    rawLinks.add(uniqueLabel to u)
                }
            }
        }

        if (rawLinks.isEmpty() && !isTvShow) {
            val detailArr = targetNode.optJSONArray("detail")
            if (detailArr != null) {
                for (i in 0 until detailArr.length()) {
                    val u = detailArr.optJSONObject(i)?.optString("url", "")?.trim().orEmpty()
                    if (u.isNotEmpty() && seenUrls.add(u)) rawLinks.add("Server ${i + 1}" to u)
                }
            }
        }
        return rawLinks
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        ensureLoadedForId(details.id)
        val (isTvShow, obj) = rawItemMap[details.id]
            ?: return emptyList<ProviderStream>() to emptyList()

        val targetNode: JSONObject? = if (!isTvShow) {
            obj
        } else {
            val detailArr = obj.optJSONArray("detail") ?: return emptyList<ProviderStream>() to emptyList()
            var found: JSONObject? = null
            for (i in 0 until detailArr.length()) {
                val sObj = detailArr.optJSONObject(i) ?: continue
                val sNum = sObj.opt("season")?.toString()?.filter { it.isDigit() }?.toIntOrNull() ?: (i + 1)
                if (sNum == season || detailArr.length() == 1) {
                    val epsArr = sObj.optJSONArray("episodes") ?: continue
                    for (j in 0 until epsArr.length()) {
                        val eObj = epsArr.optJSONObject(j) ?: continue
                        val eNum = eObj.opt("e")?.toString()?.filter { it.isDigit() }?.toIntOrNull() ?: (j + 1)
                        if (eNum == episode) {
                            found = eObj
                            break
                        }
                    }
                }
                if (found != null) break
            }
            found ?: obj
        }

        val rawLinks = extractRawLinks(targetNode, isTvShow)
        val streams = mutableListOf<ProviderStream>()
        for ((srvLabel, rawUrl) in rawLinks) {
            val resolved = runCatching {
                resolveStreamUrls(rawUrl, season.toString(), episode.toString(), srvLabel)
            }.getOrDefault(emptyList())
            if (resolved.isNotEmpty()) {
                streams.addAll(resolved)
                break
            }
        }
        return streams to emptyList()
    }

    private fun rewriteEmbedHost(url: String, targetHost: String): String {
        return url
            .replace("https://fuckhimfuckyou.com", targetHost, ignoreCase = true)
            .replace("http://fuckhimfuckyou.com", targetHost, ignoreCase = true)
            .replace("https://awsindstream.com", targetHost, ignoreCase = true)
            .replace("http://awsindstream.com", targetHost, ignoreCase = true)
            .replace("https://quske451vub.com", targetHost, ignoreCase = true)
            .replace("https://hetka452fer.com", targetHost, ignoreCase = true)
    }

    private fun postPlaylistToken(
        origin: String,
        embedUrl: String,
        csrfKey: String,
        tokenOrUrl: String
    ): String? {
        val candidates = if (tokenOrUrl.startsWith("http")) {
            listOf(tokenOrUrl)
        } else {
            val clean = tokenOrUrl.trimStart('/')
            when {
                clean.startsWith("playlist/") && clean.endsWith(".txt") -> listOf("$origin/$clean")
                clean.startsWith("playlist/") -> listOf("$origin/$clean", "$origin/$clean.txt")
                clean.endsWith(".txt") -> listOf("$origin/playlist/$clean")
                else -> listOf("$origin/playlist/$clean.txt", "$origin/playlist/$clean")
            }
        }
        for (url in candidates) {
            val text = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .post("".toRequestBody(null))
                    .header("User-Agent", WEBVIEW_UA)
                    .header("Origin", origin)
                    .header("Referer", embedUrl)
                    .header("X-CSRF-TOKEN", csrfKey)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string()?.trim() else null
                }
            }.getOrNull()
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    private fun resolveStreamtapeUrl(rawUrl: String): List<ProviderStream> {
        val candidates = listOf(
            rawUrl.replace("streamtape.com", "streamtape.site", ignoreCase = true),
            rawUrl
        ).distinct()
        for (pageUrl in candidates) {
            val html = runCatching {
                val req = Request.Builder().url(pageUrl).header("User-Agent", WEBVIEW_UA).build()
                httpClient.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
            }.getOrNull() ?: continue
            val m = STREAMTAPE_TOKEN_RE.find(html) ?: continue
            val part1 = m.groupValues[1]
            val part2 = m.groupValues[2]
            val subIdx = m.groupValues.getOrNull(3)?.toIntOrNull() ?: 0
            val trimmed2 = if (subIdx in 0..part2.length) part2.substring(subIdx) else part2
            var videoUrl = (part1 + trimmed2).trim()
            if (videoUrl.startsWith("//")) videoUrl = "https:$videoUrl"
            else if (videoUrl.startsWith("/")) videoUrl = "https://streamtape.site$videoUrl"
            if (videoUrl.startsWith("http")) {
                return listOf(
                    ProviderStream(
                        url = "$videoUrl&stream=1",
                        server = "PikaShow Streamtape",
                        addon = label,
                        source = "MP4",
                        headers = listOf("User-Agent" to WEBVIEW_UA)
                    )
                )
            }
        }
        return emptyList()
    }

    private fun extractPlayerConfig(html: String): JSONObject? {
        for (pat in PLAYER_CFG_PATTERNS) {
            val match = pat.find(html)?.groupValues?.getOrNull(1) ?: continue
            val obj = runCatching { JSONObject(match) }.getOrNull()
            if (obj != null) return obj
        }
        return null
    }

    private fun collectTracksRecursive(arr: JSONArray, out: MutableList<Pair<String, String>>) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val f = obj.optString("file", "").trim()
            if (f.isNotEmpty()) {
                out.add(obj.optString("title", "").ifBlank { "Track ${out.size + 1}" } to f)
            }
            val sub = obj.optJSONArray("folder")
            if (sub != null) collectTracksRecursive(sub, out)
        }
    }

    private fun findEpisodeTracks(arr: JSONArray, season: String, episode: String): List<Pair<String, String>> {
        val hasFolders = (0 until arr.length()).any { arr.optJSONObject(it)?.optJSONArray("folder") != null }
        if (!hasFolders) {
            val tracks = mutableListOf<Pair<String, String>>()
            collectTracksRecursive(arr, tracks)
            return tracks
        }
        val seasonNodes = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            val node = arr.optJSONObject(i) ?: continue
            val idMatch = season == "0" || node.optString("id") == season ||
                node.optString("title").contains("season $season", ignoreCase = true)
            if (idMatch) seasonNodes.add(node)
        }
        if (seasonNodes.isEmpty()) {
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { seasonNodes.add(it) }
        }
        val epNodes = JSONArray()
        val fallbackEpNodes = JSONArray()
        for (sNode in seasonNodes) {
            val folder = sNode.optJSONArray("folder") ?: continue
            for (j in 0 until folder.length()) {
                val epNode = folder.optJSONObject(j) ?: continue
                fallbackEpNodes.put(epNode)
                val epMatch = episode == "0" ||
                    epNode.optString("episode") == episode ||
                    epNode.optString("id").endsWith("-$episode") ||
                    epNode.optString("title").contains("$episode episode", ignoreCase = true)
                if (epMatch) epNodes.put(epNode)
            }
        }
        val tracks = mutableListOf<Pair<String, String>>()
        collectTracksRecursive(if (epNodes.length() > 0) epNodes else fallbackEpNodes, tracks)
        return tracks
    }

    private fun resolveStreamUrls(
        rawUrl: String,
        season: String,
        episode: String,
        serverLabel: String
    ): List<ProviderStream> {
        if (rawUrl.contains("youtube.com", true) || rawUrl.contains("youtu.be", true)) return emptyList()
        if (rawUrl.contains("streamtape.", true)) return resolveStreamtapeUrl(rawUrl)

        if (rawUrl.contains("pikachu.app&?sinku") || rawUrl.contains("/play/")) {
            val cleaned = rawUrl
                .replace("d=pikachu.app", "d=allmovielandapp.app")
                .replace("&?sinku", "")
                .replace("?sinku", "")
            val candidateUrls = listOf(
                rewriteEmbedHost(cleaned, "https://quske451vub.com"),
                rewriteEmbedHost(cleaned, "https://hetka452fer.com"),
                cleaned
            ).distinct()

            for (embedUrl in candidateUrls) {
                val resolved = runCatching {
                    val parsed = URI(embedUrl)
                    val origin = "${parsed.scheme}://${parsed.host}"
                    val req = Request.Builder()
                        .url(embedUrl)
                        .header("User-Agent", WEBVIEW_UA)
                        .header("Referer", "$origin/")
                        .build()
                    val html = httpClient.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
                        ?: return@runCatching emptyList<ProviderStream>()
                    val cfg = extractPlayerConfig(html) ?: return@runCatching emptyList<ProviderStream>()
                    val csrfKey = cfg.optString("key")
                    val fileToken = cfg.optString("file")
                    if (fileToken.isBlank()) return@runCatching emptyList<ProviderStream>()

                    val bodyText = postPlaylistToken(origin, embedUrl, csrfKey, fileToken)
                        ?: return@runCatching emptyList<ProviderStream>()
                    val hdrs = parseCookieHeaders("Referer=$origin/; Origin=$origin; User-Agent=$SAFARI_UA", SAFARI_UA)

                    if (bodyText.contains(".m3u8") && !bodyText.startsWith("[")) {
                        return@runCatching listOf(
                            ProviderStream(
                                url = bodyText.trim('"'),
                                server = "PikaShow $serverLabel",
                                addon = label,
                                source = "HLS",
                                headers = hdrs
                            )
                        )
                    }
                    if (bodyText.startsWith("[")) {
                        val arr = JSONArray(bodyText)
                        val trackFiles = findEpisodeTracks(arr, season, episode)
                        val futures = trackFiles.map { (trackTitle, tokenOrUrl) ->
                            pool.submit(Callable {
                                val finalM3u8 = if (tokenOrUrl.startsWith("http") && !tokenOrUrl.contains("/playlist/")) {
                                    tokenOrUrl
                                } else {
                                    postPlaylistToken(origin, embedUrl, csrfKey, tokenOrUrl)?.trim('"')
                                }
                                if (!finalM3u8.isNullOrBlank() && (finalM3u8.contains(".m3u8") || finalM3u8.startsWith("http"))) {
                                    val langGuess = trackTitle.takeIf { !it.startsWith("Track ", true) }
                                    ProviderStream(
                                        url = finalM3u8,
                                        server = if (trackFiles.size > 1) "$trackTitle • $serverLabel" else "PikaShow $serverLabel",
                                        addon = label,
                                        source = "HLS",
                                        language = langGuess,
                                        headers = hdrs
                                    )
                                } else null
                            })
                        }
                        val out = futures.mapNotNull { runCatching { it.get(20, TimeUnit.SECONDS) }.getOrNull() }
                        return@runCatching out
                    }
                    emptyList()
                }.getOrDefault(emptyList())

                if (resolved.isNotEmpty()) return resolved
            }
            return emptyList()
        }

        if (rawUrl.contains("/e/") && !rawUrl.contains(".m3u8", true) && !rawUrl.contains(".mp4", true)) {
            return emptyList()
        }

        val parsed = runCatching { URI(rawUrl) }.getOrNull()
        val origin = if (parsed?.scheme != null && parsed.host != null) "${parsed.scheme}://${parsed.host}" else ""
        val hdrs = if (origin.isNotEmpty()) {
            parseCookieHeaders("Referer=$origin/; Origin=$origin; User-Agent=$EXOPLAYER_UA", EXOPLAYER_UA)
        } else {
            listOf("User-Agent" to EXOPLAYER_UA)
        }
        return listOf(
            ProviderStream(
                url = rawUrl,
                server = "PikaShow $serverLabel",
                addon = label,
                source = if (rawUrl.contains(".m3u8", true)) "HLS" else "MP4",
                headers = hdrs
            )
        )
    }
}
