package com.moviebox.tv.backend.torrent

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.BitSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin built-in BitTorrent streaming engine modeled on Moviebox-Desktop's `torrent_engine.rs`.
 *
 * Serves magnet links over a local loopback HTTP Range server (`127.0.0.1:11490..11510`)
 * at `/stream?link=<magnet>&index=<1-based>&s=<season>&e=<episode>&play`, enabling direct
 * torrent playback in Built-in Player (Media3), mpv, mpvNova, VLC, and MX Player without
 * needing an external TorrServe app.
 */
object KotlinTorrentEngine {
    const val PORT_START = 11490
    const val PORT_END = 11510

    private const val BLOCK_SIZE = 16_384
    private const val MAX_PEERS = 28
    private const val MAX_IN_PROGRESS_PIECES = 10
    private const val READ_AHEAD_PIECES = 12
    private const val ANDROID_PREWARM_HEAD_BYTES = 1024L * 1024L // 1 MiB (matches Desktop Android prewarm)
    private const val ANDROID_PREWARM_TAIL_BYTES = 256L * 1024L  // 256 KiB (MP4 moov / MKV Cues)
    private const val PLAYING_BYTES_THRESHOLD = 2L * 1024L * 1024L
    private const val MIN_FREE_BYTES = 25L * 1024L * 1024L
    private const val METADATA_TIMEOUT_MS = 30_000L
    private const val PIECE_WAIT_TIMEOUT_MS = 25_000L

    private val engineLock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = -1

    @Volatile
    private var cacheRoot: File? = null

    @Volatile
    private var activeSession: ActiveTorrentSession? = null

    @Volatile
    private var currentStatus: TorrentStatus = TorrentStatus()

    private val threadId = AtomicInteger(1)
    private var httpExecutor: ExecutorService? = null
    private var peerExecutor: ExecutorService? = null
    private var trackerExecutor: ExecutorService? = null

    private fun ensureExecutors() {
        if (httpExecutor == null || httpExecutor!!.isShutdown) {
            httpExecutor = Executors.newCachedThreadPool { r ->
                Thread(r, "bt-http-${threadId.getAndIncrement()}").apply { isDaemon = true }
            }
        }
        if (peerExecutor == null || peerExecutor!!.isShutdown) {
            peerExecutor = Executors.newFixedThreadPool(MAX_PEERS) { r ->
                Thread(r, "bt-peer-${threadId.getAndIncrement()}").apply { isDaemon = true }
            }
        }
        if (trackerExecutor == null || trackerExecutor!!.isShutdown) {
            trackerExecutor = Executors.newFixedThreadPool(8) { r ->
                Thread(r, "bt-trk-${threadId.getAndIncrement()}").apply { isDaemon = true }
            }
        }
    }

    /** Returns the bound loopback port, or -1 if not started. */
    fun port(): Int = boundPort

    /** Returns the latest live engine status. */
    fun status(): TorrentStatus = currentStatus

    /** Checks available storage on [dir] (minimum 25 MiB required, matching Desktop). */
    fun checkFreeSpace(dir: File): String? {
        dir.mkdirs()
        val usable = runCatching { dir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        if (usable in 1 until MIN_FREE_BYTES) {
            val mb = usable / (1024L * 1024L)
            return "Low storage for torrent streaming (${mb} MB free; at least 25 MB required)."
        }
        return null
    }

    /**
     * Starts the loopback HTTP server on `127.0.0.1:11490..11510` if not already running.
     * Returns the bound port.
     */
    fun ensureStarted(cacheDir: File): Int {
        synchronized(engineLock) {
            val torrentsDir = File(cacheDir, "torrents").apply { mkdirs() }
            cacheRoot = torrentsDir
            if (boundPort > 0 && serverSocket?.isClosed == false) {
                return boundPort
            }
            ensureExecutors()
            currentStatus = TorrentStatus(phase = TorrentPhase.STARTING_ENGINE)

            val loopback = InetAddress.getByName("127.0.0.1")
            var sock: ServerSocket? = null
            var portFound = -1
            for (p in PORT_START..PORT_END) {
                try {
                    sock = ServerSocket(p, 32, loopback)
                    portFound = p
                    break
                } catch (_: IOException) {
                    // Try next port in range
                }
            }
            if (sock == null || portFound < 0) {
                currentStatus = TorrentStatus(
                    phase = TorrentPhase.ERROR,
                    error = "No free local port in $PORT_START..$PORT_END for torrent engine."
                )
                throw IOException("Could not bind local torrent server port ($PORT_START..$PORT_END)")
            }
            serverSocket = sock
            boundPort = portFound

            val acceptServer = sock
            httpExecutor!!.submit {
                while (!acceptServer.isClosed) {
                    val client = try {
                        acceptServer.accept()
                    } catch (_: IOException) {
                        break
                    }
                    httpExecutor?.submit { handleHttpClient(client) }
                }
            }
            return portFound
        }
    }

    /**
     * Prepares a magnet link for immediate local HTTP playback:
     * 1. Verifies free space (`>= 25 MiB`) and starts the loopback HTTP server.
     * 2. Evicts any previous torrent session and begins peer/metadata discovery immediately.
     * 3. Returns `http://127.0.0.1:<port>/stream?link=<magnet>&index=<1-based>&s=<S>&e=<E>&play`.
     */
    fun preparePlaybackUrl(
        magnetUri: String,
        fileIdx0Based: Int?,
        episodeHint: Pair<Int, Int>?,
        cacheDir: File
    ): String {
        val magnet = MagnetLink.parse(magnetUri)
            ?: throw IllegalArgumentException("Invalid magnet link.")
        val torrentsDir = File(cacheDir, "torrents").apply { mkdirs() }
        checkFreeSpace(torrentsDir)?.let { throw IOException(it) }

        val port = ensureStarted(cacheDir)
        getOrCreateSession(magnet, fileIdx0Based, episodeHint)
        return TorrentHelpers.buildGatewayUrl(port, magnetUri, fileIdx0Based, episodeHint)
    }

    private fun getOrCreateSession(
        magnet: MagnetLink,
        fileIdx0Based: Int?,
        episodeHint: Pair<Int, Int>?
    ): ActiveTorrentSession {
        synchronized(engineLock) {
            val existing = activeSession
            if (existing != null && !existing.isClosed() && existing.magnet.infoHashHex == magnet.infoHashHex) {
                existing.updateTarget(fileIdx0Based, episodeHint)
                return existing
            }
            // Single-torrent eviction: stop and delete old torrent cache to protect 1 GB TV RAM/flash.
            existing?.closeAndDelete()
            val dir = cacheRoot ?: throw IOException("Torrent cache directory not initialized.")
            ensureExecutors()
            val session = ActiveTorrentSession(
                magnet = magnet,
                cacheDir = dir,
                initialFileIdx = fileIdx0Based,
                initialEpisodeHint = episodeHint,
                peerExecutor = peerExecutor!!,
                trackerExecutor = trackerExecutor!!,
                onStatusUpdate = { st -> currentStatus = st }
            )
            activeSession = session
            session.start()
            return session
        }
    }

    /** Pauses active peer connections when playback stops (keeps HTTP server ready). */
    fun pauseAllBackground() {
        synchronized(engineLock) {
            activeSession?.closeAndDelete()
            activeSession = null
            currentStatus = TorrentStatus(phase = TorrentPhase.IDLE)
        }
    }

    /** Full shutdown and temp file cleanup. */
    fun shutdown() {
        synchronized(engineLock) {
            activeSession?.closeAndDelete()
            activeSession = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            boundPort = -1
            runCatching { httpExecutor?.shutdownNow() }
            runCatching { peerExecutor?.shutdownNow() }
            runCatching { trackerExecutor?.shutdownNow() }
            httpExecutor = null
            peerExecutor = null
            trackerExecutor = null
            runCatching { cacheRoot?.deleteRecursively() }
            currentStatus = TorrentStatus(phase = TorrentPhase.IDLE)
        }
    }

    private fun handleHttpClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30_000
            sock.tcpNoDelay = true
            val input = BufferedInputStream(sock.getInputStream(), 8192)
            val output = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeError(output, 400, "Bad Request", "Malformed HTTP request")
                return
            }
            val method = parts[0].uppercase(Locale.US)
            val target = parts[1]

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim().lowercase(Locale.US)
                    val v = line.substring(colon + 1).trim()
                    headers[k] = v
                }
            }

            // DNS-rebinding protection (matches Desktop's torrent_engine.rs)
            if (!TorrentHelpers.isValidLoopbackHost(headers["host"])) {
                writeError(output, 403, "Forbidden", "Invalid Host header")
                return
            }

            if (method != "GET" && method != "HEAD") {
                writeError(output, 405, "Method Not Allowed", "Only GET and HEAD are supported")
                return
            }

            if (target == "/echo" || target.startsWith("/echo?")) {
                val body = "MovieBox-KotlinTorrentEngine".toByteArray(Charsets.UTF_8)
                val head = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/plain; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(head.toByteArray(Charsets.US_ASCII))
                if (method == "GET") output.write(body)
                output.flush()
                return
            }

            val parsed = TorrentHelpers.parseGatewayRequest(target)
            if (parsed == null) {
                writeError(output, 404, "Not Found", "Unknown endpoint")
                return
            }
            val magnet = MagnetLink.parse(parsed.magnet)
            if (magnet == null) {
                writeError(output, 400, "Bad Request", "Invalid magnet link")
                return
            }

            val session = try {
                getOrCreateSession(magnet, parsed.fileIndex0Based, parsed.episodeHint)
            } catch (e: Exception) {
                writeError(output, 503, "Service Unavailable", e.message ?: "Torrent engine unavailable")
                return
            }

            val meta = session.awaitMetadata(METADATA_TIMEOUT_MS)
            if (meta == null) {
                writeError(output, 504, "Gateway Timeout", "Timed out waiting for torrent metadata from peers")
                return
            }

            val file = session.selectFile(meta, parsed.fileIndex0Based, parsed.episodeHint)
            if (file == null || file.length <= 0L) {
                writeError(output, 404, "Not Found", "No playable video file found in torrent")
                return
            }

            val rangeHeader = headers["range"]
            val start: Long
            val end: Long
            val isPartial: Boolean
            if (rangeHeader != null) {
                val parsedRange = TorrentHelpers.parseRange(rangeHeader, file.length)
                if (parsedRange == null) {
                    val resp = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */${file.length}\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    output.write(resp.toByteArray(Charsets.US_ASCII))
                    output.flush()
                    return
                }
                start = parsedRange.first
                end = parsedRange.second
                isPartial = true
            } else {
                start = 0L
                end = file.length - 1L
                isPartial = false
            }

            val contentLen = end - start + 1L
            val contentType = TorrentHelpers.contentTypeForPath(file.name)
            val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
            val respHeaders = buildString {
                append(statusLine).append("\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: ").append(contentLen).append("\r\n")
                if (isPartial) {
                    append("Content-Range: bytes ").append(start).append('-').append(end)
                        .append('/').append(file.length).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            output.write(respHeaders.toByteArray(Charsets.US_ASCII))
            output.flush()

            if (method == "HEAD") return

            // Stream requested byte range piece-by-piece
            session.streamFileRange(file, start, end, output)
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                sb.append(b.toChar())
                if (sb.length > 8192) return null
            }
        }
        return sb.toString()
    }

    private fun writeError(output: OutputStream, code: Int, reason: String, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        val resp = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            output.write(resp.toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }
    }

    /**
     * Manages one active torrent's peers, metadata, priority piece scheduling, and sparse disk file.
     */
    private class ActiveTorrentSession(
        val magnet: MagnetLink,
        private val cacheDir: File,
        initialFileIdx: Int?,
        initialEpisodeHint: Pair<Int, Int>?,
        private val peerExecutor: ExecutorService,
        private val trackerExecutor: ExecutorService,
        private val onStatusUpdate: (TorrentStatus) -> Unit
    ) : PeerSessionHost {

        private class InProgressPiece(
            val index: Int,
            val size: Int
        ) {
            val data = ByteArray(size)
            val blockCount = (size + BLOCK_SIZE - 1) / BLOCK_SIZE
            val received = BitSet(blockCount)
            val requestedAt = LongArray(blockCount)
            var receivedBlocks = 0
        }

        override val infoHash: ByteArray = magnet.infoHash.copyOf()
        override val peerId: ByteArray = generatePeerId()

        private val closed = AtomicBoolean(false)
        private val stateLock = Object()
        private val diskLock = Any()

        @Volatile
        private var metadata: TorrentMetadata? = null

        @Volatile
        private var targetFileIdx: Int? = initialFileIdx

        @Volatile
        private var targetEpisodeHint: Pair<Int, Int>? = initialEpisodeHint

        @Volatile
        private var selectedFile: TorrentFile? = null

        @Volatile
        private var cursorPiece: Int = 0

        @Volatile
        private var tailStartPiece: Int = -1

        @Volatile
        private var tailEndPiece: Int = -1

        private var verifiedPieces = BitSet()
        private val inProgress = LinkedHashMap<Int, InProgressPiece>()
        private var storageFile: File? = null
        private var raf: RandomAccessFile? = null

        private val connectedPeers = ConcurrentHashMap.newKeySet<PeerConnection>()
        private val dialedPeers = ConcurrentHashMap.newKeySet<PeerAddress>()
        private val downloadedBytes = AtomicLong(0L)
        private val streamedBytes = AtomicLong(0L)
        private val startedAtMs = System.currentTimeMillis()

        override fun isClosed(): Boolean = closed.get()

        override fun hasMetadata(): Boolean = metadata != null

        fun updateTarget(fileIdx0Based: Int?, episodeHint: Pair<Int, Int>?) {
            targetFileIdx = fileIdx0Based
            targetEpisodeHint = episodeHint
            metadata?.let { meta ->
                selectFile(meta, fileIdx0Based, episodeHint)
            }
        }

        fun start() {
            publishStatus(TorrentPhase.FINDING_PEERS)
            trackerExecutor.submit {
                TrackerClient.discoverPeers(
                    magnet = magnet,
                    peerId = peerId,
                    executor = trackerExecutor,
                    isCancelled = { closed.get() },
                    onPeersFound = { peers ->
                        for (peer in peers) {
                            if (closed.get()) break
                            if (connectedPeers.size >= MAX_PEERS) break
                            if (dialedPeers.add(peer)) {
                                val conn = PeerConnection(peer, this)
                                runCatching { peerExecutor.submit(conn) }
                            }
                        }
                    }
                )
            }
        }

        override fun onPeerConnected(peer: PeerConnection) {
            connectedPeers.add(peer)
            publishStatus(if (metadata != null) TorrentPhase.BUFFERING else TorrentPhase.FINDING_PEERS)
        }

        override fun onPeerDisconnected(peer: PeerConnection) {
            connectedPeers.remove(peer)
            publishStatus(
                when {
                    streamedBytes.get() >= PLAYING_BYTES_THRESHOLD -> TorrentPhase.PLAYING
                    metadata != null -> TorrentPhase.BUFFERING
                    else -> TorrentPhase.FINDING_PEERS
                }
            )
        }

        override fun onMetadataReceived(infoBytes: ByteArray) {
            if (metadata != null || closed.get()) return
            val parsed = runCatching { TorrentMetadata.parseInfoDict(infoBytes, infoHash) }.getOrNull() ?: return
            synchronized(stateLock) {
                if (metadata != null || closed.get()) return
                metadata = parsed
                verifiedPieces = BitSet(parsed.pieceCount)
                val f = File(cacheDir, "${parsed.infoHashHex}.part")
                storageFile = f
                raf = RandomAccessFile(f, "rw")
                selectFileLocked(parsed, targetFileIdx, targetEpisodeHint)
                stateLock.notifyAll()
            }
            publishStatus(TorrentPhase.BUFFERING)
        }

        fun awaitMetadata(timeoutMs: Long): TorrentMetadata? {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(stateLock) {
                while (metadata == null && !closed.get()) {
                    val rem = deadline - System.currentTimeMillis()
                    if (rem <= 0L) break
                    runCatching { stateLock.wait(minOf(rem, 300L)) }
                }
                return metadata
            }
        }

        fun selectFile(
            meta: TorrentMetadata,
            fileIdx0Based: Int?,
            episodeHint: Pair<Int, Int>?
        ): TorrentFile? = synchronized(stateLock) {
            selectFileLocked(meta, fileIdx0Based, episodeHint)
        }

        private fun selectFileLocked(
            meta: TorrentMetadata,
            fileIdx0Based: Int?,
            episodeHint: Pair<Int, Int>?
        ): TorrentFile? {
            val chosen = fileIdx0Based?.let { idx -> meta.files.firstOrNull { it.id == idx } }
                ?: TorrentHelpers.guessFileIdWithHint(meta.files, episodeHint)
                    ?.let { idx -> meta.files.firstOrNull { it.id == idx } }
                ?: meta.files.firstOrNull()
            if (chosen != null) {
                selectedFile = chosen
                val startPiece = (chosen.offset / meta.pieceLength).toInt().coerceIn(0, (meta.pieceCount - 1).coerceAtLeast(0))
                val fileEndByte = (chosen.offset + chosen.length - 1L).coerceAtLeast(chosen.offset)
                val endPiece = (fileEndByte / meta.pieceLength).toInt().coerceIn(0, (meta.pieceCount - 1).coerceAtLeast(0))
                val tailByte = (fileEndByte - ANDROID_PREWARM_TAIL_BYTES).coerceAtLeast(chosen.offset)
                tailStartPiece = (tailByte / meta.pieceLength).toInt().coerceIn(startPiece, endPiece)
                tailEndPiece = endPiece
                if (cursorPiece < startPiece || cursorPiece > endPiece) {
                    cursorPiece = startPiece
                }
            }
            return chosen
        }

        override fun nextBlockRequest(peerPieces: BitSet, inFlightCount: Int): BlockRequest? {
            val meta = metadata ?: return null
            val now = System.currentTimeMillis()
            synchronized(stateLock) {
                val file = selectedFile ?: meta.files.firstOrNull() ?: return null
                val fileStartPiece = (file.offset / meta.pieceLength).toInt().coerceAtLeast(0)
                val fileEndPiece = ((file.offset + file.length - 1L).coerceAtLeast(file.offset) / meta.pieceLength)
                    .toInt().coerceAtMost(meta.pieceCount - 1)

                val candidateOrder = buildPriorityPieceList(fileStartPiece, fileEndPiece)
                for (pieceIdx in candidateOrder) {
                    if (verifiedPieces.get(pieceIdx)) continue
                    if (!peerPieces.get(pieceIdx)) continue

                    var prog = inProgress[pieceIdx]
                    if (prog == null) {
                        if (inProgress.size >= MAX_IN_PROGRESS_PIECES) {
                            // Evict an in-progress piece furthest from current cursor if needed for urgent piece
                            if (pieceIdx <= cursorPiece + 2) {
                                evictFurthestInProgressLocked()
                            } else {
                                continue
                            }
                        }
                        prog = InProgressPiece(pieceIdx, meta.pieceSize(pieceIdx))
                        inProgress[pieceIdx] = prog
                    }

                    for (b in 0 until prog.blockCount) {
                        if (prog.received.get(b)) continue
                        if (prog.requestedAt[b] != 0L && now - prog.requestedAt[b] < 4_500L) continue
                        prog.requestedAt[b] = now
                        val off = b * BLOCK_SIZE
                        val len = minOf(BLOCK_SIZE, prog.size - off)
                        return BlockRequest(pieceIdx, off, len)
                    }
                }
                return null
            }
        }

        private fun buildPriorityPieceList(fileStart: Int, fileEnd: Int): List<Int> {
            val out = ArrayList<Int>(READ_AHEAD_PIECES + 8)
            val seen = HashSet<Int>()
            fun addPiece(p: Int) {
                if (p in fileStart..fileEnd && !verifiedPieces.get(p) && seen.add(p)) {
                    out.add(p)
                }
            }
            // 1. Exact cursor + immediate next 3 pieces
            val cur = cursorPiece.coerceIn(fileStart, fileEnd)
            for (p in cur..(cur + 3)) addPiece(p)
            // 2. Container tail pieces (MP4 moov / MKV Cues)
            if (tailStartPiece >= 0 && tailEndPiece >= tailStartPiece) {
                for (p in tailStartPiece..tailEndPiece) addPiece(p)
            }
            // 3. Sequential read-ahead window
            for (p in (cur + 4)..(cur + READ_AHEAD_PIECES)) addPiece(p)
            // 4. Head of file (1 MiB) if cursor moved elsewhere
            val headPieces = ((ANDROID_PREWARM_HEAD_BYTES / (metadata?.pieceLength ?: 262144)).toInt()).coerceAtLeast(1)
            for (p in fileStart..(fileStart + headPieces)) addPiece(p)
            return out
        }

        private fun evictFurthestInProgressLocked() {
            val victim = inProgress.keys.maxByOrNull { kotlin.math.abs(it - cursorPiece) }
            if (victim != null) {
                inProgress.remove(victim)
            }
        }

        override fun onBlockFailed(req: BlockRequest) {
            synchronized(stateLock) {
                val prog = inProgress[req.pieceIndex] ?: return
                val b = req.offset / BLOCK_SIZE
                if (b in 0 until prog.blockCount && !prog.received.get(b)) {
                    prog.requestedAt[b] = 0L
                }
            }
        }

        override fun onBlockReceived(pieceIndex: Int, offset: Int, data: ByteArray) {
            val meta = metadata ?: return
            var completedData: ByteArray? = null
            var completedSize = 0

            synchronized(stateLock) {
                if (verifiedPieces.get(pieceIndex)) return
                val prog = inProgress[pieceIndex] ?: return
                val b = offset / BLOCK_SIZE
                if (b !in 0 until prog.blockCount) return
                if (!prog.received.get(b)) {
                    val copyLen = minOf(data.size, prog.size - offset)
                    if (copyLen > 0) {
                        System.arraycopy(data, 0, prog.data, offset, copyLen)
                        prog.received.set(b)
                        prog.receivedBlocks++
                        downloadedBytes.addAndGet(copyLen.toLong())
                    }
                }
                if (prog.receivedBlocks >= prog.blockCount) {
                    inProgress.remove(pieceIndex)
                    completedData = prog.data
                    completedSize = prog.size
                }
            }

            val full = completedData ?: return
            if (meta.verifyPiece(pieceIndex, full, completedSize)) {
                synchronized(diskLock) {
                    val fileHandle = raf
                    if (fileHandle != null && !closed.get()) {
                        runCatching {
                            fileHandle.seek(pieceIndex.toLong() * meta.pieceLength.toLong())
                            fileHandle.write(full, 0, completedSize)
                        }
                    }
                }
                synchronized(stateLock) {
                    verifiedPieces.set(pieceIndex)
                    stateLock.notifyAll()
                }
                val phase = if (streamedBytes.get() >= PLAYING_BYTES_THRESHOLD) {
                    TorrentPhase.PLAYING
                } else {
                    TorrentPhase.BUFFERING
                }
                publishStatus(phase)
            }
        }

        fun streamFileRange(file: TorrentFile, startInFile: Long, endInFile: Long, out: OutputStream) {
            val meta = metadata ?: return
            var filePos = startInFile
            val readBuf = ByteArray(64 * 1024)

            while (filePos <= endInFile && !closed.get()) {
                val absPos = file.offset + filePos
                val pieceIdx = (absPos / meta.pieceLength).toInt()
                val offsetInPiece = (absPos % meta.pieceLength).toInt()
                val remainingInPiece = meta.pieceSize(pieceIdx) - offsetInPiece
                val remainingInReq = endInFile - filePos + 1L
                val toRead = minOf(readBuf.size.toLong(), remainingInPiece.toLong(), remainingInReq).toInt()
                if (toRead <= 0) break

                cursorPiece = pieceIdx
                if (!waitForPiece(pieceIdx, PIECE_WAIT_TIMEOUT_MS)) {
                    break
                }

                val n = synchronized(diskLock) {
                    val fileHandle = raf ?: return@synchronized -1
                    try {
                        fileHandle.seek(absPos)
                        fileHandle.read(readBuf, 0, toRead)
                    } catch (_: IOException) {
                        -1
                    }
                }
                if (n <= 0) break

                try {
                    out.write(readBuf, 0, n)
                    out.flush()
                } catch (_: IOException) {
                    // Client closed connection (normal on seek or stop).
                    break
                }

                filePos += n.toLong()
                val totalStreamed = streamedBytes.addAndGet(n.toLong())
                if (totalStreamed >= PLAYING_BYTES_THRESHOLD) {
                    publishStatus(TorrentPhase.PLAYING)
                }
            }
        }

        private fun waitForPiece(pieceIdx: Int, timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(stateLock) {
                while (!verifiedPieces.get(pieceIdx) && !closed.get()) {
                    val rem = deadline - System.currentTimeMillis()
                    if (rem <= 0L) return false
                    runCatching { stateLock.wait(minOf(rem, 250L)) }
                }
                return verifiedPieces.get(pieceIdx)
            }
        }

        private fun publishStatus(phase: TorrentPhase, error: String? = null) {
            val elapsedSec = ((System.currentTimeMillis() - startedAtMs).coerceAtLeast(1000L)) / 1000L
            val dl = downloadedBytes.get()
            onStatusUpdate(
                TorrentStatus(
                    phase = phase,
                    peers = connectedPeers.size,
                    downloadBps = dl / elapsedSec,
                    bufferedBytes = dl,
                    totalBytes = selectedFile?.length ?: metadata?.totalLength ?: 0L,
                    fileName = selectedFile?.name ?: magnet.displayName.orEmpty(),
                    error = error
                )
            )
        }

        fun closeAndDelete() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(stateLock) {
                inProgress.clear()
                stateLock.notifyAll()
            }
            for (peer in connectedPeers) {
                peer.close()
            }
            connectedPeers.clear()
            synchronized(diskLock) {
                runCatching { raf?.close() }
                raf = null
                runCatching { storageFile?.delete() }
                storageFile = null
            }
        }

        private fun generatePeerId(): ByteArray {
            val id = ByteArray(20)
            val prefix = "-MB1000-".toByteArray(Charsets.US_ASCII)
            System.arraycopy(prefix, 0, id, 0, prefix.size)
            val rand = ByteArray(20 - prefix.size)
            SecureRandom().nextBytes(rand)
            System.arraycopy(rand, 0, id, prefix.size, rand.size)
            return id
        }
    }
}
