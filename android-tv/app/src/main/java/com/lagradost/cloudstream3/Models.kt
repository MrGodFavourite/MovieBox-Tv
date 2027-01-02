package com.lagradost.cloudstream3

enum class TvType {
    Movie,
    AnimeMovie,
    TvSeries,
    Cartoon,
    Anime,
    OVA,
    Torrent,
    Documentary,
    AsianDrama,
    Live,
    NSFW,
    Others,
    Music,
    AudioBook,
    CustomMedia,
    Audio,
    Podcast
}

enum class DubStatus(val id: Int) {
    None(-1),
    Subbed(1),
    Dubbed(0)
}

enum class ShowStatus {
    Completed,
    Ongoing
}

enum class SearchQuality {
    Cam,
    CamRip,
    HdCam,
    Telesync,
    WorkPrint,
    Telecine,
    Hq,
    Hd,
    HDR,
    BlueRay,
    DVD,
    HD,
    HQ,
    FourK,
    UHD,
    SD,
    WebRip
}

class ErrorLoadingException(message: String? = null) : Exception(message)

data class Score(val value: Double) {
    fun toFloat(max: Int = 10): Float = (value * max / 10.0).toFloat()
    companion object {
        fun from10(value: Double?): Score? = value?.let { Score(it) }
        fun from10(value: String?): Score? = value?.trim()?.toDoubleOrNull()?.let { Score(it) }
        fun from100(value: Int?): Score? = value?.let { Score(it / 10.0) }
    }
}

data class Actor(
    val name: String,
    val image: String? = null
)

data class ActorData(
    val actor: Actor,
    val role: ActorRole? = null,
    val roleString: String? = null,
    val voiceActor: Actor? = null
)

enum class ActorRole {
    Main,
    Supporting,
    Background
}

data class TrailerData(
    val extractorUrl: String,
    val referer: String? = null,
    val raw: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val mirros: List<Any> = emptyList()
)

interface SearchResponse {
    val name: String
    val url: String
    val apiName: String
    var type: TvType?
    var posterUrl: String?
    var posterHeaders: Map<String, String>?
    var id: Int?
    var quality: SearchQuality?
    var score: Score?
}

data class MovieSearchResponse(
    override val name: String,
    override val url: String,
    override val apiName: String,
    override var type: TvType? = TvType.Movie,
    override var posterUrl: String? = null,
    var year: Int? = null,
    override var id: Int? = null,
    override var quality: SearchQuality? = null,
    override var posterHeaders: Map<String, String>? = null,
    override var score: Score? = null
) : SearchResponse

data class TvSeriesSearchResponse(
    override val name: String,
    override val url: String,
    override val apiName: String,
    override var type: TvType? = TvType.TvSeries,
    override var posterUrl: String? = null,
    var year: Int? = null,
    var episodes: Int? = null,
    override var id: Int? = null,
    override var quality: SearchQuality? = null,
    override var posterHeaders: Map<String, String>? = null,
    override var score: Score? = null
) : SearchResponse

data class AnimeSearchResponse(
    override val name: String,
    override val url: String,
    override val apiName: String,
    override var type: TvType? = TvType.Anime,
    override var posterUrl: String? = null,
    var year: Int? = null,
    var dubStatus: java.util.EnumSet<DubStatus>? = null,
    var otherName: String? = null,
    var episodes: MutableMap<DubStatus, Int> = mutableMapOf(),
    override var id: Int? = null,
    override var quality: SearchQuality? = null,
    override var posterHeaders: Map<String, String>? = null,
    override var score: Score? = null
) : SearchResponse

data class LiveSearchResponse(
    override val name: String,
    override val url: String,
    override val apiName: String,
    override var type: TvType? = TvType.Live,
    override var posterUrl: String? = null,
    override var id: Int? = null,
    override var quality: SearchQuality? = null,
    override var posterHeaders: Map<String, String>? = null,
    var lang: String? = null,
    override var score: Score? = null
) : SearchResponse

data class SearchResponseList(
    val items: List<SearchResponse>,
    val hasNext: Boolean = false
)

fun List<SearchResponse>.toNewSearchResponseList(hasNext: Boolean = false): SearchResponseList =
    SearchResponseList(this, hasNext)

data class Episode(
    var data: String,
    var name: String? = null,
    var season: Int? = null,
    var episode: Int? = null,
    var posterUrl: String? = null,
    var rating: Int? = null,
    var description: String? = null,
    var date: Long? = null,
    var runTime: Int? = null,
    var score: Score? = null
)

data class SeasonData(
    val season: Int,
    val name: String? = null,
    val displaySeason: Int? = null
)

interface LoadResponse {
    var name: String
    var url: String
    var apiName: String
    var type: TvType
    var posterUrl: String?
    var year: Int?
    var plot: String?
    var rating: Int?
    var score: Score?
    var tags: List<String>?
    var duration: Int?
    var trailers: MutableList<TrailerData>
    var recommendations: List<SearchResponse>?
    var actors: List<ActorData>?
    var comingSoon: Boolean
    var syncData: MutableMap<String, String>
    var posterHeaders: Map<String, String>?
    var backgroundPosterUrl: String?
    var contentRating: String?
    var uniqueUrl: String

    companion object {
        fun LoadResponse.addTrailer(url: String?, referer: String? = null, addRaw: Boolean = false) {
            if (!url.isNullOrBlank()) {
                trailers.add(TrailerData(url, referer, addRaw))
            }
        }

        fun LoadResponse.addActors(actorsList: List<String>?) {
            if (actorsList.isNullOrEmpty()) return
            actors = actorsList.map { ActorData(Actor(it)) }
        }

        fun LoadResponse.addImdbId(id: String?) {
            if (!id.isNullOrBlank()) syncData["imdb"] = id
        }

        fun LoadResponse.addTmdbId(id: String?) {
            if (!id.isNullOrBlank()) syncData["tmdb"] = id
        }

        fun LoadResponse.addMalId(id: Int?) {
            if (id != null) syncData["mal"] = id.toString()
        }

        fun LoadResponse.addAniListId(id: Int?) {
            if (id != null) syncData["anilist"] = id.toString()
        }
    }
}

data class MovieLoadResponse(
    override var name: String,
    override var url: String,
    override var apiName: String,
    override var type: TvType = TvType.Movie,
    var dataUrl: String,
    override var posterUrl: String? = null,
    override var year: Int? = null,
    override var plot: String? = null,
    override var rating: Int? = null,
    override var score: Score? = null,
    override var tags: List<String>? = null,
    override var duration: Int? = null,
    override var trailers: MutableList<TrailerData> = mutableListOf(),
    override var recommendations: List<SearchResponse>? = null,
    override var actors: List<ActorData>? = null,
    override var comingSoon: Boolean = false,
    override var syncData: MutableMap<String, String> = mutableMapOf(),
    override var posterHeaders: Map<String, String>? = null,
    override var backgroundPosterUrl: String? = null,
    override var contentRating: String? = null,
    override var uniqueUrl: String = url
) : LoadResponse

data class TvSeriesLoadResponse(
    override var name: String,
    override var url: String,
    override var apiName: String,
    override var type: TvType = TvType.TvSeries,
    var episodes: List<Episode>,
    override var posterUrl: String? = null,
    override var year: Int? = null,
    override var plot: String? = null,
    var showStatus: ShowStatus? = null,
    override var rating: Int? = null,
    override var score: Score? = null,
    override var tags: List<String>? = null,
    override var duration: Int? = null,
    override var trailers: MutableList<TrailerData> = mutableListOf(),
    override var recommendations: List<SearchResponse>? = null,
    override var actors: List<ActorData>? = null,
    override var comingSoon: Boolean = false,
    override var syncData: MutableMap<String, String> = mutableMapOf(),
    override var posterHeaders: Map<String, String>? = null,
    override var backgroundPosterUrl: String? = null,
    override var contentRating: String? = null,
    var seasonNames: List<SeasonData>? = null,
    override var uniqueUrl: String = url
) : LoadResponse

data class AnimeLoadResponse(
    var engName: String? = null,
    var japName: String? = null,
    override var name: String,
    override var url: String,
    override var apiName: String,
    override var type: TvType = TvType.Anime,
    override var posterUrl: String? = null,
    override var year: Int? = null,
    var episodes: MutableMap<DubStatus, List<Episode>> = mutableMapOf(),
    var showStatus: ShowStatus? = null,
    override var plot: String? = null,
    override var tags: List<String>? = null,
    var synonyms: List<String>? = null,
    override var rating: Int? = null,
    override var score: Score? = null,
    override var duration: Int? = null,
    override var trailers: MutableList<TrailerData> = mutableListOf(),
    override var recommendations: List<SearchResponse>? = null,
    override var actors: List<ActorData>? = null,
    override var comingSoon: Boolean = false,
    override var syncData: MutableMap<String, String> = mutableMapOf(),
    override var posterHeaders: Map<String, String>? = null,
    override var backgroundPosterUrl: String? = null,
    override var contentRating: String? = null,
    var seasonNames: List<SeasonData>? = null,
    override var uniqueUrl: String = url
) : LoadResponse

data class LiveStreamLoadResponse(
    override var name: String,
    override var url: String,
    override var apiName: String,
    var dataUrl: String,
    override var posterUrl: String? = null,
    override var year: Int? = null,
    override var plot: String? = null,
    override var type: TvType = TvType.Live,
    override var rating: Int? = null,
    override var score: Score? = null,
    override var tags: List<String>? = null,
    override var duration: Int? = null,
    override var trailers: MutableList<TrailerData> = mutableListOf(),
    override var recommendations: List<SearchResponse>? = null,
    override var actors: List<ActorData>? = null,
    override var comingSoon: Boolean = false,
    override var syncData: MutableMap<String, String> = mutableMapOf(),
    override var posterHeaders: Map<String, String>? = null,
    override var backgroundPosterUrl: String? = null,
    override var contentRating: String? = null,
    override var uniqueUrl: String = url
) : LoadResponse

data class HomePageList(
    val name: String,
    val list: List<SearchResponse>,
    val isHorizontalImages: Boolean = false
)

data class HomePageResponse(
    val items: List<HomePageList>,
    val hasNext: Boolean = false
)

data class MainPageData(
    val name: String,
    val data: String,
    val horizontalImages: Boolean = false
)

data class MainPageRequest(
    val name: String,
    val data: String,
    val horizontalImages: Boolean = false
)

data class SubtitleFile(
    val lang: String,
    val url: String,
    val headers: Map<String, String>? = null
)

fun mainPageOf(vararg elements: Pair<String, String>): List<MainPageData> =
    elements.map { (data, name) -> MainPageData(name = name, data = data) }

fun getQualityFromString(str: String?): SearchQuality? {
    val s = str?.lowercase()?.replace(" ", "")?.trim() ?: return null
    return when {
        s.contains("4k") || s.contains("2160") -> SearchQuality.FourK
        s.contains("uhd") -> SearchQuality.UHD
        s.contains("hdr") -> SearchQuality.HDR
        s.contains("bluray") || s.contains("bdrip") || s.contains("brrip") -> SearchQuality.BlueRay
        s.contains("webrip") || s.contains("web-dl") || s.contains("webdl") -> SearchQuality.WebRip
        s.contains("hdcam") -> SearchQuality.HdCam
        s.contains("camrip") -> SearchQuality.CamRip
        s.contains("cam") -> SearchQuality.Cam
        s.contains("telesync") || s == "ts" -> SearchQuality.Telesync
        s.contains("telecine") || s == "tc" -> SearchQuality.Telecine
        s.contains("dvd") -> SearchQuality.DVD
        s.contains("hd") || s.contains("1080") || s.contains("720") -> SearchQuality.HD
        s.contains("sd") || s.contains("480") -> SearchQuality.SD
        else -> null
    }
}

fun getDurationFromString(str: String?): Int? {
    val s = str?.lowercase()?.trim() ?: return null
    val h = Regex("(\\d+)\\s*h").find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val m = Regex("(\\d+)\\s*m").find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    if (h > 0 || m > 0) return h * 60 + m
    return Regex("(\\d+)").find(s)?.groupValues?.get(1)?.toIntOrNull()
}

fun LoadResponse.addTrailer(url: String?, referer: String? = null, addRaw: Boolean = false) {
    if (!url.isNullOrBlank()) {
        trailers.add(TrailerData(url, referer, addRaw))
    }
}

fun LoadResponse.addActors(actorsList: List<String>?) {
    if (actorsList.isNullOrEmpty()) return
    actors = actorsList.map { ActorData(Actor(it)) }
}

fun LoadResponse.addImdbId(id: String?) {
    if (!id.isNullOrBlank()) syncData["imdb"] = id
}

fun LoadResponse.addTmdbId(id: String?) {
    if (!id.isNullOrBlank()) syncData["tmdb"] = id
}

fun LoadResponse.addMalId(id: Int?) {
    if (id != null) syncData["mal"] = id.toString()
}

fun LoadResponse.addAniListId(id: Int?) {
    if (id != null) syncData["anilist"] = id.toString()
}

fun AnimeLoadResponse.addEpisodes(status: DubStatus, episodesList: List<Episode>?) {
    if (episodesList.isNullOrEmpty()) return
    episodes[status] = episodesList
}

fun AnimeSearchResponse.addDubStatus(isDub: Boolean, episodes: Int? = null) {
    val status = if (isDub) DubStatus.Dubbed else DubStatus.Subbed
    if (dubStatus == null) dubStatus = java.util.EnumSet.noneOf(DubStatus::class.java)
    dubStatus?.add(status)
    if (episodes != null) this.episodes[status] = episodes
}

fun AnimeSearchResponse.addDubStatus(dubExist: Boolean, subExist: Boolean, dubEpisodes: Int? = null, subEpisodes: Int? = null) {
    if (dubExist) addDubStatus(true, dubEpisodes)
    if (subExist) addDubStatus(false, subEpisodes)
}

fun <T, R> List<T>.apmap(transform: suspend (T) -> R): List<R> =
    kotlinx.coroutines.runBlocking { map { transform(it) } }
