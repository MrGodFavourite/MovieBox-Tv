package com.moviebox.tv.providers.bdix

import com.moviebox.tv.core.model.Episode
import com.moviebox.tv.core.model.HomeRow
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.model.MediaDetails
import com.moviebox.tv.core.model.MediaType
import com.moviebox.tv.core.model.MetadataParser
import com.moviebox.tv.core.model.ProviderKind
import com.moviebox.tv.core.model.Season
import com.moviebox.tv.core.model.StreamSource
import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.providers.MediaProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * CircleFTP BDIX Provider (`http://new.circleftp.net:5000/api`).
 * Fixes legacy bugs: uses MetadataParser word-boundary regexes (never matches "Switch"/"Catch" as HDTC)
 * and proper URLDecoder instead of manual `%20` replacement.
 */
class CircleFtpProvider : MediaProvider {
    override val kind: ProviderKind = ProviderKind.CIRCLEFTP

    companion object {
        private const val API_BASE = "http://new.circleftp.net:5000/api"
    }

    private val client = NetworkModule.sharedClient.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private suspend fun getJson(path: String): String? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("$API_BASE$path").build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    fun decodeFilename(rawUrl: String): String {
        val tail = rawUrl.substringAfterLast('/').substringBefore('?')
        return runCatching { URLDecoder.decode(tail, "UTF-8") }.getOrDefault(tail)
    }

    private fun parsePostArray(arr: JSONArray): List<MediaCard> {
        val out = mutableListOf<MediaCard>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val pid = o.optString("id", "").trim()
            val title = o.optString("title", "").trim()
            if (pid.isEmpty() || title.isEmpty()) continue
            val type = o.optString("type", "singleVideo")
            out.add(
                MediaCard(
                    provider = id,
                    subjectId = pid,
                    title = title,
                    mediaType = if (type.equals("series", true)) MediaType.SERIES else MediaType.MOVIE,
                    year = MetadataParser.extractYear(o.optString("year", title)),
                    posterUrl = o.optString("image", "")
                )
            )
        }
        return out
    }

    override suspend fun getHomeRows(): List<HomeRow> {
        val raw = getJson("/posts?limit=24") ?: return emptyList()
        val arr = runCatching {
            if (raw.trimStart().startsWith("[")) JSONArray(raw)
            else JSONObject(raw).optJSONArray("posts") ?: JSONArray()
        }.getOrDefault(JSONArray())
        val items = parsePostArray(arr)
        return if (items.isNotEmpty()) listOf(HomeRow("circleftp_latest", "CircleFTP BDIX", items)) else emptyList()
    }

    override suspend fun search(query: String): List<MediaCard> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        if (enc.isEmpty()) return emptyList()
        val raw = getJson("/posts?searchTerm=$enc") ?: return emptyList()
        val arr = runCatching {
            if (raw.trimStart().startsWith("[")) JSONArray(raw)
            else JSONObject(raw).optJSONArray("posts") ?: JSONArray()
        }.getOrDefault(JSONArray())
        return parsePostArray(arr)
    }

    override suspend fun getDetails(subjectId: String, mediaTypeHint: String): MediaDetails {
        val raw = getJson("/posts/$subjectId") ?: return MediaDetails(provider = id, subjectId = subjectId, title = "CircleFTP #$subjectId")
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return MediaDetails(provider = id, subjectId = subjectId, title = subjectId)
        val title = obj.optString("title", subjectId)
        val content = obj.optString("content", "")
        val directUrl = obj.optString("content", "").takeIf { it.startsWith("http") }.orEmpty()
        val eps = if (directUrl.isNotEmpty()) {
            listOf(Episode(1, 1, title, streamUrl = directUrl))
        } else emptyList()
        return MediaDetails(
            provider = id,
            subjectId = subjectId,
            title = title,
            year = MetadataParser.extractYear(obj.optString("year", title)),
            overview = obj.optString("metaData", content),
            posterUrl = obj.optString("image", ""),
            seasons = if (eps.isNotEmpty()) listOf(Season(1, "Files", eps)) else emptyList()
        )
    }

    override suspend fun getStreams(details: MediaDetails, season: Int, episode: Int): List<StreamSource> {
        val urls = details.seasons.flatMap { it.episodes }.mapNotNull { it.streamUrl.takeIf { u -> u.startsWith("http") } }
        return urls.mapIndexed { idx, url ->
            val decodedName = decodeFilename(url)
            val parsed = MetadataParser.parse("$decodedName ${details.title}")
            StreamSource(
                id = "cftp_${idx}_${url.hashCode()}",
                url = url,
                title = decodedName.ifBlank { details.title },
                filename = decodedName,
                provider = id,
                sourceName = "CircleFTP",
                quality = parsed.quality,
                qualityScore = parsed.qualityScore,
                codec = parsed.codec,
                format = parsed.format,
                language = parsed.language,
                badges = parsed.badges
            )
        }.sortedByDescending { it.qualityScore }
    }
}

/**
 * DhakaFlix BDIX Provider (RFC1918 LAN IPs `172.16.50.7/.14/.12/.9` with 60s dead-host circuit breaker).
 */
class DhakaFlixProvider : MediaProvider {
    override val kind: ProviderKind = ProviderKind.DHAKAFLIX

    companion object {
        val SERVERS = listOf(
            "http://172.16.50.7",
            "http://172.16.50.14",
            "http://172.16.50.12",
            "http://172.16.50.9"
        )
        private const val CIRCUIT_BREAKER_MS = 60_000L
    }

    private val deadUntil = ConcurrentHashMap<String, Long>()
    private val client = NetworkModule.sharedClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private fun healthyServers(): List<String> {
        val now = System.currentTimeMillis()
        return SERVERS.filter { (deadUntil[it] ?: 0L) <= now }
    }

    private suspend fun fetchDirectory(url: String): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val base = SERVERS.firstOrNull { url.startsWith(it) }
        val req = Request.Builder().url(url).build()
        val html = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()
            }
        }.getOrNull()
        if (html == null) {
            if (base != null) deadUntil[base] = System.currentTimeMillis() + CIRCUIT_BREAKER_MS
            return@withContext emptyList()
        }
        val doc = Jsoup.parse(html, url)
        doc.select("a[href]").mapNotNull { a ->
            val href = a.absUrl("href").trim()
            val text = a.text().trim()
            if (href.isEmpty() || text == "Parent Directory" || text.startsWith("..")) null
            else text to href
        }
    }

    override suspend fun getHomeRows(): List<HomeRow> {
        val server = healthyServers().firstOrNull() ?: return emptyList()
        val entries = fetchDirectory("$server/")
        val cards = entries.take(24).map { (name, href) ->
            MediaCard(
                provider = id,
                subjectId = href,
                title = name.trimEnd('/'),
                year = MetadataParser.extractYear(name)
            )
        }
        return if (cards.isNotEmpty()) listOf(HomeRow("dhakaflix_root", "DhakaFlix BDIX", cards)) else emptyList()
    }

    override suspend fun search(query: String): List<MediaCard> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val out = mutableListOf<MediaCard>()
        for (server in healthyServers()) {
            val entries = fetchDirectory("$server/")
            for ((name, href) in entries) {
                if (name.lowercase().contains(q)) {
                    out.add(
                        MediaCard(
                            provider = id,
                            subjectId = href,
                            title = name.trimEnd('/'),
                            year = MetadataParser.extractYear(name)
                        )
                    )
                }
            }
        }
        return out.take(30)
    }

    override suspend fun getDetails(subjectId: String, mediaTypeHint: String): MediaDetails {
        val name = runCatching { URLDecoder.decode(subjectId.trimEnd('/').substringAfterLast('/'), "UTF-8") }
            .getOrDefault("DhakaFlix")
        return MediaDetails(provider = id, subjectId = subjectId, title = name, detailUrl = subjectId)
    }

    override suspend fun getStreams(details: MediaDetails, season: Int, episode: Int): List<StreamSource> {
        val target = details.detailUrl.ifBlank { details.subjectId }
        val videoExts = listOf(".mkv", ".mp4", ".avi", ".webm")
        val urls = if (videoExts.any { target.endsWith(it, true) }) {
            listOf(details.title to target)
        } else {
            fetchDirectory(target).filter { (_, href) -> videoExts.any { href.endsWith(it, true) } }
        }
        return urls.mapIndexed { idx, (name, href) ->
            val decoded = runCatching { URLDecoder.decode(name, "UTF-8") }.getOrDefault(name)
            val parsed = MetadataParser.parse(decoded)
            StreamSource(
                id = "dhaka_${idx}_${href.hashCode()}",
                url = href,
                title = decoded,
                filename = decoded,
                provider = id,
                sourceName = "DhakaFlix",
                quality = parsed.quality,
                qualityScore = parsed.qualityScore,
                codec = parsed.codec,
                format = parsed.format,
                language = parsed.language,
                badges = parsed.badges
            )
        }.sortedByDescending { it.qualityScore }
    }
}
