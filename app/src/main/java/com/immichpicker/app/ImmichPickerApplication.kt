package com.immichpicker.app

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.immichpicker.app.data.api.ImmichApiClient
import com.immichpicker.app.data.local.LocalMediaScanner
import com.immichpicker.app.data.local.LocalVideoThumbnailFetcher
import com.immichpicker.app.data.prefs.ImmichPreferences
import com.immichpicker.app.data.repository.MediaRepository
import okio.Path.Companion.toOkioPath
import java.io.File

class ImmichPickerApplication : Application(), SingletonImageLoader.Factory {

    lateinit var preferences: ImmichPreferences
        private set
    lateinit var apiClient: ImmichApiClient
        private set
    lateinit var localScanner: LocalMediaScanner
        private set
    lateinit var repository: MediaRepository
        private set

    override fun onCreate() {
        super.onCreate()
        preferences = ImmichPreferences(this)
        apiClient = ImmichApiClient { preferences.config.value }
        localScanner = LocalMediaScanner(this, preferences)
        repository = MediaRepository(
            context = this,
            preferences = preferences,
            apiClient = apiClient,
            localScanner = localScanner
        )
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { apiClient.imageOkHttpClient }))
                add(LocalVideoThumbnailFetcher.Factory(this@ImmichPickerApplication))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "coil_thumb_cache").toOkioPath())
                    .maxSizeBytes(250L * 1024L * 1024L)
                    .build()
            }
            .crossfade(120)
            .build()
    }
}
