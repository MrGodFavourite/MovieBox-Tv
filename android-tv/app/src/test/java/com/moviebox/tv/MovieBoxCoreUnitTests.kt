package com.moviebox.tv

import com.moviebox.tv.core.model.MetadataParser
import com.moviebox.tv.core.model.ProviderKind
import com.moviebox.tv.core.model.StreamSource
import com.moviebox.tv.core.util.UpdateManager
import com.moviebox.tv.livetv.LiveTvChannel
import com.moviebox.tv.livetv.LiveTvRepository
import com.moviebox.tv.providers.ProviderRegistry
import com.moviebox.tv.providers.addons.AddonAdapter
import com.moviebox.tv.providers.fourkhdhub.HubCloudExtractor
import com.moviebox.tv.providers.moviebox.MovieBoxAdapter
import com.moviebox.tv.providers.moviebox.MovieBoxCrypto
import com.moviebox.tv.providers.moviebox.MovieBoxProvider
import com.moviebox.tv.providers.mxplayer.MxPlayerProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class MovieBoxCoreUnitTests {

    @Test
    fun movieBoxCrypto_generatesValidTokenAndSignature() {
        val ts = 1700000000123L
        val token = MovieBoxCrypto.generateXClientToken(ts)
        assertTrue(token.startsWith("1700000000123,"))
        assertEquals(32, token.substringAfter(',').length)

        val buildTag = MovieBoxCrypto.generateXClientBuild(ts, 42)
        assertTrue(buildTag.contains("."))
        assertTrue(buildTag.endsWith("-"))

        val sig = MovieBoxCrypto.generateXTrSignature(
            method = "GET",
            accept = "application/json",
            contentType = "application/json",
            url = "https://api6.aoneroom.com/wefeed-mobile-bff/subject-api/play-info/v2?ep=1&se=1&subjectId=123",
            body = null,
            timestampMs = ts
        )
        assertTrue(sig.startsWith("$ts|2|"))
        assertTrue(sig.substringAfter("|2|").isNotEmpty())
    }

    @Test
    fun movieBoxAdapter_filtersTrapsPreviewsAndDerivesDash() {
        val encodedPrefix = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("https://cdn.example.com/vod/12345".toByteArray(Charsets.UTF_8))
        val derived = MovieBoxAdapter.deriveDashUrlFromCookie("Edge-Cache-Cookie=URLPrefix=$encodedPrefix:Expires=1890000000")
        assertEquals("https://cdn.example.com/vod/12345/index.mpd", derived)

        val trapObj = JSONObject().put("duration", 15).put("size", 2_000_000)
        assertTrue(MovieBoxAdapter.isTrapOrPreviewUrl("https://cdn.example.com/video.mp4", trapObj))
        assertTrue(MovieBoxAdapter.isTrapOrPreviewUrl("https://cdn.example.com/preview/clip.mp4", JSONObject()))
        assertTrue(MovieBoxAdapter.isTrapOrPreviewUrl("https://cdn.example.com/low/360p/v.mp4", JSONObject()))
        assertFalse(
            MovieBoxAdapter.isTrapOrPreviewUrl(
                "https://cdn.example.com/full.mp4",
                JSONObject().put("duration", 5400).put("size", 1_500_000_000)
            )
        )

        val payload = JSONObject().put(
            "data",
            JSONObject().put(
                "streams",
                JSONArray()
                    .put(JSONObject().put("url", "https://cdn.example.com/h265.mp4").put("resolutions", 1080).put("codecName", "HEVC").put("size", 900_000_000))
                    .put(JSONObject().put("url", "https://cdn.example.com/h264.mp4").put("resolutions", 1080).put("codecName", "H.264").put("size", 800_000_000))
                    .put(JSONObject().put("url", "https://cdn.example.com/preview/trap.mp4").put("resolutions", 2160))
            )
        )
        val parsed = MovieBoxAdapter.parseStreams(payload)
        assertEquals(2, parsed.size)
        // H.264 must be preferred over H.265 at equal 1080p resolution
        assertEquals("H.264", parsed[0].codec)
        assertEquals("H.265", parsed[1].codec)
    }

    @Test
    fun metadataParser_fixesBareTcBugAndParsesSeasonEpisode() {
        val switchMeta = MetadataParser.parse("The.Switch.2010.1080p.BluRay.x264.mkv")
        assertEquals("1080p", switchMeta.quality)
        assertEquals("H.264", switchMeta.codec)

        val catchMeta = MetadataParser.parse("Catch.Me.If.You.Can.2002.mkv")
        assertEquals("", catchMeta.quality) // Must NOT match "tc" in "Catch" as HDTC!

        val hdtcMeta = MetadataParser.parse("Movie.2026.HDTC.Hindi.mkv")
        assertEquals("HDTC", hdtcMeta.quality)
        assertEquals("Hindi", hdtcMeta.language)

        assertEquals(2 to 14, MetadataParser.extractSeasonEpisode("Show.Name.S02E14.1080p.WEB-DL.mkv"))
    }

    @Test
    fun addonAdapter_sortsQualityThenHttpsThenGoodTorrentsThenBadTorrents() {
        val list = listOf(
            StreamSource(id = "1", url = "magnet:?xt=urn:btih:aaa", quality = "1080p", qualityScore = 1080, isTorrent = true, seeders = 0),
            StreamSource(id = "2", url = "magnet:?xt=urn:btih:bbb", quality = "1080p", qualityScore = 1080, isTorrent = true, seeders = 50),
            StreamSource(id = "3", url = "https://cdn.example.com/1080.mp4", quality = "1080p", qualityScore = 1080, isTorrent = false),
            StreamSource(id = "4", url = "https://cdn.example.com/4k.mp4", quality = "4K", qualityScore = 2160, isTorrent = false)
        )
        val sorted = AddonAdapter.sortStreams(list)
        assertEquals(listOf("4", "3", "2", "1"), sorted.map { it.id })
    }

    @Test
    fun hubCloudExtractor_rejectsArchivesAndHtmlAndUnpacksPayload() {
        assertFalse(HubCloudExtractor.isPlayableMediaMagic(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00)))
        assertFalse(HubCloudExtractor.isPlayableMediaMagic("<!DOCTYPE html><html>".toByteArray()))
        assertFalse(HubCloudExtractor.isPlayableMediaMagic("{\"error\":true}".toByteArray()))
        assertTrue(HubCloudExtractor.isPlayableMediaMagic(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01)))

        val targetUrl = "https://pixeldrain.com/u/abc123"
        val b64Target = Base64.getEncoder().encodeToString(targetUrl.toByteArray())
        val json = "{\"o\":\"$b64Target\"}"
        val s4 = Base64.getEncoder().encodeToString(json.toByteArray())
        val s3 = HubCloudExtractor.rot13(s4)
        val s2 = Base64.getEncoder().encodeToString(s3.toByteArray())
        val s1 = Base64.getEncoder().encodeToString(s2.toByteArray())
        assertEquals(targetUrl, HubCloudExtractor.unpackHubCloudPayload(s1))
        assertEquals("https://pixeldrain.com/api/file/abc123?download", HubCloudExtractor.unwrapPixelDrain(targetUrl))
    }

    @Test
    fun liveTvAndUpdaterFixes_verified() {
        assertEquals("4K", LiveTvChannel("1", "Star Sports 1 4K", streamUrl = "http://x").qualityTag())
        assertEquals("FHD", LiveTvChannel("2", "Sony Six FHD", streamUrl = "http://x").qualityTag())
        assertEquals("HD", LiveTvChannel("3", "Colors HD", streamUrl = "http://x").qualityTag())
        assertEquals(90L * 60L * 1000L, LiveTvRepository.cacheExpiryMsForCountry("IN_GEO"))
        assertEquals(6L * 60L * 60L * 1000L, LiveTvRepository.cacheExpiryMsForCountry("US"))

        val ciTag = UpdateManager.parseReleaseTag("v42", "MovieBox TV 0.2.0 (build 42)")
        assertNotNull(ciTag)
        assertEquals(42, ciTag!!.runNumber)
        assertTrue(UpdateManager.isRemoteNewer(ciTag, "0.2.0", 41))
        assertFalse(UpdateManager.isRemoteNewer(ciTag, "0.2.0", 42))

        val semverTag = UpdateManager.parseReleaseTag("v0.3.0")
        assertNotNull(semverTag)
        assertTrue(UpdateManager.isRemoteNewer(semverTag!!, "0.2.0", 0))

        // ProviderRegistry deduplicates providers (fixes legacy duplicate Addons bug)
        val reg = ProviderRegistry(listOf(MovieBoxProvider(), MovieBoxProvider(), MxPlayerProvider()))
        assertEquals(2, reg.all().size)
        assertNotNull(reg.get(ProviderKind.MOVIEBOX))
    }
}
