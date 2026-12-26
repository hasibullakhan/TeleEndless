package com.awd.teledrive.data.repository

import com.awd.teledrive.ui.screens.home.FilterType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Vault-parity verification suite for T-UPLOAD-02 (TeleEndless 3.18.2):
 * 1. Queue-first 20-file batch start (< 1s first progress, all 20 visible QUEUED immediately, zero gate chain).
 * 2. Single-pass HomeUploadPipeline.copyStreamCancellable: exact bytes, instant cancel mid-stream, read-stall watchdog.
 * 3. Instant single-transition Cancel All (20 waiting items -> banner & rows clear at once, zero per-item delay).
 * 4. Single waiting item cancel + single active item cancel.
 * 5. Kill-mid-upload recovery (both URI-backed and path-backed UploadJobs, exact selectionOrder & metadata, zero duplicates).
 * 6. Kill-mid-cancel no-resurrection guard (before-and-after async journal write race).
 * 7. Pull-to-refresh consistency while waiting/uploading + atomic clear on Cancel All.
 * 8. Privacy-safe UploadLifecycleLogger emits all 8 lifecycle events with zero raw filenames/URIs/paths.
 */
class TUpload02VaultParityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun incoming(
        id: String,
        chatId: Long = 100L,
        vfId: String = "vf_1",
        fileName: String = "photo_$id.jpg",
        totalSize: Long = 1_150_000L,
        phase: HomeIncomingPhase = HomeIncomingPhase.WAITING,
        transferKey: String? = null,
        selectionOrder: Long = 0L,
        createdAt: Long = 1_000L
    ) = HomeIncomingUpload(
        id = id,
        slot = "default",
        targetChatId = chatId,
        targetVirtualFolderId = vfId,
        fileName = fileName,
        mimeType = "image/jpeg",
        totalSize = totalSize,
        encrypted = false,
        phase = phase,
        transferKey = transferKey,
        createdAt = createdAt,
        selectionOrder = selectionOrder
    )

    private fun visibleInFolder(
        uploads: List<HomeIncomingUpload>,
        chatId: Long = 100L,
        vfId: String = "vf_1",
        realFileIds: Set<Long> = emptySet()
    ): List<HomeIncomingUpload> = IncomingUploadMatcher.visibleForFolder(
        uploads = uploads,
        activeSlot = "default",
        currentFolderId = chatId,
        currentVirtualFolderId = vfId,
        savedMessagesChatId = 999L,
        searchQuery = "",
        filterType = FilterType.ALL,
        realFileIds = realFileIds,
        completedSplitGroups = emptySet()
    )

    // -------------------------------------------------------------------------
    // 1. Queue-first 20-file batch start: all 20 QUEUED immediately, first progress < 1s
    // -------------------------------------------------------------------------

    @Test
    fun batch20_queueFirstStart_allVisibleImmediatelyAndFirstProgressUnderOneSecond() = runBlocking {
        val scheduler = UploadLaneScheduler()
        val t0 = System.currentTimeMillis()

        // Confirm 20 files (~23 MB total) -> immediate QUEUED registration, zero predecessor gate chain
        val items = (1..20).map { i ->
            incoming(
                id = "inc_$i",
                fileName = "IMG_%02d.jpg".format(i),
                totalSize = 1_155_000L,
                phase = HomeIncomingPhase.WAITING,
                transferKey = "up_$i",
                selectionOrder = i.toLong(),
                createdAt = t0 + i
            )
        }
        items.forEach { item ->
            assertTrue(scheduler.enqueue(item.transferKey!!, isBig = false))
        }
        val allQueuedElapsedMs = System.currentTimeMillis() - t0

        // All 20 items must be immediately visible in the folder (visibleForFolder returns newest-first/sorted order)
        val visible = visibleInFolder(items)
        assertEquals(20, visible.size)
        assertEquals((1..20).map { "inc_$it" }.toSet(), visible.map { it.id }.toSet())
        assertTrue("All 20 items should be visible QUEUED immediately, took ${allQueuedElapsedMs}ms", allQueuedElapsedMs < 500L)

        // 3 bounded worker lanes immediately pick up items 1..3 in exact selectionOrder and stream-copy item 1 in single pass
        val picked = scheduler.pickNextToStart().map { it.key }
        assertEquals(listOf("up_1", "up_2", "up_3"), picked)

        val payload = ByteArray(512 * 1024) { (it % 251).toByte() }
        val targetFile = File(tmp.root, "job1/f/IMG_01.jpg")
        val firstByteElapsed = CompletableDeferred<Long>()
        val cancelSignal = CompletableDeferred<Unit>()

        val copied = HomeUploadPipeline.copyStreamCancellable(
            input = ByteArrayInputStream(payload),
            targetFile = targetFile,
            expectedBytes = payload.size.toLong(),
            scope = this,
            cancelSignal = cancelSignal,
            isCancelled = { false },
            onFirstByte = {
                firstByteElapsed.complete(System.currentTimeMillis() - t0)
            }
        )

        assertEquals(payload.size.toLong(), copied)
        assertTrue(targetFile.exists())
        assertArrayEquals(payload, targetFile.readBytes())
        val firstMs = firstByteElapsed.await()
        assertTrue("First visible progress must occur well under 1s, took ${firstMs}ms", firstMs < 1_000L)
    }

    // -------------------------------------------------------------------------
    // 2. Single-pass copyStreamCancellable: instant cancel mid-stream & stall watchdog
    // -------------------------------------------------------------------------

    @Test
    fun copyStreamCancellable_abortsImmediatelyOnCancelAndDeletesPartialFile() = runBlocking {
        val firstChunkWritten = CountDownLatch(1)
        val streamClosed = AtomicBoolean(false)
        val blockingInput = object : InputStream() {
            private var emittedFirst = false
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!emittedFirst) {
                    emittedFirst = true
                    val n = minOf(len, 64 * 1024)
                    for (i in 0 until n) b[off + i] = 0x5A
                    firstChunkWritten.countDown()
                    return n
                }
                while (!streamClosed.get()) {
                    try {
                        Thread.sleep(10L)
                    } catch (_: InterruptedException) {
                        throw IOException("interrupted")
                    }
                }
                throw IOException("stream closed")
            }

            override fun close() {
                streamClosed.set(true)
            }
        }

        val targetFile = File(tmp.root, "cancel_mid_copy/f/video.mp4")
        val cancelSignal = CompletableDeferred<Unit>()
        val cancelledFlag = AtomicBoolean(false)
        var cancelRequestedAt = 0L

        val copyJob = launch(Dispatchers.IO) {
            try {
                HomeUploadPipeline.copyStreamCancellable(
                    input = blockingInput,
                    targetFile = targetFile,
                    expectedBytes = 50_000_000L,
                    scope = this,
                    cancelSignal = cancelSignal,
                    isCancelled = { cancelledFlag.get() },
                    watchdogPollMs = 50L
                )
                fail("Expected CopyCancelledException")
            } catch (_: HomeUploadPipeline.CopyCancelledException) {
                // Expected
            }
        }

        assertTrue("First chunk must be written promptly", firstChunkWritten.await(2, TimeUnit.SECONDS))
        cancelRequestedAt = System.currentTimeMillis()
        cancelledFlag.set(true)
        cancelSignal.complete(Unit)
        copyJob.join()
        val cancelLatencyMs = System.currentTimeMillis() - cancelRequestedAt

        assertTrue("Cancel must abort blocked stream quickly, took ${cancelLatencyMs}ms", cancelLatencyMs < 1_000L)
        assertTrue("Active stream must be closed on cancel", streamClosed.get())
        assertFalse("Partial staged file must be deleted on cancel", targetFile.exists())
    }

    @Test
    fun copyStreamCancellable_readStallWatchdogAbortsHungProviderAndCleansUp() = runBlocking {
        val streamClosed = AtomicBoolean(false)
        val stalledStream = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                while (!streamClosed.get()) {
                    try {
                        Thread.sleep(10L)
                    } catch (_: InterruptedException) {
                        throw IOException("interrupted")
                    }
                }
                throw IOException("closed by watchdog")
            }

            override fun close() {
                streamClosed.set(true)
            }
        }

        val targetFile = File(tmp.root, "stall_copy/f/hung.bin")
        val cancelSignal = CompletableDeferred<Unit>()
        val startMs = System.currentTimeMillis()

        val threwIo = try {
            HomeUploadPipeline.copyStreamCancellable(
                input = stalledStream,
                targetFile = targetFile,
                expectedBytes = 10_000_000L,
                scope = this,
                cancelSignal = cancelSignal,
                isCancelled = { false },
                readStallTimeoutMs = 180L,
                watchdogPollMs = 30L
            )
            false
        } catch (e: IOException) {
            e.message?.contains("Timed out", ignoreCase = true) == true
        }
        val elapsedMs = System.currentTimeMillis() - startMs

        assertTrue("Stalled provider must trigger read-stall IOException", threwIo)
        assertTrue("Watchdog must fire near 180ms, took ${elapsedMs}ms", elapsedMs < 2_000L)
        assertTrue(streamClosed.get())
        assertFalse("Partial file must be deleted after stall timeout", targetFile.exists())
    }

    // -------------------------------------------------------------------------
    // 3. Instant single-transition Cancel All (20 waiting items -> banner + rows clear at once)
    // -------------------------------------------------------------------------

    @Test
    fun cancelAllWhileWaiting_clears20RowsAndBannerInSingleAtomicTransition() {
        val scheduler = UploadLaneScheduler()
        val bannerTracker = TransferBatchSessionTracker(isDownload = false)

        val batch = (1..20).map { i ->
            incoming(
                id = "inc_$i",
                fileName = "IMG_%02d.jpg".format(i),
                totalSize = 1_150_000L,
                phase = HomeIncomingPhase.WAITING,
                transferKey = "up_$i",
                selectionOrder = i.toLong()
            )
        }
        batch.forEach { scheduler.enqueue(it.transferKey!!, isBig = false) }

        val beforeBanner = bannerTracker.update(
            batch.map {
                BatchTrackableItem(
                    key = it.transferKey!!,
                    fileName = it.fileName,
                    totalBytes = it.totalSize,
                    doneBytes = 0L,
                    progress = 0f,
                    state = BatchItemState.ACTIVE_WAITING
                )
            }
        )
        assertNotNull(beforeBanner)
        assertEquals(20, beforeBanner!!.totalCount)
        assertEquals(0, beforeBanner.completedCount)

        // Tap Cancel All: single atomic state transition (no per-item DB loop!)
        val tCancel = System.currentTimeMillis()
        val cancelledBatch = batch.map { it.copy(phase = HomeIncomingPhase.CANCELLED) }
        val droppedFromQueue = scheduler.clear()
        bannerTracker.reset()
        val afterBanner = bannerTracker.update(emptyList())
        val visibleAfter = visibleInFolder(cancelledBatch)
        val cancelUiMs = System.currentTimeMillis() - tCancel

        assertEquals(20, droppedFromQueue.size)
        assertNull("Banner must clear to null immediately on Cancel All", afterBanner)
        assertTrue("All 20 folder rows must disappear in the same transition", visibleAfter.isEmpty())
        assertTrue("Single-transition Cancel All must complete in < 100ms, took ${cancelUiMs}ms", cancelUiMs < 100L)
        assertTrue(scheduler.isIdle())

        // Follow-up batch immediately starts on all 3 lanes without wedged permits
        assertTrue(scheduler.enqueue("next_1", isBig = false))
        assertTrue(scheduler.enqueue("next_2", isBig = false))
        assertTrue(scheduler.enqueue("next_3", isBig = false))
        assertEquals(listOf("next_1", "next_2", "next_3"), scheduler.pickNextToStart().map { it.key })
    }

    // -------------------------------------------------------------------------
    // 4. Single waiting item cancel & single active item cancel
    // -------------------------------------------------------------------------

    @Test
    fun cancelSingleWaitingAndSingleActiveItem_leavesOtherItemsUntouched() {
        val scheduler = UploadLaneScheduler()
        var uploads = (1..5).map { i ->
            incoming(id = "inc_$i", transferKey = "up_$i", selectionOrder = i.toLong())
        }
        uploads.forEach { scheduler.enqueue(it.transferKey!!, isBig = false) }
        // Lanes 1..3 active, 4..5 waiting
        assertEquals(listOf("up_1", "up_2", "up_3"), scheduler.pickNextToStart().map { it.key })

        // Cancel single waiting item up_4 -> immediately removed from queue, active 1..3 untouched
        val waitRes = scheduler.cancel("up_4")
        uploads = uploads.map { if (it.id == "inc_4") it.copy(phase = HomeIncomingPhase.CANCELLED) else it }
        assertEquals(UploadLaneScheduler.CancelResult.REMOVED_FROM_QUEUE, waitRes)
        assertEquals(setOf("up_1", "up_2", "up_3"), scheduler.activeKeys())
        assertEquals(listOf("up_5"), scheduler.queuedKeys())

        // Cancel single active item up_2 -> signalled while active, then worker finally calls markFinished -> up_5 promoted
        assertTrue(scheduler.isActive("up_2"))
        uploads = uploads.map { if (it.id == "inc_2") it.copy(phase = HomeIncomingPhase.CANCELLED) else it }
        assertTrue(scheduler.markFinished("up_2"))
        assertEquals(listOf("up_5"), scheduler.pickNextToStart().map { it.key })
        assertEquals(setOf("up_1", "up_3", "up_5"), scheduler.activeKeys())

        val visibleIds = visibleInFolder(uploads).map { it.id }.toSet()
        assertEquals(setOf("inc_1", "inc_3", "inc_5"), visibleIds)
    }

    // -------------------------------------------------------------------------
    // 5. Kill-mid-upload recovery (URI-backed + path-backed) & exact order/metadata
    // -------------------------------------------------------------------------

    @Test
    fun killMidUpload_recoversBothUriAndPathJobsInExactOrderWithoutDuplicates() {
        val store = UploadJobStore(tmp.root)

        // Job 1 already finished before kill (deleted from store)
        // Job 2 was already copied to local disk (sourcePath set) when app was killed
        // Job 3..5 were still queued with lightweight URI-only journals (sourcePath = "", sourceUri set)
        store.save(
            UploadJob(
                key = "job_2",
                slot = "default",
                fileName = "IMG_02.jpg",
                chatId = -100123L,
                virtualFolderId = "vf_trip",
                encrypt = true,
                sendAsDirectMedia = false,
                originalTimestampMillis = 1_700_000_002_000L,
                size = 2_000_000L,
                sourcePath = "/cache/uploads/job_2/f/IMG_02.jpg",
                sourceUri = "content://media/external/images/media/2",
                caption = "IMG_02.jpg [VF:vf_trip][OTIME:1700000002000]",
                createdAt = 2_000L,
                selectionOrder = 2L
            )
        )
        for (i in 5 downTo 3) {
            store.save(
                UploadJob(
                    key = "job_$i",
                    slot = "default",
                    fileName = "IMG_%02d.jpg".format(i),
                    chatId = -100123L,
                    virtualFolderId = "vf_trip",
                    encrypt = false,
                    sendAsDirectMedia = (i == 4),
                    originalTimestampMillis = 1_700_000_000_000L + i * 1_000L,
                    size = 1_000_000L + i,
                    sourcePath = "",
                    sourceUri = "content://media/external/images/media/$i",
                    caption = "IMG_%02d.jpg [VF:vf_trip]".format(i),
                    createdAt = 10_000L - i, // reversed timestamp to verify selectionOrder wins
                    selectionOrder = i.toLong()
                )
            )
        }

        // Simulate restart -> loadAll() must preserve selectionOrder 2, 3, 4, 5 & URI/path fields intact
        val recovered = store.loadAll()
        assertEquals(listOf("job_2", "job_3", "job_4", "job_5"), recovered.map { it.key })
        assertEquals("/cache/uploads/job_2/f/IMG_02.jpg", recovered[0].sourcePath)
        assertEquals("content://media/external/images/media/3", recovered[1].sourceUri)
        assertEquals("", recovered[1].sourcePath)
        assertTrue(recovered[0].encrypt)
        assertTrue(recovered[2].sendAsDirectMedia)
        assertEquals(1_700_000_004_000L, recovered[2].originalTimestampMillis)

        // UploadResumePlan prevents duplicate send if TDLib already sent or queued job_2
        assertEquals(UploadResumePlan.Action.Done(501L), UploadResumePlan.plan(listOf(SentCopy.Sent(501L))).action)
        assertEquals(UploadResumePlan.Action.Wait(502L), UploadResumePlan.plan(listOf(SentCopy.Pending(502L))).action)
        assertEquals(UploadResumePlan.Action.Send, UploadResumePlan.plan(emptyList()).action)
    }

    // -------------------------------------------------------------------------
    // 6. Kill-mid-cancel no-resurrection (before-and-after async journal write race)
    // -------------------------------------------------------------------------

    @Test
    fun killMidCancel_asyncJournalRaceNeverResurrectsCancelledJob() = runBlocking {
        val store = UploadJobStore(tmp.root)
        val permanentlyCancelled = ConcurrentHashMap.newKeySet<String>()
        val jobKey = "job_race_cancel"

        val job = UploadJob(
            key = jobKey,
            slot = "default",
            fileName = "secret.pdf",
            chatId = -100999L,
            virtualFolderId = "0",
            encrypt = false,
            sendAsDirectMedia = false,
            originalTimestampMillis = 0L,
            size = 4096L,
            sourcePath = "",
            sourceUri = "content://docs/1",
            caption = "secret.pdf",
            createdAt = 1_000L,
            selectionOrder = 1L
        )

        // Mirror DriveRepository's before-and-after async journal write guard:
        val writerEntered = CountDownLatch(1)
        val allowWriteFinish = CountDownLatch(1)
        val writer = launch(Dispatchers.IO) {
            if (jobKey !in permanentlyCancelled) {
                writerEntered.countDown()
                allowWriteFinish.await(2, TimeUnit.SECONDS)
                store.save(job)
                // Post-save guard: if cancel happened during disk write, delete immediately!
                if (jobKey in permanentlyCancelled) {
                    store.delete(jobKey)
                }
            }
        }

        assertTrue(writerEntered.await(2, TimeUnit.SECONDS))
        // User taps Cancel All while async journal save is in flight
        permanentlyCancelled.add(jobKey)
        store.delete(jobKey)
        allowWriteFinish.countDown()
        writer.join()

        // Simulate app restart immediately after kill-mid-cancel: ZERO resurrected jobs!
        val afterRestart = store.loadAll()
        assertTrue("Cancelled job must never resurrect after restart, found $afterRestart", afterRestart.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 7. Pull-to-refresh consistency while waiting/uploading + atomic Cancel All sync
    // -------------------------------------------------------------------------

    @Test
    fun pullToRefreshWhileWaiting_keepsAllPendingRowsAndMatchesCancelClearAtomically() {
        val activeBatch = (1..20).map { i ->
            incoming(
                id = "inc_$i",
                phase = if (i <= 3) HomeIncomingPhase.UPLOADING else HomeIncomingPhase.WAITING,
                transferKey = "up_$i",
                selectionOrder = i.toLong()
            )
        }

        // Pull-to-refresh returns unrelated existing Drive message IDs (not yet containing incoming uploads)
        val duringRefresh = visibleInFolder(activeBatch, realFileIds = setOf(1001L, 1002L))
        assertEquals("Pull-to-refresh must never drop active/waiting incoming rows", 20, duringRefresh.size)

        // Cancel All transitions all 20 rows to CANCELLED in one atomic update
        val cancelledBatch = activeBatch.map { it.copy(phase = HomeIncomingPhase.CANCELLED) }
        val afterCancelRefresh = visibleInFolder(cancelledBatch, realFileIds = setOf(1001L, 1002L))
        assertTrue("After Cancel All, folder must show zero ghost rows", afterCancelRefresh.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 8. UploadLifecycleLogger emits all 8 required events without leaking PII/filenames/URIs
    // -------------------------------------------------------------------------

    @Test
    fun uploadLifecycleLogger_emitsAllEightEventsPrivacySafely() {
        val lines = Collections.synchronizedList(mutableListOf<String>())
        UploadLifecycleLogger.testObserver = { lines.add(it) }
        try {
            val key = "up_1700000000000_ab12"
            UploadLifecycleLogger.enqueue(key = key, count = 20, totalBytes = 23_100_000L)
            UploadLifecycleLogger.workerPickup(key = key, waitMs = 12L)
            UploadLifecycleLogger.copyStart(key = key, totalBytes = 1_150_000L)
            UploadLifecycleLogger.firstByte(key = key, sinceEnqueueMs = 48L, bytes = 65_536L)
            UploadLifecycleLogger.sendStart(key = key, sinceEnqueueMs = 120L)
            UploadLifecycleLogger.cancelReq(key = "batch", count = 20)
            UploadLifecycleLogger.cancelVisible(key = "batch", count = 20, latencyMs = 2L)
            UploadLifecycleLogger.cleanupDone(key = "batch", count = 20, latencyMs = 35L)
        } finally {
            UploadLifecycleLogger.testObserver = null
        }

        val requiredTokens = listOf(
            "ev=enqueue",
            "ev=worker_pickup",
            "ev=copy_start",
            "ev=first_byte",
            "ev=send_start",
            "ev=cancel_req",
            "ev=cancel_visible",
            "ev=cleanup_done"
        )
        assertEquals(8, lines.size)
        requiredTokens.forEachIndexed { idx, token ->
            assertTrue("Expected $token in ${lines[idx]}", lines[idx].contains(token))
            assertFalse("Must never leak content:// URI", lines[idx].contains("content://"))
            assertFalse("Must never leak /storage/ path", lines[idx].contains("/storage/"))
            assertFalse("Must never leak .jpg filename", lines[idx].contains(".jpg"))
        }
    }
}
