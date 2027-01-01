package com.moviebox.tv.core.storage

import android.content.Context
import android.content.SharedPreferences
import com.moviebox.tv.core.network.NetworkModule
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class AddonConfigEntry(
    val url: String,
    val name: String = "",
    val enabled: Boolean = true
)

/**
 * Typed persistent settings store backed by SharedPreferences.
 * Syncs DoH flag with NetworkModule on startup and update.
 */
class SettingsStore(context: Context) {
    val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("moviebox_prefs", Context.MODE_PRIVATE)

    init {
        NetworkModule.dohEnabled = dohEnabled
    }

    var themeName: String
        get() = prefs.getString(KEY_THEME, "OLED") ?: "OLED"
        set(value) = prefs.edit().putString(KEY_THEME, value).apply()

    var activeProvider: String
        get() = prefs.getString(KEY_ACTIVE_PROVIDER, "moviebox") ?: "moviebox"
        set(value) = prefs.edit().putString(KEY_ACTIVE_PROVIDER, value).apply()

    var showWatchHistoryOnHome: Boolean
        get() = prefs.getBoolean(KEY_SHOW_HISTORY, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_HISTORY, value).apply()

    var showFavoritesOnHome: Boolean
        get() = prefs.getBoolean(KEY_SHOW_FAVORITES, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_FAVORITES, value).apply()

    var showLiveTvInHomeFavorites: Boolean
        get() = prefs.getBoolean(KEY_SHOW_LIVETV_FAVS, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_LIVETV_FAVS, value).apply()

    var dohEnabled: Boolean
        get() = prefs.getBoolean(KEY_DOH_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DOH_ENABLED, value).apply()
            NetworkModule.dohEnabled = value
        }

    /** "media3" for built-in ExoPlayer, "ask" to pick every time, or a package name (e.g. is.xyz.mpv). */
    var playerPreference: String
        get() = prefs.getString(KEY_PLAYER_PREF, PLAYER_MEDIA3) ?: PLAYER_MEDIA3
        set(value) = prefs.edit().putString(KEY_PLAYER_PREF, value).apply()

    var downloadDirPath: String?
        get() = prefs.getString(KEY_DOWNLOAD_DIR, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString(KEY_DOWNLOAD_DIR, value).apply()

    var liveTvCountry: String
        get() = prefs.getString(KEY_LIVETV_COUNTRY, "IN") ?: "IN"
        set(value) = prefs.edit().putString(KEY_LIVETV_COUNTRY, value).apply()

    var enabledProviders: Set<String>
        get() = prefs.getStringSet(KEY_ENABLED_PROVIDERS, null) ?: DEFAULT_ENABLED_PROVIDERS
        set(value) = prefs.edit().putStringSet(KEY_ENABLED_PROVIDERS, value).apply()

    fun getAddons(): List<AddonConfigEntry> {
        val raw = prefs.getString(KEY_ADDONS_JSON, null)
        if (raw.isNullOrBlank()) {
            val defaults = DEFAULT_ADDONS
            saveAddons(defaults)
            return defaults
        }
        return runCatching {
            NetworkModule.json.decodeFromString<List<AddonConfigEntry>>(raw)
        }.getOrDefault(DEFAULT_ADDONS)
    }

    fun saveAddons(addons: List<AddonConfigEntry>) {
        val encoded = NetworkModule.json.encodeToString(addons)
        prefs.edit().putString(KEY_ADDONS_JSON, encoded).apply()
    }

    fun addAddon(url: String, name: String = ""): List<AddonConfigEntry> {
        val normalized = normalizeAddonUrl(url)
        val current = getAddons().toMutableList()
        if (current.none { it.url.equals(normalized, ignoreCase = true) }) {
            current.add(AddonConfigEntry(url = normalized, name = name, enabled = true))
            saveAddons(current)
        }
        return current
    }

    fun removeAddon(url: String): List<AddonConfigEntry> {
        val current = getAddons().filterNot { it.url.equals(url, ignoreCase = true) }
        saveAddons(current)
        return current
    }

    fun toggleAddon(url: String, enabled: Boolean): List<AddonConfigEntry> {
        val current = getAddons().map {
            if (it.url.equals(url, ignoreCase = true)) it.copy(enabled = enabled) else it
        }
        saveAddons(current)
        return current
    }

    companion object {
        const val PLAYER_MEDIA3 = "media3"
        const val PLAYER_ASK = "ask"

        private const val KEY_THEME = "theme_name"
        private const val KEY_ACTIVE_PROVIDER = "active_provider"
        private const val KEY_SHOW_HISTORY = "show_watch_history_home"
        private const val KEY_SHOW_FAVORITES = "show_favorites_home"
        private const val KEY_SHOW_LIVETV_FAVS = "show_livetv_home_favs"
        private const val KEY_DOH_ENABLED = "doh_enabled"
        private const val KEY_PLAYER_PREF = "player_pref"
        private const val KEY_DOWNLOAD_DIR = "download_dir_path"
        private const val KEY_LIVETV_COUNTRY = "livetv_country"
        private const val KEY_ENABLED_PROVIDERS = "enabled_providers"
        private const val KEY_ADDONS_JSON = "addons_list_json"

        val DEFAULT_ENABLED_PROVIDERS = setOf(
            "moviebox", "addons", "fourkhdhub", "dramachi", "mxplayer", "anifam", "circleftp", "dhakaflix"
        )

        val DEFAULT_ADDONS: List<AddonConfigEntry> = listOf(
            AddonConfigEntry("https://v3-cinemeta.strem.io/manifest.json", "Cinemeta", true),
            AddonConfigEntry("https://nuviostreams.hayd.uk/manifest.json", "Nuvio Streams", true),
            AddonConfigEntry("https://webstreamr.hayd.uk/manifest.json", "WebStreamr", true),
            AddonConfigEntry("https://flix-streams.strem.fun/manifest.json", "Flix-Streams", true),
            AddonConfigEntry("https://torrentio.strem.fun/manifest.json", "Torrentio", true),
            AddonConfigEntry("https://mediafusion.elfhosted.com/manifest.json", "MediaFusion", true),
            AddonConfigEntry("https://comet.elfhosted.com/manifest.json", "Comet", true),
            AddonConfigEntry("https://jackettio.elfhosted.com/manifest.json", "Jackettio", true),
            AddonConfigEntry("https://annatar.elfhosted.com/manifest.json", "Annatar", false),
            AddonConfigEntry("https://knightcrawler.elfhosted.com/manifest.json", "KnightCrawler", false),
            AddonConfigEntry("https://stremio-jackett.elfhosted.com/manifest.json", "Stremio Jackett", false),
            AddonConfigEntry("https://peerflix-addon.onrender.com/manifest.json", "Peerflix", false),
            AddonConfigEntry("https://thepiratebay-plus.strem.fun/manifest.json", "TPB+", false),
            AddonConfigEntry("https://opensubtitles-v3.strem.io/manifest.json", "OpenSubtitles v3", true),
            AddonConfigEntry("https://aiostreams.elfhosted.com/manifest.json", "AIOStreams", false),
            AddonConfigEntry("https://cyberflix.elfhosted.com/manifest.json", "Cyberflix Catalog", false)
        )

        fun normalizeAddonUrl(raw: String): String {
            var u = raw.trim()
            if (u.startsWith("stremio://", ignoreCase = true)) {
                u = "https://" + u.substring("stremio://".length)
            }
            if (!u.endsWith("/manifest.json", ignoreCase = true)) {
                u = u.trimEnd('/') + "/manifest.json"
            }
            return u
        }
    }
}
