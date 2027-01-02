package com.moviebox.tv.backend.providers

import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.MetadataParser
import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderSeason
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.net.InetAddress
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 4KHDHub + HubCloud/HubDrive/GreenMotors/PixelDrain provider matching the Rust reference
 * (`client.rs`, `hubcloud.rs`, `parser.rs`):
 * - Multi-host pool failover (`4khdhub.lol` first) + canonical redirected origin tracking + 60s page cache
 * - Release grouping by normalized filename with up to 12 mirrors per release
 * - Full HubCloud / HubDrive / GreenMotors / Watch Online / PixelDrain (`.dev` + `.com`) extraction
 * - 6s capped 8KB preflight probe with `Referer`, `?link=` unwrap, archive/HTML/XML/JSON sniffing,
 *   and seekable (`HTTP 206`) + score-0 mirror prioritization
 */
class FourKHdHubProvider : BackendProvider {
    override val label: String = "4KHDHub"
    override val key: String = "fourkhdhub"

    companion object {
        val HOSTS = listOf(
            "https://4khdhub.lol",
            "https://4khdhub.fans",
            "https://4khdhub.dad",
            "https://4khdhub.one",
            "https://4khdhub.store"
        )
        private const val UA = NetworkModule.CHROME_UA
        private const val PAGE_CACHE_TTL_MS = 60_000L
        private const val MAX_HTML_BYTES = 8 * 1024 * 1024
        private const val MAX_PROBE_BYTES = 8192
        private const val MIRROR_RESOLVE_TIMEOUT_MS = 12_000L
        private const val PREFLIGHT_TIMEOUT_MS = 6_000L

        private val SE_EP_REGEX = Regex("""(?i)\bS0*(\d{1,2})\s*[-._ ]?\s*E0*(\d{1,3})\b""")
        private val SEASON_ONLY_REGEX = Regex("""(?i)\b(?:Season|S)\s*0*(\d{1,2})\b""")
        private val EP_ONLY_REGEX = Regex("""(?i)\b(?:Episode|Ep|E)\s*0*(\d{1,3})\b""")
        private val JS_URL_REGEX = Regex("""(?:var\s+url|window\.location(?:\.href)?)\s*=\s*['"](https?://[^'"]+)['"]""")
        private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

        private const val SEL_DOWNLOAD =
            "a#download, a.btn-primary, a.btn-success, a.btn[href*='/download/'], a[href*='/download/'], a[href*='gamerxyt.com'], a[href*='hubcloud.php']"

        private val GENRES = setOf(
            "action", "adventure", "animation", "comedy", "crime", "documentary",
            "drama", "family", "fantasy", "history", "horror", "music", "mystery",
            "romance", "science fiction", "sci-fi", "thriller", "war", "western"
        )

        private val ARCHIVE_EXTS = listOf(
            ".zip", ".rar", ".7z", ".tar", ".tar.gz", ".tgz", ".gz", ".iso"
        )

        private val NOISE_ASSET_EXTS = listOf(
            ".css", ".js", ".png", ".jpg", ".jpeg", ".gif", ".svg", ".ico",
            ".woff", ".woff2", ".zip", ".rar", ".7z", ".tar", ".gz", ".apk", ".exe"
        )

        private val PLAYBACK_BLOCKED_EXTS = listOf(
            ".zip", ".rar", ".7z", ".tar", ".gz", ".iso", ".apk", ".exe", ".css", ".js"
        )

        private val NOISE_RESOLVER_HOSTS = listOf(
            "fonts.googleapis.com",
            "use.fontawesome.com",
            "cdn.jsdelivr.net",
            "one.one.one.one",
            "snvhost.com",
            "tinyurl.com",
            "gamerxyt.com",
            "hdhub4u.",
            "t.me"
        )

        private val NON_MEDIA_CONTENT_TYPES = listOf(
            "text/html",
            "text/plain",
            "application/zip",
            "application/x-zip",
            "application/x-rar",
            "application/x-7z-compressed",
            "application/json",
            "application/xml",
            "text/xml"
        )

        private val EXPIRED_BODY_PATTERNS = listOf(
            "failed to extract link",
            "token expired",
            "file not found",
            "404 not found",
            "link has expired",
            "expired",
            "access denied",
            "downloadquotaexceeded",
            "download quota",
            "generate link again",
            "notentitled",
            "enable r2"
        )

        private val PIXELDRAIN_PREFIXES = listOf(
            "https://pixeldrain.dev/u/",
            "https://pixeldrain.com/u/",
            "https://pixeldrain.dev/api/file/",
            "https://pixeldrain.com/api/file/"
        )

        internal fun hostMatchesBrand(host: String, brand: String): Boolean {
            val clean = host.trim().trimEnd('.').lowercase(Locale.US)
            if (clean.isEmpty() || clean == "localhost" || clean.endsWith(".local")) return false
            if (IPV4_LITERAL.matches(clean) || clean.contains(':')) return false
            val parts = clean.split('.')
            return parts.size >= 2 && parts[parts.size - 2] == brand
        }

        internal fun decodeBase64(input: String, urlSafe: Boolean = false): ByteArray? {
            val cleaned = input.trim()
            if (cleaned.isEmpty()) return null
            val androidDecoded = runCatching {
                val flags = if (urlSafe) {
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
                } else {
                    android.util.Base64.DEFAULT
                }
                android.util.Base64.decode(cleaned, flags)
            }.getOrNull()
            if (androidDecoded != null) return androidDecoded

            return runCatching {
                val pad = (4 - cleaned.length % 4) % 4
                val padded = cleaned + "=".repeat(pad)
                if (urlSafe) java.util.Base64.getUrlDecoder().decode(padded)
                else java.util.Base64.getDecoder().decode(padded)
            }.getOrNull()
        }

        internal fun rot13(input: String): String {
            val sb = StringBuilder(input.length)
            for (c in input) {
                sb.append(
                    when (c) {
                        in 'a'..'m', in 'A'..'M' -> (c.code + 13).toChar()
                        in 'n'..'z', in 'N'..'Z' -> (c.code - 13).toChar()
                        else -> c
                    }
                )
            }
            return sb.toString()
        }

        internal fun extractGreenMotorsPayload(html: String): String? {
            val needle = "s("
            var searchIdx = 0
            while (true) {
                val pos = html.indexOf(needle, searchIdx)
                if (pos < 0) return null
                val absPos = pos + needle.length
                val rest = html.substring(absPos).trimStart()
                val afterKey = when {
                    rest.startsWith("'o'") -> rest.substring(3)
                    rest.startsWith("\"o\"") -> rest.substring(3)
                    else -> {
                        searchIdx = absPos
                        continue
                    }
                }
                val afterComma = afterKey.trimStart().let {
                    if (it.startsWith(",")) it.substring(1) else null
                }
                if (afterComma == null) {
                    searchIdx = absPos
                    continue
                }
                val trimmed = afterComma.trimStart()
                val quote = trimmed.firstOrNull()
                if (quote != '\'' && quote != '"') {
                    searchIdx = absPos
                    continue
                }
                val payloadSlice = trimmed.substring(1)
                val end = payloadSlice.indexOf(quote)
                if (end >= 0) return payloadSlice.substring(0, end)
                searchIdx = absPos
            }
        }

        internal fun decodeGreenMotorsPayload(payload: String): String? {
            val step1 = decodeBase64(payload)?.toString(Charsets.UTF_8) ?: return null
            val step2 = decodeBase64(step1)?.toString(Charsets.UTF_8) ?: return null
            val step3 = rot13(step2)
            val step4 = decodeBase64(step3)?.toString(Charsets.UTF_8) ?: return null
            val json = runCatching { JSONObject(step4) }.getOrNull() ?: return null
            val targetB64 = json.optString("o", "").trim().takeIf { it.isNotEmpty() } ?: return null
            return decodeBase64(targetB64)?.toString(Charsets.UTF_8)?.trim()
                ?.takeIf { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
        }

        internal fun unwrapWatchOnlineUrl(raw: String): String? {
            val parsed = raw.toHttpUrlOrNull() ?: return null
            val host = parsed.host.lowercase(Locale.US)
            val isWrapper = host == "pages.dev" ||
                host.endsWith(".pages.dev") ||
                (hostMatchesBrand(host, "hubcloud") && parsed.encodedPath.contains("/play4u", ignoreCase = true))
            if (!isWrapper) return null
            val b64 = parsed.queryParameter("u")?.trim()?.trimEnd('=') ?: return null
            val decoded = (decodeBase64(b64, urlSafe = false) ?: decodeBase64(b64, urlSafe = true))
                ?.toString(Charsets.UTF_8)
                ?.trim()
                ?: return null
            return decoded.takeIf { it.startsWith("https://", ignoreCase = true) }
        }

        internal fun pixeldrainApiUrl(raw: String): String? {
            val parsed = raw.toHttpUrlOrNull() ?: return null
            val host = parsed.host.lowercase(Locale.US)
            if (!hostMatchesBrand(host, "pixeldrain")) return null
            val path = parsed.encodedPath
            val id = when {
                path.startsWith("/u/") -> path.removePrefix("/u/").trim('/')
                path.startsWith("/api/file/") -> path.removePrefix("/api/file/").trim('/')
                else -> return null
            }
            if (id.isEmpty() || !id.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
            return "https://$host/api/file/$id?download"
        }

        internal fun extractScriptPixeldrainUrls(html: String): List<String> {
            val urls = mutableListOf<String>()
            for (prefix in PIXELDRAIN_PREFIXES) {
                var idx = 0
                while (true) {
                    val pos = html.indexOf(prefix, idx, ignoreCase = true)
                    if (pos < 0) break
                    var end = pos + prefix.length
                    while (end < html.length) {
                        val c = html[end]
                        if (c == '"' || c == '\'' || c.isWhitespace() || c == '<' || c == '\\') break
                        end++
                    }
                    val candidate = html.substring(pos, end)
                    val apiUrl = pixeldrainApiUrl(candidate)
                    if (apiUrl != null && apiUrl !in urls) {
                        urls.add(apiUrl)
                    }
                    idx = end.coerceAtLeast(pos + 1)
                }
            }
            return urls
        }

        internal fun normalizePlaybackUrl(raw: String): String? {
            raw.toHttpUrlOrNull()?.let { return it.toString() }
            val schemeIdx = raw.indexOf("://")
            if (schemeIdx < 0) return null
            val afterScheme = raw.substring(schemeIdx + 3)
            val hostEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
                if (it < 0) afterScheme.length else it
            }
            val host = afterScheme.substring(0, hostEnd)
            if (host.isEmpty() || host.contains(' ')) return null
            val schemeHost = raw.substring(0, schemeIdx + 3 + hostEnd)
            val rest = afterScheme.substring(hostEnd)
            val qIdx = rest.indexOfAny(charArrayOf('?', '#'))
            val pathPart = if (qIdx >= 0) rest.substring(0, qIdx) else rest
            val queryFrag = if (qIdx >= 0) rest.substring(qIdx) else ""
            val encodedPath = pathPart.split('/').joinToString("/") { seg ->
                seg.split(':').joinToString(":") { sub ->
                    percentEncodeSegment(sub)
                }
            }
            return "$schemeHost$encodedPath$queryFrag".toHttpUrlOrNull()?.toString()
        }

        private fun percentEncodeSegment(s: String): String {
            val sb = StringBuilder(s.length)
            for (b in s.toByteArray(Charsets.UTF_8)) {
                val v = b.toInt() and 0xFF
                val c = v.toChar()
                if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == '~') {
                    sb.append(c)
                } else {
                    sb.append('%')
                    sb.append("0123456789ABCDEF"[v ushr 4])
                    sb.append("0123456789ABCDEF"[v and 0x0F])
                }
            }
            return sb.toString()
        }

        private fun isPublicIpLiteral(host: String): Boolean {
            if (!IPV4_LITERAL.matches(host) && !host.contains(':')) return true
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
            return NetworkModule.isPublicAddress(addr)
        }

        internal fun validatePlaybackUrl(raw: String): String? {
            val normalized = normalizePlaybackUrl(raw) ?: return null
            val parsed = normalized.toHttpUrlOrNull() ?: return null
            if (!parsed.scheme.equals("https", ignoreCase = true)) return null
            val host = parsed.host.trimEnd('.').lowercase(Locale.US)
            val path = parsed.encodedPath.lowercase(Locale.US)
            if (host.isEmpty() ||
                host == "localhost" ||
                host.endsWith(".localhost") ||
                host.endsWith(".local") ||
                host.endsWith(".internal") ||
                !isPublicIpLiteral(host) ||
                PLAYBACK_BLOCKED_EXTS.any { path.endsWith(it) } ||
                path.contains("login.php") ||
                path.contains("logout") ||
                host.contains("greenmotors.") ||
                host.contains("greenmountmotors.")
            ) {
                return null
            }
            return parsed.toString()
        }

        internal fun isNoiseResolverLink(raw: String, label: String): Boolean {
            val parsed = raw.toHttpUrlOrNull() ?: return true
            val host = parsed.host.trimEnd('.').lowercase(Locale.US)
            val path = parsed.encodedPath.lowercase(Locale.US)
            if (NOISE_ASSET_EXTS.any { path.endsWith(it) }) return true
            if (path == "/" || path.isEmpty()) return true
            val cleanLbl = label.trim().lowercase(Locale.US)
            if (cleanLbl in setOf("login", "vpn", "idm", "ida") ||
                cleanLbl.contains("watch tutorial") ||
                cleanLbl.contains("telegram") ||
                cleanLbl.contains("tbox")
            ) {
                return true
            }
            if (NOISE_RESOLVER_HOSTS.any { bad ->
                    host == bad || host.endsWith(".$bad") || host.startsWith(bad)
                }
            ) {
                return true
            }
            return (host.contains("google.com") && path.startsWith("/search")) ||
                path.contains("/drive/admin") ||
                path.contains("/drive/zd/") ||
                path.contains("/tg/go") ||
                path.contains("/play4u")
        }

        internal fun isArchive(value: String): Boolean {
            val lower = value.trim().lowercase(Locale.US)
            val pathPart = lower.substringBefore('?').substringBefore('#')
            val spaced = lower.replace('.', ' ').replace('_', ' ').replace('-', ' ')
            return ARCHIVE_EXTS.any { pathPart.endsWith(it) } ||
                spaced.contains("complete season") ||
                spaced.contains("season pack")
        }

        internal fun isNoiseReleaseMirror(href: String, label: String): Boolean {
            if (isArchive(href)) return true
            val lowerLabel = label.lowercase(Locale.US)
            if (lowerLabel.contains("how to download") ||
                lowerLabel.contains("watch tutorial") ||
                lowerLabel.contains("telegram") ||
                lowerLabel.contains("trailer")
            ) {
                return true
            }
            val parsed = href.toHttpUrlOrNull() ?: return true
            val host = parsed.host.trimEnd('.').lowercase(Locale.US)
            val path = parsed.encodedPath.lowercase(Locale.US)
            return host == "t.me" ||
                host.endsWith(".t.me") ||
                host.contains("telegram.") ||
                path.contains("/tg/") ||
                path.contains("/drive/zd/")
        }

        internal fun scoreCandidate(url: String, label: String): Int {
            val value = "$url $label".lowercase(Locale.US)
            return when {
                value.contains("pixel.hubcloud.") ||
                    value.contains("googleusercontent.com") ||
                    value.contains("googlevideo.com") ||
                    value.contains("cloudflarestorage.com") ||
                    value.contains("r2.cloudflarestorage.com") ||
                    value.contains("fsl server") ||
                    value.contains("10gbps") ||
                    value.contains("r2.dev") ||
                    value.contains("watch online") -> 0
                value.contains("storage.googleapis.com") ||
                    value.contains("hubcloud.cx/re/") ||
                    value.contains("hubcloud.fans/re/") -> 1
                value.contains("pixeldrain.com") ||
                    value.contains("pixeldrain.dev") ||
                    value.contains("pixeldrain") -> 2
                value.contains("testzip.php") ||
                    value.contains("vcloud.php") ||
                    value.contains("drive.php") ||
                    value.contains("gpdl.") -> 3
                else -> 4
            }
        }

        internal fun stripTrailingYear(value: String): String {
            val trimmed = value.trim()
            if (trimmed.length < 6) return trimmed
            val start = trimmed.length - 6
            if (trimmed[start] == '(' &&
                trimmed[trimmed.length - 1] == ')' &&
                trimmed.substring(start + 1, trimmed.length - 1).all { it in '0'..'9' }
            ) {
                return trimmed.substring(0, start).trimEnd()
            }
            return trimmed
        }

        internal fun sniffNonMediaPayload(bytes: ByteArray, len: Int): String? {
            if (len >= 4) {
                if (bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
                    ((bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) ||
                        (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte()))
                ) {
                    return "ZIP archive"
                }
                if (bytes[0] == 0x52.toByte() && bytes[1] == 0x61.toByte() &&
                    bytes[2] == 0x72.toByte() && bytes[3] == 0x21.toByte()
                ) {
                    return "RAR archive"
                }
                if (len >= 6 &&
                    bytes[0] == 0x37.toByte() && bytes[1] == 0x7A.toByte() &&
                    bytes[2] == 0xBC.toByte() && bytes[3] == 0xAF.toByte() &&
                    bytes[4] == 0x27.toByte() && bytes[5] == 0x1C.toByte()
                ) {
                    return "7z archive"
                }
            }
            val sampleLen = minOf(len, 512)
            val trimmed = String(bytes, 0, sampleLen, Charsets.UTF_8).trimStart().lowercase(Locale.US)
            return when {
                trimmed.startsWith("<!doctype") || trimmed.startsWith("<html") || trimmed.startsWith("<head") -> "HTML"
                trimmed.startsWith("<?xml") || trimmed.startsWith("<error") -> "XML error"
                trimmed.startsWith("{\"error\"") -> "JSON error"
                else -> null
            }
        }

        internal fun isNonMediaContentType(contentType: String): Boolean {
            val lower = contentType.lowercase(Locale.US)
            return NON_MEDIA_CONTENT_TYPES.any { lower.contains(it) }
        }

        internal fun bodyReportsExpired(bodyLower: String): Boolean =
            EXPIRED_BODY_PATTERNS.any { bodyLower.contains(it) }
    }

    private data class CachedPage(val finalUrl: String, val html: String, val fetchedAtMs: Long)
    private data class MirrorEntry(val label: String, val url: String)
    private data class ResolvedCandidate(val url: String, val label: String, val score: Int)
    private data class PreflightHit(val seekable: Boolean, val score: Int, val url: String, val label: String)

    private val activeBaseIdx = AtomicInteger(0)

    @Volatile
    private var canonicalBase: String? = null

    private val pageCache = ConcurrentHashMap<String, CachedPage>()
    private val releaseMirrors = ConcurrentHashMap<String, List<MirrorEntry>>()

    private val probeClient = NetworkModule.sharedClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(PREFLIGHT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val resolveClient = NetworkModule.sharedClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(MIRROR_RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private fun activeBaseUrl(): String {
        canonicalBase?.let { return it }
        val idx = Math.floorMod(activeBaseIdx.get(), HOSTS.size)
        return HOSTS[idx]
    }

    private fun isProviderHost(host: String): Boolean {
        val h = host.lowercase(Locale.US)
        if (HOSTS.any { it.toHttpUrlOrNull()?.host?.equals(h, ignoreCase = true) == true }) return true
        val canonHost = canonicalBase?.toHttpUrlOrNull()?.host
        if (canonHost != null && canonHost.equals(h, ignoreCase = true)) return true
        return h.contains("4khdhub")
    }

    private fun readCappedString(body: okhttp3.ResponseBody?, maxBytes: Int): String? {
        if (body == null) return null
        val stream = body.byteStream()
        val buf = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toString("UTF-8").takeIf { it.isNotBlank() }
    }

    private fun fetchExternalHtml(url: String, referer: String? = null): Pair<String, String>? {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
        if (!referer.isNullOrBlank()) reqBuilder.header("Referer", referer)
        return runCatching {
            resolveClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val finalUrl = resp.request.url.toString()
                val html = readCappedString(resp.body, MAX_HTML_BYTES) ?: return@use null
                finalUrl to html
            }
        }.getOrNull()
    }

    private fun fetchProviderHtml(pathOrUrl: String, useCache: Boolean = false): Pair<String, String>? {
        val relPath = if (pathOrUrl.startsWith("http", ignoreCase = true)) {
            val parsed = pathOrUrl.toHttpUrlOrNull() ?: return null
            if (!isProviderHost(parsed.host)) {
                return fetchExternalHtml(pathOrUrl)
            }
            parsed.encodedPath + (parsed.encodedQuery?.let { "?$it" } ?: "")
        } else {
            if (pathOrUrl.startsWith("/")) pathOrUrl else "/$pathOrUrl"
        }

        val now = System.currentTimeMillis()
        if (useCache) {
            pageCache[relPath]?.let { cached ->
                if (now - cached.fetchedAtMs < PAGE_CACHE_TTL_MS) {
                    return cached.finalUrl to cached.html
                }
            }
        }

        val startIdx = Math.floorMod(activeBaseIdx.get(), HOSTS.size)
        for (i in HOSTS.indices) {
            val idx = (startIdx + i) % HOSTS.size
            val base = if (i == 0) activeBaseUrl() else HOSTS[idx]
            val targetUrl = "${base.trimEnd('/')}$relPath"
            val req = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()

            val attempt = runCatching {
                NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                    val code = resp.code
                    if (resp.isSuccessful) {
                        val finalHttpUrl = resp.request.url
                        val html = readCappedString(resp.body, MAX_HTML_BYTES)
                        if (html != null) {
                            if (finalHttpUrl.isHttps) {
                                val portSuffix = if (finalHttpUrl.port != 443) ":${finalHttpUrl.port}" else ""
                                canonicalBase = "https://${finalHttpUrl.host}$portSuffix"
                            }
                            activeBaseIdx.set(idx)
                            return@use Triple(true, finalHttpUrl.toString(), html)
                        }
                    }
                    val retryable = code == 403 || code == 429 || code >= 500
                    Triple(false, if (retryable) "retry" else "stop", "")
                }
            }.getOrElse {
                Triple(false, "retry", "")
            }

            if (attempt.first) {
                val pair = attempt.second to attempt.third
                if (useCache) {
                    if (pageCache.size > 32) pageCache.clear()
                    pageCache[relPath] = CachedPage(pair.first, pair.second, now)
                }
                return pair
            }
            if (attempt.second == "retry") {
                if (i == 0) canonicalBase = null
                activeBaseIdx.set((idx + 1) % HOSTS.size)
            } else {
                break
            }
        }
        return null
    }

    private fun parseCards(html: String, baseUrl: String): List<ProviderCatalogItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val baseHost = baseUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.US)
        val out = mutableListOf<ProviderCatalogItem>()
        val seen = HashSet<String>()
        val primaryCards = doc.select("a.movie-card[href]")
        val anchors = if (primaryCards.isNotEmpty()) primaryCards else doc.select("article a[href], .movie-card a[href]")
        for (a in anchors) {
            val href = a.absUrl("href").trim()
            if (href.isEmpty() || href.contains("/page/") || href.contains("/category/")) continue
            val parsedHref = href.toHttpUrlOrNull() ?: continue
            if (baseHost != null && !parsedHref.host.equals(baseHost, ignoreCase = true)) continue
            val relId = parsedHref.encodedPath
            if (relId.isBlank()) continue
            if (!seen.add(relId)) continue
            val img = a.selectFirst("img")
            val title = a.selectFirst(".movie-card-title, h2, h3")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: a.attr("title").ifBlank { img?.attr("alt").orEmpty() }.ifBlank { a.text() }.trim()
            if (title.length < 2) continue
            val metaText = a.selectFirst(".movie-card-meta")?.text()?.trim().orEmpty()
            val poster = img?.absUrl("data-src").orEmpty().ifBlank { img?.absUrl("src").orEmpty() }
            val isSeries = relId.contains("-series-", true) ||
                title.contains("season", true) ||
                metaText.contains("season", true)
            val year = MetadataParser.extractYear(metaText).ifBlank { MetadataParser.extractYear(title) }
            out.add(
                ProviderCatalogItem(
                    id = relId,
                    provider = label,
                    title = title,
                    year = year,
                    series = isSeries,
                    image = MetadataParser.upgradePosterUrl(poster)
                )
            )
        }
        return out
    }

    private fun parseSeasonEpisode(text: String): Pair<Int, Int>? {
        val m = SE_EP_REGEX.find(text)
        if (m != null) {
            val s = m.groupValues[1].toIntOrNull() ?: return null
            val e = m.groupValues[2].toIntOrNull() ?: return null
            if (s > 0 && e > 0) return s to e
        }
        val s = SEASON_ONLY_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
        val e = EP_ONLY_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
        if (s != null && e != null && s > 0 && e > 0) return s to e
        return null
    }

    private fun parseSeasonsFromDoc(doc: Document): List<ProviderSeason> {
        val map = sortedMapOf<Int, MutableSet<Int>>()
        for (item in doc.select("#episodes .episode-download-item")) {
            val title = item.selectFirst(".episode-file-title")?.text()?.trim().orEmpty()
            val se = parseSeasonEpisode(title) ?: parseSeasonEpisode(item.text())
            if (se != null) {
                map.getOrPut(se.first) { sortedSetOf() }.add(se.second)
            }
        }
        if (map.isEmpty()) {
            for (item in doc.select(".download-item")) {
                val title = item.selectFirst(".file-title")?.text()?.trim().orEmpty()
                val se = parseSeasonEpisode(title)
                if (se != null) {
                    map.getOrPut(se.first) { sortedSetOf() }.add(se.second)
                }
            }
        }
        return map.map { (s, eps) -> ProviderSeason(s, eps.toList()) }
    }

    private fun findMetadata(doc: Document, labelPrefix: String): String? {
        for (item in doc.select(".metadata-item")) {
            val lbl = item.selectFirst(".metadata-label")?.text()?.trim().orEmpty()
            if (lbl.startsWith(labelPrefix, ignoreCase = true)) {
                return item.selectFirst(".metadata-value")?.text()?.trim()?.ifBlank { null }
            }
        }
        return null
    }

    private fun normalizeFilename(value: String): String =
        value.lowercase(Locale.US).filter { it in 'a'..'z' || it in '0'..'9' }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val path = if (page <= 1) "/" else "/page/$page/"
        val (url, html) = fetchProviderHtml(path) ?: return emptyList()
        return parseCards(html, url)
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        if (enc.isEmpty()) return emptyList()
        val path = if (page <= 1) "/?s=$enc" else "/page/$page/?s=$enc"
        val (url, html) = fetchProviderHtml(path) ?: return emptyList()
        return parseCards(html, url)
    }

    override fun details(subjectId: String): ProviderDetails {
        val (url, html) = fetchProviderHtml(subjectId, useCache = true)
            ?: return ProviderDetails(id = subjectId, provider = label, title = "4KHDHub")
        val doc = Jsoup.parse(html, url)
        val rawTitle = doc.selectFirst("h1, .entry-title")?.text()?.trim().orEmpty()
            .ifBlank { doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty() }
            .ifBlank { "4KHDHub" }
        val cleanTitle = stripTrailingYear(rawTitle)
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst(".poster img, article img")?.absUrl("src")
        val desc = doc.selectFirst(".content-section p.mt-4")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
        val rating = doc.selectFirst(".imdb-score")?.text()?.trim()?.ifBlank { null }
        val genres = doc.select(".badge-outline a")
            .mapNotNull { it.text().trim().takeIf { g -> g.lowercase(Locale.US) in GENRES } }
            .distinct()
        val year = (findMetadata(doc, "Release:") ?: findMetadata(doc, "Last Air:") ?: rawTitle)
            .let { MetadataParser.extractYear(it) }.ifBlank { null }
        val parsedSeasons = parseSeasonsFromDoc(doc)
        val isSeries = subjectId.contains("-series-", true) || parsedSeasons.isNotEmpty()
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = cleanTitle,
            year = year,
            rating = rating,
            genres = genres,
            description = desc,
            image = MetadataParser.upgradePosterUrl(poster),
            series = isSeries,
            seasons = if (isSeries) parsedSeasons.ifEmpty { listOf(ProviderSeason(1, listOf(1))) } else emptyList()
        )
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val (url, html) = fetchProviderHtml(details.id, useCache = true)
            ?: return emptyList<ProviderStream>() to emptyList()
        val doc = Jsoup.parse(html, url)
        val pageAudio = findMetadata(doc, "Audios:")

        val isSeriesLookup = details.series && season > 0
        val containers = if (isSeriesLookup) {
            doc.select("#episodes .episode-download-item")
        } else {
            doc.select(".download-item")
        }
        val titleSelector = if (isSeriesLookup) ".episode-file-title" else ".file-title"

        data class GroupedRelease(
            val filename: String,
            val badgeText: String,
            val sizeBytes: Long,
            val mirrors: MutableList<MirrorEntry>
        )

        val grouped = LinkedHashMap<String, GroupedRelease>()

        for (item in containers) {
            val fileTitle = item.selectFirst(titleSelector)?.text()?.trim().orEmpty()
            if (fileTitle.isEmpty() || isArchive(fileTitle)) continue
            if (isSeriesLookup) {
                val se = parseSeasonEpisode(fileTitle)
                if (se != (season to episode)) continue
            }
            val mirrors = mutableListOf<MirrorEntry>()
            for (a in item.select("a[href]")) {
                val href = a.absUrl("href").trim()
                if (!href.startsWith("https://", ignoreCase = true) || href.contains("logout", ignoreCase = true)) {
                    continue
                }
                val btnLabel = a.text().trim().ifBlank { "Source" }
                if (isNoiseReleaseMirror(href, btnLabel)) continue
                mirrors.add(MirrorEntry(btnLabel, href))
                if (mirrors.size >= 12) break
            }
            if (mirrors.isEmpty()) continue

            val badgeText = item.select(".badge-size, .badge").joinToString(" ") { it.text().trim() }
            val sizeBytes = MetadataParser.parseSizeBytes("$badgeText $fileTitle")
            val normKey = normalizeFilename(fileTitle).ifEmpty { mirrors.first().url }
            val entry = grouped.getOrPut(normKey) {
                GroupedRelease(fileTitle, badgeText, sizeBytes, mutableListOf())
            }
            for (m in mirrors) {
                if (entry.mirrors.none { it.url == m.url }) {
                    entry.mirrors.add(m)
                }
            }
        }

        if (releaseMirrors.size > 128) releaseMirrors.clear()

        val out = mutableListOf<ProviderStream>()
        for (rel in grouped.values) {
            val primary = rel.mirrors.first()
            releaseMirrors[primary.url] = rel.mirrors.toList()
            val combined = "${rel.filename} ${rel.badgeText} ${pageAudio.orEmpty()}"
            val badges = MetadataParser.parseBadges(combined)
            val lang = badges.language ?: pageAudio?.takeIf { it.isNotBlank() }
            val mirrorSummary = if (rel.mirrors.size > 1) {
                "4KHDHub · ${primary.label} (+${rel.mirrors.size - 1})"
            } else {
                "4KHDHub · ${primary.label}"
            }
            out.add(
                ProviderStream(
                    url = primary.url,
                    server = mirrorSummary,
                    addon = "4KHDHub",
                    filename = rel.filename,
                    resolution = badges.resolution,
                    codec = badges.codec,
                    source = badges.source,
                    hdr = badges.hdr,
                    imax = badges.imax,
                    language = lang,
                    sizeBytes = rel.sizeBytes
                )
            )
        }

        // Fallback if page markup differs from standard `.download-item` cards
        if (out.isEmpty()) {
            val seen = HashSet<String>()
            for (a in doc.select("a[href]")) {
                val href = a.absUrl("href").trim()
                if (!href.startsWith("https://", ignoreCase = true) || !seen.add(href)) continue
                val host = href.toHttpUrlOrNull()?.host?.lowercase(Locale.US).orEmpty()
                val known = hostMatchesBrand(host, "hubcloud") ||
                    hostMatchesBrand(host, "hubdrive") ||
                    hostMatchesBrand(host, "greenmotors") ||
                    hostMatchesBrand(host, "greenmountmotors") ||
                    hostMatchesBrand(host, "pixeldrain")
                if (!known) continue
                val labelText = a.text().trim().ifBlank { a.parent()?.text()?.trim().orEmpty() }.take(120)
                if (isNoiseReleaseMirror(href, labelText)) continue
                val badges = MetadataParser.parseBadges("$labelText ${pageAudio.orEmpty()}")
                releaseMirrors[href] = listOf(MirrorEntry(labelText.ifBlank { "Mirror" }, href))
                out.add(
                    ProviderStream(
                        url = href,
                        server = "4KHDHub · ${labelText.ifBlank { "Mirror" }}",
                        addon = "4KHDHub",
                        filename = labelText.ifBlank { details.title },
                        resolution = badges.resolution,
                        codec = badges.codec,
                        source = badges.source,
                        hdr = badges.hdr,
                        imax = badges.imax,
                        language = badges.language ?: pageAudio,
                        sizeBytes = MetadataParser.parseSizeBytes(labelText)
                    )
                )
                if (out.size >= 24) break
            }
        }

        return out.sortedWith(
            compareByDescending<ProviderStream> { it.resolution }
                .thenByDescending { it.sizeBytes }
        ) to emptyList()
    }

    override fun resolveStream(stream: ProviderStream): ProviderStream {
        val referer = activeBaseUrl().trimEnd('/')
        val defaultHeaders = stream.headers.ifEmpty {
            listOf(
                "Referer" to referer,
                "User-Agent" to UA
            )
        }
        val lower = stream.url.lowercase(Locale.US)
        if (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.contains(".m3u8")) {
            val valid = validatePlaybackUrl(stream.url) ?: stream.url
            return stream.copy(url = valid, headers = defaultHeaders)
        }

        val mirrors = releaseMirrors[stream.url]?.takeIf { it.isNotEmpty() }
            ?: listOf(MirrorEntry(stream.server, stream.url))

        val resolved = resolveMirrors(mirrors, defaultHeaders)
            ?: throw IOException("No playable mirror found for this release. Try another release.")
        return stream.copy(
            url = resolved.url,
            server = "4KHDHub · ${resolved.label}",
            headers = defaultHeaders
        )
    }

    private fun resolveSingleMirror(mirror: MirrorEntry, depth: Int = 0): List<ResolvedCandidate> {
        if (depth > 4) return emptyList()
        val unwrapped = unwrapWatchOnlineUrl(mirror.url)
        if (unwrapped != null) {
            val valid = validatePlaybackUrl(unwrapped)
            return if (valid != null) {
                listOf(ResolvedCandidate(valid, "Watch Online", scoreCandidate(valid, "Watch Online")))
            } else {
                emptyList()
            }
        }

        val host = mirror.url.toHttpUrlOrNull()?.host?.lowercase(Locale.US).orEmpty()
        return when {
            hostMatchesBrand(host, "hubcloud") -> resolveHubCloud(mirror.url)
            hostMatchesBrand(host, "hubdrive") -> resolveHubDrive(mirror.url, depth)
            hostMatchesBrand(host, "greenmotors") || hostMatchesBrand(host, "greenmountmotors") ->
                resolveGreenMotors(mirror.url, depth)
            hostMatchesBrand(host, "pixeldrain") -> {
                val apiUrl = pixeldrainApiUrl(mirror.url) ?: return emptyList()
                listOf(ResolvedCandidate(apiUrl, "PixelDrain", scoreCandidate(apiUrl, "PixelDrain")))
            }
            else -> {
                val valid = validatePlaybackUrl(mirror.url) ?: return emptyList()
                listOf(ResolvedCandidate(valid, mirror.label.ifBlank { "Direct" }, scoreCandidate(valid, mirror.label)))
            }
        }
    }

    private fun resolveGreenMotors(driveUrl: String, depth: Int): List<ResolvedCandidate> {
        val (_, html) = fetchExternalHtml(driveUrl) ?: return emptyList()
        val payload = extractGreenMotorsPayload(html) ?: return emptyList()
        val targetUrl = decodeGreenMotorsPayload(payload) ?: return emptyList()
        val targetHost = targetUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.US).orEmpty()
        return when {
            hostMatchesBrand(targetHost, "hubcloud") -> resolveHubCloud(targetUrl)
            hostMatchesBrand(targetHost, "hubdrive") -> resolveHubDrive(targetUrl, depth + 1)
            hostMatchesBrand(targetHost, "greenmotors") || hostMatchesBrand(targetHost, "greenmountmotors") ->
                if (depth < 4) resolveGreenMotors(targetUrl, depth + 1) else emptyList()
            else -> {
                val valid = validatePlaybackUrl(targetUrl) ?: return emptyList()
                listOf(ResolvedCandidate(valid, "Direct", scoreCandidate(valid, "Direct")))
            }
        }
    }

    private fun resolveHubDrive(driveUrl: String, depth: Int): List<ResolvedCandidate> {
        val (pageUrl, html) = fetchExternalHtml(driveUrl) ?: return emptyList()
        val doc = Jsoup.parse(html, pageUrl)
        val hubCloudUrl = doc.select("a[href]").mapNotNull { a ->
            val raw = a.absUrl("href").trim()
            val parsed = raw.toHttpUrlOrNull() ?: return@mapNotNull null
            if (hostMatchesBrand(parsed.host, "hubcloud") && parsed.encodedPath.startsWith("/drive/")) {
                parsed.toString()
            } else {
                null
            }
        }.firstOrNull() ?: return emptyList()
        return resolveHubCloud(hubCloudUrl)
    }

    private fun resolveHubCloud(driveUrl: String): List<ResolvedCandidate> {
        val (page1Url, driveHtml) = fetchExternalHtml(driveUrl) ?: return emptyList()
        val driveDoc = Jsoup.parse(driveHtml, page1Url)

        val resolverUrl = driveDoc.select(SEL_DOWNLOAD)
            .mapNotNull { it.absUrl("href").trim().takeIf { h -> h.startsWith("https://", ignoreCase = true) } }
            .firstOrNull()
            ?: JS_URL_REGEX.find(driveHtml)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { it.startsWith("https://", ignoreCase = true) }
            ?: return emptyList()

        val (page2Url, resolverHtml) = fetchExternalHtml(resolverUrl, referer = page1Url) ?: return emptyList()
        val resolverDoc = Jsoup.parse(resolverHtml, page2Url)

        val candidates = mutableListOf<ResolvedCandidate>()
        for (pdUrl in extractScriptPixeldrainUrls(resolverHtml)) {
            candidates.add(ResolvedCandidate(pdUrl, "PixelDrain", scoreCandidate(pdUrl, "PixelDrain")))
        }
        for (a in resolverDoc.select("a[href]")) {
            val href = a.absUrl("href").trim()
            val labelText = a.text().trim()
            val unwrapped = unwrapWatchOnlineUrl(href)
            if (unwrapped != null) {
                val valid = validatePlaybackUrl(unwrapped)
                if (valid != null) {
                    candidates.add(ResolvedCandidate(valid, "Watch Online", scoreCandidate(valid, "Watch Online")))
                }
                continue
            }
            if (isNoiseResolverLink(href, labelText)) continue
            val valid = validatePlaybackUrl(href) ?: continue
            val finalUrl = pixeldrainApiUrl(valid) ?: valid
            val cleanLbl = labelText.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { "Direct" }
            candidates.add(ResolvedCandidate(finalUrl, cleanLbl, scoreCandidate(finalUrl, cleanLbl)))
        }

        return candidates
            .sortedBy { it.score }
            .distinctBy { it.url }
    }

    private fun resolveMirrors(mirrors: List<MirrorEntry>, headers: List<Pair<String, String>>): PreflightHit? {
        val pool = Executors.newFixedThreadPool(minOf(mirrors.size.coerceAtLeast(1), 6))
        try {
            val mirrorFutures = mirrors.take(12).map { mirror ->
                pool.submit(Callable {
                    runCatching { resolveSingleMirror(mirror) }.getOrDefault(emptyList())
                })
            }

            val allCandidates = mutableListOf<ResolvedCandidate>()
            val seen = HashSet<String>()
            for (f in mirrorFutures) {
                val list = runCatching { f.get(MIRROR_RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
                for (cand in list.take(4)) {
                    if (seen.size >= 12) break
                    if (seen.add(cand.url)) {
                        allCandidates.add(cand)
                    }
                }
            }
            if (allCandidates.isEmpty()) return null

            allCandidates.sortBy { it.score }

            val probeFutures = allCandidates.map { cand ->
                pool.submit(Callable {
                    val probed = preflightWithSeekable(cand.url, headers) ?: return@Callable null
                    val finalScore = minOf(cand.score, scoreCandidate(probed.first, cand.label))
                    PreflightHit(
                        seekable = probed.second,
                        score = finalScore,
                        url = probed.first,
                        label = cand.label
                    )
                })
            }

            val fallbacks = mutableListOf<PreflightHit>()
            for (f in probeFutures) {
                val hit = runCatching { f.get(PREFLIGHT_TIMEOUT_MS + 1000L, TimeUnit.MILLISECONDS) }.getOrNull()
                    ?: continue
                if (hit.seekable && hit.score == 0) {
                    return hit
                }
                fallbacks.add(hit)
            }

            return fallbacks.minWithOrNull(
                compareBy<PreflightHit> { !it.seekable }.thenBy { it.score }
            )
        } finally {
            pool.shutdownNow()
        }
    }

    private fun preflightWithSeekable(
        url: String,
        headers: List<Pair<String, String>>
    ): Pair<String, Boolean>? {
        val first = probeMediaResponse(url, headers) ?: return null
        return when {
            first.wrappedUrl != null -> {
                val nested = probeMediaResponse(first.wrappedUrl, headers) ?: return null
                if (nested.finalUrl != null) nested.finalUrl to nested.seekable else null
            }
            first.finalUrl != null -> first.finalUrl to first.seekable
            else -> null
        }
    }

    private data class ProbeOutcome(
        val finalUrl: String? = null,
        val seekable: Boolean = false,
        val wrappedUrl: String? = null
    )

    private fun probeMediaResponse(
        url: String,
        headers: List<Pair<String, String>>
    ): ProbeOutcome? {
        val validUrl = validatePlaybackUrl(url) ?: return null
        val rb = Request.Builder()
            .url(validUrl)
            .header("Range", "bytes=0-8191")
        for ((k, v) in headers) {
            rb.header(k, v)
        }
        return runCatching {
            probeClient.newCall(rb.build()).execute().use { resp ->
                val code = resp.code
                if (code == 401 || code == 403 || code == 404 || code == 410) {
                    return@use null
                }
                if (!resp.isSuccessful && code != 206) return@use null

                val seekable = code == 206
                val finalHttpUrl = resp.request.url
                val validatedFinal = validatePlaybackUrl(finalHttpUrl.toString()) ?: return@use null
                val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.US)

                if (isNonMediaContentType(contentType)) {
                    val bodyText = readCappedString(resp.body, 64 * 1024).orEmpty().lowercase(Locale.US)
                    if (bodyReportsExpired(bodyText)) return@use null
                    val wrapped = finalHttpUrl.queryParameter("link")?.trim()
                    if (!wrapped.isNullOrBlank() && wrapped.startsWith("https://", ignoreCase = true)) {
                        return@use ProbeOutcome(wrappedUrl = wrapped)
                    }
                    return@use null
                }

                val stream = resp.body?.byteStream() ?: return@use null
                val buf = ByteArray(MAX_PROBE_BYTES)
                var totalRead = 0
                while (totalRead < buf.size) {
                    val n = stream.read(buf, totalRead, buf.size - totalRead)
                    if (n <= 0) break
                    totalRead += n
                    if (totalRead >= 512) break
                }
                if (totalRead < 4) return@use null
                if (sniffNonMediaPayload(buf, totalRead) != null) return@use null

                ProbeOutcome(finalUrl = validatedFinal, seekable = seekable)
            }
        }.getOrNull()
    }
}
