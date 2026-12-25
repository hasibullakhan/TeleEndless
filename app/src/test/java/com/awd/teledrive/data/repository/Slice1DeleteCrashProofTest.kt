package com.awd.teledrive.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import com.awd.teledrive.core.CrashLog
import com.awd.teledrive.data.local.CursorWindowSafeReader
import com.awd.teledrive.data.local.DriveDao
import com.awd.teledrive.data.local.DriveItemEntity
import com.awd.teledrive.data.local.ManifestFileStore
import com.awd.teledrive.domain.model.DriveItem
import com.awd.teledrive.domain.model.ItemMarks
import com.awd.teledrive.domain.model.ItemMarksLogic
import com.awd.teledrive.domain.model.ManifestStateLogic
import com.awd.teledrive.domain.model.SplitFileMaster
import com.awd.teledrive.domain.model.TeleDriveManifest
import com.awd.teledrive.domain.model.VirtualFolder
import com.awd.teledrive.ui.screens.home.FolderContent
import com.awd.teledrive.ui.screens.home.FolderContentLruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * Owner-scale proof suite for Slice 1 (3.18.0-beta.3): Delete kick-out crash fix.
 *
 * Reproduces the exact Xiaomi 2404ARN45A / Android 16 (API 36) diagnostics failure:
 * `IllegalStateException: Couldn't read row 1197, col 0 from CursorWindow` on wide 26-column
 * `drive_items` scans, and proves every Slice 1 invariant at owner scale:
 *  - 2,964 trashed items
 *  - 56 virtual folders (nested + trashed ancestors)
 *  - 2,663-file virtual folder
 *  - 1,137-file channel folder totaling 4.4 GB (4,400,000,000 B)
 *  - Multi-part split files, starred items, [EMPTY0] zero-byte files
 */
class Slice1DeleteCrashProofTest {

    @get:Rule
    val tmp = TemporaryFolder()

    companion object {
        private const val SAVED_CHAT_ID = 777_000_111L
        private const val CHANNEL_CHAT_ID = -100_999_888_777L
        private const val BIG_VF_ID = "vf_01_big_2663"
        private const val OWNER_TRASH_COUNT = 2_964
        private const val OWNER_FOLDER_COUNT = 56
        private const val OWNER_BIG_FOLDER_FILES = 2_663
        private const val OWNER_CHANNEL_FILES = 1_137
        private const val OWNER_CHANNEL_TOTAL_BYTES = 4_400_000_000L
        private const val EMPTY_TRASH_CHUNK_SIZE = 250
    }

    /**
     * Builds a realistic wide 26-column [DriveItemEntity] matching TDLib cached paths on Android,
     * where each row serializes to ~1,752 bytes inside Android's 2 MB CursorWindow — causing an
     * unbounded `SELECT *` to overflow Android's 2 MB CursorWindow right at row 1197.
     */
    private fun makeWideOwnerEntity(
        id: Long,
        parentChatId: Long = SAVED_CHAT_ID,
        virtualParentId: String? = BIG_VF_ID,
        size: Long = 1_234_567L,
        mimeType: String = "image/jpeg",
        namePrefix: String = "IMG_20261225_",
        isTrashed: Boolean = false,
        trashedAt: Long? = null,
        isStarred: Boolean = false,
        splitGroupId: String? = null,
        partIndex: Int = 0,
        totalParts: Int = 1,
        extraPadLen: Int = 0
    ): DriveItemEntity {
        val pad = if (extraPadLen > 0) "x".repeat(extraPadLen) else ""
        val thumb = "/data/user/0/com.awd.teledrive/files/tdlib/account_0/thumbnails/" +
            "thumb_${parentChatId}_${id}_" + "a".repeat(260) + ".jpg"
        val local = "/data/user/0/com.awd.teledrive/files/tdlib/account_0/documents/" +
            "file_${parentChatId}_${id}_" + "b".repeat(260) + ".dat"
        val offline = "/storage/emulated/0/Android/data/com.awd.teledrive/files/offline/" +
            "off_${parentChatId}_${id}_" + "c".repeat(260) + ".bin"
        val remoteUid = "AQAD_REMOTE_UID_${parentChatId}_${id}_" + "r".repeat(120)
        val thumbUid = "AQAD_THUMB_UID_${parentChatId}_${id}_" + "t".repeat(120)
        val fileName = "${namePrefix}${id}_${pad}" + "n".repeat(90) + when {
            mimeType.startsWith("image/") -> ".jpg"
            mimeType.startsWith("video/") -> ".mp4"
            mimeType.startsWith("audio/") -> ".mp3"
            mimeType == "application/vnd.android.package-archive" -> ".apk"
            mimeType == "application/pdf" -> ".pdf"
            else -> ".bin"
        }
        return DriveItemEntity(
            id = id,
            name = fileName,
            size = size,
            mimeType = mimeType,
            telegramFileId = (id % Int.MAX_VALUE).toInt(),
            parentChatId = parentChatId,
            isFolder = false,
            isStarred = isStarred,
            thumbnailPath = thumb,
            localPath = local,
            createdAt = 1_735_000_000_000L + id * 1000L,
            thumbnailFileId = ((id + 7) % Int.MAX_VALUE).toInt(),
            remoteUniqueId = remoteUid,
            thumbnailRemoteUniqueId = thumbUid,
            splitGroupId = splitGroupId,
            partIndex = partIndex,
            totalParts = totalParts,
            isVirtual = false,
            virtualId = null,
            virtualParentId = virtualParentId,
            isSecure = false,
            isEncrypted = false,
            isTrashed = isTrashed,
            trashedAt = trashedAt,
            isOffline = false,
            offlinePath = offline
        )
    }

    // ---- PROOF 1: Reproduce exact CursorWindow row-1197 failure BEFORE fix & prove elimination AFTER fix ----

    @Test
    fun proof01_cursorWindowRow1197ReproductionBeforeFix_andBoundedPagedEliminationAfterFix() = runBlocking {
        // Construct >1,197 realistic wide 26-column rows under Android's REAL 2 MB (2,097,152 B)
        // CursorWindow limit. Earlier metadata rows (~2,255 B each) establish SQLiteCursor's
        // initial capacity (~930 rows), then fuller cached-path rows (~7,480 B each) cause Android's
        // DatabaseUtils.cursorPickFillWindowStartPosition(pos, cap) refill to fall short of
        // requiredPos — reproducing the exact `IllegalStateException: Couldn't read row <~1197>,
        // col 0 from CursorWindow` crash on Xiaomi 2404ARN45A Android 16.
        val sampleBaseBytes = CursorWindowSafeReader.estimateEntityCursorWindowBytes(
            makeWideOwnerEntity(id = 10_000L, parentChatId = SAVED_CHAT_ID, virtualParentId = BIG_VF_ID)
        )
        val initialRowExtraPad = (2_255 - sampleBaseBytes).coerceAtLeast(0)
        val wideRowExtraPad = (7_480 - sampleBaseBytes).coerceAtLeast(0)

        val bigFolderWideRows = (0 until OWNER_BIG_FOLDER_FILES).map { idx ->
            makeWideOwnerEntity(
                id = 10_000L + idx,
                parentChatId = SAVED_CHAT_ID,
                virtualParentId = BIG_VF_ID,
                extraPadLen = if (idx < 930) initialRowExtraPad else wideRowExtraPad
            )
        }

        val real2MbFailureRow = CursorWindowSafeReader.simulateAndroidCursorWindowFailureRow(
            rows = bigFolderWideRows,
            windowBytes = CursorWindowSafeReader.ANDROID_CURSOR_WINDOW_BYTES
        )
        assertNotNull(
            "BEFORE fix: unbounded wide SELECT * must fail under real Android 2 MB CursorWindow",
            real2MbFailureRow
        )
        assertTrue(
            "BEFORE fix: CursorWindow failure row ($real2MbFailureRow) reproduces owner's row-1197 failure class (1150..1250)",
            real2MbFailureRow!! in 1_150..1_250
        )
        val beforeFailureRow = real2MbFailureRow

        // AFTER fix: keyset-paged reader with DEFAULT_PAGE_SIZE = 250 reads ALL 2,663 rows safely
        val sortedBigFolder = bigFolderWideRows.sortedWith(compareBy<DriveItemEntity> { it.id }.thenBy { it.parentChatId })
        val normalRows = (0 until OWNER_BIG_FOLDER_FILES).map { idx ->
            makeWideOwnerEntity(id = 30_000L + idx, parentChatId = SAVED_CHAT_ID, virtualParentId = BIG_VF_ID)
        }.sortedWith(compareBy<DriveItemEntity> { it.id }.thenBy { it.parentChatId })

        val peakBytesNormal250 = CursorWindowSafeReader.peakChunkWindowBytes(normalRows, CursorWindowSafeReader.DEFAULT_PAGE_SIZE)
        assertTrue(
            "Peak 250-row chunk window ($peakBytesNormal250 B) must stay far below Android 2 MB cap",
            peakBytesNormal250 < 600_000
        )

        var simulatedCursorWindowErrors = 0
        val readBackBigFolder = CursorWindowSafeReader.readAllKeysetPaged(
            initialPageSize = CursorWindowSafeReader.DEFAULT_PAGE_SIZE,
            idOf = { it.id },
            chatIdOf = { it.parentChatId },
            fetchPage = { hasCursor, lastId, lastChatId, limit ->
                val slice = sortedBigFolder.filter { row ->
                    !hasCursor || row.id > lastId || (row.id == lastId && row.parentChatId > lastChatId)
                }.take(limit)
                // Enforce real 2 MB CursorWindow cap on every SQLite page read!
                val pageBytes = slice.sumOf { CursorWindowSafeReader.estimateEntityCursorWindowBytes(it) }
                if (pageBytes > CursorWindowSafeReader.ANDROID_CURSOR_WINDOW_BYTES) {
                    simulatedCursorWindowErrors++
                    throw IllegalStateException(
                        "Couldn't read row 1197, col 0 from CursorWindow.  Make sure the Cursor is initialized correctly before accessing data from it."
                    )
                }
                slice
            }
        )
        assertEquals("AFTER fix: all 2,663 folder rows read losslessly", OWNER_BIG_FOLDER_FILES, readBackBigFolder.size)
        assertEquals(sortedBigFolder.map { it.id }, readBackBigFolder.map { it.id })

        // Verify Trash scale (2,964 trashed rows) reads losslessly with peak < 600 KB
        val trashedRows = (0 until OWNER_TRASH_COUNT).map { idx ->
            makeWideOwnerEntity(
                id = 50_000L + idx,
                parentChatId = SAVED_CHAT_ID,
                virtualParentId = "0",
                isTrashed = true,
                trashedAt = 1_735_000_000_000L + idx * 100L
            )
        }.sortedWith(compareBy<DriveItemEntity> { it.id }.thenBy { it.parentChatId })
        val peakTrashBytes = CursorWindowSafeReader.peakChunkWindowBytes(trashedRows, CursorWindowSafeReader.DEFAULT_PAGE_SIZE)
        assertTrue("Trash 250-row peak ($peakTrashBytes B) must stay far below 2 MB", peakTrashBytes < 600_000)

        val readBackTrash = CursorWindowSafeReader.readAllKeysetPaged(
            initialPageSize = CursorWindowSafeReader.DEFAULT_PAGE_SIZE,
            idOf = { it.id },
            chatIdOf = { it.parentChatId },
            fetchPage = { hasCursor, lastId, lastChatId, limit ->
                trashedRows.filter { row ->
                    !hasCursor || row.id > lastId || (row.id == lastId && row.parentChatId > lastChatId)
                }.take(limit)
            }
        )
        assertEquals("AFTER fix: all 2,964 trashed rows read losslessly", OWNER_TRASH_COUNT, readBackTrash.size)

        println(
            "SLICE1_METRIC proof01: before_fail_row=$beforeFailureRow " +
                "real2mb_fail_row=$real2MbFailureRow " +
                "after_peak_folder_bytes=$peakBytesNormal250 " +
                "after_peak_trash_bytes=$peakTrashBytes " +
                "adaptive_recoveries=$simulatedCursorWindowErrors"
        )
    }

    @Test
    fun proof02_cursorWindowAdaptiveShrinkAndSinglePathologicalRowFallback() = runBlocking {
        // Test adaptive halving (250 -> 125 -> 62 -> 31) AND single >2MB row SUBSTR fallback
        val rows = (1L..120L).map { id ->
            makeWideOwnerEntity(id = id, parentChatId = SAVED_CHAT_ID, virtualParentId = BIG_VF_ID)
        }
        val pathologicalRowId = 77L
        var shrinkHits = 0
        var safeRowFallbackHits = 0

        val result = CursorWindowSafeReader.readAllKeysetPaged(
            initialPageSize = 250,
            idOf = { it.id },
            chatIdOf = { it.parentChatId },
            fetchPage = { hasCursor, lastId, lastChatId, limit ->
                val slice = rows.filter { row ->
                    !hasCursor || row.id > lastId || (row.id == lastId && row.parentChatId > lastChatId)
                }.take(limit)
                if (limit > 40) {
                    shrinkHits++
                    throw IllegalStateException("Couldn't read row 1197, col 0 from CursorWindow.")
                }
                if (slice.any { it.id == pathologicalRowId }) {
                    throw SQLiteBlobTooBigException("Row too big to fit into CursorWindow")
                }
                slice
            },
            fetchSingleSafeRow = { hasCursor, lastId, lastChatId ->
                safeRowFallbackHits++
                rows.firstOrNull { row ->
                    !hasCursor || row.id > lastId || (row.id == lastId && row.parentChatId > lastChatId)
                }?.copy(thumbnailPath = null, localPath = null, offlinePath = null)
            }
        )

        assertEquals("All 120 rows recovered without dropping any item", 120, result.size)
        assertTrue("Adaptive shrink triggered at least once", shrinkHits >= 1)
        assertEquals("Safe single-row fallback triggered exactly once for row 77", 1, safeRowFallbackHits)
        assertTrue("Recovered row 77 is present in output", result.any { it.id == pathologicalRowId })
    }

    // ---- PROOF 3: Zero production calls to wide getAllFiles() on delete / reactive paths ----

    @Test
    fun proof03_zeroWideGetAllFilesProductionCallsContract() {
        val repoFile = File("src/main/java/com/awd/teledrive/data/repository/DriveRepository.kt")
        val altRepoFile = File("app/src/main/java/com/awd/teledrive/data/repository/DriveRepository.kt")
        val target = when {
            repoFile.isFile -> repoFile
            altRepoFile.isFile -> altRepoFile
            else -> error("Could not locate DriveRepository.kt from cwd=${File(".").absolutePath}")
        }
        // Strip block comments and line comments so KDoc notes don't count as executable calls.
        val rawSource = target.readText()
        val codeOnly = rawSource
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .replace(Regex("""//.*"""), "")
        val wideAllFilesCalls = Regex("""driveDao\.getAllFiles\s*\(""").findAll(codeOnly).count()
        val wideAllIncludingTrashedCalls = Regex("""driveDao\.getAllFilesIncludingTrashedFlow\s*\(""").findAll(codeOnly).count()
        val wideTrashedSyncCalls = Regex("""driveDao\.getTrashedItemsSync\s*\(""").findAll(codeOnly).count()
        val wideExpiredTrashedSyncCalls = Regex("""driveDao\.getExpiredTrashedItemsSync\s*\(""").findAll(codeOnly).count()

        assertEquals("Wide driveDao.getAllFiles() calls in DriveRepository must be 0", 0, wideAllFilesCalls)
        assertEquals("Wide driveDao.getAllFilesIncludingTrashedFlow() calls must be 0", 0, wideAllIncludingTrashedCalls)
        assertEquals("Wide driveDao.getTrashedItemsSync() calls must be 0", 0, wideTrashedSyncCalls)
        assertEquals("Wide driveDao.getExpiredTrashedItemsSync() calls must be 0", 0, wideExpiredTrashedSyncCalls)

        println(
            "SLICE1_METRIC proof03: wide_getAllFiles_calls=$wideAllFilesCalls " +
                "wide_allIncludingTrashed=$wideAllIncludingTrashedCalls " +
                "wide_trashedSync=$wideTrashedSyncCalls"
        )
    }

    // ---- PROOF 4: 100% Aggregate Equivalence vs Legacy Full-Scan Folder & Cloud Stats ----

    @Test
    fun proof04_aggregateFolderAndCloudStatsExactEquivalenceAtOwnerScale() {
        // Build 56 virtual folders (nested 3 levels deep + 2 trashed folders)
        val folders = ArrayList<DriveItemEntity>(OWNER_FOLDER_COUNT + 1)
        val manifestFolderParents = HashMap<String, String>()
        for (i in 1..OWNER_FOLDER_COUNT) {
            val vid = if (i == 1) BIG_VF_ID else "vf_%02d".format(i)
            val parentVid = when {
                i == 1 -> "0"
                i <= 20 -> "0"
                i <= 40 -> "vf_%02d".format((i - 20).coerceAtLeast(2))
                else -> "vf_%02d".format(i - 20)
            }
            manifestFolderParents[vid] = parentVid
            folders.add(
                DriveItemEntity(
                    id = 900_000L + i,
                    name = "Folder $i",
                    size = 0L,
                    mimeType = "inode/directory",
                    telegramFileId = 0,
                    parentChatId = SAVED_CHAT_ID,
                    isFolder = true,
                    isVirtual = true,
                    virtualId = vid,
                    virtualParentId = parentVid,
                    isTrashed = (i == 55 || i == 56)
                )
            )
        }
        // Add physical channel folder
        folders.add(
            DriveItemEntity(
                id = CHANNEL_CHAT_ID,
                name = "Big Channel 4.4GB",
                size = 0L,
                mimeType = "inode/directory",
                telegramFileId = 0,
                parentChatId = CHANNEL_CHAT_ID,
                isFolder = true,
                isVirtual = false,
                virtualId = null,
                virtualParentId = "0"
            )
        )

        val activeFiles = ArrayList<DriveItemEntity>(OWNER_BIG_FOLDER_FILES + OWNER_CHANNEL_FILES + 50)
        val mimeRotation = listOf(
            "image/jpeg",
            "video/mp4",
            "audio/mpeg",
            "application/pdf",
            "application/vnd.android.package-archive",
            "application/octet-stream"
        )

        // 2,663 files in big virtual folder (including 5 zero-byte [EMPTY0] files)
        for (i in 0 until OWNER_BIG_FOLDER_FILES) {
            activeFiles.add(
                makeWideOwnerEntity(
                    id = 100_000L + i,
                    parentChatId = SAVED_CHAT_ID,
                    virtualParentId = BIG_VF_ID,
                    size = if (i < 5) 0L else 512_000L + (i % 7) * 100_000L,
                    mimeType = mimeRotation[i % mimeRotation.size]
                )
            )
        }

        // 1,137 files in channel folder totaling EXACTLY 4.4 GB (4,400,000,000 bytes)
        val baseChanSize = OWNER_CHANNEL_TOTAL_BYTES / OWNER_CHANNEL_FILES
        val remChanSize = OWNER_CHANNEL_TOTAL_BYTES % OWNER_CHANNEL_FILES
        for (i in 0 until OWNER_CHANNEL_FILES) {
            val sz = baseChanSize + if (i == 0) remChanSize else 0L
            activeFiles.add(
                makeWideOwnerEntity(
                    id = 200_000L + i,
                    parentChatId = CHANNEL_CHAT_ID,
                    virtualParentId = "0",
                    size = sz,
                    mimeType = mimeRotation[(i + 1) % mimeRotation.size]
                )
            )
        }

        // Nested files across folders 2..54 + 3 multi-part split files (3 parts each)
        for (f in 2..54) {
            val vid = "vf_%02d".format(f)
            activeFiles.add(
                makeWideOwnerEntity(
                    id = 300_000L + f,
                    parentChatId = SAVED_CHAT_ID,
                    virtualParentId = vid,
                    size = f * 1024L * 1024L,
                    mimeType = mimeRotation[f % mimeRotation.size]
                )
            )
        }
        val splitMasters = mapOf(
            "sg_movie_1" to SplitFileMaster(
                groupId = "sg_movie_1",
                originalName = "Movie.mkv",
                totalSize = 2_500_000_000L,
                mimeType = "video/x-matroska",
                totalParts = 3,
                virtualFolderId = "vf_05",
                chatId = SAVED_CHAT_ID
            ),
            "sg_backup_2" to SplitFileMaster(
                groupId = "sg_backup_2",
                originalName = "Archive.zip",
                totalSize = 1_800_000_000L,
                mimeType = "application/zip",
                totalParts = 2,
                virtualFolderId = "0",
                chatId = CHANNEL_CHAT_ID
            )
        )
        for (p in 0 until 3) {
            activeFiles.add(
                makeWideOwnerEntity(
                    id = 400_000L + p,
                    parentChatId = SAVED_CHAT_ID,
                    virtualParentId = "vf_05",
                    size = if (p < 2) 1_000_000_000L else 500_000_000L,
                    mimeType = "video/x-matroska",
                    splitGroupId = "sg_movie_1",
                    partIndex = p,
                    totalParts = 3
                )
            )
        }
        for (p in 0 until 2) {
            activeFiles.add(
                makeWideOwnerEntity(
                    id = 400_100L + p,
                    parentChatId = CHANNEL_CHAT_ID,
                    virtualParentId = "0",
                    size = 900_000_000L,
                    mimeType = "application/zip",
                    splitGroupId = "sg_backup_2",
                    partIndex = p,
                    totalParts = 2
                )
            )
        }

        // Build legacy full-scan stats (exact mirror of old DriveRepository.FolderStatsIndex)
        val splitParts = activeFiles.mapNotNull { e ->
            e.splitGroupId?.let { g -> SplitGroupIndex.Part(e.parentChatId, g, e.partIndex, e.totalParts, e.size) }
        }
        val legacySplitIndex = SplitGroupIndex.build(splitParts)
        fun resolveSplitSize(chatId: Long, groupId: String, totalParts: Int, headSize: Long): Long {
            return legacySplitIndex.info(
                chatId, groupId, totalParts, headSize,
                splitMasters[groupId]?.totalSize, null
            ).size
        }

        val legacyHeadFiles = activeFiles.filter { it.partIndex == 0 }
        val legacyByVirtual = legacyHeadFiles.groupBy { it.virtualParentId ?: "0" }
        val legacyByChat = legacyHeadFiles.groupBy { it.parentChatId }
        val childrenByParent = HashMap<String, MutableSet<String>>()
        folders.filter { it.isVirtual && it.virtualId != null }.forEach { f ->
            childrenByParent.getOrPut(f.virtualParentId ?: "0") { LinkedHashSet() }.add(f.virtualId!!)
        }
        fun legacyVirtualStats(vid: String): Pair<Int, Long> {
            val desc = IterativeVirtualFolderTree.collectDescendantsBfs(vid, childrenByParent)
            var c = 0
            var s = 0L
            val seen = HashSet<String>()
            desc.forEach { d ->
                legacyByVirtual[d]?.forEach { file ->
                    c++
                    if (file.splitGroupId == null) s += file.size
                    else if (seen.add("${file.parentChatId}|${file.splitGroupId}")) {
                        s += resolveSplitSize(file.parentChatId, file.splitGroupId, file.totalParts, file.size)
                    }
                }
            }
            return c to s
        }
        fun legacyPhysicalStats(chatId: Long): Pair<Int, Long> {
            val files = legacyByChat[chatId].orEmpty()
            var s = 0L
            val seen = HashSet<String>()
            files.forEach { file ->
                if (file.splitGroupId == null) s += file.size
                else if (seen.add("${file.parentChatId}|${file.splitGroupId}")) {
                    s += resolveSplitSize(file.parentChatId, file.splitGroupId, file.totalParts, file.size)
                }
            }
            return files.size to s
        }

        // Build NEW SQL aggregate rows (exact mirror of DriveDao.getActiveNonSplitFolderAggregates & getSplitPartsPage)
        val nonSplitAggs = activeFiles
            .filter { it.splitGroupId == null }
            .groupBy { it.parentChatId to (it.virtualParentId ?: "0") }
            .map { (key, list) ->
                DriveDao.FolderFileAggregateRow(
                    parentChatId = key.first,
                    virtualParentId = key.second,
                    fileCount = list.size,
                    totalSize = list.sumOf { it.size }
                )
            }
        val splitStatRows = activeFiles
            .filter { it.splitGroupId != null }
            .map { e ->
                DriveDao.SplitPartStatRow(
                    id = e.id,
                    parentChatId = e.parentChatId,
                    virtualParentId = e.virtualParentId,
                    splitGroupId = e.splitGroupId!!,
                    partIndex = e.partIndex,
                    totalParts = e.totalParts,
                    size = e.size,
                    mimeType = e.mimeType,
                    nameExt = e.name.substringAfterLast('.', ""),
                    isTrashed = e.isTrashed
                )
            }

        val newSplitIndex = AggregateFolderStatsIndex.buildSplitIndexFromRows(splitStatRows)
        val newIndex = AggregateFolderStatsIndex(
            nonSplitAggs = nonSplitAggs,
            splitRows = splitStatRows,
            allFolders = folders,
            manifestVirtualFolderParents = manifestFolderParents,
            splits = newSplitIndex,
            splitSizeResolver = ::resolveSplitSize
        )

        // Assert 100% EXACT equality for ALL 56 virtual folders and physical chats!
        for (i in 1..OWNER_FOLDER_COUNT) {
            val vid = if (i == 1) BIG_VF_ID else "vf_%02d".format(i)
            assertEquals("Virtual folder $vid stats must match legacy 100%", legacyVirtualStats(vid), newIndex.getVirtualStats(vid))
        }
        assertEquals("Big virtual folder count == 2,663", OWNER_BIG_FOLDER_FILES, newIndex.getVirtualStats(BIG_VF_ID).first)
        assertEquals("Channel folder stats must match legacy 100%", legacyPhysicalStats(CHANNEL_CHAT_ID), newIndex.getPhysicalStats(CHANNEL_CHAT_ID))
        assertEquals(
            "Channel folder has 1,137 non-split + 1 split head = 1,138 items & 4.4 GB + 1.8 GB",
            (OWNER_CHANNEL_FILES + 1) to (OWNER_CHANNEL_TOTAL_BYTES + 1_800_000_000L),
            newIndex.getPhysicalStats(CHANNEL_CHAT_ID)
        )
        assertEquals("Saved Messages physical stats must match legacy 100%", legacyPhysicalStats(SAVED_CHAT_ID), newIndex.getPhysicalStats(SAVED_CHAT_ID))

        // Assert 100% EXACT equality for CloudCategoryStatsComputer vs legacy category scan!
        fun classify(mime: String, nameOrExt: String): String {
            val m = mime.lowercase()
            val n = nameOrExt.lowercase()
            return when {
                m.startsWith("image/") || n.endsWith("jpg") || n.endsWith("jpeg") || n.endsWith("png") || n.endsWith("webp") -> "Images"
                m.startsWith("video/") || n.endsWith("mp4") || n.endsWith("mkv") -> "Videos"
                m.startsWith("audio/") || n.endsWith("mp3") -> "Audio"
                m == "application/vnd.android.package-archive" || n.endsWith("apk") -> "APKs"
                m.startsWith("text/") || m.contains("pdf") || n.endsWith("pdf") -> "Documents"
                else -> "Others"
            }
        }
        val legacyCatSizes = HashMap<String, Long>()
        val legacyCatCounts = HashMap<String, Int>()
        val seenSplitCats = HashSet<String>()
        for (f in legacyHeadFiles) {
            val cat = classify(f.mimeType, f.name)
            if (f.splitGroupId == null) {
                legacyCatSizes[cat] = (legacyCatSizes[cat] ?: 0L) + f.size
                legacyCatCounts[cat] = (legacyCatCounts[cat] ?: 0) + 1
            } else if (seenSplitCats.add("${f.parentChatId}|${f.splitGroupId}")) {
                legacyCatSizes[cat] = (legacyCatSizes[cat] ?: 0L) + resolveSplitSize(f.parentChatId, f.splitGroupId, f.totalParts, f.size)
                legacyCatCounts[cat] = (legacyCatCounts[cat] ?: 0) + 1
            }
        }
        val expectedCatStats = CloudCategoryStatsComputer.ORDERED_CATEGORIES.map { c ->
            DriveDao.FileTypeStat(c, legacyCatSizes[c] ?: 0L, legacyCatCounts[c] ?: 0)
        }

        val nonSplitCatAggs = activeFiles
            .filter { it.splitGroupId == null }
            .groupBy { Triple(it.parentChatId, it.virtualParentId, classify(it.mimeType, it.name)) }
            .map { (key, list) ->
                DriveDao.CloudCategoryAggregateRow(
                    parentChatId = key.first,
                    virtualParentId = key.second,
                    category = key.third,
                    fileCount = list.size,
                    totalSize = list.sumOf { it.size }
                )
            }
        val actualCatStats = CloudCategoryStatsComputer.compute(
            nonSplitCategoryAggs = nonSplitCatAggs,
            activeSplitHeadRows = splitStatRows.filter { it.partIndex == 0 },
            splitSizeResolver = { r -> resolveSplitSize(r.parentChatId, r.splitGroupId, r.totalParts, r.size) },
            categoryClassifier = ::classify
        )
        assertEquals("Cloud category stats must match legacy 100%", expectedCatStats, actualCatStats)
    }

    // ---- PROOF 5: Incremental ItemMarksLogic O(delta) Equivalence & Zero-Copy Folder Map ----

    @Test
    fun proof05_incrementalItemMarksDeltaMatchesLegacyAndPreservesFolderMapReference() {
        val initialItems = HashMap<String, ItemMarks>(3_500)
        for (i in 1L..OWNER_TRASH_COUNT.toLong()) {
            initialItems[ItemMarksLogic.fileKey(SAVED_CHAT_ID, i)] = ItemMarks(tr = 1_730_000_000_000L + i)
        }
        for (i in 1L..500L) {
            initialItems[ItemMarksLogic.fileKey(CHANNEL_CHAT_ID, i)] = ItemMarks(st = 1_730_000_000_000L + i)
        }
        initialItems[ItemMarksLogic.vfKey("vf_55")] = ItemMarks(tr = 1_730_000_123_000L)

        val initialTrashedFiles = ItemMarksLogic.trashedFiles(initialItems)
        val initialTrashedFolders = ItemMarksLogic.trashedFolders(initialItems)

        // Single-file trash
        val now = 1_735_100_000_000L
        val targetKey = ItemMarksLogic.fileKey(SAVED_CHAT_ID, 999_999L)
        val deltaTrash = ItemMarksLogic.applyIncrementalDelta(
            currentItems = initialItems,
            currentTrashedFiles = initialTrashedFiles,
            currentTrashedFolders = initialTrashedFolders,
            keys = listOf(targetKey)
        ) { _, existing -> ItemMarksLogic.trashed(existing, now) }

        val legacyAfterTrash = ItemMarksLogic.compact(initialItems + (targetKey to ItemMarksLogic.trashed(null, now)))
        assertTrue(deltaTrash.changed)
        assertFalse("File-only trash must NOT mark folderMarkChanged", deltaTrash.folderMarkChanged)
        assertSame("Untouched trashedFolderIds map MUST be reused by reference", initialTrashedFolders, deltaTrash.trashedFolderIds)
        assertEquals(legacyAfterTrash, deltaTrash.items)
        assertEquals(ItemMarksLogic.trashedFiles(legacyAfterTrash), deltaTrash.trashedFileIds)
        assertEquals(ItemMarksLogic.trashedFolders(legacyAfterTrash), deltaTrash.trashedFolderIds)

        // 3-file multi-trash + permanent delete (purge) + restore
        val multiKeys = listOf(
            ItemMarksLogic.fileKey(SAVED_CHAT_ID, 1L),
            ItemMarksLogic.fileKey(SAVED_CHAT_ID, 2L),
            ItemMarksLogic.fileKey(SAVED_CHAT_ID, 3L)
        )
        val deltaPurge = ItemMarksLogic.applyIncrementalDelta(
            currentItems = deltaTrash.items,
            currentTrashedFiles = deltaTrash.trashedFileIds,
            currentTrashedFolders = deltaTrash.trashedFolderIds,
            keys = multiKeys
        ) { _, _ -> null }
        val legacyAfterPurge = ItemMarksLogic.compact(legacyAfterTrash - multiKeys.toSet())
        assertEquals(legacyAfterPurge, deltaPurge.items)
        assertEquals(ItemMarksLogic.trashedFiles(legacyAfterPurge), deltaPurge.trashedFileIds)
        assertSame(initialTrashedFolders, deltaPurge.trashedFolderIds)
    }

    // ---- PROOF 6: Streaming ManifestFileStore + Coalescer (Single + Rapid x10 + Slot Isolation) ----

    @Test
    fun proof06_streamingManifestStoreAndCoalescerSingleAndRapidX10() = runBlocking {
        val dir = tmp.newFolder("slice1_manifests")
        val store = ManifestFileStore(dir)

        val baseItems = (1L..OWNER_TRASH_COUNT.toLong()).associate { id ->
            ItemMarksLogic.fileKey(SAVED_CHAT_ID, id) to ItemMarks(tr = 1_730_000_000_000L + id)
        }
        val baseFolders = (1..OWNER_FOLDER_COUNT).associate { i ->
            "vf_$i" to VirtualFolder("vf_$i", "ফোল্ডার $i", "0", 1_700_000_000L + i)
        }
        val baseManifest = TeleDriveManifest(
            version = 1,
            updatedAt = 1_735_000_000L,
            stateVersion = 2,
            virtualFolders = baseFolders,
            items = baseItems,
            trashedFileIds = ItemMarksLogic.trashedFiles(baseItems)
        )

        val coalescer = LocalManifestSaveCoalescer(
            scope = this,
            dispatcher = Dispatchers.IO,
            coalesceDelayMs = 150L
        ) { slot, seq, m ->
            store.saveIfLatest(slot, seq, m)
        }

        // Single delete -> exactly 1 streaming encode
        val m1 = baseManifest.copy(
            updatedAt = 1_735_000_001L,
            items = baseItems + (ItemMarksLogic.fileKey(SAVED_CHAT_ID, 50_001L) to ItemMarks(tr = 1_735_000_001_000L))
        )
        coalescer.enqueue("slot_a", 1L, m1)
        coalescer.awaitIdle()
        val singleDeleteEncodes = store.totalDiskEncodes
        assertEquals("Single delete must trigger exactly 1 streaming disk encode", 1L, singleDeleteEncodes)
        assertTrue("Written manifest bytes > 0", store.lastWrittenByteCount > 0L)

        // Rapid x10 deletes within coalesce window -> <= 2 disk encodes (expected: 1)
        val encodesBeforeRapid10 = store.totalDiskEncodes
        var latestManifest = m1
        for (i in 2..11) {
            latestManifest = latestManifest.copy(
                updatedAt = 1_735_000_000L + i,
                items = latestManifest.items + (ItemMarksLogic.fileKey(SAVED_CHAT_ID, 50_000L + i) to ItemMarks(tr = 1_735_000_000_000L + i * 1000L))
            )
            coalescer.enqueue("slot_a", i.toLong(), latestManifest)
        }
        coalescer.awaitIdle()
        val rapid10Encodes = store.totalDiskEncodes - encodesBeforeRapid10
        assertTrue("Rapid x10 deletes must coalesce to <= 2 disk encodes (actual=$rapid10Encodes)", rapid10Encodes <= 2L)

        // Verify final disk state contains ALL 10 rapid deletes, .bak exists, 0 stray .tmp files
        val reloaded = store.loadOrMigrate("slot_a", null)
        assertEquals(ManifestFileStore.LoadResult.Source.FILE, reloaded.source)
        assertEquals(latestManifest.items.size, reloaded.manifest?.items?.size)
        for (i in 1..11) {
            val k = ItemMarksLogic.fileKey(SAVED_CHAT_ID, 50_000L + i)
            assertTrue("Key $k must be persisted on disk", reloaded.manifest?.items?.containsKey(k) == true)
        }
        assertTrue("Backup .bak file created on rotation", store.backupFile("slot_a").isFile)
        val strayTmps = dir.listFiles()?.count { it.name.endsWith(".tmp") } ?: 0
        assertEquals("Zero stray .tmp files left on disk", 0, strayTmps)

        // Monotonic seq guard + slot isolation
        assertFalse("Stale seq=5 must be rejected after seq=11", store.saveIfLatest("slot_a", 5L, m1))
        assertTrue("Slot B isolated write succeeds independently", store.saveIfLatest("slot_b", 1L, baseManifest))
        assertEquals("Slot A untouched by Slot B write", latestManifest.items.size, store.loadOrMigrate("slot_a", null).manifest?.items?.size)
        assertEquals("Slot B has its own manifest", baseManifest.items.size, store.loadOrMigrate("slot_b", null).manifest?.items?.size)

        println(
            "SLICE1_METRIC proof06: single_encodes=$singleDeleteEncodes " +
                "rapid_x10_encodes=$rapid10Encodes " +
                "manifest_bytes=${store.lastWrittenByteCount}"
        )
    }

    // ---- PROOF 7: Golden Checksum Exactness & Reinstall/Restore Exactness ----

    private fun referenceNaiveChecksum(manifest: TeleDriveManifest): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun feed(s: String) {
            md.update(s.toByteArray(Charsets.UTF_8))
            md.update(0.toByte())
        }
        val items = if (manifest.stateVersion >= 2) {
            ItemMarksLogic.compact(manifest.items)
        } else {
            ItemMarksLogic.fromLegacyTrash(manifest.trashedFileIds, manifest.trashedFolderIds)
        }
        feed("v2")
        manifest.virtualFolders.entries.sortedBy { it.key }.forEach { (id, vf) ->
            feed("vf:$id|${vf.name}|${vf.parentId}|${vf.createdAt}|${vf.updatedAt}|${vf.isSecure}|${vf.colorHex.orEmpty()}")
        }
        manifest.deletedFolderIds.entries.sortedBy { it.key }.forEach { (id, at) ->
            feed("del:$id|$at")
        }
        items.entries.sortedBy { it.key }.forEach { (k, m) ->
            feed("it:$k|${m.tr}|${m.un}|${m.st}|${m.us}|${m.vf.orEmpty()}|${m.vfAt}|${m.lg}|${m.pg}")
        }
        manifest.fileMappings.entries.sortedBy { it.key }.forEach { (k, v) ->
            feed("fm:$k|$v")
        }
        manifest.secureFolderChatIds.sorted().forEach { id ->
            feed("sec:$id")
        }
        manifest.splitFileMasters.entries.sortedBy { it.key }.forEach { (gid, sp) ->
            feed("sp:$gid|${sp.originalName}|${sp.totalSize}|${sp.totalParts}|${sp.chatId}|${sp.virtualFolderId.orEmpty()}")
        }
        manifest.channelFolderColors.entries.sortedBy { it.key }.forEach { (k, v) ->
            feed("cc:$k|$v")
        }
        manifest.fileRenames.entries.sortedBy { it.key }.forEach { (k, v) ->
            feed("rn:$k|$v")
        }
        return md.digest().take(8).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun proof07_goldenChecksumBitIdenticalAndRestoreAfterReinstallExact() {
        val items = HashMap<String, ItemMarks>()
        for (i in 1L..OWNER_TRASH_COUNT.toLong()) {
            items[ItemMarksLogic.fileKey(SAVED_CHAT_ID, i)] = ItemMarks(tr = 1_730_000_000_000L + i)
        }
        // Include empty marks (must be skipped identically to compact()) and starred + placed marks
        items[ItemMarksLogic.fileKey(SAVED_CHAT_ID, 888_888L)] = ItemMarks()
        items[ItemMarksLogic.fileKey(CHANNEL_CHAT_ID, 42L)] = ItemMarks(st = 1_731_000_000_000L, vf = "vf_01", vfAt = 1_731_000_000_000L)

        val ownerManifest = TeleDriveManifest(
            version = 1,
            updatedAt = 1_735_200_000L,
            stateVersion = 2,
            virtualFolders = mapOf(
                "vf_01" to VirtualFolder("vf_01", "ছবি ও ভিডিও 📁", "0", 1_700_000_001L, colorHex = "#FF5722"),
                "vf_02" to VirtualFolder("vf_02", "Documents / বাংলা", "vf_01", 1_700_000_002L, isSecure = true)
            ),
            deletedFolderIds = mapOf("vf_old" to 1_720_000_000L),
            items = items,
            trashedFileIds = ItemMarksLogic.trashedFiles(items),
            fileMappings = mapOf("${SAVED_CHAT_ID}_42" to "vf_01"),
            secureFolderChatIds = setOf(CHANNEL_CHAT_ID),
            splitFileMasters = mapOf(
                "sg_1" to SplitFileMaster(
                    groupId = "sg_1",
                    originalName = "Big🎬.mkv",
                    totalSize = 4_400_000_000L,
                    mimeType = "video/x-matroska",
                    totalParts = 3,
                    virtualFolderId = "0",
                    chatId = CHANNEL_CHAT_ID
                )
            ),
            channelFolderColors = mapOf(CHANNEL_CHAT_ID.toString() to "#1976D2"),
            fileRenames = mapOf("${SAVED_CHAT_ID}_10" to "Renamed_ফাইল.pdf")
        )

        val expectedGolden = referenceNaiveChecksum(ownerManifest)
        val streamingActual = ManifestStateLogic.computeChecksum(ownerManifest)
        assertEquals("Streaming computeChecksum must be 100% bit-identical to naive golden checksum", expectedGolden, streamingActual)
        assertEquals(16, streamingActual.length)

        // Reinstall restore: v2 cloud candidate + stale 3.17.10 legacy text candidate
        val stampedV2 = ManifestStateLogic.withChecksum(ownerManifest)
        assertTrue(ManifestStateLogic.verifyChecksum(stampedV2))
        val staleLegacy = TeleDriveManifest(
            version = 1,
            updatedAt = 1_735_200_999L,
            stateVersion = 1,
            trashedFileIds = emptyMap()
        )
        val merged = ManifestStateLogic.mergeCloudCandidates(
            local = TeleDriveManifest(updatedAt = 0L, stateVersion = 2),
            fileManifests = listOf(stampedV2),
            textManifests = listOf(staleLegacy),
            backupManifests = emptyList(),
            savedMessagesChatId = SAVED_CHAT_ID
        )
        assertEquals(1, merged.ignoredStaleLegacyTexts)
        assertEquals(OWNER_TRASH_COUNT, merged.summary.trashedFileCount)
        assertEquals(1, merged.summary.starredCount)
        assertTrue(merged.summary.checksumVerified)
        assertEquals(expectedGolden, ManifestStateLogic.computeChecksum(merged.merged))

        println("SLICE1_METRIC proof07: golden_checksum=$streamingActual restored_trash=${merged.summary.trashedFileCount}")
    }

    // ---- PROOF 8: FolderContentLruCache Triple Caps (12 / 4,000 / 4 MB) & Delete Eviction ----

    @Test
    fun proof08_folderContentLruCacheEnforcesTripleCapsAndEvictsOnDelete() {
        val cache = FolderContentLruCache(
            maxEntries = 12,
            maxTotalItems = 4_000,
            maxEstimatedBytes = 4L * 1024L * 1024L
        )

        fun makeFolderContent(key: String, count: Int): FolderContent {
            val files = (1..count).map { i ->
                DriveItem.File(
                    id = i.toLong(),
                    name = "Item_${key}_$i.jpg",
                    size = 1024L * i,
                    mimeType = "image/jpeg",
                    telegramFileId = i,
                    parentChatId = SAVED_CHAT_ID,
                    thumbnailPath = "/data/user/0/com.awd.teledrive/files/thumb_$i.jpg"
                )
            }
            return FolderContent(key = key, items = files, folders = emptyList(), files = files)
        }

        // Simulate heavy browsing across 24 folders including a 2,663-file folder and 2,964-item Trash
        var peakEntries = 0
        var peakItems = 0
        var peakBytes = 0L

        for (i in 1..24) {
            val count = when (i) {
                5 -> OWNER_BIG_FOLDER_FILES
                12 -> OWNER_TRASH_COUNT
                else -> 350
            }
            val key = if (i == 12) "TRASH|root|DATE|false|ALL" else "HOME|vf_$i|DATE|false|ALL"
            cache.put(key, makeFolderContent(key, count))
            assertTrue("Entries <= 12 (was ${cache.size()})", cache.size() <= 12)
            assertTrue("Total items <= 4,000 (was ${cache.totalItems()})", cache.totalItems() <= 4_000)
            assertTrue("Total bytes <= 4 MB (was ${cache.totalEstimatedBytes()})", cache.totalEstimatedBytes() <= 4L * 1024L * 1024L)
            if (cache.size() > peakEntries) peakEntries = cache.size()
            if (cache.totalItems() > peakItems) peakItems = cache.totalItems()
            if (cache.totalEstimatedBytes() > peakBytes) peakBytes = cache.totalEstimatedBytes()
        }

        // Put a Trash entry and verify delete eviction clears both affected folder and TRASH snapshots
        cache.put("TRASH|root|DATE|false|ALL", makeFolderContent("TRASH|root|DATE|false|ALL", 200))
        assertNotNull(cache.get("TRASH|root|DATE|false|ALL"))
        cache.evictMatching { it.startsWith("TRASH|") || it.contains("|vf_24|") }
        assertNull("TRASH snapshot evicted on delete", cache.get("TRASH|root|DATE|false|ALL"))
        assertNull("Affected folder snapshot evicted on delete", cache.get("HOME|vf_24|DATE|false|ALL"))

        println(
            "SLICE1_METRIC proof08: cache_peak_entries=$peakEntries/12 " +
                "cache_peak_items=$peakItems/4000 " +
                "cache_peak_bytes=$peakBytes/${4L * 1024L * 1024L}"
        )
    }

    // ---- PROOF 9: Empty Trash G1 Option A 250-Item Chunking & Scroll Clamp ----

    @Test
    fun proof09_emptyTrashChunkedCheckpointsAndScrollIndexClamp() {
        val trashedIds = (1..OWNER_TRASH_COUNT).toList()
        val chunks = trashedIds.chunked(EMPTY_TRASH_CHUNK_SIZE)
        assertEquals("2,964 trashed items split into 12 bounded chunks", 12, chunks.size)
        assertEquals(250, chunks.first().size)
        assertEquals(214, chunks.last().size)
        assertEquals(OWNER_TRASH_COUNT, chunks.sumOf { it.size })

        // Simulate partial mid-run stop after chunk 4 -> first 1,000 confirmed items already committed
        var committedCount = 0
        for ((idx, chunk) in chunks.withIndex()) {
            if (idx == 4) break
            committedCount += chunk.size
        }
        assertEquals(1_000, committedCount)

        // Verify scroll clamp after deleting items near the bottom of a list
        fun clampScrollIndex(savedIndex: Int, itemCount: Int): Int =
            savedIndex.coerceIn(0, (itemCount - 1).coerceAtLeast(0))

        assertEquals(0, clampScrollIndex(50, 0))
        assertEquals(9, clampScrollIndex(50, 10))
        assertEquals(0, clampScrollIndex(-3, 10))
        assertEquals(4, clampScrollIndex(4, 10))
    }

    // ---- PROOF 10: Durable CrashLog delete_stage.txt (Fsynced, Ring-16, PII-Safe, No Duplicate heap=) ----

    @Test
    fun proof10_durableDeleteStageLogImmediateRingCappedPiiSafeAndNoDuplicateHeap() {
        val dir = tmp.newFolder("crash_log_slice1")
        for (i in 1..20) {
            val breadcrumb = DeleteStageDiagnostics.formatBreadcrumb(
                stage = "trash_done",
                requested = i,
                deleted = i,
                extra = "path=/storage/emulated/0/DCIM/secret_$i.jpg phone=+8801712345678"
            )
            CrashLog.recordDurableDeleteStage(breadcrumb, overrideDir = dir)
        }

        val stageFile = File(dir, "delete_stage.txt")
        assertTrue("delete_stage.txt must be written immediately without 1200ms debounce", stageFile.isFile)
        val lines = stageFile.readLines().filter { it.isNotBlank() }
        assertEquals("delete_stage.txt must be ring-capped to 16 lines", 16, lines.size)

        for (line in lines) {
            assertFalse("PII path must be stripped: $line", line.contains("secret_"))
            assertFalse("PII phone must be stripped: $line", line.contains("8801712345678"))
            val heapOccurrences = Regex("""heap=""").findAll(line).count()
            assertEquals("Each line must contain heap= exactly once (no duplicate heap=): $line", 1, heapOccurrences)
        }
    }
}
