package com.awd.teledrive.data.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class OperationProgressStoreTest {

    private fun testScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    fun q4b_uploadUsesSizePercent_whileCopyUsesFileCountPercentOnUnequalSizes() {
        val scope = testScope()
        try {
            val store = OperationProgressStore(scope)
            val gb = 1_000_000_000L
            // 49 files of 1 GB + 1 huge file of 26 GB = 75 GB across 50 files
            val specs = (1..49).map { OperationItemSpec("f_$it", "small_$it.bin", 1 * gb) } +
                OperationItemSpec("f_50", "huge_50.mkv", 26 * gb)

            // 1. UPLOAD: percentage strictly by SIZE (26/75 GB = 34%, 50/75 GB = 66%)
            val initUp = store.freezeAndStart("op_75gb_up", "slot_1", OperationKind.UPLOAD, specs, destLabel = "Archive")
            assertEquals(50, initUp.totalCount)
            assertEquals(75 * gb, initUp.totalBytes)
            assertEquals(0, initUp.percentage)
            assertTrue(initUp.hasValidInvariant())

            val afterHugeUp = store.updateItemState("op_75gb_up", "f_50", ItemProgressState.DONE)!!
            assertEquals(1, afterHugeUp.doneCount)
            assertEquals(26 * gb, afterHugeUp.confirmedBytes)
            assertEquals(34, afterHugeUp.percentage)
            assertTrue(afterHugeUp.hasValidInvariant())

            for (i in 1..24) store.updateItemState("op_75gb_up", "f_$i", ItemProgressState.DONE)
            val midUp = store.snapshotOf("op_75gb_up")!!
            assertEquals(25, midUp.doneCount)
            assertEquals(50 * gb, midUp.confirmedBytes)
            assertEquals(66, midUp.percentage)
            assertTrue(midUp.hasValidInvariant())

            // 2. COPY: percentage strictly by FILE COUNT (1/50 = 2%, 25/50 = 50%), bytes still tracked for subtitle!
            val initCopy = store.freezeAndStart("op_75gb_copy", "slot_1", OperationKind.COPY, specs, destLabel = "Archive")
            assertEquals(50, initCopy.totalCount)
            assertEquals(75 * gb, initCopy.totalBytes)
            assertEquals(0, initCopy.percentage)

            val afterHugeCopy = store.updateItemState("op_75gb_copy", "f_50", ItemProgressState.DONE)!!
            assertEquals(1, afterHugeCopy.doneCount)
            assertEquals(26 * gb, afterHugeCopy.confirmedBytes)
            assertEquals(2, afterHugeCopy.percentage)
            assertTrue(afterHugeCopy.hasValidInvariant())

            for (i in 1..24) store.updateItemState("op_75gb_copy", "f_$i", ItemProgressState.DONE)
            val midCopy = store.snapshotOf("op_75gb_copy")!!
            assertEquals(25, midCopy.doneCount)
            assertEquals(50 * gb, midCopy.confirmedBytes)
            assertEquals(50, midCopy.percentage)
            assertTrue(midCopy.hasValidInvariant())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun q3_mixedZeroByteAndLargeFile_tenOfElevenDoneStillZeroPercent() {
        val scope = testScope()
        try {
            val store = OperationProgressStore(scope)
            val specs = (1..10).map { OperationItemSpec("z_$it", "empty_$it.txt", 0L) } +
                OperationItemSpec("big", "movie.mp4", 1_000_000_000L)

            store.freezeAndStart("op_mixed", "slot_1", OperationKind.UPLOAD, specs, destLabel = "Drive")
            for (i in 1..10) {
                store.updateItemState("op_mixed", "z_$i", ItemProgressState.DONE)
            }
            val snap = store.snapshotOf("op_mixed")!!
            assertEquals(10, snap.doneCount)
            assertEquals(11, snap.totalCount)
            assertEquals(0L, snap.confirmedBytes)
            assertEquals(0, snap.percentage)
            assertFalse(snap.isIndeterminate)
            assertTrue(snap.hasValidInvariant())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun q3_allZeroByteBatch_indeterminateWhileRunning_100OnlyOnCleanFinish() {
        val scope = testScope()
        try {
            val store = OperationProgressStore(scope)
            val specs = (1..5).map { OperationItemSpec("z_$it", "empty_$it.txt", 0L) }

            val s0 = store.freezeAndStart("op_all0", "slot_1", OperationKind.DOWNLOAD, specs, destLabel = "Downloads")
            assertTrue(s0.isIndeterminate)
            assertEquals(0, s0.percentage)

            store.updateItemState("op_all0", "z_1", ItemProgressState.DONE)
            val s1 = store.snapshotOf("op_all0")!!
            assertEquals(1, s1.doneCount)
            assertEquals(5, s1.totalCount)
            assertTrue(s1.isIndeterminate)
            assertEquals(0, s1.percentage)

            for (i in 2..5) store.updateItemState("op_all0", "z_$i", ItemProgressState.DONE)
            val done = store.finish("op_all0")!!
            assertEquals(OperationPhase.COMPLETED, done.phase)
            assertFalse(done.isIndeterminate)
            assertEquals(100, done.percentage)
            assertEquals(5, done.doneCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun q3_midFileFailure_keepsMonotonicFloorDuringRunning_thenHonestPartialAtTerminal() {
        val scope = testScope()
        try {
            val store = OperationProgressStore(scope)
            val specs = listOf(
                OperationItemSpec("a", "a.bin", 500L),
                OperationItemSpec("b", "b.bin", 500L)
            )
            store.freezeAndStart("op_fail", "slot_1", OperationKind.UPLOAD, specs, destLabel = "Drive")
            store.updateItemState("op_fail", "a", ItemProgressState.DONE)
            // File b reaches 400/500 bytes (90% total live bytes)
            val s90 = store.updateItemState("op_fail", "b", ItemProgressState.RUNNING, streamedBytes = 400L)!!
            assertEquals(90, s90.percentage)

            // File b fails mid-transfer: while RUNNING live floor never drops backwards
            val sFailRunning = store.updateItemState("op_fail", "b", ItemProgressState.FAILED)!!
            assertEquals(90, sFailRunning.percentage)
            assertEquals(1, sFailRunning.doneCount)
            assertEquals(1, sFailRunning.failedCount)
            assertEquals(2, sFailRunning.totalCount)

            // Terminal PARTIAL shows honest confirmed bytes (500/1000 = 50%), never fake 100%
            val sTerm = store.finish("op_fail")!!
            assertEquals(OperationPhase.PARTIAL, sTerm.phase)
            assertEquals(1, sTerm.doneCount)
            assertEquals(1, sTerm.failedCount)
            assertEquals(500L, sTerm.confirmedBytes)
            assertEquals(50, sTerm.percentage)
            assertTrue(sTerm.percentage < 100)
            assertTrue(sTerm.hasValidInvariant())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun q3_preparingToRunningFreezesTotals_andMonotonicityFuzz1000Steps() {
        val scope = testScope()
        try {
            val store = OperationProgressStore(scope)
            val prep = store.startPreparing("op_fuzz", "slot_1", OperationKind.COPY, destLabel = "Channel")
            assertEquals(OperationPhase.PREPARING, prep.phase)
            assertTrue(prep.isIndeterminate)
            val prep2 = store.updatePreparingCount("op_fuzz", 40)!!
            assertEquals(40, prep2.preparingScannedCount)

            val rng = Random(42)
            val specs = (1..40).map { i ->
                OperationItemSpec("k_$i", "file_$i.bin", rng.nextLong(100L, 10_000L))
            }
            val started = store.freezeAndStart("op_fuzz", "slot_1", OperationKind.COPY, specs, destLabel = "Channel")
            val frozenTotal = started.totalCount
            val frozenBytes = started.totalBytes
            var maxRunningPct = 0
            var maxRunningCount = 0

            val remaining = (1..40).toMutableList()
            repeat(1_000) { step ->
                if (remaining.isEmpty()) return@repeat
                val pick = remaining[rng.nextInt(remaining.size)]
                val key = "k_$pick"
                val snap = when (rng.nextInt(10)) {
                    in 0..5 -> {
                        // Random byte update including backwards regressions (simulating status-reset 0f bugs)
                        val bytes = rng.nextLong(0L, 12_000L)
                        store.updateItemState("op_fuzz", key, ItemProgressState.RUNNING, streamedBytes = bytes)!!
                    }
                    in 6..7 -> {
                        remaining.remove(pick)
                        store.updateItemState("op_fuzz", key, ItemProgressState.DONE)!!
                    }
                    8 -> {
                        remaining.remove(pick)
                        store.updateItemState("op_fuzz", key, ItemProgressState.FAILED)!!
                    }
                    else -> {
                        remaining.remove(pick)
                        store.updateItemState("op_fuzz", key, ItemProgressState.SKIPPED)!!
                    }
                }
                assertEquals("totalCount must stay frozen", frozenTotal, snap.totalCount)
                assertEquals("totalBytes must stay frozen", frozenBytes, snap.totalBytes)
                assertTrue("Invariant failed at step $step", snap.hasValidInvariant())
                assertTrue("Running count must be monotonic", snap.doneCount >= maxRunningCount)
                assertTrue("Running percent must be monotonic", snap.percentage >= maxRunningPct)
                assertTrue("Running percent must cap at 99", snap.percentage <= 99)
                maxRunningCount = snap.doneCount
                maxRunningPct = snap.percentage
            }

            val term = store.finish("op_fuzz")!!
            assertTrue(term.hasValidInvariant())
            if (term.failedCount > 0 || term.skippedCount > 0 || term.cancelledCount > 0) {
                assertTrue("Non-clean terminal must never claim 100%", term.percentage <= 99)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun q4_terminalAutoDisappearsAt2500ms_whilePausedPersistsIndefinitely() = runBlocking {
        assertEquals(2_500L, OperationProgressStore.DEFAULT_TERMINAL_DISPLAY_MS)
        val scope = testScope()
        try {
            val store = OperationProgressStore(scope, terminalDisplayMs = 250L)
            store.freezeAndStart("op_done", "slot_1", OperationKind.MOVE, listOf(OperationItemSpec("1", "a.jpg", 1000L)), destLabel = "Dest")
            store.updateItemState("op_done", "1", ItemProgressState.DONE)
            val doneSnap = store.finish("op_done")!!
            assertEquals(OperationPhase.COMPLETED, doneSnap.phase)
            assertEquals(100, doneSnap.percentage)

            store.freezeAndStart("op_paused", "slot_1", OperationKind.MOVE, listOf(OperationItemSpec("2", "b.jpg", 1000L)), destLabel = "Dest")
            val pausedSnap = store.pause("op_paused")!!
            assertEquals(OperationPhase.PAUSED, pausedSnap.phase)

            // Before expiry, both terminal card and paused op are present
            delay(100L)
            assertNotNull(store.snapshotOf("op_done"))
            assertNotNull(store.snapshotOf("op_paused"))

            // After expiry window, terminal card disappears automatically while PAUSED persists
            delay(250L)
            assertNull(store.snapshotOf("op_done"))
            assertNotNull(store.snapshotOf("op_paused"))

            // Even after another full window, PAUSED still survives for resume
            delay(250L)
            assertNotNull(store.snapshotOf("op_paused"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun customUploadStatuses_classifyAsActiveNeverDropFromTotals() {
        val activeStatuses = listOf(
            TransferRepository.Status.UPLOADING,
            TransferRepository.Status.DOWNLOADING,
            TransferRepository.Status.QUEUED,
            "Waiting",
            "Encrypting",
            "Splitting 45%",
            "Merging",
            "Retrying",
            "Flood wait 5s"
        )
        for (st in activeStatuses) {
            val classified = classifyTransferStatus(st)
            assertTrue(
                "Status '$st' must be active, was $classified",
                classified == BatchItemState.ACTIVE_RUNNING || classified == BatchItemState.ACTIVE_WAITING
            )
        }
        assertEquals(BatchItemState.COMPLETED, classifyTransferStatus(TransferRepository.Status.COMPLETED))
        assertEquals(BatchItemState.FAILED, classifyTransferStatus(TransferRepository.Status.FAILED))
        assertEquals(BatchItemState.FAILED, classifyTransferStatus("Failed: timeout"))
        assertEquals(BatchItemState.CANCELLED, classifyTransferStatus(TransferRepository.Status.CANCELLED))
    }
}
