package com.moviebox.tv.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class ProviderKind(val id: String, val displayName: String) {
    MOVIEBOX("moviebox", "MovieBox"),
    ADDONS("addons", "Addons"),
    FOURKHDHUB("fourkhdhub", "4KHDHub"),
    DRAMACHI("dramachi", "Dramachi"),
    MXPLAYER("mxplayer", "MX Player"),
    ANIFAM("anifam", "AniFam"),
    CIRCLEFTP("circleftp", "CircleFTP (BDIX)"),
    DHAKAFLIX("dhakaflix", "DhakaFlix (BDIX)");

    companion object {
        fun fromId(id: String?): ProviderKind =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: MOVIEBOX
    }
}

@Serializable
enum class MediaType {
    MOVIE,
    SERIES
}

@Serializable
data class MediaCard(
    val provider: String,
    val subjectId: String,
    val title: String,
    val mediaType: MediaType = MediaType.MOVIE,
    val year: String = "",
    val posterUrl: String = "",
    val backdropUrl: String = "",
    val rating: String = "",
    val badge: String = "",
    val seasonCount: Int = 0,
    val progressSecs: Long = 0L,
    val durationSecs: Long = 0L,
    val season: Int = 0,
    val episode: Int = 0,
    val isLiveTvCard: Boolean = false,
    val liveTvChannelId: String = ""
) {
    val isSeries: Boolean get() = mediaType == MediaType.SERIES
    val stableKey: String get() = if (isLiveTvCard) "livetv:$liveTvChannelId" else "$provider:$subjectId"
}

data class HomeRow(
    val id: String,
    val title: String,
    val items: List<MediaCard>,
    val isWideCard: Boolean = false
)

@Serializable
data class Episode(
    val season: Int,
    val episode: Int,
    val title: String = "",
    val overview: String = "",
    val stillUrl: String = "",
    val episodeId: String = "",
    val streamUrl: String = ""
)

@Serializable
data class Season(
    val number: Int,
    val title: String = "Season $number",
    val episodes: List<Episode> = emptyList()
)

@Serializable
data class SubtitleTrack(
    val name: String,
    val url: String,
    val language: String = ""
)

@Serializable
data class AudioTrack(
    val name: String,
    val language: String = "",
    val url: String = ""
)

@Serializable
data class MediaDetails(
    val provider: String,
    val subjectId: String,
    val title: String,
    val mediaType: MediaType = MediaType.MOVIE,
    val year: String = "",
    val overview: String = "",
    val posterUrl: String = "",
    val backdropUrl: String = "",
    val rating: String = "",
    val genres: List<String> = emptyList(),
    val imdbId: String = "",
    val detailUrl: String = "",
    val seasons: List<Season> = emptyList(),
    val subtitles: List<SubtitleTrack> = emptyList()
) {
    val isSeries: Boolean get() = mediaType == MediaType.SERIES
}

@Serializable
data class StreamSource(
    val id: String,
    val url: String,
    val title: String = "",
    val filename: String = "",
    val provider: String = "",
    val sourceName: String = "",
    val quality: String = "",
    val qualityScore: Int = 0,
    val codec: String = "",
    val format: String = "",
    val language: String = "",
    val sizeBytes: Long = 0L,
    val sizeLabel: String = "",
    val isTorrent: Boolean = false,
    val infoHash: String = "",
    val seeders: Int = 0,
    val isDash: Boolean = false,
    val isHls: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<SubtitleTrack> = emptyList(),
    val badges: List<String> = emptyList()
) {
    val requiresHeaderRelay: Boolean
        get() = headers.isNotEmpty() || isDash

    /** Line 1: Quality -> Codec -> Format -> Language (with clean separators). */
    fun primaryMetadataLine(): String {
        val parts = buildList {
            if (quality.isNotBlank()) add(quality)
            if (codec.isNotBlank()) add(codec)
            if (format.isNotBlank()) add(format)
            if (language.isNotBlank()) add(language)
            if (sizeLabel.isNotBlank()) add(sizeLabel)
            if (isTorrent && seeders > 0) add("S:$seeders")
            if (sourceName.isNotBlank()) add(sourceName)
        }
        return if (parts.isEmpty()) title.ifBlank { "Stream" } else parts.joinToString(" • ")
    }

    /** Line 2: Wrapped filename / release name. */
    fun secondaryFilenameLine(): String =
        filename.ifBlank { title }.ifBlank { url.substringAfterLast('/').substringBefore('?') }
}
