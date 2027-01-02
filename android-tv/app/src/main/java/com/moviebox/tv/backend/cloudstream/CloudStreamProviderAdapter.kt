package com.moviebox.tv.backend.cloudstream

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.MetadataParser
import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderSeason
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.ConcurrentHashMap

/**
 * Adapts any CloudStream 3 [MainAPI] provider into the app's [BackendProvider] contract.
 */
class CloudStreamProviderAdapter(
    val api: MainAPI,
    val pluginInternalName: String
) : BackendProvider {

    override val label: String = api.name.trim().ifBlank { pluginInternalName }

    override val key: String = "cs_" + pluginInternalName
        .lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]+"), "_")
        .trim('_')

    private val loadCache = ConcurrentHashMap<String, LoadResponse>()
    private val episodeDataCache = ConcurrentHashMap<String, Map<Pair<Int, Int>, List<Pair<String, String>>>>()

    /** Hard time limit for plugin code, which may block or never return. */
    private fun <T> bounded(seconds: Long, block: suspend () -> T): T {
        val task = pool.submit(Callable { runBlocking(Dispatchers.IO) { block() } })
        return try {
            task.get(seconds, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            task.cancel(true)
            throw IllegalStateException("$label timed out after ${seconds}s")
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private companion object {
        val pool = Executors.newCachedThreadPool()
    }

    private fun isSeriesType(type: TvType?): Boolean = when (type) {
        TvType.TvSeries, TvType.Anime, TvType.Cartoon, TvType.AsianDrama, TvType.OVA -> true
        else -> false
    }

    private fun SearchResponse.toCatalogItem(): ProviderCatalogItem {
        val yearStr = when (this) {
            is MovieSearchResponse -> year?.toString().orEmpty()
            is TvSeriesSearchResponse -> year?.toString().orEmpty()
            is AnimeSearchResponse -> year?.toString().orEmpty()
            else -> ""
        }
        val ratingStr = score?.let { String.format(Locale.US, "%.1f", it.value) }
        return ProviderCatalogItem(
            id = url,
            provider = label,
            title = name,
            year = yearStr,
            series = isSeriesType(type),
            image = MetadataParser.upgradePosterUrl(posterUrl),
            rating = ratingStr
        )
    }

    fun mainPageTitles(): List<String> = api.mainPage.mapNotNull { it.name.trim().takeIf { n -> n.isNotEmpty() } }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val safePage = page.coerceAtLeast(1)
        return runBlocking(Dispatchers.IO) {
            val requestedIdx = when {
                tabId.startsWith("cs_tab:") -> tabId.removePrefix("cs_tab:").toIntOrNull()
                tabId.startsWith("preset:") -> tabId.removePrefix("preset:").toIntOrNull()
                else -> null
            } ?: 0

            val seen = HashSet<String>()
            val out = mutableListOf<ProviderCatalogItem>()
            var lastErr: Throwable? = null

            if (api.mainPage.isNotEmpty()) {
                val primaryIdx = requestedIdx.coerceIn(0, api.mainPage.lastIndex)
                val indicesToTry = if (safePage == 1) {
                    (listOf(primaryIdx) + api.mainPage.indices.filter { it != primaryIdx }).take(3)
                } else {
                    listOf(primaryIdx)
                }
                for (idx in indicesToTry) {
                    val mp = api.mainPage[idx]
                    val resp = runCatching {
                        bounded(30) { api.getMainPage(safePage, MainPageRequest(mp.name, mp.data, mp.horizontalImages)) }
                    }.onFailure { lastErr = it }.getOrNull()
                    resp?.items?.forEach { list ->
                        list.list.forEach { sr ->
                            if (sr.url.isNotBlank() && seen.add(sr.url)) {
                                out.add(sr.toCatalogItem())
                            }
                        }
                    }
                    if (out.isNotEmpty()) break
                }
            } else if (api.hasMainPage) {
                val resp = runCatching {
                    bounded(30) { api.getMainPage(safePage, MainPageRequest("", "", false)) }
                }.onFailure { lastErr = it }.getOrNull()
                resp?.items?.forEach { list ->
                    list.list.forEach { sr ->
                        if (sr.url.isNotBlank() && seen.add(sr.url)) {
                            out.add(sr.toCatalogItem())
                        }
                    }
                }
            }

            if (out.isEmpty() && lastErr != null && NetworkModule.lastFailure == null) {
                NetworkModule.lastFailure = lastErr?.message ?: lastErr?.javaClass?.simpleName
            }
            out
        }
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val safePage = page.coerceAtLeast(1)
        return runBlocking(Dispatchers.IO) {
            var lastErr: Throwable? = null
            var list = runCatching { bounded(30) { api.search(q, safePage) }?.items }
                .onFailure { lastErr = it }
                .getOrNull()
            if (list.isNullOrEmpty() && safePage == 1) {
                list = runCatching { bounded(30) { api.search(q) } }
                    .onFailure { lastErr = it }
                    .getOrNull()
            }
            if (list.isNullOrEmpty() && safePage == 1) {
                list = runCatching { bounded(20) { api.quickSearch(q) } }
                    .onFailure { lastErr = it }
                    .getOrNull()
            }
            val seen = HashSet<String>()
            val out = mutableListOf<ProviderCatalogItem>()
            for (sr in list.orEmpty()) {
                if (sr.url.isNotBlank() && seen.add(sr.url)) {
                    out.add(sr.toCatalogItem())
                }
            }
            if (out.isEmpty() && lastErr != null && NetworkModule.lastFailure == null) {
                NetworkModule.lastFailure = lastErr?.message ?: lastErr?.javaClass?.simpleName
            }
            out
        }
    }

    override fun details(subjectId: String): ProviderDetails {
        val loaded = bounded(45) { api.load(subjectId) }
            ?: throw IllegalStateException("$label could not load title details.")
        loadCache[subjectId] = loaded

        // Anime keeps one list per dub/sub track; keep all of them.
        val tracks: List<Pair<String, List<Episode>>> = when (loaded) {
            is TvSeriesLoadResponse -> listOf("" to loaded.episodes)
            is AnimeLoadResponse -> loaded.episodes.map { (dub, eps) ->
                (if (loaded.episodes.size > 1) dub.name else "") to eps
            }
            else -> emptyList()
        }

        val isSeries = loaded is TvSeriesLoadResponse ||
            loaded is AnimeLoadResponse

        val seasons = mutableListOf<ProviderSeason>()
        if (isSeries) {
            val epMap = LinkedHashMap<Pair<Int, Int>, MutableList<Pair<String, String>>>()
            for ((tag, episodes) in tracks) {
                val counts = HashMap<Int, Int>()
                for (ep in episodes) {
                    val sNum = (ep.season ?: 1).coerceAtLeast(0)
                    val next = (counts[sNum] ?: 0) + 1
                    counts[sNum] = next
                    val eNum = (ep.episode ?: next).coerceAtLeast(1)
                    epMap.getOrPut(sNum to eNum) { mutableListOf() }.add(tag to ep.data)
                }
            }
            // Specials (season 0) go last so a series still opens on season 1.
            epMap.keys.groupBy { it.first }.entries
                .sortedBy { if (it.key == 0) Int.MAX_VALUE else it.key }
                .forEach { (s, keys) -> seasons.add(ProviderSeason(s, keys.map { it.second }.sorted())) }
            episodeDataCache[subjectId] = epMap
        }

        val ratingStr = loaded.score?.let { String.format(Locale.US, "%.1f", it.value) }
            ?: loaded.rating?.takeIf { it > 0 }?.let { r ->
                if (r > 10) String.format(Locale.US, "%.1f", r / 1000.0) else "$r.0"
            }

        val durStr = loaded.duration?.takeIf { it > 0 }?.let { "${it}m" }

        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = loaded.name,
            year = loaded.year?.toString(),
            duration = durStr,
            rating = ratingStr,
            genres = loaded.tags.orEmpty(),
            description = loaded.plot,
            image = MetadataParser.upgradePosterUrl(loaded.posterUrl ?: loaded.backgroundPosterUrl),
            series = isSeries,
            seasons = seasons,
            imdbId = loaded.syncData["imdb"]
        )
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val loaded = loadCache[details.id] ?: run {
            val fresh = bounded(45) { api.load(details.id) }
            if (fresh != null) {
                loadCache[details.id] = fresh
            }
            fresh
        }

        val targets: List<Pair<String, String>> = when {
            details.series -> episodeDataCache[details.id]?.get(season to episode)
                ?: throw IllegalStateException("S${season}E$episode is not listed by $label.")
            loaded is MovieLoadResponse -> listOf("" to loaded.dataUrl.ifBlank { details.id })
            loaded is LiveStreamLoadResponse -> listOf("" to loaded.dataUrl.ifBlank { details.id })
            else -> listOf("" to details.id)
        }

        val links = mutableListOf<ExtractorLink>()
        val linkTags = ConcurrentHashMap<String, String>()
        val subs = mutableListOf<SubtitleFile>()

        var failure: Throwable? = null
        for ((tag, data) in targets) {
            // Keep whatever was found before an error or timeout.
            runCatching {
                bounded(60) {
                    api.loadLinks(
                        data = data,
                        isCasting = false,
                        subtitleCallback = { sub ->
                            if (sub.url.isNotBlank()) synchronized(subs) { subs.add(sub) }
                        },
                        callback = { link ->
                            if (link.url.isNotBlank()) {
                                if (tag.isNotEmpty()) linkTags[link.url.trim()] = tag
                                synchronized(links) { links.add(link) }
                            }
                        }
                    )
                }
            }.onFailure { failure = it }
        }
        val found = synchronized(links) { links.toList() }
        if (found.isEmpty()) failure?.let { throw IllegalStateException(it.message ?: it.javaClass.simpleName, it) }

        val seenUrls = HashSet<String>()
        val outStreams = mutableListOf<ProviderStream>()
        for (link in found) {
            val u = link.url.trim()
            if (u.isEmpty() || !seenUrls.add(u)) continue
            val parsed = MetadataParser.parseBadges("${link.name} ${link.source}")
            val res = when {
                link.quality > Qualities.Unknown.value -> link.quality
                parsed.resolution > 0 -> parsed.resolution
                link.quality > 0 && link.quality != Qualities.Unknown.value -> link.quality
                else -> 0
            }
            val hdrList = mutableListOf<Pair<String, String>>()
            for ((k, v) in link.headers) {
                if (k.isNotBlank() && v.isNotBlank()) hdrList.add(k to v)
            }
            if (link.referer.isNotBlank() && hdrList.none { it.first.equals("Referer", true) }) {
                hdrList.add("Referer" to link.referer)
            }
            val sourceTag = when (link.type) {
                ExtractorLinkType.M3U8 -> parsed.source ?: "HLS"
                ExtractorLinkType.DASH -> parsed.source ?: "DASH"
                ExtractorLinkType.MAGNET, ExtractorLinkType.TORRENT -> "Torrent"
                else -> parsed.source ?: "Direct"
            }
            outStreams.add(
                ProviderStream(
                    url = u,
                    server = link.name.ifBlank { link.source.ifBlank { label } } +
                        (linkTags[u]?.let { " [$it]" } ?: ""),
                    streamType = when (link.type) {
                        ExtractorLinkType.M3U8 -> "m3u8"
                        ExtractorLinkType.DASH -> "mpd"
                        else -> null
                    },
                    addon = label,
                    filename = link.name,
                    resolution = res,
                    codec = parsed.codec,
                    source = sourceTag,
                    hdr = parsed.hdr,
                    imax = parsed.imax,
                    language = parsed.language,
                    headers = hdrList,
                    isTorrent = link.type == ExtractorLinkType.MAGNET || link.type == ExtractorLinkType.TORRENT
                )
            )
        }

        outStreams.sortByDescending { it.resolution }

        val outSubs = synchronized(subs) { subs.toList() }
            .distinctBy { it.url }
            .map { ProviderSubtitle(name = it.lang.ifBlank { "Subtitle" }, url = it.url) }

        return outStreams to outSubs
    }
}
