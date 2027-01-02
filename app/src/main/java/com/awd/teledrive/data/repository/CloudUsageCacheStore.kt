package com.awd.teledrive.data.repository

import com.awd.teledrive.data.local.DriveDao
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class CachedCloudFileTypeStat(
    val category: String,
    val totalSize: Long = 0L,
    val count: Int = 0
)

@Serializable
data class CloudUsageCacheSnapshot(
    val version: Int = CURRENT_VERSION,
    val updatedAtMs: Long = 0L,
    val driveBytes: Long = 0L,
    val driveCount: Int = 0,
    val galleryBytes: Long = 0L,
    val galleryCount: Int = 0,
    val vaultBytes: Long = 0L,
    val vaultCount: Int = 0,
    val binBytes: Long = 0L,
    val binCount: Int = 0,
    val driveTypeStats: List<CachedCloudFileTypeStat> = emptyList()
) {
    fun toCloudUsage(): CloudUsage = CloudUsage(
        driveBytes = driveBytes.coerceAtLeast(0L),
        driveCount = driveCount.coerceAtLeast(0),
        galleryBytes = galleryBytes.coerceAtLeast(0L),
        galleryCount = galleryCount.coerceAtLeast(0),
        vaultBytes = vaultBytes.coerceAtLeast(0L),
        vaultCount = vaultCount.coerceAtLeast(0),
        binBytes = binBytes.coerceAtLeast(0L),
        binCount = binCount.coerceAtLeast(0)
    )

    fun toFileTypeStats(): List<DriveDao.FileTypeStat> = driveTypeStats.map {
        DriveDao.FileTypeStat(
            category = it.category,
            totalSize = it.totalSize.coerceAtLeast(0L),
            count = it.count.coerceAtLeast(0)
        )
    }

    companion object {
        /** v2 (3.18.4-beta.3): invalidates beta.2 v1 caches so post-upgrade total includes Drive Trash live. */
        const val CURRENT_VERSION: Int = 2

        fun fromLive(
            usage: CloudUsage,
            driveTypeStats: List<DriveDao.FileTypeStat>,
            nowMs: Long = System.currentTimeMillis()
        ): CloudUsageCacheSnapshot = CloudUsageCacheSnapshot(
            version = CURRENT_VERSION,
            updatedAtMs = nowMs,
            driveBytes = usage.driveBytes.coerceAtLeast(0L),
            driveCount = usage.driveCount.coerceAtLeast(0),
            galleryBytes = usage.galleryBytes.coerceAtLeast(0L),
            galleryCount = usage.galleryCount.coerceAtLeast(0),
            vaultBytes = usage.vaultBytes.coerceAtLeast(0L),
            vaultCount = usage.vaultCount.coerceAtLeast(0),
            binBytes = usage.binBytes.coerceAtLeast(0L),
            binCount = usage.binCount.coerceAtLeast(0),
            driveTypeStats = driveTypeStats.map {
                CachedCloudFileTypeStat(
                    category = it.category,
                    totalSize = it.totalSize.coerceAtLeast(0L),
                    count = it.count.coerceAtLeast(0)
                )
            }
        )
    }
}

/**
 * Atomic per-slot disk cache for Cloud Usage & Drive file-type statistics.
 * Stored under `context.noBackupFilesDir/cloud_usage_cache/` so Room schema stays untouched,
 * accounts stay strictly isolated, and Cloud Storage Analysis renders real totals on Frame 1
 * while live SQL/Gallery/Vault reconciliation refreshes in the background.
 */
class CloudUsageCacheStore(
    private val dir: File,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }
) {
    private fun slotFile(slot: String): File {
        val clean = slot.ifBlank { "default" }.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(dir, "$clean.json")
    }

    @Synchronized
    fun load(slot: String): CloudUsageCacheSnapshot? {
        val cleanSlot = slot.ifBlank { "default" }
        val file = slotFile(cleanSlot)
        if (!file.isFile) return null
        return try {
            val raw = file.readText()
            if (raw.isBlank()) return null
            val snap = json.decodeFromString<CloudUsageCacheSnapshot>(raw)
            if (snap.version != CloudUsageCacheSnapshot.CURRENT_VERSION) {
                runCatching { file.delete() }
                return null
            }
            snap
        } catch (_: Exception) {
            runCatching { file.delete() }
            null
        }
    }

    @Synchronized
    fun save(slot: String, snapshot: CloudUsageCacheSnapshot) {
        val cleanSlot = slot.ifBlank { "default" }
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val target = slotFile(cleanSlot)
            val tmp = File(dir, "${target.name}.tmp")
            tmp.writeText(json.encodeToString(snapshot))
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    @Synchronized
    fun deleteForSlot(slot: String) {
        val cleanSlot = slot.ifBlank { "default" }
        runCatching {
            val target = slotFile(cleanSlot)
            if (target.exists()) target.delete()
            val tmp = File(dir, "${target.name}.tmp")
            if (tmp.exists()) tmp.delete()
        }
    }
}
