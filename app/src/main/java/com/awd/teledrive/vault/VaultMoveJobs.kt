package com.awd.teledrive.vault

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
enum class VaultMoveItemState {
    PENDING,
    DONE,
    SKIPPED
}

/**
 * Zero-knowledge Vault Move record.
 * Stores ONLY opaque ids and the already-encrypted `TNVF1:` / `TNVD1:` caption so background
 * caption syncing and post-kill resumption work safely even while the Vault is locked—with zero
 * plaintext filenames and zero Vault keys ever written to disk.
 */
@Serializable
data class VaultMoveJobItem(
    val entryId: String,
    val messageId: Long,
    val targetFolderId: String,
    val sealedCaption: String,
    val isFolder: Boolean,
    val state: VaultMoveItemState = VaultMoveItemState.PENDING,
    val attempts: Int = 0
)

@Serializable
data class VaultMoveJob(
    val jobId: String,
    val slot: String,
    val chatId: Long,
    val targetFolderId: String,
    val createdAt: Long,
    val items: List<VaultMoveJobItem>
) {
    val totalCount: Int get() = items.size
    val completedCount: Int get() = items.count { it.state == VaultMoveItemState.DONE || it.state == VaultMoveItemState.SKIPPED }
    val doneCount: Int get() = items.count { it.state == VaultMoveItemState.DONE }
    val isComplete: Boolean get() = items.all { it.state == VaultMoveItemState.DONE || it.state == VaultMoveItemState.SKIPPED }
}

/**
 * Atomic JSON journal store for Vault Move jobs inside the per-account Vault folder.
 */
class VaultMoveJobStore(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun jobDir(jobId: String): File = File(dir, jobId)

    @Synchronized
    fun save(job: VaultMoveJob) {
        val d = jobDir(job.jobId).apply { mkdirs() }
        val tmp = File(d, "job.json.tmp")
        tmp.writeText(json.encodeToString(job))
        val target = File(d, "job.json")
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    @Synchronized
    fun load(jobId: String): VaultMoveJob? {
        val file = File(jobDir(jobId), "job.json")
        if (!file.exists()) return null
        return runCatching { json.decodeFromString<VaultMoveJob>(file.readText()) }.getOrNull()
    }

    @Synchronized
    fun update(jobId: String, change: (VaultMoveJob) -> VaultMoveJob): VaultMoveJob? {
        val current = load(jobId) ?: return null
        val updated = change(current)
        save(updated)
        return updated
    }

    @Synchronized
    fun loadAll(): List<VaultMoveJob> {
        val folders = dir.listFiles { f -> f.isDirectory } ?: return emptyList()
        return folders.mapNotNull { f -> load(f.name) }.sortedBy { it.createdAt }
    }

    @Synchronized
    fun delete(jobId: String) {
        jobDir(jobId).deleteRecursively()
    }

    @Synchronized
    fun deleteAll() {
        dir.listFiles { f -> f.isDirectory }?.forEach { it.deleteRecursively() }
    }

    @Synchronized
    fun orphanDirs(): List<File> =
        dir.listFiles { f -> f.isDirectory && !File(f, "job.json").isFile }?.toList() ?: emptyList()
}

/**
 * Pure helper ensuring a concurrent Vault cloud scan never reverts items whose move captions
 * are still being synced in the background, and newer operations cleanly supersede pending moves.
 */
object VaultMoveOverlay {
    fun pendingTargetsByEntryId(jobs: List<VaultMoveJob>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (job in jobs.sortedBy { it.createdAt }) {
            for (item in job.items) {
                if (item.state == VaultMoveItemState.PENDING) {
                    result[item.entryId] = item.targetFolderId
                }
            }
        }
        return result
    }

    fun applyPendingMoves(
        entries: List<VaultEntry>,
        pendingTargets: Map<String, String>
    ): List<VaultEntry> {
        if (pendingTargets.isEmpty()) return entries
        return entries.map { entry ->
            val target = pendingTargets[entry.id] ?: return@map entry
            when (entry) {
                is VaultEntry.File -> if (entry.folder == target) entry else entry.copy(folder = target)
                is VaultEntry.Folder -> if (entry.parentId == target) entry else entry.copy(parentId = target)
            }
        }
    }

    /**
     * Marks any still-PENDING item in [job] whose entry id is in [entryIds] as SKIPPED so a newer
     * rename, move, trash, restore, or permanent delete cannot be overwritten by an older move job.
     * Returns the exact [job] instance unchanged when no item is affected.
     */
    fun supersedeEntries(job: VaultMoveJob, entryIds: Set<String>): VaultMoveJob {
        if (entryIds.isEmpty()) return job
        var changed = false
        val nextItems = job.items.map { item ->
            if (item.state == VaultMoveItemState.PENDING && item.entryId in entryIds) {
                changed = true
                item.copy(state = VaultMoveItemState.SKIPPED)
            } else {
                item
            }
        }
        return if (changed) job.copy(items = nextItems) else job
    }
}
