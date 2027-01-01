package com.moviebox.tv.playback

import com.moviebox.tv.core.network.NetworkModule
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Minimal (~140-line) localhost HTTP header/DASH relay started ONLY when handing
 * header-protected or DASH streams to external video players (mpv/VLC/MX/Just Player).
 * Built-in Media3 playback uses OkHttpDataSource directly without this relay.
 */
class LocalRelayProxy {
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    @Volatile
    private var running = false
    @Volatile
    private var targetUrl: String = ""
    @Volatile
    private var targetHeaders: Map<String, String> = emptyMap()

    fun startFor(url: String, headers: Map<String, String>): String {
        targetUrl = url
        targetHeaders = headers
        if (running && serverSocket != null) {
            return "http://127.0.0.1:${serverSocket!!.localPort}/stream"
        }
        stop()
        val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newCachedThreadPool()
        serverSocket = socket
        executor = pool
        running = true
        pool.execute {
            while (running) {
                try {
                    val client = socket.accept()
                    if (!pool.isShutdown) {
                        pool.execute { handleClient(client) }
                    } else {
                        runCatching { client.close() }
                    }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
        val ext = when {
            url.contains(".mpd", true) -> "manifest.mpd"
            url.contains(".m3u8", true) -> "playlist.m3u8"
            else -> "video.mp4"
        }
        return "http://127.0.0.1:${socket.localPort}/$ext"
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
    }

    private fun readLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(64)
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code && out.size() < 4096) out.write(b)
            b = input.read()
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 15_000
            val input = BufferedInputStream(client.getInputStream())
            val reqLine = readLine(input) ?: return
            val method = reqLine.substringBefore(' ').uppercase()
            var rangeHeader: String? = null
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(':').trim()
                }
            }

            val upstreamUrl = targetUrl
            if (upstreamUrl.isBlank()) return
            val reqBuilder = Request.Builder().url(upstreamUrl)
            if (method == "HEAD") reqBuilder.head() else reqBuilder.get()
            for ((k, v) in targetHeaders) reqBuilder.header(k, v)
            if (!rangeHeader.isNullOrBlank()) reqBuilder.header("Range", rangeHeader)

            runCatching {
                NetworkModule.sharedClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val out = client.getOutputStream()
                    val statusLine = "HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n"
                    val sb = StringBuilder(statusLine)
                    val contentType = resp.header("Content-Type") ?: "application/octet-stream"
                    sb.append("Content-Type: ").append(contentType).append("\r\n")
                    resp.header("Content-Length")?.let { sb.append("Content-Length: ").append(it).append("\r\n") }
                    resp.header("Content-Range")?.let { sb.append("Content-Range: ").append(it).append("\r\n") }
                    resp.header("Accept-Ranges")?.let { sb.append("Accept-Ranges: ").append(it).append("\r\n") }
                    sb.append("Connection: close\r\n\r\n")
                    out.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
                    if (method != "HEAD") {
                        resp.body?.byteStream()?.use { bodyStream ->
                            val buf = ByteArray(32 * 1024)
                            while (running) {
                                val n = bodyStream.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    out.flush()
                }
            }
        }
    }
}
