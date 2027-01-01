package com.moviebox.tv.backend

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
        assertFalse(prov.isTrapOrPreview("https://cdn.example.com/movie.mp4", 5400, 1_500_000_000L))
    }
}
