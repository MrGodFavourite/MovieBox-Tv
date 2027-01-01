package com.moviebox.tv.backend

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class BackendConfig(
    var autoUpdate: Boolean = true,
    var movieboxExtendedCompat: Boolean = false,
    var activeTheme: String = "OLED",
    var downloadDir: String? = null,
    var movieboxEnabled: Boolean = true,
    var fourkhdhubEnabled: Boolean = true,
    var dramachiEnabled: Boolean = true,
    var mxplayerEnabled: Boolean = true,
    var anifamEnabled: Boolean = true,
    var bdixCircleFtpEnabled: Boolean = false,
    var bdixDhakaFlixEnabled: Boolean = false,
    var addonsEnabled: Boolean = true
)

data class StoredAddon(
    val name: String,
    val manifestUrl: String,
    var enabled: Boolean = true
)

data class StoredHistoryItem(
    val provider: String,
    val subjectId: String,
    val title: String,
    val year: String,
    val series: Boolean,
    val season: Int,
    val episode: Int,
    val coverUrl: String,
    val progressSecs: Long,
    val durationSecs: Long,
    val completed: Boolean,
    val updatedAt: Long
)

data class StoredFavoriteItem(
    val provider: String,
    val subjectId: String,
    val title: String,
    val year: String,
    val series: Boolean,
    val coverUrl: String,
    val addedAt: Long
)

/**
 * Thread-safe synchronized JSON store compatible with `main`'s config/data/backup layout.
 */
class JsonStore(
    private val configDir: File,
    private val dataDir: File,
    private val cacheDir: File,
    private val defaultDownloadDir: String
) {
    private val lock = Any()

    private val configFile = File(configDir, "config.json")
    private val addonsFile = File(configDir, "addons_config.json")
    private val addonsSeededFile = File(configDir, "addons_seeded.json")
    private val historyFile = File(dataDir, "history.json")
    private val favoritesFile = File(dataDir, "favorites.json")

    companion object {
        val DEFAULT_ADDONS: List<Pair<String, String>> = listOf(
            "Torrentio" to "https://torrentio.strem.fun/manifest.json",
            "NoTorrent2" to "https://addon.notorrent2.workers.dev/manifest.json",
            "HDHub" to "https://hdhub.thevolecitor.qzz.io/eyJ0b3Jib3giOiJ1bnNldCIsInF1YWxpdGllcyI6IjEwODBwLDcyMHAsNDgwcCIsInNvcnQiOiJkZXNjIn0/manifest.json",
            "Absolute Cinema" to "https://cinema.debrid.in/manifest.json",
            "PenguPlay" to "https://pengu.uk/manifest.json",
            "WebStreamrMBG" to "https://87d6a6ef6b58-webstreamrmbg.baby-beamup.club/manifest.json",
            "FlixNest" to "https://flixnest.app/flix-streams/manifest.json",
            "TorrentClaw" to "https://torrentclaw.com/api/stremio/manifest.json",
            "Nebula Streams" to "https://nebulastreams.onrender.com/manifest.json",
            "AnimeStream" to "https://animestream-addon.keypop3750.workers.dev/manifest.json",
            "YAStream" to "https://yastream.tamthai.de/manifest.json",
            "Pipe" to "https://pipe.boringways.workers.dev/manifest.json",
            "CNCVerse Bridge" to "https://cncverse.dpdns.org/manifest.json",
            "ShowBox" to "https://showbox.codiv.dpdns.org/manifest.json",
            "PlavioHD" to "https://hd.plavio.site/manifest.json",
            "DesiTVHub" to "https://manifest.desitvhub.eu.org/manifest.json"
        )
    }

    private fun writeAtomically(file: File, content: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
    }

    fun loadConfig(): BackendConfig = synchronized(lock) {
        val cfg = BackendConfig()
        if (!configFile.exists()) return cfg
        runCatching {
            val o = JSONObject(configFile.readText())
            cfg.autoUpdate = o.optBoolean("auto_update", true)
            cfg.movieboxExtendedCompat = o.optBoolean("moviebox_extended_compat", false)
            cfg.activeTheme = o.optString("active_theme", "OLED").ifBlank { "OLED" }
            cfg.downloadDir = o.optString("download_dir", "").ifBlank { null }
            cfg.movieboxEnabled = o.optBoolean("moviebox_enabled", true)
            cfg.fourkhdhubEnabled = o.optBoolean("fourkhdhub_enabled", true)
            cfg.dramachiEnabled = o.optBoolean("dramachi_enabled", true)
            cfg.mxplayerEnabled = o.optBoolean("mxplayer_enabled", true)
            cfg.anifamEnabled = o.optBoolean("anifam_enabled", true)
            cfg.bdixCircleFtpEnabled = o.optBoolean("bdix_circleftp_enabled", false)
            cfg.bdixDhakaFlixEnabled = o.optBoolean("bdix_dhakaflix_enabled", false)
            cfg.addonsEnabled = o.optBoolean("addons_enabled", true)
        }
        cfg
    }

    fun saveConfig(cfg: BackendConfig) = synchronized(lock) {
        val o = JSONObject().apply {
            put("auto_update", cfg.autoUpdate)
            put("moviebox_extended_compat", cfg.movieboxExtendedCompat)
            put("active_theme", cfg.activeTheme)
            if (!cfg.downloadDir.isNullOrBlank()) put("download_dir", cfg.downloadDir)
            put("moviebox_enabled", cfg.movieboxEnabled)
            put("fourkhdhub_enabled", cfg.fourkhdhubEnabled)
            put("dramachi_enabled", cfg.dramachiEnabled)
            put("mxplayer_enabled", cfg.mxplayerEnabled)
            put("anifam_enabled", cfg.anifamEnabled)
            put("bdix_circleftp_enabled", cfg.bdixCircleFtpEnabled)
            put("bdix_dhakaflix_enabled", cfg.bdixDhakaFlixEnabled)
            put("addons_enabled", cfg.addonsEnabled)
        }
        writeAtomically(configFile, o.toString(2))
    }

    fun resolvedDownloadDir(cfg: BackendConfig = loadConfig()): String =
        cfg.downloadDir?.takeIf { it.isNotBlank() } ?: defaultDownloadDir

    fun loadAddons(): MutableList<StoredAddon> = synchronized(lock) {
        val list = mutableListOf<StoredAddon>()
        if (addonsFile.exists()) {
            runCatching {
                val arr = JSONArray(addonsFile.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val url = o.optString("manifest_url", o.optString("url", "")).trim()
                    if (url.isEmpty()) continue
                    val name = o.optString("name", url)
                    val enabled = o.optBoolean("enabled", true)
                    list.add(StoredAddon(name, url, enabled))
                }
            }
        }
        val seeded = HashSet<String>()
        if (addonsSeededFile.exists()) {
            runCatching {
                val arr = JSONArray(addonsSeededFile.readText())
                for (i in 0 until arr.length()) seeded.add(arr.optString(i).lowercase())
            }
        }
        var changed = false
        for ((name, url) in DEFAULT_ADDONS) {
            val key = url.trim().trimEnd('/').lowercase()
            if (key !in seeded) {
                seeded.add(key)
                if (list.none { it.manifestUrl.trim().trimEnd('/').lowercase() == key }) {
                    list.add(StoredAddon(name, url, true))
                }
                changed = true
            }
        }
        if (changed || !addonsFile.exists()) {
            saveAddonsLocked(list)
            val sArr = JSONArray()
            seeded.forEach { sArr.put(it) }
            writeAtomically(addonsSeededFile, sArr.toString())
        }
        list
    }

    fun saveAddons(list: List<StoredAddon>) = synchronized(lock) {
        saveAddonsLocked(list)
    }

    private fun saveAddonsLocked(list: List<StoredAddon>) {
        val arr = JSONArray()
        for (a in list) {
            arr.put(JSONObject().apply {
                put("name", a.name)
                put("manifest_url", a.manifestUrl)
                put("enabled", a.enabled)
            })
        }
        writeAtomically(addonsFile, arr.toString(2))
    }

    fun loadHistory(): MutableList<StoredHistoryItem> = synchronized(lock) {
        val out = mutableListOf<StoredHistoryItem>()
        if (!historyFile.exists()) return out
        runCatching {
            val text = historyFile.readText().trim()
            val arr = when {
                text.startsWith("[") -> JSONArray(text)
                text.startsWith("{") -> JSONObject(text).optJSONArray("recent") ?: JSONArray()
                else -> JSONArray()
            }
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sid = o.optString("subject_id", o.optString("id", "")).trim()
                if (sid.isEmpty()) continue
                out.add(
                    StoredHistoryItem(
                        provider = o.optString("provider", "moviebox"),
                        subjectId = sid,
                        title = o.optString("title", ""),
                        year = o.optString("year", o.optString("release_year", "")),
                        series = o.optBoolean("series", o.optInt("stype", 1) == 2),
                        season = o.optInt("season", 0),
                        episode = o.optInt("episode", 0),
                        coverUrl = o.optString("cover_url", o.optString("image", "")),
                        progressSecs = o.optLong("progress_secs", 0L),
                        durationSecs = o.optLong("duration_secs", 0L),
                        completed = o.optBoolean("completed", false),
                        updatedAt = o.optLong("updated_at", 0L)
                    )
                )
            }
        }
        out.sortByDescending { it.updatedAt }
        out
    }

    fun recordHistory(item: StoredHistoryItem) = synchronized(lock) {
        val list = loadHistory()
        list.removeAll {
            it.provider.equals(item.provider, true) &&
                it.subjectId == item.subjectId
        }
        list.add(0, item)
        saveHistoryLocked(list.take(80))
    }

    fun removeHistory(provider: String, subjectId: String, season: Int, episode: Int) = synchronized(lock) {
        val list = loadHistory()
        val before = list.size
        list.removeAll {
            (provider.isBlank() || it.provider.equals(provider, true)) &&
                it.subjectId == subjectId &&
                (season == 0 || it.season == season) &&
                (episode == 0 || it.episode == episode)
        }
        if (list.size == before) {
            list.removeAll { it.subjectId == subjectId }
        }
        saveHistoryLocked(list)
    }

    fun clearHistory() = synchronized(lock) {
        saveHistoryLocked(emptyList())
    }

    private fun saveHistoryLocked(list: List<StoredHistoryItem>) {
        val arr = JSONArray()
        for (h in list) {
            arr.put(JSONObject().apply {
                put("provider", h.provider)
                put("subject_id", h.subjectId)
                put("title", h.title)
                put("year", h.year)
                put("series", h.series)
                put("season", h.season)
                put("episode", h.episode)
                put("cover_url", h.coverUrl)
                put("progress_secs", h.progressSecs)
                put("duration_secs", h.durationSecs)
                put("completed", h.completed)
                put("updated_at", h.updatedAt)
            })
        }
        val root = JSONObject().apply { put("recent", arr) }
        writeAtomically(historyFile, root.toString(2))
    }

    fun loadFavorites(): MutableList<StoredFavoriteItem> = synchronized(lock) {
        val out = mutableListOf<StoredFavoriteItem>()
        if (!favoritesFile.exists()) return out
        runCatching {
            val text = favoritesFile.readText().trim()
            val arr = when {
                text.startsWith("[") -> JSONArray(text)
                text.startsWith("{") -> JSONObject(text).optJSONArray("items")
                    ?: JSONObject(text).optJSONArray("favorites")
                    ?: JSONArray()
                else -> JSONArray()
            }
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sid = o.optString("subject_id", o.optString("id", "")).trim()
                if (sid.isEmpty()) continue
                out.add(
                    StoredFavoriteItem(
                        provider = o.optString("provider", "moviebox"),
                        subjectId = sid,
                        title = o.optString("title", ""),
                        year = o.optString("year", o.optString("release_year", "")),
                        series = o.optBoolean("series", o.optInt("stype", 1) == 2),
                        coverUrl = o.optString("cover_url", o.optString("image", "")),
                        addedAt = o.optLong("added_at", 0L)
                    )
                )
            }
        }
        out.sortByDescending { it.addedAt }
        out
    }

    fun isFavorite(provider: String, subjectId: String): Boolean = synchronized(lock) {
        loadFavorites().any {
            it.provider.equals(provider, true) && it.subjectId == subjectId
        }
    }

    fun toggleFavorite(item: StoredFavoriteItem): Boolean = synchronized(lock) {
        val list = loadFavorites()
        val removed = list.removeAll {
            it.provider.equals(item.provider, true) && it.subjectId == item.subjectId
        }
        val nowFav = if (removed) {
            false
        } else {
            list.add(0, item)
            true
        }
        val arr = JSONArray()
        for (f in list) {
            arr.put(JSONObject().apply {
                put("provider", f.provider)
                put("subject_id", f.subjectId)
                put("title", f.title)
                put("year", f.year)
                put("series", f.series)
                put("cover_url", f.coverUrl)
                put("added_at", f.addedAt)
            })
        }
        val root = JSONObject().apply { put("items", arr) }
        writeAtomically(favoritesFile, root.toString(2))
        nowFav
    }

    fun clearCache(): Boolean = synchronized(lock) {
        runCatching {
            cacheDir.listFiles()?.forEach { it.deleteRecursively() }
            true
        }.getOrDefault(false)
    }
}
