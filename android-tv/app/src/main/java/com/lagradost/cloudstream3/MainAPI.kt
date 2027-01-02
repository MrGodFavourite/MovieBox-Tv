package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.utils.ExtractorLink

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

    open fun fixUrl(url: String): String = fixUrlHelper(url, mainUrl)

    open fun fixUrlNull(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return fixUrl(url)
    }

    fun newMovieSearchResponse(
        name: String,
        url: String,
        type: TvType = TvType.Movie,
        fix: Boolean = true,
        initializer: MovieSearchResponse.() -> Unit = {}
    ): MovieSearchResponse {
        val fixed = if (fix) fixUrl(url) else url
        return MovieSearchResponse(
            name = name,
            url = fixed,
            apiName = this.name,
            type = type
        ).apply(initializer)
    }

    fun newTvSeriesSearchResponse(
        name: String,
        url: String,
        type: TvType = TvType.TvSeries,
        fix: Boolean = true,
        initializer: TvSeriesSearchResponse.() -> Unit = {}
    ): TvSeriesSearchResponse {
        val fixed = if (fix) fixUrl(url) else url
        return TvSeriesSearchResponse(
            name = name,
            url = fixed,
            apiName = this.name,
            type = type
        ).apply(initializer)
    }

    fun newAnimeSearchResponse(
        name: String,
        url: String,
        type: TvType = TvType.Anime,
        fix: Boolean = true,
        initializer: AnimeSearchResponse.() -> Unit = {}
    ): AnimeSearchResponse {
        val fixed = if (fix) fixUrl(url) else url
        return AnimeSearchResponse(
            name = name,
            url = fixed,
            apiName = this.name,
            type = type
        ).apply(initializer)
    }

    fun newLiveSearchResponse(
        name: String,
        url: String,
        type: TvType = TvType.Live,
        fix: Boolean = true,
        initializer: LiveSearchResponse.() -> Unit = {}
    ): LiveSearchResponse {
        val fixed = if (fix) fixUrl(url) else url
        return LiveSearchResponse(
            name = name,
            url = fixed,
            apiName = this.name,
            type = type
        ).apply(initializer)
    }

    suspend fun newMovieLoadResponse(
        name: String,
        url: String,
        type: TvType = TvType.Movie,
        data: Any?,
        initializer: suspend MovieLoadResponse.() -> Unit = {}
    ): MovieLoadResponse {
        val dataStr = when (data) {
            is String -> data
            null -> ""
            else -> com.lagradost.cloudstream3.utils.AppUtils.toJson(data)
        }
        return MovieLoadResponse(
            name = name,
            url = fixUrl(url),
            apiName = this.name,
            type = type,
            dataUrl = dataStr
        ).apply { initializer() }
    }

    suspend fun newTvSeriesLoadResponse(
        name: String,
        url: String,
        type: TvType = TvType.TvSeries,
        episodes: List<Episode>,
        initializer: suspend TvSeriesLoadResponse.() -> Unit = {}
    ): TvSeriesLoadResponse {
        return TvSeriesLoadResponse(
            name = name,
            url = fixUrl(url),
            apiName = this.name,
            type = type,
            episodes = episodes
        ).apply { initializer() }
    }

    suspend fun newAnimeLoadResponse(
        name: String,
        url: String,
        type: TvType = TvType.Anime,
        comingSoonIfNone: Boolean = true,
        initializer: suspend AnimeLoadResponse.() -> Unit = {}
    ): AnimeLoadResponse {
        val resp = AnimeLoadResponse(
            name = name,
            url = fixUrl(url),
            apiName = this.name,
            type = type
        )
        resp.initializer()
        if (comingSoonIfNone && resp.episodes.values.all { it.isEmpty() }) {
            resp.comingSoon = true
        }
        return resp
    }

    fun newEpisode(
        data: Any?,
        initializer: Episode.() -> Unit = {}
    ): Episode {
        val dataStr = when (data) {
            is String -> data
            null -> ""
            else -> com.lagradost.cloudstream3.utils.AppUtils.toJson(data)
        }
        return Episode(data = dataStr).apply(initializer)
    }

    fun newHomePageResponse(
        name: String,
        list: List<SearchResponse>,
        hasNext: Boolean = true
    ): HomePageResponse = HomePageResponse(
        items = listOf(HomePageList(name, list)),
        hasNext = hasNext
    )

    fun newHomePageResponse(
        list: HomePageList,
        hasNext: Boolean = true
    ): HomePageResponse = HomePageResponse(
        items = listOf(list),
        hasNext = hasNext
    )

    fun newHomePageResponse(
        list: List<HomePageList>,
        hasNext: Boolean = true
    ): HomePageResponse = HomePageResponse(
        items = list,
        hasNext = hasNext
    )
}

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
