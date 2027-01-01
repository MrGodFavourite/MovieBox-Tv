package com.moviebox.tv.nativeui

import android.content.Context
import androidx.compose.runtime.Immutable
import com.moviebox.tv.backend.KotlinBackend

@Immutable
data class NativeSearchItem(
    val id: String,
    val provider: String,
    val card: Card
)

@Immutable
data class NativeSearchResponse(
    val provider: String,
    val query: String,
    val page: Int,
    val exhausted: Boolean,
    val items: List<NativeSearchItem>,
    val error: String? = null
)

@Immutable
data class NativeHomeResponse(
    val provider: String,
    val providers: List<String>,
    val home: Home,
    val error: String? = null
)

@Immutable
data class NativeDetailsResponse(
    val details: Details? = null,
    val error: String? = null
)

@Immutable
data class NativePlaybackResponse(
    val ok: Boolean,
    val url: String = "",
    val headers: List<Pair<String, String>> = emptyList(),
    val subtitleUrl: String? = null,
    val provider: String = "",
    val subjectId: String = "",
    val title: String = "",
    val year: String = "",
    val series: Boolean = false,
    val season: Int = 0,
    val episode: Int = 0,
    val coverUrl: String = "",
    val resumeSecs: Long = 0L,
    val error: String? = null
)

@Immutable
data class NativeDownloadStatus(
    val active: Boolean = false,
    val status: String = "",
    val title: String = "",
    val progress: Double = 0.0,
    val path: String? = null,
    val error: String? = null
)

@Immutable
data class NativeSourceEntry(val label: String, val key: String, val enabled: Boolean)

@Immutable
data class NativeAddonEntry(val name: String, val url: String, val enabled: Boolean)

@Immutable
data class NativeAddonCatalog(
    val label: String,
    val manifestUrl: String,
    val type: String,
    val catalogId: String
)

@Immutable
data class NativeSettingsResponse(
    val ok: Boolean,
    val autoUpdate: Boolean = true,
    val movieboxExtendedCompat: Boolean = false,
    val theme: String = "OLED",
    val downloadDir: String = "",
    val sources: List<NativeSourceEntry> = emptyList(),
    val addons: List<NativeAddonEntry> = emptyList(),
    val browsePresets: List<String> = emptyList(),
    val addonCatalogs: List<NativeAddonCatalog> = emptyList(),
    val error: String? = null
)

@Immutable
data class NativeActionResponse(
    val ok: Boolean,
    val message: String = "",
    val report: String = "",
    val passed: Boolean = false,
    val error: String? = null
)

/**
 * Pure Kotlin drop-in replacement for the old JNI bridge.
 * Preserves the exact API contract expected by `NativeUi.kt`, `Screens.kt`,
 * `SettingsScreen.kt`, `DialogManager.kt`, and `MainActivity.kt` with zero `.so` / Rust dependencies.
 */
object NativeBridge {
    val isAvailable: Boolean
        get() = true

    val isReady: Boolean
        get() = KotlinBackend.isReady

    fun init(context: Context): Boolean = KotlinBackend.init(context)

    fun home(provider: String, tabId: String = "2", page: Int = 1): NativeHomeResponse =
        KotlinBackend.home(provider, tabId, page)

    fun search(
        provider: String,
        query: String,
        page: Int = 1,
        forceRefresh: Boolean = false
    ): NativeSearchResponse = KotlinBackend.search(provider, query, page)

    fun details(
        provider: String,
        subjectId: String,
        season: Int = 0,
        episode: Int = 0,
        forceRefresh: Boolean = false
    ): NativeDetailsResponse = KotlinBackend.details(provider, subjectId, season, episode)

    fun switchEpisode(season: Int, episode: Int): NativeDetailsResponse =
        KotlinBackend.switchEpisode(season, episode)

    fun pollStreams(): NativeDetailsResponse = KotlinBackend.pollStreams()

    fun switchLanguage(languageIndex: Int): NativeDetailsResponse =
        KotlinBackend.switchLanguage(languageIndex)

    fun resolvePlayback(streamIndex: Int, subtitleIndex: Int = -1): NativePlaybackResponse =
        KotlinBackend.resolvePlayback(streamIndex, subtitleIndex)

    fun recordProgress(
        provider: String,
        subjectId: String,
        title: String,
        year: String,
        series: Boolean,
        season: Int,
        episode: Int,
        coverUrl: String,
        progressSecs: Long,
        durationSecs: Long,
        completed: Boolean
    ): Boolean = KotlinBackend.recordProgress(
        provider, subjectId, title, year, series, season, episode,
        coverUrl, progressSecs, durationSecs, completed
    )

    fun toggleFavorite(
        provider: String,
        subjectId: String,
        title: String,
        year: String,
        series: Boolean,
        coverUrl: String
    ): Boolean = KotlinBackend.toggleFavorite(provider, subjectId, title, year, series, coverUrl)

    fun startDownload(streamIndex: Int, subtitleIndex: Int, customDir: String = ""): NativeActionResponse =
        KotlinBackend.startDownload(streamIndex, subtitleIndex, customDir)

    fun downloadStatus(): NativeDownloadStatus = KotlinBackend.downloadStatus()

    fun cancelDownload(): Boolean = KotlinBackend.cancelDownload()

    fun settingsGet(): NativeSettingsResponse = KotlinBackend.settingsGet()

    fun settingsAction(action: String, value: String = ""): NativeActionResponse =
        KotlinBackend.settingsAction(action, value)

    fun runSelfTest(): NativeActionResponse = settingsAction("self_test")

    fun providers(): List<String> = KotlinBackend.enabledProviderLabels()

    fun stopPlayback() = KotlinBackend.stopPlayback()

    fun shutdown() = KotlinBackend.shutdown()
}
