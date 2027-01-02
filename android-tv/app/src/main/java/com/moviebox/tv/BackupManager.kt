package com.moviebox.tv

import android.content.SharedPreferences
import android.os.Environment
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService

/** Off-thread atomic backup and restore of CloudStream repos/plugins, settings, favorites, and history in public Documents. */
class BackupManager(
    private val filesDir: File,
    private val prefs: SharedPreferences,
    private val hasStorage: () -> Boolean,
    private val ioExecutor: ExecutorService
) {
    private val backupFiles = listOf(
        "config/cloudstream_repos.json",
        "config/cloudstream_plugins.json",
        "config/config.json",
        "config/tv_config.json",
        "data/favorites.json",
        "data/history.json"
    )

    private fun backupDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "MovieBox-backup")

    /** Writes to a sibling .tmp file, flushes/syncs to storage, then replaces the target atomically. */
    private fun copyAtomically(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, "${dst.name}.tmp")
        try {
            FileInputStream(src).use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output)
                    output.flush()
                    try {
                        output.fd.sync()
                    } catch (_: Exception) {
                    }
                }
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

    fun restoreSync() {
        if (prefs.getBoolean("restore_checked", false) || !hasStorage()) return
        try {
            val src = backupDir()
            for (rel in backupFiles) {
                val f = File(src, File(rel).name)
                if (f.isFile && f.length() > 0) {
                    val dst = File(filesDir, rel)
                    // A late restore must never replace newer local data.
                    if (!dst.isFile || dst.length() == 0L) copyAtomically(f, dst)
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
                if (f.isFile && f.length() > 0) {
                    copyAtomically(f, File(dst, File(rel).name))
                }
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
