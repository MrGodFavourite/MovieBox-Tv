package com.moviebox.tv.backend

import com.moviebox.tv.backend.cloudstream.CloudStreamManager
import com.moviebox.tv.backend.providers.MovieBoxCrypto
import com.moviebox.tv.backend.providers.MovieBoxProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
