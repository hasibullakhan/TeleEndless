package com.awd.teledrive

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi

@HiltAndroidApp
class TeleDriveApplication : Application(), ImageLoaderFactory {
    companion object {
        @Volatile
        var appStartElapsedMs: Long = 0L
            private set
    }

    @javax.inject.Inject
    lateinit var secureSettings: com.awd.teledrive.data.secure.SecureSettings

    override fun onCreate() {
        appStartElapsedMs = android.os.SystemClock.elapsedRealtime()
        super.onCreate()
        com.awd.teledrive.core.CrashLog.install(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        com.awd.teledrive.core.CrashLog.recordMemoryTrim(level)
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        com.awd.teledrive.core.CrashLog.recordMemoryTrim(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    /**
     * Coil's picture cache counts against the cache limit, so it may use at most a fifth of the
     * limit (50-250 MB). Coil asks for its loader after onCreate, so Hilt has injected the settings.
     */
    private fun coilDiskBytes(): Long {
        val max = 250L * 1024L * 1024L
        val min = 50L * 1024L * 1024L
        val limit = runCatching {
            com.awd.teledrive.data.repository.SettingsRepository.snapToOption(
                secureSettings.getLong(
                    com.awd.teledrive.data.repository.SettingsRepository.KEY_CACHE_SIZE_LIMIT,
                    com.awd.teledrive.data.repository.SettingsRepository.DEFAULT_CACHE_SIZE
                )
            )
        }.getOrNull() ?: return max
        return if (limit <= 0L) max else (limit / 5).coerceIn(min, max)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun newImageLoader(): ImageLoader {
        val decodeDispatcher = Dispatchers.IO.limitedParallelism(4)
        return ImageLoader.Builder(this)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .strongReferencesEnabled(true)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("telenest_image_cache"))
                    .maxSizeBytes(coilDiskBytes())
                    .build()
            }
            .decoderDispatcher(decodeDispatcher)
            .fetcherDispatcher(Dispatchers.IO)
            .allowRgb565(true)
            .crossfade(120)
            .respectCacheHeaders(false)
            .build()
    }
}

