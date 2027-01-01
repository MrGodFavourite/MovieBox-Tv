package com.moviebox.tv.livetv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Plays a favourite picked on Home. Channel up/down moves through the Live TV favourites. */
@Composable
fun LiveTvFavoritePlayer(key: String, onExit: () -> Unit) {
    val context = LocalContext.current
    val favorites = remember { liveFavorites(context) }
    var selected by remember { mutableStateOf(favorites.firstOrNull { it.key == key }) }
    var playing by remember { mutableStateOf<UnifiedChannel?>(null) }

    LaunchedEffect(selected) {
        val target = selected
        if (target == null) {
            onExit()
        } else {
            playing = freshChannel(context, target)
        }
    }
    BackHandler(enabled = playing == null) { onExit() }

    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        val channel = playing
        if (channel == null) {
            CircularProgressIndicator(color = Color.White)
        } else {
            UnifiedLiveTvPlayerDialog(
                channel = channel,
                // The playing copy may have a newer link; keep it in the list so zapping finds it.
                channels = favorites.map { if (it.key == selected?.key) channel else it.channel },
                onSelectChannel = { next ->
                    val match = favorites.firstOrNull { channelIdentityKey(it.channel) == channelIdentityKey(next) }
                    if (match != null) {
                        selected = match
                    }
                },
                onDismiss = onExit
            )
        }
    }
}
