package com.lagradost.cloudstream3.utils

import android.os.Handler
import android.os.Looper
import com.google.gson.reflect.TypeToken
import com.lagradost.cloudstream3.CloudStreamGson
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

enum class Qualities(val value: Int) {
    Unknown(400),
    P144(144),
    P240(240),
    P360(360),
    P480(480),
    P720(720),
    P1080(1080),
    P1440(1440),
    P2160(2160);

    companion object {
        fun getStringByInt(quality: Int?): String = when (quality) {
            null, Unknown.value, 0 -> "Unknown"
            else -> "${quality}p"
        }
    }
}

enum class ExtractorLinkType {
    VIDEO,
    M3U8,
    DASH,
    TORRENT,
    MAGNET
}

val INFER_TYPE: ExtractorLinkType? = null

open class ExtractorLink(
    open val source: String,
    open val name: String,
    open val url: String,
    open val referer: String = "",
    open val quality: Int = Qualities.Unknown.value,
    open val type: ExtractorLinkType = inferType(url),
    open val headers: Map<String, String> = emptyMap(),
    open val extractorData: String? = null
) {
    constructor(
        source: String,
        name: String,
        url: String,
        referer: String,
        quality: Int,
        isM3u8: Boolean = false,
        headers: Map<String, String> = emptyMap(),
        extractorData: String? = null
    ) : this(
        source = source,
        name = name,
        url = url,
        referer = referer,
        quality = quality,
        type = if (isM3u8) ExtractorLinkType.M3U8 else inferType(url),
        headers = headers,
        extractorData = extractorData
    )

    val isM3u8: Boolean
        get() = type == ExtractorLinkType.M3U8

    val isDash: Boolean
        get() = type == ExtractorLinkType.DASH

    companion object {
        fun inferType(url: String): ExtractorLinkType = when {
            url.startsWith("magnet:", true) -> ExtractorLinkType.MAGNET
            url.contains(".m3u8", true) || url.contains("m3u8", true) -> ExtractorLinkType.M3U8
            url.contains(".mpd", true) -> ExtractorLinkType.DASH
            url.endsWith(".torrent", true) -> ExtractorLinkType.TORRENT
            else -> ExtractorLinkType.VIDEO
        }
    }
}

class ExtractorLinkBuilder(
    var source: String,
    var name: String,
    var url: String,
    var type: ExtractorLinkType? = null
) {
    var referer: String = ""
    var quality: Int = Qualities.Unknown.value
    var headers: Map<String, String> = emptyMap()
    var extractorData: String? = null

    fun build(): ExtractorLink = ExtractorLink(
        source = source,
        name = name,
        url = url,
        referer = referer,
        quality = quality,
        type = type ?: ExtractorLink.inferType(url),
        headers = headers,
        extractorData = extractorData
    )
}

suspend fun newExtractorLink(
    source: String,
    name: String,
    url: String,
    type: ExtractorLinkType? = null,
    initializer: suspend ExtractorLinkBuilder.() -> Unit = {}
): ExtractorLink {
    val builder = ExtractorLinkBuilder(source, name, url, type)
    builder.initializer()
    return builder.build()
}

fun getQualityFromName(qualityName: String?): Int {
    if (qualityName.isNullOrBlank()) return Qualities.Unknown.value
    val cleaned = qualityName.lowercase()
    return when {
        cleaned.contains("2160") || cleaned.contains("4k") || cleaned.contains("uhd") -> Qualities.P2160.value
        cleaned.contains("1440") || cleaned.contains("2k") -> Qualities.P1440.value
        cleaned.contains("1080") || cleaned.contains("fhd") -> Qualities.P1080.value
        cleaned.contains("720") || cleaned.contains("hd") -> Qualities.P720.value
        cleaned.contains("480") || cleaned.contains("sd") -> Qualities.P480.value
        cleaned.contains("360") -> Qualities.P360.value
        cleaned.contains("240") -> Qualities.P240.value
        cleaned.contains("144") -> Qualities.P144.value
        else -> Regex("(\\d{3,4})p").find(cleaned)?.groupValues?.get(1)?.toIntOrNull()
            ?: Qualities.Unknown.value
    }
}

abstract class ExtractorApi {
    abstract val name: String
    abstract val mainUrl: String
    abstract val requiresReferer: Boolean

    open suspend fun getUrl(
        url: String,
        referer: String? = null
    ): List<ExtractorLink>? = null

    open suspend fun getUrl(
        url: String,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        getUrl(url, referer)?.forEach(callback)
    }

    open fun getExtractorUrl(id: String): String = "$mainUrl/$id"
}

object ExtractorRegistry {
    val extractors: CopyOnWriteArrayList<ExtractorApi> = CopyOnWriteArrayList()

    fun register(api: ExtractorApi) {
        extractors.removeAll { it.javaClass.name == api.javaClass.name }
        extractors.add(api)
    }

    fun clear() {
        extractors.clear()
    }
}

val extractorApis: List<ExtractorApi>
    get() = ExtractorRegistry.extractors

suspend fun loadExtractor(
    url: String,
    referer: String? = null,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val lower = url.trim().lowercase()
    if (lower.isEmpty()) return false
    var found = false
    for (extractor in ExtractorRegistry.extractors) {
        val base = extractor.mainUrl.trim().trimEnd('/').lowercase()
        if (base.isNotEmpty() && lower.startsWith(base)) {
            runCatching {
                extractor.getUrl(url, referer, subtitleCallback) { link ->
                    found = true
                    callback(link)
                }
            }
            if (found) return true
        }
    }
    // Direct media URL fallback when no registered extractor matches
    if (lower.contains(".m3u8") || lower.contains(".mpd") || lower.contains(".mp4") || lower.contains(".mkv")) {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty().ifBlank { "Direct" }
        callback(
            ExtractorLink(
                source = host,
                name = host,
                url = url,
                referer = referer.orEmpty(),
                quality = Qualities.Unknown.value
            )
        )
        return true
    }
    return false
}

suspend fun loadExtractor(
    url: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean = loadExtractor(url, null, subtitleCallback, callback)

object AppUtils {
    inline fun <reified T> parseJson(text: String): T {
        val type = object : TypeToken<T>() {}.type
        return CloudStreamGson.gson.fromJson(text, type)
    }

    inline fun <reified T> tryParseJson(text: String?): T? {
        if (text.isNullOrBlank()) return null
        return runCatching { parseJson<T>(text) }.getOrNull()
    }

    fun toJson(obj: Any): String = CloudStreamGson.gson.toJson(obj)
}

object M3u8Helper {
    suspend fun generateM3u8(
        source: String,
        streamUrl: String,
        referer: String,
        quality: Int? = null,
        headers: Map<String, String> = emptyMap(),
        name: String = source
    ): List<ExtractorLink> {
        val results = mutableListOf<ExtractorLink>()
        val res = runCatching {
            app.get(streamUrl, headers = headers, referer = referer.ifBlank { null })
        }.getOrNull()
        val body = res?.text.orEmpty()
        if (body.contains("#EXT-X-STREAM-INF")) {
            val lines = body.lines()
            var pendingQuality = quality ?: Qualities.Unknown.value
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                    val resMatch = Regex("RESOLUTION=\\d+x(\\d+)").find(trimmed)
                    pendingQuality = resMatch?.groupValues?.get(1)?.toIntOrNull()
                        ?: quality ?: Qualities.Unknown.value
                } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                    val resolved = runCatching { URI(streamUrl).resolve(trimmed).toString() }
                        .getOrDefault(trimmed)
                    results.add(
                        ExtractorLink(
                            source = source,
                            name = "$name ${Qualities.getStringByInt(pendingQuality)}".trim(),
                            url = resolved,
                            referer = referer,
                            quality = pendingQuality,
                            type = ExtractorLinkType.M3U8,
                            headers = headers
                        )
                    )
                    pendingQuality = quality ?: Qualities.Unknown.value
                }
            }
        }
        if (results.isEmpty()) {
            results.add(
                ExtractorLink(
                    source = source,
                    name = name,
                    url = streamUrl,
                    referer = referer,
                    quality = quality ?: Qualities.Unknown.value,
                    type = ExtractorLinkType.M3U8,
                    headers = headers
                )
            )
        }
        return results
    }
}

class JsUnpacker(private val packedJS: String?) {
    fun detect(): Boolean =
        packedJS?.contains("eval(function(p,a,c,k,e,") == true

    fun unpack(): String? {
        val js = packedJS ?: return null
        val match = Regex(
            """\}\('(.*)',\s*(\d+),\s*(\d+),\s*'(.*)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL
        ).find(js) ?: return null
        val payload = match.groupValues[1]
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val count = match.groupValues[3].toIntOrNull() ?: return null
        val symtab = match.groupValues[4].split('|')
        if (symtab.size < count) return null
        val wordRegex = Regex("\\b\\w+\\b")
        return wordRegex.replace(payload) { m ->
            val idx = decodeBase(m.value, radix)
            if (idx in symtab.indices && symtab[idx].isNotEmpty()) symtab[idx] else m.value
        }
    }

    private fun decodeBase(word: String, radix: Int): Int {
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        var acc = 0
        for (ch in word) {
            val digit = alphabet.indexOf(ch)
            if (digit < 0 || digit >= radix) return -1
            acc = acc * radix + digit
        }
        return acc
    }
}

object Coroutines {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun ioSafe(work: suspend () -> Unit) {
        scope.launch { runCatching { work() } }
    }

    fun main(work: suspend () -> Unit) {
        scope.launch(Dispatchers.Main) { runCatching { work() } }
    }

    fun runOnMainThread(work: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) work() else mainHandler.post(work)
    }
}
