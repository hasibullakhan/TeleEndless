package com.awd.teledrive.data.repository

import android.content.Context
import android.util.Log
import com.awd.teledrive.core.utils.CachePlan
import com.awd.teledrive.data.remote.TelegramClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.drinkless.tdlib.TdApi
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the cache inside the chosen size limit by itself, like a security-camera recorder:
 * when the limit is reached the oldest cached files are deleted and the newest stay. No popup.
 *
 * One limit for everything that is cache: all signed-in accounts' Telegram caches plus the app's
 * previews. Offline files and copies of uploads in progress never count and are never touched.
 *
 * Runs when the app starts, when Telegram is ready, when the limit changes and every few minutes
 * while the app is open (thumbnails and opened files add up while browsing).
 */
@Singleton
class CacheJanitor @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val telegramClient: TelegramClient,
    private val settingsRepository: SettingsRepository,
    private val transferRepository: dagger.Lazy<TransferRepository>
) {
    data class Usage(
        val limitBytes: Long = 0L,
        val countedBytes: Long = 0L,
        val thumbnailBytes: Long = 0L,
        val mediaBytes: Long = 0L,
        val tempBytes: Long = 0L,
        val offlineBytes: Long = 0L,
        val systemBytes: Long = 0L,
        val totalBytes: Long = 0L
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val processStartMs = System.currentTimeMillis()
    @Volatile private var started = false
    @Volatile private var appInForeground = true

    private val _usage = MutableStateFlow(Usage())
    val usage = _usage.asStateFlow()

    fun setAppInForeground(inForeground: Boolean) {
        appInForeground = inForeground
    }

    private fun hasActiveTransfers(): Boolean {
        return runCatching {
            transferRepository.get().transfers.value.values.any {
                it.status != "COMPLETED" && it.status != "FAILED" && it.status != "CANCELLED"
            }
        }.getOrDefault(false)
    }

    fun start() {
        if (started) return
        started = true
        scope.launch {
            // Copies left by uploads of an earlier run (the app was closed meanwhile).
            CacheFiles.sweepLeftoverTemps(context, processStartMs)
            enforceNow()
        }
        scope.launch { settingsRepository.cacheLimitEvent.collect { enforceNow() } }
        scope.launch {
            while (true) {
                val periodMs = if (appInForeground || hasActiveTransfers()) ACTIVE_PERIOD_MS else IDLE_PERIOD_MS
                delay(periodMs)
                enforceNow()
            }
        }
    }

    /** Asks for a run soon (after downloads, a changed limit ...). */
    fun requestRun() {
        scope.launch { enforceNow() }
    }

    suspend fun enforceNow() {
        if (!mutex.tryLock()) return
        try {
            enforce()
        } catch (e: Exception) {
            Log.w(TAG, "Cache trim failed: ${e.message}")
        } finally {
            mutex.unlock()
        }
    }

    private fun enforce() {
        val limit = settingsRepository.cacheSizeLimit.value
        val entries = CacheFiles.trimmableEntries(context)
        val fixed = CacheFiles.fixedCacheBytes(context)
        val live = telegramClient.liveSlotIds()
        val removedPaths = HashSet<String>()

        if (limit > 0L) {
            val budget = (limit - fixed).coerceAtLeast(0L)
            val protectAfter = System.currentTimeMillis() - PROTECT_NEW_MS
            val plan = CachePlan.plan(entries, budget, protectAfter)
            if (plan.remove.isNotEmpty()) {
                plan.remove.groupBy { it.owner }.forEach { (owner, files) ->
                    if (owner != "app" && owner in live) {
                        // A running Telegram client deletes its own files (it skips files in use, e.g. a
                        // video playing now) and forgets them properly. Big cached files and previews are
                        // trimmed separately, so previews are only touched when they alone are too much.
                        val ownerKept = entries.filter { it.owner == owner } - files.toSet()
                        val bulkGoes = files.any { !it.preview }
                        val previewsGo = files.any { it.preview }
                        if (bulkGoes) {
                            telegramClient.sendToSlot(owner, TdApi.OptimizeStorage(
                                ownerKept.filter { !it.preview }.sumOf { it.size }, NO_AGE_LIMIT_SECONDS, Int.MAX_VALUE,
                                PROTECT_NEW_SECONDS, bulkTypes(), null, null, false, 0
                            )) { }
                        }
                        if (previewsGo) {
                            telegramClient.sendToSlot(owner, TdApi.OptimizeStorage(
                                ownerKept.filter { it.preview }.sumOf { it.size }, NO_AGE_LIMIT_SECONDS, Int.MAX_VALUE,
                                PROTECT_NEW_SECONDS, previewTypes(), null, null, false, 0
                            )) { }
                        }
                        files.forEach { removedPaths.add(it.path) }
                    } else {
                        // App previews, and accounts whose Telegram client is not running: delete directly.
                        // Telegram notices missing files and downloads them again when needed.
                        files.forEach { entry ->
                            if (runCatching { File(entry.path).delete() }.getOrDefault(false)) {
                                removedPaths.add(entry.path)
                            }
                        }
                    }
                }
                Log.i(TAG, "Over the limit: ${plan.remove.size} old files (${plan.remove.sumOf { it.size } / 1024} KB) removed")
            }
            // Telegram's own size check in between our runs: a little above what this account may keep,
            // so it never runs before us and never picks previews on its own.
            live.forEach { slot ->
                val keep = ((plan.keptBytesByOwner[slot] ?: 0L) + TDLIB_SLACK_BYTES).coerceAtLeast(MIN_TDLIB_BYTES)
                telegramClient.sendToSlot(slot, TdApi.SetOption("storage_max_files_size", TdApi.OptionValueInteger(keep)))
                telegramClient.sendToSlot(slot, TdApi.SetOption("storage_max_time_from_last_access", TdApi.OptionValueInteger(NO_AGE_LIMIT_SECONDS.toLong())))
            }
        } else {
            live.forEach { slot ->
                telegramClient.sendToSlot(slot, TdApi.SetOption("storage_max_files_size", TdApi.OptionValueInteger(0)))
                telegramClient.sendToSlot(slot, TdApi.SetOption("storage_max_time_from_last_access", TdApi.OptionValueInteger(NO_AGE_LIMIT_SECONDS.toLong())))
            }
        }

        // Reuse the first walk instead of performing a second full filesystem traversal.
        var thumbs = 0L
        var media = 0L
        entries.forEach { e ->
            if (e.path !in removedPaths) {
                if (e.preview) thumbs += e.size else media += e.size
            }
        }
        val counted = thumbs + media + fixed
        val prev = _usage.value
        _usage.value = prev.copy(
            limitBytes = limit,
            countedBytes = counted,
            thumbnailBytes = thumbs + fixed,
            mediaBytes = media,
            totalBytes = maxOf(counted + prev.tempBytes + prev.offlineBytes + prev.systemBytes, counted)
        )
    }

    /** Recomputes what the Storage Details screen shows. */
    fun refreshUsage(): Usage {
        val entries = CacheFiles.trimmableEntries(context)
        var thumbs = 0L
        var media = 0L
        entries.forEach { e -> if (e.preview) thumbs += e.size else media += e.size }
        val fixed = CacheFiles.fixedCacheBytes(context)
        val temp = CacheFiles.tempBytes(context)
        val offline = CacheFiles.offlineBytes(context)
        val total = CacheFiles.sizeOf(context.filesDir) + CacheFiles.sizeOf(context.cacheDir) +
            (context.externalCacheDir?.let { CacheFiles.sizeOf(it) } ?: 0L)
        val counted = thumbs + media + fixed
        val usage = Usage(
            limitBytes = settingsRepository.cacheSizeLimit.value,
            countedBytes = counted,
            thumbnailBytes = thumbs + fixed,
            mediaBytes = media,
            tempBytes = temp,
            offlineBytes = offline,
            systemBytes = (total - counted - temp - offline).coerceAtLeast(0L),
            totalBytes = total
        )
        _usage.value = usage
        return usage
    }

    companion object {
        private const val TAG = "CacheJanitor"
        private const val ACTIVE_PERIOD_MS = 3 * 60_000L
        private const val IDLE_PERIOD_MS = 15 * 60_000L
        /** Files written in the last minutes are kept (downloads and previews being made right now). */
        private const val PROTECT_NEW_SECONDS = 120
        private const val PROTECT_NEW_MS = PROTECT_NEW_SECONDS * 1000L
        private const val NO_AGE_LIMIT_SECONDS = 10 * 365 * 24 * 60 * 60
        private const val MIN_TDLIB_BYTES = 20L * 1024 * 1024
        private const val TDLIB_SLACK_BYTES = 64L * 1024 * 1024

        private fun previewTypes(): Array<TdApi.FileType> = arrayOf(
            TdApi.FileTypeThumbnail(), TdApi.FileTypeProfilePhoto(), TdApi.FileTypeSticker(), TdApi.FileTypeSecretThumbnail()
        )

        private fun bulkTypes(): Array<TdApi.FileType> = arrayOf(
            TdApi.FileTypePhoto(), TdApi.FileTypeVideo(), TdApi.FileTypeDocument(), TdApi.FileTypeAudio(),
            TdApi.FileTypeVoiceNote(), TdApi.FileTypeAnimation(), TdApi.FileTypeVideoNote(), TdApi.FileTypeWallpaper(),
            TdApi.FileTypeSecret(), TdApi.FileTypeNone()
        )
    }
}
