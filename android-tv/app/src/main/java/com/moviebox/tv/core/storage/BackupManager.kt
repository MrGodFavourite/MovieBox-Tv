package com.moviebox.tv.core.storage

import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Atomic JSON backup & restore in public Documents/MovieBox-backup.
 * Maintains backwards compatibility with legacy Rust+Compose backup files
 * (`favorites.json`, `history.json`, `addons_config.json`, `config.json`).
 */
class BackupManager(
    private val db: AppDatabase,
    private val settings: SettingsStore,
    private val hasStoragePermission: () -> Boolean
) {
    fun backupDir(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
        "MovieBox-backup"
    )

    private fun writeAtomically(dst: File, content: String) {
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, "${dst.name}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!tmp.renameTo(dst)) {
                if (dst.exists()) dst.delete()
                if (!tmp.renameTo(dst)) {
                    tmp.copyTo(dst, overwrite = true)
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    suspend fun backupNow(): Result<File> = withContext(Dispatchers.IO) {
        if (!hasStoragePermission()) {
            return@withContext Result.failure(IllegalStateException("Storage permission not granted"))
        }
        runCatching {
            val dir = backupDir().apply { mkdirs() }

            // 1. config.json
            val cfg = JSONObject().apply {
                put("theme", settings.themeName)
                put("active_provider", settings.activeProvider)
                put("show_watch_history_home", settings.showWatchHistoryOnHome)
                put("show_favorites_home", settings.showFavoritesOnHome)
                put("show_livetv_home_favs", settings.showLiveTvInHomeFavorites)
                put("doh_enabled", settings.dohEnabled)
                put("player_pref", settings.playerPreference)
                put("livetv_country", settings.liveTvCountry)
                settings.downloadDirPath?.let { put("download_dir", it) }
            }
            writeAtomically(File(dir, "config.json"), cfg.toString(2))

            // 2. addons_config.json
            val addonsArr = JSONArray()
            for (addon in settings.getAddons()) {
                addonsArr.put(
                    JSONObject().apply {
                        put("url", addon.url)
                        put("name", addon.name)
                        put("enabled", addon.enabled)
                    }
                )
            }
            writeAtomically(File(dir, "addons_config.json"), addonsArr.toString(2))

            // 3. favorites.json
            val favArr = JSONArray()
            for (fav in db.favoriteDao().getAll()) {
                favArr.put(
                    JSONObject().apply {
                        put("provider", fav.provider)
                        put("subject_id", fav.subjectId)
                        put("title", fav.title)
                        put("year", fav.year)
                        put("is_series", fav.isSeries)
                        put("cover_url", fav.coverUrl)
                        put("added_at", fav.addedAtMs)
                    }
                )
            }
            writeAtomically(File(dir, "favorites.json"), favArr.toString(2))

            // 4. history.json
            val histArr = JSONArray()
            for (h in db.watchHistoryDao().getRecent(200)) {
                histArr.put(
                    JSONObject().apply {
                        put("provider", h.provider)
                        put("subject_id", h.subjectId)
                        put("title", h.title)
                        put("year", h.year)
                        put("is_series", h.isSeries)
                        put("season", h.season)
                        put("episode", h.episode)
                        put("cover_url", h.coverUrl)
                        put("progress_secs", h.progressSecs)
                        put("duration_secs", h.durationSecs)
                        put("completed", h.completed)
                        put("updated_at", h.updatedAtMs)
                    }
                )
            }
            writeAtomically(File(dir, "history.json"), histArr.toString(2))

            // 5. livetv_favorites.json
            val tvArr = JSONArray()
            for (tv in db.liveTvFavoriteDao().getAll()) {
                tvArr.put(
                    JSONObject().apply {
                        put("channel_id", tv.channelId)
                        put("name", tv.name)
                        put("logo_url", tv.logoUrl)
                        put("stream_url", tv.streamUrl)
                        put("group_title", tv.groupTitle)
                        put("country_code", tv.countryCode)
                        put("headers_json", tv.headersJson)
                        put("drm_scheme", tv.drmScheme)
                        put("drm_license_url", tv.drmLicenseUrl)
                        put("added_at", tv.addedAtMs)
                    }
                )
            }
            writeAtomically(File(dir, "livetv_favorites.json"), tvArr.toString(2))

            dir
        }
    }

    suspend fun restoreNow(): Result<Int> = withContext(Dispatchers.IO) {
        if (!hasStoragePermission()) {
            return@withContext Result.failure(IllegalStateException("Storage permission not granted"))
        }
        runCatching {
            val dir = backupDir()
            if (!dir.isDirectory) return@runCatching 0
            var restoredCount = 0

            // 1. config.json
            File(dir, "config.json").takeIf { it.isFile && it.length() > 0 }?.let { f ->
                runCatching {
                    val o = JSONObject(f.readText())
                    o.optString("theme").takeIf { it.isNotBlank() }?.let { settings.themeName = it }
                    o.optString("active_provider").takeIf { it.isNotBlank() }?.let { settings.activeProvider = it }
                    if (o.has("show_watch_history_home")) settings.showWatchHistoryOnHome = o.optBoolean("show_watch_history_home", true)
                    if (o.has("show_favorites_home")) settings.showFavoritesOnHome = o.optBoolean("show_favorites_home", true)
                    if (o.has("show_livetv_home_favs")) settings.showLiveTvInHomeFavorites = o.optBoolean("show_livetv_home_favs", true)
                    if (o.has("doh_enabled")) settings.dohEnabled = o.optBoolean("doh_enabled", false)
                    o.optString("player_pref").takeIf { it.isNotBlank() }?.let { settings.playerPreference = it }
                    o.optString("livetv_country").takeIf { it.isNotBlank() }?.let { settings.liveTvCountry = it }
                    o.optString("download_dir").takeIf { it.isNotBlank() }?.let { settings.downloadDirPath = it }
                    restoredCount++
                }
            }

            // 2. addons_config.json (supports both array format and legacy { "addons": [...] } format)
            File(dir, "addons_config.json").takeIf { it.isFile && it.length() > 0 }?.let { f ->
                runCatching {
                    val text = f.readText().trim()
                    val arr = if (text.startsWith("[")) JSONArray(text)
                    else JSONObject(text).optJSONArray("addons") ?: JSONArray()
                    val parsed = mutableListOf<AddonConfigEntry>()
                    for (i in 0 until arr.length()) {
                        val item = arr.opt(i)
                        if (item is JSONObject) {
                            val url = item.optString("url", item.optString("manifest_url", "")).trim()
                            if (url.isNotEmpty()) {
                                parsed.add(
                                    AddonConfigEntry(
                                        url = SettingsStore.normalizeAddonUrl(url),
                                        name = item.optString("name", ""),
                                        enabled = item.optBoolean("enabled", true)
                                    )
                                )
                            }
                        } else if (item is String && item.isNotBlank()) {
                            parsed.add(AddonConfigEntry(SettingsStore.normalizeAddonUrl(item), "", true))
                        }
                    }
                    if (parsed.isNotEmpty()) {
                        settings.saveAddons(parsed)
                        restoredCount++
                    }
                }
            }

            // 3. favorites.json
            File(dir, "favorites.json").takeIf { it.isFile && it.length() > 0 }?.let { f ->
                runCatching {
                    val text = f.readText().trim()
                    val arr = if (text.startsWith("[")) JSONArray(text)
                    else JSONObject(text).optJSONArray("items") ?: JSONArray()
                    val entities = mutableListOf<FavoriteEntity>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val sid = o.optString("subject_id", o.optString("id", "")).trim()
                        val title = o.optString("title", "").trim()
                        if (sid.isNotEmpty() && title.isNotEmpty()) {
                            entities.add(
                                FavoriteEntity(
                                    provider = o.optString("provider", "moviebox").lowercase(),
                                    subjectId = sid,
                                    title = title,
                                    year = o.optString("year", ""),
                                    isSeries = o.optBoolean("is_series", o.optBoolean("series", false)),
                                    coverUrl = o.optString("cover_url", o.optString("poster", "")),
                                    addedAtMs = o.optLong("added_at", System.currentTimeMillis())
                                )
                            )
                        }
                    }
                    if (entities.isNotEmpty()) {
                        db.favoriteDao().upsertAll(entities)
                        restoredCount++
                    }
                }
            }

            // 4. history.json
            File(dir, "history.json").takeIf { it.isFile && it.length() > 0 }?.let { f ->
                runCatching {
                    val text = f.readText().trim()
                    val arr = if (text.startsWith("[")) JSONArray(text)
                    else JSONObject(text).optJSONArray("entries") ?: JSONArray()
                    val entities = mutableListOf<WatchHistoryEntity>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val sid = o.optString("subject_id", o.optString("id", "")).trim()
                        val title = o.optString("title", "").trim()
                        if (sid.isNotEmpty() && title.isNotEmpty()) {
                            entities.add(
                                WatchHistoryEntity(
                                    provider = o.optString("provider", "moviebox").lowercase(),
                                    subjectId = sid,
                                    title = title,
                                    year = o.optString("year", ""),
                                    isSeries = o.optBoolean("is_series", o.optBoolean("series", false)),
                                    season = o.optInt("season", 0),
                                    episode = o.optInt("episode", 0),
                                    coverUrl = o.optString("cover_url", o.optString("poster", "")),
                                    progressSecs = o.optLong("progress_secs", 0L),
                                    durationSecs = o.optLong("duration_secs", 0L),
                                    completed = o.optBoolean("completed", false),
                                    updatedAtMs = o.optLong("updated_at", System.currentTimeMillis())
                                )
                            )
                        }
                    }
                    if (entities.isNotEmpty()) {
                        db.watchHistoryDao().upsertAll(entities)
                        restoredCount++
                    }
                }
            }

            // 5. livetv_favorites.json
            File(dir, "livetv_favorites.json").takeIf { it.isFile && it.length() > 0 }?.let { f ->
                runCatching {
                    val arr = JSONArray(f.readText().trim())
                    val entities = mutableListOf<LiveTvFavoriteEntity>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val cid = o.optString("channel_id", "").trim()
                        val name = o.optString("name", "").trim()
                        if (cid.isNotEmpty() && name.isNotEmpty()) {
                            entities.add(
                                LiveTvFavoriteEntity(
                                    channelId = cid,
                                    name = name,
                                    logoUrl = o.optString("logo_url", ""),
                                    streamUrl = o.optString("stream_url", ""),
                                    groupTitle = o.optString("group_title", ""),
                                    countryCode = o.optString("country_code", "IN"),
                                    headersJson = o.optString("headers_json", "{}"),
                                    drmScheme = o.optString("drm_scheme", ""),
                                    drmLicenseUrl = o.optString("drm_license_url", ""),
                                    addedAtMs = o.optLong("added_at", System.currentTimeMillis())
                                )
                            )
                        }
                    }
                    if (entities.isNotEmpty()) {
                        db.liveTvFavoriteDao().upsertAll(entities)
                        restoredCount++
                    }
                }
            }

            restoredCount
        }
    }
}
