package com.moviebox.tv.nativeui

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

/** Snapshot written by the Rust core (moviebox/src/tui/app/native_ui.rs). */
@Immutable
data class Card(
    val title: String,
    val year: String,
    val series: Boolean,
    val image: String?,
    val progress: Float?,
    val rating: String?,
    val duration: String?,
    val genres: String?,
    val season: Int,
    val episode: Int
)

@Immutable
data class Stream(
    val index: Int,
    val resolution: Int,
    val codec: String?,
    val source: String?,
    val hdr: String?,
    val imax: Boolean = false,
    val language: String?,
    val parsedLanguages: List<String> = emptyList(),
    val normalizedLanguages: Set<String> = emptySet(),
    val size: Long,
    val server: String,
    val addon: String,
    val https: Boolean
)

@Immutable
data class Home(
    val query: String,
    val title: String,
    val continueWatching: List<Card>,
    val favorites: List<Card>,
    val results: List<Card>,
    val error: String?
)

@Immutable
data class Details(
    val title: String,
    val year: String?,
    val duration: String?,
    val rating: String?,
    val genres: List<String>,
    val description: String?,
    val image: String?,
    val series: Boolean,
    val favorite: Boolean,
    val seasons: List<Int>,
    val seasonIndex: Int,
    val episodes: List<Int>,
    val episodeIndex: Int,
    val languages: List<String>,
    val languageIndex: Int,
    val streams: List<Stream>,
    val streamIndex: Int,
    val fetching: Boolean,
    val error: String?
)

@Immutable
data class PopupRow(val label: String, val value: String)

/** A menu or text popup that the Rust core is waiting on. */
@Immutable
data class Popup(
    val title: String,
    val isText: Boolean,
    val rows: List<PopupRow>,
    val lines: List<String>,
    val selected: Int,
    val tabs: List<String>,
    val tab: Int
)

@Immutable
data class UiState(
    val visible: Boolean = false,
    val onDetails: Boolean = false,
    val provider: String = "MovieBox",
    val providers: List<String> = emptyList(),
    val loading: Boolean = false,
    val resolving: Boolean = false,
    val message: String? = null,
    val download: String? = null,
    val home: Home? = null,
    val details: Details? = null,
    val popup: Popup? = null
)

private fun JSONObject.text(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

private fun <T> JSONArray?.map(f: (Int) -> T): List<T> =
    if (this == null) emptyList() else List(length()) { f(it) }

private fun JSONObject.strings(key: String): List<String> =
    optJSONArray(key).let { a -> a.map { a!!.getString(it) } }

private fun JSONObject.ints(key: String): List<Int> =
    optJSONArray(key).let { a -> a.map { a!!.getInt(it) } }

private fun JSONObject.cards(key: String): List<Card> = optJSONArray(key).let { a ->
    a.map { i ->
        val o = a!!.getJSONObject(i)
        Card(
            title = o.optString("title"),
            year = o.text("year").orEmpty(),
            series = o.optBoolean("series"),
            image = o.text("image"),
            progress = if (o.isNull("progress")) null else o.optDouble("progress").toFloat(),
            rating = o.text("rating"),
            duration = o.text("duration"),
            genres = o.text("genres"),
            season = o.optInt("season"),
            episode = o.optInt("episode")
        )
    }
}

fun parseUiState(json: String): UiState {
    val o = JSONObject(json)
    if (!o.optBoolean("visible")) return UiState()
    val home = o.optJSONObject("home")?.let { h ->
        Home(
            query = h.optString("query"),
            title = h.optString("title"),
            continueWatching = h.cards("continueWatching"),
            favorites = h.cards("favorites"),
            results = h.cards("results"),
            error = h.text("error")
        )
    }
    val details = o.optJSONObject("details")?.let { d ->
        val a = d.optJSONArray("streams")
        Details(
            title = d.optString("title"),
            year = d.text("year"),
            duration = d.text("duration"),
            rating = d.text("rating"),
            genres = d.strings("genres"),
            description = d.text("description"),
            image = d.text("image"),
            series = d.optBoolean("series"),
            favorite = d.optBoolean("favorite"),
            seasons = d.ints("seasons"),
            seasonIndex = d.optInt("seasonIndex"),
            episodes = d.ints("episodes"),
            episodeIndex = d.optInt("episodeIndex"),
            languages = d.strings("languages"),
            languageIndex = d.optInt("languageIndex"),
            streams = a.map { i ->
                val s = a!!.getJSONObject(i)
                val server = s.optString("server")
                val addon = s.text("addon") ?: server.substringBefore(" · ").trim().ifEmpty { server }
                val rawLang = s.text("language")
                val parsedLangs = rawLang
                    ?.split(',', '/', '|', '+')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.distinctBy { it.lowercase(java.util.Locale.US) }
                    .orEmpty()
                val normalizedLangs = parsedLangs.mapTo(HashSet(parsedLangs.size)) {
                    it.lowercase(java.util.Locale.US)
                }
                Stream(
                    index = s.optInt("index", i),
                    resolution = s.optInt("resolution"),
                    codec = s.text("codec"),
                    source = s.text("source"),
                    hdr = s.text("hdr"),
                    imax = s.optBoolean("imax"),
                    language = rawLang,
                    parsedLanguages = parsedLangs,
                    normalizedLanguages = normalizedLangs,
                    size = s.optLong("size"),
                    server = server,
                    addon = addon,
                    https = s.optBoolean("https")
                )
            },
            streamIndex = d.optInt("streamIndex"),
            fetching = d.optBoolean("fetching"),
            error = d.text("error")
        )
    }
    val note = o.optJSONObject("note")?.let { "${it.optString("title")}: ${it.optString("message")}" }
    val download = o.optJSONObject("download")?.let {
        "Downloading ${it.text("title").orEmpty()}  ${it.optDouble("progress").toInt()}%"
    }
    return UiState(
        visible = true,
        onDetails = o.optString("screen") == "details",
        provider = o.optString("provider", "MovieBox"),
        providers = o.strings("providers"),
        loading = o.optBoolean("loading"),
        resolving = o.optBoolean("resolving"),
        message = note ?: o.text("status"),
        download = download,
        home = home,
        details = details,
        popup = o.optJSONObject("popup")?.let { p ->
            val rows = p.optJSONArray("rows")
            Popup(
                title = p.optString("title"),
                isText = p.optString("kind") == "text",
                rows = rows.map { i ->
                    val r = rows!!.getJSONObject(i)
                    PopupRow(r.optString("label"), r.optString("value"))
                },
                lines = p.strings("lines"),
                selected = p.optInt("selected"),
                tabs = p.strings("tabs"),
                tab = p.optInt("tab")
            )
        }
    )
}
