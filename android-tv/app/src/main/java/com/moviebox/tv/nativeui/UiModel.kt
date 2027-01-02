package com.moviebox.tv.nativeui

import androidx.compose.runtime.Immutable

/** Native UI state models rendered by `Screens.kt` and backed directly by `NativeBridge`. */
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
    val episode: Int,
    val id: String = "",
    val provider: String = ""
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
    val https: Boolean,
    val isTorrent: Boolean = false,
    val seeders: Int = 0,
    val isExternal: Boolean = false,
    val displayTitle: String = "",
    val description: String = "",
    val filename: String = ""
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
    val error: String?,
    val id: String = "",
    val provider: String = "",
    val subtitles: List<String> = emptyList(),
    val loadingMore: Boolean = false
)

@Immutable
data class PopupRow(val label: String, val value: String)

/** A menu or text popup rendered natively in Compose. */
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
    val visible: Boolean = true,
    val showHistory: Boolean = true,
    val showFavorites: Boolean = true,
    val showLiveFavoritesOnHome: Boolean = true,
    val liveFavorites: List<Card> = emptyList(),
    val onDetails: Boolean = false,
    val provider: String = "MovieBox",
    val providers: List<String> = listOf("MovieBox"),
    val loading: Boolean = false,
    val resolving: Boolean = false,
    val message: String? = null,
    val download: String? = null,
    val home: Home? = null,
    val details: Details? = null,
    val popup: Popup? = null
)
