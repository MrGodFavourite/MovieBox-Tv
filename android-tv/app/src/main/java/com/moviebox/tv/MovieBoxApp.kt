package com.moviebox.tv

import android.app.Application
import android.graphics.Bitmap
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache
import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.core.storage.AppDatabase
import com.moviebox.tv.core.storage.SettingsStore
import com.moviebox.tv.core.theme.AppTheme
import com.moviebox.tv.core.util.AppLogger
import com.moviebox.tv.livetv.LiveTvRepository
import com.moviebox.tv.providers.ProviderRegistry
import com.moviebox.tv.providers.addons.AddonClient
import com.moviebox.tv.providers.addons.AddonProvider
import com.moviebox.tv.providers.anifam.AniFamProvider
import com.moviebox.tv.providers.bdix.CircleFtpProvider
import com.moviebox.tv.providers.bdix.DhakaFlixProvider
import com.moviebox.tv.providers.dramachi.DramachiProvider
import com.moviebox.tv.providers.fourkhdhub.FourKHdHubProvider
import com.moviebox.tv.providers.moviebox.MovieBoxProvider
import com.moviebox.tv.providers.mxplayer.MxPlayerProvider

/**
 * Pure Kotlin Application container.
 * - Configures low-RAM Coil (RGB_565 + 15% memory cache cap + onTrimMemory eviction)
 * - Initializes Room DB, SettingsStore, ProviderRegistry (zero duplicates), and LiveTvRepository
 */
class MovieBoxApp : Application(), ImageLoaderFactory {

    lateinit var settings: SettingsStore
        private set
    lateinit var database: AppDatabase
        private set
    lateinit var providers: ProviderRegistry
        private set
    lateinit var liveTvRepository: LiveTvRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppLogger.init(this)
        settings = SettingsStore(this)
        AppTheme.select(settings.themeName)
        database = AppDatabase.getInstance(this)

        val addonClient = AddonClient(database.httpCacheDao())
        providers = ProviderRegistry(
            listOf(
                MovieBoxProvider(),
                AddonProvider(settings, addonClient),
                FourKHdHubProvider(),
                DramachiProvider(),
                MxPlayerProvider(),
                AniFamProvider(),
                CircleFtpProvider(),
                DhakaFlixProvider()
            )
        )
        liveTvRepository = LiveTvRepository(database.httpCacheDao(), database.liveTvFavoriteDao())
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient(NetworkModule.sharedClient)
            .allowRgb565(true)
            .bitmapConfig(Bitmap.Config.RGB_565)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.15)
                    .build()
            }
            .crossfade(false)
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            runCatching { Coil.imageLoader(this).memoryCache?.clear() }
        }
    }

    companion object {
        lateinit var instance: MovieBoxApp
            private set
    }
}
