package com.moviebox.tv.backend.stremio

import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class StremioStreamAggregation(
    val streams: List<ProviderStream>,
    val subtitles: List<ProviderSubtitle>,
    val hiddenTorrentCount: Int,
    val loadingMore: Boolean = false,
    val diagnosticError: String? = null
)

enum class AddonQueryState {
    LOADING, FOUND, EMPTY, BLOCKED, FAILED
}

/**
 * Progressive multi-addon stream/subtitle query session ported from Moviebox-Desktop's
 * `aggregator.rs:aggregate_streams_progressive`.
 *
 * Emits partial merged results in deterministic addon install order as each addon responds,
 * while slower addons continue loading in the background and are picked up by `pollStreams()`.
 */
class ProgressiveStreamSession internal constructor(
    private val addonNames: List<String>,
    private val totalSubAddons: Int
) {
    private val lock = Any()
    private val perAddonStreams = arrayOfNulls<List<ProviderStream>>(addonNames.size)
    private val perAddonSubs = arrayOfNulls<List<ProviderSubtitle>>(addonNames.size)
    private val perAddonHiddenTorrents = IntArray(addonNames.size)
    private val states = Array(addonNames.size) { AddonQueryState.LOADING }
    private val errors = arrayOfNulls<String>(addonNames.size)
    private val extraSubtitles = mutableListOf<ProviderSubtitle>()
    private val completedStreamAddons = AtomicInteger(0)
    private val completedSubAddons = AtomicInteger(0)
    private val firstResultLatch = CountDownLatch(1)
    private val allDoneLatch = CountDownLatch(addonNames.size)
    private val cancelled = AtomicBoolean(false)
    private val futures = mutableListOf<Future<*>>()

    internal fun attachFutures(list: List<Future<*>>) {
        synchronized(lock) {
            futures.addAll(list)
        }
    }

    internal fun recordAddonResult(idx: Int, res: ParsedStreamsResult) {
        synchronized(lock) {
            perAddonStreams[idx] = res.streams
            perAddonSubs[idx] = res.subtitles
            perAddonHiddenTorrents[idx] = res.hiddenTorrentCount
            states[idx] = if (res.streams.isNotEmpty()) AddonQueryState.FOUND else AddonQueryState.EMPTY
        }
        if (res.streams.isNotEmpty()) {
            firstResultLatch.countDown()
        }
        completedStreamAddons.incrementAndGet()
        allDoneLatch.countDown()
    }

    internal fun recordAddonFailure(idx: Int, blocked: Boolean, reason: String?) {
        synchronized(lock) {
            states[idx] = if (blocked) AddonQueryState.BLOCKED else AddonQueryState.FAILED
            errors[idx] = reason
        }
        completedStreamAddons.incrementAndGet()
        allDoneLatch.countDown()
    }

    internal fun recordSubtitleResult(subs: List<ProviderSubtitle>) {
        if (subs.isNotEmpty()) {
            synchronized(lock) { extraSubtitles.addAll(subs) }
        }
        completedSubAddons.incrementAndGet()
    }

    fun isDone(): Boolean =
        cancelled.get() || completedStreamAddons.get() >= addonNames.size

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        synchronized(lock) {
            for (f in futures) {
                runCatching { f.cancel(true) }
            }
            futures.clear()
        }
    }

    /**
     * Waits briefly for either the first playable stream or all addons to complete,
     * then returns a deterministic merged snapshot.
     */
    fun awaitInitialAndSnapshot(initialWaitMs: Long): StremioStreamAggregation {
        if (addonNames.isNotEmpty() && initialWaitMs > 0L) {
            val deadline = System.currentTimeMillis() + initialWaitMs
            while (!isDone()) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0L) break
                if (firstResultLatch.await(minOf(rem, 150L), TimeUnit.MILLISECONDS)) {
                    // Give sibling fast addons a short 250ms grace window to join the first paint.
                    val grace = (deadline - System.currentTimeMillis()).coerceIn(0L, 250L)
                    if (grace > 0L) {
                        allDoneLatch.await(grace, TimeUnit.MILLISECONDS)
                    }
                    break
                }
            }
        }
        return snapshot()
    }

    fun awaitAllAndSnapshot(maxWaitSec: Long): StremioStreamAggregation {
        if (addonNames.isNotEmpty()) {
            runCatching { allDoneLatch.await(maxWaitSec, TimeUnit.SECONDS) }
        }
        return snapshot()
    }

    fun snapshot(): StremioStreamAggregation = synchronized(lock) {
        val mergedStreams = mutableListOf<ProviderStream>()
        val seenKeys = HashSet<String>()
        val mergedSubs = mutableListOf<ProviderSubtitle>()
        var hiddenTorrents = 0

        for (i in addonNames.indices) {
            hiddenTorrents += perAddonHiddenTorrents[i]
            perAddonSubs[i]?.let { mergedSubs.addAll(it) }
            val list = perAddonStreams[i] ?: continue
            for (s in list) {
                if (mergedStreams.size >= StremioAddonManager.MAX_TOTAL_STREAMS) break
                val dedupKey = if (s.isTorrent) {
                    "t:${s.url.substringBefore('&').lowercase(Locale.US)}:${s.fileIdx ?: -1}"
                } else {
                    s.url
                }
                if (seenKeys.add(dedupKey)) {
                    mergedStreams.add(s)
                }
            }
        }
        mergedSubs.addAll(extraSubtitles)

        val stillLoading = !cancelled.get() && completedStreamAddons.get() < addonNames.size
        val diag = if (!stillLoading && mergedStreams.isEmpty()) {
            buildDiagnosticError(hiddenTorrents)
        } else null

        StremioStreamAggregation(
            streams = mergedStreams,
            subtitles = StremioParser.mergeSubtitles(mergedSubs),
            hiddenTorrentCount = hiddenTorrents,
            loadingMore = stillLoading,
            diagnosticError = diag
        )
    }

    private fun buildDiagnosticError(hiddenTorrents: Int): String? {
        if (hiddenTorrents > 0) {
            return "$hiddenTorrents torrent stream${if (hiddenTorrents == 1) "" else "s"} hidden. Enable Show Torrent Streams in Settings > Sources & Addons."
        }
        if (addonNames.isEmpty()) {
            return "No stream addons enabled. Check Settings > Sources & Addons > Stremio Addons."
        }
        val blockedCount = states.count { it == AddonQueryState.BLOCKED }
        val failedCount = states.count { it == AddonQueryState.FAILED }
        return when {
            blockedCount > 0 && failedCount == 0 ->
                "No streams found ($blockedCount addon${if (blockedCount == 1) "" else "s"} blocked by Cloudflare/HTTP 403)."
            failedCount > 0 ->
                "No playable streams found ($failedCount of ${addonNames.size} stream addons timed out or failed)."
            else -> null
        }
    }
}

/**
 * Manages installed Stremio addons (`config/stremio_addons.json`), synchronous default addon seeding
 * matching Moviebox-Desktop, core Cinemeta protection, bounded caching, meta resolution, progressive
 * parallel stream/subtitle querying, and TorrServe gateway probing.
 */
class StremioAddonManager(
    private val configDir: File
) {
    companion object {
        const val CINEMETA_URL = "https://v3-cinemeta.strem.io/manifest.json"
        const val CINEMETA_ID = "com.linvo.cinemeta"
        const val DEFAULT_TORRENT_SERVER_URL = "http://127.0.0.1:8090"

        internal const val MAX_TOTAL_STREAMS = 300
        private const val ADDONS_FILE_NAME = "stremio_addons.json"
        private const val SEEDED_FILE_NAME = "stremio_addons_seeded.json"
        private const val HDHUB_PREFIX = "https://hdhub.thevolecitor.qzz.io/"
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024 // 2 MB cap for 1 GB TV safety
        private const val MAX_STREAMS_PER_ADDON = 60
        private const val ADDON_TIMEOUT_SEC = 15L
        private const val STREAM_TIMEOUT_SEC = 35L
        private const val STREAM_RETRY_DELAY_MS = 700L
        private const val CATALOG_CACHE_MAX = 64
        private const val CATALOG_CACHE_TTL_MS = 5 * 60_000L
        private const val META_CACHE_MAX = 96
        private const val META_CACHE_TTL_MS = 15 * 60_000L
        private const val TORRENT_PROBE_TTL_MS = 15_000L

        /** Exact built-in stream addon list from Moviebox-Desktop `config.rs` (`DEFAULT_ADDONS`). */
        val DEFAULT_ADDONS: List<Pair<String, String>> = listOf(
            "Torrentio" to "https://torrentio.strem.fun/manifest.json",
            "NoTorrent2" to "https://addon.notorrent2.workers.dev/manifest.json",
            "HDHub" to "https://hdhub.thevolecitor.qzz.io/eyJ0b3Jib3giOiJ1bnNldCIsInF1YWxpdGllcyI6IjEwODBwLDcyMHAsNDgwcCIsInNvcnQiOiJkZXNjIn0/manifest.json",
            "Absolute Cinema" to "https://cinema.debrid.in/manifest.json",
            "PenguPlay" to "https://pengu.uk/manifest.json",
            "WebStreamrMBG" to "https://87d6a6ef6b58-webstreamrmbg.baby-beamup.club/manifest.json",
            "FlixNest" to "https://flixnest.app/flix-streams/manifest.json",
            "TorrentClaw" to "https://torrentclaw.com/api/stremio/manifest.json",
            "Nebula Streams" to "https://nebulastreams.onrender.com/manifest.json",
            "AnimeStream" to "https://animestream-addon.keypop3750.workers.dev/manifest.json",
            "YAStream" to "https://yastream.tamthai.de/manifest.json",
            "Pipe" to "https://pipe.boringways.workers.dev/manifest.json",
            "CNCVerse Bridge" to "https://cncverse.dpdns.org/manifest.json",
            "ShowBox" to "https://showbox.codiv.dpdns.org/manifest.json",
            "PlavioHD" to "https://hd.plavio.site/manifest.json",
            "DesiTVHub" to "https://manifest.desitvhub.eu.org/manifest.json"
        )

        val DEFAULT_ADDON_URLS: List<String> = DEFAULT_ADDONS.map { it.second }

        /** Creates a zero-network-wait default stream addon record matching Desktop's `InstalledAddon::stream_default`. */
        fun streamDefaultAddon(name: String, url: String): InstalledStremioAddon {
            val idSlug = name.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), ".").trim('.')
            val manifest = StremioManifest(
                id = "builtin.$idSlug",
                name = name,
                version = "1.0.0",
                description = "Built-in stream addon",
                types = emptyList(),
                idPrefixes = emptyList(),
                resources = listOf(StremioResource(name = "stream")),
                catalogs = emptyList()
            )
            return InstalledStremioAddon(
                id = manifest.id,
                manifestUrl = url,
                enabled = true,
                installedAt = System.currentTimeMillis(),
                manifest = manifest
            )
        }

        /** Built-in Cinemeta manifest snapshot so first launch needs zero network wait. */
        fun defaultCinemetaManifest(): StremioManifest = StremioManifest(
            id = CINEMETA_ID,
            name = "Cinemeta",
            version = "3.0.13",
            description = "The official addon for movie and series catalogs and metadata.",
            types = listOf("movie", "series"),
            idPrefixes = listOf("tt"),
            resources = listOf(
                StremioResource(name = "catalog"),
                StremioResource(name = "meta", types = listOf("movie", "series"), idPrefixes = listOf("tt"))
            ),
            catalogs = listOf(
                StremioCatalog(
                    type = "movie",
                    id = "top",
                    name = "Popular",
                    extra = listOf(
                        StremioCatalogExtra(name = "genre", options = listOf("Action", "Adventure", "Animation", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy", "History", "Horror", "Mystery", "Romance", "Sci-Fi", "Thriller", "War")),
                        StremioCatalogExtra(name = "skip"),
                        StremioCatalogExtra(name = "search")
                    )
                ),
                StremioCatalog(
                    type = "series",
                    id = "top",
                    name = "Popular",
                    extra = listOf(
                        StremioCatalogExtra(name = "genre", options = listOf("Action", "Adventure", "Animation", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy", "History", "Horror", "Mystery", "Romance", "Sci-Fi", "Thriller", "War")),
                        StremioCatalogExtra(name = "skip"),
                        StremioCatalogExtra(name = "search")
                    )
                ),
                StremioCatalog(
                    type = "movie",
                    id = "imdbRating",
                    name = "Featured",
                    extra = listOf(
                        StremioCatalogExtra(name = "genre", options = listOf("Action", "Adventure", "Animation", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy", "History", "Horror", "Mystery", "Romance", "Sci-Fi", "Thriller", "War")),
                        StremioCatalogExtra(name = "skip")
                    )
                ),
                StremioCatalog(
                    type = "series",
                    id = "imdbRating",
                    name = "Featured",
                    extra = listOf(
                        StremioCatalogExtra(name = "genre", options = listOf("Action", "Adventure", "Animation", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy", "History", "Horror", "Mystery", "Romance", "Sci-Fi", "Thriller", "War")),
                        StremioCatalogExtra(name = "skip")
                    )
                )
            )
        )
    }

    private data class CacheEntry<T>(val value: T, val expiresAtMs: Long)

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    private val lock = Any()
    private val addonsFile = File(configDir, ADDONS_FILE_NAME)
    private val seededFile = File(configDir, SEEDED_FILE_NAME)

    private val catalogCache = object : LinkedHashMap<String, CacheEntry<List<ProviderCatalogItem>>>(CATALOG_CACHE_MAX + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry<List<ProviderCatalogItem>>>?): Boolean =
            size > CATALOG_CACHE_MAX
    }

    private val metaCache = object : LinkedHashMap<String, CacheEntry<StremioMeta>>(META_CACHE_MAX + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry<StremioMeta>>?): Boolean =
            size > META_CACHE_MAX
    }

    @Volatile
    private var cachedTorrentProbe: Pair<String, CacheEntry<Boolean>>? = null

    private val threadCounter = AtomicInteger(1)
    private val queryExecutor = Executors.newFixedThreadPool(10) { runnable ->
        Thread(runnable, "stremio-q-${threadCounter.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    private val addonClient: OkHttpClient by lazy {
        NetworkModule.sharedClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(ADDON_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(ADDON_TIMEOUT_SEC, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val torrentProbeClient: OkHttpClient by lazy {
        NetworkModule.sharedClient.newBuilder()
            .connectTimeout(600, TimeUnit.MILLISECONDS)
            .readTimeout(600, TimeUnit.MILLISECONDS)
            .callTimeout(900, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .build()
    }

    private val addons = mutableListOf<InstalledStremioAddon>()

    init {
        loadFromDiskOrSeedDefault()
    }

    private fun addonUrlKey(url: String): String =
        url.trim().trimEnd('/').lowercase(Locale.US)

    private fun writeAtomically(file: File, content: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
    }

    private fun ensureCoreCinemetaLocked(): Boolean {
        val idx = addons.indexOfFirst { it.isCore() }
        if (idx >= 0) {
            if (!addons[idx].enabled) {
                addons[idx] = addons[idx].copy(enabled = true)
                return true
            }
            return false
        }
        addons.add(
            0,
            InstalledStremioAddon(
                id = CINEMETA_ID,
                manifestUrl = CINEMETA_URL,
                enabled = true,
                installedAt = System.currentTimeMillis(),
                manifest = defaultCinemetaManifest()
            )
        )
        return true
    }

    private fun loadFromDiskOrSeedDefault() {
        synchronized(lock) {
            addons.clear()
            if (addonsFile.exists()) {
                runCatching {
                    val root = JSONObject(addonsFile.readText())
                    val arr = root.optJSONArray("addons") ?: JSONArray()
                    val seenIds = HashSet<String>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val rawUrl = o.optString("manifestUrl", "").trim()
                        val manifestUrl = StremioUrl.normalizeManifestUrl(rawUrl) ?: continue
                        val manifestObj = o.optJSONObject("manifest") ?: continue
                        val manifest = runCatching { StremioParser.parseManifest(manifestObj.toString()) }.getOrNull() ?: continue
                        val id = o.optString("id", manifest.id).trim().ifEmpty { manifest.id }
                        if (!seenIds.add(id.lowercase(Locale.US))) continue
                        addons.add(
                            InstalledStremioAddon(
                                id = id,
                                manifestUrl = manifestUrl,
                                enabled = o.optBoolean("enabled", true),
                                installedAt = o.optLong("installedAt", 0L),
                                manifest = manifest
                            )
                        )
                    }
                }
            }
            if (ensureCoreCinemetaLocked() || !addonsFile.exists()) {
                saveLocked()
            }
        }
    }

    private fun saveLocked() {
        val arr = JSONArray()
        for (a in addons) {
            arr.put(JSONObject().apply {
                put("id", a.id)
                put("manifestUrl", a.manifestUrl)
                put("enabled", a.enabled)
                put("installedAt", a.installedAt)
                put("manifest", StremioParser.manifestToJson(a.manifest))
            })
        }
        val root = JSONObject().apply { put("addons", arr) }
        writeAtomically(addonsFile, root.toString(2))
    }

    fun listAddons(): List<InstalledStremioAddon> = synchronized(lock) { addons.toList() }

    /**
     * Synchronously seeds all built-in default stream addons once (matching Moviebox-Desktop's
     * `config.rs:seed_default_addons`), with zero startup network wait.
     * Offered URLs are recorded in `stremio_addons_seeded.json` so deleted addons stay deleted,
     * and legacy HDHub URLs are automatically replaced by the current preset URL.
     */
    fun seedDefaultAddons() {
        synchronized(lock) {
            val seeded = LinkedHashSet<String>()
            runCatching {
                if (seededFile.exists()) {
                    val arr = JSONArray(seededFile.readText())
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i, "").trim()
                        if (s.isNotEmpty()) seeded.add(addonUrlKey(s))
                    }
                }
            }

            var changed = ensureCoreCinemetaLocked()
            for ((name, url) in DEFAULT_ADDONS) {
                val key = addonUrlKey(url)
                if (key in seeded) continue
                seeded.add(key)
                changed = true

                if (addons.any { addonUrlKey(it.manifestUrl) == key }) continue
                if (url.startsWith(HDHUB_PREFIX, ignoreCase = true)) {
                    addons.removeAll { it.manifestUrl.startsWith(HDHUB_PREFIX, ignoreCase = true) }
                }
                addons.add(streamDefaultAddon(name, url))
            }

            if (changed) {
                saveLocked()
                writeAtomically(seededFile, JSONArray(seeded.toList()).toString())
            }
        }
    }

    fun findAddonById(addonId: String): InstalledStremioAddon? = synchronized(lock) {
        addons.firstOrNull { it.id.equals(addonId, ignoreCase = true) }
    }

    private val ADDON_UA = "MovieBox-Tui/1.0 (Addon-Client)"

    fun fetchJson(
        url: String,
        timeoutSec: Long = ADDON_TIMEOUT_SEC,
        allowBadRequestJson: Boolean = false,
        userAgent: String = ADDON_UA
    ): String {
        val client = if (timeoutSec == ADDON_TIMEOUT_SEC) {
            addonClient
        } else {
            addonClient.newBuilder()
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .callTimeout(timeoutSec, TimeUnit.SECONDS)
                .build()
        }
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", userAgent)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val acceptBody = resp.isSuccessful || allowBadRequestJson
            if (!acceptBody) {
                throw HttpStatusException(resp.code)
            }
            val body = resp.body ?: throw IOException("Empty response")
            val contentLength = body.contentLength()
            if (contentLength > MAX_RESPONSE_BYTES) {
                throw IOException("Response too large")
            }
            val input = body.byteStream()
            val out = ByteArrayOutputStream(minOf(contentLength.coerceAtLeast(4096L).toInt(), 64 * 1024))
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_RESPONSE_BYTES) {
                    throw IOException("Response exceeded size limit")
                }
                out.write(buf, 0, n)
            }
            val text = out.toString(Charsets.UTF_8.name())
            if (!resp.isSuccessful) {
                val trimmed = text.trim()
                val looksLikeStremioJson = trimmed.startsWith("{") &&
                    (trimmed.contains("\"streams\"") || trimmed.contains("\"metas\"") || trimmed.contains("\"subtitles\""))
                if (!looksLikeStremioJson) {
                    throw HttpStatusException(resp.code)
                }
            }
            return text
        }
    }

    fun fetchJsonResilient(
        url: String,
        timeoutSec: Long = ADDON_TIMEOUT_SEC,
        retries: Int = 0,
        allowBadRequestJson: Boolean = false
    ): String {
        var attempt = 0
        var lastError: Exception? = null
        while (attempt <= retries) {
            try {
                return fetchJson(url, timeoutSec, allowBadRequestJson)
            } catch (e: HttpStatusException) {
                lastError = e
                if (e.code == 403) {
                    return fetchJson(url, timeoutSec, allowBadRequestJson, NetworkModule.CHROME_UA)
                }
                if (e.code == 400 || e.code == 404) {
                    val altUrl = StremioParser.buildAlternateColonUrl(url)
                    if (altUrl != null) {
                        try {
                            return fetchJson(altUrl, timeoutSec, allowBadRequestJson)
                        } catch (altErr: Exception) {
                            lastError = altErr
                        }
                    }
                    throw lastError ?: e
                }
            } catch (e: Exception) {
                lastError = e
            }
            attempt++
            if (attempt <= retries) {
                runCatching { Thread.sleep(STREAM_RETRY_DELAY_MS) }
            }
        }
        throw lastError ?: IOException("Request failed")
    }

    fun fetchCatalogsParallel(
        tasks: List<() -> List<ProviderCatalogItem>>,
        timeoutSec: Long = ADDON_TIMEOUT_SEC
    ): List<List<ProviderCatalogItem>> {
        if (tasks.isEmpty()) return emptyList()
        if (tasks.size == 1) {
            return listOf(runCatching { tasks.first().invoke() }.getOrDefault(emptyList()))
        }
        val futures: List<Future<List<ProviderCatalogItem>>> = tasks.map { task ->
            queryExecutor.submit(Callable { task() })
        }
        return futures.map { fut ->
            runCatching { fut.get(timeoutSec, TimeUnit.SECONDS) }.getOrDefault(emptyList())
        }
    }

    fun installAddon(rawUrl: String): Pair<Boolean, String> {
        val normalized = StremioUrl.normalizeManifestUrl(rawUrl)
            ?: return false to "Invalid Stremio addon URL. Use https://.../manifest.json, http://... (LAN), or stremio://..."
        val json = try {
            fetchJsonResilient(normalized, timeoutSec = 15L)
        } catch (e: Exception) {
            return false to "Could not fetch addon manifest (${e.message ?: "network error"})."
        }
        val manifest = try {
            StremioParser.parseManifest(json)
        } catch (e: IllegalArgumentException) {
            return false to (e.message ?: "Invalid Stremio manifest.")
        }

        synchronized(lock) {
            val urlKey = addonUrlKey(normalized)
            val idx = addons.indexOfFirst {
                it.id.equals(manifest.id, ignoreCase = true) || addonUrlKey(it.manifestUrl) == urlKey
            }
            val record = InstalledStremioAddon(
                id = manifest.id,
                manifestUrl = normalized,
                enabled = true,
                installedAt = System.currentTimeMillis(),
                manifest = manifest
            )
            if (idx >= 0) {
                addons[idx] = record
            } else {
                addons.add(record)
            }
            saveLocked()
        }
        clearCaches()
        return true to "Installed ${manifest.name} v${manifest.version}."
    }

    fun toggleAddon(addonId: String): Pair<Boolean, String> = synchronized(lock) {
        val idx = addons.indexOfFirst { it.id.equals(addonId, ignoreCase = true) }
        if (idx < 0) return false to "Addon not found."
        val cur = addons[idx]
        if (cur.isCore() && cur.enabled) {
            return false to "${cur.manifest.name} is a core catalog addon and cannot be disabled."
        }
        val next = cur.copy(enabled = !cur.enabled)
        addons[idx] = next
        saveLocked()
        clearCaches()
        true to "${next.manifest.name}: ${if (next.enabled) "Enabled" else "Disabled"}."
    }

    fun removeAddon(addonId: String): Pair<Boolean, String> = synchronized(lock) {
        val idx = addons.indexOfFirst { it.id.equals(addonId, ignoreCase = true) }
        if (idx < 0) return false to "Addon not found."
        val target = addons[idx]
        if (target.isCore()) {
            return false to "${target.manifest.name} is a core catalog addon and cannot be removed."
        }
        val removed = addons.removeAt(idx)
        saveLocked()
        clearCaches()
        true to "Removed ${removed.manifest.name}."
    }

    fun refreshAddon(addonId: String): Pair<Boolean, String> {
        val target = findAddonById(addonId) ?: return false to "Addon not found."
        val json = try {
            fetchJsonResilient(target.manifestUrl, timeoutSec = 15L)
        } catch (e: Exception) {
            return false to "Could not refresh ${target.manifest.name} (${e.message ?: "network error"})."
        }
        val manifest = try {
            StremioParser.parseManifest(json)
        } catch (e: IllegalArgumentException) {
            return false to "${target.manifest.name}: ${e.message ?: "invalid manifest"}."
        }
        synchronized(lock) {
            val idx = addons.indexOfFirst { it.id.equals(target.id, ignoreCase = true) }
            if (idx >= 0) {
                addons[idx] = addons[idx].copy(id = manifest.id, manifest = manifest)
                saveLocked()
            }
        }
        clearCaches()
        return true to "Refreshed ${manifest.name} v${manifest.version}."
    }

    fun refreshAllAddons(): Pair<Boolean, String> {
        val snapshot = listAddons()
        if (snapshot.isEmpty()) return false to "No Stremio addons installed."
        var okCount = 0
        var failCount = 0
        for (a in snapshot) {
            val (ok, _) = refreshAddon(a.id)
            if (ok) okCount++ else failCount++
        }
        return if (okCount > 0) {
            val suffix = if (failCount > 0) " ($failCount failed)" else ""
            true to "Refreshed $okCount addon${if (okCount == 1) "" else "s"}$suffix."
        } else {
            false to "Failed to refresh addons."
        }
    }

    fun getCachedCatalog(key: String): List<ProviderCatalogItem>? = synchronized(lock) {
        val entry = catalogCache[key] ?: return null
        if (entry.expiresAtMs <= System.currentTimeMillis()) {
            catalogCache.remove(key)
            return null
        }
        entry.value
    }

    fun putCachedCatalog(key: String, items: List<ProviderCatalogItem>) = synchronized(lock) {
        catalogCache[key] = CacheEntry(items, System.currentTimeMillis() + CATALOG_CACHE_TTL_MS)
    }

    fun getCachedMeta(subjectId: String): StremioMeta? = synchronized(lock) {
        val entry = metaCache[subjectId] ?: return null
        if (entry.expiresAtMs <= System.currentTimeMillis()) {
            metaCache.remove(subjectId)
            return null
        }
        entry.value
    }

    fun putCachedMeta(subjectId: String, meta: StremioMeta) = synchronized(lock) {
        metaCache[subjectId] = CacheEntry(meta, System.currentTimeMillis() + META_CACHE_TTL_MS)
    }

    /**
     * Resolves metadata across enabled addons (ported from Moviebox-Desktop `addons/mod.rs:details`):
     * tries `meta`-providing addons first (core Cinemeta first), then fallback addons, trying
     * `type` first then `["series", "movie", "tv", "anime", "other"]`.
     */
    fun resolveMeta(
        primaryAddon: InstalledStremioAddon?,
        type: String,
        metaId: String,
        subjectId: String,
        providerLabel: String
    ): StremioMeta? {
        getCachedMeta(subjectId)?.let { return it }

        val enabled = listAddons().filter { it.enabled }
        val orderedTypes = listOf(type.lowercase(Locale.US), "series", "movie", "tv", "anime", "other")
            .filter { it.isNotBlank() }
            .distinct()

        val metaProviders = buildList {
            if (primaryAddon != null && primaryAddon.enabled && primaryAddon.manifest.hasResource("meta")) {
                add(primaryAddon)
            }
            for (a in enabled.sortedByDescending { it.isCore() }) {
                if (primaryAddon != null && a.id.equals(primaryAddon.id, ignoreCase = true)) continue
                if (a.manifest.hasResource("meta")) add(a)
            }
        }

        var bestFallback: StremioMeta? = null
        for (candidate in metaProviders) {
            for (tryType in orderedTypes) {
                if (!candidate.manifest.supportsResource("meta", tryType, metaId)) continue
                val url = StremioParser.buildMetaUrl(candidate.baseUrl, tryType, metaId)
                val json = runCatching { fetchJsonResilient(url, timeoutSec = ADDON_TIMEOUT_SEC) }.getOrNull()
                    ?: continue
                val parsed = StremioParser.parseMetaResponse(
                    jsonText = json,
                    subjectId = subjectId,
                    providerLabel = providerLabel,
                    fallbackType = tryType,
                    fallbackMetaId = metaId
                ) ?: continue
                if (parsed.details.title.isBlank()) continue
                // Prefer series metadata that includes episodes (`videos`).
                if (parsed.details.series && parsed.details.seasons.isEmpty()) {
                    if (bestFallback == null) bestFallback = parsed
                    continue
                }
                putCachedMeta(subjectId, parsed)
                return parsed
            }
        }

        if (bestFallback != null) {
            putCachedMeta(subjectId, bestFallback)
            return bestFallback
        }
        return null
    }

    /**
     * Starts a progressive multi-addon stream & subtitle aggregation session.
     * Callers can wait briefly via `session.awaitInitialAndSnapshot(1200L)` and then poll
     * `session.snapshot()` while `loadingMore == true`.
     */
    fun startProgressiveStreamFetch(
        type: String,
        videoId: String,
        showTorrents: Boolean,
        canOpenExternal: (String) -> Boolean,
        season: Int = 0,
        episode: Int = 0
    ): ProgressiveStreamSession {
        val enabled = listAddons().filter { it.enabled }
        val liveType = type.equals("tv", true) || type.equals("channel", true)
        val genericType = if (season > 0 || episode > 0) "series" else "movie"
        val candidateTypes = if (liveType) listOf(type) else listOf(type, genericType).distinct()
        fun requestType(a: InstalledStremioAddon, resource: String): String? =
            candidateTypes.firstOrNull { a.manifest.supportsResource(resource, it, videoId) }

        val streamAddons = enabled.filter {
            requestType(it, "stream") != null || it.manifest.supportsStreamFallback(type, videoId)
        }
        val subAddons = enabled.filter { requestType(it, "subtitles") != null }

        val session = ProgressiveStreamSession(
            addonNames = streamAddons.map { it.manifest.name },
            totalSubAddons = subAddons.size
        )
        if (streamAddons.isEmpty() && subAddons.isEmpty()) {
            return session
        }

        val launched = mutableListOf<Future<*>>()
        for ((idx, addon) in streamAddons.withIndex()) {
            launched.add(queryExecutor.submit {
                try {
                    val reqType = requestType(addon, "stream") ?: type
                    val url = StremioParser.buildStreamUrl(addon.baseUrl, reqType, videoId)
                    val json = fetchJsonResilient(
                        url = url,
                        timeoutSec = STREAM_TIMEOUT_SEC,
                        retries = 1,
                        allowBadRequestJson = true
                    )
                    val parsed = StremioParser.parseStreamsResponse(
                        jsonText = json,
                        addonName = addon.manifest.name,
                        showTorrents = showTorrents,
                        canOpenExternal = canOpenExternal,
                        maxPerAddon = MAX_STREAMS_PER_ADDON,
                        season = season,
                        episode = episode
                    )
                    session.recordAddonResult(idx, parsed)
                } catch (e: HttpStatusException) {
                    session.recordAddonFailure(idx, blocked = (e.code == 403), reason = "HTTP ${e.code}")
                } catch (e: Exception) {
                    session.recordAddonFailure(idx, blocked = false, reason = e.message ?: e.javaClass.simpleName)
                }
            })
        }

        for (addon in subAddons) {
            launched.add(queryExecutor.submit {
                val subs = runCatching {
                    val reqType = requestType(addon, "subtitles") ?: type
                    val url = StremioParser.buildSubtitlesUrl(addon.baseUrl, reqType, videoId)
                    val json = fetchJsonResilient(url, timeoutSec = ADDON_TIMEOUT_SEC)
                    StremioParser.parseSubtitlesResponse(json, addon.manifest.name)
                }.getOrDefault(emptyList())
                session.recordSubtitleResult(subs)
            })
        }

        session.attachFutures(launched)
        return session
    }

    /** Blocking convenience wrapper around [startProgressiveStreamFetch] (used by unit tests & sync callers). */
    fun fetchStreamsAndSubtitles(
        type: String,
        videoId: String,
        showTorrents: Boolean,
        canOpenExternal: (String) -> Boolean,
        season: Int = 0,
        episode: Int = 0
    ): StremioStreamAggregation {
        val session = startProgressiveStreamFetch(
            type = type,
            videoId = videoId,
            showTorrents = showTorrents,
            canOpenExternal = canOpenExternal,
            season = season,
            episode = episode
        )
        return session.awaitAllAndSnapshot(STREAM_TIMEOUT_SEC + 2L)
    }

    /**
     * Checks whether a local TorrServe / external torrent HTTP gateway is reachable (e.g. `http://127.0.0.1:8090`).
     */
    fun isTorrentServerReachable(serverBaseUrl: String = DEFAULT_TORRENT_SERVER_URL): Boolean {
        val base = serverBaseUrl.trim().trimEnd('/')
        if (base.isEmpty()) return false
        val now = System.currentTimeMillis()
        cachedTorrentProbe?.let { (cachedBase, entry) ->
            if (cachedBase == base && entry.expiresAtMs > now) {
                return entry.value
            }
        }
        val reachable = runCatching {
            val req = Request.Builder()
                .url("$base/echo")
                .get()
                .build()
            torrentProbeClient.newCall(req).execute().use { resp ->
                resp.isSuccessful
            }
        }.getOrDefault(false)
        cachedTorrentProbe = base to CacheEntry(reachable, now + TORRENT_PROBE_TTL_MS)
        return reachable
    }

    fun resolveTorrentStreamUrl(
        magnet: String,
        fileIdx: Int?,
        configuredServerUrl: String? = null
    ): String? {
        val base = configuredServerUrl?.trim()?.ifEmpty { null } ?: DEFAULT_TORRENT_SERVER_URL
        if (!isTorrentServerReachable(base)) return null
        return StremioParser.torrentGatewayUrl(base, magnet, fileIdx)
    }

    fun clearCaches() = synchronized(lock) {
        catalogCache.clear()
        metaCache.clear()
        cachedTorrentProbe = null
    }

    fun shutdown() {
        clearCaches()
        runCatching { queryExecutor.shutdownNow() }
    }
}
