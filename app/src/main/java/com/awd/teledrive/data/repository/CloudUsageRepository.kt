package com.awd.teledrive.data.repository

import com.awd.teledrive.di.AccountDatabaseManager
import com.awd.teledrive.vault.VaultLocalStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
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
    val totalBytes: Long get() = driveBytes + galleryBytes + vaultBytes + binBytes
    val totalCount: Int get() = driveCount + galleryCount + vaultCount + binCount
}

/**
 * Cloud usage of the whole account: Drive files, Gallery backups (every place they are kept),
 * Vault files, and Drive Trash (Bin). Gallery and Vault have their own storage, so they are added
 * here, not in Drive.
 */
@Singleton
class CloudUsageRepository @Inject constructor(
    private val driveRepository: DriveRepository,
    private val accountDatabaseManager: AccountDatabaseManager,
    private val vaultStore: VaultLocalStore
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val gallery: Flow<Pair<Long, Int>> = accountDatabaseManager.activeSlotId
        .map { it.ifBlank { "default" } }
        .distinctUntilChanged()
        .flatMapLatest { slot ->
            val dao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
            combine(dao.cloudBytesFlow(), dao.cloudItemCountFlow()) { bytes, count -> bytes to count }
        }

    private val vault: Flow<Pair<Long, Int>> = combine(accountDatabaseManager.activeSlotId, vaultStore.usageVersion) { slot, _ ->
        vaultStore.usage(slot)
    }

    val usage: Flow<CloudUsage> = combine(
        driveRepository.getCloudFileTypeStats(),
        gallery,
        vault,
        driveRepository.getDriveBinStats()
    ) { drive, g, v, bin ->
        CloudUsage(
            driveBytes = drive.sumOf { it.totalSize },
            driveCount = drive.sumOf { it.count },
            galleryBytes = g.first,
            galleryCount = g.second,
            vaultBytes = v.first,
            vaultCount = v.second,
            binBytes = bin.totalSize,
            binCount = bin.count
        )
    }.distinctUntilChanged().flowOn(Dispatchers.IO)
}
