package com.moviebox.tv.backend.torrent

import com.moviebox.tv.backend.NetworkModule
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

data class PeerAddress(
    val host: String,
    val port: Int
)

/**
 * Pure-Kotlin BitTorrent peer discovery supporting:
 * - UDP Trackers (BEP-15)
 * - HTTP/HTTPS Trackers (BEP-3 / BEP-23 compact & dict peer lists)
 * - Lightweight UDP DHT `get_peers` bootstrapper (BEP-5)
 */
object TrackerClient {
    private const val UDP_PROTOCOL_ID = 0x41727101980L
    private const val UDP_TIMEOUT_MS = 3_500
    private const val DHT_TIMEOUT_MS = 2_000
    private const val MAX_PEERS_RETURNED = 150

    private val DHT_BOOTSTRAP_NODES = listOf(
        "router.bittorrent.com" to 6881,
        "dht.transmissionbt.com" to 6881,
        "router.utorrent.com" to 6881,
        "dht.libtorrent.org" to 25401
    )

    private val random = SecureRandom()

    private val httpClient: OkHttpClient by lazy {
        NetworkModule.sharedClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(7, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Queries all trackers (UDP + HTTP) and public DHT routers in parallel and streams discovered
     * peers into [onPeersFound] as each source responds so metadata fetch can start immediately.
     */
    fun discoverPeers(
        magnet: MagnetLink,
        peerId: ByteArray,
        executor: ExecutorService,
        isCancelled: () -> Boolean,
        onPeersFound: (List<PeerAddress>) -> Unit
    ) {
        val seen = ConcurrentHashMap.newKeySet<PeerAddress>()
        fun emit(peers: List<PeerAddress>) {
            if (isCancelled() || peers.isEmpty()) return
            val fresh = mutableListOf<PeerAddress>()
            for (p in peers) {
                if (p.port in 1..65535 && seen.size < MAX_PEERS_RETURNED && seen.add(p)) {
                    fresh.add(p)
                }
            }
            if (fresh.isNotEmpty()) onPeersFound(fresh)
        }

        val tasks = mutableListOf<Callable<Unit>>()

        // 1. Tracker announces (UDP & HTTP)
        for (trackerUrl in magnet.trackers.take(18)) {
            val lower = trackerUrl.lowercase(Locale.US)
            when {
                lower.startsWith("udp://") -> {
                    tasks.add(Callable {
                        if (!isCancelled()) {
                            runCatching { announceUdp(trackerUrl, magnet.infoHash, peerId) }
                                .getOrNull()?.let { emit(it) }
                        }
                    })
                }
                lower.startsWith("http://") || lower.startsWith("https://") -> {
                    tasks.add(Callable {
                        if (!isCancelled()) {
                            runCatching { announceHttp(trackerUrl, magnet.infoHash, peerId) }
                                .getOrNull()?.let { emit(it) }
                        }
                    })
                }
            }
        }

        // 2. Lightweight BEP-5 DHT `get_peers` (2-hop)
        tasks.add(Callable {
            if (!isCancelled()) {
                runCatching { queryDhtGetPeers(magnet.infoHash, isCancelled, ::emit) }
            }
        })

        val futures = tasks.map { executor.submit(it) }
        for (f in futures) {
            if (isCancelled()) {
                f.cancel(true)
            } else {
                runCatching { f.get(7, TimeUnit.SECONDS) }
            }
        }
    }

    /** BEP-15 UDP tracker connect + announce. */
    internal fun announceUdp(
        trackerUrl: String,
        infoHash: ByteArray,
        peerId: ByteArray
    ): List<PeerAddress> {
        val uri = runCatching { URI(trackerUrl) }.getOrNull() ?: return emptyList()
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return emptyList()
        val port = if (uri.port in 1..65535) uri.port else 80
        val addr = InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }
            ?: InetAddress.getByName(host)

        DatagramSocket().use { socket ->
            socket.soTimeout = UDP_TIMEOUT_MS

            // Step 1: Connect
            val txId1 = random.nextInt()
            val connectReq = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                .putLong(UDP_PROTOCOL_ID)
                .putInt(0) // action = connect
                .putInt(txId1)
                .array()
            socket.send(DatagramPacket(connectReq, connectReq.size, addr, port))

            val connectBuf = ByteArray(64)
            val connectResp = DatagramPacket(connectBuf, connectBuf.size)
            socket.receive(connectResp)
            if (connectResp.length < 16) return emptyList()

            val cbb = ByteBuffer.wrap(connectBuf, 0, connectResp.length).order(ByteOrder.BIG_ENDIAN)
            val cAction = cbb.int
            val cTx = cbb.int
            if (cAction != 0 || cTx != txId1) return emptyList()
            val connectionId = cbb.long

            // Step 2: Announce
            val txId2 = random.nextInt()
            val announceReq = ByteBuffer.allocate(98).order(ByteOrder.BIG_ENDIAN)
                .putLong(connectionId)
                .putInt(1) // action = announce
                .putInt(txId2)
                .put(infoHash, 0, 20)
                .put(peerId, 0, 20)
                .putLong(0L) // downloaded
                .putLong(1_000_000_000L) // left (unknown)
                .putLong(0L) // uploaded
                .putInt(2) // event = started
                .putInt(0) // ip = default
                .putInt(random.nextInt()) // key
                .putInt(80) // num_want
                .putShort(6881.toShort()) // port
                .array()
            socket.send(DatagramPacket(announceReq, announceReq.size, addr, port))

            val announceBuf = ByteArray(4096)
            val announceResp = DatagramPacket(announceBuf, announceBuf.size)
            socket.receive(announceResp)
            if (announceResp.length < 20) return emptyList()

            val abb = ByteBuffer.wrap(announceBuf, 0, announceResp.length).order(ByteOrder.BIG_ENDIAN)
            val aAction = abb.int
            val aTx = abb.int
            if (aAction != 1 || aTx != txId2) return emptyList()
            abb.int // interval
            abb.int // leechers
            abb.int // seeders

            return parseCompactPeers(announceBuf, 20, announceResp.length - 20)
        }
    }

    /** BEP-3 / BEP-23 HTTP/HTTPS tracker announce. */
    internal fun announceHttp(
        trackerUrl: String,
        infoHash: ByteArray,
        peerId: ByteArray
    ): List<PeerAddress> {
        val sep = if (trackerUrl.contains('?')) '&' else '?'
        val url = buildString {
            append(trackerUrl)
            append(sep)
            append("info_hash=").append(percentEncodeBytes(infoHash))
            append("&peer_id=").append(percentEncodeBytes(peerId))
            append("&port=6881&uploaded=0&downloaded=0&left=1000000000&compact=1&numwant=80&event=started")
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "MovieBox-TV/1.0")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val bytes = resp.body?.bytes() ?: return emptyList()
            val dict = Bencode.decodeOrNull(bytes) as? BValue.BDict ?: return emptyList()
            val peersVal = dict["peers"] ?: return emptyList()
            return when (peersVal) {
                is BValue.BBytes -> parseCompactPeers(peersVal.bytes, 0, peersVal.bytes.size)
                is BValue.BList -> peersVal.items.mapNotNull { item ->
                    val d = item as? BValue.BDict ?: return@mapNotNull null
                    val ip = d.getString("ip") ?: return@mapNotNull null
                    val p = d.getInt("port")?.toInt() ?: return@mapNotNull null
                    if (p in 1..65535) PeerAddress(ip, p) else null
                }
                else -> emptyList()
            }
        }
    }

    /**
     * Lightweight 2-hop BEP-5 DHT `get_peers` query to discover peers when trackers are sparse.
     */
    private fun queryDhtGetPeers(
        infoHash: ByteArray,
        isCancelled: () -> Boolean,
        emit: (List<PeerAddress>) -> Unit
    ) {
        val nodeId = ByteArray(20).also { random.nextBytes(it) }
        val nextHopNodes = LinkedHashSet<Pair<String, Int>>()

        DatagramSocket().use { socket ->
            socket.soTimeout = DHT_TIMEOUT_MS
            val tx1 = byteArrayOf('m'.code.toByte(), 'b'.code.toByte())
            val queryPayload = Bencode.encode(
                Bencode.dictOf(
                    "t" to tx1,
                    "y" to "q",
                    "q" to "get_peers",
                    "a" to Bencode.dictOf(
                        "id" to nodeId,
                        "info_hash" to infoHash
                    )
                )
            )

            // Hop 1: send to bootstrap routers
            for ((host, port) in DHT_BOOTSTRAP_NODES) {
                if (isCancelled()) return
                runCatching {
                    val addr = InetAddress.getByName(host)
                    socket.send(DatagramPacket(queryPayload, queryPayload.size, addr, port))
                }
            }

            // Collect responses from hop 1
            val buf = ByteArray(4096)
            val hop1Deadline = System.currentTimeMillis() + 2_200L
            while (!isCancelled() && System.currentTimeMillis() < hop1Deadline) {
                val pkt = DatagramPacket(buf, buf.size)
                val ok = runCatching { socket.receive(pkt); true }.getOrDefault(false)
                if (!ok) break
                val (peers, nodes) = parseDhtGetPeersResponse(buf.copyOf(pkt.length))
                if (peers.isNotEmpty()) emit(peers)
                for (n in nodes) {
                    if (nextHopNodes.size < 24) nextHopNodes.add(n)
                }
            }

            // Hop 2: query closest returned nodes
            for ((host, port) in nextHopNodes) {
                if (isCancelled()) return
                runCatching {
                    val addr = InetSocketAddress(host, port)
                    socket.send(DatagramPacket(queryPayload, queryPayload.size, addr))
                }
            }

            val hop2Deadline = System.currentTimeMillis() + 2_500L
            while (!isCancelled() && System.currentTimeMillis() < hop2Deadline) {
                val pkt = DatagramPacket(buf, buf.size)
                val ok = runCatching { socket.receive(pkt); true }.getOrDefault(false)
                if (!ok) break
                val (peers, _) = parseDhtGetPeersResponse(buf.copyOf(pkt.length))
                if (peers.isNotEmpty()) emit(peers)
            }
        }
    }

    private fun parseDhtGetPeersResponse(data: ByteArray): Pair<List<PeerAddress>, List<Pair<String, Int>>> {
        val root = Bencode.decodeOrNull(data) as? BValue.BDict ?: return emptyList<PeerAddress>() to emptyList()
        val r = root.getDict("r") ?: return emptyList<PeerAddress>() to emptyList()

        val peers = mutableListOf<PeerAddress>()
        val values = r.getList("values")
        if (values != null) {
            for (v in values) {
                val bytes = (v as? BValue.BBytes)?.bytes ?: continue
                if (bytes.size == 6) {
                    peers.addAll(parseCompactPeers(bytes, 0, 6))
                }
            }
        }

        val nodes = mutableListOf<Pair<String, Int>>()
        val compactNodes = r.getBytes("nodes")
        if (compactNodes != null) {
            var pos = 0
            while (pos + 26 <= compactNodes.size) {
                val ip = "${compactNodes[pos + 20].toInt() and 0xFF}." +
                    "${compactNodes[pos + 21].toInt() and 0xFF}." +
                    "${compactNodes[pos + 22].toInt() and 0xFF}." +
                    "${compactNodes[pos + 23].toInt() and 0xFF}"
                val port = ((compactNodes[pos + 24].toInt() and 0xFF) shl 8) or
                    (compactNodes[pos + 25].toInt() and 0xFF)
                if (port in 1..65535 && !ip.startsWith("0.")) {
                    nodes.add(ip to port)
                }
                pos += 26
            }
        }
        return peers to nodes
    }

    internal fun parseCompactPeers(buf: ByteArray, offset: Int, length: Int): List<PeerAddress> {
        val out = mutableListOf<PeerAddress>()
        var pos = offset
        val end = offset + length
        while (pos + 6 <= end) {
            val a = buf[pos].toInt() and 0xFF
            val b = buf[pos + 1].toInt() and 0xFF
            val c = buf[pos + 2].toInt() and 0xFF
            val d = buf[pos + 3].toInt() and 0xFF
            val port = ((buf[pos + 4].toInt() and 0xFF) shl 8) or (buf[pos + 5].toInt() and 0xFF)
            if (port in 1..65535 && a != 0 && a != 127) {
                out.add(PeerAddress("$a.$b.$c.$d", port))
            }
            pos += 6
        }
        return out
    }

    internal fun percentEncodeBytes(bytes: ByteArray): String {
        val hex = "0123456789ABCDEF"
        val sb = StringBuilder(bytes.size * 3)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            val unreserved = (v in 'a'.code..'z'.code) ||
                (v in 'A'.code..'Z'.code) ||
                (v in '0'.code..'9'.code) ||
                v == '-'.code || v == '_'.code || v == '.'.code || v == '~'.code
            if (unreserved) {
                sb.append(v.toChar())
            } else {
                sb.append('%')
                sb.append(hex[(v ushr 4) and 0x0F])
                sb.append(hex[v and 0x0F])
            }
        }
        return sb.toString()
    }
}
