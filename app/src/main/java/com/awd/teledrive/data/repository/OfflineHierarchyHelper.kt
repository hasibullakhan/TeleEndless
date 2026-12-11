package com.awd.teledrive.data.repository

import com.awd.teledrive.data.local.DriveItemEntity
import com.awd.teledrive.domain.model.DriveItem

/**
 * Pure hierarchical logic for Offline Mode:
 * - Recursively collects all subfolders and files under a Virtual or Channel folder when toggling offline.
 * - Filters Offline Mode root vs. nested folder views so offline folders stay organized as a real tree
 *   while standalone offline files remain directly accessible at the Offline root.
 * - Computes offline-only item counts and logical sizes for folders shown inside Offline Mode.
 * - Resolves back-navigation targets inside Offline Mode so users never get kicked out to My Drive.
 */
object OfflineHierarchyHelper {

    data class FolderSubtree(
        val folders: List<DriveItemEntity>,
        val files: List<DriveItemEntity>
    )

    data class OfflineBackTarget(
        val folderId: Long?,
        val virtualFolderId: String,
        val folderName: String?
    )

    /**
     * Collects [targetFolder] together with every nested descendant folder and every non-trashed
     * logical file (`partIndex == 0`) inside its subtree (for both Virtual Folders and Channel Folders).
     */
    fun collectSubtree(
        targetFolder: DriveItem.Folder,
        allActiveFolders: List<DriveItemEntity>,
        allActiveFiles: List<DriveItemEntity>
    ): FolderSubtree {
        val virtualChildrenByParent = HashMap<String, MutableList<DriveItemEntity>>()
        val virtualFoldersById = HashMap<String, DriveItemEntity>()
        val physicalFoldersById = HashMap<Long, DriveItemEntity>()

        for (folder in allActiveFolders) {
            if (!folder.isFolder || folder.isTrashed || folder.isSecure) continue
            if (folder.isVirtual) {
                val vid = folder.virtualId ?: continue
                virtualFoldersById[vid] = folder
                val parentKey = folder.virtualParentId?.takeIf { it.isNotBlank() } ?: "0"
                virtualChildrenByParent.getOrPut(parentKey) { mutableListOf() }.add(folder)
            } else {
                physicalFoldersById[folder.id] = folder
            }
        }

        val collectedFolders = LinkedHashMap<String, DriveItemEntity>()
        val collectedVirtualIds = HashSet<String>()
        val queue = ArrayDeque<String>()

        if (targetFolder.isVirtual && !targetFolder.virtualId.isNullOrBlank()) {
            val rootVid = targetFolder.virtualId
            virtualFoldersById[rootVid]?.let { collectedFolders["vf_$rootVid"] = it }
            if (collectedVirtualIds.add(rootVid)) {
                queue.add(rootVid)
            }
        } else if (!targetFolder.isVirtual) {
            val chatId = targetFolder.telegramChatId
            physicalFoldersById[chatId]?.let { collectedFolders["ch_$chatId"] = it }
            val chatKey = chatId.toString()
            // Direct virtual children anchored by virtualParentId == chatId.toString()
            virtualChildrenByParent[chatKey]?.forEach { vf ->
                val vid = vf.virtualId ?: return@forEach
                collectedFolders["vf_$vid"] = vf
                if (collectedVirtualIds.add(vid)) queue.add(vid)
            }
            // Also catch any virtual folder belonging to this channel whose parentId is "0"
            for (folder in allActiveFolders) {
                if (folder.isFolder && folder.isVirtual && !folder.isTrashed && !folder.isSecure &&
                    folder.parentChatId == chatId &&
                    (folder.virtualParentId.isNullOrBlank() || folder.virtualParentId == "0")
                ) {
                    val vid = folder.virtualId ?: continue
                    collectedFolders["vf_$vid"] = folder
                    if (collectedVirtualIds.add(vid)) queue.add(vid)
                }
            }
        }

        var guard = 0
        while (queue.isNotEmpty() && guard < 1000) {
            val currentVid = queue.removeFirst()
            virtualChildrenByParent[currentVid]?.forEach { child ->
                val childVid = child.virtualId ?: return@forEach
                collectedFolders["vf_$childVid"] = child
                if (collectedVirtualIds.add(childVid)) {
                    queue.add(childVid)
                }
            }
            guard++
        }

        val targetChatId = if (!targetFolder.isVirtual) targetFolder.telegramChatId else null
        val collectedFiles = allActiveFiles.filter { file ->
            if (file.isFolder || file.isTrashed || file.partIndex != 0) return@filter false
            val vfParent = file.virtualParentId?.takeIf { it.isNotBlank() } ?: "0"
            if (vfParent != "0" && vfParent in collectedVirtualIds) return@filter true
            if (targetChatId != null && file.parentChatId == targetChatId) return@filter true
            false
        }.distinctBy { "${it.parentChatId}_${it.id}" }

        return FolderSubtree(
            folders = collectedFolders.values.toList(),
            files = collectedFiles
        )
    }

    /**
     * Returns the folders and files to display at the requested position inside Offline Mode.
     * - When [searchQuery] is non-blank: returns all matching offline folders and offline files.
     * - At Offline root (`currentFolderId == null && currentVirtualFolderId == "0"`):
     *   - Offline folders whose parent folder is NOT itself marked offline.
     *   - Standalone offline files that are NOT inside any offline-marked folder.
     * - Inside an offline Virtual Folder (`currentVirtualFolderId != "0"`):
     *   - Direct child offline virtual folders and direct child offline files.
     * - Inside an offline Channel Folder (`currentFolderId != null && currentVirtualFolderId == "0"`):
     *   - Direct child offline virtual folders and direct child offline files at the channel's root.
     */
    fun visibleOfflineEntities(
        allActiveFolders: List<DriveItemEntity>,
        validOfflineFiles: List<DriveItemEntity>,
        currentFolderId: Long?,
        currentVirtualFolderId: String,
        savedMessagesChatId: Long,
        searchQuery: String
    ): Pair<List<DriveItemEntity>, List<DriveItemEntity>> {
        val nonSecureFolders = allActiveFolders.filter { it.isFolder && !it.isTrashed && !it.isSecure }
        val offlineFolders = nonSecureFolders.filter { it.isOffline }
        val virtualFoldersById = HashMap<String, DriveItemEntity>(nonSecureFolders.size)
        val offlineVirtualIds = HashSet<String>()
        val offlinePhysicalIds = HashSet<Long>()

        for (folder in nonSecureFolders) {
            if (folder.isVirtual && !folder.virtualId.isNullOrBlank()) {
                virtualFoldersById[folder.virtualId] = folder
                if (folder.isOffline) offlineVirtualIds.add(folder.virtualId)
            } else if (!folder.isVirtual && folder.isOffline) {
                offlinePhysicalIds.add(folder.id)
            }
        }

        fun hasOfflineAncestor(startVirtualParentId: String?, parentChatId: Long): Boolean {
            var cursor = startVirtualParentId?.takeIf { it.isNotBlank() } ?: "0"
            val visited = HashSet<String>()
            var depth = 0
            while (cursor != "0" && depth < 250 && visited.add(cursor)) {
                if (cursor in offlineVirtualIds) return true
                val asChatId = cursor.toLongOrNull()
                if (asChatId != null && asChatId != 0L && asChatId != savedMessagesChatId) {
                    if (asChatId in offlinePhysicalIds) return true
                    return false
                }
                val parentFolder = virtualFoldersById[cursor] ?: break
                cursor = parentFolder.virtualParentId?.takeIf { it.isNotBlank() } ?: "0"
                if (cursor == "0" && parentFolder.parentChatId != 0L && parentFolder.parentChatId != savedMessagesChatId) {
                    if (parentFolder.parentChatId in offlinePhysicalIds) return true
                }
                depth++
            }
            return parentChatId != 0L && parentChatId != savedMessagesChatId && parentChatId in offlinePhysicalIds
        }

        val query = searchQuery.trim()
        if (query.isNotEmpty()) {
            val matchedFolders = offlineFolders.filter { it.name.contains(query, ignoreCase = true) }
            val matchedFiles = validOfflineFiles.filter { it.name.contains(query, ignoreCase = true) }
            return matchedFolders to matchedFiles
        }

        val normalizedVf = currentVirtualFolderId.ifBlank { "0" }

        // Case 1: Inside a virtual folder
        if (normalizedVf != "0") {
            val childFolders = offlineFolders.filter { folder ->
                folder.isVirtual && folder.virtualParentId == normalizedVf
            }
            val childFiles = validOfflineFiles.filter { file ->
                (file.virtualParentId ?: "0") == normalizedVf
            }
            return childFolders to childFiles
        }

        // Case 2: Inside a physical channel folder
        if (currentFolderId != null && currentFolderId != 0L && currentFolderId != savedMessagesChatId) {
            val chatKey = currentFolderId.toString()
            val childFolders = offlineFolders.filter { folder ->
                folder.isVirtual && (
                    folder.virtualParentId == chatKey ||
                        (folder.parentChatId == currentFolderId &&
                            (folder.virtualParentId.isNullOrBlank() || folder.virtualParentId == "0"))
                    )
            }
            val childFiles = validOfflineFiles.filter { file ->
                file.parentChatId == currentFolderId &&
                    (file.virtualParentId.isNullOrBlank() || file.virtualParentId == "0")
            }
            return childFolders to childFiles
        }

        // Case 3: Offline root — show top-level offline folders + standalone offline files
        val rootFolders = offlineFolders.filter { folder ->
            if (!folder.isVirtual) {
                true
            } else {
                !hasOfflineAncestor(folder.virtualParentId, folder.parentChatId)
            }
        }
        val standaloneFiles = validOfflineFiles.filter { file ->
            !hasOfflineAncestor(file.virtualParentId, file.parentChatId)
        }
        return rootFolders to standaloneFiles
    }

    /**
     * Resolves where Back should navigate while inside Offline Mode:
     * - Returns an [OfflineBackTarget] to stay inside Offline Mode (parent offline folder, or Offline root).
     * - Returns `null` when already at Offline root (caller should return to Home).
     */
    fun resolveOfflineBackTarget(
        currentFolderId: Long?,
        currentVirtualFolderId: String,
        allFolders: List<DriveItem.Folder>
    ): OfflineBackTarget? {
        val normalizedVf = currentVirtualFolderId.ifBlank { "0" }
        if (normalizedVf == "0" && currentFolderId == null) {
            return null
        }

        val offlineVirtualById = allFolders
            .filter { it.isVirtual && it.isOffline && !it.virtualId.isNullOrBlank() }
            .associateBy { it.virtualId!! }
        val allVirtualById = allFolders
            .filter { it.isVirtual && !it.virtualId.isNullOrBlank() }
            .associateBy { it.virtualId!! }
        val offlinePhysicalById = allFolders
            .filter { !it.isVirtual && it.isOffline }
            .associateBy { it.telegramChatId }

        if (normalizedVf != "0") {
            val currentVf = allVirtualById[normalizedVf]
            val parentRaw = currentVf?.virtualParentId?.takeIf { it.isNotBlank() } ?: "0"
            if (parentRaw != "0") {
                val parentVf = offlineVirtualById[parentRaw]
                if (parentVf != null) {
                    val keepChatId = currentFolderId?.takeIf { it in offlinePhysicalById }
                    return OfflineBackTarget(keepChatId, parentRaw, parentVf.name)
                }
                val parentChatId = parentRaw.toLongOrNull()
                if (parentChatId != null && parentChatId in offlinePhysicalById) {
                    val ch = offlinePhysicalById[parentChatId]!!
                    return OfflineBackTarget(ch.telegramChatId, "0", ch.name)
                }
            }
            if (currentFolderId != null && currentFolderId in offlinePhysicalById) {
                val ch = offlinePhysicalById[currentFolderId]!!
                return OfflineBackTarget(ch.telegramChatId, "0", ch.name)
            }
            return OfflineBackTarget(null, "0", null)
        }

        // Currently inside an offline physical channel folder -> step back to Offline root
        return OfflineBackTarget(null, "0", null)
    }

    /**
     * Builds the Offline Mode breadcrumb trail containing only offline-marked ancestor folders
     * leading up to the currently viewed offline folder.
     */
    fun buildOfflineBreadcrumbs(
        currentFolderId: Long?,
        currentVirtualFolderId: String,
        allFolders: List<DriveItem.Folder>
    ): List<DriveItem.Folder> {
        val trail = mutableListOf<DriveItem.Folder>()
        val offlinePhysicalById = allFolders
            .filter { !it.isVirtual && it.isOffline }
            .associateBy { it.telegramChatId }
        val offlineVirtualById = allFolders
            .filter { it.isVirtual && it.isOffline && !it.virtualId.isNullOrBlank() }
            .associateBy { it.virtualId!! }
        val allVirtualById = allFolders
            .filter { it.isVirtual && !it.virtualId.isNullOrBlank() }
            .associateBy { it.virtualId!! }

        if (currentFolderId != null) {
            offlinePhysicalById[currentFolderId]?.let { trail.add(it) }
        }
        val normalizedVf = currentVirtualFolderId.ifBlank { "0" }
        if (normalizedVf != "0") {
            val vfChain = mutableListOf<DriveItem.Folder>()
            var cursor: String? = normalizedVf
            val visited = HashSet<String>()
            var depth = 0
            while (cursor != null && cursor != "0" && depth < 250 && visited.add(cursor)) {
                val folder = offlineVirtualById[cursor] ?: if (cursor == normalizedVf) allVirtualById[cursor] else null
                if (folder != null) {
                    vfChain.add(0, folder)
                    val parent = folder.virtualParentId?.takeIf { it.isNotBlank() } ?: "0"
                    val parentAsChat = parent.toLongOrNull()
                    if (parentAsChat != null && parentAsChat in offlinePhysicalById && trail.none { !it.isVirtual && it.telegramChatId == parentAsChat }) {
                        trail.add(0, offlinePhysicalById[parentAsChat]!!)
                        break
                    }
                    cursor = if (parent in offlineVirtualById) parent else null
                } else {
                    break
                }
                depth++
            }
            trail.addAll(vfChain)
        }
        return trail
    }
}
