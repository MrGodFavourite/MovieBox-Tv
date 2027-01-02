package com.moviebox.tv.backend.stremio

import com.moviebox.tv.backend.MetadataParser
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderSeason
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

data class StremioResource(
    val name: String,
    val types: List<String>? = null,
    val idPrefixes: List<String>? = null
)

data class StremioCatalogExtra(
    val name: String,
    val isRequired: Boolean = false,
    val options: List<String> = emptyList(),
    val optionsLimit: Int = 1
)

data class StremioCatalog(
    val type: String,
    val id: String,
    val name: String,
    val extra: List<StremioCatalogExtra> = emptyList()
) {
    fun supportsExtra(extraName: String): Boolean =
        extra.any { it.name.equals(extraName, ignoreCase = true) }

    fun requiresExtra(extraName: String): Boolean =
        extra.any { it.name.equals(extraName, ignoreCase = true) && it.isRequired }

    fun defaultGenreOption(): String? =
        extra.firstOrNull { it.name.equals("genre", ignoreCase = true) }
            ?.options
            ?.firstOrNull { it.isNotBlank() }

    /**
     * A catalog is browsable if every required extra can be supplied without user search text
     * (either no required extras, or only a required genre that exposes selectable options).
     */
    fun isBrowsable(): Boolean {
        for (ex in extra) {
            if (!ex.isRequired) continue
            if (ex.name.equals("genre", ignoreCase = true) && ex.options.any { it.isNotBlank() }) {
                continue
            }
            return false
        }
        return true
    }

    /**
     * A catalog is searchable if it declares the `search` extra and has no other required extra
     * that cannot be supplied.
     */
    fun isSearchable(): Boolean {
        if (!supportsExtra("search")) return false
        for (ex in extra) {
            if (!ex.isRequired) continue
            if (ex.name.equals("search", ignoreCase = true)) continue
            if (ex.name.equals("genre", ignoreCase = true) && ex.options.any { it.isNotBlank() }) {
                continue
            }
            return false
        }
        return true
    }

    fun displayTitle(): String {
        val cleanName = name.trim().ifEmpty { id }
        val typeLabel = StremioParser.displayTypeLabel(type)
        return if (cleanName.contains(typeLabel, ignoreCase = true)) {
            cleanName
        } else {
            "$cleanName • $typeLabel"
        }
    }
}

data class StremioManifest(
    val id: String,
    val name: String,
    val version: String = "0.0.0",
    val description: String = "",
    val logo: String? = null,
    val types: List<String> = emptyList(),
    val idPrefixes: List<String> = emptyList(),
    val resources: List<StremioResource> = emptyList(),
    val catalogs: List<StremioCatalog> = emptyList()
) {
    fun hasResource(resourceName: String): Boolean =
        resources.any { it.name.equals(resourceName, ignoreCase = true) }

    fun supportsResource(resourceName: String, type: String, id: String? = null): Boolean {
        val targetType = type.trim().lowercase(Locale.US)
        val matching = resources.filter { it.name.equals(resourceName, ignoreCase = true) }
        if (matching.isEmpty()) return false
        for (res in matching) {
            val effectiveTypes = res.types ?: types
            if (effectiveTypes.isNotEmpty() && effectiveTypes.none { it.equals(targetType, ignoreCase = true) }) {
                continue
            }
            val effectivePrefixes = res.idPrefixes ?: idPrefixes
            if (id != null && effectivePrefixes.isNotEmpty() &&
                effectivePrefixes.none { prefix -> prefix.isNotEmpty() && id.startsWith(prefix) }
            ) {
                continue
            }
            return true
        }
        return false
    }

    fun browsableCatalogs(): List<StremioCatalog> =
        catalogs.filter { it.type.lowercase(Locale.US) in StremioParser.SUPPORTED_TYPES && it.isBrowsable() }

    fun searchableCatalogs(): List<StremioCatalog> =
        catalogs.filter { it.type.lowercase(Locale.US) in StremioParser.SUPPORTED_TYPES && it.isSearchable() }

    fun hasCatalogSource(): Boolean =
        browsableCatalogs().isNotEmpty() || searchableCatalogs().isNotEmpty()

    fun resourceLabels(): List<String> = resources
        .map { it.name.trim().lowercase(Locale.US) }
        .distinct()
        .map {
            when (it) {
                "catalog" -> "Catalog"
                "meta" -> "Meta"
                "stream" -> "Stream"
                "subtitles" -> "Subtitles"
                else -> it.replaceFirstChar { c -> c.titlecase(Locale.US) }
            }
        }
}

data class InstalledStremioAddon(
    val id: String,
    val manifestUrl: String,
    val enabled: Boolean,
    val installedAt: Long,
    val manifest: StremioManifest
) {
    val baseUrl: String
        get() = StremioUrl.transportBaseUrl(manifestUrl)
}

data class StremioVideo(
    val id: String,
    val season: Int,
    val episode: Int,
    val title: String = ""
)

data class StremioMeta(
    val details: ProviderDetails,
    val type: String,
    val metaId: String,
    /** Maps (season, episode) -> exact Stremio video.id from meta.videos. */
    val videoIds: Map<Pair<Int, Int>, String>
)

data class ParsedStreamsResult(
    val streams: List<ProviderStream>,
    val subtitles: List<ProviderSubtitle>,
    val hiddenTorrentCount: Int
)

object StremioUrl {
    /**
     * Normalizes a user-provided Stremio addon URL:
     * - accepts `https://`, `http://` (for LAN addons), and `stremio://` (converted to `https://`)
     * - preserves configured path segments verbatim, including percent-encoded characters
     * - appends `/manifest.json` if not already present
     */
    fun normalizeManifestUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it.code < 32 || it.code == 127 }) return null

        val withScheme = when {
            trimmed.startsWith("stremio://", ignoreCase = true) ->
                "https://" + trimmed.substring("stremio://".length)
            trimmed.startsWith("https://", ignoreCase = true) ->
                "https://" + trimmed.substring("https://".length)
            trimmed.startsWith("http://", ignoreCase = true) ->
                "http://" + trimmed.substring("http://".length)
            else -> return null
        }

        val scheme = withScheme.substringBefore("://")
        val afterScheme = withScheme.substringAfter("://")
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty()) return null
        val hostPart = authority.substringAfterLast('@').substringBefore(':')
        if (hostPart.isBlank() || !hostPart.any { it.isLetterOrDigit() }) return null

        // Split raw path and query without decoding/re-encoding percent-encoded characters.
        val withoutFragment = withScheme.substringBefore('#')
        val queryIdx = withoutFragment.indexOf('?')
        val basePart = if (queryIdx >= 0) withoutFragment.substring(0, queryIdx) else withoutFragment
        val queryPart = if (queryIdx >= 0) withoutFragment.substring(queryIdx) else ""

        val schemePrefix = "$scheme://"
        val pathStart = basePart.indexOf('/', schemePrefix.length)
        val rawPath = if (pathStart >= 0) basePart.substring(pathStart) else ""
        val origin = if (pathStart >= 0) basePart.substring(0, pathStart) else basePart

        val normalizedPath = when {
            rawPath.isEmpty() || rawPath == "/" -> "/manifest.json"
            rawPath.endsWith("/manifest.json", ignoreCase = true) -> rawPath
            rawPath.endsWith("/") -> "${rawPath}manifest.json"
            else -> "$rawPath/manifest.json"
        }

        // Validate basic URI structure without modifying percent encoding.
        val result = "$origin$normalizedPath$queryPart"
        val valid = runCatching {
            val uri = URI(result)
            !uri.host.isNullOrBlank() || authority.contains(':')
        }.getOrDefault(false)
        return if (valid) result else null
    }

    /**
     * Extracts the transport base URL by stripping trailing `/manifest.json` and trailing `/`
     * while preserving configured path segments and percent-encoding intact.
     */
    fun transportBaseUrl(manifestUrl: String): String {
        val withoutQuery = manifestUrl.substringBefore('?').substringBefore('#').trim()
        val stripped = if (withoutQuery.endsWith("/manifest.json", ignoreCase = true)) {
            withoutQuery.substring(0, withoutQuery.length - "/manifest.json".length)
        } else {
            withoutQuery
        }
        return stripped.trimEnd('/')
    }

    /**
     * Masks configured path segments, query parameters, and credentials so private tokens
     * or Debrid API keys are never shown on screen or written to logs.
     */
    fun maskUrl(url: String): String {
        val trimmed = url.trim()
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx <= 0) return "•••"
        val scheme = trimmed.substring(0, schemeIdx).lowercase(Locale.US)
        val rest = trimmed.substring(schemeIdx + 3).substringBefore('#')
        val queryIdx = rest.indexOf('?')
        val hasQuery = queryIdx >= 0
        val beforeQuery = if (hasQuery) rest.substring(0, queryIdx) else rest
        val slashIdx = beforeQuery.indexOf('/')
        val rawAuthority = if (slashIdx >= 0) beforeQuery.substring(0, slashIdx) else beforeQuery
        val rawPath = if (slashIdx >= 0) beforeQuery.substring(slashIdx) else ""
        // Strip any user:pass@ prefix.
        val safeAuthority = rawAuthority.substringAfterLast('@').ifBlank { "•••" }

        val pathNoManifest = if (rawPath.endsWith("/manifest.json", ignoreCase = true)) {
            rawPath.substring(0, rawPath.length - "/manifest.json".length)
        } else {
            rawPath
        }
        val hasConfigPath = pathNoManifest.trim('/').isNotEmpty()
        val suffix = if (rawPath.endsWith("/manifest.json", ignoreCase = true)) "/manifest.json" else ""
        return when {
            hasConfigPath || hasQuery -> "$scheme://$safeAuthority/•••$suffix"
            else -> "$scheme://$safeAuthority$suffix"
        }
    }

    /** RFC 3986 percent-encoding for a single URL path segment (spaces become `%20`). */
    fun encodePathSegment(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val isUnreserved = (c in 'a'.code..'z'.code) ||
                (c in 'A'.code..'Z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
            if (isUnreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_DIGITS[(c shr 4) and 0x0F])
                sb.append(HEX_DIGITS[c and 0x0F])
            }
        }
        return sb.toString()
    }

    fun encodeQueryValue(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private val HEX_DIGITS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9',
        'A', 'B', 'C', 'D', 'E', 'F'
    )
}

object StremioSubjectId {
    private const val PREFIX = "stremio:"

    fun encode(type: String, metaId: String): String {
        val normType = type.trim().lowercase(Locale.US).ifEmpty { "movie" }
        return "$PREFIX$normType:${metaId.trim()}"
    }

    /** Returns (type, metaId) if valid, or null otherwise. Preserves colons inside metaId (e.g. `kitsu:12345`). */
    fun decode(subjectId: String): Pair<String, String>? {
        val trimmed = subjectId.trim()
        if (!trimmed.startsWith(PREFIX, ignoreCase = true)) return null
        val rest = trimmed.substring(PREFIX.length)
        val colon = rest.indexOf(':')
        if (colon <= 0 || colon >= rest.lastIndex) return null
        val type = rest.substring(0, colon).trim().lowercase(Locale.US)
        val metaId = rest.substring(colon + 1).trim()
        if (type.isEmpty() || metaId.isEmpty()) return null
        return type to metaId
    }
}

object StremioParser {
    val SUPPORTED_TYPES: Set<String> = setOf("movie", "series", "anime", "channel", "tv")

    private val INFO_HASH_HEX = Regex("""^[0-9a-fA-F]{40}$""")
    private val INFO_HASH_BASE32 = Regex("""^[A-Za-z2-7]{32}$""")
    private val SEEDERS_EMOJI_RE = Regex("""(?:👤|🌱)\s*(\d+)""")
    private val SEEDERS_TEXT_RE = Regex("""(?i)(?:\bseed(?:er)?s?\b\s*[:=]?\s*(\d+)|(\d+)\s*\bseed(?:er)?s?\b|\bS\s*:\s*(\d+))""")

    fun displayTypeLabel(type: String): String = when (type.trim().lowercase(Locale.US)) {
        "movie" -> "Movies"
        "series" -> "Series"
        "anime" -> "Anime"
        "channel" -> "Channels"
        "tv" -> "TV"
        else -> type.replaceFirstChar { it.titlecase(Locale.US) }
    }

    private fun JSONObject.optNonEmptyString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val v = opt(key)
        return when (v) {
            is String -> v.trim().ifEmpty { null }
            is Number -> v.toString()
            else -> null
        }
    }

    private fun JSONObject.optStringList(key: String): List<String> {
        val raw = opt(key) ?: return emptyList()
        return when (raw) {
            is JSONArray -> buildList {
                for (i in 0 until raw.length()) {
                    val s = raw.optString(i, "").trim()
                    if (s.isNotEmpty() && !raw.isNull(i)) add(s)
                }
            }
            is String -> raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            else -> emptyList()
        }
    }

    private fun JSONObject.optNullableStringList(key: String): List<String>? {
        if (!has(key) || isNull(key)) return null
        return optStringList(key)
    }

    fun parseManifest(jsonText: String): StremioManifest {
        val root = try {
            JSONObject(jsonText.trim())
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid manifest: response is not valid JSON.")
        }

        val id = root.optNonEmptyString("id")
            ?: throw IllegalArgumentException("Invalid manifest: missing 'id'.")
        val name = root.optNonEmptyString("name")
            ?: throw IllegalArgumentException("Invalid manifest: missing 'name'.")
        val version = root.optNonEmptyString("version") ?: "0.0.0"
        val description = root.optNonEmptyString("description").orEmpty()
        val logo = root.optNonEmptyString("logo")
        val types = root.optStringList("types").map { it.lowercase(Locale.US) }.distinct()
        val idPrefixes = root.optStringList("idPrefixes").distinct()

        val resources = mutableListOf<StremioResource>()
        val resArr = root.optJSONArray("resources")
        if (resArr != null) {
            for (i in 0 until resArr.length()) {
                val item = resArr.opt(i) ?: continue
                when (item) {
                    is String -> {
                        val rName = item.trim()
                        if (rName.isNotEmpty()) resources.add(StremioResource(name = rName))
                    }
                    is JSONObject -> {
                        val rName = item.optNonEmptyString("name") ?: continue
                        val rTypes = item.optNullableStringList("types")?.map { it.lowercase(Locale.US) }?.distinct()
                        val rPrefixes = item.optNullableStringList("idPrefixes")?.distinct()
                        resources.add(StremioResource(name = rName, types = rTypes, idPrefixes = rPrefixes))
                    }
                }
            }
        }

        val catalogs = mutableListOf<StremioCatalog>()
        val catArr = root.optJSONArray("catalogs")
        if (catArr != null) {
            for (i in 0 until catArr.length()) {
                val o = catArr.optJSONObject(i) ?: continue
                val cType = o.optNonEmptyString("type")?.lowercase(Locale.US) ?: continue
                val cId = o.optNonEmptyString("id") ?: continue
                val cName = o.optNonEmptyString("name") ?: cId

                val extrasByName = LinkedHashMap<String, StremioCatalogExtra>()
                val extraArr = o.optJSONArray("extra")
                if (extraArr != null) {
                    for (j in 0 until extraArr.length()) {
                        val ex = extraArr.optJSONObject(j) ?: continue
                        val exName = ex.optNonEmptyString("name") ?: continue
                        val req = ex.optBoolean("isRequired", false)
                        val opts = ex.optStringList("options")
                        val limit = ex.optInt("optionsLimit", 1).coerceAtLeast(1)
                        extrasByName[exName.lowercase(Locale.US)] = StremioCatalogExtra(
                            name = exName,
                            isRequired = req,
                            options = opts,
                            optionsLimit = limit
                        )
                    }
                }
                // Legacy Stremio manifest fields: extraSupported / extraRequired / genres
                val legacyGenres = o.optStringList("genres")
                val legacyRequired = o.optStringList("extraRequired").mapTo(HashSet()) { it.lowercase(Locale.US) }
                val legacySupported = o.optStringList("extraSupported")
                for (exName in legacySupported) {
                    val key = exName.lowercase(Locale.US)
                    if (key !in extrasByName) {
                        extrasByName[key] = StremioCatalogExtra(
                            name = exName,
                            isRequired = key in legacyRequired,
                            options = if (key == "genre") legacyGenres else emptyList()
                        )
                    }
                }
                for (reqKey in legacyRequired) {
                    val existing = extrasByName[reqKey]
                    if (existing != null) {
                        extrasByName[reqKey] = existing.copy(isRequired = true)
                    } else {
                        extrasByName[reqKey] = StremioCatalogExtra(
                            name = reqKey,
                            isRequired = true,
                            options = if (reqKey == "genre") legacyGenres else emptyList()
                        )
                    }
                }
                if (legacyGenres.isNotEmpty()) {
                    val existing = extrasByName["genre"]
                    if (existing != null && existing.options.isEmpty()) {
                        extrasByName["genre"] = existing.copy(options = legacyGenres)
                    } else if (existing == null) {
                        extrasByName["genre"] = StremioCatalogExtra(name = "genre", options = legacyGenres)
                    }
                }

                catalogs.add(
                    StremioCatalog(
                        type = cType,
                        id = cId,
                        name = cName,
                        extra = extrasByName.values.toList()
                    )
                )
            }
        }

        if (resources.isEmpty() && catalogs.isEmpty()) {
            throw IllegalArgumentException("Invalid manifest: addon declares no resources or catalogs.")
        }

        return StremioManifest(
            id = id,
            name = name,
            version = version,
            description = description,
            logo = logo,
            types = types,
            idPrefixes = idPrefixes,
            resources = resources,
            catalogs = catalogs
        )
    }

    fun manifestToJson(m: StremioManifest): JSONObject = JSONObject().apply {
        put("id", m.id)
        put("name", m.name)
        put("version", m.version)
        if (m.description.isNotEmpty()) put("description", m.description)
        if (!m.logo.isNullOrBlank()) put("logo", m.logo)
        put("types", JSONArray(m.types))
        if (m.idPrefixes.isNotEmpty()) put("idPrefixes", JSONArray(m.idPrefixes))
        put("resources", JSONArray().apply {
            for (r in m.resources) {
                if (r.types == null && r.idPrefixes == null) {
                    put(r.name)
                } else {
                    put(JSONObject().apply {
                        put("name", r.name)
                        if (r.types != null) put("types", JSONArray(r.types))
                        if (r.idPrefixes != null) put("idPrefixes", JSONArray(r.idPrefixes))
                    })
                }
            }
        })
        put("catalogs", JSONArray().apply {
            for (c in m.catalogs) {
                put(JSONObject().apply {
                    put("type", c.type)
                    put("id", c.id)
                    put("name", c.name)
                    if (c.extra.isNotEmpty()) {
                        put("extra", JSONArray().apply {
                            for (ex in c.extra) {
                                put(JSONObject().apply {
                                    put("name", ex.name)
                                    if (ex.isRequired) put("isRequired", true)
                                    if (ex.options.isNotEmpty()) put("options", JSONArray(ex.options))
                                    if (ex.optionsLimit != 1) put("optionsLimit", ex.optionsLimit)
                                })
                            }
                        })
                    }
                })
            }
        })
    }

    /**
     * Builds a Stremio catalog URL for browsing, paging (`skip`), genre filtering, or searching.
     * Returns null if a requested extra is unsupported or a required extra cannot be supplied.
     */
    fun buildCatalogUrl(
        baseUrl: String,
        catalog: StremioCatalog,
        search: String? = null,
        skip: Int = 0,
        genre: String? = null
    ): String? {
        val cleanBase = baseUrl.trimEnd('/')
        val extras = mutableListOf<Pair<String, String>>()

        if (!search.isNullOrBlank()) {
            if (!catalog.supportsExtra("search")) return null
            extras.add("search" to search.trim())
        }

        if (!genre.isNullOrBlank()) {
            if (catalog.supportsExtra("genre")) {
                extras.add("genre" to genre.trim())
            }
        } else if (search.isNullOrBlank() && catalog.requiresExtra("genre")) {
            val defaultGenre = catalog.defaultGenreOption() ?: return null
            extras.add("genre" to defaultGenre)
        }

        if (skip > 0) {
            if (!catalog.supportsExtra("skip")) return null
            extras.add("skip" to skip.toString())
        }

        // Verify every required extra is supplied; skip catalogs requiring unknown extras.
        val suppliedKeys = extras.mapTo(HashSet()) { it.first.lowercase(Locale.US) }
        for (ex in catalog.extra) {
            if (ex.isRequired && ex.name.lowercase(Locale.US) !in suppliedKeys) {
                return null
            }
        }

        val typeSeg = StremioUrl.encodePathSegment(catalog.type)
        val idSeg = StremioUrl.encodePathSegment(catalog.id)
        return if (extras.isEmpty()) {
            "$cleanBase/catalog/$typeSeg/$idSeg.json"
        } else {
            val extraPart = extras.joinToString("&") { (k, v) ->
                "${StremioUrl.encodePathSegment(k)}=${StremioUrl.encodePathSegment(v)}"
            }
            "$cleanBase/catalog/$typeSeg/$idSeg/$extraPart.json"
        }
    }

    fun buildMetaUrl(baseUrl: String, type: String, metaId: String): String =
        "${baseUrl.trimEnd('/')}/meta/${StremioUrl.encodePathSegment(type)}/${StremioUrl.encodePathSegment(metaId)}.json"

    fun buildStreamUrl(baseUrl: String, type: String, videoId: String): String =
        "${baseUrl.trimEnd('/')}/stream/${StremioUrl.encodePathSegment(type)}/${StremioUrl.encodePathSegment(videoId)}.json"

    fun buildSubtitlesUrl(baseUrl: String, type: String, videoId: String): String =
        "${baseUrl.trimEnd('/')}/subtitles/${StremioUrl.encodePathSegment(type)}/${StremioUrl.encodePathSegment(videoId)}.json"

    fun parseCatalogResponse(
        jsonText: String,
        providerLabel: String,
        defaultType: String
    ): List<ProviderCatalogItem> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val metas = root.optJSONArray("metas") ?: return emptyList()
        val out = ArrayList<ProviderCatalogItem>(metas.length().coerceAtMost(100))
        val seen = HashSet<String>()
        for (i in 0 until metas.length()) {
            if (out.size >= 100) break
            val m = metas.optJSONObject(i) ?: continue
            val metaId = m.optNonEmptyString("id") ?: continue
            val itemType = (m.optNonEmptyString("type") ?: defaultType).lowercase(Locale.US)
            if (itemType !in SUPPORTED_TYPES) continue
            val title = m.optNonEmptyString("name") ?: continue
            val subjectId = StremioSubjectId.encode(itemType, metaId)
            if (!seen.add(subjectId)) continue

            val releaseInfo = m.optNonEmptyString("releaseInfo") ?: m.optNonEmptyString("year")
            val year = MetadataParser.extractYear(releaseInfo)
            val poster = MetadataParser.upgradePosterUrl(
                m.optNonEmptyString("poster") ?: m.optNonEmptyString("background")
            )
            val rating = m.optNonEmptyString("imdbRating")
                ?.takeIf { it.toDoubleOrNull()?.let { d -> d > 0.0 } == true }
            val isSeries = itemType == "series" || itemType == "anime"

            out.add(
                ProviderCatalogItem(
                    id = subjectId,
                    provider = providerLabel,
                    title = title,
                    year = year,
                    series = isSeries,
                    image = poster,
                    rating = rating
                )
            )
        }
        return out
    }

    fun parseMetaResponse(
        jsonText: String,
        subjectId: String,
        providerLabel: String,
        fallbackType: String,
        fallbackMetaId: String
    ): StremioMeta? {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val meta = root.optJSONObject("meta") ?: return null
        val metaId = meta.optNonEmptyString("id") ?: fallbackMetaId
        val type = (meta.optNonEmptyString("type") ?: fallbackType).lowercase(Locale.US)
        val title = meta.optNonEmptyString("name") ?: metaId
        val releaseInfo = meta.optNonEmptyString("releaseInfo") ?: meta.optNonEmptyString("year")
        val year = MetadataParser.extractYear(releaseInfo).ifBlank { null }
        val runtime = meta.optNonEmptyString("runtime")
        val rating = meta.optNonEmptyString("imdbRating")
            ?.takeIf { it.toDoubleOrNull()?.let { d -> d > 0.0 } == true }
        val genres = meta.optStringList("genres").ifEmpty { meta.optStringList("genre") }
        val description = meta.optNonEmptyString("description")
        val image = MetadataParser.upgradePosterUrl(
            meta.optNonEmptyString("poster") ?: meta.optNonEmptyString("background")
        )
        val imdbId = metaId.takeIf { it.startsWith("tt", ignoreCase = true) }

        val parsedVideos = parseVideos(meta.optJSONArray("videos"))
        val isSeries = parsedVideos.isNotEmpty() || type == "series"
        val videoIds = LinkedHashMap<Pair<Int, Int>, String>()
        val episodesBySeason = LinkedHashMap<Int, MutableList<Int>>()

        for (v in parsedVideos) {
            val epList = episodesBySeason.getOrPut(v.season) { mutableListOf() }
            if (v.episode !in epList) {
                epList.add(v.episode)
                videoIds[v.season to v.episode] = v.id
            }
        }

        // Order regular seasons 1..N first, then Season 0 (Specials) at the end so Season 1 is default.
        val sortedSeasons = episodesBySeason.entries
            .sortedBy { if (it.key == 0) Int.MAX_VALUE else it.key }
            .map { (seasonNum, eps) ->
                ProviderSeason(number = seasonNum, episodes = eps.sorted())
            }

        val details = ProviderDetails(
            id = subjectId,
            provider = providerLabel,
            title = title,
            year = year,
            duration = runtime,
            rating = rating,
            genres = genres,
            description = description,
            image = image,
            series = isSeries,
            seasons = sortedSeasons,
            imdbId = imdbId
        )
        return StremioMeta(details = details, type = type, metaId = metaId, videoIds = videoIds)
    }

    /**
     * Parses `meta.videos`, preserving each episode's exact `id`, handling season 0 (specials),
     * and assigning season 1 / sequential episode numbers when season or episode fields are omitted.
     */
    fun parseVideos(videosArr: JSONArray?): List<StremioVideo> {
        if (videosArr == null || videosArr.length() == 0) return emptyList()
        val out = ArrayList<StremioVideo>(videosArr.length())
        val nextEpPerSeason = HashMap<Int, Int>()

        for (i in 0 until videosArr.length()) {
            val v = videosArr.optJSONObject(i) ?: continue
            val vid = v.optNonEmptyString("id") ?: continue

            val rawSeason = when (val sVal = v.opt("season")) {
                is Number -> sVal.toInt()
                is String -> sVal.trim().toIntOrNull()
                else -> null
            }
            val season = if (rawSeason != null && rawSeason >= 0) rawSeason else 1

            val rawEpisode = when (val eVal = v.opt("episode")) {
                is Number -> eVal.toInt()
                is String -> eVal.trim().toIntOrNull()
                else -> null
            } ?: when (val nVal = v.opt("number")) {
                is Number -> nVal.toInt()
                is String -> nVal.trim().toIntOrNull()
                else -> null
            }

            val autoNext = (nextEpPerSeason[season] ?: 0) + 1
            val episode = if (rawEpisode != null && rawEpisode > 0) rawEpisode else autoNext
            nextEpPerSeason[season] = maxOf(nextEpPerSeason[season] ?: 0, episode)

            val title = v.optNonEmptyString("title") ?: v.optNonEmptyString("name").orEmpty()
            out.add(StremioVideo(id = vid, season = season, episode = episode, title = title))
        }
        return out
    }

    /**
     * Builds a magnet URI from a Stremio `infoHash` and optional `sources` tracker list.
     * Supports 40-char hex and 32-char base32 info hashes.
     */
    fun buildMagnetUri(
        infoHash: String,
        displayName: String? = null,
        sources: List<String> = emptyList()
    ): String? {
        val cleanHash = infoHash.trim()
        if (!INFO_HASH_HEX.matches(cleanHash) && !INFO_HASH_BASE32.matches(cleanHash)) {
            return null
        }
        val sb = StringBuilder("magnet:?xt=urn:btih:")
        sb.append(cleanHash.lowercase(Locale.US))
        val cleanName = displayName?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanName != null) {
            sb.append("&dn=").append(StremioUrl.encodeQueryValue(cleanName))
        }
        val seenTrackers = LinkedHashSet<String>()
        for (src in sources) {
            val trimmed = src.trim()
            if (trimmed.startsWith("tracker:", ignoreCase = true)) {
                val trackerUrl = trimmed.substring("tracker:".length).trim()
                if (trackerUrl.isNotEmpty() && seenTrackers.add(trackerUrl)) {
                    sb.append("&tr=").append(StremioUrl.encodeQueryValue(trackerUrl))
                }
            }
        }
        return sb.toString()
    }

    fun parseSeeders(text: String): Int {
        SEEDERS_EMOJI_RE.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        val m = SEEDERS_TEXT_RE.find(text) ?: return 0
        for (g in 1..3) {
            m.groupValues.getOrNull(g)?.toIntOrNull()?.let { return it }
        }
        return 0
    }

    fun detectStreamType(url: String, combinedText: String = ""): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return when {
            path.endsWith(".m3u8") || path.contains(".m3u8/") -> "m3u8"
            path.endsWith(".mpd") || path.contains(".mpd/") -> "mpd"
            combinedText.contains("m3u8", ignoreCase = true) -> "m3u8"
            combinedText.contains(".mpd", ignoreCase = true) -> "mpd"
            else -> null
        }
    }

    fun parseStreamsResponse(
        jsonText: String,
        addonName: String,
        showTorrents: Boolean,
        canOpenExternal: (String) -> Boolean = { true },
        maxPerAddon: Int = 60
    ): ParsedStreamsResult {
        val root = runCatching { JSONObject(jsonText) }.getOrNull()
            ?: return ParsedStreamsResult(emptyList(), emptyList(), 0)
        val arr = root.optJSONArray("streams")
            ?: return ParsedStreamsResult(emptyList(), emptyList(), 0)

        val streams = mutableListOf<ProviderStream>()
        val subtitles = mutableListOf<ProviderSubtitle>()
        var hiddenTorrents = 0

        for (i in 0 until arr.length()) {
            if (streams.size >= maxPerAddon) break
            val obj = arr.optJSONObject(i) ?: continue

            val rawName = obj.optNonEmptyString("name").orEmpty()
            val rawTitle = obj.optNonEmptyString("title").orEmpty()
            val rawDesc = obj.optNonEmptyString("description").orEmpty()
            val hints = obj.optJSONObject("behaviorHints")
            val hintFilename = hints?.optNonEmptyString("filename").orEmpty()
            val hintVideoSize = hints?.optLong("videoSize", 0L)?.coerceAtLeast(0L) ?: 0L

            val combinedMeta = listOf(rawName, rawTitle, rawDesc, hintFilename)
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            val badges = MetadataParser.parseBadges(combinedMeta)
            val sizeBytes = if (hintVideoSize > 0L) hintVideoSize else MetadataParser.parseSizeBytes(combinedMeta)
            val seeders = parseSeeders(combinedMeta)
            val filename = hintFilename.ifEmpty {
                (rawTitle.ifEmpty { rawDesc }).lineSequence().firstOrNull()?.trim().orEmpty()
            }
            val serverLabel = rawName.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: addonName

            // Extract embedded stream subtitles
            val streamSubs = parseSubtitlesArray(obj.optJSONArray("subtitles"), addonName)
            subtitles.addAll(streamSubs)
            val firstSubUrl = streamSubs.firstOrNull()?.url

            val directUrl = obj.optNonEmptyString("url")
            val infoHash = obj.optNonEmptyString("infoHash")
            val externalUrl = obj.optNonEmptyString("externalUrl")
            val ytId = obj.optNonEmptyString("ytId")

            when {
                !directUrl.isNullOrBlank() &&
                    (directUrl.startsWith("http://", ignoreCase = true) ||
                        directUrl.startsWith("https://", ignoreCase = true)) -> {
                    val headers = parseProxyHeaders(hints)
                    val streamType = detectStreamType(directUrl, combinedMeta)
                    val sourceBadge = badges.source ?: when (streamType) {
                        "m3u8" -> "HLS"
                        "mpd" -> "DASH"
                        else -> null
                    }
                    streams.add(
                        ProviderStream(
                            url = directUrl,
                            server = serverLabel,
                            addon = addonName,
                            filename = filename,
                            resolution = badges.resolution,
                            codec = badges.codec,
                            source = sourceBadge,
                            hdr = badges.hdr,
                            imax = badges.imax,
                            language = badges.language,
                            sizeBytes = sizeBytes,
                            headers = headers,
                            subtitleUrl = firstSubUrl,
                            isTorrent = false,
                            seeders = seeders,
                            streamType = streamType,
                            isExternal = false
                        )
                    )
                }

                !infoHash.isNullOrBlank() -> {
                    val sources = obj.optStringList("sources")
                    val magnet = buildMagnetUri(infoHash, filename.ifBlank { serverLabel }, sources) ?: continue
                    if (!showTorrents) {
                        hiddenTorrents++
                        continue
                    }
                    val fileIdx = if (obj.has("fileIdx") && !obj.isNull("fileIdx")) {
                        obj.optInt("fileIdx", -1).takeIf { it >= 0 }
                    } else null
                    streams.add(
                        ProviderStream(
                            url = magnet,
                            server = serverLabel,
                            addon = addonName,
                            filename = filename,
                            resolution = badges.resolution,
                            codec = badges.codec,
                            source = badges.source ?: "Torrent",
                            hdr = badges.hdr,
                            imax = badges.imax,
                            language = badges.language,
                            sizeBytes = sizeBytes,
                            headers = emptyList(),
                            subtitleUrl = firstSubUrl,
                            isTorrent = true,
                            seeders = seeders,
                            streamType = null,
                            isExternal = false,
                            fileIdx = fileIdx
                        )
                    )
                }

                !ytId.isNullOrBlank() -> {
                    val ytUrl = "https://www.youtube.com/watch?v=${StremioUrl.encodeQueryValue(ytId)}"
                    if (!canOpenExternal(ytUrl)) continue
                    streams.add(
                        ProviderStream(
                            url = ytUrl,
                            server = serverLabel,
                            addon = addonName,
                            filename = filename,
                            resolution = badges.resolution,
                            codec = badges.codec,
                            source = "YouTube",
                            hdr = badges.hdr,
                            imax = badges.imax,
                            language = badges.language,
                            sizeBytes = 0L,
                            subtitleUrl = firstSubUrl,
                            isTorrent = false,
                            seeders = 0,
                            isExternal = true
                        )
                    )
                }

                !externalUrl.isNullOrBlank() &&
                    (externalUrl.startsWith("http://", ignoreCase = true) ||
                        externalUrl.startsWith("https://", ignoreCase = true)) -> {
                    if (!canOpenExternal(externalUrl)) continue
                    streams.add(
                        ProviderStream(
                            url = externalUrl,
                            server = serverLabel,
                            addon = addonName,
                            filename = filename,
                            resolution = badges.resolution,
                            codec = badges.codec,
                            source = badges.source ?: "External",
                            hdr = badges.hdr,
                            imax = badges.imax,
                            language = badges.language,
                            sizeBytes = 0L,
                            subtitleUrl = firstSubUrl,
                            isTorrent = false,
                            seeders = 0,
                            isExternal = true
                        )
                    )
                }
            }
        }

        return ParsedStreamsResult(
            streams = streams,
            subtitles = mergeSubtitles(subtitles),
            hiddenTorrentCount = hiddenTorrents
        )
    }

    private fun parseProxyHeaders(hints: JSONObject?): List<Pair<String, String>> {
        val reqHeaders = hints?.optJSONObject("proxyHeaders")?.optJSONObject("request") ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        val keys = reqHeaders.keys()
        while (keys.hasNext()) {
            val k = keys.next()?.trim().orEmpty()
            if (k.isEmpty()) continue
            val v = reqHeaders.opt(k)?.toString()?.trim().orEmpty()
            if (v.isNotEmpty() && !k.contains('\r') && !k.contains('\n') && !v.contains('\r') && !v.contains('\n')) {
                out.add(k to v)
            }
        }
        return out
    }

    fun parseSubtitlesResponse(jsonText: String, addonName: String): List<ProviderSubtitle> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        return parseSubtitlesArray(root.optJSONArray("subtitles"), addonName)
    }

    private fun parseSubtitlesArray(arr: JSONArray?, addonName: String): List<ProviderSubtitle> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<ProviderSubtitle>(arr.length().coerceAtMost(40))
        for (i in 0 until arr.length()) {
            if (out.size >= 40) break
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optNonEmptyString("url") ?: continue
            if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
                continue
            }
            val lang = o.optNonEmptyString("lang") ?: o.optNonEmptyString("id") ?: "Subtitle"
            val label = if (addonName.isNotBlank() && !lang.contains(addonName, ignoreCase = true)) {
                "$lang ($addonName)"
            } else {
                lang
            }
            out.add(ProviderSubtitle(name = label, url = url))
        }
        return out
    }

    fun mergeSubtitles(vararg lists: List<ProviderSubtitle>): List<ProviderSubtitle> {
        val seen = HashSet<String>()
        val out = mutableListOf<ProviderSubtitle>()
        for (list in lists) {
            for (sub in list) {
                val key = sub.url.trim().lowercase(Locale.US)
                if (key.isNotEmpty() && seen.add(key)) {
                    out.add(sub)
                }
            }
        }
        return out
    }
}
