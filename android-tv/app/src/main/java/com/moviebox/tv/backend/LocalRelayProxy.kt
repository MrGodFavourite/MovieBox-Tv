package com.moviebox.tv.backend

import android.util.Base64
import com.moviebox.tv.backend.providers.CastleProvider
import com.moviebox.tv.backend.providers.MovieBoxProvider
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Localhost HTTP relay proxy for header-protected streams (AniFam HLS, MovieBox H5/DASH/MP4, CloudStream, etc.).
 * Rewrites HLS (.m3u8) and DASH (.mpd) manifests so variant playlists, keys, and media segments
 * all route through the proxy with the required upstream headers intact, and automatically retries
 * MovieBox H5 CDN 403 responses with the alternate Referer (matching H5ProxyWorker).
 */
class LocalRelayProxy {
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var executor: ExecutorService? = null
    private val running = AtomicBoolean(false)

    @Volatile
    private var listenPort: Int = 0
    @Volatile
    private var targetUrl: String = ""
    @Volatile
    private var targetHost: String = ""
    @Volatile
    private var targetHeaders: List<Pair<String, String>> = emptyList()

    companion object {
        private val HLS_URI_ATTR_RE = Regex("""URI="([^"]+)"""")
        private val MPD_BASE_URL_RE = Regex("""<BaseURL([^>]*)>([^<]+)</BaseURL>""", RegexOption.IGNORE_CASE)
        private val MPD_OPEN_TAG_RE = Regex("""<MPD\b[^>]*>""", RegexOption.IGNORE_CASE)
        private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
    }

    @Volatile
    private var targetType: String? = null

    fun start(url: String, headers: List<Pair<String, String>>, type: String? = null): String? {
        stop()
        targetType = type
        targetUrl = url
        targetHost = url.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        targetHeaders = headers
        return runCatching {
            val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            listenPort = ss.localPort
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
                type == "m3u8" || url.contains(".m3u8", true) -> "stream.m3u8"
                type == "mpd" || url.contains(".mpd", true) -> "stream.mpd"
                url.contains(".mkv", true) -> "video.mkv"
                else -> "video.mp4"
            }
            "http://127.0.0.1:${ss.localPort}/$ext"
        }.getOrNull()
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun dec(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    private fun b64UrlEncode(s: String): String {
        val bytes = s.toByteArray(Charsets.UTF_8)
        return try {
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        } catch (_: Throwable) {
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }

    private fun b64UrlDecode(s: String): String? {
        return runCatching {
            val bytes = try {
                Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP)
            } catch (_: Throwable) {
                java.util.Base64.getUrlDecoder().decode(s)
            }
            String(bytes, Charsets.UTF_8)
        }.getOrNull()
    }

    private fun proxyUrlFor(upstreamUrl: String): String =
        "http://127.0.0.1:$listenPort/proxy?url=${enc(upstreamUrl)}"

    private fun dashBaseUrlFor(upstreamDirUrl: String): String {
        val normalized = if (upstreamDirUrl.endsWith("/")) upstreamDirUrl else "$upstreamDirUrl/"
        return "http://127.0.0.1:$listenPort/dash/${b64UrlEncode(normalized)}/"
    }

    private fun resolveUpstreamUrl(requestTarget: String): String? {
        val path = requestTarget.substringBefore('?')
        val query = requestTarget.substringAfter('?', "")

        if (path == "/proxy") {
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq > 0 && pair.substring(0, eq) == "url") {
                    val decoded = dec(pair.substring(eq + 1)).trim()
                    if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                        return decoded
                    }
                }
            }
            return targetUrl
        }

        if (path.startsWith("/dash/")) {
            val rest = path.removePrefix("/dash/")
            val slash = rest.indexOf('/')
            if (slash > 0) {
                val encodedBase = rest.substring(0, slash)
                val relPath = rest.substring(slash + 1)
                val baseStr = b64UrlDecode(encodedBase) ?: return null
                val baseHttp = baseStr.toHttpUrlOrNull() ?: return null
                val relWithQuery = if (query.isNotEmpty()) "$relPath?$query" else relPath
                return baseHttp.resolve(relWithQuery)?.toString()
            }
        }

        if (path == "/" || path.endsWith(".m3u8", true) || path.endsWith(".mpd", true) ||
            path == "/video.mp4" || path == "/video.mkv"
        ) {
            return targetUrl
        }

        val baseHttp = targetUrl.toHttpUrlOrNull() ?: return targetUrl
        val rel = requestTarget.trimStart('/')
        return baseHttp.resolve(rel)?.toString() ?: targetUrl
    }

    private fun shouldSendSensitiveHeader(upstreamHost: String): Boolean {
        if (targetHost.isEmpty() || upstreamHost.isEmpty()) return true
        val u = upstreamHost.lowercase()
        return u == targetHost || u.endsWith(".$targetHost") || targetHost.endsWith(".$u")
    }

    private fun isHlsManifest(url: String, contentType: String): Boolean {
        val u = url.substringBefore('?').lowercase()
        val ct = contentType.lowercase()
        return u.endsWith(".m3u8") || ct.contains("mpegurl") || ct.contains("m3u8")
    }

    private fun isDashManifest(url: String, contentType: String): Boolean {
        val u = url.substringBefore('?').lowercase()
        val ct = contentType.lowercase()
        return u.endsWith(".mpd") || ct.contains("dash+xml")
    }

    private fun rewriteHlsManifest(body: String, baseUrl: HttpUrl): String {
        val lines = body.lines()
        val out = StringBuilder(body.length + 256)
        for (i in lines.indices) {
            val line = lines[i]
            val trimmed = line.trim()
            val rewritten = when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> {
                    if (trimmed.contains("URI=\"")) {
                        HLS_URI_ATTR_RE.replace(line) { m ->
                            val rawUri = m.groupValues[1]
                            val resolved = baseUrl.resolve(rawUri)?.toString()
                            if (resolved != null) "URI=\"${proxyUrlFor(resolved)}\"" else m.value
                        }
                    } else {
                        line
                    }
                }
                else -> {
                    val resolved = baseUrl.resolve(trimmed)?.toString()
                    if (resolved != null) proxyUrlFor(resolved) else line
                }
            }
            out.append(rewritten)
            if (i < lines.lastIndex) out.append('\n')
        }
        return out.toString()
    }

    private fun dirUrlOf(url: HttpUrl): String {
        val full = url.toString().substringBefore('?').substringBefore('#')
        val lastSlash = full.lastIndexOf('/')
        return if (lastSlash > "https://".length) full.substring(0, lastSlash + 1) else "$full/"
    }

    private fun rewriteDashManifest(body: String, baseUrl: HttpUrl): String {
        var hasBaseUrl = false
        val replaced = MPD_BASE_URL_RE.replace(body) { m ->
            hasBaseUrl = true
            val attrs = m.groupValues[1]
            val rawBase = m.groupValues[2].trim()
            val resolved = baseUrl.resolve(rawBase)?.toString() ?: rawBase
            val dirUrl = if (resolved.endsWith("/")) resolved else {
                resolved.toHttpUrlOrNull()?.let { dirUrlOf(it) } ?: resolved
            }
            "<BaseURL$attrs>${dashBaseUrlFor(dirUrl)}</BaseURL>"
        }
        if (hasBaseUrl) return replaced
        val injectedBase = "<BaseURL>${dashBaseUrlFor(dirUrlOf(baseUrl))}</BaseURL>"
        val openMatch = MPD_OPEN_TAG_RE.find(replaced) ?: return replaced
        return replaced.substring(0, openMatch.range.last + 1) +
            "\n  $injectedBase" +
            replaced.substring(openMatch.range.last + 1)
    }

    private fun buildUpstreamRequest(
        upstreamUrl: String,
        method: String,
        sendSensitive: Boolean,
        rangeHeader: String?,
        refererOverride: String? = null
    ): Request {
        val reqBuilder = Request.Builder().url(upstreamUrl)
        if (method == "HEAD") reqBuilder.head() else reqBuilder.get()
        for ((k, v) in targetHeaders) {
            if (k.equals("X-Subtitle-Url", true)) continue
            if ((k.equals("Cookie", true) || k.equals("Authorization", true)) && !sendSensitive) continue
            if (refererOverride != null && k.equals("Referer", true)) continue
            reqBuilder.header(k, v)
        }
        if (refererOverride != null) {
            reqBuilder.header("Referer", refererOverride)
        }
        if (!rangeHeader.isNullOrBlank()) {
            reqBuilder.header("Range", rangeHeader)
        }
        return reqBuilder.build()
    }

    private fun executeUpstreamWithFallback(
        upstreamUrl: String,
        method: String,
        sendSensitive: Boolean,
        rangeHeader: String?
    ): Response {
        val firstResp = NetworkModule.sharedClient.newCall(
            buildUpstreamRequest(upstreamUrl, method, sendSensitive, rangeHeader)
        ).execute()
        if (firstResp.code == 403 || firstResp.code == 401) {
            val currentRef = targetHeaders.firstOrNull { it.first.equals("Referer", true) }?.second.orEmpty()
            val altRef = when {
                currentRef.contains("123movienow.cc", true) -> MovieBoxProvider.H5_WEB_REFERER_ROOT
                currentRef.contains("h5.aoneroom.com", true) -> MovieBoxProvider.H5_CDN_PRIMARY_REFERER
                else -> null
            }
            if (altRef != null) {
                firstResp.close()
                return NetworkModule.sharedClient.newCall(
                    buildUpstreamRequest(upstreamUrl, method, sendSensitive, rangeHeader, refererOverride = altRef)
                ).execute()
            }
        }
        return firstResp
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 30_000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                val requestTarget = parts.getOrNull(1) ?: "/"
                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(":").trim()
                    }
                }

                val upstreamUrl = resolveUpstreamUrl(requestTarget) ?: return
                val upstreamParsed = upstreamUrl.toHttpUrlOrNull() ?: return

                val inMemPlaylist = CastleProvider.getInMemoryPlaylist(upstreamUrl)
                if (inMemPlaylist != null) {
                    val out = sock.getOutputStream()
                    val rewrittenBytes = if (method != "HEAD") {
                        rewriteHlsManifest(String(inMemPlaylist, Charsets.UTF_8), upstreamParsed).toByteArray(Charsets.UTF_8)
                    } else {
                        ByteArray(0)
                    }
                    val contentLen = if (method != "HEAD") rewrittenBytes.size else inMemPlaylist.size
                    val header = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: application/vnd.apple.mpegurl\r\n")
                        append("Content-Length: $contentLen\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(header.toByteArray(Charsets.ISO_8859_1))
                    if (method != "HEAD") out.write(rewrittenBytes)
                    out.flush()
                    return
                }

                val sendSensitive = shouldSendSensitiveHeader(upstreamParsed.host)

                executeUpstreamWithFallback(upstreamUrl, method, sendSensitive, rangeHeader).use { resp ->
                    val out = sock.getOutputStream()
                    val contentType = resp.header("Content-Type") ?: "application/octet-stream"
                    val finalUrl = resp.request.url
                    val isMain = upstreamUrl == targetUrl
                    val isHls = resp.isSuccessful &&
                        ((isMain && targetType == "m3u8") || isHlsManifest(finalUrl.toString(), contentType))
                    val isDash = resp.isSuccessful && !isHls &&
                        ((isMain && targetType == "mpd") || isDashManifest(finalUrl.toString(), contentType))

                    if ((isHls || isDash) && method != "HEAD") {
                        val rawBytes = resp.body?.bytes() ?: ByteArray(0)
                        val bodyText = if (rawBytes.size <= MAX_MANIFEST_BYTES) {
                            String(rawBytes, Charsets.UTF_8)
                        } else {
                            null
                        }
                        val rewrittenBytes = if (bodyText != null) {
                            val rewritten = if (isHls) {
                                rewriteHlsManifest(bodyText, finalUrl)
                            } else {
                                rewriteDashManifest(bodyText, finalUrl)
                            }
                            rewritten.toByteArray(Charsets.UTF_8)
                        } else {
                            rawBytes
                        }
                        val ct = if (isHls) "application/vnd.apple.mpegurl" else "application/dash+xml"
                        val header = buildString {
                            append("HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n")
                            append("Content-Type: $ct\r\n")
                            append("Content-Length: ${rewrittenBytes.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(header.toByteArray(Charsets.ISO_8859_1))
                        out.write(rewrittenBytes)
                        out.flush()
                        return
                    }

                    val statusLine = "HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n"
                    val sb = StringBuilder(statusLine)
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
