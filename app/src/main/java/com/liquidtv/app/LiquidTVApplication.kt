package com.liquidtv.app

import android.app.ActivityManager
import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.liquidtv.app.data.worker.PlaylistSyncWorker
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import javax.inject.Inject

@HiltAndroidApp
class LiquidTVApplication : Application(), Configuration.Provider, ImageLoaderFactory {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var userPreferencesRepository: UserPreferencesRepository

    @Inject
    lateinit var okHttpClientLazy: dagger.Lazy<OkHttpClient>

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            val prefs = userPreferencesRepository.userPreferences.firstOrNull() ?: return@launch
            PlaylistSyncWorker.schedule(
                context = this@LiquidTVApplication,
                enabled = prefs.autoRefreshEnabled,
                intervalHours = prefs.autoRefreshInterval,
            )
        }
    }

    override fun newImageLoader(): ImageLoader {
        val isLowRam = (getSystemService(ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice == true
        return ImageLoader.Builder(this)
            .okHttpClient { okHttpClientLazy.get() }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(if (isLowRam) 0.12 else 0.18)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(if (isLowRam) 32L * 1024 * 1024 else 48L * 1024 * 1024)
                    .build()
            }
            .allowRgb565(isLowRam)
            .crossfade(!isLowRam)
            .respectCacheHeaders(false)
            .build()
    }
}
