package com.moviebox.tv

import android.os.Handler
import android.os.Looper
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lightweight on-demand local HTTP server so Android TV users can paste long
 * Stremio/AIOStreams manifest URLs from their phone browser.
 */
class AddonWebServer(
    private val onAddUrl: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var executor: ExecutorService? = null
    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    var port: Int = 0
        private set

    fun start(): String? {
        stop()
        val socket = try {
            ServerSocket(8765)
        } catch (_: Exception) {
            try {
                ServerSocket(0)
            } catch (_: Exception) {
                return null
            }
        }
        val pool = Executors.newFixedThreadPool(4)
        executor = pool
        serverSocket = socket
        port = socket.localPort
        running = true
        pool.execute {
            while (running) {
                try {
                    val client = socket.accept()
                    if (!pool.isShutdown) {
                        pool.execute { handleClient(client) }
                    } else {
                        try { client.close() } catch (_: Exception) {}
                    }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
        val ip = detectLanIpv4() ?: "127.0.0.1"
        return "http://$ip:$port"
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
    }

    private fun readHeaderLine(input: BufferedInputStream): String? {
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
            client.soTimeout = 5000
            val input = BufferedInputStream(client.getInputStream())
            val requestLine = readHeaderLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]

            var contentLength = 0
            while (true) {
                val line = readHeaderLine(input) ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            if (method.equals("POST", ignoreCase = true) && path.startsWith("/add")) {
                val cappedLen = contentLength.coerceIn(0, 8192)
                val buf = ByteArray(cappedLen)
                var read = 0
                while (read < cappedLen) {
                    val n = input.read(buf, read, cappedLen - read)
                    if (n <= 0) break
                    read += n
                }
                val body = String(buf, 0, read, StandardCharsets.UTF_8)
                val rawUrl = extractFormParam(body, "url")?.trim().orEmpty()
                val hasControlChars = rawUrl.any { it == '\r' || it == '\n' || it.code < 32 || it.code == 127 }
                val valid = !hasControlChars && (
                    rawUrl.startsWith("http://", ignoreCase = true) ||
                        rawUrl.startsWith("https://", ignoreCase = true) ||
                        rawUrl.startsWith("stremio://", ignoreCase = true)
                    )
                if (valid) {
                    mainHandler.post { onAddUrl(rawUrl) }
                    writeHtml(
                        client,
                        200,
                        renderPage("Sent to TV! Check MovieBox-Tv to confirm install.", false)
                    )
                } else {
                    writeHtml(
                        client,
                        400,
                        renderPage("Please paste a valid https://, http://, or stremio:// URL.", true)
                    )
                }
            } else {
                writeHtml(client, 200, renderPage(null, false))
            }
        }
    }

    private fun extractFormParam(body: String, key: String): String? {
        for (pair in body.split("&")) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
            if (k == key) {
                return URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }
        }
        return null
    }

    private fun writeHtml(socket: Socket, status: Int, html: String) {
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        val statusText = if (status == 200) "OK" else "Bad Request"
        val header = "HTTP/1.1 $status $statusText\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(header.toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun renderPage(notice: String?, isError: Boolean): String {
        val banner = if (notice != null) {
            val bg = if (isError) "#4a1d24" else "#173b28"
            val fg = if (isError) "#f38ba8" else "#a6e3a1"
            "<div style='background:$bg;color:$fg;padding:12px 14px;border-radius:10px;margin-bottom:16px;font-size:14px;'>$notice</div>"
        } else ""
        return """<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>MovieBox-Tv Addon Setup</title></head>
<body style="background:#0d0f14;color:#e6edf3;font-family:system-ui,-apple-system,sans-serif;max-width:480px;margin:28px auto;padding:0 18px;">
<h2 style="margin:0 0 6px;font-size:20px;">MovieBox-Tv Addon Setup</h2>
<p style="color:#9aa4b2;font-size:14px;margin:0 0 18px;">Paste any Stremio / AIOStreams manifest URL to install directly on your TV.</p>
$banner
<form method="POST" action="/add">
<input name="url" type="url" required placeholder="https://.../manifest.json" style="width:100%;box-sizing:border-box;padding:13px 14px;border-radius:10px;border:1px solid #2b3240;background:#161b22;color:#fff;font-size:15px;margin-bottom:12px;">
<button type="submit" style="width:100%;padding:13px;border:0;border-radius:10px;background:#89b4fa;color:#11111b;font-weight:700;font-size:15px;">Install on TV</button>
</form>
</body></html>"""
    }

    private fun detectLanIpv4(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
