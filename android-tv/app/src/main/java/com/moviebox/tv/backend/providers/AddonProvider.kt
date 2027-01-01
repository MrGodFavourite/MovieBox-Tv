package com.moviebox.tv.backend.providers

import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.JsonStore
import com.moviebox.tv.backend.MetadataParser
import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderSeason
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import com.moviebox.tv.nativeui.NativeAddonCatalog
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Stremio/Nuvio Addons provider:
 * - Cinemeta metadata & catalogs + installed addon catalogs
 * - Parallel stream fetching with `:` -> `%3A` fallback and Flix-Streams HTTP 400 tolerance
 * - Stream sorting: Quality -> HTTPS URLs -> good torrents -> bad torrents
 */
class AddonProvider(
    private val store: JsonStore
) : BackendProvider {
    override val label: String = "Addons"
    override val key: String = "addons"

    companion object {
        private const val CINEMETA_BASE = "https://v3-cinemeta.strem.io"
        private const val UA = "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36"
    }

    private val manifestCache = ConcurrentHashMap<String, JSONObject>()

    fun normalizeManifestUrl(raw: String): String {
        val trimmed = raw.trim()
        val withScheme = when {
            trimmed.startsWith("stremio://", true) -> "https://" + trimmed.removePrefix("stremio://")
            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
            else -> "https://$trimmed"
        }
        return if (withScheme.endsWith("/manifest.json", true)) withScheme
        else "${withScheme.trimEnd('/')}/manifest.json"
    }

    fun fetchManifest(manifestUrl: String): JSONObject? {
        val norm = normalizeManifestUrl(manifestUrl)
        manifestCache[norm]?.let { return it }
        val json = fetchJson(norm) ?: return null
        manifestCache[norm] = json
        return json
    }

    fun curatedCatalogs(): List<NativeAddonCatalog> = listOf(
        NativeAddonCatalog("Popular Movies", "$CINEMETA_BASE/manifest.json", "movie", "top"),
        NativeAddonCatalog("Popular Series", "$CINEMETA_BASE/manifest.json", "series", "top"),
        NativeAddonCatalog("Featured Movies", "$CINEMETA_BASE/manifest.json", "movie", "imdbRating"),
        NativeAddonCatalog("Featured Series", "$CINEMETA_BASE/manifest.json", "series", "imdbRating")
    )

    private fun fetchJson(url: String, tolerate400Json: Boolean = false): JSONObject? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .build()
        return runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty().trim()
                if (resp.isSuccessful && text.startsWith("{")) {
                    JSONObject(text)
                } else if (tolerate400Json && resp.code == 400 && text.startsWith("{")) {
                    JSONObject(text)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun parseCatalog(json: JSONObject, isSeries: Boolean): List<ProviderCatalogItem> {
        val metas = json.optJSONArray("metas") ?: return emptyList()
        val out = mutableListOf<ProviderCatalogItem>()
        for (i in 0 until metas.length()) {
            val m = metas.optJSONObject(i) ?: continue
            val rawId = m.optString("id", "").trim()
            val name = m.optString("name", "").trim()
            if (rawId.isEmpty() || name.isEmpty()) continue
            val type = m.optString("type", if (isSeries) "series" else "movie")
            val series = type.equals("series", true)
            out.add(
                ProviderCatalogItem(
                    id = "$type:$rawId",
                    provider = label,
                    title = name,
                    year = MetadataParser.extractYear(m.optString("releaseInfo", m.optString("year", ""))),
                    series = series,
                    image = MetadataParser.upgradePosterUrl(m.optString("poster", "")),
                    rating = m.optString("imdbRating", "").takeIf { it.isNotBlank() }
                )
            )
        }
        return out
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val catalogs = curatedCatalogs()
        val idx = tabId.removePrefix("addon:").toIntOrNull() ?: 0
        val cat = catalogs.getOrNull(idx) ?: catalogs.first()
        val base = cat.manifestUrl.removeSuffix("/manifest.json").trimEnd('/')
        val skip = ((page - 1).coerceAtLeast(0)) * 20
        val url = if (skip > 0) "$base/catalog/${cat.type}/${cat.catalogId}/skip=$skip.json"
        else "$base/catalog/${cat.type}/${cat.catalogId}.json"
        val json = fetchJson(url) ?: return emptyList()
        return parseCatalog(json, cat.type == "series")
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        if (page > 1) return emptyList()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        // Stremio path segments require %20 for spaces rather than form-encoded '+'
        val enc = URLEncoder.encode(trimmed, "UTF-8").replace("+", "%20")
        val pool = Executors.newFixedThreadPool(2)
        return try {
            val fMovies = pool.submit<List<ProviderCatalogItem>> {
                fetchJson("$CINEMETA_BASE/catalog/movie/top/search=$enc.json")
                    ?.let { parseCatalog(it, false) }.orEmpty()
            }
            val fSeries = pool.submit<List<ProviderCatalogItem>> {
                fetchJson("$CINEMETA_BASE/catalog/series/top/search=$enc.json")
                    ?.let { parseCatalog(it, true) }.orEmpty()
            }
            val movies = runCatching { fMovies.get(15, TimeUnit.SECONDS) }.getOrDefault(emptyList())
            val series = runCatching { fSeries.get(15, TimeUnit.SECONDS) }.getOrDefault(emptyList())
            (movies.take(20) + series.take(20)).distinctBy { it.id }
        } finally {
            pool.shutdownNow()
        }
    }

    override fun details(subjectId: String): ProviderDetails {
        val (type, rawId) = if (subjectId.contains(":")) {
            subjectId.substringBefore(":") to subjectId.substringAfter(":")
        } else {
            "movie" to subjectId
        }
        val json = fetchJson("$CINEMETA_BASE/meta/$type/$rawId.json")
        val meta = json?.optJSONObject("meta")
            ?: return ProviderDetails(
                id = subjectId,
                provider = label,
                title = rawId,
                series = type == "series",
                imdbId = rawId.takeIf { it.startsWith("tt") }
            )

        val series = meta.optString("type", type).equals("series", true)
        val seasonsMap = sortedMapOf<Int, MutableSet<Int>>()
        meta.optJSONArray("videos")?.let { videos ->
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val s = v.optInt("season", 0)
                val e = v.optInt("episode", v.optInt("number", 0))
                if (s > 0 && e > 0) seasonsMap.getOrPut(s) { sortedSetOf() }.add(e)
            }
        }
        val seasons = seasonsMap.map { (s, eps) -> ProviderSeason(s, eps.toList()) }
        val genres = mutableListOf<String>()
        meta.optJSONArray("genres")?.let { g ->
            for (i in 0 until g.length()) {
                val s = g.optString(i).trim()
                if (s.isNotEmpty()) genres.add(s)
            }
        }
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = meta.optString("name", rawId),
            year = MetadataParser.extractYear(meta.optString("releaseInfo", meta.optString("year", ""))).ifBlank { null },
            duration = meta.optString("runtime", "").ifBlank { null },
            rating = meta.optString("imdbRating", "").ifBlank { null },
            genres = genres,
            description = meta.optString("description", "").ifBlank { null },
            image = MetadataParser.upgradePosterUrl(meta.optString("poster", "")),
            series = series,
            seasons = seasons,
            imdbId = rawId.takeIf { it.startsWith("tt") }
        )
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val enabled = store.loadAddons().filter { it.enabled }
        if (enabled.isEmpty()) return emptyList<ProviderStream>() to emptyList()

        val type = if (details.series) "series" else "movie"
        val baseId = details.imdbId?.takeIf { it.isNotBlank() }
            ?: details.id.substringAfter(":")
        val mediaId = if (details.series) "$baseId:${season.coerceAtLeast(1)}:${episode.coerceAtLeast(1)}" else baseId

        val pool = Executors.newFixedThreadPool(minOf(enabled.size, 6))
        val results = ConcurrentHashMap<Int, List<ProviderStream>>()
        try {
            val futures = enabled.mapIndexed { idx, addon ->
                pool.submit {
                    val base = addon.manifestUrl.removeSuffix("/manifest.json").trimEnd('/')
                    val primaryUrl = "$base/stream/$type/$mediaId.json"
                    var json = fetchJson(primaryUrl, tolerate400Json = true)
                    if (json == null && mediaId.contains(":")) {
                        val encId = mediaId.replace(":", "%3A")
                        json = fetchJson("$base/stream/$type/$encId.json", tolerate400Json = true)
                    }
                    if (json != null) {
                        results[idx] = parseStreams(json, addon.name)
                    }
                }
            }
            for (f in futures) {
                runCatching { f.get(18, TimeUnit.SECONDS) }
            }
        } finally {
            pool.shutdownNow()
        }

        val combined = mutableListOf<ProviderStream>()
        for (i in enabled.indices) {
            results[i]?.let { combined.addAll(it) }
        }
        val sorted = sortStreams(combined.distinctBy { it.url })
        return sorted to emptyList()
    }

    fun parseStreams(json: JSONObject, addonName: String): List<ProviderStream> {
        val arr = json.optJSONArray("streams") ?: return emptyList()
        val out = mutableListOf<ProviderStream>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val directUrl = o.optString("url", "").trim()
            val infoHash = o.optString("infoHash", "").trim()
            val url = when {
                directUrl.startsWith("http://", true) || directUrl.startsWith("https://", true) -> directUrl
                infoHash.isNotEmpty() -> "magnet:?xt=urn:btih:$infoHash"
                else -> continue
            }
            val name = o.optString("name", "").trim()
            val title = o.optString("title", o.optString("description", "")).trim()
            val combined = "$name $title"
            val badges = MetadataParser.parseBadges(combined)
            val isTorrent = url.startsWith("magnet:", true)
            val seeders = Regex("""👤\s*(\d+)""").find(combined)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val size = MetadataParser.parseSizeBytes(combined)

            val headers = mutableListOf<Pair<String, String>>()
            o.optJSONObject("behaviorHints")?.optJSONObject("proxyHeaders")?.optJSONObject("request")?.let { reqH ->
                val keys = reqH.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = reqH.optString(k)
                    if (v.isNotBlank()) headers.add(k to v)
                }
            }

            val cleanTitle = title.replace("\n", " · ").ifBlank { name.ifBlank { addonName } }
            out.add(
                ProviderStream(
                    url = url,
                    server = "$addonName · $cleanTitle",
                    addon = addonName,
                    filename = cleanTitle,
                    resolution = badges.resolution,
                    codec = badges.codec,
                    source = badges.source,
                    hdr = badges.hdr,
                    imax = badges.imax,
                    language = badges.language,
                    sizeBytes = size,
                    headers = headers,
                    isTorrent = isTorrent,
                    seeders = seeders
                )
            )
        }
        return out
    }

    fun sortStreams(streams: List<ProviderStream>): List<ProviderStream> =
        streams.sortedWith(
            compareByDescending<ProviderStream> { it.resolution }
                .thenBy {
                    when {
                        it.isHttps && !it.isTorrent -> 0
                        !it.isTorrent -> 1
                        it.seeders >= 10 -> 2
                        else -> 3
                    }
                }
                .thenByDescending { it.seeders }
        )
}
