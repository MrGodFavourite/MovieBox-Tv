package com.moviebox.tv.backend.stremio

import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * [BackendProvider] backed by a catalog-bearing Stremio addon.
 * Key is `stremio:<addonId>` and each browsable catalog is exposed as a browse preset.
 * Multi-type addons (like Cinemeta with Movies + Series) interleave their primary catalogs
 * on Home and Search so Series are never hidden behind Movies.
 * Stream and subtitle queries fan out across all enabled Stremio addons.
 */
class StremioProvider(
    val addon: InstalledStremioAddon,
    displayLabel: String,
    private val manager: StremioAddonManager,
    private val showTorrentsProvider: () -> Boolean,
    private val canOpenExternal: (String) -> Boolean
) : BackendProvider {

    companion object {
        private const val MAX_SEARCH_CATALOGS_PER_TYPE = 2
        private const val MAX_SEARCH_CATALOGS_TOTAL = 6

        /** Interleaves multiple catalog result lists round-robin while deduplicating by item id. */
        fun interleaveCatalogLists(
            lists: List<List<ProviderCatalogItem>>,
            limit: Int = 100
        ): List<ProviderCatalogItem> {
            if (lists.isEmpty()) return emptyList()
            val out = ArrayList<ProviderCatalogItem>(limit)
            val seen = HashSet<String>()
            val maxLen = lists.maxOfOrNull { it.size } ?: 0
            for (idx in 0 until maxLen) {
                for (list in lists) {
                    if (idx >= list.size) continue
                    val item = list[idx]
                    if (seen.add(item.id)) {
                        out.add(item)
                        if (out.size >= limit) return out
                    }
                }
            }
            return out
        }
    }

    override val label: String = displayLabel
    override val key: String = "stremio:${addon.id}"

    private val browsableCatalogs: List<StremioCatalog> = addon.manifest.browsableCatalogs()
    private val searchableCatalogs: List<StremioCatalog> = addon.manifest.searchableCatalogs()

    /** One primary browsable catalog per distinct type (preferring `top`), preserving manifest order. */
    private val primaryHomeCatalogs: List<StremioCatalog> = buildList {
        val byType = LinkedHashMap<String, MutableList<StremioCatalog>>()
        for (cat in browsableCatalogs) {
            byType.getOrPut(cat.type.lowercase(Locale.US)) { mutableListOf() }.add(cat)
        }
        for (group in byType.values) {
            val preferred = group.firstOrNull { it.id.equals("top", ignoreCase = true) } ?: group.first()
            add(preferred)
        }
    }

    private val hasAllHomePreset: Boolean = primaryHomeCatalogs.size > 1

    /** Remembers page sizes per catalog so `skip` paging advances accurately. */
    private val pageSizeByCatalog = ConcurrentHashMap<String, Int>()

    /** Lightweight fallback metadata from catalog cards in case no meta addon responds. */
    private val catalogCardFallback = ConcurrentHashMap<String, ProviderCatalogItem>()

    @Volatile
    var lastHiddenTorrentCount: Int = 0
        private set

    fun browsePresets(): List<String> {
        if (browsableCatalogs.isEmpty()) return emptyList()
        val individual = browsableCatalogs.map { it.displayTitle() }
        if (!hasAllHomePreset) return individual
        val typesSummary = primaryHomeCatalogs
            .map { StremioParser.displayTypeLabel(it.type) }
            .distinct()
            .take(3)
            .joinToString(" & ")
        return listOf("All ($typesSummary)") + individual
    }

    private fun fetchSingleCatalog(
        catalog: StremioCatalog,
        page: Int,
        search: String? = null,
        allowFallbackSearch: Boolean = false
    ): List<ProviderCatalogItem> {
        val safePage = page.coerceAtLeast(1)
        val catKey = "${catalog.type}:${catalog.id}"
        val skip = if (safePage > 1) {
            val pageSize = if (search.isNullOrBlank()) (pageSizeByCatalog[catKey] ?: 20) else 20
            (safePage - 1) * pageSize
        } else 0

        val url = StremioParser.buildCatalogUrl(
            baseUrl = addon.baseUrl,
            catalog = catalog,
            search = search,
            skip = skip,
            allowFallbackSearch = allowFallbackSearch
        ) ?: return emptyList()

        val cacheKey = "${addon.id}:$url"
        val items = manager.getCachedCatalog(cacheKey) ?: runCatching {
            val json = manager.fetchJsonResilient(url)
            val parsed = StremioParser.parseCatalogResponse(json, label, catalog.type)
            if (parsed.isNotEmpty()) {
                manager.putCachedCatalog(cacheKey, parsed)
            }
            parsed
        }.getOrDefault(emptyList())

        if (search.isNullOrBlank() && safePage == 1 && items.isNotEmpty()) {
            pageSizeByCatalog[catKey] = items.size
        }
        rememberCatalogCards(items)
        return items
    }

    private fun rememberCatalogCards(items: List<ProviderCatalogItem>) {
        for (item in items) {
            if (catalogCardFallback.size > 160) catalogCardFallback.clear()
            catalogCardFallback[item.id] = item
        }
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        if (browsableCatalogs.isEmpty()) return emptyList()
        val presetIdx = tabId.removePrefix("preset:")
            .takeIf { tabId.startsWith("preset:") }
            ?.toIntOrNull()

        val useCombinedHome = hasAllHomePreset && (presetIdx == null || presetIdx == 0)
        if (useCombinedHome) {
            val lists = manager.fetchCatalogsParallel(
                primaryHomeCatalogs.map { cat -> { fetchSingleCatalog(cat, page) } }
            )
            return interleaveCatalogLists(lists, limit = 100)
        }

        val catalogIdx = when {
            presetIdx == null -> 0
            hasAllHomePreset -> presetIdx - 1
            else -> presetIdx
        }
        val catalog = browsableCatalogs.getOrNull(catalogIdx) ?: browsableCatalogs.first()
        return fetchSingleCatalog(catalog, page)
    }

    /**
     * Selects the best search catalogs across distinct types:
     * 1. Prioritizes dedicated search catalogs (`isRequired: true` for `search`), then `top`/search-named catalogs.
     * 2. Falls back to `manifest.fallbackSearchCatalogs()` for addons that omit `extra: [{"name":"search"}]`.
     * 3. Caps catalogs per type so multi-catalog addons don't stall search.
     */
    private fun selectSearchCatalogs(): Pair<List<StremioCatalog>, Boolean> {
        val useFallback = searchableCatalogs.isEmpty()
        val candidates = if (useFallback) addon.manifest.fallbackSearchCatalogs() else searchableCatalogs
        if (candidates.isEmpty()) return emptyList<StremioCatalog>() to useFallback

        val ranked = candidates.sortedWith(
            compareByDescending<StremioCatalog> { it.isDedicatedSearch() }
                .thenByDescending { it.id.contains("search", ignoreCase = true) }
                .thenByDescending { it.id.equals("top", ignoreCase = true) }
        )

        val perTypeCount = HashMap<String, Int>()
        val selected = mutableListOf<StremioCatalog>()
        for (cat in ranked) {
            val tKey = cat.type.lowercase(Locale.US)
            val count = perTypeCount[tKey] ?: 0
            if (count >= MAX_SEARCH_CATALOGS_PER_TYPE) continue
            perTypeCount[tKey] = count + 1
            selected.add(cat)
            if (selected.size >= MAX_SEARCH_CATALOGS_TOTAL) break
        }
        return selected to useFallback
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val (targets, allowFallbackSearch) = selectSearchCatalogs()
        if (targets.isEmpty()) return emptyList()

        val lists = manager.fetchCatalogsParallel(
            targets.map { cat ->
                {
                    fetchSingleCatalog(
                        catalog = cat,
                        page = page,
                        search = trimmed,
                        allowFallbackSearch = allowFallbackSearch
                    )
                }
            }
        )
        return interleaveCatalogLists(lists, limit = 100)
    }

    override fun details(subjectId: String): ProviderDetails {
        val (type, metaId) = StremioSubjectId.decode(subjectId)
            ?: throw IllegalArgumentException("Invalid Stremio title id.")
        val meta = manager.resolveMeta(
            primaryAddon = addon,
            type = type,
            metaId = metaId,
            subjectId = subjectId,
            providerLabel = label
        )
        if (meta != null) return meta.details

        val fallback = catalogCardFallback[subjectId]
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = fallback?.title ?: metaId,
            year = fallback?.year?.ifBlank { null },
            rating = fallback?.rating,
            image = fallback?.image,
            series = fallback?.series ?: StremioParser.isSeriesType(type),
            imdbId = metaId.takeIf { it.startsWith("tt", ignoreCase = true) }
        )
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val (type, metaId) = StremioSubjectId.decode(details.id)
            ?: return emptyList<ProviderStream>() to emptyList()

        // Prefer exact video.id from meta.videos; fall back to standard Stremio `metaId:season:episode`.
        val videoId = if (details.series) {
            val cached = manager.getCachedMeta(details.id)
                ?: manager.resolveMeta(addon, type, metaId, details.id, label)
            val exactVideoId = cached?.videoIds?.get(season to episode)
            when {
                exactVideoId != null -> exactVideoId
                season > 0 && episode > 0 -> "$metaId:$season:$episode"
                else -> cached?.videoIds?.values?.firstOrNull() ?: metaId
            }
        } else {
            (manager.getCachedMeta(details.id) ?: manager.resolveMeta(addon, type, metaId, details.id, label))
                ?.videoIds?.get(0 to 0) ?: metaId
        }

        val aggregated = manager.fetchStreamsAndSubtitles(
            type = type,
            videoId = videoId,
            showTorrents = showTorrentsProvider(),
            canOpenExternal = canOpenExternal,
            season = if (details.series) season else 0,
            episode = if (details.series) episode else 0
        )
        lastHiddenTorrentCount = aggregated.hiddenTorrentCount
        return aggregated.streams to aggregated.subtitles
    }
}
