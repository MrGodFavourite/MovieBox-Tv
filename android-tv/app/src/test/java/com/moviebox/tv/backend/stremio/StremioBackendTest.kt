package com.moviebox.tv.backend.stremio

import com.moviebox.tv.backend.JsonStore
import com.moviebox.tv.backend.ProviderCatalogItem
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
            "https://addon.example.com/secret-token-123/manifest.json",
            StremioUrl.normalizeManifestUrl("https://addon.example.com/secret-token-123/configure")
        )
        assertEquals(
            "https://v3-cinemeta.strem.io/manifest.json",
            StremioUrl.normalizeManifestUrl("v3-cinemeta.strem.io")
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

        // Invalid manifest (missing name and id) must throw
        var threw = false
        try {
            StremioParser.parseManifest("""{"resources":["stream"]}""")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun customCatalogAddonSupportsImdbStreamFallbackAndCustomTypes() {
        val manifestJson = """
            {
              "id": "org.example.customcat",
              "name": "Custom Catalog Addon",
              "version": "2.0.0",
              "types": ["movie", "series", "bollywood"],
              "idPrefixes": ["custom_"],
              "resources": ["catalog", "meta", "stream"],
              "catalogs": [
                {
                  "type": "bollywood",
                  "id": "top",
                  "name": "Bollywood Hits"
                },
                {
                  "type": "movie",
                  "id": "genre_search",
                  "name": "Movies",
                  "extra": [
                    { "name": "genre", "isRequired": true, "options": ["Action", "Drama"] },
                    { "name": "search" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val m = StremioParser.parseManifest(manifestJson)
        // Strict supportsResource checks custom_ prefix, while IMDb fallback allows querying Cinemeta tt titles
        assertFalse(m.supportsResource("stream", "movie", "tt0133093"))
        assertTrue(m.supportsStreamFallback("movie", "tt0133093"))
        assertTrue(m.supportsStreamFallback("series", "tt0903747:1:1"))
        assertFalse(m.supportsStreamFallback("movie", "tmdb:550"))

        // Custom catalog type "bollywood" is no longer dropped
        assertEquals(listOf("top", "genre_search"), m.browsableCatalogs().map { it.id })

        // Catalog with required genre + optional search must build a valid search URL
        val genreSearchCat = m.catalogs.first { it.id == "genre_search" }
        assertTrue(genreSearchCat.isSearchable())
        assertEquals(
            "https://addon.example.com/catalog/movie/genre_search/search=Dune.json",
            StremioParser.buildCatalogUrl("https://addon.example.com", genreSearchCat, search = "Dune")
        )

        // Fallback search catalogs work when manifest omits search extra
        val noSearchManifest = StremioParser.parseManifest(
            """
            {
              "id": "org.example.nosearch",
              "name": "No Search Extra",
              "types": ["movie", "series"],
              "resources": ["catalog", "stream"],
              "catalogs": [
                { "type": "movie", "id": "top", "name": "Top Movies" },
                { "type": "series", "id": "popular", "name": "Popular Series" }
              ]
            }
            """.trimIndent()
        )
        assertTrue(noSearchManifest.searchableCatalogs().isEmpty())
        val fallbackCats = noSearchManifest.fallbackSearchCatalogs()
        assertEquals(listOf("top", "popular"), fallbackCats.map { it.id })
        assertEquals(
            "https://addon.example.com/catalog/movie/top/search=Matrix.json",
            StremioParser.buildCatalogUrl(
                "https://addon.example.com",
                fallbackCats.first(),
                search = "Matrix",
                allowFallbackSearch = true
            )
        )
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

        // Percent-encoding for colons in video/meta IDs and colon fallback URL
        assertEquals(
            "https://addon.example.com/cfg/meta/anime/kitsu:12345.json",
            StremioParser.buildMetaUrl(base, "anime", "kitsu:12345")
        )
        val streamUrl = StremioParser.buildStreamUrl(base, "series", "tt0903747:1:2")
        assertEquals(
            "https://addon.example.com/cfg/stream/series/tt0903747:1:2.json",
            streamUrl
        )
        assertEquals(
            "https://addon.example.com/cfg/stream/series/tt0903747%3A1%3A2.json",
            StremioParser.buildAlternateColonUrl(streamUrl)
        )
        assertEquals(
            "https://addon.example.com/cfg/subtitles/movie/tt0133093.json",
            StremioParser.buildSubtitlesUrl(base, "movie", "tt0133093")
        )
    }

    @Test
    fun interleavesMoviesAndSeriesForCinemetaHomeAndSearch() {
        val movies = listOf(
            ProviderCatalogItem("stremio:movie:tt1", "Cinemeta", "Movie 1", "2024", false),
            ProviderCatalogItem("stremio:movie:tt2", "Cinemeta", "Movie 2", "2024", false)
        )
        val series = listOf(
            ProviderCatalogItem("stremio:series:tt3", "Cinemeta", "Series 1", "2024", true),
            ProviderCatalogItem("stremio:series:tt4", "Cinemeta", "Series 2", "2024", true)
        )
        val interleaved = AddonsProvider.interleaveCatalogLists(listOf(movies, series))
        assertEquals(
            listOf("Movie 1", "Series 1", "Movie 2", "Series 2"),
            interleaved.map { it.title }
        )

        val tmp = Files.createTempDirectory("stremio_presets_test").toFile()
        try {
            val mgr = StremioAddonManager(tmp)
            val provider = AddonsProvider(mgr, { true }, { true })
            assertEquals("Addons", provider.label)
            assertEquals("addons", provider.key)
            val presets = provider.browsePresets()
            assertTrue(presets.first().startsWith("All ("))
            assertTrue(presets.first().contains("Movies"))
            assertTrue(presets.first().contains("Series"))
            mgr.shutdown()
        } finally {
            tmp.deleteRecursively()
        }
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

        // 1. Torrents OFF, no external app available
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
    fun handlesMagnetUrlsBase32HashesDefaultTrackersAndTorrServeGateway() {
        // Base32 BTIH (32 chars of 'A' decodes to 20 zero bytes = 40 '0' hex chars)
        assertEquals(
            "0000000000000000000000000000000000000000",
            StremioParser.btihToHex("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        )

        val magnetStreamsJson = """
            {
              "streams": [
                {
                  "name": "MagnetAddon",
                  "title": "Show.S01E02.1080p.WEB-DL\n🌱 85",
                  "url": "magnet:?xt=urn:btih:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&dn=Show.S01E02",
                  "fileIdx": 1
                },
                {
                  "name": "WrongEpisode",
                  "title": "Show.S01E05.1080p.WEB-DL",
                  "infoHash": "0123456789abcdef0123456789abcdef01234567"
                }
              ]
            }
        """.trimIndent()

        val parsed = StremioParser.parseStreamsResponse(
            jsonText = magnetStreamsJson,
            addonName = "MagnetAddon",
            showTorrents = true,
            season = 1,
            episode = 2
        )
        assertEquals(1, parsed.streams.size)
        val s = parsed.streams.first()
        assertTrue(s.isTorrent)
        assertEquals(85, s.seeders)
        assertEquals(1, s.fileIdx)
        assertTrue(s.url.startsWith("magnet:?xt=urn:btih:0000000000000000000000000000000000000000"))
        assertTrue(s.url.contains("tracker.opentrackr.org"))

        val gateway = StremioParser.torrentGatewayUrl("http://127.0.0.1:8090/", s.url, s.fileIdx)
        assertTrue(gateway.startsWith("http://127.0.0.1:8090/stream?link=magnet"))
        assertTrue(gateway.contains("&index=2&play"))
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

    @Test
    fun seedsDefaultStreamAddonsSynchronouslyAndProtectsCoreCinemeta() {
        val tmp = Files.createTempDirectory("stremio_sync_seed_test").toFile()
        try {
            val mgr = StremioAddonManager(tmp)
            mgr.seedDefaultAddons()
            val list = mgr.listAddons()
            // Cinemeta + 16 Desktop DEFAULT_ADDONS
            assertEquals(1 + StremioAddonManager.DEFAULT_ADDONS.size, list.size)
            assertTrue(list.first().isCore())

            // Core Cinemeta cannot be disabled or removed
            val (toggleOk, _) = mgr.toggleAddon(StremioAddonManager.CINEMETA_ID)
            assertFalse(toggleOk)
            val (removeOk, _) = mgr.removeAddon(StremioAddonManager.CINEMETA_ID)
            assertFalse(removeOk)

            // Deleting a default stream addon stays deleted on subsequent seedDefaultAddons()
            val torrentio = list.first { it.manifest.name == "Torrentio" }
            val (delOk, _) = mgr.removeAddon(torrentio.id)
            assertTrue(delOk)
            mgr.seedDefaultAddons()
            assertTrue(mgr.listAddons().none { it.manifest.name == "Torrentio" })
            mgr.shutdown()
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun desktopParityResolutionDtsHdGuardSeasonWordsAndBlockedHeaders() {
        // Explicit 1080p in filename beats UHD in stream name, and DTS-HD is not misread as 720p HD.
        assertEquals(1080, StremioParser.parseResolutionPriority("Movie.1080p.DTS-HD.MA.mkv", "", "4K UHD"))
        assertEquals(0, StremioParser.parseResolutionPriority("Movie.DTS-HD.MA.5.1.mkv"))
        assertEquals(2160, StremioParser.parseResolutionPriority("", "Movie.2160p.WEB-DL"))
        assertEquals(2 to 5, StremioParser.parseSeasonEpisode("Season 2 Episode 5 - The Return"))
        assertTrue(StremioParser.isLowQualitySource("Movie.2025.HDCAM.x264"))
        assertFalse(StremioParser.isLowQualitySource("Movie.2025.1080p.WEB-DL"))
        assertEquals("movie" to "tt0133093", StremioSubjectId.decode("movie:tt0133093"))

        val json = """
            {
              "streams": [
                {
                  "name": "Addon",
                  "title": "Movie.DTS-HD.MA.mkv",
                  "url": "https://cdn.example.com/v.mp4",
                  "behaviorHints": {
                    "folderName": "Movie.2025.1080p.BluRay",
                    "proxyHeaders": {
                      "request": {
                        "Host": "evil.example.com",
                        "Content-Length": "999",
                        "Referer": "https://ok.example.com/"
                      }
                    }
                  }
                }
              ]
            }
        """.trimIndent()
        val parsed = StremioParser.parseStreamsResponse(json, "MyAddon", showTorrents = true)
        assertEquals(1, parsed.streams.size)
        val s = parsed.streams.first()
        assertEquals(1080, s.resolution)
        val hdrMap = s.headers.toMap()
        assertEquals("https://ok.example.com/", hdrMap["Referer"])
        assertNull(hdrMap["Host"])
        assertNull(hdrMap["Content-Length"])
    }

    @Test
    fun preservesFullAddonDisplayTitleAndDescriptionLines() {
        val json = """
            {
              "streams": [
                {
                  "name": "2160p | Cloud | ⚡ Cached • Comet TB INSTANT | Torbox",
                  "description": "💾 Apex.2026.2160p.NF.WEB-DL.DDP.5.1.Atmos.HDR10.H.265-CHDWEB.mkv\n🎧 Atmos | DD+ | DD 🔊 5.1\n📦 13 GB\n🏷️ dl.ddp.5.1.atmos.hdr10.h",
                  "url": "https://cdn.example.com/apex.mkv"
                }
              ]
            }
        """.trimIndent()
        val parsed = StremioParser.parseStreamsResponse(json, "Comet", showTorrents = true)
        assertEquals(1, parsed.streams.size)
        val s = parsed.streams.first()
        assertEquals("2160p | Cloud | ⚡ Cached • Comet TB INSTANT | Torbox", s.displayTitle)
        assertTrue(s.description.contains("Apex.2026.2160p.NF.WEB-DL"))
        assertTrue(s.description.contains("Atmos | DD+ | DD"))
        assertTrue(s.description.contains("13 GB"))
        assertTrue(s.description.contains("dl.ddp.5.1.atmos.hdr10.h"))
    }
}
