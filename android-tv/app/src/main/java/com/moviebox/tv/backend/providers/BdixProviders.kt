package com.moviebox.tv.backend.providers

import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.MetadataParser
import com.moviebox.tv.backend.NetworkModule
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class CircleFtpProvider : BackendProvider {
    override val label: String = "CircleFTP"
    override val key: String = "bdix_circleftp"

    companion object {
        private const val API_BASE = "http://new.circleftp.net:5000/api"
    }

    private fun fetchJson(url: String): JSONObject? {
        val req = Request.Builder().url(url).header("User-Agent", "okhttp/4.12.0").build()
        return runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val text = resp.body?.string().orEmpty().trim()
                if (text.startsWith("{")) JSONObject(text) else null
            }
        }.getOrNull()
    }

    private fun parseArr(arr: JSONArray?): List<ProviderCatalogItem> {
        if (arr == null) return emptyList()
        val out = mutableListOf<ProviderCatalogItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            val title = o.optString("title", o.optString("name", "")).trim()
            if (id.isEmpty() || title.isEmpty()) continue
            val decodedTitle = runCatching { URLDecoder.decode(title, "UTF-8") }.getOrDefault(title)
            out.add(
                ProviderCatalogItem(
                    id = id,
                    provider = label,
                    title = decodedTitle,
                    year = MetadataParser.extractYear(o.optString("year", decodedTitle)),
                    series = o.optString("type", "").contains("series", true),
                    image = o.optString("image", o.optString("poster", "")).ifBlank { null }
                )
            )
        }
        return out
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> {
        val json = fetchJson("$API_BASE/posts?page=${page.coerceAtLeast(1)}&limit=24") ?: return emptyList()
        return parseArr(json.optJSONArray("posts") ?: json.optJSONArray("data"))
    }

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        if (enc.isEmpty()) return emptyList()
        val json = fetchJson("$API_BASE/posts?searchTerm=$enc&page=${page.coerceAtLeast(1)}") ?: return emptyList()
        return parseArr(json.optJSONArray("posts") ?: json.optJSONArray("data"))
    }

    override fun details(subjectId: String): ProviderDetails {
        val json = fetchJson("$API_BASE/posts/$subjectId")
            ?: return ProviderDetails(id = subjectId, provider = label, title = "CircleFTP #$subjectId")
        val o = json.optJSONObject("post") ?: json
        return ProviderDetails(
            id = subjectId,
            provider = label,
            title = o.optString("title", "CircleFTP #$subjectId"),
            year = MetadataParser.extractYear(o.optString("year", "")).ifBlank { null },
            description = o.optString("metaData", "").ifBlank { null },
            image = o.optString("image", "").ifBlank { null }
        )
    }

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        val json = fetchJson("$API_BASE/posts/${details.id}") ?: return emptyList<ProviderStream>() to emptyList()
        val o = json.optJSONObject("post") ?: json
        val rawUrl = o.optString("content", o.optString("watchlink", "")).trim()
        if (!rawUrl.startsWith("http")) return emptyList<ProviderStream>() to emptyList()
        val badges = MetadataParser.parseBadges("${details.title} $rawUrl")
        return listOf(
            ProviderStream(
                url = rawUrl,
                server = "CircleFTP · ${details.title}",
                addon = "CircleFTP",
                filename = details.title,
                resolution = badges.resolution,
                codec = badges.codec,
                source = badges.source,
                hdr = badges.hdr,
                language = badges.language
            )
        ) to emptyList()
    }
}

class DhakaFlixProvider : BackendProvider {
    override val label: String = "DhakaFlix"
    override val key: String = "bdix_dhakaflix"

    companion object {
        private val HOSTS = listOf(
            "http://172.16.50.7",
            "http://172.16.50.14",
            "http://172.16.50.12",
            "http://172.16.50.9"
        )
        private const val DEAD_COOLDOWN_MS = 60_000L
    }

    private val deadHosts = ConcurrentHashMap<String, Long>()
    private val lanClient = NetworkModule.sharedClient.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private fun healthyHosts(): List<String> {
        val now = System.currentTimeMillis()
        return HOSTS.filter { (deadHosts[it] ?: 0L) <= now }
    }

    override fun homepage(tabId: String, page: Int): List<ProviderCatalogItem> = emptyList()

    override fun search(query: String, page: Int): List<ProviderCatalogItem> {
        if (page > 1 || query.isBlank()) return emptyList()
        val qLower = query.trim().lowercase()
        val out = mutableListOf<ProviderCatalogItem>()
        for (host in healthyHosts()) {
            val req = Request.Builder().url("$host/").build()
            val html = runCatching {
                lanClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                }
            }.getOrNull()
            if (html == null) {
                deadHosts[host] = System.currentTimeMillis() + DEAD_COOLDOWN_MS
                continue
            }
            val doc = Jsoup.parse(html, host)
            for (a in doc.select("a[href]")) {
                val text = runCatching { URLDecoder.decode(a.text().trim(), "UTF-8") }.getOrDefault(a.text().trim())
                if (text.lowercase().contains(qLower)) {
                    val href = a.absUrl("href")
                    if (href.startsWith("http")) {
                        out.add(ProviderCatalogItem(id = href, provider = label, title = text))
                    }
                }
            }
        }
        return out.distinctBy { it.id }
    }

    override fun details(subjectId: String): ProviderDetails =
        ProviderDetails(id = subjectId, provider = label, title = subjectId.substringAfterLast('/').ifBlank { "DhakaFlix" })

    override fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>> {
        if (!details.id.startsWith("http")) return emptyList<ProviderStream>() to emptyList()
        val badges = MetadataParser.parseBadges(details.title)
        return listOf(
            ProviderStream(
                url = details.id,
                server = "DhakaFlix · ${details.title}",
                addon = "DhakaFlix",
                filename = details.title,
                resolution = badges.resolution,
                codec = badges.codec,
                source = badges.source
            )
        ) to emptyList()
    }
}
