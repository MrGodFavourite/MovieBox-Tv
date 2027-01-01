package com.moviebox.tv.providers.addons

import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.core.storage.HttpCacheDao
import com.moviebox.tv.core.storage.HttpCacheEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject

data class AddonManifest(
    val manifestUrl: String,
    val baseUrl: String,
    val id: String,
    val name: String,
    val resources: List<String>,
    val types: List<String>
) {
    val supportsStreams: Boolean get() = resources.any { it.equals("stream", ignoreCase = true) }
    val supportsCatalog: Boolean get() = resources.any { it.equals("catalog", ignoreCase = true) }
    val supportsMeta: Boolean get() = resources.any { it.equals("meta", ignoreCase = true) }
    val supportsSubtitles: Boolean get() = resources.any { it.equals("subtitles", ignoreCase = true) }
}

/**
 * Stremio/Nuvio HTTP client with SWR manifest cache, 45s timeout + 1 retry (700ms backoff),
 * `:` -> `%3A` fallback on 400/404, and Flix-Streams HTTP 400 `{"streams":[]}` tolerance.
 */
class AddonClient(
    private val cacheDao: HttpCacheDao? = null
) {
    companion object {
        private const val MANIFEST_TTL_MS = 6L * 60L * 60L * 1000L
        private const val PER_ADDON_TIMEOUT_MS = 45_000L
        private const val RETRY_BACKOFF_MS = 700L
    }

    suspend fun fetchManifest(manifestUrl: String): AddonManifest? = withContext(Dispatchers.IO) {
        val cacheKey = "addon_manifest:$manifestUrl"
        val now = System.currentTimeMillis()
        val cached = cacheDao?.get(cacheKey)
        if (cached != null && cached.expiresAtMs > now) {
            parseManifest(manifestUrl, cached.payload)?.let { return@withContext it }
        }

        val fresh = fetchJsonString(manifestUrl)
        if (fresh != null) {
            cacheDao?.put(HttpCacheEntity(cacheKey, fresh, now, now + MANIFEST_TTL_MS))
            return@withContext parseManifest(manifestUrl, fresh)
        }
        // Stale-while-revalidate fallback
        cached?.let { parseManifest(manifestUrl, it.payload) }
    }

    suspend fun fetchJsonObject(url: String): JSONObject? {
        val text = fetchJsonString(url) ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    suspend fun fetchStreamsJson(baseUrl: String, type: String, mediaId: String): JSONObject? {
        val cleanBase = baseUrl.trimEnd('/')
        val primaryUrl = "$cleanBase/stream/$type/$mediaId.json"
        val primary = fetchStreamUrlWithRetry(primaryUrl)
        if (primary != null) return primary

        // Fallback `:` -> `%3A` on 400/404 when mediaId contains colons (e.g. tt1234567:1:2)
        if (mediaId.contains(':')) {
            val encodedId = mediaId.replace(":", "%3A")
            return fetchStreamUrlWithRetry("$cleanBase/stream/$type/$encodedId.json")
        }
        return null
    }

    private suspend fun fetchStreamUrlWithRetry(url: String): JSONObject? =
        withTimeoutOrNull(PER_ADDON_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                for (attempt in 1..2) {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "MovieBoxTV/0.2.0")
                        .header("Accept", "application/json")
                        .build()
                    val result = runCatching {
                        NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                            val body = resp.body?.string().orEmpty()
                            // Tolerate Flix-Streams HTTP 400 {"streams":[]}
                            if (resp.code == 400 && body.contains("\"streams\"")) {
                                return@use runCatching { JSONObject(body) }.getOrNull()
                            }
                            if (resp.code == 400 || resp.code == 404) {
                                return@use null
                            }
                            if (resp.isSuccessful && body.startsWith("{")) {
                                return@use runCatching { JSONObject(body) }.getOrNull()
                            }
                            null
                        }
                    }.getOrNull()

                    if (result != null) return@withContext result
                    if (attempt < 2) delay(RETRY_BACKOFF_MS)
                }
                null
            }
        }

    private suspend fun fetchJsonString(url: String): String? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "MovieBoxTV/0.2.0")
            .header("Accept", "application/json")
            .build()
        runCatching {
            NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    fun parseManifest(manifestUrl: String, rawJson: String): AddonManifest? {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val id = obj.optString("id", "").trim().ifEmpty { manifestUrl }
        val name = obj.optString("name", id).trim()
        val baseUrl = manifestUrl.removeSuffix("/manifest.json").trimEnd('/')

        val resources = mutableListOf<String>()
        val resArr = obj.optJSONArray("resources")
        if (resArr != null) {
            for (i in 0 until resArr.length()) {
                val item = resArr.opt(i)
                when (item) {
                    is String -> resources.add(item)
                    is JSONObject -> item.optString("name", "").takeIf { it.isNotEmpty() }?.let(resources::add)
                }
            }
        }
        val types = mutableListOf<String>()
        val typesArr = obj.optJSONArray("types")
        if (typesArr != null) {
            for (i in 0 until typesArr.length()) {
                typesArr.optString(i, "").takeIf { it.isNotEmpty() }?.let(types::add)
            }
        }
        return AddonManifest(manifestUrl, baseUrl, id, name, resources, types)
    }
}
