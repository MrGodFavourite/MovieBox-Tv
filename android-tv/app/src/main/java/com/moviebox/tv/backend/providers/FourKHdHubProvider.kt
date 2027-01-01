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
import java.net.URLEncoder

/**
 * 4KHDHub + HubCloud provider using Jsoup and host failover (`4khdhub.lol/.fans/.dad/.one`).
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
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }

    @Volatile
    private var activeHost = HOSTS.first()

    private fun fetchHtml(pathOrUrl: String): Pair<String, String>? {
        val ordered = if (pathOrUrl.startsWith("http", true)) {
            listOf(pathOrUrl)
        } else {
            (listOf(activeHost) + HOSTS.filter { it != activeHost }).map { "$it$pathOrUrl" }
        }
        for (url in ordered) {
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            val html = runCatching {
                NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body?.string()?.takeIf { it.isNotBlank() }
                }
            }.getOrNull()
            if (html != null) {
                if (!pathOrUrl.startsWith("http", true)) {
                    activeHost = HOSTS.firstOrNull { url.startsWith(it) } ?: activeHost
                }
                return url to html
            }
        }
        return null
    }

    private fun parseCards(html: String, baseUrl: String): List<ProviderCatalogItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()
        val anchors = doc.select("a.movie-card[href], article a[href], .movie-card a[href]")
        for (a in anchors) {
            val href = a.absUrl("href").trim()
            if (href.isEmpty() || !seen.add(href)) continue
            val img = a.selectFirst("img")
            val title = a.selectFirst(".movie-card-title, h2, h3")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: a.attr("title").ifBlank { img?.attr("alt").orEmpty() }.ifBlank { a.text() }.trim()
            if (title.length < 2) continue
            val poster = img?.absUrl("data-src").orEmpty().ifBlank { img?.absUrl("src").orEmpty() }
            val isSeries = title.contains("season", true) || title.contains("series", true)
            out.add(
                ProviderCatalogItem(
                    id = href,
                    provider = label,
                    title = title,
                    year = MetadataParser.extractYear(title),
                    series = isSeries,
                    image = MetadataParser.upgradePosterUrl(poster)
                )
            )
        }
        return out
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
        val title = doc.selectFirst("h1, .entry-title")?.text()?.trim().orEmpty().ifBlank { "4KHDHub" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst(".poster img, article img")?.absUrl("src")
        val desc = doc.selectFirst("meta[name=description]")?.attr("content")
        val isSeries = title.contains("season", true) || doc.text().contains("Episode 1", true)
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = title,
            year = MetadataParser.extractYear(title).ifBlank { null },
            description = desc?.ifBlank { null },
            image = MetadataParser.upgradePosterUrl(poster),
            series = isSeries,
            seasons = if (isSeries) listOf(ProviderSeason(1, (1..12).toList())) else emptyList()
        )
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val (url, html) = fetchHtml(details.id) ?: return emptyList<ProviderStream>() to emptyList()
        val doc = Jsoup.parse(html, url)
        val links = doc.select("a[href]")
        val out = mutableListOf<ProviderStream>()
        val seen = HashSet<String>()

        for (a in links) {
            val href = a.absUrl("href").trim()
            if (!href.startsWith("http")) continue
            val lower = href.lowercase()
            val isMirror = lower.contains("hubcloud") ||
                lower.contains("hubdrive") ||
                lower.contains("pixeldrain") ||
                lower.contains("gamerxyt") ||
                lower.endsWith(".mkv") ||
                lower.endsWith(".mp4")
            if (!isMirror || !seen.add(href)) continue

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
                    language = badges.language,
                    sizeBytes = MetadataParser.parseSizeBytes(labelText)
                )
            )
            if (out.size >= 24) break
        }
        return out.sortedByDescending { it.resolution } to emptyList()
    }

    override fun resolveStream(stream: ProviderStream): ProviderStream {
        val lower = stream.url.lowercase()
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
        val (_, html) = fetchHtml(mirrorUrl) ?: return null
        val doc = Jsoup.parse(html, mirrorUrl)
        val dlBtn = doc.selectFirst("a#download, a.btn-primary, a.btn-success, a[href*='/download/'], a[href*='gamerxyt.com'], a[href*='hubcloud.php']")
            ?.absUrl("href")?.trim()
        val page2Html = if (!dlBtn.isNullOrBlank() && dlBtn.startsWith("http")) {
            fetchHtml(dlBtn)?.second ?: html
        } else html

        val doc2 = Jsoup.parse(page2Html, dlBtn ?: mirrorUrl)
        val candidates = doc2.select("a[href]")
            .map { it.absUrl("href").trim() }
            .filter {
                it.startsWith("http") &&
                    (it.contains("fsl.", true) || it.contains("r2.dev", true) || it.contains("workers.dev", true) ||
                        it.contains("pixeldrain", true) || it.contains(".mkv", true) || it.contains(".mp4", true))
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
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("application/json") || ct.contains("zip")) return@use false
                val bytes = resp.body?.bytes() ?: return@use false
                if (bytes.size < 4) return@use false
                val head = String(bytes.copyOf(minOf(bytes.size, 32)), Charsets.ISO_8859_1).trimStart()
                !head.startsWith("<") && !head.startsWith("{") && !head.startsWith("PK")
            }
        }.getOrDefault(false)
    }
}
