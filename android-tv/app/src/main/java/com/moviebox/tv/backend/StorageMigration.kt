package com.moviebox.tv.backend

import java.io.File
import java.util.Locale

/**
 * One-time storage migration run on first launch after replacing CloudStream, Castle,
 * and PikaShow with Stremio addon support.
 */
object StorageMigration {
    private const val MARKER_FILE = ".stremio_migration_v1"

    private val KEPT_BUILT_IN_PROVIDERS = setOf(
        "moviebox",
        "fourkhdhub",
        "4khdhub",
        "mxplayer",
        "mx player",
        "anifam",
        "addons"
    )

    fun shouldKeepProvider(provider: String): Boolean {
        val norm = provider.trim().lowercase(Locale.US)
        return norm in KEPT_BUILT_IN_PROVIDERS ||
            norm == "stremio" ||
            norm.startsWith("stremio:")
    }

    /**
     * Deletes legacy CloudStream config, plugin, and DEX cache files and removes
     * history/favorites belonging to removed providers (castle, pikashow, and old
     * CloudStream plugins). Executes at most once per installation.
     */
    fun runOnce(
        configDir: File,
        filesDir: File,
        cacheDir: File,
        store: JsonStore
    ): Boolean {
        configDir.mkdirs()
        val marker = File(configDir, MARKER_FILE)
        if (marker.exists()) return false

        // 1. Delete legacy CloudStream config, plugin, and DEX cache files.
        runCatching { File(configDir, "cloudstream_repos.json").delete() }
        runCatching { File(configDir, "cloudstream_plugins.json").delete() }
        runCatching { File(filesDir, "cloudstream").deleteRecursively() }
        runCatching { File(cacheDir, "cloudstream_dex").deleteRecursively() }

        // 2. Purge history and favorites from castle, pikashow, and old CloudStream providers.
        // Stremio entries are explicitly preserved and are never purged later when an addon is disabled.
        runCatching {
            store.pruneProviders(::shouldKeepProvider)
        }

        // 3. Record completion atomically so migration runs only once.
        runCatching {
            val tmp = File(configDir, "$MARKER_FILE.tmp")
            tmp.writeText("1")
            if (!tmp.renameTo(marker)) {
                marker.writeText("1")
                tmp.delete()
            }
        }
        return true
    }
}
