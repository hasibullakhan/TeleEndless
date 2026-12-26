package com.awd.teledrive.data.repository

import com.awd.teledrive.data.local.DriveItemEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class FolderStatEntry(
    val itemCount: Int = 0,
    val totalSize: Long = 0L
)

@Serializable
data class FolderStatsSnapshot(
    val version: Int = CURRENT_VERSION,
    val updatedAtMs: Long = 0L,
    val virtualStats: Map<String, FolderStatEntry> = emptyMap(),
    val physicalStats: Map<Long, FolderStatEntry> = emptyMap()
) {
    companion object {
        const val CURRENT_VERSION: Int = 1
    }
}

/**
 * Lightweight [FolderStatsLookup] backed by a persisted per-slot [FolderStatsSnapshot].
 * Delivers instant, zero-flash recursive folder counts & logical sizes on cold-start Frame 1
 * while live SQL `GROUP BY` reconciliation runs in parallel.
 */
class CachedFolderStatsLookup(
    val slot: String,
    val snapshot: FolderStatsSnapshot
) : FolderStatsLookup {
    override val splits: SplitGroupIndex = SplitGroupIndex.EMPTY

    override fun getVirtualStats(virtualId: String): Pair<Int, Long> {
        val entry = snapshot.virtualStats[virtualId] ?: return 0 to 0L
        return entry.itemCount.coerceAtLeast(0) to entry.totalSize.coerceAtLeast(0L)
    }

    override fun getPhysicalStats(chatId: Long): Pair<Int, Long> {
        val entry = snapshot.physicalStats[chatId] ?: return 0 to 0L
        return entry.itemCount.coerceAtLeast(0) to entry.totalSize.coerceAtLeast(0L)
    }

    fun hasEntryFor(entity: DriveItemEntity): Boolean {
        if (!entity.isFolder) return true
        return if (entity.isVirtual) {
            val vid = entity.virtualId
            !vid.isNullOrBlank() && snapshot.virtualStats.containsKey(vid)
        } else {
            snapshot.physicalStats.containsKey(entity.id)
        }
    }
}

/**
 * Atomic per-slot disk cache for pre-aggregated recursive folder counts & logical sizes.
 * Stored in `context.noBackupFilesDir/folder_stats_cache/` so Room schema stays untouched,
 * stats are excluded from Android Auto Backup, and accounts remain strictly isolated.
 */
class FolderStatsCacheStore(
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
    fun load(slot: String): CachedFolderStatsLookup? {
        val cleanSlot = slot.ifBlank { "default" }
        val file = slotFile(cleanSlot)
        if (!file.isFile) return null
        return try {
            val raw = file.readText()
            if (raw.isBlank()) return null
            val snap = json.decodeFromString<FolderStatsSnapshot>(raw)
            if (snap.version != FolderStatsSnapshot.CURRENT_VERSION) return null
            CachedFolderStatsLookup(cleanSlot, snap)
        } catch (_: Exception) {
            runCatching { file.delete() }
            null
        }
    }

    @Synchronized
    fun save(slot: String, snapshot: FolderStatsSnapshot) {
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

    companion object {
        /**
         * Materializes pre-aggregated recursive `(itemCount, totalSize)` for all active virtual
         * and physical channel folders from [index] so cold-start Frame 1 renders nested totals
         * immediately without traversing trees or querying SQL.
         */
        fun buildSnapshotFromIndex(
            allFolders: List<DriveItemEntity>,
            index: FolderStatsLookup,
            nowMs: Long = System.currentTimeMillis()
        ): FolderStatsSnapshot {
            val virtualMap = LinkedHashMap<String, FolderStatEntry>()
            val physicalMap = LinkedHashMap<Long, FolderStatEntry>()
            for (folder in allFolders) {
                if (!folder.isFolder) continue
                if (folder.isVirtual) {
                    val vid = folder.virtualId?.takeIf { it.isNotBlank() } ?: continue
                    val (count, size) = index.getVirtualStats(vid)
                    virtualMap[vid] = FolderStatEntry(
                        itemCount = count.coerceAtLeast(0),
                        totalSize = size.coerceAtLeast(0L)
                    )
                } else {
                    val (count, size) = index.getPhysicalStats(folder.id)
                    physicalMap[folder.id] = FolderStatEntry(
                        itemCount = count.coerceAtLeast(0),
                        totalSize = size.coerceAtLeast(0L)
                    )
                }
            }
            return FolderStatsSnapshot(
                version = FolderStatsSnapshot.CURRENT_VERSION,
                updatedAtMs = nowMs,
                virtualStats = virtualMap,
                physicalStats = physicalMap
            )
        }
    }
}

/**
 * Pure first-frame resolution helper for folder statistics:
 * 1. Prefer live [AggregateFolderStatsIndex] for [activeSlot] when already computed.
 * 2. Else prefer persisted [CachedFolderStatsLookup] for [activeSlot] when present (instant Frame 1).
 * 3. Else, when [visibleFolders] is non-empty (fresh install / cleared cache), compute real SQL
 *    stats inline before emitting Frame 1 so populated folders never flash `0 files • 0 B`.
 */
object FolderStatsFirstFrameResolver {
    suspend fun resolve(
        activeSlot: String,
        liveSlot: String?,
        liveIndex: FolderStatsLookup?,
        cachedLookup: CachedFolderStatsLookup?,
        visibleFolders: List<DriveItemEntity>,
        computeInlineLive: suspend () -> FolderStatsLookup?
    ): FolderStatsLookup? {
        val cleanSlot = activeSlot.ifBlank { "default" }
        if (liveIndex != null && liveSlot == cleanSlot) {
            return liveIndex
        }
        if (visibleFolders.isEmpty()) {
            return cachedLookup?.takeIf { it.slot == cleanSlot }
        }
        if (cachedLookup != null && cachedLookup.slot == cleanSlot) {
            return cachedLookup
        }
        return computeInlineLive()
    }
}
