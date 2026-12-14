package com.moviebox.tv

import android.content.SharedPreferences
import android.os.Environment
import java.io.File
import java.util.concurrent.ExecutorService

/** Off-thread backup and restore of add-ons, settings, favorites, and history in public Documents. */
class BackupManager(
    private val filesDir: File,
    private val prefs: SharedPreferences,
    private val hasStorage: () -> Boolean,
    private val ioExecutor: ExecutorService
) {
    private val backupFiles = listOf(
        "config/addons_config.json",
        "config/config.json",
        "config/tv_config.json",
        "config/addons_seeded.json",
        "data/favorites.json",
        "data/history.json"
    )

    private fun backupDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "MovieBox-backup")

    fun restoreSync() {
        if (prefs.getBoolean("restore_checked", false) || !hasStorage()) return
        try {
            val src = backupDir()
            for (rel in backupFiles) {
                val f = File(src, File(rel).name)
                if (f.isFile && f.length() > 0) {
                    val dst = File(filesDir, rel)
                    dst.parentFile?.mkdirs()
                    f.copyTo(dst, overwrite = true)
                }
            }
        } catch (_: Exception) {
        }
        prefs.edit().putBoolean("restore_checked", true).apply()
    }

    fun backupSync() {
        if (!hasStorage() || !prefs.getBoolean("restore_checked", false)) return
        try {
            val dst = backupDir()
            dst.mkdirs()
            for (rel in backupFiles) {
                val f = File(filesDir, rel)
                if (f.isFile && f.length() > 0) f.copyTo(File(dst, File(rel).name), overwrite = true)
            }
        } catch (_: Exception) {
        }
    }

    fun backupAsync() {
        if (!ioExecutor.isShutdown) {
            ioExecutor.execute { backupSync() }
        }
    }
}
