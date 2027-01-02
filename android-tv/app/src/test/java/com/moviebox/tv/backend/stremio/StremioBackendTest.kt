package com.moviebox.tv.backend.stremio

import com.moviebox.tv.backend.JsonStore
import com.moviebox.tv.backend.ProviderSubtitle
import com.moviebox.tv.backend.StorageMigration
import com.moviebox.tv.backend.StoredFavoriteItem
import com.moviebox.tv.backend.StoredHistoryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StremioBackendTest {

    @Test
    fun normalizesAndMasksManifestUrls() {
        assertEquals(
            "https://v3-cinemeta.strem.io/manifest.json",
            StremioUrl.normalizeManifestUrl("https://v3-cinemeta.strem.io/manifest.json")
        )
        assertEquals(
            "https://addon.example.com/secret-token-123/manifest.json",
            StremioUrl.normalizeManifestUrl("stremio://addon.example.com/secret-token-123/manifest.json")
        )
        assertEquals(
            "https://addon.example.com/secret-token-123/manifest.json",
            StremioUrl.normalizeManifestUrl("https://addon.example.com/secret-token-123/")
        )
        assertEquals(
            "http://192.168.1.50:7000/manifest.json",
            StremioUrl.normalizeManifestUrl("http://192.168.1.50:7000")
        )
        assertNull(StremioUrl.normalizeManifestUrl("ftp://example.com/manifest.json"))
        assertNull(StremioUrl.normalizeManifestUrl("not a url"))

        assertEquals(
            "https://addon.example.com/secret-token-123",
            StremioUrl.transportBaseUrl("https://addon.example.com/secret-token-123/manifest.json?foo=bar")
        )

        val masked = StremioUrl.maskUrl("https://addon.example.com/rd-apikey-99999/manifest.json?key=abc")
        assertFalse(masked.contains("rd-apikey-99999"))
        assertFalse(masked.contains("key=abc"))
        assertTrue(masked.contains("addon.example.com"))
    }

    @Test
    fun parsesManifestResourcesOverridesAndRejectsInvalid() {
        val manifestJson = """
            {
              "id": "org.example.multi",
              "name": "Example Multi",
              "version": "1.4.2",
              "description": "Catalog + Stream addon",
              "types": ["movie", "series"],
              "idPrefixes": ["tt"],
              "resources": [
                "catalog",
                {
                  "name": "stream",
                  "types": ["movie", "anime"],
                  "idPrefixes": ["tt", "kitsu:"]
                },
                {
                  "name": "subtitles",
                  "types": ["movie", "series"]
                }
              ],
              "catalogs": [
                {
                  "type": "movie",
                  "id": "popular",
                  "name": "Popular Movies",
                  "extra": [
                    { "name": "search" },
                    { "name": "skip" }
                  ]
                },
                {
                  "type": "movie",
                  "id": "search_only",
                  "name": "Search Only",
                  "extra": [
                    { "name": "search", "isRequired": true }
                  ]
                },
                {
                  "type": "series",
                  "id": "by_genre",
                  "name": "Genre Shows",
                  "extra": [
                    { "name": "genre", "isRequired": true, "options": ["Drama", "Sci-Fi"] }
                  ]
                },
                {
                  "type": "movie",
                  "id": "unresolvable",
                  "name": "Needs Unknown Extra",
                  "extra": [
                    { "name": "regionToken", "isRequired": true }
                  ]
                }
              ]
            }
        """.trimIndent()

        val m = StremioParser.parseManifest(manifestJson)
        assertEquals("org.example.multi", m.id)
        assertEquals("Example Multi", m.name)
        assertEquals("1.4.2", m.version)

        assertTrue(m.supportsResource("stream", "movie", "tt0133093"))
        assertTrue(m.supportsResource("stream", "anime", "kitsu:12345"))
        assertFalse(m.supportsResource("stream", "series", "tt0903747"))
        assertFalse(m.supportsResource("stream", "movie", "tmdb:550"))
        assertTrue(m.supportsResource("subtitles", "series", "tt0903747"))

        val browsable = m.browsableCatalogs()
        assertEquals(listOf("popular", "by_genre"), browsable.map { it.id })

        val searchable = m.searchableCatalogs()
        assertEquals(listOf("popular", "search_only"), searchable.map { it.id })

        // Invalid manifest (missing id) must throw
        var threw = false
        try {
            StremioParser.parseManifest("""{"name":"NoId","resources":["stream"]}""")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun buildsCatalogMetaStreamAndSubtitleUrls() {
        val base = "https://addon.example.com/cfg"
        val popular = StremioCatalog(
            type = "movie",
            id = "top",
            name = "Popular",
            extra = listOf(
                StremioCatalogExtra("search"),
                StremioCatalogExtra("skip"),
                StremioCatalogExtra("genre", options = listOf("Action", "Drama"))
            )
        )
        assertEquals(
            "https://addon.example.com/cfg/catalog/movie/top.json",
            StremioParser.buildCatalogUrl(base, popular)
        )
        assertEquals(
            "https://addon.example.com/cfg/catalog/movie/top/skip=20.json",
            StremioParser.buildCatalogUrl(base, popular, skip = 20)
        )
        assertEquals(
            "https://addon.example.com/cfg/catalog/movie/top/search=The%20Matrix.json",
            StremioParser.buildCatalogUrl(base, popular, search = "The Matrix")
        )

        val genreRequired = StremioCatalog(
            type = "series",
            id = "genres",
            name = "Genres",
            extra = listOf(StremioCatalogExtra("genre", isRequired = true, options = listOf("Sci-Fi", "Drama")))
        )
        assertEquals(
            "https://addon.example.com/cfg/catalog/series/genres/genre=Sci-Fi.json",
            StremioParser.buildCatalogUrl(base, genreRequired)
        )

        val unknownRequired = StremioCatalog(
            type = "movie",
            id = "locked",
            name = "Locked",
            extra = listOf(StremioCatalogExtra("customKey", isRequired = true))
        )
        assertNull(StremioParser.buildCatalogUrl(base, unknownRequired))

        // Percent-encoding for colons in video/meta IDs
        assertEquals(
            "https://addon.example.com/cfg/meta/anime/kitsu%3A12345.json",
            StremioParser.buildMetaUrl(base, "anime", "kitsu:12345")
        )
        assertEquals(
            "https://addon.example.com/cfg/stream/series/tt0903747%3A1%3A2.json",
            StremioParser.buildStreamUrl(base, "series", "tt0903747:1:2")
        )
        assertEquals(
            "https://addon.example.com/cfg/subtitles/movie/tt0133093.json",
            StremioParser.buildSubtitlesUrl(base, "movie", "tt0133093")
        )
    }

    @Test
    fun subjectIdRoundTripsColons() {
        val encoded = StremioSubjectId.encode("anime", "kitsu:12345")
        assertEquals("stremio:anime:kitsu:12345", encoded)
        assertEquals("anime" to "kitsu:12345", StremioSubjectId.decode(encoded))
        assertNull(StremioSubjectId.decode("moviebox:123"))
    }

    @Test
    fun mapsCustomEpisodeVideoIdsAndSpecials() {
        val metaJson = """
            {
              "meta": {
                "id": "kitsu:7442",
                "type": "series",
                "name": "Attack on Titan",
                "releaseInfo": "2013–2023",
                "imdbRating": "9.1",
                "genres": ["Action", "Drama"],
                "videos": [
                  { "id": "kitsu:7442:ova:1", "season": 0, "episode": 1, "title": "Ilse's Notebook" },
                  { "id": "kitsu:7442:1", "season": 1, "episode": 1, "title": "To You, 2000 Years From Now" },
                  { "id": "kitsu:7442:2", "episode": 2, "title": "That Day" }
                ]
              }
            }
        """.trimIndent()

        val subjectId = StremioSubjectId.encode("series", "kitsu:7442")
        val meta = StremioParser.parseMetaResponse(
            jsonText = metaJson,
            subjectId = subjectId,
            providerLabel = "Kitsu",
            fallbackType = "series",
            fallbackMetaId = "kitsu:7442"
        )
        assertNotNull(meta)
        meta!!
        assertEquals("Attack on Titan", meta.details.title)
        assertEquals("2013", meta.details.year)
        assertTrue(meta.details.series)
        assertEquals(listOf(1, 0), meta.details.seasons.map { it.number })
        assertEquals("kitsu:7442:ova:1", meta.videoIds[0 to 1])
        assertEquals("kitsu:7442:1", meta.videoIds[1 to 1])
        assertEquals("kitsu:7442:2", meta.videoIds[1 to 2])
    }

    @Test
    fun parsesDirectTorrentAndExternalStreamsAndMergesSubtitles() {
        val streamsJson = """
            {
              "streams": [
                {
                  "name": "Debrid 4K",
                  "title": "Movie.2024.2160p.WEB-DL.HEVC.HDR.4.5GB",
                  "url": "https://cdn.example.com/stream/master.m3u8",
                  "behaviorHints": {
                    "notWebReady": true,
                    "proxyHeaders": {
                      "request": {
                        "Referer": "https://ref.example.com/",
                        "User-Agent": "CustomAgent/1.0"
                      }
                    }
                  },
                  "subtitles": [
                    { "id": "en1", "lang": "eng", "url": "https://subs.example.com/en.vtt" }
                  ]
                },
                {
                  "name": "Torrentio",
                  "title": "Movie.2024.1080p.BluRay.x264\n👤 142 💾 2.1 GB",
                  "infoHash": "0123456789abcdef0123456789abcdef01234567",
                  "fileIdx": 3,
                  "sources": ["tracker:udp://tracker.opentrackr.org:1337/announce"]
                },
                {
                  "name": "Watch on Site",
                  "externalUrl": "https://watch.example.com/title/1"
                },
                {
                  "name": "Trailer",
                  "ytId": "dQw4w9WgXcQ"
                }
              ]
            }
        """.trimIndent()

        // 1. Default: torrents OFF, no external app available
        val resDefault = StremioParser.parseStreamsResponse(
            jsonText = streamsJson,
            addonName = "TestAddon",
            showTorrents = false,
            canOpenExternal = { false },
            maxPerAddon = 60
        )
        assertEquals(1, resDefault.streams.size)
        assertEquals(1, resDefault.hiddenTorrentCount)
        val direct = resDefault.streams.first()
        assertEquals(2160, direct.resolution)
        assertEquals("HEVC", direct.codec)
        assertEquals("m3u8", direct.streamType)
        assertEquals("https://ref.example.com/", direct.headers.toMap()["Referer"])
        assertEquals(1, resDefault.subtitles.size)

        // 2. Torrents ON + external app available
        val resAll = StremioParser.parseStreamsResponse(
            jsonText = streamsJson,
            addonName = "TestAddon",
            showTorrents = true,
            canOpenExternal = { true },
            maxPerAddon = 60
        )
        assertEquals(4, resAll.streams.size)
        assertEquals(0, resAll.hiddenTorrentCount)
        val torrent = resAll.streams[1]
        assertTrue(torrent.isTorrent)
        assertEquals(142, torrent.seeders)
        assertEquals(3, torrent.fileIdx)
        assertTrue(torrent.url.startsWith("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567"))
        assertTrue(torrent.url.contains("tr="))

        val ext = resAll.streams[2]
        assertTrue(ext.isExternal)
        assertEquals("https://watch.example.com/title/1", ext.url)

        val yt = resAll.streams[3]
        assertTrue(yt.isExternal)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", yt.url)

        // Subtitle deduplication across stream subtitles and dedicated subtitle addon
        val extraSubs = StremioParser.parseSubtitlesResponse(
            """
            {
              "subtitles": [
                { "id": "dup", "lang": "eng", "url": "https://subs.example.com/en.vtt" },
                { "id": "hi", "lang": "hin", "url": "https://subs.example.com/hi.srt" }
              ]
            }
            """.trimIndent(),
            "OpenSubtitles"
        )
        val merged = StremioParser.mergeSubtitles(resDefault.subtitles, extraSubs)
        assertEquals(2, merged.size)
        assertEquals(
            listOf("https://subs.example.com/en.vtt", "https://subs.example.com/hi.srt"),
            merged.map(ProviderSubtitle::url)
        )
    }

    @Test
    fun seedsDefaultCinemetaWithoutNetwork() {
        val tmp = Files.createTempDirectory("stremio_seed_test").toFile()
        try {
            val mgr = StremioAddonManager(tmp)
            val addons = mgr.listAddons()
            assertEquals(1, addons.size)
            assertEquals(StremioAddonManager.CINEMETA_ID, addons.first().id)
            assertEquals("Cinemeta", addons.first().manifest.name)
            assertTrue(addons.first().enabled)
            assertTrue(addons.first().manifest.hasCatalogSource())
            assertTrue(File(tmp, "stremio_addons.json").isFile)
            mgr.shutdown()
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun storageMigrationDeletesLegacyFilesAndPrunesRemovedProvidersOnce() {
        val root = Files.createTempDirectory("stremio_migration_test").toFile()
        try {
            val configDir = File(root, "config").apply { mkdirs() }
            val dataDir = File(root, "data").apply { mkdirs() }
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val filesDir = File(root, "files").apply { mkdirs() }

            val legacyRepos = File(configDir, "cloudstream_repos.json").apply { writeText("[]") }
            val legacyPlugins = File(configDir, "cloudstream_plugins.json").apply { writeText("[]") }
            val legacyCsDir = File(filesDir, "cloudstream").apply {
                mkdirs()
                File(this, "sample.cs3").writeText("old")
            }
            val legacyDexDir = File(cacheDir, "cloudstream_dex").apply {
                mkdirs()
                File(this, "old.dex").writeText("dex")
            }

            val store = JsonStore(configDir, dataDir, cacheDir, root.absolutePath)
            store.recordHistory(StoredHistoryItem("moviebox", "mb1", "MB Movie", "2024", false, 0, 0, "", 10, 100, false, 1L))
            store.recordHistory(StoredHistoryItem("castle", "cs1", "Castle Movie", "2024", false, 0, 0, "", 10, 100, false, 2L))
            store.recordHistory(StoredHistoryItem("pikashow", "pk1", "Pika Movie", "2024", false, 0, 0, "", 10, 100, false, 3L))
            store.recordHistory(StoredHistoryItem("cs:oldplugin", "c1", "CS Movie", "2024", false, 0, 0, "", 10, 100, false, 4L))
            store.recordHistory(StoredHistoryItem("stremio:com.linvo.cinemeta", "stremio:movie:tt0133093", "The Matrix", "1999", false, 0, 0, "", 10, 100, false, 5L))

            store.toggleFavorite(StoredFavoriteItem("fourkhdhub", "fh1", "4K Movie", "2024", false, "", 1L))
            store.toggleFavorite(StoredFavoriteItem("castle", "cs2", "Castle Fav", "2024", false, "", 2L))

            val ranFirst = StorageMigration.runOnce(configDir, filesDir, cacheDir, store)
            assertTrue(ranFirst)
            assertFalse(legacyRepos.exists())
            assertFalse(legacyPlugins.exists())
            assertFalse(legacyCsDir.exists())
            assertFalse(legacyDexDir.exists())

            val keptHistory = store.loadHistory().map { it.provider }.toSet()
            assertEquals(setOf("moviebox", "stremio:com.linvo.cinemeta"), keptHistory)
            val keptFavs = store.loadFavorites().map { it.provider }.toSet()
            assertEquals(setOf("fourkhdhub"), keptFavs)

            // Second run must be a no-op because marker file exists.
            val ranSecond = StorageMigration.runOnce(configDir, filesDir, cacheDir, store)
            assertFalse(ranSecond)
        } finally {
            root.deleteRecursively()
        }
    }
}
