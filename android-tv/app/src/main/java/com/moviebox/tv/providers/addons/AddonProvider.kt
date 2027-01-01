package com.moviebox.tv.providers.addons

import com.moviebox.tv.core.model.HomeRow
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.model.MediaDetails
import com.moviebox.tv.core.model.MediaType
import com.moviebox.tv.core.model.ProviderKind
import com.moviebox.tv.core.model.StreamSource
import com.moviebox.tv.core.storage.SettingsStore
import com.moviebox.tv.providers.MediaProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Stremio/Nuvio Addons MediaProvider with progressive `channelFlow` stream aggregation
 * preserving install order while streaming results as soon as each addon responds.
 */
class AddonProvider(
    private val settings: SettingsStore,
    private val client: AddonClient
) : MediaProvider {
    override val kind: ProviderKind = ProviderKind.ADDONS

    companion object {
        private const val CINEMETA_BASE = "https://v3-cinemeta.strem.io"
    }

    override suspend fun getHomeRows(): List<HomeRow> = coroutineScope {
        val topMovies = async {
            client.fetchJsonObject("$CINEMETA_BASE/catalog/movie/top.json")
                ?.let { AddonAdapter.parseCatalog(it, MediaType.MOVIE) }
                .orEmpty()
        }
        val topSeries = async {
            client.fetchJsonObject("$CINEMETA_BASE/catalog/series/top.json")
                ?.let { AddonAdapter.parseCatalog(it, MediaType.SERIES) }
                .orEmpty()
        }
        buildList {
            topMovies.await().takeIf { it.isNotEmpty() }?.let {
                add(HomeRow("addons_top_movies", "Popular Movies (Addons)", it.take(24)))
            }
            topSeries.await().takeIf { it.isNotEmpty() }?.let {
                add(HomeRow("addons_top_series", "Popular Series (Addons)", it.take(24)))
            }
        }
    }

    override suspend fun search(query: String): List<MediaCard> = coroutineScope {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        if (enc.isEmpty()) return@coroutineScope emptyList()
        val movies = async {
            client.fetchJsonObject("$CINEMETA_BASE/catalog/movie/top/search=$enc.json")
                ?.let { AddonAdapter.parseCatalog(it, MediaType.MOVIE) }
                .orEmpty()
        }
        val series = async {
            client.fetchJsonObject("$CINEMETA_BASE/catalog/series/top/search=$enc.json")
                ?.let { AddonAdapter.parseCatalog(it, MediaType.SERIES) }
                .orEmpty()
        }
        (movies.await().take(15) + series.await().take(15)).distinctBy { it.subjectId }
    }

    override suspend fun getDetails(subjectId: String, mediaTypeHint: String): MediaDetails {
        val (type, rawId) = if (subjectId.contains(':')) {
            subjectId.substringBefore(':') to subjectId.substringAfter(':')
        } else {
            (mediaTypeHint.ifBlank { "movie" }) to subjectId
        }
        val json = client.fetchJsonObject("$CINEMETA_BASE/meta/$type/$rawId.json")
        return if (json != null) {
            AddonAdapter.parseMeta(subjectId, json)
        } else {
            MediaDetails(
                provider = id,
                subjectId = subjectId,
                title = rawId,
                mediaType = if (type == "series") MediaType.SERIES else MediaType.MOVIE,
                imdbId = rawId
            )
        }
    }

    override suspend fun getStreams(
        details: MediaDetails,
        season: Int,
        episode: Int
    ): List<StreamSource> {
        var latest = emptyList<StreamSource>()
        streamFlow(details, season, episode).collect { latest = it }
        return latest
    }

    override fun streamFlow(
        details: MediaDetails,
        season: Int,
        episode: Int
    ): Flow<List<StreamSource>> = channelFlow {
        val enabledAddons = settings.getAddons().filter { it.enabled }
        val type = if (details.isSeries) "series" else "movie"
        val baseId = details.imdbId.ifBlank { details.subjectId.substringAfter(':') }
        val mediaId = if (details.isSeries) {
            "$baseId:${season.coerceAtLeast(1)}:${episode.coerceAtLeast(1)}"
        } else baseId

        val manifests = enabledAddons.map { entry ->
            async {
                val m = client.fetchManifest(entry.url)
                if (m != null && m.supportsStreams) m else null
            }
        }.awaitAll().filterNotNull()

        val accumulated = CopyOnWriteArrayList<StreamSource>()
        val jobs = manifests.map { manifest ->
            launch {
                val json = client.fetchStreamsJson(manifest.baseUrl, type, mediaId) ?: return@launch
                val parsed = AddonAdapter.parseStreams(json, manifest.name)
                if (parsed.isNotEmpty()) {
                    accumulated.addAll(parsed)
                    send(AddonAdapter.sortStreams(accumulated.distinctBy { it.url }))
                }
            }
        }
        jobs.forEach { it.join() }
        if (accumulated.isEmpty()) send(emptyList())
    }
}
