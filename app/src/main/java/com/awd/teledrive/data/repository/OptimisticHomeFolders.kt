package com.awd.teledrive.data.repository

import com.awd.teledrive.domain.model.DriveItem

/**
 * In-memory optimistic folder shown on Home the instant the user taps Create,
 * before Room / driveIndexFlow / Telegram finish persisting it.
 */
data class OptimisticHomeFolder(
    val tempKey: String,
    val slot: String,
    val targetChatId: Long,
    val targetVirtualParentId: String,
    val folder: DriveItem.Folder,
    val confirmedChatId: Long? = null
)

/**
 * Pure matching & deduplication logic for merging [OptimisticHomeFolder] rows into a Home folder
 * list without duplicates or flicker.
 */
object OptimisticHomeFolderMerger {

    /** Returns true when [opt] belongs in the currently open Home folder and isn't in [realItems] yet. */
    fun shouldShow(
        opt: OptimisticHomeFolder,
        activeSlot: String,
        currentFolderId: Long?,
        currentVirtualFolderId: String,
        savedMessagesChatId: Long,
        searchQuery: String,
        realItems: List<DriveItem>
    ): Boolean {
        if (opt.slot != activeSlot) return false
        if (opt.folder.isSecure) return false

        val realFolders = realItems.filterIsInstance<DriveItem.Folder>()
        if (opt.folder.isVirtual) {
            val vid = opt.folder.virtualId
            if (!vid.isNullOrBlank() && realFolders.any { it.isVirtual && it.virtualId == vid }) {
                return false
            }
        } else {
            val confirmedId = opt.confirmedChatId
            if (confirmedId != null && realFolders.any { !it.isVirtual && (it.id == confirmedId || it.telegramChatId == confirmedId) }) {
                return false
            }
        }

        if (searchQuery.isNotBlank()) {
            return opt.folder.name.contains(searchQuery, ignoreCase = true)
        }

        val openChatId = currentFolderId ?: savedMessagesChatId
        val openVirtualId = IncomingUploadMatcher.normalizeVirtualFolder(currentVirtualFolderId)
        val targetVirtualId = IncomingUploadMatcher.normalizeVirtualFolder(opt.targetVirtualParentId)
        if (targetVirtualId != openVirtualId) return false
        if (openVirtualId != "0") {
            return true
        }
        val optChat = if (opt.targetChatId == 0L) savedMessagesChatId else opt.targetChatId
        return optChat == openChatId || opt.targetChatId == 0L
    }

    /** Merges visible optimistic folders into [realItems], preserving uniqueness. */
    fun merge(
        realItems: List<DriveItem>,
        optimistic: List<OptimisticHomeFolder>,
        activeSlot: String,
        currentFolderId: Long?,
        currentVirtualFolderId: String,
        savedMessagesChatId: Long,
        searchQuery: String
    ): List<DriveItem> {
        if (optimistic.isEmpty()) return realItems
        val extras = optimistic.mapNotNull { opt ->
            if (!shouldShow(opt, activeSlot, currentFolderId, currentVirtualFolderId, savedMessagesChatId, searchQuery, realItems)) {
                null
            } else if (!opt.folder.isVirtual && opt.confirmedChatId != null) {
                opt.folder.copy(id = opt.confirmedChatId, telegramChatId = opt.confirmedChatId, isCreating = false)
            } else {
                opt.folder
            }
        }
        if (extras.isEmpty()) return realItems
        return extras + realItems
    }

    /** Returns the remaining optimistic entries that are NOT yet confirmed in [realFolders]. */
    fun pruneConfirmed(
        optimistic: List<OptimisticHomeFolder>,
        activeSlot: String,
        realFolders: List<DriveItem.Folder>
    ): List<OptimisticHomeFolder> {
        if (optimistic.isEmpty() || realFolders.isEmpty()) return optimistic
        val realVirtualIds = realFolders.mapNotNullTo(HashSet()) { it.virtualId?.takeIf { v -> it.isVirtual && v.isNotBlank() } }
        val realChannelIds = realFolders.filter { !it.isVirtual }.flatMapTo(HashSet()) { listOf(it.id, it.telegramChatId) }
        return optimistic.filterNot { opt ->
            if (opt.slot != activeSlot) false
            else if (opt.folder.isVirtual) {
                val vid = opt.folder.virtualId
                !vid.isNullOrBlank() && vid in realVirtualIds
            } else {
                val cid = opt.confirmedChatId
                cid != null && cid in realChannelIds
            }
        }
    }
}
