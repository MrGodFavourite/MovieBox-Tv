package com.moviebox.tv.backend

import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal localhost HTTP relay proxy started only when handing header-protected
 * streams to external video players (mpv, mpvNova, MX Player, VLC).
 */
class LocalRelayProxy {
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var executor: ExecutorService? = null
    private val running = AtomicBoolean(false)

    @Volatile
    private var targetUrl: String = ""
    @Volatile
    private var targetHeaders: List<Pair<String, String>> = emptyList()

    fun start(url: String, headers: List<Pair<String, String>>): String? {
        stop()
        targetUrl = url
        targetHeaders = headers
        return runCatching {
            val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            val pool = Executors.newCachedThreadPool()
            executor = pool
            running.set(true)
            pool.execute {
                while (running.get() && !ss.isClosed) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    pool.execute { handleClient(sock) }
                }
            }
            val ext = when {
                url.contains(".m3u8", true) -> "stream.m3u8"
                url.contains(".mpd", true) -> "stream.mpd"
                url.contains(".mkv", true) -> "video.mkv"
                else -> "video.mp4"
            }
            "http://127.0.0.1:${ss.localPort}/$ext"
        }.getOrNull()
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 30_000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(":").trim()
                    }
                }

                val reqBuilder = Request.Builder().url(targetUrl)
                if (method == "HEAD") reqBuilder.head() else reqBuilder.get()
                for ((k, v) in targetHeaders) {
                    if (!k.equals("X-Subtitle-Url", true)) {
                        reqBuilder.header(k, v)
                    }
                }
                if (!rangeHeader.isNullOrBlank()) {
                    reqBuilder.header("Range", rangeHeader)
                }

                NetworkModule.sharedClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val out = sock.getOutputStream()
                    val statusLine = "HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n"
                    val sb = StringBuilder(statusLine)
                    val contentType = resp.header("Content-Type") ?: "application/octet-stream"
                    sb.append("Content-Type: $contentType\r\n")
                    resp.header("Content-Length")?.let { sb.append("Content-Length: $it\r\n") }
                    resp.header("Content-Range")?.let { sb.append("Content-Range: $it\r\n") }
                    resp.header("Accept-Ranges")?.let { sb.append("Accept-Ranges: $it\r\n") }
                    sb.append("Connection: close\r\n\r\n")
                    out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))

                    if (method != "HEAD") {
                        val bodyStream = resp.body?.byteStream()
                        if (bodyStream != null) {
                            val buf = ByteArray(64 * 1024)
                            while (running.get()) {
                                val read = bodyStream.read(buf)
                                if (read <= 0) break
                                out.write(buf, 0, read)
                            }
                        }
                    }
                    out.flush()
                }
            } catch (_: Exception) {
                // Client disconnected or proxy stopped.
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { executor?.shutdownNow() }
        executor = null
    }
}
