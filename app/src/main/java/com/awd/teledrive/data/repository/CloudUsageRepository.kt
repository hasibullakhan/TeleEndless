package com.awd.teledrive.data.repository

import android.content.Context
import com.awd.teledrive.core.CrashLog
import com.awd.teledrive.data.local.DriveDao
import com.awd.teledrive.di.AccountDatabaseManager
import com.awd.teledrive.vault.VaultLocalStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** How much of the Telegram cloud the open account uses, per part of the app. */
data class CloudUsage(
    val driveBytes: Long = 0L,
    val driveCount: Int = 0,
    val galleryBytes: Long = 0L,
    val galleryCount: Int = 0,
    val vaultBytes: Long = 0L,
    val vaultCount: Int = 0,
    val binBytes: Long = 0L,
    val binCount: Int = 0
) {
    /** Total cloud usage across Drive, Gallery backup, Vault, and Drive Trash. */
    val totalBytes: Long get() = driveBytes + galleryBytes + vaultBytes + binBytes
    val totalCount: Int get() = driveCount + galleryCount + vaultCount + binCount
}

/**
 * Snapshot exposed to Cloud Storage Analysis, Home drawer, Settings, and Profile.
 * [isLoaded] is true as soon as either a per-slot persisted snapshot or a live calculation is
 * available, so screens never falsely flash `0 B / 0 items` while SQLite is warming up.
 */
data class CloudUsageState(
    val slot: String = "default",
    val usage: CloudUsage = CloudUsage(),
    val driveTypeStats: List<DriveDao.FileTypeStat> = emptyList(),
    val isLoaded: Boolean = false
)

/**
 * Cloud usage of the whole account: Drive files, Gallery backups (trash already included),
 * Vault files (trash already included), and Drive Trash (included in totalBytes/totalCount).
 *
 * Keeps a hot singleton [state] seeded synchronously from the active slot's persisted snapshot on
 * disk ([CloudUsageCacheStore]) and updated live whenever Drive, Gallery, Vault, or Trash changes.
 */
@Singleton
class CloudUsageRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val driveRepository: DriveRepository,
    private val accountDatabaseManager: AccountDatabaseManager,
    private val vaultStore: VaultLocalStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheStore = CloudUsageCacheStore(File(context.noBackupFilesDir, "cloud_usage_cache"))

    private val _state: MutableStateFlow<CloudUsageState> = MutableStateFlow(loadInitialStateForCurrentSlot())
    val state: StateFlow<CloudUsageState> = _state.asStateFlow()

    val usage: Flow<CloudUsage> = state.map { it.usage }.distinctUntilChanged()

    private fun cleanSlot(raw: String): String = raw.ifBlank { "default" }

    private fun loadInitialStateForCurrentSlot(): CloudUsageState {
        val slot = cleanSlot(accountDatabaseManager.activeSlotId.value)
        val cached = cacheStore.load(slot)
        return if (cached != null) {
            CloudUsageState(
                slot = slot,
                usage = cached.toCloudUsage(),
                driveTypeStats = cached.toFileTypeStats(),
                isLoaded = true
            )
        } else {
            CloudUsageState(slot = slot, isLoaded = false)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun liveStateForSlot(slot: String): Flow<CloudUsageState> {
        val galleryDao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
        val gallery = combine(galleryDao.cloudBytesFlow(), galleryDao.cloudItemCountFlow()) { bytes, count ->
            bytes to count
        }
        val vault = vaultStore.usageVersion.map { vaultStore.usage(slot) }

        return combine(
            driveRepository.getCloudFileTypeStats(),
            gallery,
            vault,
            driveRepository.getDriveBinStats()
        ) { driveStats, g, v, bin ->
            val liveUsage = CloudUsage(
                driveBytes = driveStats.sumOf { it.totalSize },
                driveCount = driveStats.sumOf { it.count },
                galleryBytes = g.first,
                galleryCount = g.second,
                vaultBytes = v.first,
                vaultCount = v.second,
                binBytes = bin.totalSize,
                binCount = bin.count
            )
            CloudUsageState(
                slot = slot,
                usage = liveUsage,
                driveTypeStats = driveStats,
                isLoaded = true
            )
        }
            .distinctUntilChanged()
            .retryWhen { error, attempt ->
                if (error !is Exception || error is CancellationException) return@retryWhen false
                CrashLog.record("cloud_usage_repo failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
                if (attempt >= VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
                delay(VerificationPolicy.flowRetryBackoffMs(attempt))
                true
            }
            .flowOn(Dispatchers.IO)
    }

    init {
        @OptIn(ExperimentalCoroutinesApi::class)
        scope.launch {
            accountDatabaseManager.activeSlotId
                .map(::cleanSlot)
                .distinctUntilChanged()
                .flatMapLatest { slot ->
                    if (_state.value.slot != slot) {
                        val cached = cacheStore.load(slot)
                        _state.value = if (cached != null) {
                            CloudUsageState(
                                slot = slot,
                                usage = cached.toCloudUsage(),
                                driveTypeStats = cached.toFileTypeStats(),
                                isLoaded = true
                            )
                        } else {
                            CloudUsageState(slot = slot, isLoaded = false)
                        }
                    }
                    liveStateForSlot(slot)
                }
                .collect { fresh ->
                    _state.value = fresh
                    cacheStore.save(
                        fresh.slot,
                        CloudUsageCacheSnapshot.fromLive(fresh.usage, fresh.driveTypeStats)
                    )
                }
        }
    }

    fun clearCacheForSlot(slot: String) {
        val clean = cleanSlot(slot)
        cacheStore.deleteForSlot(clean)
        if (_state.value.slot == clean) {
            _state.value = CloudUsageState(slot = clean, isLoaded = false)
        }
    }
}
