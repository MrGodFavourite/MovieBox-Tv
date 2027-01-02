package com.moviebox.tv.backend

data class ProviderCatalogItem(
    val id: String,
    val provider: String,
    val title: String,
    val year: String = "",
    val series: Boolean = false,
    val image: String? = null,
    val rating: String? = null,
    val season: Int = 0,
    val episode: Int = 0
)

data class ProviderDub(
    val label: String,
    val subjectId: String
)

data class ProviderSeason(
    val number: Int,
    val episodes: List<Int>
)

data class ProviderSubtitle(
    val name: String,
    val url: String
)

data class ProviderStream(
    val url: String,
    val server: String,
    val addon: String = server,
    val filename: String = "",
    val resolution: Int = 0,
    val codec: String? = null,
    val source: String? = null,
    val hdr: String? = null,
    val imax: Boolean = false,
    val language: String? = null,
    val sizeBytes: Long = 0L,
    val headers: List<Pair<String, String>> = emptyList(),
    val subtitleUrl: String? = null,
    val isTorrent: Boolean = false,
    val seeders: Int = 0,
    /** "m3u8" or "mpd" when the URL alone does not show it. */
    val streamType: String? = null,
    /** True when the stream opens in an external app (externalUrl or YouTube ytId). */
    val isExternal: Boolean = false,
    /** Optional torrent file index from a Stremio stream object. */
    val fileIdx: Int? = null,
    /** Full addon header from Stremio `stream.name` (e.g. "2160p | Cloud | ⚡ Cached • Comet"). */
    val displayTitle: String = "",
    /** Full multi-line details from Stremio `stream.description` / `stream.title`. */
    val description: String = ""
) {
    val isHttps: Boolean get() = url.startsWith("https://", ignoreCase = true)
}

data class ProviderDetails(
    val id: String,
    val provider: String,
    val title: String,
    val year: String? = null,
    val duration: String? = null,
    val rating: String? = null,
    val genres: List<String> = emptyList(),
    val description: String? = null,
    val image: String? = null,
    val series: Boolean = false,
    val seasons: List<ProviderSeason> = emptyList(),
    val dubs: List<ProviderDub> = emptyList(),
    val imdbId: String? = null
)

interface BackendProvider {
    val label: String
    val key: String

    fun homepage(tabId: String, page: Int): List<ProviderCatalogItem>
    fun search(query: String, page: Int): List<ProviderCatalogItem>
    fun details(subjectId: String): ProviderDetails
    fun streams(
        details: ProviderDetails,
        season: Int,
        episode: Int
    ): Pair<List<ProviderStream>, List<ProviderSubtitle>>

    fun resolveStream(stream: ProviderStream): ProviderStream = stream
}
