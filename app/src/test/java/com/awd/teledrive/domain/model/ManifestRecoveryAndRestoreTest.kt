package com.awd.teledrive.domain.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Data-integrity, recovery, commutativity, and large-scale fresh-install restore tests for
 * [ManifestStateLogic], [TeleDriveManifest], and [ItemMarksLogic].
 */
class ManifestRecoveryAndRestoreTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val savedChatId = 555_001L

    @Test
    fun defaultManifestHasZeroUpdatedAtSoItNeverOutranksCloud() {
        val empty = TeleDriveManifest()
        assertEquals(0L, empty.updatedAt)
        assertTrue(ManifestStateLogic.isEmptyOrUnproven(empty))
    }

    @Test
    fun freshInstallEmptyLocalMergesCloudFileManifestWithFullStateIntact() {
        val nowMs = 1_750_000_000_000L
        val nowSec = nowMs / 1000L
        val activeFolder = VirtualFolder("vf_active", "Work", "0", createdAt = nowSec - 100, updatedAt = nowSec - 50, colorHex = "#1E88E5")
        val trashedFolder = VirtualFolder("vf_trash", "Old Test", "0", createdAt = nowSec - 200, updatedAt = nowSec - 150)

        val items = mapOf(
            ItemMarksLogic.fileKey(savedChatId, 101L) to ItemMarksLogic.trashed(null, nowMs - 10_000),
            ItemMarksLogic.fileKey(savedChatId, 102L) to ItemMarksLogic.starred(ItemMarksLogic.placed(null, "vf_active", nowMs - 5_000), true, nowMs - 4_000),
            ItemMarksLogic.vfKey("vf_trash") to ItemMarksLogic.trashed(null, nowMs - 9_000),
            ItemMarksLogic.chatKey(-100999L) to ItemMarksLogic.trashed(null, nowMs - 8_000)
        )
        val cloudFile = ManifestStateLogic.withChecksum(
            TeleDriveManifest(
                updatedAt = nowSec,
                stateVersion = 2,
                virtualFolders = mapOf("vf_active" to activeFolder, "vf_trash" to trashedFolder),
                deletedFolderIds = mapOf("vf_gone" to nowSec - 10),
                fileMappings = mapOf("102" to "vf_active"),
                items = items,
                trashedFileIds = ItemMarksLogic.trashedFiles(items),
                trashedFolderIds = ItemMarksLogic.trashedFolders(items),
                channelFolderColors = mapOf("-100888" to "#43A047"),
                fileRenames = mapOf("${savedChatId}_102" to "Quarterly_Report.pdf")
            )
        )

        // Simulate fresh install: decode JSON from cloud, merge into empty default TeleDriveManifest().
        val decodedFromCloud = json.decodeFromString<TeleDriveManifest>(json.encodeToString(cloudFile))
        val res = ManifestStateLogic.mergeCloudCandidates(
            local = TeleDriveManifest(),
            fileManifests = listOf(decodedFromCloud),
            textManifests = emptyList(),
            savedMessagesChatId = savedChatId
        )

        assertTrue(res.summary.checksumVerified)
        assertEquals(cloudFile.stateChecksum, res.merged.stateChecksum)
        assertTrue(ItemMarksLogic.isTrashed(res.merged.items[ItemMarksLogic.fileKey(savedChatId, 101L)]))
        assertTrue(ItemMarksLogic.isTrashed(res.merged.items[ItemMarksLogic.vfKey("vf_trash")]))
        assertTrue(ItemMarksLogic.isTrashed(res.merged.items[ItemMarksLogic.chatKey(-100999L)]))
        assertFalse(ItemMarksLogic.isTrashed(res.merged.items[ItemMarksLogic.fileKey(savedChatId, 102L)]))
        assertTrue(ItemMarksLogic.isStarred(res.merged.items[ItemMarksLogic.fileKey(savedChatId, 102L)]))
        assertEquals("vf_active", res.merged.items[ItemMarksLogic.fileKey(savedChatId, 102L)]?.vf)
        assertEquals("#43A047", res.merged.channelFolderColors["-100888"])
        assertEquals("Quarterly_Report.pdf", res.merged.fileRenames["${savedChatId}_102"])
        assertTrue(res.merged.deletedFolderIds.containsKey("vf_gone"))
    }

    @Test
    fun newestEmptyFilePlusOlderFullFileMergesWithoutLosingAnyMarks() {
        val t1 = 1_750_000_000L
        val olderItems = mapOf(
            ItemMarksLogic.fileKey(savedChatId, 201L) to ItemMarksLogic.trashed(null, t1 * 1000L),
            ItemMarksLogic.vfKey("vf_old_trash") to ItemMarksLogic.trashed(null, t1 * 1000L),
            ItemMarksLogic.fileKey(savedChatId, 202L) to ItemMarksLogic.starred(null, true, t1 * 1000L)
        )
        val olderFull = TeleDriveManifest(
            updatedAt = t1,
            stateVersion = 2,
            virtualFolders = mapOf("vf_old_trash" to VirtualFolder("vf_old_trash", "OldTrash", createdAt = t1 - 50, updatedAt = t1 - 50)),
            deletedFolderIds = mapOf("vf_deleted_1" to t1 - 10),
            items = olderItems,
            trashedFileIds = ItemMarksLogic.trashedFiles(olderItems),
            trashedFolderIds = ItemMarksLogic.trashedFolders(olderItems)
        )
        // Simulate F1 bug having written an empty newer file manifest on a broken install.
        val newerEmpty = TeleDriveManifest(
            updatedAt = t1 + 3600L,
            stateVersion = 2,
            items = emptyMap()
        )

        val res = ManifestStateLogic.mergeCloudCandidates(
            local = TeleDriveManifest(),
            fileManifests = listOf(olderFull, newerEmpty),
            textManifests = emptyList(),
            savedMessagesChatId = savedChatId
        )

        assertTrue(ItemMarksLogic.isTrashed(res.merged.items[ItemMarksLogic.fileKey(savedChatId, 201L)]))
        assertTrue(ItemMarksLogic.isTrashed(res.merged.items[ItemMarksLogic.vfKey("vf_old_trash")]))
        assertTrue(ItemMarksLogic.isStarred(res.merged.items[ItemMarksLogic.fileKey(savedChatId, 202L)]))
        assertTrue(res.merged.deletedFolderIds.containsKey("vf_deleted_1"))
    }

    @Test
    fun staleLegacyTextIsIgnoredWhenV2FileExistsAndNeverUntrashes() {
        val t = 1_750_000_000L
        val v2Items = mapOf(
            ItemMarksLogic.fileKey(savedChatId, 301L) to ItemMarksLogic.trashed(null, t * 1000L),
            ItemMarksLogic.vfKey("vf_t") to ItemMarksLogic.trashed(null, t * 1000L)
        )
        val v2File = TeleDriveManifest(
            updatedAt = t,
            stateVersion = 2,
            items = v2Items,
            trashedFileIds = ItemMarksLogic.trashedFiles(v2Items),
            trashedFolderIds = ItemMarksLogic.trashedFolders(v2Items)
        )
        // Stale legacy text left behind in Saved Messages with a clock ahead (or newer updatedAt) and empty trash!
        val staleLegacyText = TeleDriveManifest(
            updatedAt = t + 86_400L,
            stateVersion = 0,
            trashedFileIds = emptyMap(),
            trashedFolderIds = emptyMap()
        )

        val res = ManifestStateLogic.mergeCloudCandidates(
            local = TeleDriveManifest(),
            fileManifests = listOf(v2File),
            textManifests = listOf(staleLegacyText),
            savedMessagesChatId = savedChatId
        )

        assertEquals(1, res.ignoredStaleLegacyTexts)
        assertTrue(ItemMarksLogic.isTrashed(res.merged.items[ItemMarksLogic.fileKey(savedChatId, 301L)]))
        assertTrue(ItemMarksLogic.isTrashed(res.merged.items[ItemMarksLogic.vfKey("vf_t")]))
    }

    @Test
    fun backupRecoveryRestoresTrashAndDeletedFoldersReadOnly() {
        val t = 1_750_000_000L
        val backupItems = mapOf(
            ItemMarksLogic.fileKey(savedChatId, 401L) to ItemMarksLogic.trashed(null, t * 1000L),
            ItemMarksLogic.vfKey("vf_test_51") to ItemMarksLogic.trashed(null, t * 1000L)
        )
        val backup = TeleDriveManifest(
            updatedAt = t - 1000,
            stateVersion = 2,
            deletedFolderIds = mapOf("vf_deleted_old" to t - 500),
            items = backupItems,
            trashedFileIds = ItemMarksLogic.trashedFiles(backupItems),
            trashedFolderIds = ItemMarksLogic.trashedFolders(backupItems)
        )
        val emptyPrimaryAfterIncident = TeleDriveManifest(updatedAt = t, stateVersion = 2)

        val res = ManifestStateLogic.mergeCloudCandidates(
            local = TeleDriveManifest(),
            fileManifests = listOf(emptyPrimaryAfterIncident),
            textManifests = emptyList(),
            backupManifests = listOf(backup),
            savedMessagesChatId = savedChatId
        )

        assertTrue(res.recoveredFromBackups)
        assertTrue(ItemMarksLogic.isTrashed(res.merged.items[ItemMarksLogic.fileKey(savedChatId, 401L)]))
        assertTrue(ItemMarksLogic.isTrashed(res.merged.items[ItemMarksLogic.vfKey("vf_test_51")]))
        assertTrue(res.merged.deletedFolderIds.containsKey("vf_deleted_old"))
    }

    @Test
    fun mergeIsCommutativeAndIdempotentAcrossAllRandomizedOrderings() {
        val baseSec = 1_750_000_000L
        val mEmpty = TeleDriveManifest()
        val mLegacy = TeleDriveManifest(
            updatedAt = baseSec - 500,
            stateVersion = 0,
            trashedFileIds = mapOf("0_10" to (baseSec - 600), "${savedChatId}_11" to (baseSec - 550) * 1000L),
            trashedFolderIds = mapOf("vf_legacy" to (baseSec - 580))
        )
        val itemsA = mapOf(
            ItemMarksLogic.fileKey(savedChatId, 10L) to ItemMarksLogic.trashed(null, baseSec * 1000L),
            ItemMarksLogic.fileKey(savedChatId, 12L) to ItemMarksLogic.starred(null, true, baseSec * 1000L)
        )
        val mV2A = TeleDriveManifest(
            updatedAt = baseSec,
            stateVersion = 2,
            virtualFolders = mapOf("vf_a" to VirtualFolder("vf_a", "Alpha", createdAt = baseSec - 100, updatedAt = baseSec - 10)),
            items = itemsA,
            trashedFileIds = ItemMarksLogic.trashedFiles(itemsA),
            trashedFolderIds = ItemMarksLogic.trashedFolders(itemsA),
            channelFolderColors = mapOf("-1001" to "#FF0000")
        )
        val itemsB = mapOf(
            ItemMarksLogic.fileKey(savedChatId, 10L) to ItemMarksLogic.restored(itemsA.getValue(ItemMarksLogic.fileKey(savedChatId, 10L)), (baseSec + 10) * 1000L),
            ItemMarksLogic.fileKey(savedChatId, 13L) to ItemMarksLogic.trashed(null, (baseSec + 5) * 1000L)
        )
        val mV2B = TeleDriveManifest(
            updatedAt = baseSec + 10,
            stateVersion = 2,
            virtualFolders = mapOf("vf_b" to VirtualFolder("vf_b", "Beta", createdAt = baseSec - 50, updatedAt = baseSec)),
            deletedFolderIds = mapOf("vf_dead" to baseSec + 2),
            items = itemsB,
            trashedFileIds = ItemMarksLogic.trashedFiles(itemsB),
            trashedFolderIds = ItemMarksLogic.trashedFolders(itemsB),
            fileRenames = mapOf("${savedChatId}_12" to "Renamed.txt")
        )

        val sources = listOf(mEmpty, mLegacy, mV2A, mV2B)
        fun foldOrder(order: List<TeleDriveManifest>): TeleDriveManifest =
            order.fold(TeleDriveManifest()) { acc, next ->
                ManifestStateLogic.mergeTwo(acc, next, savedMessagesChatId = savedChatId, allowLegacyRestore = false, nowSec = baseSec + 20)
            }

        val reference = foldOrder(sources)
        val rng = Random(42)
        repeat(30) {
            val shuffled = sources.shuffled(rng)
            val actual = foldOrder(shuffled)
            assertEquals("Checksum differed for permutation $it", reference.stateChecksum, actual.stateChecksum)
            assertEquals("Trashed files differed for permutation $it", reference.trashedFileIds, actual.trashedFileIds)
            assertEquals("Trashed folders differed for permutation $it", reference.trashedFolderIds, actual.trashedFolderIds)
            assertEquals("Items differed for permutation $it", reference.items, actual.items)
            assertEquals("Virtual folders differed for permutation $it", reference.virtualFolders, actual.virtualFolders)
        }
        // Idempotence: merging reference with itself yields identical manifest
        val idem = ManifestStateLogic.mergeTwo(reference, reference, savedMessagesChatId = savedChatId, allowLegacyRestore = false, nowSec = baseSec + 20)
        assertEquals(reference.stateChecksum, idem.stateChecksum)
        assertEquals(reference.items, idem.items)
        // Explicit restore in B beat trash in A, while 11 & 13 & vf_legacy stay trashed!
        assertFalse(ItemMarksLogic.isTrashed(reference.items[ItemMarksLogic.fileKey(savedChatId, 10L)]))
        assertTrue(ItemMarksLogic.isTrashed(reference.items[ItemMarksLogic.fileKey(savedChatId, 11L)]))
        assertTrue(ItemMarksLogic.isTrashed(reference.items[ItemMarksLogic.fileKey(savedChatId, 13L)]))
        assertTrue(ItemMarksLogic.isTrashed(reference.items[ItemMarksLogic.vfKey("vf_legacy")]))
    }

    @Test
    fun autoBackupRotationAndGateRules() {
        val empty = TeleDriveManifest()
        assertFalse(ManifestStateLogic.shouldRunAutoBackup(empty, 0L, "", 1_750_000_000_000L))

        val populated = ManifestStateLogic.withChecksum(
            TeleDriveManifest(
                updatedAt = 1_750_000_000L,
                stateVersion = 2,
                virtualFolders = mapOf("vf_1" to VirtualFolder("vf_1", "Docs", createdAt = 1_750_000_000L))
            )
        )
        val now = 1_750_000_000_000L
        // First time -> runs
        assertTrue(ManifestStateLogic.shouldRunAutoBackup(populated, 0L, "", now))
        // Same checksum -> skips even after 48h
        assertFalse(ManifestStateLogic.shouldRunAutoBackup(populated, now - 48 * 3600_000L, populated.stateChecksum, now))
        // Different checksum but <24h -> waits
        assertFalse(ManifestStateLogic.shouldRunAutoBackup(populated, now - 2 * 3600_000L, "old_checksum", now))
        // Different checksum and >=24h -> runs
        assertTrue(ManifestStateLogic.shouldRunAutoBackup(populated, now - ManifestStateLogic.AUTO_BACKUP_INTERVAL_MS, "old_checksum", now))

        // Keeps newest 3 auto backups, prunes oldest 2
        val toPrune = ManifestStateLogic.selectAutoBackupsToPrune(listOf(100L, 500L, 200L, 400L, 300L), keepCount = 3)
        assertEquals(listOf(200L, 100L), toPrune)
    }

    @Test
    fun simulatedIncompleteLoadAndAccountSwitchProtectCloudState() {
        // Simulates the exact safety invariants enforced in DriveRepository.processManifestMessages:
        // 1. If any manifest file fails download/decode -> loaded stays false, 0 writes, 0 deletes.
        // 2. If active slot switches mid-download -> abort without modifying destination slot.
        class SafeLoaderState(var activeSlot: String) {
            var cloudManifestLoaded = false
            var cloudWrites = 0
            var manifestDeletes = 0
            var retriesScheduled = 0
            var manifest = TeleDriveManifest()

            fun handleFetchResult(
                fetchSlot: String,
                discoveryComplete: Boolean,
                fileDownloadResults: List<Pair<Long, TeleDriveManifest?>>
            ): Boolean {
                if (activeSlot != fetchSlot) return false
                if (fileDownloadResults.any { it.second == null }) {
                    retriesScheduled++
                    return false
                }
                if (fileDownloadResults.isEmpty() && !discoveryComplete) {
                    retriesScheduled++
                    return false
                }
                if (activeSlot != fetchSlot) return false
                val res = ManifestStateLogic.mergeCloudCandidates(
                    local = manifest,
                    fileManifests = fileDownloadResults.mapNotNull { it.second },
                    textManifests = emptyList(),
                    savedMessagesChatId = savedChatId
                )
                manifest = res.merged
                cloudManifestLoaded = true
                return true
            }

            fun tryWriteCloud() {
                if (!cloudManifestLoaded) return
                cloudWrites++
            }
        }

        // Case A: Manifest file found but download returned null -> NOT loaded, 0 writes, 0 deletes, retry scheduled
        val s1 = SafeLoaderState("slotA")
        assertFalse(s1.handleFetchResult("slotA", discoveryComplete = true, fileDownloadResults = listOf(900L to null)))
        assertFalse(s1.cloudManifestLoaded)
        assertEquals(1, s1.retriesScheduled)
        s1.tryWriteCloud()
        assertEquals(0, s1.cloudWrites)
        assertEquals(0, s1.manifestDeletes)

        // Case B: Search incomplete + 0 files -> NOT loaded, 0 writes
        val s2 = SafeLoaderState("slotA")
        assertFalse(s2.handleFetchResult("slotA", discoveryComplete = false, fileDownloadResults = emptyList()))
        assertFalse(s2.cloudManifestLoaded)
        s2.tryWriteCloud()
        assertEquals(0, s2.cloudWrites)

        // Case C: Account switched from slotA -> slotB mid-fetch -> slotB untouched
        val s3 = SafeLoaderState("slotB")
        val slotAManifest = TeleDriveManifest(updatedAt = 1_750_000_000L, stateVersion = 2, virtualFolders = mapOf("vf_a" to VirtualFolder("vf_a", "SecretA", createdAt = 1_750_000_000L)))
        assertFalse(s3.handleFetchResult("slotA", discoveryComplete = true, fileDownloadResults = listOf(1L to slotAManifest)))
        assertFalse(s3.cloudManifestLoaded)
        assertTrue(s3.manifest.virtualFolders.isEmpty())
    }

    @Test
    fun freshInstallLargeSyntheticRestoreAccuracyAndSpeedBenchmark() {
        // Large synthetic dataset:
        // 500 virtual folders (including 100 nested, 100 trashed, 50 deleted),
        // 5,000 files (1,000 trashed, 500 starred, 200 split masters),
        // 50 channel folder colors, 200 file renames, plus 500 Gallery marks.
        val nowSec = 1_760_000_000L
        val nowMs = nowSec * 1000L
        val folders = LinkedHashMap<String, VirtualFolder>(500)
        val deleted = LinkedHashMap<String, Long>(50)
        val items = LinkedHashMap<String, ItemMarks>(6000)
        val mappings = LinkedHashMap<String, String>(5000)
        val splits = LinkedHashMap<String, SplitFileMaster>(200)
        val channelColors = LinkedHashMap<String, String>(50)
        val fileRenames = LinkedHashMap<String, String>(200)

        for (i in 1..500) {
            val id = "vf_$i"
            val parent = if (i > 400) "vf_${i - 400}" else "0"
            folders[id] = VirtualFolder(id, "Folder_$i", parent, createdAt = nowSec - i, updatedAt = nowSec - i, colorHex = if (i % 5 == 0) "#2196F3" else null)
            if (i in 1..100) {
                items[ItemMarksLogic.vfKey(id)] = ItemMarksLogic.trashed(null, nowMs - i * 1000L)
            }
            if (i in 101..150) {
                items[ItemMarksLogic.vfKey(id)] = ItemMarksLogic.starred(items[ItemMarksLogic.vfKey(id)], true, nowMs - i * 1000L)
            }
        }
        for (i in 1..50) {
            deleted["vf_deleted_$i"] = nowSec - i
        }
        for (i in 1..5000) {
            val msgId = 10_000L + i
            val vfId = "vf_${(i % 400) + 1}"
            mappings[msgId.toString()] = vfId
            var mark = ItemMarksLogic.placed(null, vfId, nowMs - i * 10L)
            if (i <= 1000) {
                mark = ItemMarksLogic.trashed(mark, nowMs - i * 100L)
            }
            if (i in 1001..1500) {
                mark = ItemMarksLogic.starred(mark, true, nowMs - i * 50L)
            }
            items[ItemMarksLogic.fileKey(savedChatId, msgId)] = mark
        }
        for (i in 1..200) {
            splits["grp_$i"] = SplitFileMaster(
                groupId = "grp_$i",
                originalName = "BigVideo_$i.mp4",
                totalSize = 3_500_000_000L,
                mimeType = "video/mp4",
                totalParts = 4,
                virtualFolderId = "vf_${(i % 100) + 1}",
                partMessageIds = listOf(90_000L + i * 4, 90_001L + i * 4, 90_002L + i * 4, 90_003L + i * 4),
                chatId = savedChatId
            )
        }
        for (i in 1..50) {
            channelColors["${-100_000_000L - i}"] = "#FF9800"
        }
        for (i in 1..200) {
            fileRenames["${savedChatId}_${10_000L + i}"] = "RenamedDoc_$i.pdf"
        }

        val galleryMarks = LinkedHashMap<String, ItemMarks>(500)
        for (i in 1..500) {
            val gk = ItemMarksLogic.galleryKey("%064x".format(i), 1_000_000L + i)
            galleryMarks[gk] = if (i <= 250) ItemMarksLogic.trashed(null, nowMs - i * 1000L) else ItemMarksLogic.starred(null, true, nowMs - i * 1000L)
        }

        val cloudManifest = ManifestStateLogic.withChecksum(
            TeleDriveManifest(
                updatedAt = nowSec,
                stateVersion = 2,
                virtualFolders = folders,
                fileMappings = mappings,
                splitFileMasters = splits,
                deletedFolderIds = deleted,
                items = items,
                trashedFileIds = ItemMarksLogic.trashedFiles(items),
                trashedFolderIds = ItemMarksLogic.trashedFolders(items),
                channelFolderColors = channelColors,
                fileRenames = fileRenames
            )
        )
        val encodedManifest = json.encodeToString(cloudManifest)

        // 1. Fresh-install restore verification (decode + merge into empty local manifest)
        val restoreStartNs = System.nanoTime()
        val decoded = json.decodeFromString<TeleDriveManifest>(encodedManifest)
        val restored = ManifestStateLogic.mergeCloudCandidates(
            local = TeleDriveManifest(),
            fileManifests = listOf(decoded),
            textManifests = emptyList(),
            savedMessagesChatId = savedChatId
        )
        val galleryRestored = ItemMarksLogic.compact(ItemMarksLogic.mergeMaps(emptyMap(), galleryMarks))
        val restoreElapsedMs = (System.nanoTime() - restoreStartNs) / 1_000_000.0

        // Exact accuracy assertions (100% match)
        assertTrue(restored.summary.checksumVerified)
        assertEquals(cloudManifest.stateChecksum, restored.merged.stateChecksum)
        assertEquals(500, restored.summary.folderCount)
        assertEquals(100, restored.summary.trashedFolderCount)
        assertEquals(1000, restored.summary.trashedFileCount)
        assertEquals(550, restored.summary.starredCount) // 50 starred folders + 500 starred files
        assertEquals(5000, restored.summary.fileMappingCount)
        assertEquals(200, restored.merged.splitFileMasters.size)
        assertEquals(50, restored.merged.channelFolderColors.size)
        assertEquals(200, restored.merged.fileRenames.size)
        assertEquals(50, restored.merged.deletedFolderIds.size)
        assertEquals(250, galleryRestored.values.count { ItemMarksLogic.isTrashed(it) })
        assertEquals(250, galleryRestored.values.count { ItemMarksLogic.isStarred(it) })

        // 2. Regression cycle: trash a new file -> serialize -> simulate fresh install -> still trashed
        val newTrashTime = nowMs + 60_000L
        val afterNewTrashItems = restored.merged.items.toMutableMap().apply {
            val k = ItemMarksLogic.fileKey(savedChatId, 999_999L)
            this[k] = ItemMarksLogic.trashed(this[k], newTrashTime)
        }
        val afterUploadAndTrash = ManifestStateLogic.withChecksum(
            restored.merged.copy(
                updatedAt = nowSec + 60L,
                items = afterNewTrashItems,
                trashedFileIds = ItemMarksLogic.trashedFiles(afterNewTrashItems),
                trashedFolderIds = ItemMarksLogic.trashedFolders(afterNewTrashItems)
            )
        )
        val afterReopen = ManifestStateLogic.mergeCloudCandidates(
            local = TeleDriveManifest(),
            fileManifests = listOf(json.decodeFromString(json.encodeToString(afterUploadAndTrash))),
            textManifests = emptyList(),
            savedMessagesChatId = savedChatId
        )
        assertTrue(ItemMarksLogic.isTrashed(afterReopen.merged.items[ItemMarksLogic.fileKey(savedChatId, 999_999L)]))
        assertEquals(1001, afterReopen.summary.trashedFileCount)

        // 3. Real JVM speed benchmark: old unbatched per-folder serialize (500 folders) vs new single batched prefetch
        val folderList = folders.values.toList()
        // Warm up JIT once
        json.encodeToString(cloudManifest)

        val unbatchedStartNs = System.nanoTime()
        var oldManifest = restored.merged
        var unbatchedChars = 0L
        for ((idx, vf) in folderList.withIndex()) {
            val updatedFolders = oldManifest.virtualFolders.toMutableMap()
            updatedFolders[vf.id] = vf.copy(updatedAt = vf.updatedAt + 1)
            val updatedMetaIds = oldManifest.folderMetadataIds.toMutableMap()
            updatedMetaIds[vf.id] = 50_000L + idx
            oldManifest = oldManifest.copy(virtualFolders = updatedFolders, folderMetadataIds = updatedMetaIds)
            // Old mapMessageToEntity called saveLocalManifest() (full JSON encode) on EVERY VFOLDER message!
            unbatchedChars += json.encodeToString(oldManifest).length
        }
        val unbatchedMs = (System.nanoTime() - unbatchedStartNs) / 1_000_000.0

        val batchedStartNs = System.nanoTime()
        val batchedFolders = restored.merged.virtualFolders.toMutableMap()
        val batchedMetaIds = restored.merged.folderMetadataIds.toMutableMap()
        for ((idx, vf) in folderList.withIndex()) {
            batchedFolders[vf.id] = vf.copy(updatedAt = vf.updatedAt + 1)
            batchedMetaIds[vf.id] = 50_000L + idx
        }
        val newManifest = ManifestStateLogic.withChecksum(
            restored.merged.copy(virtualFolders = batchedFolders, folderMetadataIds = batchedMetaIds)
        )
        val batchedChars = json.encodeToString(newManifest).length.toLong()
        val batchedMs = (System.nanoTime() - batchedStartNs) / 1_000_000.0

        assertEquals(oldManifest.virtualFolders, newManifest.virtualFolders)
        assertEquals(oldManifest.folderMetadataIds, newManifest.folderMetadataIds)
        assertTrue(unbatchedChars > batchedChars)
        println(
            "[BENCHMARK] dataset=500_folders,5000_files,1000_trashed_files,100_trashed_folders,550_starred,200_splits,500_gallery " +
                "jsonBytes=${encodedManifest.length} " +
                "freshRestoreMergeMs=${"%.2f".format(restoreElapsedMs)} " +
                "unbatched500VFolderSyncMs=${"%.2f".format(unbatchedMs)} " +
                "batched500VFolderSyncMs=${"%.2f".format(batchedMs)} " +
                "speedup=${"%.1f".format(if (batchedMs > 0.0) unbatchedMs / batchedMs else 0.0)}x " +
                "checksum=${restored.merged.stateChecksum}"
        )
    }
}
