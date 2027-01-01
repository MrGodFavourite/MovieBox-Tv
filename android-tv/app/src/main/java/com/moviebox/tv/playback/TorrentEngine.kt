package com.moviebox.tv.playback

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/**
 * Clean TorrentEngine interface.
 * Default implementation hands off magnets to TorrServe / external torrent apps (zero .so files).
 * Can be swapped for libtorrent4j Maven drop-in later without changing UI or providers.
 */
interface TorrentEngine {
    fun openMagnet(magnetUri: String, title: String)
}

class ExternalMagnetTorrentEngine(private val context: Context) : TorrentEngine {
    override fun openMagnet(magnetUri: String, title: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(magnetUri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("title", title)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            Toast.makeText(
                context,
                "Install TorrServe or a torrent player to open magnet links.",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
