package com.moviebox.tv.backend.torrent

import com.moviebox.tv.backend.stremio.StremioParser
import com.moviebox.tv.backend.stremio.StremioUrl
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale

enum class TorrentPhase {
    IDLE,
    STARTING_ENGINE,
    FINDING_PEERS,
    BUFFERING,
    PLAYING,
    ERROR
}

data class TorrentStatus(
    val phase: TorrentPhase = TorrentPhase.IDLE,
    val peers: Int = 0,
    val downloadBps: Long = 0L,
    val bufferedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val fileName: String = "",
    val error: String? = null
)

data class TorrentFile(
    val id: Int,
    val name: String,
    val path: String,
    val length: Long,
    val offset: Long
)

data class MagnetLink(
    val infoHash: ByteArray,
    val infoHashHex: String,
    val displayName: String?,
    val trackers: List<String>
) {
    override fun equals(other: Any?): Boolean =
        other is MagnetLink && infoHashHex == other.infoHashHex

    override fun hashCode(): Int = infoHashHex.hashCode()

    companion object {
        fun parse(raw: String): MagnetLink? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("magnet:?", ignoreCase = true)) return null
            val query = trimmed.substring("magnet:?".length)
            var hexHash: String? = null
            var displayName: String? = null
            val trackers = LinkedHashSet<String>()

            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val k = if (eq >= 0) pair.substring(0, eq).lowercase(Locale.US) else pair.lowercase(Locale.US)
                val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
                val decoded = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal).trim()
                when (k) {
                    "xt" -> {
                        if (decoded.startsWith("urn:btih:", ignoreCase = true)) {
                            val hashPart = decoded.substring("urn:btih:".length).trim()
                            StremioParser.btihToHex(hashPart)?.let { hexHash = it }
                        }
                    }
                    "dn" -> if (decoded.isNotEmpty() && displayName == null) displayName = decoded
                    "tr" -> if (decoded.isNotEmpty()) trackers.add(decoded)
                }
            }

            val hex = hexHash ?: return null
            val bytes = TorrentHelpers.hexToBytes(hex) ?: return null
            for (tr in StremioParser.DEFAULT_TRACKERS) {
                trackers.add(tr)
            }
            return MagnetLink(
                infoHash = bytes,
                infoHashHex = hex,
                displayName = displayName,
                trackers = trackers.toList()
            )
        }
    }
}

class TorrentMetadata(
    val infoHash: ByteArray,
    val infoHashHex: String,
    val name: String,
    val pieceLength: Int,
    val pieceHashes: ByteArray,
    val totalLength: Long,
    val files: List<TorrentFile>
) {
    val pieceCount: Int = pieceHashes.size / 20

    fun pieceSize(index: Int): Int {
        if (index < 0 || index >= pieceCount) return 0
        if (index < pieceCount - 1) return pieceLength
        val rem = totalLength - index.toLong() * pieceLength.toLong()
        return rem.toInt().coerceIn(0, pieceLength)
    }

    fun verifyPiece(index: Int, data: ByteArray, length: Int = data.size): Boolean {
        if (index < 0 || index >= pieceCount) return false
        val expectedLen = pieceSize(index)
        if (length != expectedLen) return false
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(data, 0, length)
        val actual = digest.digest()
        val off = index * 20
        for (i in 0 until 20) {
            if (actual[i] != pieceHashes[off + i]) return false
        }
        return true
    }

    companion object {
        fun parseInfoDict(infoBytes: ByteArray, expectedInfoHash: ByteArray): TorrentMetadata {
            val digest = MessageDigest.getInstance("SHA-1").digest(infoBytes)
            if (!digest.contentEquals(expectedInfoHash)) {
                throw IllegalArgumentException("Metadata info_hash SHA-1 mismatch")
            }
            val (decoded, _) = Bencode.decode(infoBytes)
            val info = decoded as? BValue.BDict
                ?: throw IllegalArgumentException("Torrent info is not a bencoded dictionary")

            val name = info.getString("name.utf-8")
                ?: info.getString("name")
                ?: TorrentHelpers.bytesToHex(expectedInfoHash)
            val pieceLength = (info.getInt("piece length")
                ?: throw IllegalArgumentException("Missing piece length")).toInt()
            if (pieceLength <= 0 || pieceLength > 64 * 1024 * 1024) {
                throw IllegalArgumentException("Invalid piece length: $pieceLength")
            }
            val pieces = info.getBytes("pieces")
                ?: throw IllegalArgumentException("Missing pieces hashes")
            if (pieces.isEmpty() || pieces.size % 20 != 0) {
                throw IllegalArgumentException("Invalid pieces length: ${pieces.size}")
            }

            val files = mutableListOf<TorrentFile>()
            val singleLength = info.getInt("length")
            val totalLength: Long
            if (singleLength != null && singleLength >= 0L) {
                files.add(
                    TorrentFile(
                        id = 0,
                        name = name,
                        path = name,
                        length = singleLength,
                        offset = 0L
                    )
                )
                totalLength = singleLength
            } else {
                val fileList = info.getList("files")
                    ?: throw IllegalArgumentException("Torrent info has neither length nor files")
                var offset = 0L
                for ((idx, item) in fileList.withIndex()) {
                    val fDict = item as? BValue.BDict ?: continue
                    val len = fDict.getInt("length") ?: continue
                    val pathParts = (fDict.getList("path.utf-8") ?: fDict.getList("path"))
                        ?.mapNotNull { (it as? BValue.BBytes)?.asUtf8() }
                        .orEmpty()
                    val relPath = if (pathParts.isEmpty()) "file_$idx" else pathParts.joinToString("/")
                    val leafName = pathParts.lastOrNull() ?: relPath
                    files.add(
                        TorrentFile(
                            id = idx,
                            name = leafName,
                            path = "$name/$relPath",
                            length = len.coerceAtLeast(0L),
                            offset = offset
                        )
                    )
                    offset += len.coerceAtLeast(0L)
                }
                totalLength = offset
            }

            val expectedPieces = if (totalLength == 0L) 0 else ((totalLength + pieceLength - 1) / pieceLength).toInt()
            if (expectedPieces != pieces.size / 20) {
                throw IllegalArgumentException("Piece count mismatch: expected $expectedPieces, got ${pieces.size / 20}")
            }

            return TorrentMetadata(
                infoHash = expectedInfoHash.copyOf(),
                infoHashHex = TorrentHelpers.bytesToHex(expectedInfoHash),
                name = name,
                pieceLength = pieceLength,
                pieceHashes = pieces,
                totalLength = totalLength,
                files = files
            )
        }
    }
}

data class ParsedGatewayRequest(
    val magnet: String,
    val fileIndex0Based: Int?,
    val episodeHint: Pair<Int, Int>?
)

/**
 * Pure helper functions ported directly from Moviebox-Desktop's `torrent_engine.rs`
 * so file selection, HTTP Range parsing, MIME detection, and DNS-rebinding guards match desktop behavior.
 */
object TorrentHelpers {
    val VIDEO_EXTENSIONS = listOf(
        ".mkv", ".mp4", ".avi", ".mov", ".m4v", ".webm",
        ".ts", ".m2ts", ".mpg", ".mpeg", ".wmv", ".flv", ".ogv", ".3gp"
    )

    private val EP_ONLY_RE = Regex("""(?i)(?:^|[^a-z0-9])(?:e|ep|episode)[\s._-]*0*(\d{1,3})(?:$|[^a-z0-9])""")

    fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val n = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[n ushr 4])
            sb.append("0123456789abcdef"[n and 0x0F])
        }
        return sb.toString()
    }

    fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.length % 2 != 0) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun isVideoFile(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return VIDEO_EXTENSIONS.any { lower.endsWith(it) }
    }

    fun isSampleFile(name: String): Boolean =
        name.lowercase(Locale.US).contains("sample")

    /**
     * Picks the best video file from a torrent (largest non-sample video, falling back to largest file).
     */
    fun guessFileId(files: List<TorrentFile>): Int? {
        val videos = files.filter { isVideoFile(it.name) && !isSampleFile(it.name) }
        videos.maxByOrNull { it.length }?.let { return it.id }
        val anyVideo = files.filter { isVideoFile(it.name) }
        anyVideo.maxByOrNull { it.length }?.let { return it.id }
        return files.maxByOrNull { it.length }?.id
    }

    /**
     * Selects the best file from a torrent, preferring a video matching [episodeHint] `(season, episode)`
     * for season packs, matching Moviebox-Desktop's `guess_file_id_with_hint`.
     */
    fun guessFileIdWithHint(files: List<TorrentFile>, episodeHint: Pair<Int, Int>?): Int? {
        if (episodeHint != null && episodeHint.first > 0 && episodeHint.second > 0) {
            val (wantS, wantE) = episodeHint
            val videoFiles = files.filter { isVideoFile(it.name) && !isSampleFile(it.name) }

            // 1. Exact season + episode match on path or filename (S01E03 / 1x03 / Season 1 Episode 3).
            val exactMatches = videoFiles.filter { f ->
                val detected = StremioParser.parseSeasonEpisode(f.name)
                    ?: StremioParser.parseSeasonEpisode(f.path)
                detected != null && detected.first == wantS && detected.second == wantE
            }
            if (exactMatches.isNotEmpty()) {
                return exactMatches.maxByOrNull { it.length }?.id
            }

            // 2. Episode-only match inside single-season packs (e.g. "Episode 03.mkv" or "E03.mkv").
            val epOnlyMatches = videoFiles.filter { f ->
                val m = EP_ONLY_RE.find(f.name) ?: return@filter false
                m.groupValues[1].toIntOrNull() == wantE
            }
            if (epOnlyMatches.isNotEmpty()) {
                return epOnlyMatches.maxByOrNull { it.length }?.id
            }
        }
        return guessFileId(files)
    }

    /**
     * Parses an HTTP `Range: bytes=...` header into an inclusive `(start, end)` pair.
     * Returns null when the header is missing, malformed, or unsatisfiable.
     */
    fun parseRange(header: String?, totalLen: Long): Pair<Long, Long>? {
        if (header.isNullOrBlank() || totalLen <= 0L) return null
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
        val spec = trimmed.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()

        return if (startStr.isEmpty()) {
            // Suffix range: bytes=-500
            val suffix = endStr.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            val start = (totalLen - suffix).coerceAtLeast(0L)
            start to (totalLen - 1L)
        } else {
            val start = startStr.toLongOrNull() ?: return null
            if (start < 0L || start >= totalLen) return null
            val end = if (endStr.isEmpty()) {
                totalLen - 1L
            } else {
                val parsedEnd = endStr.toLongOrNull() ?: return null
                parsedEnd.coerceAtMost(totalLen - 1L)
            }
            if (end < start) return null
            start to end
        }
    }

    fun contentTypeForPath(path: String): String {
        val lower = path.lowercase(Locale.US)
        return when {
            lower.endsWith(".mp4") || lower.endsWith(".m4v") -> "video/mp4"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".avi") -> "video/x-msvideo"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".ts") || lower.endsWith(".m2ts") -> "video/mp2t"
            lower.endsWith(".mpg") || lower.endsWith(".mpeg") -> "video/mpeg"
            lower.endsWith(".wmv") -> "video/x-ms-wmv"
            lower.endsWith(".flv") -> "video/x-flv"
            lower.endsWith(".ogv") -> "video/ogg"
            lower.endsWith(".3gp") -> "video/3gpp"
            else -> "application/octet-stream"
        }
    }

    /**
     * Guards the loopback HTTP server against DNS rebinding attacks (ported from `torrent_engine.rs`).
     */
    fun isValidLoopbackHost(hostHeader: String?): Boolean {
        if (hostHeader.isNullOrBlank()) return true
        val h = hostHeader.trim().lowercase(Locale.US)
        val bare = if (h.startsWith("[")) {
            h.substringAfter('[').substringBefore(']')
        } else {
            h.substringBefore(':')
        }
        return bare == "127.0.0.1" || bare == "localhost" || bare == "::1"
    }

    /**
     * Appends `&s=<season>&e=<episode>` to a local torrent gateway stream URL for season-pack selection.
     */
    fun withEpisodeHint(streamUrl: String, season: Int, episode: Int): String {
        if (season <= 0 || episode <= 0) return streamUrl
        val sep = if (streamUrl.contains('?')) '&' else '?'
        return "$streamUrl${sep}s=$season&e=$episode"
    }

    /**
     * Builds a local gateway URL matching Desktop's `/stream?link=<magnet>&index=<1-based>&play`.
     */
    fun buildGatewayUrl(
        port: Int,
        magnet: String,
        fileIdx0Based: Int?,
        episodeHint: Pair<Int, Int>? = null
    ): String {
        val sb = StringBuilder("http://127.0.0.1:$port/stream?link=")
        sb.append(StremioUrl.encodeQueryValue(magnet))
        if (fileIdx0Based != null && fileIdx0Based >= 0) {
            sb.append("&index=").append(fileIdx0Based + 1)
        }
        if (episodeHint != null && episodeHint.first > 0 && episodeHint.second > 0) {
            sb.append("&s=").append(episodeHint.first).append("&e=").append(episodeHint.second)
        }
        sb.append("&play")
        return sb.toString()
    }

    /**
     * Parses `/stream?link=<magnet>&index=<1-based>&s=<season>&e=<episode>&play`.
     */
    fun parseGatewayRequest(requestTarget: String): ParsedGatewayRequest? {
        val qIdx = requestTarget.indexOf('?')
        if (qIdx < 0) return null
        val path = requestTarget.substring(0, qIdx)
        if (path != "/stream") return null
        val query = requestTarget.substring(qIdx + 1)

        var link: String? = null
        var index1Based: Int? = null
        var season: Int? = null
        var episode: Int? = null

        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq).lowercase(Locale.US) else pair.lowercase(Locale.US)
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val decoded = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal).trim()
            when (k) {
                "link" -> if (decoded.isNotEmpty()) link = decoded
                "index" -> index1Based = decoded.toIntOrNull()
                "s" -> season = decoded.toIntOrNull()
                "e" -> episode = decoded.toIntOrNull()
            }
        }

        val magnet = link ?: return null
        val fileIdx0 = index1Based?.takeIf { it >= 1 }?.let { it - 1 }
        val epHint = if (season != null && episode != null && season > 0 && episode > 0) {
            season to episode
        } else null
        return ParsedGatewayRequest(magnet = magnet, fileIndex0Based = fileIdx0, episodeHint = epHint)
    }
}
