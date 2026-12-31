package com.moviebox.tv

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import com.moviebox.tv.livetv.CinematicRed
import com.moviebox.tv.livetv.LiveTvFavoritePlayer
import com.moviebox.tv.livetv.LiveTvScreen
import com.moviebox.tv.livetv.ObsidianCard
import com.moviebox.tv.livetv.ObsidianDark
import com.moviebox.tv.livetv.TextPrimary
import com.moviebox.tv.livetv.TextSecondary

/** Hosts the native Jetpack Compose + Media3 ExoPlayer Live TV experience. */
class LiveTvActivity : ComponentActivity() {
    companion object {
        const val EXTRA_SECTION = "section"
        const val EXTRA_FAVORITE_KEY = "favorite_key"
        const val SECTION_IPTV = "iptv"
        const val SECTION_ANYFILM = "anyfilm"
    }

    /** Sets the saved selection that LiveTvScreen reads. IPTV returns to the last country used. */
    private fun selectSection(section: String?) {
        val prefs = getSharedPreferences("livetv_prefs", MODE_PRIVATE)
        val code = prefs.getString("selected_country_code", "IN_GEO") ?: "IN_GEO"
        val edit = prefs.edit()
        if (code != "AF") {
            edit.putString("iptv_country_code", code)
                .putString("iptv_country_name", prefs.getString("selected_country_name", "India Geo-Locked"))
                .putString("iptv_country_flag", prefs.getString("selected_country_flag", "🇮🇳"))
        }
        if (section == SECTION_ANYFILM) {
            edit.putString("selected_country_code", "AF")
                .putString("selected_country_name", "AnyFilm TV")
                .putString("selected_country_flag", "🎬")
        } else if (section == SECTION_IPTV && code == "AF") {
            edit.putString("selected_country_code", prefs.getString("iptv_country_code", "IN_GEO"))
                .putString("selected_country_name", prefs.getString("iptv_country_name", "India Geo-Locked"))
                .putString("selected_country_flag", prefs.getString("iptv_country_flag", "🇮🇳"))
        }
        edit.apply()
    }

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

        selectSection(intent.getStringExtra(EXTRA_SECTION))

        val favoriteKey = intent.getStringExtra(EXTRA_FAVORITE_KEY)

        setContent {
            MaterialTheme(colorScheme = colorScheme) {
                if (favoriteKey != null) {
                    LiveTvFavoritePlayer(favoriteKey, onExit = { finish() })
                } else {
                    LiveTvScreen(onExit = { finish() }, onNavigate = { target ->
                        startActivity(
                            Intent(this, MainActivity::class.java).putExtra("open", target)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                        finish()
                    })
                }
            }
        }
    }
}
