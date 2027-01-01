package com.moviebox.tv.providers.fourkhdhub

import com.moviebox.tv.core.model.HomeRow
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.model.MediaDetails
import com.moviebox.tv.core.model.MediaType
import com.moviebox.tv.core.model.MetadataParser
import com.moviebox.tv.core.model.ProviderKind
import com.moviebox.tv.core.model.StreamSource
import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.providers.MediaProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * 4KHDHub MediaProvider with host failover (`4khdhub.lol/.fans/.dad/.one`),
 * Jsoup HTML scraping, and HubCloud mirror preflight extraction.
 */
class FourKHdHubProvider : MediaProvider {
    override val kind: ProviderKind = ProviderKind.FOURKHDHUB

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
    private var activeHost: String = HOSTS.first()

    private suspend fun fetchHtmlWithFailover(path: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        val ordered = listOf(activeHost) + HOSTS.filter { it != activeHost }
        for (host in ordered) {
            val url = if (path.startsWith("http")) path else "$host$path"
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            val html = runCatching {
                NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body?.string()?.takeIf { it.isNotBlank() }
                }
            }.getOrNull()
            if (html != null) {
                if (!path.startsWith("http")) activeHost = host
                return@withContext url to html
            }
        }
        null
    }

    fun parseListingHtml(html: String, baseUrl: String): List<MediaCard> {
        val doc = Jsoup.parse(html, baseUrl)
        val cards = mutableListOf<MediaCard>()
        val anchors = doc.select("article a[href], .movie-card a[href], .post-item a[href], a.movie-card[href]")
        val seen = HashSet<String>()
        for (a in anchors) {
            val href = a.absUrl("href").trim()
            if (href.isEmpty() || !seen.add(href)) continue
            val img = a.selectFirst("img")
            val title = a.attr("title").ifBlank { img?.attr("alt").orEmpty() }.ifBlank { a.text() }.trim()
            if (title.length < 2) continue
            val poster = img?.absUrl("data-src").orEmpty().ifBlank { img?.absUrl("src").orEmpty() }
            val isSeries = title.contains("season", true) || title.contains("series", true)
            cards.add(
                MediaCard(
                    provider = id,
                    subjectId = href,
                    title = title,
                    mediaType = if (isSeries) MediaType.SERIES else MediaType.MOVIE,
                    year = MetadataParser.extractYear(title),
                    posterUrl = poster
                )
            )
        }
        return cards
    }

    override suspend fun getHomeRows(): List<HomeRow> {
        val (url, html) = fetchHtmlWithFailover("/") ?: return emptyList()
        val items = parseListingHtml(html, url)
        return if (items.isNotEmpty()) {
            listOf(HomeRow("4khdhub_latest", "Latest on 4KHDHub", items.take(24)))
        } else emptyList()
    }

    override suspend fun search(query: String): List<MediaCard> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        if (enc.isEmpty()) return emptyList()
        val (url, html) = fetchHtmlWithFailover("/?s=$enc") ?: return emptyList()
        return parseListingHtml(html, url).take(30)
    }

    override suspend fun getDetails(subjectId: String, mediaTypeHint: String): MediaDetails {
        val (url, html) = fetchHtmlWithFailover(subjectId) ?: return MediaDetails(
            provider = id,
            subjectId = subjectId,
            title = "4KHDHub",
            detailUrl = subjectId
        )
        val doc = Jsoup.parse(html, url)
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { doc.title() }
        val overview = doc.selectFirst(".synopsis, .entry-content p, meta[name=description]")
            ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }
            .orEmpty().trim()
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content").orEmpty()
        return MediaDetails(
            provider = id,
            subjectId = subjectId,
            title = title,
            mediaType = if (title.contains("season", true)) MediaType.SERIES else MediaType.MOVIE,
            year = MetadataParser.extractYear(title),
            overview = overview,
            posterUrl = poster,
            backdropUrl = poster,
            detailUrl = url
        )
    }

    override suspend fun getStreams(
        details: MediaDetails,
        season: Int,
        episode: Int
    ): List<StreamSource> = coroutineScope {
        val target = details.detailUrl.ifBlank { details.subjectId }
        val (url, html) = fetchHtmlWithFailover(target) ?: return@coroutineScope emptyList()
        val doc = Jsoup.parse(html, url)
        val candidateLinks = doc.select("a[href]")
            .map { it.text().trim() to it.absUrl("href").trim() }
            .filter { (_, href) ->
                href.contains("hubcloud", true) ||
                    href.contains("hubdrive", true) ||
                    href.contains("pixeldrain", true) ||
                    href.contains("play4u", true) ||
                    href.contains("pages.dev", true)
            }
            .distinctBy { it.second }
            .take(8)

        candidateLinks.mapIndexed { idx, (label, href) ->
            async {
                val direct = HubCloudExtractor.extractDirectUrl(href) ?: return@async null
                val parsed = MetadataParser.parse("$label ${details.title}")
                StreamSource(
                    id = "4khdhub_${idx}_${direct.hashCode()}",
                    url = direct,
                    title = label.ifBlank { details.title },
                    filename = label.ifBlank { direct.substringAfterLast('/').substringBefore('?') },
                    provider = id,
                    sourceName = "4KHDHub",
                    quality = parsed.quality,
                    qualityScore = parsed.qualityScore,
                    codec = parsed.codec,
                    format = parsed.format,
                    language = parsed.language,
                    sizeLabel = parsed.sizeLabel,
                    badges = parsed.badges
                )
            }
        }.awaitAll().filterNotNull().sortedByDescending { it.qualityScore }
    }
}
