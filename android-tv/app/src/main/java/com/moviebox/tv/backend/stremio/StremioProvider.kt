package com.moviebox.tv.backend.stremio

import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import java.util.concurrent.ConcurrentHashMap

/**
 * [BackendProvider] backed by a catalog-bearing Stremio addon.
 * Key is `stremio:<addonId>` and each browsable catalog is exposed as a browse preset.
 * Stream and subtitle queries fan out across all enabled Stremio addons that accept the item's type and id.
 */
class StremioProvider(
    val addon: InstalledStremioAddon,
    displayLabel: String,
    private val manager: StremioAddonManager,
    private val showTorrentsProvider: () -> Boolean,
    private val canOpenExternal: (String) -> Boolean
) : BackendProvider {

    override val label: String = displayLabel
    override val key: String = "stremio:${addon.id}"

    private val browsableCatalogs: List<StremioCatalog> = addon.manifest.browsableCatalogs()
    private val searchableCatalogs: List<StremioCatalog> = addon.manifest.searchableCatalogs()

    /** Remembers page sizes per catalog so `skip` paging advances accurately. */
    private val pageSizeByCatalog = ConcurrentHashMap<String, Int>()

    /** Lightweight fallback metadata from catalog cards in case no meta addon responds. */
    private val catalogCardFallback = ConcurrentHashMap<String, ProviderCatalogItem>()

    @Volatile
    var lastHiddenTorrentCount: Int = 0
        private set

    fun browsePresets(): List<String> = browsableCatalogs.map { it.displayTitle() }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        if (browsableCatalogs.isEmpty()) return emptyList()
        val presetIdx = tabId.removePrefix("preset:")
            .takeIf { tabId.startsWith("preset:") }
            ?.toIntOrNull()
            ?: 0
        val catalog = browsableCatalogs.getOrNull(presetIdx) ?: browsableCatalogs.first()
        val safePage = page.coerceAtLeast(1)
        val catKey = "${catalog.type}:${catalog.id}"
        val skip = if (safePage > 1) {
            val pageSize = pageSizeByCatalog[catKey] ?: 20
            (safePage - 1) * pageSize
        } else 0

        val url = StremioParser.buildCatalogUrl(addon.baseUrl, catalog, skip = skip) ?: return emptyList()
        val cacheKey = "${addon.id}:$url"
        val items = manager.getCachedCatalog(cacheKey) ?: run {
            val json = manager.fetchJson(url)
            val parsed = StremioParser.parseCatalogResponse(json, label, catalog.type)
            if (parsed.isNotEmpty()) {
                manager.putCachedCatalog(cacheKey, parsed)
            }
            parsed
        }

        if (safePage == 1 && items.isNotEmpty()) {
            pageSizeByCatalog[catKey] = items.size
        }
        for (item in items) {
            if (catalogCardFallback.size > 160) catalogCardFallback.clear()
            catalogCardFallback[item.id] = item
        }
        return items
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || searchableCatalogs.isEmpty()) return emptyList()
        val safePage = page.coerceAtLeast(1)

        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()

        for (catalog in searchableCatalogs) {
            val skip = if (safePage > 1) (safePage - 1) * 20 else 0
            val url = StremioParser.buildCatalogUrl(
                baseUrl = addon.baseUrl,
                catalog = catalog,
                search = trimmed,
                skip = skip
            ) ?: continue
            val cacheKey = "${addon.id}:$url"
            val items = manager.getCachedCatalog(cacheKey) ?: runCatching {
                val json = manager.fetchJson(url)
                val parsed = StremioParser.parseCatalogResponse(json, label, catalog.type)
                if (parsed.isNotEmpty()) manager.putCachedCatalog(cacheKey, parsed)
                parsed
            }.getOrDefault(emptyList())

            for (item in items) {
                if (seen.add(item.id)) {
                    out.add(item)
                    if (catalogCardFallback.size > 160) catalogCardFallback.clear()
                    catalogCardFallback[item.id] = item
                }
            }
        }
        return out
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
            series = fallback?.series ?: (type == "series"),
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

        // Use the exact video.id from meta.videos for series (never assume tt123:1:2).
        val videoId = if (details.series) {
            val cached = manager.getCachedMeta(details.id)
                ?: manager.resolveMeta(addon, type, metaId, details.id, label)
            cached?.videoIds?.get(season to episode)
                ?: cached?.videoIds?.entries?.firstOrNull { it.key.first == season }?.value
                ?: cached?.videoIds?.values?.firstOrNull()
                ?: metaId
        } else {
            metaId
        }

        val aggregated = manager.fetchStreamsAndSubtitles(
            type = type,
            videoId = videoId,
            showTorrents = showTorrentsProvider(),
            canOpenExternal = canOpenExternal
        )
        lastHiddenTorrentCount = aggregated.hiddenTorrentCount
        return aggregated.streams to aggregated.subtitles
    }
}
