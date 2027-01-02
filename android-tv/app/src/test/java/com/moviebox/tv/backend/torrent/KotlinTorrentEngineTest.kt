package com.moviebox.tv.backend.torrent

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest

class KotlinTorrentEngineTest {

    @Test
    fun bencodeRoundTripsAndTracksRawDictBounds() {
        val original = Bencode.dictOf(
            "name" to "sample.mkv",
            "piece length" to 16384,
            "length" to 32768L,
            "tags" to listOf("1080p", "hevc")
        )
        val encoded = Bencode.encode(original)
        val (decoded, endPos) = Bencode.decode(encoded)
        assertEquals(encoded.size, endPos)
        val dict = decoded as BValue.BDict
        assertEquals("sample.mkv", dict.getString("name"))
        assertEquals(16384L, dict.getInt("piece length"))
        assertEquals(32768L, dict.getInt("length"))
        assertEquals(0, dict.rawStart)
        assertEquals(encoded.size, dict.rawEnd)
        assertArrayEquals(encoded, encoded.copyOfRange(dict.rawStart, dict.rawEnd))
    }

    @Test
    fun parsesInfoDictAndVerifiesPieceSha1() {
        val piece0 = ByteArray(16) { (it + 1).toByte() }
        val piece1 = ByteArray(10) { (it + 20).toByte() }
        val sha0 = MessageDigest.getInstance("SHA-1").digest(piece0)
        val sha1 = MessageDigest.getInstance("SHA-1").digest(piece1)
        val pieces = sha0 + sha1

        val infoBytes = Bencode.encode(
            Bencode.dictOf(
                "name" to "Movie.2025.1080p.mkv",
                "piece length" to 16,
                "length" to 26L,
                "pieces" to pieces
            )
        )
        val infoHash = MessageDigest.getInstance("SHA-1").digest(infoBytes)
        val meta = TorrentMetadata.parseInfoDict(infoBytes, infoHash)

        assertEquals("Movie.2025.1080p.mkv", meta.name)
        assertEquals(2, meta.pieceCount)
        assertEquals(16, meta.pieceSize(0))
        assertEquals(10, meta.pieceSize(1))
        assertTrue(meta.verifyPiece(0, piece0))
        assertTrue(meta.verifyPiece(1, piece1))
        assertFalse(meta.verifyPiece(1, ByteArray(10)))
    }

    @Test
    fun parsesMagnetHexAndBase32AndGatewayUrls() {
        val mHex = MagnetLink.parse("magnet:?xt=urn:btih:0123456789ABCDEF0123456789ABCDEF01234567&dn=Test+Movie")
        assertNotNull(mHex)
        assertEquals("0123456789abcdef0123456789abcdef01234567", mHex!!.infoHashHex)
        assertEquals("Test Movie", mHex.displayName)
        assertTrue(mHex.trackers.isNotEmpty())

        val mB32 = MagnetLink.parse("magnet:?xt=urn:btih:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        assertNotNull(mB32)
        assertEquals("0000000000000000000000000000000000000000", mB32!!.infoHashHex)

        val gwUrl = TorrentHelpers.buildGatewayUrl(
            port = 11490,
            magnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567",
            fileIdx0Based = 2,
            episodeHint = 1 to 4
        )
        val target = gwUrl.substringAfter("http://127.0.0.1:11490")
        val parsed = TorrentHelpers.parseGatewayRequest(target)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.fileIndex0Based)
        assertEquals(1 to 4, parsed.episodeHint)
    }

    @Test
    fun selectsVideoFileWithEpisodeHintAndRejectsSamples() {
        val files = listOf(
            TorrentFile(0, "Sample.S01E02.mkv", "Show/Sample.S01E02.mkv", 25_000_000L, 0L),
            TorrentFile(1, "Show.S01E01.1080p.mkv", "Show/Show.S01E01.1080p.mkv", 900_000_000L, 25_000_000L),
            TorrentFile(2, "Show.S01E02.1080p.mkv", "Show/Show.S01E02.1080p.mkv", 850_000_000L, 925_000_000L),
            TorrentFile(3, "Show.S01E02.srt", "Show/Show.S01E02.srt", 45_000L, 1_775_000_000L)
        )
        assertEquals(2, TorrentHelpers.guessFileIdWithHint(files, 1 to 2))
        assertEquals(1, TorrentHelpers.guessFileId(files))
    }

    @Test
    fun parsesHttpRangesAndLoopbackHostGuard() {
        assertEquals(0L to 99L, TorrentHelpers.parseRange("bytes=0-99", 1000L))
        assertEquals(500L to 999L, TorrentHelpers.parseRange("bytes=500-", 1000L))
        assertEquals(900L to 999L, TorrentHelpers.parseRange("bytes=-100", 1000L))
        assertEquals(0L to 999L, TorrentHelpers.parseRange("bytes=0-5000", 1000L))
        assertNull(TorrentHelpers.parseRange("bytes=1000-1100", 1000L))
        assertNull(TorrentHelpers.parseRange("bytes=500-200", 1000L))

        assertTrue(TorrentHelpers.isValidLoopbackHost("127.0.0.1:11490"))
        assertTrue(TorrentHelpers.isValidLoopbackHost("localhost:11490"))
        assertTrue(TorrentHelpers.isValidLoopbackHost("[::1]:11490"))
        assertFalse(TorrentHelpers.isValidLoopbackHost("evil.example.com:11490"))
    }

    @Test
    fun loopbackServerRespondsToEchoAndRejectsInvalidStreamRequest() {
        val tmp = Files.createTempDirectory("kotlin_torrent_engine_test").toFile()
        try {
            val port = KotlinTorrentEngine.ensureStarted(tmp)
            assertTrue(port in KotlinTorrentEngine.PORT_START..KotlinTorrentEngine.PORT_END)

            val echoConn = URL("http://127.0.0.1:$port/echo").openConnection() as HttpURLConnection
            echoConn.connectTimeout = 2000
            echoConn.readTimeout = 2000
            assertEquals(200, echoConn.responseCode)
            val body = BufferedReader(InputStreamReader(echoConn.inputStream)).use { it.readText() }
            assertEquals("MovieBox-KotlinTorrentEngine", body)
            echoConn.disconnect()

            val badConn = URL("http://127.0.0.1:$port/stream?link=not_a_magnet").openConnection() as HttpURLConnection
            badConn.connectTimeout = 2000
            badConn.readTimeout = 2000
            assertEquals(400, badConn.responseCode)
            badConn.disconnect()
        } finally {
            KotlinTorrentEngine.shutdown()
            tmp.deleteRecursively()
        }
    }
}
