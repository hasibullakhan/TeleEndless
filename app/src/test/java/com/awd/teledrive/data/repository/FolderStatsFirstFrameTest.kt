package com.awd.teledrive.data.repository

import com.awd.teledrive.data.local.DriveDao
import com.awd.teledrive.data.local.DriveItemEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Cold-start first-frame folder count/size tests for TeleEndless 3.18.0 Fix 1:
 * - Warm disk cache returns exact recursive nested virtual & channel stats on Frame 1 (0ms).
 * - Brand-new install / empty disk cache computes real SQL stats inline before Frame 1 (zero 0/0 flash).
 * - Multi-account slot isolation prevents cross-account leakage and logout deletes only that slot.
 * - Corrupt cache files gracefully fall back to inline SQL compute.
 */
class FolderStatsFirstFrameTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun virtualFolder(
        id: Long,
        vid: String,
        parentVid: String = "0",
        name: String = vid,
        chatId: Long = 100L
    ) = DriveItemEntity(
        id = id,
        parentChatId = chatId,
        name = name,
        size = 0L,
        mimeType = "inode/directory",
        telegramFileId = 0,
        isFolder = true,
        isVirtual = true,
        virtualId = vid,
        virtualParentId = parentVid
    )

    private fun channelFolder(
        chatId: Long,
        name: String = "Channel_$chatId"
    ) = DriveItemEntity(
        id = chatId,
        parentChatId = 100L,
        name = name,
        size = 0L,
        mimeType = "inode/directory",
        telegramFileId = 0,
        isFolder = true,
        isVirtual = false,
        virtualId = null,
        virtualParentId = "0"
    )

    private fun buildNestedSampleIndex(): Pair<List<DriveItemEntity>, AggregateFolderStatsIndex> {
        val rootVf = virtualFolder(1L, "vf_root", "0", "Chanel To Save")
        val childVf = virtualFolder(2L, "vf_child", "vf_root", "Sub A")
        val grandChildVf = virtualFolder(3L, "vf_grand", "vf_child", "Sub B")
        val emptyVf = virtualFolder(4L, "vf_empty", "0", "Upload check")
        val channelA = channelFolder(-1001L, "Channel..!")
        val channelB = channelFolder(-1002L, "Channel Folder check")
        val allFolders = listOf(rootVf, childVf, grandChildVf, emptyVf, channelA, channelB)

        val nonSplitAggs = listOf(
            // Direct files in vf_root: 1000 files, 1_000_000_000 bytes
            DriveDao.FolderFileAggregateRow(100L, "vf_root", 1000, 1_000_000_000L),
            // Nested child vf_child: 600 files, 500_000_000 bytes
            DriveDao.FolderFileAggregateRow(100L, "vf_child", 600, 500_000_000L),
            // Nested grandchild vf_grand: 354 files, 199_000_000 bytes
            DriveDao.FolderFileAggregateRow(100L, "vf_grand", 354, 199_000_000L),
            // Channel A: 672 files, 950_900_000 bytes
            DriveDao.FolderFileAggregateRow(-1001L, "0", 672, 950_900_000L),
            // Channel B: 752 files, 785_100_000 bytes
            DriveDao.FolderFileAggregateRow(-1002L, "0", 752, 785_100_000L)
        )
        // Plus 1 multi-part split file (2 parts) inside vf_grand so total in vf_root == 1955 files
        val splitRows = listOf(
            DriveDao.SplitPartStatRow(9001L, 100L, "vf_grand", "grp_big", 0, 2, 1_800_000_000L, false, "video/mp4", ".mp4"),
            DriveDao.SplitPartStatRow(9002L, 100L, "vf_grand", "grp_big", 1, 2, 1_400_000_000L, false, "video/mp4", ".mp4")
        )
        val splits = AggregateFolderStatsIndex.buildSplitIndexFromRows(splitRows)
        val index = AggregateFolderStatsIndex(
            nonSplitAggs = nonSplitAggs,
            splitRows = splitRows,
            allFolders = allFolders,
            manifestVirtualFolderParents = mapOf(
                "vf_root" to "0",
                "vf_child" to "vf_root",
                "vf_grand" to "vf_child",
                "vf_empty" to "0"
            ),
            splits = splits,
            splitSizeResolver = { chatId, gid, totalParts, headSize ->
                splits.info(chatId, gid, totalParts, headSize, null, null).size
            }
        )
        return allFolders to index
    }

    @Test
    fun warmColdStart_returnsExactNestedAndChannelStatsOnFrame1WithoutInlineSql() = runBlocking {
        val dir = tempFolder.newFolder("stats_cache_warm")
        val store = FolderStatsCacheStore(dir)
        val (allFolders, liveIndex) = buildNestedSampleIndex()

        // Previous app session persisted pre-aggregated recursive stats
        val snapshot = FolderStatsCacheStore.buildSnapshotFromIndex(allFolders, liveIndex, nowMs = 123456L)
        store.save("slot_main", snapshot)

        // Simulate cold restart: new store instance, liveIndex == null
        val coldStore = FolderStatsCacheStore(dir)
        val loadedCache = coldStore.load("slot_main")
        assertNotNull("Persisted cache must load cleanly on cold start", loadedCache)

        var inlineSqlCalled = false
        val resolved = FolderStatsFirstFrameResolver.resolve(
            activeSlot = "slot_main",
            liveSlot = null,
            liveIndex = null,
            cachedLookup = loadedCache,
            visibleFolders = allFolders,
            computeInlineLive = {
                inlineSqlCalled = true
                liveIndex
            }
        )

        assertFalse("Warm cold start must NOT block on inline SQL before Frame 1", inlineSqlCalled)
        assertNotNull(resolved)
        // Root virtual folder includes direct + child + grandchild + 1 split file (3.2 GB)
        assertEquals(1955 to 4_899_000_000L, resolved!!.getVirtualStats("vf_root"))
        assertEquals(955 to 3_899_000_000L, resolved.getVirtualStats("vf_child"))
        assertEquals(355 to 3_399_000_000L, resolved.getVirtualStats("vf_grand"))
        assertEquals(0 to 0L, resolved.getVirtualStats("vf_empty"))
        assertEquals(672 to 950_900_000L, resolved.getPhysicalStats(-1001L))
        assertEquals(752 to 785_100_000L, resolved.getPhysicalStats(-1002L))
    }

    @Test
    fun freshInstallColdStart_computesInlineSqlBeforeFirstRenderSoZeroFlashNeverOccurs() = runBlocking {
        val dir = tempFolder.newFolder("stats_cache_fresh")
        val store = FolderStatsCacheStore(dir)
        val (allFolders, liveIndex) = buildNestedSampleIndex()

        // No disk cache exists yet (brand-new install)
        assertNull(store.load("slot_new"))

        var inlineSqlCalls = 0
        val resolved = FolderStatsFirstFrameResolver.resolve(
            activeSlot = "slot_new",
            liveSlot = null,
            liveIndex = null,
            cachedLookup = null,
            visibleFolders = allFolders,
            computeInlineLive = {
                inlineSqlCalls++
                liveIndex
            }
        )

        assertEquals("Fresh install with visible folders must compute real SQL stats before Frame 1", 1, inlineSqlCalls)
        assertNotNull(resolved)
        assertEquals(1955 to 4_899_000_000L, resolved!!.getVirtualStats("vf_root"))
        assertEquals(672 to 950_900_000L, resolved.getPhysicalStats(-1001L))
        assertEquals(0 to 0L, resolved.getVirtualStats("vf_empty"))
    }

    @Test
    fun accountSlotIsolation_neverLeaksOtherSlotStatsAndLogoutDeletesOnlyOwnSlot() = runBlocking {
        val dir = tempFolder.newFolder("stats_cache_slots")
        val store = FolderStatsCacheStore(dir)
        val (allFolders, slotAIndex) = buildNestedSampleIndex()

        // Slot A has 1955 files; Slot B has 5 files
        store.save("slot_a", FolderStatsCacheStore.buildSnapshotFromIndex(allFolders, slotAIndex))
        val slotBSnap = FolderStatsSnapshot(
            updatedAtMs = 999L,
            virtualStats = mapOf("vf_root" to FolderStatEntry(5, 50_000L)),
            physicalStats = mapOf(-1001L to FolderStatEntry(2, 20_000L))
        )
        store.save("slot_b", slotBSnap)

        // Switching to slot_b while slot_a's liveIndex is still in replay must reject slot_a
        var inlineCalled = false
        val resolvedForB = FolderStatsFirstFrameResolver.resolve(
            activeSlot = "slot_b",
            liveSlot = "slot_a",
            liveIndex = slotAIndex,
            cachedLookup = store.load("slot_b"),
            visibleFolders = allFolders,
            computeInlineLive = {
                inlineCalled = true
                null
            }
        )

        assertFalse(inlineCalled)
        assertNotNull(resolvedForB)
        assertEquals(5 to 50_000L, resolvedForB!!.getVirtualStats("vf_root"))
        assertEquals(2 to 20_000L, resolvedForB.getPhysicalStats(-1001L))

        // Logging out slot_a deletes slot_a's cache while preserving slot_b
        store.deleteForSlot("slot_a")
        assertNull(store.load("slot_a"))
        assertNotNull(store.load("slot_b"))
    }

    @Test
    fun corruptCacheFile_fallsBackCleanlyToInlineSqlWithoutCrashing() = runBlocking {
        val dir = tempFolder.newFolder("stats_cache_corrupt")
        File(dir, "slot_corrupt.json").writeText("{not valid json!!!")
        val store = FolderStatsCacheStore(dir)

        val loaded = store.load("slot_corrupt")
        assertNull("Corrupt cache must return null cleanly", loaded)

        val (allFolders, liveIndex) = buildNestedSampleIndex()
        val resolved = FolderStatsFirstFrameResolver.resolve(
            activeSlot = "slot_corrupt",
            liveSlot = null,
            liveIndex = null,
            cachedLookup = loaded,
            visibleFolders = allFolders,
            computeInlineLive = { liveIndex }
        )
        assertEquals(1955 to 4_899_000_000L, resolved!!.getVirtualStats("vf_root"))
    }

    @Test
    fun fileOnlyView_skipsInlineSqlWhenNoFoldersVisible() = runBlocking {
        var inlineCalled = false
        val resolved = FolderStatsFirstFrameResolver.resolve(
            activeSlot = "slot_main",
            liveSlot = null,
            liveIndex = null,
            cachedLookup = null,
            visibleFolders = emptyList(),
            computeInlineLive = {
                inlineCalled = true
                null
            }
        )
        assertFalse("Pure file-only views must not trigger inline folder SQL", inlineCalled)
        assertNull(resolved)
    }
}
