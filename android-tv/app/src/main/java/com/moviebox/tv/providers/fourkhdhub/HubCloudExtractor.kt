package com.moviebox.tv.providers.fourkhdhub

import com.moviebox.tv.core.network.NetworkModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.Base64

/**
 * HubCloud / PixelDrain / play4u / pages.dev extractor with:
 * - Multi-hop JS unpacker (base64 -> base64 -> ROT13 -> base64 -> JSON .o -> base64)
 * - SSRF public-IP validation
 * - `Range: bytes=0-8191` mirror preflight racing + magic-byte sniffing rejecting ZIP/RAR/7z/HTML/XML/JSON
 */
object HubCloudExtractor {
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    fun rot13(input: String): String = buildString(input.length) {
        for (c in input) {
            append(
                when (c) {
                    in 'a'..'m', in 'A'..'M' -> c + 13
                    in 'n'..'z', in 'N'..'Z' -> c - 13
                    else -> c
                }
            )
        }
    }

    /** Multi-hop HubCloud unpacker: base64 -> base64 -> ROT13 -> base64 -> JSON .o -> base64. */
    fun unpackHubCloudPayload(encoded: String): String? = runCatching {
        val step1 = String(Base64.getDecoder().decode(encoded.trim()), Charsets.UTF_8)
        val step2 = String(Base64.getDecoder().decode(step1.trim()), Charsets.UTF_8)
        val step3 = rot13(step2)
        val step4 = String(Base64.getDecoder().decode(step3.trim()), Charsets.UTF_8)
        val json = JSONObject(step4)
        val oField = json.optString("o", "").trim()
        if (oField.isEmpty()) return null
        String(Base64.getDecoder().decode(oField), Charsets.UTF_8)
    }.getOrNull()

    fun unwrapPixelDrain(url: String): String {
        val m = Regex("""pixeldrain\.com/u/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(url)
            ?: return url
        return "https://pixeldrain.com/api/file/${m.groupValues[1]}?download"
    }

    /**
     * Sniffs the first bytes of a mirror response to reject archives and web error pages
     * (ZIP, RAR, 7z, HTML, XML, JSON) while accepting real media containers.
     */
    fun isPlayableMediaMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        // Reject ZIP (PK\x03\x04)
        if (bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
        ) return false
        // Reject RAR (Rar!)
        if (bytes[0] == 0x52.toByte() && bytes[1] == 0x61.toByte() &&
            bytes[2] == 0x72.toByte() && bytes[3] == 0x21.toByte()
        ) return false
        // Reject 7z (7z\xBC\xAF)
        if (bytes[0] == 0x37.toByte() && bytes[1] == 0x7A.toByte() &&
            bytes[2] == 0xBC.toByte() && bytes[3] == 0xAF.toByte()
        ) return false

        val head = String(bytes, 0, minOf(bytes.size, 64), Charsets.UTF_8).trimStart().lowercase()
        if (head.startsWith("<!doctype") ||
            head.startsWith("<html") ||
            head.startsWith("<?xml") ||
            head.startsWith("{") ||
            head.startsWith("[")
        ) return false
        return true
    }

    suspend fun extractDirectUrl(pageUrl: String): String? = withContext(Dispatchers.IO) {
        if (!NetworkModule.isPublicUrl(pageUrl)) return@withContext null
        if (pageUrl.contains("pixeldrain.com/u/", ignoreCase = true)) {
            return@withContext unwrapPixelDrain(pageUrl)
        }

        val req = Request.Builder()
            .url(pageUrl)
            .header("User-Agent", UA)
            .build()
        val html = runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()
            }
        }.getOrNull() ?: return@withContext null

        // Check for multi-hop packed payload
        val packedMatch = Regex("""s\('o','([A-Za-z0-9+/=]{20,})'""").find(html)
        if (packedMatch != null) {
            val unpacked = unpackHubCloudPayload(packedMatch.groupValues[1])
            if (!unpacked.isNullOrBlank() && unpacked.startsWith("http")) {
                return@withContext unwrapPixelDrain(unpacked)
            }
        }

        // Scrape candidate mirror buttons on HubCloud / play4u / pages.dev pages
        val doc = Jsoup.parse(html, pageUrl)
        val mirrors = doc.select("a[href]")
            .map { it.absUrl("href").trim() }
            .filter { href ->
                href.startsWith("http") &&
                    (href.contains("pixeldrain", true) ||
                        href.contains("fsl", true) ||
                        href.contains("r2.dev", true) ||
                        href.contains("workers.dev", true) ||
                        href.contains("pages.dev", true) ||
                        href.contains("googleusercontent.com", true) ||
                        href.endsWith(".mkv", true) ||
                        href.endsWith(".mp4", true))
            }
            .map { unwrapPixelDrain(it) }
            .distinct()
            .take(5)

        if (mirrors.isEmpty()) return@withContext null
        raceMirrors(mirrors) ?: mirrors.first()
    }

    /** Races candidate mirrors in parallel using `Range: bytes=0-8191` and magic-byte sniffing. */
    suspend fun raceMirrors(mirrors: List<String>): String? = withTimeoutOrNull(8_000L) {
        coroutineScope {
            val jobs = mirrors.map { url ->
                async(Dispatchers.IO) {
                    if (!NetworkModule.isPublicUrl(url)) return@async null
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", UA)
                        .header("Range", "bytes=0-8191")
                        .build()
                    runCatching {
                        NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                            if (resp.code !in listOf(200, 206)) return@use null
                            val bytes = resp.body?.bytes() ?: return@use null
                            if (isPlayableMediaMagic(bytes)) resp.request.url.toString() else null
                        }
                    }.getOrNull()
                }
            }
            val remaining = jobs.toMutableList()
            var winner: String? = null
            while (remaining.isNotEmpty() && winner == null) {
                val (job, result) = select<Pair<kotlinx.coroutines.Deferred<String?>, String?>> {
                    for (j in remaining) j.onAwait { j to it }
                }
                remaining.remove(job)
                if (result != null) {
                    winner = result
                    remaining.forEach { it.cancel() }
                }
            }
            winner
        }
    }
}
