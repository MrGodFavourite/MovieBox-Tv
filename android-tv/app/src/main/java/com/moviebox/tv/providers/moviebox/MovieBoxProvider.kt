package com.moviebox.tv.providers.moviebox

import com.moviebox.tv.core.model.HomeRow
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.model.MediaDetails
import com.moviebox.tv.core.model.ProviderKind
import com.moviebox.tv.core.model.StreamSource
import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.providers.MediaProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder

/**
 * MovieBox MediaProvider combining mobile API (`play-info/v2`, `resource/v2`),
 * dual H5 web fallback (`h5.aoneroom.com` / `h5-api.aoneroom.com`),
 * legacy v1 (`50020121`), and TV BFF fallback.
 */
class MovieBoxProvider(
    private val client: MovieBoxClient = MovieBoxClient()
) : MediaProvider {
    override val kind: ProviderKind = ProviderKind.MOVIEBOX

    companion object {
        private val H5_HOSTS = listOf("https://h5.aoneroom.com", "https://h5-api.aoneroom.com")
    }

    override suspend fun getHomeRows(): List<HomeRow> {
        val mobile = client.getJson("/wefeed-mobile-bff/home?page=1&perPage=20")
        if (mobile != null) {
            val rows = MovieBoxAdapter.parseHomeRows(mobile)
            if (rows.isNotEmpty()) return rows
        }
        val tv = client.getJson("/wefeed-tv-bff/home?page=1&perPage=20", useTvPool = true)
        if (tv != null) {
            val rows = MovieBoxAdapter.parseHomeRows(tv)
            if (rows.isNotEmpty()) return rows
        }
        return emptyList()
    }

    override suspend fun search(query: String): List<MediaCard> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val body = JSONObject().apply {
            put("keyword", q)
            put("page", 1)
            put("perPage", 28)
            put("subjectType", 0)
        }
        val resp = client.postJson("/wefeed-mobile-bff/subject-api/search/v2", body)
            ?: client.getJson("/wefeed-mobile-bff/subject-api/search?keyword=${URLEncoder.encode(q, "UTF-8")}&page=1&perPage=28")
        return if (resp != null) MovieBoxAdapter.parseSearchResults(resp) else emptyList()
    }

    override suspend fun getDetails(subjectId: String, mediaTypeHint: String): MediaDetails {
        val resp = client.getJson("/wefeed-mobile-bff/subject-api/detail?subjectId=$subjectId")
            ?: client.getJson("/wefeed-tv-bff/subject-api/detail?subjectId=$subjectId", useTvPool = true)
        return if (resp != null) {
            MovieBoxAdapter.parseDetails(subjectId, resp)
        } else {
            MediaDetails(provider = id, subjectId = subjectId, title = "MovieBox #$subjectId")
        }
    }

    override suspend fun getStreams(
        details: MediaDetails,
        season: Int,
        episode: Int
    ): List<StreamSource> = coroutineScope {
        val sid = details.subjectId
        val se = if (details.isSeries) season.coerceAtLeast(1) else 0
        val ep = if (details.isSeries) episode.coerceAtLeast(1) else 0

        val playInfoV2 = async {
            client.getJson("/wefeed-mobile-bff/subject-api/play-info/v2?subjectId=$sid&se=$se&ep=$ep")
                ?.let { MovieBoxAdapter.parseStreams(it, "MovieBox") }
                .orEmpty()
        }
        val resourceV2 = async {
            client.getJson("/wefeed-mobile-bff/subject-api/resource/v2?subjectId=$sid&se=$se&ep=$ep")
                ?.let { MovieBoxAdapter.parseStreams(it, "MovieBox Direct") }
                .orEmpty()
        }

        val primary = (playInfoV2.await() + resourceV2.await()).distinctBy { it.url }
        if (primary.isNotEmpty()) return@coroutineScope primary

        // Fallback ladder: H5 Web API + Legacy v1 + TV BFF in parallel
        val h5 = async { fetchH5Streams(sid, se, ep) }
        val legacy = async {
            client.getJson("/wefeed-mobile-bff/subject-api/play-info?subjectId=$sid&se=$se&ep=$ep")
                ?.let { MovieBoxAdapter.parseStreams(it, "MovieBox Legacy") }
                .orEmpty()
        }
        val tvBff = async {
            client.getJson("/wefeed-tv-bff/subject-api/play-info?subjectId=$sid&se=$se&ep=$ep", useTvPool = true)
                ?.let { MovieBoxAdapter.parseStreams(it, "MovieBox TV") }
                .orEmpty()
        }
        (h5.await() + legacy.await() + tvBff.await()).distinctBy { it.url }
    }

    private suspend fun fetchH5Streams(subjectId: String, se: Int, ep: Int): List<StreamSource> =
        withContext(Dispatchers.IO) {
            for (host in H5_HOSTS) {
                val url = "$host/wefeed-h5-bff/web/subject/play?subjectId=$subjectId&se=$se&ep=$ep"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    .header("Referer", "$host/")
                    .header("Origin", host)
                    .build()
                val streams = runCatching {
                    NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use emptyList()
                        val body = resp.body?.string().orEmpty()
                        if (!body.startsWith("{")) return@use emptyList()
                        MovieBoxAdapter.parseStreams(JSONObject(body), "MovieBox H5")
                    }
                }.getOrDefault(emptyList())
                if (streams.isNotEmpty()) return@withContext streams
            }
            emptyList()
        }
}
