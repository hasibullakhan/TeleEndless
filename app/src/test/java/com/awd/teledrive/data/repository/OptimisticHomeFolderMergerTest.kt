package com.awd.teledrive.data.repository

import com.awd.teledrive.domain.model.DriveItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OptimisticHomeFolderMergerTest {

    private val savedChat = 100L

    @Test
    fun merge_showsNewVirtualFolderImmediatelyAndDeduplicatesOncePersisted() {
        val opt = OptimisticHomeFolder(
            tempKey = "vf_1",
            slot = "default",
            targetChatId = savedChat,
            targetVirtualParentId = "0",
            folder = DriveItem.Folder(
                id = 1L,
                parentChatId = savedChat,
                name = "Photos 2026",
                isVirtual = true,
                virtualId = "vf_1",
                virtualParentId = "0",
                createdAt = 1000L
            )
        )

        val beforeDb = OptimisticHomeFolderMerger.merge(
            realItems = emptyList(),
            optimistic = listOf(opt),
            activeSlot = "default",
            currentFolderId = null,
            currentVirtualFolderId = "0",
            savedMessagesChatId = savedChat,
            searchQuery = ""
        )
        assertEquals(1, beforeDb.size)
        assertEquals("Photos 2026", beforeDb[0].name)

        // Once Room emits the persisted virtual folder, merge must not duplicate it.
        val realFolder = opt.folder.copy(id = 999L)
        val afterDb = OptimisticHomeFolderMerger.merge(
            realItems = listOf(realFolder),
            optimistic = listOf(opt),
            activeSlot = "default",
            currentFolderId = null,
            currentVirtualFolderId = "0",
            savedMessagesChatId = savedChat,
            searchQuery = ""
        )
        assertEquals(1, afterDb.size)
        assertEquals(999L, afterDb[0].id)

        val remaining = OptimisticHomeFolderMerger.pruneConfirmed(listOf(opt), "default", listOf(realFolder))
        assertTrue(remaining.isEmpty())
    }

    @Test
    fun merge_showsPendingChannelFolderThenHandsOffCleanlyAfterConfirmation() {
        val pending = OptimisticHomeFolder(
            tempKey = "pending_ch_-5",
            slot = "default",
            targetChatId = savedChat,
            targetVirtualParentId = "0",
            folder = DriveItem.Folder(
                id = -5L,
                parentChatId = savedChat,
                name = "Work Channel",
                telegramChatId = -5L,
                isVirtual = false,
                virtualParentId = "0",
                createdAt = 2000L,
                isCreating = true
            )
        )

        val initial = OptimisticHomeFolderMerger.merge(
            realItems = emptyList(),
            optimistic = listOf(pending),
            activeSlot = "default",
            currentFolderId = null,
            currentVirtualFolderId = "0",
            savedMessagesChatId = savedChat,
            searchQuery = ""
        )
        assertEquals(1, initial.size)
        assertTrue((initial[0] as DriveItem.Folder).isCreating)

        // Telegram responds with real supergroup chat ID -100999888
        val confirmed = pending.copy(confirmedChatId = -100999888L)
        val readyBeforeDb = OptimisticHomeFolderMerger.merge(
            realItems = emptyList(),
            optimistic = listOf(confirmed),
            activeSlot = "default",
            currentFolderId = null,
            currentVirtualFolderId = "0",
            savedMessagesChatId = savedChat,
            searchQuery = ""
        )
        val readyFolder = readyBeforeDb[0] as DriveItem.Folder
        assertEquals(-100999888L, readyFolder.telegramChatId)
        assertFalse(readyFolder.isCreating)

        // Room emits the persisted channel folder -> no duplicate and pruneConfirmed removes it
        val persisted = DriveItem.Folder(
            id = -100999888L,
            parentChatId = savedChat,
            name = "Work Channel",
            telegramChatId = -100999888L,
            isVirtual = false,
            virtualParentId = "0",
            createdAt = 2000L
        )
        val afterDb = OptimisticHomeFolderMerger.merge(
            realItems = listOf(persisted),
            optimistic = listOf(confirmed),
            activeSlot = "default",
            currentFolderId = null,
            currentVirtualFolderId = "0",
            savedMessagesChatId = savedChat,
            searchQuery = ""
        )
        assertEquals(1, afterDb.size)
        assertTrue(OptimisticHomeFolderMerger.pruneConfirmed(listOf(confirmed), "default", listOf(persisted)).isEmpty())
    }

    @Test
    fun merge_isolatesOtherFoldersAndOtherAccountSlots() {
        val nested = OptimisticHomeFolder(
            tempKey = "vf_child",
            slot = "slot_2",
            targetChatId = savedChat,
            targetVirtualParentId = "vf_parent",
            folder = DriveItem.Folder(
                id = 2L,
                parentChatId = savedChat,
                name = "Child",
                isVirtual = true,
                virtualId = "vf_child",
                virtualParentId = "vf_parent",
                createdAt = 3000L
            )
        )

        // Wrong slot
        assertTrue(
            OptimisticHomeFolderMerger.merge(
                realItems = emptyList(),
                optimistic = listOf(nested),
                activeSlot = "default",
                currentFolderId = null,
                currentVirtualFolderId = "vf_parent",
                savedMessagesChatId = savedChat,
                searchQuery = ""
            ).isEmpty()
        )

        // Wrong parent folder
        assertTrue(
            OptimisticHomeFolderMerger.merge(
                realItems = emptyList(),
                optimistic = listOf(nested),
                activeSlot = "slot_2",
                currentFolderId = null,
                currentVirtualFolderId = "0",
                savedMessagesChatId = savedChat,
                searchQuery = ""
            ).isEmpty()
        )

        // Matching slot and parent folder
        val visible = OptimisticHomeFolderMerger.merge(
            realItems = emptyList(),
            optimistic = listOf(nested),
            activeSlot = "slot_2",
            currentFolderId = null,
            currentVirtualFolderId = "vf_parent",
            savedMessagesChatId = savedChat,
            searchQuery = ""
        )
        assertEquals(1, visible.size)
        assertEquals("Child", visible[0].name)
    }
}
