package com.moviebox.tv.backend.stremio

import com.moviebox.tv.backend.MetadataParser
import com.moviebox.tv.backend.ProviderCatalogItem
import com.moviebox.tv.backend.ProviderDetails
import com.moviebox.tv.backend.ProviderSeason
import com.moviebox.tv.backend.ProviderStream
import com.moviebox.tv.backend.ProviderSubtitle
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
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

    fun isDedicatedSearch(): Boolean = requiresExtra("search")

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
     * that blocks searching (in Stremio, `genre` is omitted when `search` is supplied).
     */
    fun isSearchable(): Boolean {
        if (!supportsExtra("search")) return false
        for (ex in extra) {
            if (!ex.isRequired) continue
            if (ex.name.equals("search", ignoreCase = true)) continue
            if (ex.name.equals("genre", ignoreCase = true)) continue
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
            if (effectiveTypes.isNotEmpty() && effectiveTypes.none { StremioParser.typesMatch(it, targetType) }) {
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

    /**
     * Permissive stream-query check for IMDb (`tt...`) titles (such as Cinemeta results):
     * addons that ship their own catalog often declare custom top-level `idPrefixes` even though
     * their `/stream/{type}/{tt...}.json` endpoint still resolves IMDb titles.
     */
    fun supportsStreamFallback(type: String, id: String): Boolean {
        if (!id.startsWith("tt", ignoreCase = true)) return false
        val targetType = type.trim().lowercase(Locale.US)
        val matching = resources.filter { it.name.equals("stream", ignoreCase = true) }
        if (matching.isEmpty()) return false
        for (res in matching) {
            val effectiveTypes = res.types ?: types
            if (effectiveTypes.isEmpty() || effectiveTypes.any { StremioParser.typesMatch(it, targetType) }) {
                return true
            }
        }
        return false
    }

    fun browsableCatalogs(): List<StremioCatalog> =
        catalogs.filter { it.type.isNotBlank() && it.isBrowsable() }

    fun searchableCatalogs(): List<StremioCatalog> =
        catalogs.filter { it.type.isNotBlank() && it.isSearchable() }

    /**
     * Fallback search catalogs for addons that omit `extra: [{"name":"search"}]` in their manifest
     * yet still accept `/catalog/{type}/{id}/search={query}.json`.
     * Picks `top` (or the first catalog) per distinct type.
     */
    fun fallbackSearchCatalogs(): List<StremioCatalog> {
        val eligible = catalogs.filter { cat ->
            cat.type.isNotBlank() && cat.extra.none { ex ->
                ex.isRequired &&
                    !ex.name.equals("search", ignoreCase = true) &&
                    !ex.name.equals("genre", ignoreCase = true)
            }
        }
        if (eligible.isEmpty()) return emptyList()
        val byType = LinkedHashMap<String, MutableList<StremioCatalog>>()
        for (cat in eligible) {
            byType.getOrPut(cat.type.lowercase(Locale.US)) { mutableListOf() }.add(cat)
        }
        val out = mutableListOf<StremioCatalog>()
        for (group in byType.values) {
            val preferred = group.firstOrNull { it.id.equals("top", ignoreCase = true) } ?: group.first()
            out.add(preferred)
        }
        return out
    }

    fun hasCatalogSource(): Boolean =
        browsableCatalogs().isNotEmpty() || searchableCatalogs().isNotEmpty() || catalogs.any { it.type.isNotBlank() }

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

    /** Core catalog/meta addon (Cinemeta) stays installed and enabled, matching Moviebox-Desktop. */
    fun isCore(): Boolean =
        id.equals("com.linvo.cinemeta", ignoreCase = true) ||
            manifestUrl.contains("v3-cinemeta.strem.io", ignoreCase = true)
}

data class StremioCatalogPreset(
    val label: String,
    val addon: InstalledStremioAddon,
    val catalog: StremioCatalog
)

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
     * - trims surrounding whitespace, quotes, and angle brackets
     * - accepts `https://`, `http://` (for LAN addons), `stremio://` (converted to `https://`),
     *   and bare domain URLs (defaulting to `https://`)
     * - strips trailing `/configure` before appending `/manifest.json`
     * - preserves configured path segments verbatim, including percent-encoded characters
     */
    fun normalizeManifestUrl(raw: String): String? {
        val trimmed = raw.trim().trim('"', '\'', '<', '>').trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it.code < 32 || it.code == 127 }) return null

        val withScheme = when {
            trimmed.startsWith("stremio://", ignoreCase = true) ->
                "https://" + trimmed.substring("stremio://".length)
            trimmed.startsWith("https://", ignoreCase = true) ->
                "https://" + trimmed.substring("https://".length)
            trimmed.startsWith("http://", ignoreCase = true) ->
                "http://" + trimmed.substring("http://".length)
            !trimmed.contains("://") && trimmed.substringBefore('/').contains('.') ->
                "https://$trimmed"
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
        var rawPath = if (pathStart >= 0) basePart.substring(pathStart) else ""
        val origin = if (pathStart >= 0) basePart.substring(0, pathStart) else basePart

        // Strip trailing /configure or /configure/ (users frequently paste Stremio configure links).
        val pathTrimmedSlash = rawPath.trimEnd('/')
        if (pathTrimmedSlash.endsWith("/configure", ignoreCase = true)) {
            rawPath = pathTrimmedSlash.substring(0, pathTrimmedSlash.length - "/configure".length)
        }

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

    /** Like [encodePathSegment] but keeps ":" raw, as official clients and static addons expect. */
    fun encodeIdSegment(value: String): String = encodePathSegment(value).replace("%3A", ":")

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
        val rest = if (trimmed.startsWith(PREFIX, ignoreCase = true)) {
            trimmed.substring(PREFIX.length)
        } else {
            // Also accept Moviebox-Desktop `<type>:<metaId>` format (e.g. `movie:tt1234567`).
            val firstColon = trimmed.indexOf(':')
            if (firstColon <= 0) return null
            val maybeType = trimmed.substring(0, firstColon).trim().lowercase(Locale.US)
            if (maybeType !in StremioParser.SUPPORTED_TYPES) return null
            trimmed
        }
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

    /** Public trackers appended to magnets (ported from Moviebox-Desktop torrent.rs). */
    val DEFAULT_TRACKERS: List<String> = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://tracker.bittor.pw:1337/announce",
        "udp://public.popcorn-tracker.org:6969/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "udp://tracker.moeking.me:6969/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker1.bt.moack.co.kr:80/announce",
        "http://tracker.opentrackr.org:1337/announce",
        "wss://tracker.openwebtorrent.com"
    )

    private const val MAX_MAGNET_TRACKERS = 30

    private val INFO_HASH_HEX = Regex("""^[0-9a-fA-F]{40}$""")
    private val INFO_HASH_BASE32 = Regex("""^[A-Za-z2-7]{32}$""")
    private val SEEDERS_EMOJI_RE = Regex("""(?:👤|🌱)\s*(\d+)""")
    private val SEEDERS_TEXT_RE = Regex("""(?i)(?:\bseed(?:er)?s?\b\s*[:=]?\s*(\d+)|(\d+)\s*\bseed(?:er)?s?\b|\bS\s*:\s*(\d+))""")
    private val SEASON_EP_SXXEXX = Regex("""(?i)(?:^|[^a-z0-9])s(\d{1,2})[\s._-]*e(\d{1,3})(?:$|[^a-z0-9])""")
    private val SEASON_EP_NXM = Regex("""(?i)(?:^|[^a-z0-9])(\d{1,2})x(\d{1,3})(?:$|[^a-z0-9])""")
    private val SEASON_EP_WORDS = Regex("""(?i)\bseason[\s._-]*(\d{1,2})[\s._-]*(?:episode|ep)[\s._-]*(\d{1,3})\b""")
    private val MULTI_EP_PACK_RE = Regex("""(?i)(?:s\d{1,2}e\d{1,3}\s*[-–~]\s*e?\d{1,3}|complete|season\s*pack|\bs\d{1,2}\s*[-–]\s*s?\d{1,2}\b)""")
    private val DTS_HD_RE = Regex("""(?i)\bdts[\s._-]*hd(?:[\s._-]*ma)?\b""")
    private val EXPLICIT_RES_RE = Regex("""(?i)(?:^|[^0-9])(2160|1440|1080|720|576|480|360)p(?:$|[^a-z0-9])""")
    private val GENERIC_4K_RE = Regex("""(?i)(?:^|[^a-z0-9])(?:4k|uhd)(?:$|[^a-z0-9])""")
    private val GENERIC_FHD_RE = Regex("""(?i)(?:^|[^a-z0-9])fhd(?:$|[^a-z0-9])""")
    private val GENERIC_HD_RE = Regex("""(?i)(?:^|[^a-z0-9])hd(?:$|[^a-z0-9])""")
    private val GENERIC_SD_RE = Regex("""(?i)(?:^|[^a-z0-9])sd(?:$|[^a-z0-9])""")
    private val LOW_QUALITY_RE = Regex("""(?i)(?:^|[^a-z0-9])(?:hdcam|camrip|cam|hdts|telesync|ts|telecine|tc|dvdscr|screener|scr|workprint|r5)(?:$|[^a-z0-9])""")
    private val BLOCKED_PROXY_HEADERS = setOf("host", "content-length", "connection", "transfer-encoding", "accept-encoding")
    private const val MAX_BINGE_GROUP_LEN = 1024

    fun isSeriesType(type: String): Boolean = when (type.trim().lowercase(Locale.US)) {
        "series", "anime", "show", "shows", "drama" -> true
        else -> false
    }

    fun typesMatch(declaredType: String, targetType: String): Boolean {
        val d = declaredType.trim().lowercase(Locale.US)
        val t = targetType.trim().lowercase(Locale.US)
        if (d == t) return true
        val movieGroup = setOf("movie", "movies", "film", "films")
        val seriesGroup = setOf("series", "show", "shows", "tv")
        return (d in movieGroup && t in movieGroup) || (d in seriesGroup && t in seriesGroup)
    }

    fun displayTypeLabel(type: String): String = when (type.trim().lowercase(Locale.US)) {
        "movie", "movies" -> "Movies"
        "series", "show", "shows" -> "Series"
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

    private fun JSONObject.optFlexibleLong(key: String): Long {
        if (!has(key) || isNull(key)) return 0L
        return when (val v = opt(key)) {
            is Number -> v.toLong().coerceAtLeast(0L)
            is String -> v.trim().toDoubleOrNull()?.toLong()?.coerceAtLeast(0L) ?: 0L
            else -> 0L
        }
    }

    private fun JSONObject.optFlexibleNonNegInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val parsed = when (val v = opt(key)) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
        return parsed?.takeIf { it >= 0 }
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

        if (root.optJSONArray("scrapers") != null && !root.has("resources")) {
            throw IllegalArgumentException(
                "Invalid manifest: JavaScript scraper repositories are not supported. Use a Stremio addon URL."
            )
        }
        val name = root.optNonEmptyString("name") ?: root.optNonEmptyString("id")
            ?: throw IllegalArgumentException("Invalid manifest: missing 'name'.")
        val id = root.optNonEmptyString("id") ?: name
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
        genre: String? = null,
        allowFallbackSearch: Boolean = false
    ): String? {
        val cleanBase = baseUrl.trimEnd('/')
        val extras = mutableListOf<Pair<String, String>>()
        val isSearchQuery = !search.isNullOrBlank()

        if (isSearchQuery) {
            if (!catalog.supportsExtra("search") && !allowFallbackSearch) return null
            extras.add("search" to search!!.trim())
        }

        if (!genre.isNullOrBlank()) {
            if (catalog.supportsExtra("genre")) {
                extras.add("genre" to genre.trim())
            }
        } else if (!isSearchQuery && catalog.requiresExtra("genre")) {
            val defaultGenre = catalog.defaultGenreOption() ?: return null
            extras.add("genre" to defaultGenre)
        }

        if (skip > 0) {
            if (!catalog.supportsExtra("skip")) return null
            extras.add("skip" to skip.toString())
        }

        // Verify every required extra is supplied; during search, required `genre` does not block `search`.
        val suppliedKeys = extras.mapTo(HashSet()) { it.first.lowercase(Locale.US) }
        for (ex in catalog.extra) {
            if (!ex.isRequired) continue
            val key = ex.name.lowercase(Locale.US)
            if (key in suppliedKeys) continue
            if (isSearchQuery && key == "genre") continue
            return null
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
        "${baseUrl.trimEnd('/')}/meta/${StremioUrl.encodePathSegment(type)}/${StremioUrl.encodeIdSegment(metaId)}.json"

    fun buildStreamUrl(baseUrl: String, type: String, videoId: String): String =
        "${baseUrl.trimEnd('/')}/stream/${StremioUrl.encodePathSegment(type)}/${StremioUrl.encodeIdSegment(videoId)}.json"

    fun buildSubtitlesUrl(baseUrl: String, type: String, videoId: String): String =
        "${baseUrl.trimEnd('/')}/subtitles/${StremioUrl.encodePathSegment(type)}/${StremioUrl.encodeIdSegment(videoId)}.json"

    /**
     * Toggles `%3A` <-> `:` in the path portion of a Stremio resource URL.
     * Some addons expect raw colons (e.g. `tt1234567:1:2.json`) while others expect `%3A`.
     */
    fun buildAlternateColonUrl(url: String): String? {
        val schemeIdx = url.indexOf("://")
        if (schemeIdx <= 0) return null
        val pathStart = url.indexOf('/', schemeIdx + 3)
        if (pathStart < 0) return null
        val origin = url.substring(0, pathStart)
        val path = url.substring(pathStart)
        val replaced = when {
            path.contains("%3A", ignoreCase = true) ->
                path.replace("%3A", ":", ignoreCase = true)
            path.contains(':') ->
                path.replace(":", "%3A")
            else -> return null
        }
        val alt = origin + replaced
        return if (alt == url) null else alt
    }

    fun parseCatalogResponse(
        jsonText: String,
        providerLabel: String,
        defaultType: String
    ): List<ProviderCatalogItem> {
        val trimmed = jsonText.trim()
        val metas: JSONArray = when {
            trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
            else -> {
                val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyList()
                root.optJSONArray("metas")
                    ?: root.optJSONArray("items")
                    ?: root.optJSONArray("results")
            }
        } ?: return emptyList()

        val out = ArrayList<ProviderCatalogItem>(metas.length().coerceAtMost(100))
        val seen = HashSet<String>()
        for (i in 0 until metas.length()) {
            if (out.size >= 100) break
            val m = metas.optJSONObject(i) ?: continue
            val metaId = m.optNonEmptyString("id") ?: continue
            val itemType = (m.optNonEmptyString("type") ?: defaultType).trim().lowercase(Locale.US)
            if (itemType.isEmpty()) continue
            val title = m.optNonEmptyString("name") ?: m.optNonEmptyString("title") ?: continue
            val subjectId = StremioSubjectId.encode(itemType, metaId)
            if (!seen.add(subjectId)) continue

            val releaseInfo = m.optNonEmptyString("releaseInfo")
                ?: m.optNonEmptyString("year")
                ?: m.optNonEmptyString("released")
            val year = MetadataParser.extractYear(releaseInfo)
            val poster = MetadataParser.upgradePosterUrl(
                m.optNonEmptyString("poster")
                    ?: m.optNonEmptyString("cover")
                    ?: m.optNonEmptyString("background")
            )
            val rating = (m.optNonEmptyString("imdbRating") ?: m.optNonEmptyString("rating"))
                ?.takeIf { it.toDoubleOrNull()?.let { d -> d > 0.0 } == true }
            val isSeries = isSeriesType(itemType)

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
        val meta = root.optJSONObject("meta")
            ?: root.takeIf { it.has("id") || it.has("name") || it.has("title") }
            ?: return null
        val metaId = meta.optNonEmptyString("id") ?: fallbackMetaId
        val type = (meta.optNonEmptyString("type") ?: fallbackType).trim().lowercase(Locale.US)
        val title = meta.optNonEmptyString("name") ?: meta.optNonEmptyString("title") ?: metaId
        val releaseInfo = meta.optNonEmptyString("releaseInfo")
            ?: meta.optNonEmptyString("year")
            ?: meta.optNonEmptyString("released")
        val year = MetadataParser.extractYear(releaseInfo).ifBlank { null }
        val runtime = meta.optNonEmptyString("runtime")
        val rating = (meta.optNonEmptyString("imdbRating") ?: meta.optNonEmptyString("rating"))
            ?.takeIf { it.toDoubleOrNull()?.let { d -> d > 0.0 } == true }
        val genres = meta.optStringList("genres").ifEmpty { meta.optStringList("genre") }
        val description = meta.optNonEmptyString("description")
            ?: meta.optNonEmptyString("overview")
            ?: meta.optNonEmptyString("synopsis")
        val image = MetadataParser.upgradePosterUrl(
            meta.optNonEmptyString("poster")
                ?: meta.optNonEmptyString("cover")
                ?: meta.optNonEmptyString("background")
        )
        val imdbId = metaId.takeIf { it.startsWith("tt", ignoreCase = true) }

        val parsedVideos = parseVideos(meta.optJSONArray("videos"))
        val isSeries = parsedVideos.isNotEmpty() || (isSeriesType(type) && type != "anime")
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
        if (parsedVideos.isEmpty()) {
            meta.optJSONObject("behaviorHints")?.optNonEmptyString("defaultVideoId")
                ?.let { videoIds[0 to 0] = it }
        }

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
     * Converts a 40-char hex or 32-char RFC 4648 base32 BTIH info hash to 40-char lowercase hex.
     */
    fun btihToHex(raw: String): String? {
        val clean = raw.trim()
        if (INFO_HASH_HEX.matches(clean)) return clean.lowercase(Locale.US)
        if (!INFO_HASH_BASE32.matches(clean)) return null
        val out = ByteArrayOutputStream(20)
        var buffer = 0
        var bitsLeft = 0
        for (ch in clean.uppercase(Locale.US)) {
            val v = when (ch) {
                in 'A'..'Z' -> ch.code - 'A'.code
                in '2'..'7' -> ch.code - '2'.code + 26
                else -> return null
            }
            buffer = (buffer shl 5) or v
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.write((buffer shr bitsLeft) and 0xFF)
            }
        }
        val bytes = out.toByteArray()
        if (bytes.size != 20) return null
        val sb = StringBuilder(40)
        for (b in bytes) {
            val n = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[n ushr 4])
            sb.append("0123456789abcdef"[n and 0x0F])
        }
        return sb.toString()
    }

    private fun extractTrackerUrl(src: String): String? {
        val trimmed = src.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("tracker:", ignoreCase = true) ->
                trimmed.substring("tracker:".length).trim().ifEmpty { null }
            trimmed.startsWith("udp://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("wss://", ignoreCase = true) -> trimmed
            else -> null
        }
    }

    /**
     * Builds a magnet URI from a Stremio `infoHash` and optional `sources` tracker list,
     * converting base32 BTIH to lowercase hex and appending default public trackers (up to 30).
     */
    fun buildMagnetUri(
        infoHash: String,
        displayName: String? = null,
        sources: List<String> = emptyList()
    ): String? {
        val hexHash = btihToHex(infoHash) ?: return null
        val sb = StringBuilder("magnet:?xt=urn:btih:")
        sb.append(hexHash)
        val cleanName = displayName?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanName != null) {
            sb.append("&dn=").append(StremioUrl.encodeQueryValue(cleanName))
        }
        val seenTrackers = LinkedHashSet<String>()
        for (src in sources) {
            val trackerUrl = extractTrackerUrl(src) ?: continue
            if (seenTrackers.size >= MAX_MAGNET_TRACKERS) break
            if (seenTrackers.add(trackerUrl)) {
                sb.append("&tr=").append(StremioUrl.encodeQueryValue(trackerUrl))
            }
        }
        for (tr in DEFAULT_TRACKERS) {
            if (seenTrackers.size >= MAX_MAGNET_TRACKERS) break
            if (seenTrackers.add(tr)) {
                sb.append("&tr=").append(StremioUrl.encodeQueryValue(tr))
            }
        }
        return sb.toString()
    }

    /**
     * Normalizes an existing `magnet:?` URI (from `stream.url`), normalizing base32/uppercase BTIH
     * to 40-char lowercase hex and ensuring public trackers are present.
     */
    fun normalizeMagnet(
        rawMagnet: String,
        displayName: String? = null,
        sources: List<String> = emptyList()
    ): String? {
        val trimmed = rawMagnet.trim()
        if (!trimmed.startsWith("magnet:?", ignoreCase = true)) return null
        val query = trimmed.substring("magnet:?".length)
        var btihHex: String? = null
        var existingDn: String? = null
        val trackers = LinkedHashSet<String>()

        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq).lowercase(Locale.US) else pair.lowercase(Locale.US)
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val decoded = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal).trim()
            when (k) {
                "xt" -> {
                    if (decoded.startsWith("urn:btih:", ignoreCase = true)) {
                        val hashPart = decoded.substring("urn:btih:".length).trim()
                        btihToHex(hashPart)?.let { btihHex = it }
                    }
                }
                "dn" -> if (decoded.isNotEmpty() && existingDn == null) existingDn = decoded
                "tr" -> if (decoded.isNotEmpty() && trackers.size < MAX_MAGNET_TRACKERS) trackers.add(decoded)
            }
        }

        val hex = btihHex ?: return trimmed
        val allSources = buildList {
            for (tr in trackers) add("tracker:$tr")
            addAll(sources)
        }
        return buildMagnetUri(hex, existingDn ?: displayName, allSources)
    }

    /**
     * Builds a TorrServe / local torrent HTTP gateway stream URL (matching Moviebox-Desktop's torrent gateway).
     * TorrServe uses 1-based `index` (`fileIdx + 1`) and `&play` to begin streaming immediately.
     */
    fun torrentGatewayUrl(serverBaseUrl: String, magnet: String, fileIdx: Int?): String {
        val base = serverBaseUrl.trim().trimEnd('/')
        val sb = StringBuilder(base)
        sb.append("/stream?link=").append(StremioUrl.encodeQueryValue(magnet))
        if (fileIdx != null && fileIdx >= 0) {
            sb.append("&index=").append(fileIdx + 1)
        }
        sb.append("&play")
        return sb.toString()
    }

    fun parseSeasonEpisode(text: String): Pair<Int, Int>? {
        if (text.isBlank()) return null
        SEASON_EP_SXXEXX.find(text)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null && s >= 0 && e > 0) return s to e
        }
        SEASON_EP_NXM.find(text)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null && s >= 0 && e > 0) return s to e
        }
        SEASON_EP_WORDS.find(text)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null && s >= 0 && e > 0) return s to e
        }
        return null
    }

    /**
     * Ported from Moviebox-Desktop `adapter.rs`: resolves quality in strict source priority order
     * (`filename` -> `folderName` -> `title` -> `description` -> `bingeGroup` -> `stream.name`),
     * preferring explicit line counts (`1080p`) over generic `UHD`/`4K` and stripping `DTS-HD` so
     * audio codecs are never misread as 720p `HD`.
     */
    fun parseResolutionPriority(vararg sources: String): Int {
        var genericFallback = 0
        for (raw in sources) {
            if (raw.isBlank()) continue
            val sanitized = DTS_HD_RE.replace(raw, " ")
            EXPLICIT_RES_RE.find(sanitized)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { num ->
                return num
            }
            if (genericFallback == 0) {
                genericFallback = when {
                    GENERIC_4K_RE.containsMatchIn(sanitized) -> 2160
                    GENERIC_FHD_RE.containsMatchIn(sanitized) -> 1080
                    GENERIC_HD_RE.containsMatchIn(sanitized) -> 720
                    GENERIC_SD_RE.containsMatchIn(sanitized) -> 480
                    else -> 0
                }
            }
        }
        return genericFallback
    }

    /** Detects CAM / HDCAM / TS / Telesync / Screener on token boundaries (Desktop `is_low_quality_source`). */
    fun isLowQualitySource(text: String): Boolean =
        text.isNotBlank() && LOW_QUALITY_RE.containsMatchIn(text)

    /** Formats a concise server label (`AddonName · HostTag`) matching Desktop `detect_stream_host`. */
    fun detectStreamHost(url: String, addonName: String, rawName: String): String {
        val cleanAddon = addonName.trim()
        val firstLine = rawName.lineSequence().firstOrNull()?.trim().orEmpty()
        val host = runCatching { URI(url).host?.lowercase(Locale.US)?.removePrefix("www.") }.getOrNull().orEmpty()
        val tag = when {
            host.contains("pixeldrain") -> "PixelDrain"
            host.contains("hubcloud") -> "HubCloud"
            host.contains("hubdrive") -> "HubDrive"
            host.contains("gdflix") -> "GDFlix"
            host.contains("fsl") || host.contains("fastserver") -> "FSL"
            host.contains("cloudflare") || host.contains("workers.dev") -> "CF"
            host.contains("real-debrid") -> "RD"
            host.contains("alldebrid") -> "AD"
            host.contains("torbox") -> "TorBox"
            host.contains("premiumize") -> "PM"
            host.isNotBlank() -> host.substringBefore('.').replaceFirstChar { it.titlecase(Locale.US) }
            else -> ""
        }
        if (firstLine.isNotEmpty() && !firstLine.equals(cleanAddon, ignoreCase = true)) {
            return firstLine
        }
        return when {
            cleanAddon.isNotEmpty() && tag.isNotEmpty() -> "$cleanAddon · $tag"
            cleanAddon.isNotEmpty() -> cleanAddon
            tag.isNotEmpty() -> tag
            else -> "Stream"
        }
    }

    /** Formats torrent server label (`AddonName · Torrent · N seeds`) matching Desktop `torrent.rs`. */
    fun formatTorrentServerLabel(addonName: String, seeders: Int): String {
        val cleanAddon = addonName.trim().ifEmpty { "Torrent" }
        return if (seeders > 0) "$cleanAddon · Torrent · $seeders seeds" else "$cleanAddon · Torrent"
    }

    /**
     * Builds the unified curated catalog preset list across all enabled catalog addons
     * (matching Moviebox-Desktop `curated_catalog_presets`).
     */
    fun curatedCatalogPresets(addons: List<InstalledStremioAddon>): List<StremioCatalogPreset> {
        val enabled = addons.filter { it.enabled && it.manifest.browsableCatalogs().isNotEmpty() }
        if (enabled.isEmpty()) return emptyList()
        // Core addon (Cinemeta) first, then user-installed catalog addons in install order.
        val ordered = enabled.sortedByDescending { it.isCore() }
        val out = mutableListOf<StremioCatalogPreset>()
        val usedLabels = HashSet<String>()
        for (addon in ordered) {
            val cats = addon.manifest.browsableCatalogs()
            val showAddonPrefix = !addon.isCore() && ordered.size > 1
            for (cat in cats) {
                val baseTitle = cat.displayTitle()
                var label = if (showAddonPrefix) "${addon.manifest.name} • $baseTitle" else baseTitle
                if (!usedLabels.add(label.lowercase(Locale.US))) {
                    label = "${addon.manifest.name} • $baseTitle (${cat.id})"
                    usedLabels.add(label.lowercase(Locale.US))
                }
                out.add(StremioCatalogPreset(label = label, addon = addon, catalog = cat))
            }
        }
        return out
    }

    private fun isEpisodeMismatch(text: String, expectedSeason: Int, expectedEpisode: Int): Boolean {
        if (expectedSeason <= 0 || expectedEpisode <= 0 || text.isBlank()) return false
        if (MULTI_EP_PACK_RE.containsMatchIn(text)) return false
        val detected = parseSeasonEpisode(text) ?: return false
        return detected.first != expectedSeason || detected.second != expectedEpisode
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
        maxPerAddon: Int = 60,
        season: Int = 0,
        episode: Int = 0
    ): ParsedStreamsResult {
        val arr = (if (jsonText.trimStart().startsWith("[")) {
            runCatching { JSONArray(jsonText) }.getOrNull()
        } else {
            runCatching { JSONObject(jsonText) }.getOrNull()?.optJSONArray("streams")
        })
            ?: return ParsedStreamsResult(emptyList(), emptyList(), 0)

        val streams = mutableListOf<ProviderStream>()
        val subtitles = mutableListOf<ProviderSubtitle>()
        val seenUrls = HashSet<String>()
        var hiddenTorrents = 0

        for (i in 0 until arr.length()) {
            if (streams.size >= maxPerAddon) break
            val obj = arr.optJSONObject(i) ?: continue

            val rawName = obj.optNonEmptyString("name").orEmpty()
            val rawTitle = obj.optNonEmptyString("title").orEmpty()
            val rawDesc = obj.optNonEmptyString("description").orEmpty()
            val hints = obj.optJSONObject("behaviorHints")
            val hintFilename = hints?.optNonEmptyString("filename").orEmpty()
            val hintFolderName = hints?.optNonEmptyString("folderName").orEmpty()
            val hintBingeGroup = hints?.optNonEmptyString("bingeGroup")?.take(MAX_BINGE_GROUP_LEN).orEmpty()
            val hintVideoSize = hints?.optFlexibleLong("videoSize") ?: 0L

            val epCheckText = hintFilename.ifEmpty {
                hintFolderName.ifEmpty {
                    (rawTitle.ifEmpty { rawDesc }).lineSequence().firstOrNull()?.trim().orEmpty()
                }
            }
            if (isEpisodeMismatch(epCheckText, season, episode)) {
                continue
            }

            val combinedMeta = listOf(rawName, rawTitle, rawDesc, hintFilename, hintFolderName, hintBingeGroup)
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            val badges = MetadataParser.parseBadges(combinedMeta)
            val resolvedResolution = parseResolutionPriority(
                hintFilename, hintFolderName, rawTitle, rawDesc, hintBingeGroup, rawName
            ).takeIf { it > 0 } ?: badges.resolution
            val resolvedSource = when {
                isLowQualitySource(combinedMeta) && badges.source == null -> "CAM"
                else -> badges.source
            }
            val sizeBytes = if (hintVideoSize > 0L) hintVideoSize else MetadataParser.parseSizeBytes(combinedMeta)
            val seeders = parseSeeders(combinedMeta)
            val filename = epCheckText
            val serverLabel = rawName.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: addonName
            val displayTitle = rawName.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" • ")
                .ifEmpty { serverLabel }
            val cleanRawTitle = rawTitle.lineSequence()
                .map { it.trimEnd() }
                .filter { it.isNotBlank() }
                .joinToString("\n")
            val cleanRawDesc = rawDesc.lineSequence()
                .map { it.trimEnd() }
                .filter { it.isNotBlank() }
                .joinToString("\n")
            val streamDescription = when {
                cleanRawTitle.isNotEmpty() && cleanRawDesc.isNotEmpty() -> when {
                    cleanRawDesc.contains(cleanRawTitle, ignoreCase = true) -> cleanRawDesc
                    cleanRawTitle.contains(cleanRawDesc, ignoreCase = true) -> cleanRawTitle
                    else -> "$cleanRawTitle\n$cleanRawDesc"
                }
                cleanRawDesc.isNotEmpty() -> cleanRawDesc
                cleanRawTitle.isNotEmpty() -> cleanRawTitle
                hintFilename.isNotEmpty() -> hintFilename
                hintFolderName.isNotEmpty() -> hintFolderName
                else -> ""
            }

            // Extract embedded stream subtitles
            val streamSubs = parseSubtitlesArray(obj.optJSONArray("subtitles"), addonName)
            subtitles.addAll(streamSubs)
            val firstSubUrl = streamSubs.firstOrNull()?.url

            val directUrl = obj.optNonEmptyString("url")
            val infoHash = obj.optNonEmptyString("infoHash")
            val externalUrl = obj.optNonEmptyString("externalUrl")
            val ytId = obj.optNonEmptyString("ytId")
            val fileIdx = obj.optFlexibleNonNegInt("fileIdx")

            when {
                !directUrl.isNullOrBlank() && directUrl.startsWith("magnet:", ignoreCase = true) -> {
                    val sources = obj.optStringList("sources")
                    val magnet = normalizeMagnet(directUrl, filename.ifBlank { serverLabel }, sources) ?: continue
                    if (!showTorrents) {
                        hiddenTorrents++
                        continue
                    }
                    val dedupKey = "torrent:${magnet.substringBefore('&').lowercase(Locale.US)}:${fileIdx ?: -1}"
                    if (!seenUrls.add(dedupKey)) continue
                    streams.add(
                        ProviderStream(
                            url = magnet,
                            server = formatTorrentServerLabel(addonName, seeders),
                            addon = addonName,
                            filename = filename,
                            resolution = resolvedResolution,
                            codec = badges.codec,
                            source = resolvedSource ?: "Torrent",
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
                            fileIdx = fileIdx,
                            displayTitle = displayTitle,
                            description = streamDescription
                        )
                    )
                }

                !directUrl.isNullOrBlank() &&
                    (directUrl.startsWith("http://", ignoreCase = true) ||
                        directUrl.startsWith("https://", ignoreCase = true)) -> {
                    if (!seenUrls.add(directUrl)) continue
                    val headers = parseProxyHeaders(hints)
                    val streamType = detectStreamType(directUrl, combinedMeta)
                    val sourceBadge = resolvedSource ?: when (streamType) {
                        "m3u8" -> "HLS"
                        "mpd" -> "DASH"
                        else -> null
                    }
                    streams.add(
                        ProviderStream(
                            url = directUrl,
                            server = detectStreamHost(directUrl, addonName, rawName),
                            addon = addonName,
                            filename = filename,
                            resolution = resolvedResolution,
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
                            isExternal = false,
                            displayTitle = displayTitle,
                            description = streamDescription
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
                    val dedupKey = "torrent:${magnet.substringBefore('&').lowercase(Locale.US)}:${fileIdx ?: -1}"
                    if (!seenUrls.add(dedupKey)) continue
                    streams.add(
                        ProviderStream(
                            url = magnet,
                            server = formatTorrentServerLabel(addonName, seeders),
                            addon = addonName,
                            filename = filename,
                            resolution = resolvedResolution,
                            codec = badges.codec,
                            source = resolvedSource ?: "Torrent",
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
                            fileIdx = fileIdx,
                            displayTitle = displayTitle,
                            description = streamDescription
                        )
                    )
                }

                !ytId.isNullOrBlank() -> {
                    val ytUrl = "https://www.youtube.com/watch?v=${StremioUrl.encodeQueryValue(ytId)}"
                    if (!canOpenExternal(ytUrl) || !seenUrls.add(ytUrl)) continue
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
                            isExternal = true,
                            displayTitle = displayTitle,
                            description = streamDescription
                        )
                    )
                }

                !externalUrl.isNullOrBlank() &&
                    (externalUrl.startsWith("http://", ignoreCase = true) ||
                        externalUrl.startsWith("https://", ignoreCase = true)) -> {
                    if (!canOpenExternal(externalUrl) || !seenUrls.add(externalUrl)) continue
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
                            isExternal = true,
                            displayTitle = displayTitle,
                            description = streamDescription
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
        if (hints == null) return emptyList()
        val out = LinkedHashMap<String, String>()
        fun collectFrom(obj: JSONObject?) {
            if (obj == null) return
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()?.trim().orEmpty()
                if (k.isEmpty() || k.lowercase(Locale.US) in BLOCKED_PROXY_HEADERS) continue
                val raw = obj.opt(k)
                if (raw is JSONObject || raw is JSONArray || raw == null) continue
                val v = raw.toString().trim()
                if (v.isNotEmpty() && !k.contains('\r') && !k.contains('\n') && !v.contains('\r') && !v.contains('\n')) {
                    out[k] = v
                }
            }
        }
        val proxyHeaders = hints.optJSONObject("proxyHeaders")
        collectFrom(proxyHeaders?.optJSONObject("request"))
        // Some addons place headers directly under proxyHeaders or behaviorHints.headers.
        collectFrom(proxyHeaders)
        collectFrom(hints.optJSONObject("headers"))
        return out.entries.map { it.key to it.value }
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
