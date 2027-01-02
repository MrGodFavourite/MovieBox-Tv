package com.moviebox.tv.backend.torrent

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class BlockRequest(
    val pieceIndex: Int,
    val offset: Int,
    val length: Int
)

/**
 * Callback interface bridging [PeerConnection] to the active torrent session in [KotlinTorrentEngine].
 */
interface PeerSessionHost {
    val infoHash: ByteArray
    val peerId: ByteArray
    fun isClosed(): Boolean
    fun hasMetadata(): Boolean
    fun onMetadataReceived(infoBytes: ByteArray)
    fun nextBlockRequest(peerPieces: BitSet, inFlightCount: Int): BlockRequest?
    fun onBlockReceived(pieceIndex: Int, offset: Int, data: ByteArray)
    fun onBlockFailed(req: BlockRequest)
    fun onPeerConnected(peer: PeerConnection)
    fun onPeerDisconnected(peer: PeerConnection)
}

/**
 * Pure-Kotlin BitTorrent TCP Peer Wire client implementing:
 * - BEP-3 Handshake, Choke/Unchoke, Interested, Have, Bitfield, Request, Piece
 * - BEP-10 Extension Protocol (`extId = 0` handshake)
 * - BEP-9 `ut_metadata` info dictionary fetch for magnet links
 */
class PeerConnection(
    val address: PeerAddress,
    private val host: PeerSessionHost
) : Runnable {

    companion object {
        private val PROTOCOL_HEADER = "BitTorrent protocol".toByteArray(Charsets.US_ASCII)
        private const val CONNECT_TIMEOUT_MS = 4_500
        private const val READ_TIMEOUT_MS = 12_000
        private const val MAX_MESSAGE_LEN = 256 * 1024
        private const val METADATA_PIECE_SIZE = 16_384
        private const val MAX_METADATA_SIZE = 4 * 1024 * 1024 // 4 MiB cap
        private const val MAX_IN_FLIGHT = 8
        private const val LOCAL_UT_METADATA_ID = 1

        private const val MSG_CHOKE = 0
        private const val MSG_UNCHOKE = 1
        private const val MSG_INTERESTED = 2
        private const val MSG_NOT_INTERESTED = 3
        private const val MSG_HAVE = 4
        private const val MSG_BITFIELD = 5
        private const val MSG_REQUEST = 6
        private const val MSG_PIECE = 7
        private const val MSG_CANCEL = 8
        private const val MSG_EXTENDED = 20
    }

    private val closed = AtomicBoolean(false)
    private var socket: Socket? = null
    private var out: DataOutputStream? = null

    @Volatile
    private var peerChoking = true

    @Volatile
    private var remoteUtMetadataId = 0

    @Volatile
    private var remoteMetadataSize = 0

    private val peerPieces = BitSet()
    private val inFlight = ConcurrentHashMap<BlockRequest, Long>()
    private val metadataPieces = HashMap<Int, ByteArray>()
    private var metadataRequested = false

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        for (req in inFlight.keys) {
            host.onBlockFailed(req)
        }
        inFlight.clear()
        runCatching { socket?.close() }
    }

    override fun run() {
        if (host.isClosed() || closed.get()) return
        var connected = false
        try {
            val sock = Socket()
            socket = sock
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(address.host, address.port), CONNECT_TIMEOUT_MS)
            sock.soTimeout = READ_TIMEOUT_MS

            val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 32 * 1024))
            val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 16 * 1024))
            out = output

            // 1. Send BEP-3 Handshake with BEP-10 extension bit (byte 5, bit 0x10)
            val handshake = ByteArray(68)
            handshake[0] = 19
            System.arraycopy(PROTOCOL_HEADER, 0, handshake, 1, 19)
            handshake[25] = 0x10.toByte() // BEP-10 Extension Protocol
            System.arraycopy(host.infoHash, 0, handshake, 28, 20)
            System.arraycopy(host.peerId, 0, handshake, 48, 20)
            output.write(handshake)
            output.flush()

            // 2. Read peer handshake
            val resp = ByteArray(68)
            input.readFully(resp)
            if (resp[0].toInt() != 19) return
            for (i in 0 until 19) {
                if (resp[1 + i] != PROTOCOL_HEADER[i]) return
            }
            for (i in 0 until 20) {
                if (resp[28 + i] != host.infoHash[i]) return
            }
            val supportsExtensions = (resp[25].toInt() and 0x10) != 0

            connected = true
            host.onPeerConnected(this)

            // 3. Send BEP-10 extended handshake if peer supports extensions
            if (supportsExtensions) {
                sendExtendedHandshake(output)
            }

            // 4. Express interest immediately so peer unchokes us
            sendSimple(output, MSG_INTERESTED)

            // 5. Message loop
            while (!closed.get() && !host.isClosed()) {
                val len = try {
                    input.readInt()
                } catch (_: java.net.SocketTimeoutException) {
                    // Timeout: expire stale requests, try filling pipeline, send keep-alive
                    expireStaleRequests()
                    fillPipeline(output)
                    output.writeInt(0)
                    output.flush()
                    continue
                } catch (_: EOFException) {
                    break
                }

                if (len == 0) {
                    fillPipeline(output)
                    continue
                }
                if (len < 0 || len > MAX_MESSAGE_LEN) break

                val msgId = input.readUnsignedByte()
                val payloadLen = len - 1
                val payload = if (payloadLen > 0) ByteArray(payloadLen).also { input.readFully(it) } else ByteArray(0)

                when (msgId) {
                    MSG_CHOKE -> {
                        peerChoking = true
                        for (req in inFlight.keys) {
                            host.onBlockFailed(req)
                        }
                        inFlight.clear()
                    }
                    MSG_UNCHOKE -> {
                        peerChoking = false
                        fillPipeline(output)
                    }
                    MSG_HAVE -> {
                        if (payload.size == 4) {
                            val idx = readIntBE(payload, 0)
                            if (idx >= 0 && idx < 2_000_000) {
                                peerPieces.set(idx)
                                fillPipeline(output)
                            }
                        }
                    }
                    MSG_BITFIELD -> {
                        parseBitfield(payload)
                        fillPipeline(output)
                    }
                    MSG_PIECE -> {
                        if (payload.size >= 8) {
                            val pieceIdx = readIntBE(payload, 0)
                            val blockOff = readIntBE(payload, 4)
                            val blockData = payload.copyOfRange(8, payload.size)
                            val req = BlockRequest(pieceIdx, blockOff, blockData.size)
                            inFlight.remove(req)
                            host.onBlockReceived(pieceIdx, blockOff, blockData)
                            fillPipeline(output)
                        }
                    }
                    MSG_EXTENDED -> {
                        handleExtended(payload, output)
                    }
                }
            }
        } catch (_: Throwable) {
            // Peer dropped or timed out — normal in BitTorrent swarms.
        } finally {
            close()
            if (connected) {
                host.onPeerDisconnected(this)
            }
        }
    }

    private fun parseBitfield(bytes: ByteArray) {
        for (byteIdx in bytes.indices) {
            val b = bytes[byteIdx].toInt() and 0xFF
            if (b == 0) continue
            for (bit in 0 until 8) {
                if ((b and (1 shl (7 - bit))) != 0) {
                    peerPieces.set(byteIdx * 8 + bit)
                }
            }
        }
    }

    private fun sendSimple(output: DataOutputStream, msgId: Int) {
        output.writeInt(1)
        output.writeByte(msgId)
        output.flush()
    }

    private fun sendExtendedHandshake(output: DataOutputStream) {
        val payload = Bencode.encode(
            Bencode.dictOf(
                "m" to Bencode.dictOf("ut_metadata" to LOCAL_UT_METADATA_ID),
                "reqq" to 64,
                "v" to "MovieBoxTV 1.0"
            )
        )
        output.writeInt(2 + payload.size)
        output.writeByte(MSG_EXTENDED)
        output.writeByte(0)
        output.write(payload)
        output.flush()
    }

    private fun handleExtended(payload: ByteArray, output: DataOutputStream) {
        if (payload.isEmpty()) return
        val extId = payload[0].toInt() and 0xFF
        val body = payload.copyOfRange(1, payload.size)

        if (extId == 0) {
            val dict = Bencode.decodeOrNull(body) as? BValue.BDict ?: return
            val m = dict.getDict("m")
            remoteUtMetadataId = m?.getInt("ut_metadata")?.toInt() ?: 0
            remoteMetadataSize = dict.getInt("metadata_size")?.toInt() ?: 0
            if (!host.hasMetadata() && remoteUtMetadataId > 0 && remoteMetadataSize in 1..MAX_METADATA_SIZE && !metadataRequested) {
                metadataRequested = true
                requestAllMetadataPieces(output)
            }
            return
        }

        if (extId == LOCAL_UT_METADATA_ID && !host.hasMetadata()) {
            val (decoded, nextOffset) = runCatching { Bencode.decode(body, 0) }.getOrNull() ?: return
            val header = decoded as? BValue.BDict ?: return
            val msgType = header.getInt("msg_type")?.toInt() ?: return
            if (msgType != 1) return // 1 = data
            val pieceIdx = header.getInt("piece")?.toInt() ?: return
            val totalSize = header.getInt("total_size")?.toInt() ?: remoteMetadataSize
            if (totalSize !in 1..MAX_METADATA_SIZE) return
            remoteMetadataSize = totalSize

            val pieceBytes = body.copyOfRange(nextOffset, body.size)
            metadataPieces[pieceIdx] = pieceBytes

            val totalPieces = (totalSize + METADATA_PIECE_SIZE - 1) / METADATA_PIECE_SIZE
            if (metadataPieces.size >= totalPieces) {
                val assembled = ByteArray(totalSize)
                var pos = 0
                for (i in 0 until totalPieces) {
                    val chunk = metadataPieces[i] ?: return
                    val copyLen = minOf(chunk.size, totalSize - pos)
                    if (copyLen > 0) {
                        System.arraycopy(chunk, 0, assembled, pos, copyLen)
                        pos += copyLen
                    }
                }
                if (pos == totalSize) {
                    host.onMetadataReceived(assembled)
                    fillPipeline(output)
                }
            }
        }
    }

    private fun requestAllMetadataPieces(output: DataOutputStream) {
        val totalPieces = (remoteMetadataSize + METADATA_PIECE_SIZE - 1) / METADATA_PIECE_SIZE
        if (totalPieces <= 0 || totalPieces > 256) return
        for (i in 0 until totalPieces) {
            val req = Bencode.encode(
                Bencode.dictOf(
                    "msg_type" to 0,
                    "piece" to i
                )
            )
            output.writeInt(2 + req.size)
            output.writeByte(MSG_EXTENDED)
            output.writeByte(remoteUtMetadataId)
            output.write(req)
        }
        output.flush()
    }

    private fun expireStaleRequests() {
        val now = System.currentTimeMillis()
        val iter = inFlight.entries.iterator()
        while (iter.hasNext()) {
            val (req, sentAt) = iter.next()
            if (now - sentAt > 10_000L) {
                iter.remove()
                host.onBlockFailed(req)
            }
        }
    }

    private fun fillPipeline(output: DataOutputStream) {
        if (peerChoking || !host.hasMetadata() || closed.get() || host.isClosed()) return
        var sentAny = false
        while (inFlight.size < MAX_IN_FLIGHT) {
            val req = host.nextBlockRequest(peerPieces, inFlight.size) ?: break
            inFlight[req] = System.currentTimeMillis()
            output.writeInt(13)
            output.writeByte(MSG_REQUEST)
            output.writeInt(req.pieceIndex)
            output.writeInt(req.offset)
            output.writeInt(req.length)
            sentAny = true
        }
        if (sentAny) {
            output.flush()
        }
    }

    private fun readIntBE(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
}
