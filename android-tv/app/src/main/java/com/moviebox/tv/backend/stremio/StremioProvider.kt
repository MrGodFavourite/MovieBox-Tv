package com.moviebox.tv.backend.stremio

import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Unified "Addons" [BackendProvider] modeled on Moviebox-Desktop's `ProviderKind::Addons`.
 *
 * Exposes a single `"Addons"` source in Select Source rather than separate per-addon sources
 * (`Cinemeta`, `Animxe`, etc.), aggregating catalogs, search, metadata, and progressive streams
 * across all enabled Stremio addons.
 */
class AddonsProvider(
    private val manager: StremioAddonManager,
    private val showTorrentsProvider: () -> Boolean,
    private val canOpenExternal: (String) -> Boolean
) : BackendProvider {

    companion object {
        const val LABEL = "Addons"
        const val KEY = "addons"
        private const val MAX_SEARCH_CATALOGS_PER_ADDON = 4
        private const val MAX_SEARCH_CATALOGS_TOTAL = 8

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

    override val label: String = LABEL
    override val key: String = KEY

    /** Remembers page sizes per catalog so `skip` paging advances accurately. */
    private val pageSizeByCatalog = ConcurrentHashMap<String, Int>()

    /** Lightweight fallback metadata from catalog cards in case no meta addon responds. */
    private val catalogCardFallback = ConcurrentHashMap<String, ProviderCatalogItem>()

    @Volatile
    var lastHiddenTorrentCount: Int = 0
        private set

    @Volatile
    var lastDiagnosticError: String? = null
        private set

    private fun currentPresets(): List<StremioCatalogPreset> =
        StremioParser.curatedCatalogPresets(manager.listAddons())

    /** One primary browsable catalog per distinct type (preferring Cinemeta `top`), preserving order. */
    private fun primaryHomePresets(presets: List<StremioCatalogPreset>): List<StremioCatalogPreset> {
        val byType = LinkedHashMap<String, MutableList<StremioCatalogPreset>>()
        for (p in presets) {
            byType.getOrPut(p.catalog.type.lowercase(Locale.US)) { mutableListOf() }.add(p)
        }
        val out = mutableListOf<StremioCatalogPreset>()
        for (group in byType.values) {
            val preferred = group.firstOrNull { it.addon.isCore() && it.catalog.id.equals("top", true) }
                ?: group.firstOrNull { it.catalog.id.equals("top", true) }
                ?: group.first()
            out.add(preferred)
        }
        return out
    }

    fun browsePresets(): List<String> {
        val presets = currentPresets()
        if (presets.isEmpty()) return emptyList()
        val primary = primaryHomePresets(presets)
        val individual = presets.map { it.label }
        if (primary.size <= 1) return individual
        val typesSummary = primary
            .map { StremioParser.displayTypeLabel(it.catalog.type) }
            .distinct()
            .take(3)
            .joinToString(" & ")
        return listOf("All ($typesSummary)") + individual
    }

    private fun fetchSingleCatalog(
        addon: InstalledStremioAddon,
        catalog: StremioCatalog,
        page: Int,
        search: String? = null,
        allowFallbackSearch: Boolean = false
    ): List<ProviderCatalogItem> {
        val safePage = page.coerceAtLeast(1)
        val catKey = "${addon.id}:${catalog.type}:${catalog.id}"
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
            if (catalogCardFallback.size > 200) catalogCardFallback.clear()
            catalogCardFallback[item.id] = item
        }
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val presets = currentPresets()
        if (presets.isEmpty()) return emptyList()
        val primary = primaryHomePresets(presets)
        val hasAllPreset = primary.size > 1
        val presetIdx = tabId.removePrefix("preset:")
            .takeIf { tabId.startsWith("preset:") }
            ?.toIntOrNull()

        val useCombinedHome = hasAllPreset && (presetIdx == null || presetIdx == 0)
        if (useCombinedHome) {
            val lists = manager.fetchCatalogsParallel(
                primary.map { p -> { fetchSingleCatalog(p.addon, p.catalog, page) } }
            )
            return interleaveCatalogLists(lists, limit = 100)
        }

        val catalogIdx = when {
            presetIdx == null -> 0
            hasAllPreset -> presetIdx - 1
            else -> presetIdx
        }
        val chosen = presets.getOrNull(catalogIdx) ?: presets.first()
        return fetchSingleCatalog(chosen.addon, chosen.catalog, page)
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val enabled = manager.listAddons()
            .filter { it.enabled && it.manifest.hasCatalogSource() }
            .sortedByDescending { it.isCore() }
        if (enabled.isEmpty()) return emptyList()

        val tasks = mutableListOf<() -> List<ProviderCatalogItem>>()
        for (addon in enabled) {
            val searchable = addon.manifest.searchableCatalogs()
            val useFallback = searchable.isEmpty()
            val candidates = if (useFallback) addon.manifest.fallbackSearchCatalogs() else searchable
            if (candidates.isEmpty()) continue

            val ranked = candidates.sortedWith(
                compareByDescending<StremioCatalog> { it.isDedicatedSearch() }
                    .thenByDescending { it.id.contains("search", ignoreCase = true) }
                    .thenByDescending { it.id.equals("top", ignoreCase = true) }
            ).take(MAX_SEARCH_CATALOGS_PER_ADDON)

            for (cat in ranked) {
                if (tasks.size >= MAX_SEARCH_CATALOGS_TOTAL) break
                tasks.add {
                    fetchSingleCatalog(
                        addon = addon,
                        catalog = cat,
                        page = page,
                        search = trimmed,
                        allowFallbackSearch = useFallback
                    )
                }
            }
            if (tasks.size >= MAX_SEARCH_CATALOGS_TOTAL) break
        }
        if (tasks.isEmpty()) return emptyList()

        val lists = manager.fetchCatalogsParallel(tasks)
        return interleaveCatalogLists(lists, limit = 100)
    }

    override fun details(subjectId: String): ProviderDetails {
        val (type, metaId) = StremioSubjectId.decode(subjectId)
            ?: throw IllegalArgumentException("Invalid Stremio title id.")
        val meta = manager.resolveMeta(
            primaryAddon = null,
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

    private fun resolveVideoId(details: ProviderDetails, type: String, metaId: String, season: Int, episode: Int): String {
        val cached = manager.getCachedMeta(details.id)
            ?: manager.resolveMeta(null, type, metaId, details.id, label)
        return if (details.series) {
            val exactVideoId = cached?.videoIds?.get(season to episode)
            when {
                exactVideoId != null -> exactVideoId
                season > 0 && episode > 0 -> "$metaId:$season:$episode"
                else -> cached?.videoIds?.values?.firstOrNull() ?: metaId
            }
        } else {
            cached?.videoIds?.get(0 to 0) ?: metaId
        }
    }

    /**
     * Starts a non-blocking progressive stream fetch across all enabled stream & subtitle addons.
     */
    fun startProgressiveStreams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): ProgressiveStreamSession {
        val (type, metaId) = StremioSubjectId.decode(details.id)
            ?: return ProgressiveStreamSession(emptyList(), 0)
        val videoId = resolveVideoId(details, type, metaId, season, episode)
        return manager.startProgressiveStreamFetch(
            type = type,
            videoId = videoId,
            showTorrents = showTorrentsProvider(),
            canOpenExternal = canOpenExternal,
            season = if (details.series) season else 0,
            episode = if (details.series) episode else 0
        )
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val session = startProgressiveStreams(details, season, episode)
        val aggregated = session.awaitAllAndSnapshot(37L)
        lastHiddenTorrentCount = aggregated.hiddenTorrentCount
        lastDiagnosticError = aggregated.diagnosticError
        return aggregated.streams to aggregated.subtitles
    }
}
