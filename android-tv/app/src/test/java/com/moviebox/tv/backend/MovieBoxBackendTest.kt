package com.moviebox.tv.backend

import com.moviebox.tv.backend.cloudstream.CloudStreamManager
import com.moviebox.tv.backend.providers.FourKHdHubProvider
import com.moviebox.tv.backend.providers.MovieBoxCrypto
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.plugins.Plugin
import com.moviebox.tv.backend.providers.CastleProvider
import com.moviebox.tv.backend.providers.MovieBoxProvider
import com.moviebox.tv.backend.providers.PikaShowProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class MovieBoxBackendTest {
    @Test
    fun movieBoxCryptoGeneratesTokenAndSignature() {
        val ts = 1700000000000L
        val token = MovieBoxCrypto.generateXClientToken(ts)
        assertTrue(token.startsWith("$ts,"))
        assertEquals(32, token.substringAfter(",").length)

        val sig = MovieBoxCrypto.generateXTrSignature(
            method = "GET",
            accept = "application/json",
            contentType = "application/json",
            url = "https://api6.aoneroom.com/wefeed-mobile-bff/tab-operating?page=1&tabId=2&version=",
            body = null,
            timestampMs = ts
        )
        assertTrue(sig.startsWith("$ts|2|"))
    }

    @Test
    fun metadataParserAvoidsTcFalsePositive() {
        val badges = MetadataParser.parseBadges("The Switch 2024 1080p WEB-DL HEVC Hindi English")
        assertEquals(1080, badges.resolution)
        assertEquals("HEVC", badges.codec)
        assertEquals("WEB-DL", badges.source)
        assertNull(MetadataParser.parseBadges("Catch Me If You Can").source)
    }

    @Test
    fun movieBoxFiltersTrapAndPreviewUrls() {
        val prov = MovieBoxProvider()
        assertTrue(prov.isTrapOrPreview("https://cdn.example.com/preview/clip.mp4", 120, 50_000_000L))
        assertTrue(prov.isTrapOrPreview("https://cdn.example.com/low/360p/clip.mp4", 120, 50_000_000L))
        assertTrue(prov.isTrapOrPreview("https://cdn.example.com/video.mp4", 15, 2_000_000L))
        assertTrue(prov.isTrapOrPreview("https://macdn.aoneroom.com/b164fbfb4347792950bdfbfb563d39d9.mp4", 120, 50_000_000L))
        assertTrue(prov.isTrapOrPreview("https://cdn.example.com/please_update.mp4", 120, 50_000_000L))
        assertFalse(prov.isTrapOrPreview("https://cdn.example.com/movie.mp4", 5400, 1_500_000_000L))
    }

    @Test
    fun cloudStreamParsesRepoAndPluginsJson() {
        assertEquals(
            "https://example.com/repo.json",
            CloudStreamManager.normalizeRepoUrl("cloudstreamrepo://example.com/repo.json")
        )
        val repoJson = """
            {
              "name": "Sample Repo",
              "description": "Test extensions",
              "pluginLists": ["https://example.com/plugins.json"]
            }
        """.trimIndent()
        val (name, desc, lists) = CloudStreamManager.parseRepoManifest(repoJson, "https://example.com/repo.json")
        assertEquals("Sample Repo", name)
        assertEquals("Test extensions", desc)
        assertEquals(listOf("https://example.com/plugins.json"), lists)

        val pluginsJson = """
            [
              {
                "internalName": "StreamPlay",
                "name": "StreamPlay",
                "url": "https://example.com/StreamPlay.cs3",
                "version": 5,
                "language": "en",
                "status": 1,
                "tvTypes": ["Movie", "TvSeries"]
              },
              {
                "internalName": "DownProvider",
                "name": "DownProvider",
                "url": "https://example.com/Down.cs3",
                "status": 0
              }
            ]
        """.trimIndent()
        val plugins = CloudStreamManager.parsePluginsJsonArray(pluginsJson, "https://example.com/repo.json")
        assertEquals(1, plugins.size)
        assertEquals("StreamPlay", plugins[0].internalName)
        assertEquals(listOf("Movie", "TvSeries"), plugins[0].tvTypes)
    }

    @Test
    fun fourKHdHubDecodesGreenMotorsAndWatchOnline() {
        val target = "https://hubcloud.foo/drive/abc123"
        val targetB64 = Base64.getEncoder().encodeToString(target.toByteArray(Charsets.UTF_8))
        val json = """{"o":"$targetB64"}"""
        val b64Once = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        val rot = FourKHdHubProvider.rot13(b64Once)
        val b64Twice = Base64.getEncoder().encodeToString(rot.toByteArray(Charsets.UTF_8))
        val payload = Base64.getEncoder().encodeToString(b64Twice.toByteArray(Charsets.UTF_8))
        val html = "<script>s('o','$payload',180);</script>"

        assertEquals(payload, FourKHdHubProvider.extractGreenMotorsPayload(html))
        assertEquals(target, FourKHdHubProvider.decodeGreenMotorsPayload(payload))

        val direct = "https://cdn.r2.dev/movie.mkv"
        val encodedDirect = Base64.getEncoder().withoutPadding().encodeToString(direct.toByteArray(Charsets.UTF_8))
        assertEquals(
            direct,
            FourKHdHubProvider.unwrapWatchOnlineUrl("https://player.pages.dev/?u=$encodedDirect")
        )
        assertEquals(
            direct,
            FourKHdHubProvider.unwrapWatchOnlineUrl("https://hubcloud.foo/play4u?u=$encodedDirect")
        )
        assertNull(FourKHdHubProvider.unwrapWatchOnlineUrl("https://example.com/?u=$encodedDirect"))
    }

    @Test
    fun fourKHdHubHandlesPixelDrainValidationAndScoring() {
        assertEquals(
            "https://pixeldrain.dev/api/file/abc123?download",
            FourKHdHubProvider.pixeldrainApiUrl("https://pixeldrain.dev/u/abc123")
        )
        assertEquals(
            "https://pixeldrain.com/api/file/xyz_9?download",
            FourKHdHubProvider.pixeldrainApiUrl("https://pixeldrain.com/api/file/xyz_9")
        )
        val scriptHtml = """
            <script>const a = "https://pixeldrain.dev/u/PD01"; const b = 'https://pixeldrain.com/api/file/PD02';</script>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://pixeldrain.dev/api/file/PD01?download",
                "https://pixeldrain.com/api/file/PD02?download"
            ),
            FourKHdHubProvider.extractScriptPixeldrainUrls(scriptHtml)
        )

        val normalized = FourKHdHubProvider.normalizePlaybackUrl("https://cdn.example.com/Movie [2025] 1080p.mkv")
        assertNotNull(normalized)
        assertTrue(normalized!!.contains("%20"))
        assertNull(FourKHdHubProvider.validatePlaybackUrl("http://cdn.example.com/video.mkv"))
        assertNull(FourKHdHubProvider.validatePlaybackUrl("https://127.0.0.1/video.mkv"))
        assertNull(FourKHdHubProvider.validatePlaybackUrl("https://cdn.example.com/season.zip"))
        assertNotNull(FourKHdHubProvider.validatePlaybackUrl("https://cdn.example.com/video.mkv"))

        assertEquals(0, FourKHdHubProvider.scoreCandidate("https://lh3.googleusercontent.com/v", "FSL Server"))
        assertEquals(1, FourKHdHubProvider.scoreCandidate("https://storage.googleapis.com/v", "Mirror"))
        assertEquals(2, FourKHdHubProvider.scoreCandidate("https://pixeldrain.dev/api/file/abc?download", "PixelDrain"))
        assertEquals(3, FourKHdHubProvider.scoreCandidate("https://gpdl.example.com/v", "GPDL"))
        assertEquals(4, FourKHdHubProvider.scoreCandidate("https://other.example.com/v", "Direct"))

        assertTrue(FourKHdHubProvider.hostMatchesBrand("hubcloud.foo", "hubcloud"))
        assertFalse(FourKHdHubProvider.hostMatchesBrand("hubcloud.evil.com", "hubcloud"))
        assertEquals("Dune: Part Two", FourKHdHubProvider.stripTrailingYear("Dune: Part Two (2024)"))
        assertEquals("ZIP archive", FourKHdHubProvider.sniffNonMediaPayload(byteArrayOf(0x50, 0x4B, 0x03, 0x04), 4))
        assertEquals("HTML", FourKHdHubProvider.sniffNonMediaPayload("<!DOCTYPE html>".toByteArray(), 15))
    }

    @Test
    fun castleDerives16ByteAesKey() {
        val raw = "1234567890".toByteArray(Charsets.UTF_8)
        val b64 = Base64.getEncoder().encodeToString(raw)
        val key = CastleProvider.deriveAesKey(b64, "T!BgJB".toByteArray(Charsets.US_ASCII))
        assertEquals(16, key.size)
        assertEquals("1234567890T!BgJB", String(key, Charsets.US_ASCII))
    }

    @Test
    fun pikaShowDecodesLayerAAndParsesCookies() {
        val sampleUrl = "https://cdn.example.com/playlist.m3u8"
        val enc = buildString {
            sampleUrl.forEachIndexed { idx, ch ->
                val mask = if (idx % 2 == 0) 12425 else 12327
                append((ch.code xor mask).toChar())
            }
        }
        assertEquals(sampleUrl, PikaShowProvider.decodeLayerA(enc).first().second)

        val headers = PikaShowProvider.parseCookieHeaders(
            "Referer=https://embed.example.com/;User-Agent=CustomUA/1.0;session=abc",
            "DefaultUA"
        ).toMap()
        assertEquals("https://embed.example.com/", headers["Referer"])
        assertEquals("CustomUA/1.0", headers["User-Agent"])
        assertEquals("session=abc", headers["Cookie"])
    }

    @Test
    fun cloudStreamPrefersJsDelivrAndRegistersApisInApiHolder() {
        val raw = "https://raw.githubusercontent.com/user/repo/refs/heads/builds/plugins.json"
        val urls = CloudStreamManager.candidateUrls(raw)
        assertEquals(
            listOf(
                "https://cdn.jsdelivr.net/gh/user/repo@builds/plugins.json",
                raw
            ),
            urls
        )

        val dummyApi = object : MainAPI() {
            override var name = "UnitTestCS3"
            override var mainUrl = "https://example.test"
        }
        val plugin = object : Plugin() {}
        APIHolder.allProviders.removeAll { it.name == "UnitTestCS3" }
        plugin.registerMainAPI(dummyApi)
        assertTrue(plugin.registeredApis.any { it.name == "UnitTestCS3" })
        assertTrue(APIHolder.allProviders.any { it.name == "UnitTestCS3" })
        APIHolder.allProviders.removeAll { it.name == "UnitTestCS3" }
    }
}
