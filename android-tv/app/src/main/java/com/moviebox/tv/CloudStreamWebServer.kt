package com.moviebox.tv

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight localhost/LAN HTTP server so Android TV users can paste CloudStream 3
 * repository URLs (`repo.json`, `plugins.json`, `cloudstreamrepo://`) or `.cs3` plugin URLs
 * from their phone browser without typing long URLs on a TV remote.
 */
class CloudStreamWebServer(
    private val onInstallUrl: (String) -> Pair<Boolean, String>
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var worker: Thread? = null
    private var wrongTries = 0

    /** Shown only on the TV screen; required with every install request. */
    val pin: String = (100000 + java.security.SecureRandom().nextInt(900000)).toString()

    @Synchronized
    private fun checkPin(entered: String): Boolean {
        if (wrongTries >= 5) return false
        if (entered == pin) return true
        wrongTries++
        return false
    }

    val url: String
        get() {
            val port = serverSocket?.localPort ?: 0
            val ip = localLanIp() ?: "127.0.0.1"
            return "http://$ip:$port"
        }

    fun start(): String {
        if (running.getAndSet(true)) return url
        val ss = ServerSocket(0)
        serverSocket = ss
        worker = Thread({
            while (running.get() && !ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                Thread { handleClient(client) }.start()
            }
        }, "CloudStreamWebServer").apply {
            isDaemon = true
            start()
        }
        return url
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        worker = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0).orEmpty()
                val path = parts.getOrNull(1).orEmpty()

                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                }

                if (method.equals("POST", ignoreCase = true) && path.startsWith("/install")) {
                    val buf = CharArray(contentLength.coerceIn(0, 16_384))
                    var read = 0
                    while (read < buf.size) {
                        val n = reader.read(buf, read, buf.size - read)
                        if (n <= 0) break
                        read += n
                    }
                    val body = String(buf, 0, read)
                    val rawUrl = body.split("&")
                        .firstOrNull { it.startsWith("url=") }
                        ?.substringAfter("url=")
                        ?.let { URLDecoder.decode(it, "UTF-8") }
                        ?.trim()
                        .orEmpty()
                    val entered = body.split("&")
                        .firstOrNull { it.startsWith("pin=") }
                        ?.substringAfter("pin=")?.trim().orEmpty()
                    val (ok, msg) = if (!checkPin(entered)) {
                        false to "Wrong PIN. After 5 wrong tries, reopen this screen on the TV."
                    } else if (rawUrl.isBlank()) {
                        false to "Please enter a CloudStream repository or .cs3 URL."
                    } else {
                        onInstallUrl(rawUrl)
                    }
                    respondHtml(s, renderPage(statusOk = ok, statusMessage = msg))
                } else {
                    respondHtml(s, renderPage(statusOk = null, statusMessage = null))
                }
            }
        }
    }

    private fun respondHtml(socket: Socket, html: String) {
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        val out = socket.getOutputStream()
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(headers.toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun renderPage(statusOk: Boolean?, statusMessage: String?): String {
        val banner = if (statusMessage != null) {
            val bg = if (statusOk == true) "#133a24" else "#3f161a"
            val fg = if (statusOk == true) "#7ef2a6" else "#ff8e99"
            "<div style=\"padding:12px 14px;border-radius:10px;margin-bottom:16px;background:$bg;color:$fg;font-size:14px;\">${escapeHtml(statusMessage)}</div>"
        } else ""
        return """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>MovieBox TV — CloudStream Extensions</title>
              <style>
                body{margin:0;padding:24px;background:#0d0f14;color:#eef1f6;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif;}
                .card{max-width:520px;margin:24px auto;background:#161a23;border:1px solid #262c3a;border-radius:16px;padding:24px;}
                h1{font-size:20px;margin:0 0 8px;}
                p{color:#9ca5b8;font-size:14px;line-height:1.5;margin:0 0 18px;}
                input{width:100%;box-sizing:border-box;padding:12px 14px;border-radius:10px;border:1px solid #323a4d;background:#0f1218;color:#fff;font-size:15px;margin-bottom:14px;}
                button{width:100%;padding:13px;border:0;border-radius:10px;background:#3b82f6;color:#fff;font-size:15px;font-weight:600;cursor:pointer;}
                code{background:#1f2533;padding:2px 6px;border-radius:5px;font-size:12px;color:#cbd5e1;}
              </style>
            </head>
            <body>
              <div class="card">
                <h1>Add CloudStream Repository or Plugin</h1>
                <p>Paste a CloudStream 3 repository link (<code>repo.json</code>, <code>plugins.json</code>, or <code>cloudstreamrepo://...</code>) or a direct <code>.cs3</code> plugin URL to install on your TV.</p>
                $banner
                <form method="POST" action="/install">
                  <input type="text" name="pin" inputmode="numeric" maxlength="6" placeholder="PIN shown on the TV" required />
                  <input type="text" name="url" placeholder="https://example.com/repo.json or cloudstreamrepo://..." required autofocus />
                  <button type="submit">Add to TV</button>
                </form>
              </div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun localLanIp(): String? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            return ip
                        }
                    }
                }
            }
            null
        }.getOrNull()
    }
}
