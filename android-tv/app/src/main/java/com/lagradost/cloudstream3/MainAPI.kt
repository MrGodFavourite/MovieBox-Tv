package com.lagradost.cloudstream3

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.ExtractorLink

val mapper: JsonMapper = JsonMapper.builder()
    .addModule(KotlinModule.Builder().build())
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    .build()

abstract class MainAPI {
    open var name: String = "NONE"
    open var mainUrl: String = "NONE"
    open var lang: String = "en"
    open var hasMainPage: Boolean = false
    open var hasQuickSearch: Boolean = false
    open var hasChromecastSupport: Boolean = true
    open var hasDownloadSupport: Boolean = true
    open var usesWebView: Boolean = false
    open var sequentialMainPage: Boolean = false
    open var sequentialMainPageDelay: Long = 0L
    open var sequentialMainPageScrollDelay: Long = 0L
    open var instantLinkLoading: Boolean = false

    open val supportedTypes: Set<TvType> = setOf(
        TvType.Movie,
        TvType.TvSeries
    )

    open val mainPage: List<MainPageData> = emptyList()

    open suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? = null

    open suspend fun search(query: String): List<SearchResponse>? = null

    open suspend fun search(query: String, page: Int): SearchResponseList? {
        if (page > 1) return SearchResponseList(emptyList(), false)
        return search(query)?.toNewSearchResponseList(false)
    }

    open suspend fun quickSearch(query: String): List<SearchResponse>? = null

    open suspend fun load(url: String): LoadResponse? = null

    open suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = false

}

fun MainAPI.fixUrl(url: String): String = fixUrlHelper(url, mainUrl)

fun MainAPI.fixUrlNull(url: String?): String? = if (url.isNullOrBlank()) null else fixUrl(url)

fun MainAPI.newMovieSearchResponse(
    name: String,
    url: String,
    type: TvType = TvType.Movie,
    fix: Boolean = true,
    initializer: MovieSearchResponse.() -> Unit = {}
): MovieSearchResponse = MovieSearchResponse(
    name = name,
    url = if (fix) fixUrl(url) else url,
    apiName = this.name,
    type = type
).apply(initializer)

fun MainAPI.newTvSeriesSearchResponse(
    name: String,
    url: String,
    type: TvType = TvType.TvSeries,
    fix: Boolean = true,
    initializer: TvSeriesSearchResponse.() -> Unit = {}
): TvSeriesSearchResponse = TvSeriesSearchResponse(
    name = name,
    url = if (fix) fixUrl(url) else url,
    apiName = this.name,
    type = type
).apply(initializer)

fun MainAPI.newAnimeSearchResponse(
    name: String,
    url: String,
    type: TvType = TvType.Anime,
    fix: Boolean = true,
    initializer: AnimeSearchResponse.() -> Unit = {}
): AnimeSearchResponse = AnimeSearchResponse(
    name = name,
    url = if (fix) fixUrl(url) else url,
    apiName = this.name,
    type = type
).apply(initializer)

fun MainAPI.newLiveSearchResponse(
    name: String,
    url: String,
    type: TvType = TvType.Live,
    fix: Boolean = true,
    initializer: LiveSearchResponse.() -> Unit = {}
): LiveSearchResponse = LiveSearchResponse(
    name = name,
    url = if (fix) fixUrl(url) else url,
    apiName = this.name,
    type = type
).apply(initializer)

private fun dataString(data: Any?): String = when (data) {
    is String -> data
    null -> ""
    else -> AppUtils.run { data.toJson() }
}

suspend fun <T> MainAPI.newMovieLoadResponse(
    name: String,
    url: String,
    type: TvType,
    data: T?,
    initializer: suspend MovieLoadResponse.() -> Unit = {}
): MovieLoadResponse = MovieLoadResponse(
    name = name, url = fixUrl(url), apiName = this.name, type = type, dataUrl = dataString(data)
).apply { initializer() }

suspend fun MainAPI.newMovieLoadResponse(
    name: String,
    url: String,
    type: TvType,
    dataUrl: String,
    initializer: suspend MovieLoadResponse.() -> Unit = {}
): MovieLoadResponse = MovieLoadResponse(
    name = name, url = fixUrl(url), apiName = this.name, type = type, dataUrl = dataUrl
).apply { initializer() }

suspend fun MainAPI.newTvSeriesLoadResponse(
    name: String,
    url: String,
    type: TvType,
    episodes: List<Episode>,
    initializer: suspend TvSeriesLoadResponse.() -> Unit = {}
): TvSeriesLoadResponse = TvSeriesLoadResponse(
    name = name, url = fixUrl(url), apiName = this.name, type = type, episodes = episodes
).apply { initializer() }

suspend fun MainAPI.newAnimeLoadResponse(
    name: String,
    url: String,
    type: TvType,
    comingSoonIfNone: Boolean = true,
    initializer: suspend AnimeLoadResponse.() -> Unit = {}
): AnimeLoadResponse {
    val resp = AnimeLoadResponse(name = name, url = fixUrl(url), apiName = this.name, type = type)
    resp.initializer()
    if (comingSoonIfNone && resp.episodes.values.all { it.isEmpty() }) resp.comingSoon = true
    return resp
}

suspend fun MainAPI.newLiveStreamLoadResponse(
    name: String,
    url: String,
    dataUrl: String,
    initializer: suspend LiveStreamLoadResponse.() -> Unit = {}
): LiveStreamLoadResponse = LiveStreamLoadResponse(
    name = name, url = fixUrl(url), apiName = this.name, dataUrl = dataUrl
).apply { initializer() }

fun MainAPI.newEpisode(
    url: String,
    initializer: Episode.() -> Unit = {},
    fix: Boolean = true
): Episode = Episode(data = if (fix) fixUrl(url) else url).apply(initializer)

fun <T> MainAPI.newEpisode(
    data: T,
    initializer: Episode.() -> Unit = {}
): Episode = Episode(data = dataString(data)).apply(initializer)

fun newHomePageResponse(
    name: String,
    list: List<SearchResponse>,
    hasNext: Boolean? = null
): HomePageResponse = HomePageResponse(listOf(HomePageList(name, list)), hasNext ?: list.isNotEmpty())

fun newHomePageResponse(
    data: MainPageRequest,
    list: List<SearchResponse>,
    hasNext: Boolean? = null
): HomePageResponse = HomePageResponse(
    listOf(HomePageList(data.name, list, data.horizontalImages)), hasNext ?: list.isNotEmpty()
)

fun newHomePageResponse(list: HomePageList, hasNext: Boolean? = null): HomePageResponse =
    HomePageResponse(listOf(list), hasNext ?: list.list.isNotEmpty())

fun newHomePageResponse(list: List<HomePageList>, hasNext: Boolean? = null): HomePageResponse =
    HomePageResponse(list, hasNext ?: list.any { it.list.isNotEmpty() })

fun mainPageOf(vararg elements: Pair<String, String>): List<MainPageData> =
    elements.map { (data, name) -> MainPageData(name = name, data = data) }

fun mainPageOf(vararg elements: MainPageData): List<MainPageData> = elements.toList()

fun mainPage(url: String, name: String, horizontalImages: Boolean = false): MainPageData =
    MainPageData(name, url, horizontalImages)

fun List<SearchResponse>.toNewSearchResponseList(hasNext: Boolean? = null): SearchResponseList =
    SearchResponseList(this, hasNext ?: isNotEmpty())

fun newSearchResponseList(list: List<SearchResponse>, hasNext: Boolean? = null): SearchResponseList =
    list.toNewSearchResponseList(hasNext)

suspend fun newSubtitleFile(
    lang: String,
    url: String,
    initializer: suspend SubtitleFile.() -> Unit = {}
): SubtitleFile = SubtitleFile(lang, url).apply { initializer() }

fun base64DecodeArray(string: String): ByteArray =
    android.util.Base64.decode(string, android.util.Base64.DEFAULT)

internal fun fixUrlHelper(url: String, baseUrl: String): String {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
    if (trimmed.startsWith("//")) return "https:$trimmed"
    val cleanBase = baseUrl.trimEnd('/')
    if (cleanBase.isEmpty() || cleanBase == "NONE") return trimmed
    return if (trimmed.startsWith("/")) "$cleanBase$trimmed" else "$cleanBase/$trimmed"
}

fun MainAPI.addPoster(url: String?, headers: Map<String, String>? = null): String? = fixUrlNull(url)

fun httpsify(url: String): String {
    val t = url.trim()
    return when {
        t.startsWith("//") -> "https:$t"
        t.startsWith("http://", true) -> "https://" + t.substring(7)
        else -> t
    }
}

fun base64Decode(string: String): String = runCatching {
    val clean = string.trim().replace('-', '+').replace('_', '/')
    val padded = when (clean.length % 4) {
        2 -> "$clean=="
        3 -> "$clean="
        else -> clean
    }
    String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8)
}.getOrDefault("")

fun base64Encode(array: ByteArray): String =
    android.util.Base64.encodeToString(array, android.util.Base64.NO_WRAP)

fun base64Encode(string: String): String =
    base64Encode(string.toByteArray(Charsets.UTF_8))
