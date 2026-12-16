package com.moviebox.tv

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import com.moviebox.tv.livetv.CinematicRed
import com.moviebox.tv.livetv.LiveTvScreen
import com.moviebox.tv.livetv.ObsidianCard
import com.moviebox.tv.livetv.ObsidianDark
import com.moviebox.tv.livetv.TextPrimary
import com.moviebox.tv.livetv.TextSecondary

/** Hosts the native Jetpack Compose + Media3 ExoPlayer Live TV experience. */
class LiveTvActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = android.graphics.Color.BLACK
        window.navigationBarColor = android.graphics.Color.BLACK

        val colorScheme = darkColorScheme(
            primary = CinematicRed,
            background = ObsidianDark,
            surface = ObsidianCard,
            onPrimary = TextPrimary,
            onBackground = TextPrimary,
            onSurface = TextPrimary,
            onSurfaceVariant = TextSecondary
        )

        setContent {
            MaterialTheme(colorScheme = colorScheme) {
                LiveTvScreen(onExit = { finish() })
            }
        }
    }
}
