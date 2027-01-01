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
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.Locale

/**
 * 4KHDHub + HubCloud/HubDrive/GreenMotors provider ported to match `main`'s parser & resolver.
 */
class FourKHdHubProvider : BackendProvider {
    override val label: String = "4KHDHub"
    override val key: String = "fourkhdhub"

    companion object {
        val HOSTS = listOf(
            "https://4khdhub.lol",
            "https://4khdhub.fans",
            "https://4khdhub.dad",
            "https://4khdhub.one"
        )
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private val SE_EP_REGEX = Regex("""(?i)\bS0*(\d{1,2})\s*[-._ ]?\s*E0*(\d{1,3})\b""")
        private val SEASON_ONLY_REGEX = Regex("""(?i)\b(?:Season|S)\s*0*(\d{1,2})\b""")
        private val EP_ONLY_REGEX = Regex("""(?i)\b(?:Episode|Ep|E)\s*0*(\d{1,3})\b""")
        private val JS_URL_REGEX = Regex("""(?:var\s+url|window\.location(?:\.href)?)\s*=\s*['"](https?://[^'"]+)['"]""")
    }

    @Volatile
    private var activeHost = HOSTS.first()

    private fun fetchHtml(pathOrUrl: String, referer: String? = null): Pair<String, String>? {
        val ordered = if (pathOrUrl.startsWith("http", true)) {
            listOf(pathOrUrl)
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
                if (!pathOrUrl.startsWith("http", true)) {
                    activeHost = HOSTS.firstOrNull { url.startsWith(it) } ?: activeHost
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
        val (url, html) = fetchHtml(subjectId)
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
            lower.endsWith(".mkv") ||
            lower.endsWith(".mp4")
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val (url, html) = fetchHtml(details.id) ?: return emptyList<ProviderStream>() to emptyList()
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
                val combined = "$fileTitle $badgeText $btnLabel ${pageAudio.orEmpty()} $href"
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

        // Fallback scan if site layout changed and structured containers matched nothing
        if (out.isEmpty()) {
            for (a in doc.select("a[href]")) {
                val href = a.absUrl("href").trim()
                if (!isMirrorLink(href) || !seen.add(href)) continue
                val labelText = a.text().trim().ifBlank { a.parent()?.text()?.trim().orEmpty() }.take(120)
                val badges = MetadataParser.parseBadges("$labelText $href")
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
        val lower = stream.url.lowercase(Locale.US)
        if (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.contains(".m3u8")) return stream
        val resolved = resolveHubCloudOrMirror(stream.url) ?: return stream
        return stream.copy(url = resolved)
    }

    private fun resolveHubCloudOrMirror(mirrorUrl: String): String? {
        if (!NetworkModule.isPublicUrl(mirrorUrl)) return null
        if (mirrorUrl.contains("pixeldrain.com/u/", true)) {
            val id = mirrorUrl.substringAfter("/u/").substringBefore("?").substringBefore("/")
            if (id.isNotBlank()) return "https://pixeldrain.com/api/file/$id?download"
        }
        val (page1Url, html) = fetchHtml(mirrorUrl) ?: return null
        val doc = Jsoup.parse(html, page1Url)

        val jsNext = JS_URL_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
        val dlBtn = doc.selectFirst(
            "a#download, a.btn-primary, a.btn-success, a[href*='gamerxyt.com'], a[href*='hubcloud.php'], a[href*='/download/']"
        )?.absUrl("href")?.trim()?.takeIf { it.startsWith("http") } ?: jsNext

        val (page2Url, page2Html) = if (!dlBtn.isNullOrBlank() && dlBtn != page1Url) {
            fetchHtml(dlBtn, referer = page1Url) ?: (page1Url to html)
        } else {
            page1Url to html
        }

        val doc2 = Jsoup.parse(page2Html, page2Url)
        val candidates = doc2.select("a[href]")
            .map { it.absUrl("href").trim() }
            .filter {
                val l = it.lowercase(Locale.US)
                l.startsWith("http") &&
                    (l.contains("fsl.") || l.contains("r2.dev") || l.contains("workers.dev") ||
                        l.contains("pixeldrain") || l.contains("googleusercontent") ||
                        l.contains("cdn.") || l.endsWith(".mkv") || l.endsWith(".mp4"))
            }
            .map {
                if (it.contains("pixeldrain.com/u/", true)) {
                    val id = it.substringAfter("/u/").substringBefore("?").substringBefore("/")
                    if (id.isNotBlank()) "https://pixeldrain.com/api/file/$id?download" else it
                } else it
            }
            .distinct()

        for (cand in candidates.take(6)) {
            if (!NetworkModule.isPublicUrl(cand)) continue
            if (probeDirectVideo(cand)) return cand
        }
        return candidates.firstOrNull()
    }

    private fun probeDirectVideo(url: String): Boolean {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Range", "bytes=0-1023")
            .build()
        return runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return@use false
                val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                if (ct.contains("text/html") || ct.contains("application/json") || ct.contains("zip")) return@use false
                val bytes = resp.body?.bytes() ?: return@use false
                if (bytes.size < 4) return@use false
                val head = String(bytes.copyOf(minOf(bytes.size, 32)), Charsets.ISO_8859_1).trimStart()
                !head.startsWith("<") && !head.startsWith("{") && !head.startsWith("PK")
            }
        }.getOrDefault(false)
    }
}
