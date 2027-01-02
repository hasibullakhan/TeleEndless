package com.awd.teledrive.data.repository

import com.awd.teledrive.core.utils.ChannelLogoHelper
import com.awd.teledrive.data.local.DriveDao
import com.awd.teledrive.gallery.GalleryChannelLogoHelper
import kotlinx.coroutines.CancellationException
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
 * Unit tests for 3.18.4-beta.3:
 * - Feature 1: CloudUsage total = Drive + Gallery backup + Vault + Drive Trash, Drive Trash exact
 *   byte/item accounting (non-split, multi-part split logical sizes once, trashed folders,
 *   manifest-trashed containers), live upload/delete/restore/permanent-delete deltas, and exact
 *   6-category sum parity with the Drive row.
 * - Feature 2: Default TeleEndless logo for newly created Drive/Gallery channels (new-channel-only
 *   guard, existing-photo guard, bounded retry on transient failure, fail-safe swallowing, and
 *   CancellationException propagation).
 * - Feature 3: CloudUsageCacheStore atomic per-slot persistence (v2), beta.2 v1 cache invalidation
 *   + cleanup on upgrade, slot isolation, and corrupt-file recovery.
 */
class CloudUsageBinAndGalleryLogoTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // -------------------------------------------------------------------------
    // Feature 1: CloudUsage & DriveBinStatsComputer
    // -------------------------------------------------------------------------

    @Test
    fun cloudUsage_totalsIncludeDriveTrash_andMatchOwnerFiguresExact() {
        val emptyBin = CloudUsage(
            driveBytes = 27_500_000_000L,
            driveCount = 7_137,
            galleryBytes = 10_500_000_000L,
            galleryCount = 2_565,
            vaultBytes = 484_400_000L,
            vaultCount = 497
        )
        assertEquals(0L, emptyBin.binBytes)
        assertEquals(0, emptyBin.binCount)
        assertEquals(38_484_400_000L, emptyBin.totalBytes)
        assertEquals(10_199, emptyBin.totalCount)

        // Including Drive Trash: all 4 rows sum identically to top Cloud Usage total
        val withBin = emptyBin.copy(binBytes = 24_800_000_000L, binCount = 6_555)
        assertEquals(
            withBin.driveBytes + withBin.galleryBytes + withBin.vaultBytes + withBin.binBytes,
            withBin.totalBytes
        )
        assertEquals(
            withBin.driveCount + withBin.galleryCount + withBin.vaultCount + withBin.binCount,
            withBin.totalCount
        )
        assertEquals(63_284_400_000L, withBin.totalBytes) // 63.3 GB
        assertEquals(16_754, withBin.totalCount)
        assertEquals(24_800_000_000L, withBin.binBytes)
        assertEquals(6_555, withBin.binCount)
    }

    @Test
    fun driveBin_emptyTrash_returnsZeroCountAndZeroBytes() {
        val activeRow = DriveDao.FolderFileAggregateRow(
            parentChatId = 100L,
            virtualParentId = "0",
            fileCount = 15,
            totalSize = 50_000_000L
        )
        val stats = DriveBinStatsComputer.compute(
            allNonSplitAggs = listOf(activeRow),
            activeNonSplitAggs = listOf(activeRow),
            allSplitRows = emptyList(),
            savedMessagesChatId = 100L,
            containerClassifier = { _, _ -> DriveFileContainerState.ACTIVE },
            isSplitManifestTrashed = { false },
            splitSizeResolver = { it.size }
        )
        assertEquals(DriveBinStats(totalSize = 0L, count = 0), stats)
    }

    @Test
    fun driveBin_singleTrashedFiles_andTrashedFolderContents_countedExactlyOnce() {
        // Saved Messages root: 10 total, 7 active -> 3 individually trashed (30 MB)
        val rootAll = DriveDao.FolderFileAggregateRow(100L, "0", fileCount = 10, totalSize = 100_000_000L)
        val rootActive = DriveDao.FolderFileAggregateRow(100L, "0", fileCount = 7, totalSize = 70_000_000L)
        // Trashed virtual folder vf_old: 5 files all marked isTrashed = 1 in DB (50 MB)
        val vfTrashedAll = DriveDao.FolderFileAggregateRow(100L, "vf_old", fileCount = 5, totalSize = 50_000_000L)
        // Trashed channel folder chat 200: 4 files all marked isTrashed = 1 in DB (40 MB)
        val chTrashedAll = DriveDao.FolderFileAggregateRow(200L, "0", fileCount = 4, totalSize = 40_000_000L)

        val stats = DriveBinStatsComputer.compute(
            allNonSplitAggs = listOf(rootAll, vfTrashedAll, chTrashedAll),
            activeNonSplitAggs = listOf(rootActive),
            allSplitRows = emptyList(),
            savedMessagesChatId = 100L,
            containerClassifier = { chatId, vPid ->
                when {
                    chatId == 200L || vPid == "vf_old" -> DriveFileContainerState.TRASHED_CONTAINER
                    else -> DriveFileContainerState.ACTIVE
                }
            },
            isSplitManifestTrashed = { false },
            splitSizeResolver = { it.size }
        )

        assertEquals(12, stats.count)
        assertEquals(120_000_000L, stats.totalSize)
    }

    @Test
    fun driveBin_manifestTrashedContainer_withNonTrashedDbRows_includedWithoutLimbo() {
        // Folder vf_manifest_trashed is marked trashed in manifest while 3 child rows still have isTrashed = 0.
        val folderAll = DriveDao.FolderFileAggregateRow(100L, "vf_manifest_trashed", fileCount = 3, totalSize = 15_000_000L)
        val folderActiveDb = DriveDao.FolderFileAggregateRow(100L, "vf_manifest_trashed", fileCount = 3, totalSize = 15_000_000L)

        val stats = DriveBinStatsComputer.compute(
            allNonSplitAggs = listOf(folderAll),
            activeNonSplitAggs = listOf(folderActiveDb),
            allSplitRows = emptyList(),
            savedMessagesChatId = 100L,
            containerClassifier = { _, vPid ->
                if (vPid == "vf_manifest_trashed") DriveFileContainerState.TRASHED_CONTAINER
                else DriveFileContainerState.ACTIVE
            },
            isSplitManifestTrashed = { false },
            splitSizeResolver = { it.size }
        )

        assertEquals(3, stats.count)
        assertEquals(15_000_000L, stats.totalSize)
    }

    @Test
    fun driveBin_splitFileUsesFullLogicalSize_notHeadRowSize_andDeduplicatesHeads() {
        val part0Size = 1_900_000_000L
        val part1Size = 1_900_000_000L
        val part2Size = 500_000_000L
        val fullLogicalSize = part0Size + part1Size + part2Size // 4.3 GB

        val splitRows = listOf(
            splitRow(id = 10L, chatId = 100L, vPid = "0", groupId = "grp_movie", partIndex = 0, totalParts = 3, size = part0Size, isTrashed = true),
            splitRow(id = 11L, chatId = 100L, vPid = "0", groupId = "grp_movie", partIndex = 1, totalParts = 3, size = part1Size, isTrashed = true),
            splitRow(id = 12L, chatId = 100L, vPid = "0", groupId = "grp_movie", partIndex = 2, totalParts = 3, size = part2Size, isTrashed = true),
            // Duplicate head row in same group must never double-count
            splitRow(id = 10L, chatId = 100L, vPid = "0", groupId = "grp_movie", partIndex = 0, totalParts = 3, size = part0Size, isTrashed = true),
            // Active split file in Drive must NOT be counted in Bin
            splitRow(id = 20L, chatId = 100L, vPid = "0", groupId = "grp_active", partIndex = 0, totalParts = 2, size = 1_500_000_000L, isTrashed = false),
            splitRow(id = 21L, chatId = 100L, vPid = "0", groupId = "grp_active", partIndex = 1, totalParts = 2, size = 700_000_000L, isTrashed = false)
        )
        val index = AggregateFolderStatsIndex.buildSplitIndexFromRows(splitRows)

        val stats = DriveBinStatsComputer.compute(
            allNonSplitAggs = emptyList(),
            activeNonSplitAggs = emptyList(),
            allSplitRows = splitRows,
            savedMessagesChatId = 100L,
            containerClassifier = { _, _ -> DriveFileContainerState.ACTIVE },
            isSplitManifestTrashed = { false },
            splitSizeResolver = { head ->
                index.info(
                    chatId = head.parentChatId,
                    groupId = head.splitGroupId,
                    totalParts = head.totalParts,
                    fallbackSize = head.size,
                    masterSize = null,
                    uploadingSize = null
                ).size
            }
        )

        assertEquals(1, stats.count)
        assertEquals(fullLogicalSize, stats.totalSize)
        assertTrue(stats.totalSize > part0Size)
    }

    @Test
    fun driveBin_moveFromDriveToTrash_andRestoreBack_preservesExactTotal() {
        val chatId = 100L
        val regularSize = 25_000_000L // 25 MB (5 files * 5 MB)
        val folderFilesSize = 60_000_000L // 60 MB (6 files * 10 MB)
        val splitLogical = 4_300_000_000L // 4.3 GB (1 split file, 3 parts)
        val expectedTotalCount = 5 + 6 + 1
        val expectedTotalBytes = regularSize + folderFilesSize + splitLogical

        fun computePair(folderTrashed: Boolean, splitTrashed: Boolean): Pair<Pair<Int, Long>, DriveBinStats> {
            val allAggs = listOf(
                DriveDao.FolderFileAggregateRow(chatId, "0", 5, regularSize),
                DriveDao.FolderFileAggregateRow(chatId, "vf_docs", 6, folderFilesSize)
            )
            val activeAggs = if (folderTrashed) {
                listOf(DriveDao.FolderFileAggregateRow(chatId, "0", 5, regularSize))
            } else {
                allAggs
            }
            val activeCatAggs = activeAggs.map {
                DriveDao.CloudCategoryAggregateRow(it.parentChatId, it.virtualParentId, "Documents", it.fileCount, it.totalSize)
            }
            val splitRows = listOf(
                splitRow(10L, chatId, "0", "grp_1", 0, 3, 1_900_000_000L, splitTrashed),
                splitRow(11L, chatId, "0", "grp_1", 1, 3, 1_900_000_000L, splitTrashed),
                splitRow(12L, chatId, "0", "grp_1", 2, 3, 500_000_000L, splitTrashed)
            )
            val index = AggregateFolderStatsIndex.buildSplitIndexFromRows(splitRows)
            val classifier: (Long, String?) -> DriveFileContainerState = { _, vPid ->
                if (folderTrashed && vPid == "vf_docs") DriveFileContainerState.TRASHED_CONTAINER
                else DriveFileContainerState.ACTIVE
            }

            val driveStats = CloudCategoryStatsComputer.compute(
                nonSplitCategoryAggs = activeCatAggs.filter { classifier(it.parentChatId, it.virtualParentId) == DriveFileContainerState.ACTIVE },
                activeSplitHeadRows = splitRows.filter { !it.isTrashed && classifier(it.parentChatId, it.virtualParentId) == DriveFileContainerState.ACTIVE },
                splitSizeResolver = { head -> index.info(head.parentChatId, head.splitGroupId, head.totalParts, head.size, null, null).size },
                categoryClassifier = { _, _ -> "Videos" }
            )
            val driveCount = driveStats.sumOf { it.count }
            val driveBytes = driveStats.sumOf { it.totalSize }

            val binStats = DriveBinStatsComputer.compute(
                allNonSplitAggs = allAggs,
                activeNonSplitAggs = activeAggs,
                allSplitRows = splitRows,
                savedMessagesChatId = chatId,
                containerClassifier = classifier,
                isSplitManifestTrashed = { false },
                splitSizeResolver = { head -> index.info(head.parentChatId, head.splitGroupId, head.totalParts, head.size, null, null).size }
            )
            return (driveCount to driveBytes) to binStats
        }

        // Step 1: Everything active in Drive
        val (drive1, bin1) = computePair(folderTrashed = false, splitTrashed = false)
        assertEquals(expectedTotalCount, drive1.first)
        assertEquals(expectedTotalBytes, drive1.second)
        assertEquals(0, bin1.count)
        assertEquals(0L, bin1.totalSize)

        // Step 2: Trash virtual folder + split file -> Drive drops, Drive Trash rises, Total invariant
        val (drive2, bin2) = computePair(folderTrashed = true, splitTrashed = true)
        assertEquals(5, drive2.first)
        assertEquals(regularSize, drive2.second)
        assertEquals(7, bin2.count)
        assertEquals(folderFilesSize + splitLogical, bin2.totalSize)
        assertEquals(expectedTotalCount, drive2.first + bin2.count)
        assertEquals(expectedTotalBytes, drive2.second + bin2.totalSize)

        // Step 3: Restore folder while keeping split file in Trash -> Total remains invariant
        val (drive3, bin3) = computePair(folderTrashed = false, splitTrashed = true)
        assertEquals(11, drive3.first)
        assertEquals(regularSize + folderFilesSize, drive3.second)
        assertEquals(1, bin3.count)
        assertEquals(splitLogical, bin3.totalSize)
        assertEquals(expectedTotalCount, drive3.first + bin3.count)
        assertEquals(expectedTotalBytes, drive3.second + bin3.totalSize)

        // Step 4: Permanently delete the trashed split file -> Trash & Total drop by exact logical size & -1 item
        val allAggsAfterPermDelete = listOf(
            DriveDao.FolderFileAggregateRow(chatId, "0", 5, regularSize),
            DriveDao.FolderFileAggregateRow(chatId, "vf_docs", 6, folderFilesSize)
        )
        val binAfterPermDelete = DriveBinStatsComputer.compute(
            allNonSplitAggs = allAggsAfterPermDelete,
            activeNonSplitAggs = allAggsAfterPermDelete,
            allSplitRows = emptyList(),
            savedMessagesChatId = chatId,
            containerClassifier = { _, _ -> DriveFileContainerState.ACTIVE },
            isSplitManifestTrashed = { false },
            splitSizeResolver = { it.size }
        )
        assertEquals(0, binAfterPermDelete.count)
        assertEquals(0L, binAfterPermDelete.totalSize)

        // Verify live CloudUsage total deltas across upload, trash, restore, permanent delete, Gallery & Vault
        val galleryBaseBytes = 10_500_000_000L
        val galleryBaseCount = 2_565
        val vaultBaseBytes = 484_400_000L
        val vaultBaseCount = 497

        val usageInitial = CloudUsage(
            driveBytes = drive1.second, driveCount = drive1.first,
            galleryBytes = galleryBaseBytes, galleryCount = galleryBaseCount,
            vaultBytes = vaultBaseBytes, vaultCount = vaultBaseCount,
            binBytes = bin1.totalSize, binCount = bin1.count
        )
        val usageAfterTrash = usageInitial.copy(
            driveBytes = drive2.second, driveCount = drive2.first,
            binBytes = bin2.totalSize, binCount = bin2.count
        )
        val usageAfterRestore = usageInitial.copy(
            driveBytes = drive3.second, driveCount = drive3.first,
            binBytes = bin3.totalSize, binCount = bin3.count
        )
        val usageAfterPermDelete = usageAfterRestore.copy(
            binBytes = binAfterPermDelete.totalSize, binCount = binAfterPermDelete.count
        )

        // Soft trash & restore keep total Cloud Usage invariant (files still occupy Telegram cloud)
        assertEquals(usageInitial.totalBytes, usageAfterTrash.totalBytes)
        assertEquals(usageInitial.totalCount, usageAfterTrash.totalCount)
        assertEquals(usageInitial.totalBytes, usageAfterRestore.totalBytes)
        assertEquals(usageInitial.totalCount, usageAfterRestore.totalCount)

        // Permanent delete of trashed 4.3 GB split file drops total by exact 4.3 GB & -1 item
        assertEquals(usageInitial.totalBytes - splitLogical, usageAfterPermDelete.totalBytes)
        assertEquals(usageInitial.totalCount - 1, usageAfterPermDelete.totalCount)

        // Gallery backup add (+25 MB, +1) and Vault permanent delete (-10 MB, -1) move exact rows & total
        val usageAfterGalleryAndVault = usageAfterPermDelete.copy(
            galleryBytes = usageAfterPermDelete.galleryBytes + 25_000_000L,
            galleryCount = usageAfterPermDelete.galleryCount + 1,
            vaultBytes = usageAfterPermDelete.vaultBytes - 10_000_000L,
            vaultCount = usageAfterPermDelete.vaultCount - 1
        )
        assertEquals(usageAfterPermDelete.totalBytes + 15_000_000L, usageAfterGalleryAndVault.totalBytes)
        assertEquals(usageAfterPermDelete.totalCount, usageAfterGalleryAndVault.totalCount)
    }

    @Test
    fun driveCategories_sumExactlyToDriveRow_includingSplitFileOnceAtLogicalSize() {
        val nonSplitCatAggs = listOf(
            DriveDao.CloudCategoryAggregateRow(100L, "0", "Images", 5_786, 4_800_000_000L),
            DriveDao.CloudCategoryAggregateRow(100L, "0", "Videos", 534, 15_400_000_000L),
            DriveDao.CloudCategoryAggregateRow(100L, "0", "Documents", 816, 3_000_000_000L),
            DriveDao.CloudCategoryAggregateRow(100L, "0", "Audio", 0, 0L),
            DriveDao.CloudCategoryAggregateRow(100L, "0", "APKs", 0, 0L),
            DriveDao.CloudCategoryAggregateRow(100L, "0", "Others", 0, 0L)
        )
        val splitVideoRows = listOf(
            splitRow(50L, 100L, "0", "grp_4k", 0, 3, 1_900_000_000L, isTrashed = false),
            splitRow(51L, 100L, "0", "grp_4k", 1, 3, 1_900_000_000L, isTrashed = false),
            splitRow(52L, 100L, "0", "grp_4k", 2, 3, 500_000_000L, isTrashed = false)
        )
        val splitIndex = AggregateFolderStatsIndex.buildSplitIndexFromRows(splitVideoRows)
        val stats = CloudCategoryStatsComputer.compute(
            nonSplitCategoryAggs = nonSplitCatAggs,
            activeSplitHeadRows = splitVideoRows,
            splitSizeResolver = { head ->
                splitIndex.info(head.parentChatId, head.splitGroupId, head.totalParts, head.size, null, null).size
            },
            categoryClassifier = { mime, _ -> if (mime.startsWith("video/")) "Videos" else "Others" }
        )

        assertEquals(6, stats.size)
        val driveBytes = stats.sumOf { it.totalSize }
        val driveCount = stats.sumOf { it.count }
        val videos = stats.first { it.category == "Videos" }

        // Split 4.3 GB video counted once inside Videos (534 + 1 = 535, 15.4 + 4.3 = 19.7 GB)
        assertEquals(535, videos.count)
        assertEquals(19_700_000_000L, videos.totalSize)
        // Sum of all 6 categories equals Drive row exactly
        assertEquals(7_137, driveCount)
        assertEquals(27_500_000_000L, driveBytes)
    }

    @Test
    fun driveBin_excludesLegacyZeroChatPlaceholder_andExcludedNonTrashedBuckets() {
        val legacyZeroPlaceholder = DriveDao.FolderFileAggregateRow(0L, "0", 2, 10_000L)
        val unknownNonDriveChannel = DriveDao.FolderFileAggregateRow(999L, "0", 3, 30_000L)
        // Trashed file whose old empty folder was later deleted still exists in Trash (isTrashed = 1)
        val trashedFileInDeletedOldFolder = DriveDao.FolderFileAggregateRow(100L, "vf_deleted_empty", 1, 5_000L)

        val stats = DriveBinStatsComputer.compute(
            allNonSplitAggs = listOf(legacyZeroPlaceholder, unknownNonDriveChannel, trashedFileInDeletedOldFolder),
            activeNonSplitAggs = listOf(unknownNonDriveChannel),
            allSplitRows = listOf(
                splitRow(1L, 0L, "0", "grp_legacy", 0, 2, 1000L, isTrashed = true)
            ),
            savedMessagesChatId = 100L,
            containerClassifier = { chatId, vPid ->
                if (chatId == 0L || chatId == 999L || vPid == "vf_deleted_empty") DriveFileContainerState.EXCLUDED
                else DriveFileContainerState.ACTIVE
            },
            isSplitManifestTrashed = { false },
            splitSizeResolver = { it.size }
        )

        assertEquals(1, stats.count)
        assertEquals(5_000L, stats.totalSize)
    }

    // -------------------------------------------------------------------------
    // Feature 2: GalleryChannelLogoHelper (New-channel-only + Fail-safe)
    // -------------------------------------------------------------------------

    @Test
    fun galleryLogo_existingChannel_neverCallsPrepareOrSetPhoto() = runBlocking {
        var prepareCalled = false
        var setPhotoCalled = false

        val applied = GalleryChannelLogoHelper.applyDefaultLogoForNewChannel(
            isNewlyCreated = false,
            chatId = -1001234567890L,
            prepareFile = {
                prepareCalled = true
                tmp.newFile("logo.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            },
            setPhoto = { _, _ ->
                setPhotoCalled = true
                true
            },
            onWarn = {}
        )

        assertFalse(applied)
        assertFalse(prepareCalled)
        assertFalse(setPhotoCalled)
    }

    @Test
    fun galleryLogo_newChannel_appliesPhotoSuccessfully() = runBlocking {
        val logoFile = tmp.newFile("gallery_channel_logo_v1.jpg").apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01)) }
        var capturedChatId = 0L
        var capturedFile: File? = null

        val applied = GalleryChannelLogoHelper.applyDefaultLogoForNewChannel(
            isNewlyCreated = true,
            chatId = -1009876543210L,
            prepareFile = { logoFile },
            setPhoto = { chatId, file ->
                capturedChatId = chatId
                capturedFile = file
                true
            },
            onWarn = {}
        )

        assertTrue(applied)
        assertEquals(-1009876543210L, capturedChatId)
        assertEquals(logoFile, capturedFile)
    }

    @Test
    fun galleryLogo_prepareOrSetFailure_isSwallowedAndLogged_neverBlocksBackup() = runBlocking {
        val warnings = mutableListOf<String>()

        // Case A: prepareFile throws
        val resA = GalleryChannelLogoHelper.applyDefaultLogoForNewChannel(
            isNewlyCreated = true,
            chatId = -100111L,
            prepareFile = { error("disk full") },
            setPhoto = { _, _ -> true },
            onWarn = { warnings += it }
        )
        assertFalse(resA)
        assertEquals(1, warnings.size)

        // Case B: prepareFile returns null
        val resB = GalleryChannelLogoHelper.applyDefaultLogoForNewChannel(
            isNewlyCreated = true,
            chatId = -100111L,
            prepareFile = { null },
            setPhoto = { _, _ -> true },
            onWarn = { warnings += it }
        )
        assertFalse(resB)
        assertEquals(2, warnings.size)

        // Case C: setPhoto throws on both attempts (1 initial + 1 retry)
        val logoFile = tmp.newFile("logo_fail.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        var attempts = 0
        val resC = GalleryChannelLogoHelper.applyDefaultLogoForNewChannel(
            isNewlyCreated = true,
            chatId = -100111L,
            prepareFile = { logoFile },
            setPhoto = { _, _ ->
                attempts++
                throw RuntimeException("TDLib error")
            },
            onWarn = { warnings += it }
        )
        assertFalse(resC)
        assertEquals(ChannelLogoHelper.DEFAULT_MAX_ATTEMPTS, attempts)
        assertEquals(2 + ChannelLogoHelper.DEFAULT_MAX_ATTEMPTS, warnings.size)
    }

    @Test(expected = CancellationException::class)
    fun galleryLogo_cancellationException_isRethrown() {
        runBlocking {
            GalleryChannelLogoHelper.applyDefaultLogoForNewChannel(
                isNewlyCreated = true,
                chatId = -100222L,
                prepareFile = { throw CancellationException("cancelled") },
                setPhoto = { _, _ -> true },
                onWarn = {}
            )
        }
    }

    @Test
    fun galleryLogo_zeroChatId_isSkippedSafely() = runBlocking {
        var called = false
        val applied = GalleryChannelLogoHelper.applyDefaultLogoForNewChannel(
            isNewlyCreated = true,
            chatId = 0L,
            prepareFile = {
                called = true
                null
            },
            setPhoto = { _, _ ->
                called = true
                true
            },
            onWarn = {}
        )
        assertFalse(applied)
        assertFalse(called)
    }

    @Test
    fun channelLogo_existingPhoto_neverCallsPrepareOrSetPhoto() = runBlocking {
        var prepareCalled = false
        var setPhotoCalled = false
        val applied = ChannelLogoHelper.applyDefaultLogoForNewChannel(
            isNewlyCreated = true,
            chatId = -100555L,
            hasExistingPhoto = true,
            retryDelayMs = 0L,
            prepareFile = {
                prepareCalled = true
                tmp.newFile("unused.jpg").apply { writeBytes(byteArrayOf(1, 2)) }
            },
            setPhoto = { _, _ ->
                setPhotoCalled = true
                true
            },
            onWarn = {}
        )
        assertFalse(applied)
        assertFalse(prepareCalled)
        assertFalse(setPhotoCalled)
    }

    @Test
    fun channelLogo_transientFailure_retriesOnceAndSucceeds() = runBlocking {
        val logoFile = tmp.newFile("logo_retry.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val warnings = mutableListOf<String>()
        var attempts = 0

        val applied = ChannelLogoHelper.applyDefaultLogoForNewChannel(
            isNewlyCreated = true,
            chatId = -100777L,
            hasExistingPhoto = false,
            maxAttempts = 2,
            retryDelayMs = 0L,
            prepareFile = { logoFile },
            setPhoto = { _, _ ->
                attempts++
                if (attempts == 1) false else true
            },
            onWarn = { warnings += it }
        )

        assertTrue(applied)
        assertEquals(2, attempts)
        assertTrue(warnings.isEmpty())
    }

    @Test(expected = CancellationException::class)
    fun channelLogo_cancellationDuringSetPhoto_isRethrown() {
        runBlocking {
            val logoFile = tmp.newFile("logo_cancel.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            ChannelLogoHelper.applyDefaultLogoForNewChannel(
                isNewlyCreated = true,
                chatId = -100888L,
                retryDelayMs = 0L,
                prepareFile = { logoFile },
                setPhoto = { _, _ -> throw CancellationException("cancelled") },
                onWarn = {}
            )
        }
    }

    // -------------------------------------------------------------------------
    // Feature 3: CloudUsageCacheStore (Instant per-slot disk cache)
    // -------------------------------------------------------------------------

    @Test
    fun cloudUsageCache_saveAndLoad_roundTripsUsageAndDriveTypeStats() {
        val cacheDir = tmp.newFolder("cloud_usage_cache_rt")
        val store = CloudUsageCacheStore(cacheDir)
        val usage = CloudUsage(
            driveBytes = 27_500_000_000L,
            driveCount = 7_128,
            galleryBytes = 10_000_000_000L,
            galleryCount = 2_556,
            vaultBytes = 484_400_000L,
            vaultCount = 497,
            binBytes = 24_800_000_000L,
            binCount = 6_555
        )
        val typeStats = listOf(
            DriveDao.FileTypeStat(category = "Images", totalSize = 4_800_000_000L, count = 5_777),
            DriveDao.FileTypeStat(category = "Videos", totalSize = 19_700_000_000L, count = 535)
        )

        store.save("acc_1", CloudUsageCacheSnapshot.fromLive(usage, typeStats, nowMs = 1_700_000_000_000L))
        val loaded = store.load("acc_1")
        assertNotNull(loaded)
        assertEquals(CloudUsageCacheSnapshot.CURRENT_VERSION, loaded!!.version)
        assertEquals(usage, loaded.toCloudUsage())
        assertEquals(typeStats, loaded.toFileTypeStats())
        assertEquals(62_784_400_000L, loaded.toCloudUsage().totalBytes)
        assertEquals(16_736, loaded.toCloudUsage().totalCount)
    }

    @Test
    fun cloudUsageCache_invalidatesLegacyBeta2V1Snapshot_andDeletesStaleFile() {
        val cacheDir = tmp.newFolder("cloud_usage_cache_v1_upgrade")
        val legacyFile = File(cacheDir, "default.json").apply {
            // Exact beta.2 v1 schema snapshot on disk before upgrading to beta.3
            writeText(
                """
                {
                  "version": 1,
                  "updatedAtMs": 1700000000000,
                  "driveBytes": 27500000000,
                  "driveCount": 7137,
                  "galleryBytes": 10500000000,
                  "galleryCount": 2565,
                  "vaultBytes": 484400000,
                  "vaultCount": 497,
                  "binBytes": 24800000000,
                  "binCount": 6555,
                  "driveTypeStats": []
                }
                """.trimIndent()
            )
        }
        val store = CloudUsageCacheStore(cacheDir)

        // First load after beta.3 update MUST invalidate v1 cache and delete stale file
        assertNull(store.load("default"))
        assertFalse(legacyFile.exists())

        // Subsequent live save persists v2 with total including Drive Trash (63.3 GB / 16754 items)
        val freshUsage = CloudUsage(
            driveBytes = 27_500_000_000L,
            driveCount = 7_137,
            galleryBytes = 10_500_000_000L,
            galleryCount = 2_565,
            vaultBytes = 484_400_000L,
            vaultCount = 497,
            binBytes = 24_800_000_000L,
            binCount = 6_555
        )
        store.save("default", CloudUsageCacheSnapshot.fromLive(freshUsage, emptyList(), nowMs = 1_700_000_005_000L))
        val reloaded = store.load("default")
        assertNotNull(reloaded)
        assertEquals(2, reloaded!!.version)
        assertEquals(63_284_400_000L, reloaded.toCloudUsage().totalBytes)
        assertEquals(16_754, reloaded.toCloudUsage().totalCount)
    }

    @Test
    fun cloudUsageCache_isolatesPerSlot_andDeletesCleanly() {
        val cacheDir = tmp.newFolder("cloud_usage_cache_slots")
        val store = CloudUsageCacheStore(cacheDir)
        val usageA = CloudUsage(driveBytes = 1_000L, driveCount = 2, binBytes = 500L, binCount = 1)
        val usageB = CloudUsage(driveBytes = 9_000L, driveCount = 9, galleryBytes = 3_000L, galleryCount = 4)

        store.save("slot_a", CloudUsageCacheSnapshot.fromLive(usageA, emptyList(), nowMs = 100L))
        store.save("slot_b", CloudUsageCacheSnapshot.fromLive(usageB, emptyList(), nowMs = 200L))

        assertEquals(usageA, store.load("slot_a")?.toCloudUsage())
        assertEquals(usageB, store.load("slot_b")?.toCloudUsage())
        assertNull(store.load("slot_missing"))

        store.deleteForSlot("slot_a")
        assertNull(store.load("slot_a"))
        assertEquals(usageB, store.load("slot_b")?.toCloudUsage())
    }

    @Test
    fun cloudUsageCache_corruptJson_returnsNullAndCleansUpFile() {
        val cacheDir = tmp.newFolder("cloud_usage_cache_corrupt")
        val corruptFile = File(cacheDir, "slot_bad.json").apply {
            writeText("{not valid json!!!")
        }
        val store = CloudUsageCacheStore(cacheDir)

        assertNull(store.load("slot_bad"))
        assertFalse(corruptFile.exists())
    }

    private fun splitRow(
        id: Long,
        chatId: Long,
        vPid: String?,
        groupId: String,
        partIndex: Int,
        totalParts: Int,
        size: Long,
        isTrashed: Boolean
    ) = DriveDao.SplitPartStatRow(
        id = id,
        parentChatId = chatId,
        virtualParentId = vPid,
        splitGroupId = groupId,
        partIndex = partIndex,
        totalParts = totalParts,
        size = size,
        isTrashed = isTrashed,
        mimeType = "video/mp4",
        nameExt = ".mp4"
    )
}
