package com.awd.teledrive.data.repository

import com.awd.teledrive.data.local.DriveItemEntity
import com.awd.teledrive.domain.model.DriveItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfflineHierarchyHelperTest {

    private val savedChatId = 100L

    private fun virtualFolderEntity(
        id: Long,
        vid: String,
        name: String,
        parentVid: String = "0",
        parentChatId: Long = savedChatId,
        isOffline: Boolean = false,
        isTrashed: Boolean = false,
        isSecure: Boolean = false
    ) = DriveItemEntity(
        id = id,
        name = name,
        size = 0L,
        mimeType = "inode/directory",
        telegramFileId = 0,
        parentChatId = parentChatId,
        isFolder = true,
        isVirtual = true,
        virtualId = vid,
        virtualParentId = parentVid,
        isOffline = isOffline,
        isTrashed = isTrashed,
        isSecure = isSecure
    )

    private fun channelFolderEntity(
        chatId: Long,
        name: String,
        isOffline: Boolean = false,
        isTrashed: Boolean = false,
        isSecure: Boolean = false
    ) = DriveItemEntity(
        id = chatId,
        name = name,
        size = 0L,
        mimeType = "inode/directory",
        telegramFileId = 0,
        parentChatId = 0L,
        isFolder = true,
        isVirtual = false,
        virtualId = null,
        virtualParentId = "0",
        isOffline = isOffline,
        isTrashed = isTrashed,
        isSecure = isSecure
    )

    private fun fileEntity(
        id: Long,
        name: String,
        parentChatId: Long = savedChatId,
        virtualParentId: String = "0",
        size: Long = 1024L,
        isOffline: Boolean = false,
        isTrashed: Boolean = false,
        partIndex: Int = 0
    ) = DriveItemEntity(
        id = id,
        name = name,
        size = size,
        mimeType = "application/pdf",
        telegramFileId = id.toInt(),
        parentChatId = parentChatId,
        isFolder = false,
        virtualParentId = virtualParentId,
        isOffline = isOffline,
        offlinePath = if (isOffline) "/offline/$name" else null,
        isTrashed = isTrashed,
        partIndex = partIndex
    )

    private fun toDomainFolder(e: DriveItemEntity): DriveItem.Folder = DriveItem.Folder(
        id = e.id,
        parentChatId = e.parentChatId,
        name = e.name,
        telegramChatId = if (e.isVirtual) 0L else e.id,
        isVirtual = e.isVirtual,
        virtualId = e.virtualId,
        virtualParentId = e.virtualParentId,
        isSecure = e.isSecure,
        isTrashed = e.isTrashed,
        isOffline = e.isOffline
    )

    @Test
    fun collectSubtree_virtualFolderCollectsNestedSubfoldersAndLogicalFilesOnly() {
        val rootVf = virtualFolderEntity(1, "vf_root", "Projects")
        val childVf = virtualFolderEntity(2, "vf_child", "2026", parentVid = "vf_root")
        val grandChildVf = virtualFolderEntity(3, "vf_grand", "Receipts", parentVid = "vf_child")
        val trashedVf = virtualFolderEntity(4, "vf_trashed", "Old", parentVid = "vf_root", isTrashed = true)
        val unrelatedVf = virtualFolderEntity(5, "vf_other", "Other")

        val f1 = fileEntity(10, "a.pdf", virtualParentId = "vf_root")
        val f2 = fileEntity(11, "b.pdf", virtualParentId = "vf_child")
        val f3 = fileEntity(12, "empty.pdf", virtualParentId = "vf_grand", size = 0L)
        val f3Part2 = fileEntity(13, "part2.bin", virtualParentId = "vf_grand", partIndex = 1)
        val fTrashed = fileEntity(14, "deleted.pdf", virtualParentId = "vf_root", isTrashed = true)
        val fOther = fileEntity(15, "other.pdf", virtualParentId = "vf_other")

        val subtree = OfflineHierarchyHelper.collectSubtree(
            targetFolder = toDomainFolder(rootVf),
            allActiveFolders = listOf(rootVf, childVf, grandChildVf, trashedVf, unrelatedVf),
            allActiveFiles = listOf(f1, f2, f3, f3Part2, fTrashed, fOther)
        )

        assertEquals(setOf("vf_root", "vf_child", "vf_grand"), subtree.folders.mapNotNull { it.virtualId }.toSet())
        assertEquals(setOf(10L, 11L, 12L), subtree.files.map { it.id }.toSet())
    }

    @Test
    fun collectSubtree_channelFolderCollectsDirectFilesAndNestedVirtualFolders() {
        val channelId = -100123456L
        val ch = channelFolderEntity(channelId, "Work Channel")
        val vfInCh = virtualFolderEntity(20, "vf_ch_sub", "Invoices", parentVid = channelId.toString(), parentChatId = channelId)
        val vfDeep = virtualFolderEntity(21, "vf_ch_deep", "Q4", parentVid = "vf_ch_sub", parentChatId = channelId)
        val otherCh = channelFolderEntity(-100999L, "Other")

        val chRootFile = fileEntity(30, "readme.txt", parentChatId = channelId, virtualParentId = "0")
        val subFile = fileEntity(31, "inv.pdf", parentChatId = channelId, virtualParentId = "vf_ch_sub")
        val deepFile = fileEntity(32, "q4.pdf", parentChatId = channelId, virtualParentId = "vf_ch_deep")
        val otherFile = fileEntity(33, "outside.pdf", parentChatId = -100999L, virtualParentId = "0")

        val subtree = OfflineHierarchyHelper.collectSubtree(
            targetFolder = toDomainFolder(ch),
            allActiveFolders = listOf(ch, vfInCh, vfDeep, otherCh),
            allActiveFiles = listOf(chRootFile, subFile, deepFile, otherFile)
        )

        assertEquals(setOf(channelId, 20L, 21L), subtree.folders.map { it.id }.toSet())
        assertEquals(setOf(30L, 31L, 32L), subtree.files.map { it.id }.toSet())
    }

    @Test
    fun visibleOfflineEntities_showsFoldersAtRootAndHidesNestedFilesUntilOpened() {
        val parentVf = virtualFolderEntity(1, "vf_parent", "Trips", isOffline = true)
        val childVf = virtualFolderEntity(2, "vf_child", "CoxsBazar", parentVid = "vf_parent", isOffline = true)
        val nonOfflineParent = virtualFolderEntity(3, "vf_online_parent", "OnlineParent", isOffline = false)
        val promotedChild = virtualFolderEntity(4, "vf_promoted", "OfflineSubOnly", parentVid = "vf_online_parent", isOffline = true)

        val nestedFile = fileEntity(10, "beach.jpg", virtualParentId = "vf_parent", isOffline = true)
        val deepFile = fileEntity(11, "sunset.jpg", virtualParentId = "vf_child", isOffline = true)
        val promotedFile = fileEntity(12, "note.txt", virtualParentId = "vf_promoted", isOffline = true)
        val standaloneRootFile = fileEntity(13, "ticket.pdf", virtualParentId = "0", isOffline = true)
        val standaloneInOnlineFolder = fileEntity(14, "id.pdf", virtualParentId = "vf_online_parent", isOffline = true)

        val folders = listOf(parentVf, childVf, nonOfflineParent, promotedChild)
        val files = listOf(nestedFile, deepFile, promotedFile, standaloneRootFile, standaloneInOnlineFolder)

        // Offline root: top-level offline folders (Trips + promoted OfflineSubOnly) + standalone files (ticket.pdf, id.pdf)
        val (rootFolders, rootFiles) = OfflineHierarchyHelper.visibleOfflineEntities(
            allActiveFolders = folders,
            validOfflineFiles = files,
            currentFolderId = null,
            currentVirtualFolderId = "0",
            savedMessagesChatId = savedChatId,
            searchQuery = ""
        )
        assertEquals(setOf("vf_parent", "vf_promoted"), rootFolders.mapNotNull { it.virtualId }.toSet())
        assertEquals(setOf(13L, 14L), rootFiles.map { it.id }.toSet())

        // Inside Trips (vf_parent): shows CoxsBazar subfolder + beach.jpg
        val (tripsFolders, tripsFiles) = OfflineHierarchyHelper.visibleOfflineEntities(
            allActiveFolders = folders,
            validOfflineFiles = files,
            currentFolderId = null,
            currentVirtualFolderId = "vf_parent",
            savedMessagesChatId = savedChatId,
            searchQuery = ""
        )
        assertEquals(listOf("vf_child"), tripsFolders.mapNotNull { it.virtualId })
        assertEquals(listOf(10L), tripsFiles.map { it.id })

        // Inside CoxsBazar (vf_child): shows sunset.jpg
        val (childFolders, childFiles) = OfflineHierarchyHelper.visibleOfflineEntities(
            allActiveFolders = folders,
            validOfflineFiles = files,
            currentFolderId = null,
            currentVirtualFolderId = "vf_child",
            savedMessagesChatId = savedChatId,
            searchQuery = ""
        )
        assertEquals(emptyList<DriveItemEntity>(), childFolders)
        assertEquals(listOf(11L), childFiles.map { it.id })

        // Search finds deeply nested offline items regardless of current folder
        val (searchFolders, searchFiles) = OfflineHierarchyHelper.visibleOfflineEntities(
            allActiveFolders = folders,
            validOfflineFiles = files,
            currentFolderId = null,
            currentVirtualFolderId = "0",
            savedMessagesChatId = savedChatId,
            searchQuery = "sun"
        )
        assertEquals(emptyList<DriveItemEntity>(), searchFolders)
        assertEquals(listOf(11L), searchFiles.map { it.id })
    }

    @Test
    fun offlineBackAndBreadcrumbs_stayInsideOfflineTreeAndStopAtOfflineAncestors() {
        val chId = -100555L
        val ch = toDomainFolder(channelFolderEntity(chId, "DocsChannel", isOffline = true))
        val vf1 = toDomainFolder(virtualFolderEntity(1, "vf_1", "2026", parentVid = chId.toString(), parentChatId = chId, isOffline = true))
        val vf2 = toDomainFolder(virtualFolderEntity(2, "vf_2", "Dec", parentVid = "vf_1", parentChatId = chId, isOffline = true))
        val onlineParent = toDomainFolder(virtualFolderEntity(3, "vf_online", "OnlineRoot", isOffline = false))
        val promoted = toDomainFolder(virtualFolderEntity(4, "vf_sub", "OnlyOffline", parentVid = "vf_online", isOffline = true))
        val all = listOf(ch, vf1, vf2, onlineParent, promoted)

        // Breadcrumbs for deep channel -> virtual -> virtual
        val trail = OfflineHierarchyHelper.buildOfflineBreadcrumbs(chId, "vf_2", all)
        assertEquals(listOf("DocsChannel", "2026", "Dec"), trail.map { it.name })

        // Back from vf_2 -> vf_1 -> DocsChannel -> Offline root -> null (leave Offline)
        val back1 = OfflineHierarchyHelper.resolveOfflineBackTarget(chId, "vf_2", all)
        assertEquals(OfflineHierarchyHelper.OfflineBackTarget(chId, "vf_1", "2026"), back1)

        val back2 = OfflineHierarchyHelper.resolveOfflineBackTarget(chId, "vf_1", all)
        assertEquals(OfflineHierarchyHelper.OfflineBackTarget(chId, "0", "DocsChannel"), back2)

        val back3 = OfflineHierarchyHelper.resolveOfflineBackTarget(chId, "0", all)
        assertEquals(OfflineHierarchyHelper.OfflineBackTarget(null, "0", null), back3)

        assertNull(OfflineHierarchyHelper.resolveOfflineBackTarget(null, "0", all))

        // Promoted offline subfolder whose parent is NOT offline: breadcrumbs omit online parent, back goes to Offline root
        val promotedTrail = OfflineHierarchyHelper.buildOfflineBreadcrumbs(null, "vf_sub", all)
        assertEquals(listOf("OnlyOffline"), promotedTrail.map { it.name })
        assertEquals(
            OfflineHierarchyHelper.OfflineBackTarget(null, "0", null),
            OfflineHierarchyHelper.resolveOfflineBackTarget(null, "vf_sub", all)
        )
    }
}
