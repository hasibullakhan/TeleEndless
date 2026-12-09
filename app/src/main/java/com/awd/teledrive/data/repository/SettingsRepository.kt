package com.awd.teledrive.data.repository

import android.content.Context
import java.io.File
import android.util.Log
import com.awd.teledrive.data.remote.TelegramClient
import com.awd.teledrive.data.secure.SecureSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SettingsRepository @Inject constructor(
    private val telegramClient: TelegramClient,
    private val secureSettings: SecureSettings,
    @param:ApplicationContext private val context: Context
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    data class CacheStatistics(
        val totalSize: Long = 0,
        val thumbnails: Long = 0,
        val mediaAndFiles: Long = 0,
        val database: Long = 0
    )

    private val _cacheSizeLimit = MutableStateFlow(snapToOption(secureSettings.getLong(KEY_CACHE_SIZE_LIMIT, DEFAULT_CACHE_SIZE)))
    val cacheSizeLimit = _cacheSizeLimit.asStateFlow()

    private val _cacheLimitEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val cacheLimitEvent = _cacheLimitEvent.asSharedFlow()

    private val _isThumbnailAutoDownloadEnabled = MutableStateFlow(secureSettings.getBoolean(KEY_THUMBNAIL_AUTO_DOWNLOAD, true))
    val isThumbnailAutoDownloadEnabled = _isThumbnailAutoDownloadEnabled.asStateFlow()

    private val _isBackupWifiOnlyEnabled = MutableStateFlow(secureSettings.getBoolean(KEY_BACKUP_WIFI_ONLY, true))
    val isBackupWifiOnlyEnabled = _isBackupWifiOnlyEnabled.asStateFlow()

    private val _isAutoBackupEnabled = MutableStateFlow(secureSettings.getBoolean(KEY_AUTO_BACKUP, false))
    val isAutoBackupEnabled = _isAutoBackupEnabled.asStateFlow()

    fun setCacheSizeLimit(limitBytes: Long) {
        secureSettings.saveLong(KEY_CACHE_SIZE_LIMIT, limitBytes)
        _cacheSizeLimit.value = limitBytes
        applyCacheSettings()
    }

    fun setThumbnailAutoDownloadEnabled(enabled: Boolean) {
        secureSettings.saveBoolean(KEY_THUMBNAIL_AUTO_DOWNLOAD, enabled)
        _isThumbnailAutoDownloadEnabled.value = enabled
    }

    fun setBackupWifiOnlyEnabled(enabled: Boolean) {
        secureSettings.saveBoolean(KEY_BACKUP_WIFI_ONLY, enabled)
        _isBackupWifiOnlyEnabled.value = enabled
    }

    fun setAutoBackupEnabled(enabled: Boolean) {
        secureSettings.saveBoolean(KEY_AUTO_BACKUP, enabled)
        _isAutoBackupEnabled.value = enabled
    }

    /** The limit is enforced automatically by [CacheJanitor]; there is no "cache full" popup any more. */
    fun checkCacheLimit(): Boolean = false

    /** Asks [CacheJanitor] to apply the limit now (Telegram options + trimming the oldest files). */
    fun applyCacheSettings() {
        _cacheLimitEvent.tryEmit(Unit)
    }

    fun triggerCacheCheck() {
        _cacheLimitEvent.tryEmit(Unit)
    }

    private fun calculateDirectorySize(directory: java.io.File): Long {
        var size: Long = 0
        directory.listFiles()?.forEach { file ->
            size += if (file.isDirectory) calculateDirectorySize(file) else file.length()
        }
        return size
    }

    fun clearCacheAggrersively(onComplete: () -> Unit = {}) {
        // Aggressive clearing: delete all files except for some essential ones if needed.
        // TdApi.OptimizeStorage parameters:
        // size, ttl, count, immunityDelay, fileTypes, chatIds, excludeChatIds, returnDeletedFileStatistics, chatLimit
        telegramClient.send(TdApi.OptimizeStorage(
            0, // size 0 means clear everything possible
            0, // ttl 0 means no time immunity
            0, // count 0 means delete all files
            0, // immunityDelay 0
            null, // all file types
            null, // all chats
            null, // no excluded chats
            true,
            0
        )) {
            onComplete()
        }
    }

    fun getStorageStatistics(onResult: (CacheStatistics) -> Unit) {
        telegramClient.send(TdApi.GetStorageStatistics(100)) { result ->
            if (result is TdApi.StorageStatistics) {
                ioScope.launch { onResult(mapStatistics(result)) }
            } else {
                onResult(CacheStatistics())
            }
        }
    }

    private fun mapStatistics(result: TdApi.StorageStatistics): CacheStatistics {
        var thumbnails = 0L
        var photos = 0L
        var videos = 0L
        var audio = 0L
        var documents = 0L
        var others = 0L

        result.byChat.forEach { chatStat ->
            chatStat.byFileType.forEach { stat ->
                when (stat.fileType) {
                    is TdApi.FileTypeThumbnail -> thumbnails += stat.size
                    is TdApi.FileTypePhoto -> photos += stat.size
                    is TdApi.FileTypeVideo, is TdApi.FileTypeVideoNote -> videos += stat.size
                    is TdApi.FileTypeAudio, is TdApi.FileTypeVoiceNote -> audio += stat.size
                    is TdApi.FileTypeDocument -> documents += stat.size
                    else -> others += stat.size
                }
            }
        }

        val appCacheSize = calculateDirectorySize(context.cacheDir) +
            (context.externalCacheDir?.let { calculateDirectorySize(it) } ?: 0L)
        val noBackupSize = runCatching { calculateDirectorySize(context.noBackupFilesDir) }.getOrDefault(0L)
        val totalRawSize = calculateDirectorySize(context.filesDir) + noBackupSize + appCacheSize

        val mediaAndFilesTotal = photos + videos + audio + documents + others
        val thumbnailsTotal = thumbnails + appCacheSize
        val databaseAndSystem = (totalRawSize - (mediaAndFilesTotal + thumbnailsTotal)).coerceAtLeast(0L)

        return CacheStatistics(
            totalSize = totalRawSize,
            thumbnails = thumbnailsTotal,
            mediaAndFiles = mediaAndFilesTotal,
            database = databaseAndSystem
        )
    }

    fun clearCacheByType(fileType: TdApi.FileType?, isMediaAndFiles: Boolean = false, onResult: (CacheStatistics) -> Unit) {
        val fileTypes = if (isMediaAndFiles) {
            arrayOf(
                TdApi.FileTypePhoto(),
                TdApi.FileTypeVideo(),
                TdApi.FileTypeAudio(),
                TdApi.FileTypeDocument(),
                TdApi.FileTypeNone()
            )
        } else if (fileType != null && fileType !is TdApi.FileTypeNone) {
            arrayOf(fileType)
        } else {
            null
        }
        
        // Thumbnails or "all": also the app's own preview caches. Copies of uploads that are running now
        // are never deleted (clearing all of cacheDir used to break them).
        if (fileType == null || fileType is TdApi.FileTypeThumbnail || (fileType is TdApi.FileTypeNone && !isMediaAndFiles)) {
            try {
                CacheFiles.clearAppPreviewCaches(context)
            } catch (e: Exception) {
                Log.e("SettingsRepo", "Failed to clear the app's preview caches", e)
            }
        }

        // Every signed-in account's cache counts (Storage Details shows them together), so clearing
        // empties all of them: the active one answers with its statistics, the others are cleared quietly.
        val active = telegramClient.liveSlotIds()
        val thumbDirs = setOf("thumbnails", "profile_photos", "stickers", "secret_thumbnails")
        val dirsToClear = when {
            isMediaAndFiles -> CacheFiles.TDLIB_CACHE_DIRS.filter { it !in thumbDirs }
            fileType is TdApi.FileTypeThumbnail -> thumbDirs.toList()
            fileType == null || fileType is TdApi.FileTypeNone -> CacheFiles.TDLIB_CACHE_DIRS
            else -> emptyList()
        }
        CacheFiles.tdlibDirs(context).forEach { (slot, dir) ->
            if (slot !in active) {
                dirsToClear.forEach { sub -> runCatching { java.io.File(dir, sub).listFiles()?.forEach { it.deleteRecursively() } } }
            }
        }
        val current = telegramClient.activeSlotId.value
        active.filter { it != current }.forEach { slot ->
            telegramClient.sendToSlot(slot, TdApi.OptimizeStorage(0, 0, 0, 0, fileTypes, null, null, false, 0)) { }
        }

        telegramClient.send(TdApi.OptimizeStorage(
            0, 0, 0, 0, fileTypes, null, null, true, 0
        )) { result ->
            if (result is TdApi.StorageStatistics) {
                ioScope.launch { onResult(mapStatistics(result)) }
            } else {
                getStorageStatistics(onResult)
            }
        }
    }

    companion object {
        const val KEY_CACHE_SIZE_LIMIT = "cache_size_limit"
        const val OFFLINE_DIR = "offline_files"
        const val KEY_THUMBNAIL_AUTO_DOWNLOAD = "thumbnail_auto_download"
        const val KEY_BACKUP_WIFI_ONLY = "backup_wifi_only"
        const val KEY_AUTO_BACKUP = "auto_backup_enabled"

        // Default: 500 MB (decimal, so the list reads 500 MB / 1 GB / 2 GB ...)
        const val DEFAULT_CACHE_SIZE = 500_000_000L

        val CACHE_SIZE_OPTIONS = listOf(
            500_000_000L,    // 500 MB
            1_000_000_000L,  // 1 GB
            2_000_000_000L,  // 2 GB
            5_000_000_000L,  // 5 GB
            10_000_000_000L, // 10 GB
            0L               // No limit
        )

        /** A limit saved by an older version (e.g. 536.9 MB) moves to the closest new option; 0 stays "no limit". */
        fun snapToOption(saved: Long): Long {
            if (saved <= 0L) return 0L
            return CACHE_SIZE_OPTIONS.filter { it > 0L }.minByOrNull { kotlin.math.abs(it - saved) } ?: DEFAULT_CACHE_SIZE
        }
    }
}
