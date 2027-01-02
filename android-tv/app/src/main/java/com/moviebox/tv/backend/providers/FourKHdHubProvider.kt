package com.moviebox.tv.backend.providers

import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.MetadataParser
import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderSeason
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 4KHDHub + HubCloud/HubDrive/GreenMotors provider matching `main`'s parser & resolver:
 * - Multi-host failover + 60s HTML page cache
 * - Safe 8KB-capped streaming probe (never buffers full multi-GB video files into RAM)
 * - Noise-filtered HubCloud button detection, candidate scoring, and `?link=` unwrap
 */
class FourKHdHubProvider : BackendProvider {
    override val label: String = "4KHDHub"
    override val key: String = "fourkhdhub"

    companion object {
        val HOSTS = listOf(
            "https://4khdhub.dad",
            "https://4khdhub.fans",
            "https://4khdhub.lol",
            "https://4khdhub.one",
            "https://4khdhub.store"
        )
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val PAGE_CACHE_TTL_MS = 60_000L
        private const val MAX_PROBE_BYTES = 8192
        private val SE_EP_REGEX = Regex("""(?i)\bS0*(\d{1,2})\s*[-._ ]?\s*E0*(\d{1,3})\b""")
        private val SEASON_ONLY_REGEX = Regex("""(?i)\b(?:Season|S)\s*0*(\d{1,2})\b""")
        private val EP_ONLY_REGEX = Regex("""(?i)\b(?:Episode|Ep|E)\s*0*(\d{1,3})\b""")
        private val JS_URL_REGEX = Regex("""(?:var\s+url|window\.location(?:\.href)?)\s*=\s*['"](https?://[^'"]+)['"]""")
        private val PIXELDRAIN_SCRIPT_REGEX = Regex("""https?://pixeldrain\.com/u/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
    }

    private data class CachedPage(val finalUrl: String, val html: String, val fetchedAtMs: Long)

    @Volatile
    private var activeHost = HOSTS.first()
    private val pageCache = ConcurrentHashMap<String, CachedPage>()

    private val probeClient = NetworkModule.sharedClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    private fun decodeBase64(input: String, urlSafe: Boolean = false): ByteArray? {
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

    private fun rot13(input: String): String {
        val sb = StringBuilder(input.length)
        for (c in input) {
            sb.append(
                when (c) {
                    in 'a'..'m', in 'A'..'M' -> (c.code + 13).toChar()
                    in 'n'..'z', in 'N'..'Z' -> (c.code - 13).toChar()
                    else -> c
                }
            )
        }
        return sb.toString()
    }

    private fun extractGreenMotorsPayload(html: String): String? {
        val needle = "s("
        var searchIdx = 0
        while (true) {
            val pos = html.indexOf(needle, searchIdx)
            if (pos < 0) return null
            val absPos = pos + needle.length
            val rest = html.substring(absPos).trimStart()
            val afterKey = when {
                rest.startsWith("'o'") -> rest.substring(3)
                rest.startsWith("\"o\"") -> rest.substring(3)
                else -> {
                    searchIdx = absPos
                    continue
                }
            }
            val afterComma = afterKey.trimStart().let {
                if (it.startsWith(",")) it.substring(1) else null
            }
            if (afterComma == null) {
                searchIdx = absPos
                continue
            }
            val trimmed = afterComma.trimStart()
            val quote = trimmed.firstOrNull()
            if (quote != '\'' && quote != '"') {
                searchIdx = absPos
                continue
            }
            val payloadSlice = trimmed.substring(1)
            val end = payloadSlice.indexOf(quote)
            if (end >= 0) return payloadSlice.substring(0, end)
            searchIdx = absPos
        }
    }

    private fun decodeGreenMotorsPayload(payload: String): String? {
        val step1 = decodeBase64(payload)?.toString(Charsets.UTF_8) ?: return null
        val step2 = decodeBase64(step1)?.toString(Charsets.UTF_8) ?: return null
        val step3 = rot13(step2)
        val step4 = decodeBase64(step3)?.toString(Charsets.UTF_8) ?: return null
        val json = runCatching { JSONObject(step4) }.getOrNull() ?: return null
        val targetB64 = json.optString("o", "").trim().takeIf { it.isNotEmpty() } ?: return null
        return decodeBase64(targetB64)?.toString(Charsets.UTF_8)?.trim()?.takeIf { it.startsWith("http") }
    }

    private fun unwrapWatchOnlineUrl(raw: String): String? {
        val parsed = raw.toHttpUrlOrNull() ?: return null
        val host = parsed.host.lowercase(Locale.US)
        val isWrapper = host == "pages.dev" ||
            host.endsWith(".pages.dev") ||
            (host.contains("hubcloud") && parsed.encodedPath.contains("/play4u", ignoreCase = true))
        if (!isWrapper) return null
        val b64 = parsed.queryParameter("u")?.trim()?.trimEnd('=') ?: return null
        val decoded = (decodeBase64(b64, urlSafe = false) ?: decodeBase64(b64, urlSafe = true))
            ?.toString(Charsets.UTF_8)
            ?.trim()
            ?: return null
        return decoded.takeIf { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
    }

    private fun fetchHtml(pathOrUrl: String, referer: String? = null, useCache: Boolean = false): Pair<String, String>? {
        val now = System.currentTimeMillis()
        if (useCache) {
            pageCache[pathOrUrl]?.let { cached ->
                if (now - cached.fetchedAtMs < PAGE_CACHE_TTL_MS) {
                    return cached.finalUrl to cached.html
                }
            }
        }
        val ordered = if (pathOrUrl.startsWith("http", true)) {
            val parsed = pathOrUrl.toHttpUrlOrNull()
            val isHubHost = parsed != null && HOSTS.any { it.contains(parsed.host, ignoreCase = true) }
            if (isHubHost && parsed != null) {
                val rel = parsed.encodedPath + (parsed.encodedQuery?.let { "?$it" } ?: "")
                (listOf(pathOrUrl) + HOSTS.map { "$it$rel" }).distinct()
            } else {
                listOf(pathOrUrl)
            }
        } else {
            val path = if (pathOrUrl.startsWith("/")) pathOrUrl else "/$pathOrUrl"
            (listOf(activeHost) + HOSTS.filter { it != activeHost }).map { "$it$path" }
        }
        for (url in ordered) {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
            if (!referer.isNullOrBlank()) reqBuilder.header("Referer", referer)
            val result = runCatching {
                NetworkModule.sharedClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val finalUrl = resp.request.url.toString()
                    val html = resp.body?.string()?.takeIf { it.isNotBlank() } ?: return@use null
                    finalUrl to html
                }
            }.getOrNull()
            if (result != null) {
                val finalParsed = result.first.toHttpUrlOrNull()
                if (finalParsed != null && finalParsed.host.contains("4khdhub", ignoreCase = true)) {
                    activeHost = "${finalParsed.scheme}://${finalParsed.host}"
                }
                if (useCache) {
                    if (pageCache.size > 32) pageCache.clear()
                    pageCache[pathOrUrl] = CachedPage(result.first, result.second, now)
                }
                return result
            }
        }
        return null
    }

    private fun parseCards(html: String, baseUrl: String): List<ProviderCatalogItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()
        val primaryCards = doc.select("a.movie-card[href]")
        val anchors = if (primaryCards.isNotEmpty()) primaryCards else doc.select("article a[href], .movie-card a[href]")
        for (a in anchors) {
            val href = a.absUrl("href").trim()
            if (href.isEmpty() || href.contains("/page/") || href.contains("/category/") || !seen.add(href)) continue
            val img = a.selectFirst("img")
            val title = a.selectFirst(".movie-card-title, h2, h3")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: a.attr("title").ifBlank { img?.attr("alt").orEmpty() }.ifBlank { a.text() }.trim()
            if (title.length < 2) continue
            val metaText = a.selectFirst(".movie-card-meta")?.text()?.trim().orEmpty()
            val poster = img?.absUrl("data-src").orEmpty().ifBlank { img?.absUrl("src").orEmpty() }
            val isSeries = href.contains("-series-", true) ||
                title.contains("season", true) ||
                metaText.contains("season", true)
            val year = MetadataParser.extractYear(metaText).ifBlank { MetadataParser.extractYear(title) }
            out.add(
                ProviderCatalogItem(
                    id = href,
                    provider = label,
                    title = title,
                    year = year,
                    series = isSeries,
                    image = MetadataParser.upgradePosterUrl(poster)
                )
            )
        }
        return out
    }

    private fun parseSeasonEpisode(text: String): Pair<Int, Int>? {
        val m = SE_EP_REGEX.find(text)
        if (m != null) {
            val s = m.groupValues[1].toIntOrNull() ?: return null
            val e = m.groupValues[2].toIntOrNull() ?: return null
            if (s > 0 && e > 0) return s to e
        }
        val s = SEASON_ONLY_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
        val e = EP_ONLY_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
        if (s != null && e != null && s > 0 && e > 0) return s to e
        return null
    }

    private fun parseSeasonsFromDoc(doc: Document): List<ProviderSeason> {
        val map = sortedMapOf<Int, MutableSet<Int>>()
        for (item in doc.select("#episodes .episode-download-item")) {
            val title = item.selectFirst(".episode-file-title")?.text()?.trim().orEmpty()
            val se = parseSeasonEpisode(title) ?: parseSeasonEpisode(item.text())
            if (se != null) {
                map.getOrPut(se.first) { sortedSetOf() }.add(se.second)
            }
        }
        if (map.isEmpty()) {
            for (item in doc.select(".download-item")) {
                val title = item.selectFirst(".file-title")?.text()?.trim().orEmpty()
                val se = parseSeasonEpisode(title)
                if (se != null) {
                    map.getOrPut(se.first) { sortedSetOf() }.add(se.second)
                }
            }
        }
        return map.map { (s, eps) -> ProviderSeason(s, eps.toList()) }
    }

    private fun findMetadata(doc: Document, labelPrefix: String): String? {
        for (item in doc.select(".metadata-item")) {
            val lbl = item.selectFirst(".metadata-label")?.text()?.trim().orEmpty()
            if (lbl.startsWith(labelPrefix, ignoreCase = true)) {
                return item.selectFirst(".metadata-value")?.text()?.trim()?.ifBlank { null }
            }
        }
        return null
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val path = if (page <= 1) "/" else "/page/$page/"
        val (url, html) = fetchHtml(path) ?: return emptyList()
        return parseCards(html, url)
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        if (enc.isEmpty()) return emptyList()
        val path = if (page <= 1) "/?s=$enc" else "/page/$page/?s=$enc"
        val (url, html) = fetchHtml(path) ?: return emptyList()
        return parseCards(html, url)
    }

    override fun details(subjectId: String): ProviderDetails {
        val (url, html) = fetchHtml(subjectId, useCache = true)
            ?: return ProviderDetails(id = subjectId, provider = label, title = "4KHDHub")
        val doc = Jsoup.parse(html, url)
        val rawTitle = doc.selectFirst("h1, .entry-title")?.text()?.trim().orEmpty()
            .ifBlank { doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty() }
            .ifBlank { "4KHDHub" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst(".poster img, article img")?.absUrl("src")
        val desc = doc.selectFirst(".content-section p.mt-4")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
        val rating = doc.selectFirst(".imdb-score")?.text()?.trim()?.ifBlank { null }
        val genres = doc.select(".badge-outline a").mapNotNull { it.text().trim().takeIf { g -> g.length in 2..24 } }.distinct()
        val year = (findMetadata(doc, "Release:") ?: findMetadata(doc, "Last Air:") ?: rawTitle)
            .let { MetadataParser.extractYear(it) }.ifBlank { null }
        val parsedSeasons = parseSeasonsFromDoc(doc)
        val isSeries = subjectId.contains("-series-", true) || parsedSeasons.isNotEmpty()
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = rawTitle,
            year = year,
            rating = rating,
            genres = genres,
            description = desc,
            image = MetadataParser.upgradePosterUrl(poster),
            series = isSeries,
            seasons = if (isSeries) parsedSeasons.ifEmpty { listOf(ProviderSeason(1, listOf(1))) } else emptyList()
        )
    }

    private fun isMirrorLink(href: String): Boolean {
        val lower = href.lowercase(Locale.US)
        if (!lower.startsWith("http") || lower.contains("logout") || lower.contains("telegram") || lower.contains("t.me/")) {
            return false
        }
        return lower.contains("hubcloud") ||
            lower.contains("hubdrive") ||
            lower.contains("greenmotors") ||
            lower.contains("greenmountmotors") ||
            lower.contains("pixeldrain") ||
            lower.contains("gamerxyt") ||
            lower.contains("hubcdn") ||
            lower.contains("fsl") ||
            lower.contains("vcloud") ||
            lower.contains("gdflix") ||
            lower.contains("fastdl") ||
            lower.endsWith(".mkv") ||
            lower.endsWith(".mp4") ||
            lower.contains(".m3u8")
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val (url, html) = fetchHtml(details.id, useCache = true) ?: return emptyList<ProviderStream>() to emptyList()
        val doc = Jsoup.parse(html, url)
        val out = mutableListOf<ProviderStream>()
        val seen = HashSet<String>()
        val pageAudio = findMetadata(doc, "Audios:")

        val containers = if (details.series && season > 0) {
            doc.select("#episodes .episode-download-item")
        } else {
            doc.select(".download-item")
        }

        for (item in containers) {
            val fileTitle = item.selectFirst(if (details.series && season > 0) ".episode-file-title" else ".file-title")
                ?.text()?.trim().orEmpty()
            if (fileTitle.endsWith(".zip", true) || fileTitle.endsWith(".rar", true)) continue
            if (details.series && season > 0) {
                val se = parseSeasonEpisode(fileTitle) ?: parseSeasonEpisode(item.text())
                if (se != null && (se.first != season || se.second != episode)) continue
            }
            val badgeText = item.select(".badge-size, .badge").joinToString(" ") { it.text().trim() }
            val sizeBytes = MetadataParser.parseSizeBytes("$fileTitle $badgeText")
            for (a in item.select("a[href]")) {
                val href = a.absUrl("href").trim()
                if (!isMirrorLink(href) || !seen.add(href)) continue
                val btnLabel = a.text().trim().ifBlank { "Mirror" }
                val combined = "$fileTitle $badgeText $btnLabel ${pageAudio.orEmpty()}"
                val badges = MetadataParser.parseBadges(combined)
                val lang = badges.language ?: pageAudio?.takeIf { it.isNotBlank() }
                out.add(
                    ProviderStream(
                        url = href,
                        server = "4KHDHub · $btnLabel",
                        addon = "4KHDHub",
                        filename = fileTitle.ifBlank { "$btnLabel · ${details.title}" },
                        resolution = badges.resolution,
                        codec = badges.codec,
                        source = badges.source,
                        hdr = badges.hdr,
                        imax = badges.imax,
                        language = lang,
                        sizeBytes = sizeBytes
                    )
                )
            }
        }

        if (out.isEmpty()) {
            for (a in doc.select("a[href]")) {
                val href = a.absUrl("href").trim()
                if (!isMirrorLink(href) || !seen.add(href)) continue
                val labelText = a.text().trim().ifBlank { a.parent()?.text()?.trim().orEmpty() }.take(120)
                val badges = MetadataParser.parseBadges(labelText)
                out.add(
                    ProviderStream(
                        url = href,
                        server = "4KHDHub · ${labelText.ifBlank { "Mirror" }}",
                        addon = "4KHDHub",
                        filename = labelText.ifBlank { details.title },
                        resolution = badges.resolution,
                        codec = badges.codec,
                        source = badges.source,
                        hdr = badges.hdr,
                        imax = badges.imax,
                        language = badges.language ?: pageAudio,
                        sizeBytes = MetadataParser.parseSizeBytes(labelText)
                    )
                )
                if (out.size >= 24) break
            }
        }
        return out.sortedWith(compareByDescending<ProviderStream> { it.resolution }.thenByDescending { it.sizeBytes }) to emptyList()
    }

    override fun resolveStream(stream: ProviderStream): ProviderStream {
        val defaultHeaders = stream.headers.ifEmpty {
            listOf(
                "User-Agent" to UA,
                "Referer" to "${activeHost.trimEnd('/')}/"
            )
        }
        val lower = stream.url.lowercase(Locale.US)
        if (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.contains(".m3u8")) {
            return stream.copy(headers = defaultHeaders)
        }
        val resolved = resolveHubCloudOrMirror(stream.url, depth = 0)
            ?: throw IOException("This mirror did not give a playable link. Try another one.")
        return stream.copy(url = resolved, headers = defaultHeaders)
    }

    private fun resolveGreenMotors(driveUrl: String, depth: Int): String? {
        val (_, html) = fetchHtml(driveUrl) ?: return null
        val payload = extractGreenMotorsPayload(html) ?: return null
        val targetUrl = decodeGreenMotorsPayload(payload) ?: return null
        val lower = targetUrl.lowercase(Locale.US)
        return when {
            lower.contains("hubcloud.") || lower.contains("hubdrive.") ||
                lower.contains("greenmotors") || lower.contains("greenmountmotors") ->
                resolveHubCloudOrMirror(targetUrl, depth + 1)
            NetworkModule.isPublicUrl(targetUrl) -> targetUrl
            else -> null
        }
    }

    private fun resolveHubDrive(driveUrl: String, depth: Int): String? {
        val (pageUrl, html) = fetchHtml(driveUrl) ?: return null
        val doc = Jsoup.parse(html, pageUrl)
        val links = doc.select("a[href]").map { it.absUrl("href").trim() }
        val hubCloudUrl = links.firstOrNull { href ->
            val parsed = href.toHttpUrlOrNull() ?: return@firstOrNull false
            parsed.host.lowercase(Locale.US).contains("hubcloud") &&
                parsed.encodedPath.startsWith("/drive/")
        } ?: links.firstOrNull { href ->
            val l = href.lowercase(Locale.US)
            l.contains("hubcloud") || l.contains("gamerxyt") || l.contains("pixeldrain.com/u/")
        } ?: return null
        return resolveHubCloudOrMirror(hubCloudUrl, depth + 1)
    }

    private fun scoreCandidate(url: String, label: String): Int {
        val u = url.lowercase(Locale.US)
        val l = label.lowercase(Locale.US)
        return when {
            u.contains("pixeldrain.com/api/file/") || l.contains("pixeldrain") -> 10
            l.contains("watch online") || l.contains("fsl") || u.contains("fsl") -> 15
            u.contains("r2.dev") || u.contains("cloudflarestorage") || u.contains("workers.dev") -> 20
            u.contains("gpdl") || u.contains("hubcdn") || u.contains("fastdl") -> 25
            u.endsWith(".mkv") || u.endsWith(".mp4") || u.contains(".m3u8") -> 30
            u.contains("googleusercontent") || u.contains("drive.google") -> 70
            else -> 50
        }
    }

    private fun resolveHubCloudOrMirror(mirrorUrl: String, depth: Int = 0): String? {
        if (depth > 4) return null
        val unwrappedInput = unwrapWatchOnlineUrl(mirrorUrl) ?: mirrorUrl
        if (!NetworkModule.isPublicUrl(unwrappedInput)) return null

        val lowerInput = unwrappedInput.lowercase(Locale.US)
        if (lowerInput.contains("greenmotors") || lowerInput.contains("greenmountmotors")) {
            return resolveGreenMotors(unwrappedInput, depth)
        }
        if (lowerInput.contains("hubdrive")) {
            return resolveHubDrive(unwrappedInput, depth)
        }
        if (lowerInput.contains("pixeldrain.com/u/")) {
            val id = unwrappedInput.substringAfter("/u/").substringBefore("?").substringBefore("/")
            if (id.isNotBlank()) return "https://pixeldrain.com/api/file/$id?download"
        }

        val (page1Url, html) = fetchHtml(unwrappedInput) ?: return null
        val doc = Jsoup.parse(html, page1Url)

        val jsNext = JS_URL_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
        val dlBtn = doc.select(
            "a#download, a[href*='gamerxyt.com'], a[href*='hubcloud.php'], a[href*='/download/'], a.btn-primary, a.btn-success"
        ).mapNotNull { a ->
            val href = a.absUrl("href").trim()
            if (href.startsWith("http") && !isNoiseLink(href, a.text())) href else null
        }.firstOrNull() ?: jsNext

        val (page2Url, page2Html) = if (!dlBtn.isNullOrBlank() && dlBtn != page1Url) {
            fetchHtml(dlBtn, referer = page1Url) ?: (page1Url to html)
        } else {
            page1Url to html
        }

        val doc2 = Jsoup.parse(page2Html, page2Url)
        val scoredCandidates = mutableListOf<Pair<Int, String>>()

        for (a in doc2.select("a[href]")) {
            val raw = a.absUrl("href").trim()
            val text = a.text().trim()
            val unwrapped = unwrapWatchOnlineUrl(raw)
            if (unwrapped != null) {
                scoredCandidates.add(scoreCandidate(unwrapped, "Watch Online") to unwrapped)
                continue
            }
            if (isNoiseLink(raw, text)) continue
            val normalized = if (raw.contains("pixeldrain.com/u/", true)) {
                val id = raw.substringAfter("/u/").substringBefore("?").substringBefore("/")
                if (id.isNotBlank()) "https://pixeldrain.com/api/file/$id?download" else raw
            } else raw
            scoredCandidates.add(scoreCandidate(normalized, text) to normalized)
        }

        for (m in PIXELDRAIN_SCRIPT_REGEX.findAll(page2Html)) {
            val id = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: continue
            val apiUrl = "https://pixeldrain.com/api/file/$id?download"
            scoredCandidates.add(scoreCandidate(apiUrl, "PixelDrain") to apiUrl)
        }

        val candidates = scoredCandidates
            .sortedBy { it.first }
            .map { it.second }
            .distinct()

        for (cand in candidates.take(10)) {
            if (!NetworkModule.isPublicUrl(cand)) continue
            val verified = probeDirectVideo(cand, depth = 0)
            if (verified != null) return verified
        }
        return null
    }

    private fun isNoiseLink(raw: String, label: String): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return true
        val host = url.host.lowercase(Locale.US)
        val path = url.encodedPath.lowercase(Locale.US)
        val text = label.trim().lowercase(Locale.US)
        val assets = listOf(".css", ".js", ".png", ".jpg", ".jpeg", ".gif", ".svg", ".ico", ".woff", ".woff2", ".zip", ".rar", ".7z", ".apk", ".exe")
        val badHosts = listOf("fonts.googleapis.com", "use.fontawesome.com", "cdn.jsdelivr.net", "one.one.one.one", "snvhost.com", "tinyurl.com", "t.me")
        return path == "/" || assets.any { path.endsWith(it) } ||
            text in listOf("login", "vpn", "idm", "ida") ||
            text.contains("telegram") || text.contains("watch tutorial") || text.contains("tbox") ||
            badHosts.any { host == it || host.endsWith(".$it") } || host.startsWith("hdhub4u.") ||
            path.contains("/drive/admin") || path.contains("/drive/zd/") ||
            path.contains("/tg/go") || path.contains("/play4u")
    }

    /**
     * Safe 8KB-capped probe (never reads the whole body on HTTP 200).
     * Returns the playable final URL (or unwrapped `?link=` URL), or null if non-media/expired/quota-exceeded.
     */
    private fun probeDirectVideo(url: String, depth: Int): String? {
        if (depth > 2) return null
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Range", "bytes=0-8191")
            .build()
        return runCatching {
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return@use null
                val finalUrl = resp.request.url
                val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                val isNonMediaCt = ct.contains("text/html") || ct.contains("application/json") ||
                    ct.contains("application/zip") || ct.contains("text/plain")
                if (isNonMediaCt) {
                    val wrapped = finalUrl.queryParameter("link")?.trim()
                    if (!wrapped.isNullOrBlank() && wrapped.startsWith("https://", true) && NetworkModule.isPublicUrl(wrapped)) {
                        return@use probeDirectVideo(wrapped, depth + 1)
                    }
                    return@use null
                }
                val stream = resp.body?.byteStream() ?: return@use null
                val buf = ByteArray(MAX_PROBE_BYTES)
                var totalRead = 0
                while (totalRead < buf.size) {
                    val n = stream.read(buf, totalRead, buf.size - totalRead)
                    if (n <= 0) break
                    totalRead += n
                    if (totalRead >= 64) break
                }
                if (totalRead < 4) return@use null
                val head = String(buf, 0, minOf(totalRead, 256), Charsets.ISO_8859_1).trimStart()
                val lowerHead = head.lowercase(Locale.US)
                if (head.startsWith("<") || head.startsWith("{") || head.startsWith("PK")) return@use null
                if (lowerHead.contains("download quota") || lowerHead.contains("notentitled") || lowerHead.contains("expired")) {
                    return@use null
                }
                finalUrl.toString()
            }
        }.getOrNull()
    }
}
