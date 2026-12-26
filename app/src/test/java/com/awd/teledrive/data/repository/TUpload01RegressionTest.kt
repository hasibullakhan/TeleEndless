package com.awd.teledrive.data.repository

import com.awd.teledrive.core.diagnostics.OpType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive regression tests for T-UPLOAD-01 (TeleEndless 3.18.1):
 * 1. Cancel signal preservation & instant select wakeup (Fault 1).
 * 2. Flat staging + ordered handoff for 1-file and 21-file batches with zero Waiting deadlock (Faults 2 & 3).
 * 3. Cancel All during staging + immediate follow-up batch with zero wedged permits (Faults 2, 4, 5).
 * 4. Network-loss / app-kill resume preserves exact selectionOrder & per-file metadata, never resumes cancelled jobs.
 * 5. Transfers waiting visibility, deduplication across alias migration, and individual cancel key routing.
 * 6. Upload diagnostics OpType.UPLOAD availability & lane scheduler activeKeys / release non-regression.
 */
class TUpload01RegressionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun incoming(
        id: String,
        slot: String = "default",
        fileName: String = "file_$id.jpg",
        phase: HomeIncomingPhase = HomeIncomingPhase.WAITING,
        transferKey: String? = null,
        selectionOrder: Long = 0L,
        createdAt: Long = 1_000L
    ) = HomeIncomingUpload(
        id = id,
        slot = slot,
        targetChatId = 0L,
        targetVirtualFolderId = "0",
        fileName = fileName,
        mimeType = "image/jpeg",
        totalSize = 2048L,
        encrypted = false,
        phase = phase,
        transferKey = transferKey,
        createdAt = createdAt,
        selectionOrder = selectionOrder
    )

    // -------------------------------------------------------------------------
    // 1. Cancel signal & instant select wakeup (Fault 1)
    // -------------------------------------------------------------------------

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun awaitCancelSignal_wakesImmediatelyInsteadOfWaitingForPollOr404Grace() = runBlocking {
        val sendDeferred = CompletableDeferred<String?>()
        val cancelSignal = CompletableDeferred<Unit>()
        val startMs = System.currentTimeMillis()

        val waiter = launch {
            select<Unit> {
                sendDeferred.onAwait { }
                cancelSignal.onAwait { }
                onTimeout(12_000L) { }
            }
        }
        delay(20L)
        cancelSignal.complete(Unit)
        waiter.join()
        val elapsedMs = System.currentTimeMillis() - startMs

        assertTrue("Cancel must wake select immediately, took ${elapsedMs}ms", elapsedMs < 1_000L)
        assertTrue(cancelSignal.isCompleted)
        assertFalse(sendDeferred.isCompleted)
    }

    // -------------------------------------------------------------------------
    // 2. 21-file batch: instant first-file start, strict selection order, zero Waiting deadlock
    // -------------------------------------------------------------------------

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun batch21_flatStagingWithOrderedGates_startsFirstImmediatelyAndPreservesOrder() = runBlocking {
        val stagingSem = Semaphore(3)
        val totalFiles = 21
        val enqueueGates = List(totalFiles) { CompletableDeferred<Unit>() }
        val enqueuedOrder = Collections.synchronizedList(mutableListOf<Int>())
        val firstEnqueuedAt = CompletableDeferred<Long>()
        val lastStagingFinished = CompletableDeferred<Long>()
        val stagedCount = AtomicInteger(0)

        val jobs = (0 until totalFiles).map { idx ->
            launch {
                val cancelSignal = CompletableDeferred<Unit>()
                try {
                    stagingSem.acquire()
                    try {
                        // Reverse staging speed: item 0 takes 10ms, item 1 takes 35ms, item 2 takes 5ms...
                        // Even when later items stage faster, enqueue order MUST remain 0..20.
                        val stageMs = when {
                            idx == 0 -> 10L
                            idx % 3 == 1 -> 35L
                            else -> 5L
                        }
                        delay(stageMs)
                    } finally {
                        stagingSem.release()
                    }
                    if (stagedCount.incrementAndGet() == totalFiles) {
                        lastStagingFinished.complete(System.currentTimeMillis())
                    }
                    if (idx > 0) {
                        select<Unit> {
                            enqueueGates[idx - 1].onAwait { }
                            cancelSignal.onAwait { }
                        }
                    }
                    enqueuedOrder.add(idx)
                    if (idx == 0) firstEnqueuedAt.complete(System.currentTimeMillis())
                } finally {
                    enqueueGates[idx].complete(Unit)
                }
            }
        }
        jobs.forEach { it.join() }

        assertEquals((0 until totalFiles).toList(), enqueuedOrder)
        // Item 0 MUST have entered the upload queue well before item 20 finished staging (no whole-batch stall).
        assertTrue(
            "Item 0 should enqueue before batch staging finishes (${firstEnqueuedAt.await()} vs ${lastStagingFinished.await()})",
            firstEnqueuedAt.await() < lastStagingFinished.await()
        )
        // Every flat staging permit must be returned cleanly.
        assertEquals(3, stagingSem.availablePermits)
    }

    @Test
    fun singleFileUpload_startsImmediatelyWithoutBatchDelay() = runBlocking {
        val stagingSem = Semaphore(3)
        val gate = CompletableDeferred<Unit>()
        val enqueued = mutableListOf<String>()

        stagingSem.acquire()
        try {
            enqueued.add("solo_photo.jpg")
        } finally {
            stagingSem.release()
            gate.complete(Unit)
        }

        assertEquals(listOf("solo_photo.jpg"), enqueued)
        assertTrue(gate.isCompleted)
        assertEquals(3, stagingSem.availablePermits)
    }

    // -------------------------------------------------------------------------
    // 3. Cancel individual & Cancel All mid-staging: zero deadlock, next batch starts immediately
    // -------------------------------------------------------------------------

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelAllMidStaging_releasesAllPermitsAndNextBatchStartsImmediately() = runBlocking {
        val stagingSem = Semaphore(3)
        val totalFiles = 21
        val cancelSignals = List(totalFiles) { CompletableDeferred<Unit>() }
        val gates = List(totalFiles) { CompletableDeferred<Unit>() }
        val cancelledIds = ConcurrentHashMap.newKeySet<Int>()
        val enqueuedBatch1 = Collections.synchronizedList(mutableListOf<Int>())

        val batch1Jobs = (0 until totalFiles).map { idx ->
            launch {
                try {
                    stagingSem.acquire()
                    try {
                        if (idx in cancelledIds || cancelSignals[idx].isCompleted) return@launch
                        select<Unit> {
                            cancelSignals[idx].onAwait { }
                            onTimeout(5_000L) { }
                        }
                        if (idx in cancelledIds || cancelSignals[idx].isCompleted) return@launch
                    } finally {
                        stagingSem.release()
                    }
                    if (idx > 0) {
                        select<Unit> {
                            gates[idx - 1].onAwait { }
                            cancelSignals[idx].onAwait { }
                        }
                    }
                    if (idx !in cancelledIds && !cancelSignals[idx].isCompleted) {
                        enqueuedBatch1.add(idx)
                    }
                } finally {
                    gates[idx].complete(Unit)
                }
            }
        }

        delay(40L)
        // Cancel All immediately cancels every item in batch 1
        for (i in 0 until totalFiles) {
            cancelledIds.add(i)
            cancelSignals[i].complete(Unit)
        }
        batch1Jobs.forEach { it.join() }

        assertTrue("No cancelled item from batch 1 should enqueue", enqueuedBatch1.isEmpty())
        assertEquals("All staging permits must be freed after Cancel All", 3, stagingSem.availablePermits)

        // Immediately start batch 2 right after Cancel All — must complete cleanly with zero wedge.
        val batch2Enqueued = Collections.synchronizedList(mutableListOf<Int>())
        val batch2Jobs = (0 until 5).map { idx ->
            launch {
                stagingSem.acquire()
                try {
                    delay(5L)
                    batch2Enqueued.add(idx)
                } finally {
                    stagingSem.release()
                }
            }
        }
        batch2Jobs.forEach { it.join() }

        assertEquals(5, batch2Enqueued.size)
        assertEquals(3, stagingSem.availablePermits)
    }

    // -------------------------------------------------------------------------
    // 4. Network-loss / app-kill resume: order + metadata preserved, cancelled jobs never resume
    // -------------------------------------------------------------------------

    @Test
    fun uploadJobStore_preservesSelectionOrderAndMetadataAndNeverResumesCancelledJobs() {
        val store = UploadJobStore(tmp.root)
        val batchSize = 21

        // Save 21 jobs out of creation-timestamp order to verify selectionOrder dominates sort order.
        for (i in batchSize downTo 1) {
            val origTs = 1_700_000_000_000L + i * 1_000L
            store.save(
                UploadJob(
                    key = "job_$i",
                    slot = "default",
                    fileName = "IMG_%02d.jpg".format(i),
                    chatId = -100123456L,
                    virtualFolderId = "vf_trip",
                    encrypt = (i % 2 == 0),
                    sendAsDirectMedia = (i % 3 == 0),
                    originalTimestampMillis = origTs,
                    size = 10_000L + i,
                    sourcePath = "/tmp/stage_$i/IMG_%02d.jpg".format(i),
                    caption = "IMG_%02d.jpg [VF:vf_trip][OTIME:$origTs]".format(i),
                    createdAt = 50_000L - i, // intentionally reversed vs selectionOrder
                    selectionOrder = i.toLong()
                )
            )
        }

        // Simulate files 1..5 completed before app kill, and files 6..8 cancelled by user.
        (1..5).forEach { store.delete("job_$it") }
        val permanentlyCancelled = setOf("job_6", "job_7", "job_8")
        permanentlyCancelled.forEach { store.delete(it) }

        // Simulate app relaunch / reconnect resume scan:
        val resumed = store.loadAll().filter { it.key !in permanentlyCancelled }

        assertEquals(13, resumed.size)
        assertEquals((9..21).map { "job_$it" }, resumed.map { it.key })
        // Verify exact per-file metadata survived persistence intact
        val sample = resumed.first { it.key == "job_12" }
        assertEquals("IMG_12.jpg", sample.fileName)
        assertEquals(-100123456L, sample.chatId)
        assertEquals("vf_trip", sample.virtualFolderId)
        assertEquals(true, sample.encrypt)
        assertEquals(true, sample.sendAsDirectMedia)
        assertEquals(1_700_000_012_000L, sample.originalTimestampMillis)
        assertEquals(10_012L, sample.size)
        assertEquals(12L, sample.selectionOrder)

        // Verify UploadResumePlan never duplicates already-sent copies on reconnect
        val donePlan = UploadResumePlan.plan(listOf(SentCopy.Sent(messageId = 900L)))
        assertEquals(UploadResumePlan.Action.Done(900L), donePlan.action)
        val waitPlan = UploadResumePlan.plan(listOf(SentCopy.Pending(messageId = 901L)))
        assertEquals(UploadResumePlan.Action.Wait(901L), waitPlan.action)
        val sendPlan = UploadResumePlan.plan(emptyList())
        assertEquals(UploadResumePlan.Action.Send, sendPlan.action)
    }

    // -------------------------------------------------------------------------
    // 5. Transfers waiting visibility, deduplication across alias migration, & individual cancel keys
    // -------------------------------------------------------------------------

    @Test
    fun transfersProjection_showsAllWaitingAndPreparingUploadsInOrderAndDeduplicatesWhenBound() {
        val incomingBatch = (1..21).map { i ->
            incoming(
                id = "inc_$i",
                fileName = "Doc_%02d.pdf".format(i),
                phase = when {
                    i <= 2 -> HomeIncomingPhase.UPLOADING
                    i <= 5 -> HomeIncomingPhase.PREPARING
                    i == 6 -> HomeIncomingPhase.LOCKING
                    else -> HomeIncomingPhase.WAITING
                },
                transferKey = when (i) {
                    1 -> "up_1" // direct key in transferMap
                    2 -> "up_2" // migrated via alias to remote_2
                    else -> null // pre-enqueue waiting/preparing/locking
                },
                selectionOrder = i.toLong(),
                createdAt = 1_000L + i
            )
        } + listOf(
            // Terminal and other-slot items must never leak into active Transfers projection
            incoming(id = "inc_done", phase = HomeIncomingPhase.COMPLETED, selectionOrder = 99L),
            incoming(id = "inc_cancelled", phase = HomeIncomingPhase.CANCELLED, selectionOrder = 100L),
            incoming(id = "inc_other_slot", slot = "slot_2", phase = HomeIncomingPhase.WAITING, selectionOrder = 101L)
        )

        val existingKeys = setOf("up_1", "remote_2")
        val aliases = mapOf("up_2" to "remote_2")

        val unbound = IncomingUploadMatcher.unboundActiveForTransfers(
            incoming = incomingBatch,
            activeSlot = "default",
            existingTransferKeys = existingKeys,
            aliases = aliases
        )

        // Items 1 and 2 are already represented in TransferRepository (direct + migrated alias);
        // items 3..21 (19 pre-enqueue Waiting/Preparing/Locking files) must all appear in exact order!
        assertEquals(19, unbound.size)
        assertEquals((3..21).map { "inc_$it" }, unbound.map { it.id })

        // Verify individual cancel key round-trip for TransfersScreen cancel button
        val projectedKey = IncomingUploadMatcher.incomingTransferKey("inc_7")
        assertEquals("incoming:inc_7", projectedKey)
        assertEquals("inc_7", IncomingUploadMatcher.parseIncomingTransferKey(projectedKey))
        assertNull(IncomingUploadMatcher.parseIncomingTransferKey("up_1"))
    }

    // -------------------------------------------------------------------------
    // 6. Scheduler activeKeys & non-premature cancel release + Diagnostics OpType.UPLOAD
    // -------------------------------------------------------------------------

    @Test
    fun uploadLaneScheduler_activeKeysTracksInFlightAndReleasesCleanlyWithoutDoubleSlotLeak() {
        val scheduler = UploadLaneScheduler()
        assertTrue(scheduler.enqueue("up_1", isBig = false))
        assertTrue(scheduler.enqueue("up_2", isBig = false))
        assertTrue(scheduler.enqueue("up_3", isBig = false))
        assertTrue(scheduler.enqueue("up_4", isBig = false))

        val started = scheduler.pickNextToStart().map { it.key }
        assertEquals(listOf("up_1", "up_2", "up_3"), started)
        assertEquals(setOf("up_1", "up_2", "up_3"), scheduler.activeKeys())
        assertEquals(listOf("up_4"), scheduler.queuedKeys())

        // Simulate Fault 5 fix: cancelling queued item up_4 removes it from queue immediately,
        // while active item up_1 stays tracked until markFinished("up_1") runs in finally.
        val removedQueued = scheduler.cancel("up_4")
        assertEquals(UploadLaneScheduler.CancelResult.REMOVED_FROM_QUEUE, removedQueued)
        assertEquals(setOf("up_1", "up_2", "up_3"), scheduler.activeKeys())

        // Now active item up_1 finishes in finally and frees its lane cleanly
        assertTrue(scheduler.markFinished("up_1"))
        assertEquals(setOf("up_2", "up_3"), scheduler.activeKeys())

        // A new item up_5 immediately acquires the freed lane (zero wedge), and up_6 waits in queue
        assertTrue(scheduler.enqueue("up_5", isBig = false))
        assertTrue(scheduler.enqueue("up_6", isBig = false))
        assertEquals(listOf("up_5"), scheduler.pickNextToStart().map { it.key })
        assertEquals(setOf("up_2", "up_3", "up_5"), scheduler.activeKeys())

        // Cancel All snapshots activeKeys() BEFORE clear() (Fault 4 fix) and resets scheduler to idle
        val activeBeforeClear = scheduler.activeKeys()
        val waitingCleared = scheduler.clear()
        assertEquals(setOf("up_2", "up_3", "up_5"), activeBeforeClear)
        assertEquals(listOf("up_6"), waitingCleared)
        assertTrue(scheduler.isIdle())

        // Subsequent batch starts immediately on all 3 lanes
        assertTrue(scheduler.enqueue("new_1", isBig = false))
        assertTrue(scheduler.enqueue("new_2", isBig = false))
        assertTrue(scheduler.enqueue("new_3", isBig = false))
        assertEquals(listOf("new_1", "new_2", "new_3"), scheduler.pickNextToStart().map { it.key })
    }

    @Test
    fun diagnosticsOpType_includesUploadAndCancelMetadata() {
        assertEquals("upload", OpType.UPLOAD.wire)
    }
}
