package com.awd.teledrive.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class VaultMoveJobsTest {

    @Test
    fun storePersistsZeroKnowledgeJournalWithNoPlaintextFilenames() {
        val dir = createTempDirectory("vault_move_store_test").toFile()
        try {
            val store = VaultMoveJobStore(dir)
            val secretName = "SecretPassportScan2026.pdf"
            val keys = VaultKeys(ByteArray(32) { (it + 7).toByte() })
            val sealed = VaultMeta.sealFile(
                keys.metaKey,
                VaultFileMeta(
                    id = "ent_1",
                    name = secretName,
                    mime = "application/pdf",
                    size = 12345L,
                    folder = "folder_target",
                    created = 1_700_000_000L
                )
            )
            keys.wipe()

            val job = VaultMoveJob(
                jobId = "vm_1",
                slot = "default",
                chatId = 987654L,
                targetFolderId = "folder_target",
                createdAt = 1000L,
                items = listOf(
                    VaultMoveJobItem(
                        entryId = "ent_1",
                        messageId = 42L,
                        targetFolderId = "folder_target",
                        sealedCaption = sealed,
                        isFolder = false
                    )
                )
            )

            store.save(job)

            val rawJson = File(store.jobDir("vm_1"), "job.json").readText()
            assertFalse("Plaintext filename must never appear in Vault move journal", rawJson.contains(secretName))
            assertTrue("Sealed TNVF1 caption should be stored", rawJson.contains(VaultTag.FILE_PREFIX))

            val loaded = store.load("vm_1")
            assertNotNull(loaded)
            assertEquals(job, loaded)
            assertEquals(0, loaded!!.completedCount)
            assertFalse(loaded.isComplete)

            val updated = store.update("vm_1") { j ->
                j.copy(items = j.items.map { it.copy(state = VaultMoveItemState.DONE) })
            }
            assertNotNull(updated)
            assertTrue(updated!!.isComplete)
            assertEquals(1, updated.doneCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun overlayPreservesPendingMovesAndLatestJobWins() {
        val file1 = VaultEntry.File(
            messageId = 1L,
            id = "f1",
            name = "a.jpg",
            mime = "image/jpeg",
            size = 100L,
            folder = "root",
            created = 1L
        )
        val folder1 = VaultEntry.Folder(
            messageId = 2L,
            id = "d1",
            name = "Trips",
            parentId = "root",
            created = 1L
        )
        val untouched = VaultEntry.File(
            messageId = 3L,
            id = "f2",
            name = "b.jpg",
            mime = "image/jpeg",
            size = 200L,
            folder = "keep_here",
            created = 1L
        )

        val olderJob = VaultMoveJob(
            jobId = "vm_old",
            slot = "default",
            chatId = 1L,
            targetFolderId = "dest_1",
            createdAt = 100L,
            items = listOf(
                VaultMoveJobItem("f1", 1L, "dest_1", "TNVF1:x", isFolder = false, state = VaultMoveItemState.PENDING),
                VaultMoveJobItem("d1", 2L, "dest_1", "TNVD1:y", isFolder = true, state = VaultMoveItemState.PENDING),
                VaultMoveJobItem("f2", 3L, "dest_1", "TNVF1:z", isFolder = false, state = VaultMoveItemState.DONE)
            )
        )
        val newerJob = VaultMoveJob(
            jobId = "vm_new",
            slot = "default",
            chatId = 1L,
            targetFolderId = "dest_2",
            createdAt = 200L,
            items = listOf(
                VaultMoveJobItem("f1", 1L, "dest_2", "TNVF1:x2", isFolder = false, state = VaultMoveItemState.PENDING)
            )
        )

        // Intentionally pass out of order to verify chronological precedence
        val pending = VaultMoveOverlay.pendingTargetsByEntryId(listOf(newerJob, olderJob))
        assertEquals(mapOf("f1" to "dest_2", "d1" to "dest_1"), pending)

        val overlaid = VaultMoveOverlay.applyPendingMoves(listOf(file1, folder1, untouched), pending)
        assertEquals("dest_2", (overlaid[0] as VaultEntry.File).folder)
        assertEquals("dest_1", (overlaid[1] as VaultEntry.Folder).parentId)
        assertEquals("keep_here", (overlaid[2] as VaultEntry.File).folder)
    }

    @Test
    fun supersedeEntriesMarksOnlyPendingMatchesAsSkippedAndDeleteAllClearsStore() {
        val job = VaultMoveJob(
            jobId = "vm_sup",
            slot = "default",
            chatId = 1L,
            targetFolderId = "dest_1",
            createdAt = 100L,
            items = listOf(
                VaultMoveJobItem("f1", 1L, "dest_1", "TNVF1:1", isFolder = false, state = VaultMoveItemState.PENDING),
                VaultMoveJobItem("f2", 2L, "dest_1", "TNVF1:2", isFolder = false, state = VaultMoveItemState.DONE),
                VaultMoveJobItem("f3", 3L, "dest_1", "TNVF1:3", isFolder = false, state = VaultMoveItemState.PENDING)
            )
        )

        val untouched = VaultMoveOverlay.supersedeEntries(job, setOf("f2", "missing"))
        assertTrue(untouched === job)

        val superseded = VaultMoveOverlay.supersedeEntries(job, setOf("f1", "f2"))
        assertEquals(VaultMoveItemState.SKIPPED, superseded.items[0].state)
        assertEquals(VaultMoveItemState.DONE, superseded.items[1].state)
        assertEquals(VaultMoveItemState.PENDING, superseded.items[2].state)

        val dir = createTempDirectory("vault_move_delete_all_test").toFile()
        try {
            val store = VaultMoveJobStore(dir)
            store.save(superseded)
            assertEquals(1, store.loadAll().size)
            store.deleteAll()
            assertTrue(store.loadAll().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
