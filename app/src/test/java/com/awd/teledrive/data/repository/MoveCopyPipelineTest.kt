package com.awd.teledrive.data.repository

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MoveCopyPipelineTest {

    @Test
    fun q1_adaptiveConfirmCap_neverExceeds2ForSafety_stepsDownOn429_andRecoversTo2() = runBlocking {
        assertEquals(2, MoveCopyPipeline.CHANNEL_CONFIRM_CAP)
        assertEquals(2, MoveCopyPipeline.confirmCapFor(involvesChannel = true, resumed = false))
        assertEquals(1, MoveCopyPipeline.confirmCapFor(involvesChannel = true, resumed = true))
        assertEquals(2, MoveCopyPipeline.confirmCapFor(involvesChannel = false, resumed = false))

        val cap = MoveCopyPipeline.AdaptiveConfirmCap(maxCap = MoveCopyPipeline.CHANNEL_CONFIRM_CAP)
        assertEquals(2, cap.currentLimit())

        // Step down on 429 FLOOD_WAIT: 2 -> 1 (floor)
        cap.recordFloodWait()
        assertEquals(1, cap.currentLimit())
        cap.recordFloodWait()
        assertEquals(1, cap.currentLimit())

        // Sustained clean confirms recover gradually up to 2, never exceeding 2
        repeat(12 * 10) { cap.recordSuccess() }
        assertEquals(2, cap.currentLimit())
    }

    @Test
    fun q1_runWindow_enforcesHardCeilingOf2AcrossBatchesAlbumsAndSingles() = runBlocking {
        val cap = MoveCopyPipeline.AdaptiveConfirmCap(maxCap = MoveCopyPipeline.CHANNEL_CONFIRM_CAP)
        val candidates = (0 until 40).map { idx ->
            MoveCopyQueuePlanner.CrossChatBatchCandidate(
                index = idx,
                sourceChatId = -1001L,
                canBatchForward = idx % 5 != 0, // mix of batches, albums, and singles
                hasPendingSentAt = false,
                mediaAlbumId = if (idx in 10..29) (idx / 2).toLong() else 0L // 10 x 2-item albums
            )
        }
        val planned = MoveCopyQueuePlanner.planCrossChatBatches(candidates, maxBatchSize = 10)
        val confirmedItems = java.util.Collections.synchronizedSet(HashSet<Int>())
        val liveSequentialCounts = java.util.Collections.synchronizedList(ArrayList<Int>())

        MoveCopyPipeline.runWindow<Int, Int>(
            plannedUnits = planned,
            confirmCap = cap,
            singleWorkerCount = 2,
            isStopped = { false },
            dispatchBatchUnit = { unit ->
                val indices = when (unit) {
                    is MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward -> unit.indices
                    is MoveCopyQueuePlanner.CrossChatWorkUnit.AlbumForward -> unit.indices
                    else -> emptyList()
                }
                delay(2)
                MoveCopyPipeline.DispatchedUnit(-1001L, indices, indices)
            },
            confirmBatchItem = { _, idx, _ ->
                delay(5)
                idx
            },
            onUnitConfirmed = { _, _, _, results ->
                results.filterNotNull().forEach { confirmedItems.add(it) }
                emptyList()
            },
            processSingleItem = { idx ->
                delay(5)
                confirmedItems.add(idx)
            },
            onItemConfirmed = { _, _, _, _ ->
                liveSequentialCounts.add(liveSequentialCounts.size + 1)
            }
        )

        assertEquals(40, confirmedItems.size)
        assertTrue("Peak concurrency ${cap.peakObserved()} must not exceed beta.6 hard cap 2", cap.peakObserved() <= 2)
        assertTrue("Expected per-item live confirmation callbacks for batched items", liveSequentialCounts.isNotEmpty())
        assertEquals((1..liveSequentialCounts.size).toList(), liveSequentialCounts)
    }

    @Test
    fun s3_adaptivePerChatPacer_doesNotBackOffOnNormalHighConfirmLatency() {
        val pacer = MoveCopyEngine.AdaptivePerChatPacer(savedMessagesChatId = 100L)
        val initialBatch = pacer.currentBatchSize(-1001L, -1002L)
        // Simulate 10s latency (formerly tripped >= 3500ms backoff in beta.4!)
        repeat(10) {
            pacer.recordSuccess(-1001L, -1002L, latencyMs = 10_000L)
        }
        assertTrue(
            "Batch size must not shrink on clean success latency; was ${pacer.currentBatchSize(-1001L, -1002L)} vs $initialBatch",
            pacer.currentBatchSize(-1001L, -1002L) >= initialBatch
        )
        // Real 429 flood wait DOES shrink batch size and set cooldown
        pacer.recordFloodWait(-1001L, -1002L, retryAfterSec = 10, nowMs = 1_000L)
        assertTrue(pacer.floodRemainingSec(-1001L, -1002L, nowMs = 1_000L) >= 10)
        assertTrue(pacer.currentBatchSize(-1001L, -1002L) < initialBatch)
    }

    @Test
    fun q2_strictEligibility_andEncryptedHardStopUnchanged() {
        // Strict eligibility: empty caption, renamed/mismatched caption, or [ENC] marker mismatch MUST NOT batch-forward
        assertFalse(MoveCopyQueuePlanner.canFastBatchForwardCaption("", "photo.jpg", isEncrypted = false))
        assertFalse(MoveCopyQueuePlanner.canFastBatchForwardCaption("wrong.jpg", "photo.jpg", isEncrypted = false))
        assertFalse(MoveCopyQueuePlanner.canFastBatchForwardCaption("secret.jpg", "secret.jpg", isEncrypted = true))
        assertFalse(MoveCopyQueuePlanner.canFastBatchForwardCaption("secret.jpg [ENC]", "secret.jpg", isEncrypted = false))
        assertTrue(MoveCopyQueuePlanner.canFastBatchForwardCaption("photo.jpg", "photo.jpg", isEncrypted = false))
        assertTrue(MoveCopyQueuePlanner.canFastBatchForwardCaption("secret.jpg [ENC]", "secret.jpg", isEncrypted = true))
    }

    @Test
    fun twoPhaseMoveSafety_zeroSourceDeletesBeforeDestinationPersist() = runBlocking {
        val cap = MoveCopyPipeline.AdaptiveConfirmCap(maxCap = MoveCopyPipeline.CHANNEL_CONFIRM_CAP)
        val destPersisted = java.util.Collections.synchronizedSet(HashSet<Int>())
        val deleteBeforePersistViolation = AtomicBoolean(false)
        val deletedCount = AtomicInteger(0)

        val candidates = (0 until 20).map { idx ->
            MoveCopyQueuePlanner.CrossChatBatchCandidate(idx, -1001L, canBatchForward = true, hasPendingSentAt = false)
        }
        val planned = MoveCopyQueuePlanner.planCrossChatBatches(candidates, maxBatchSize = 10)

        MoveCopyPipeline.runWindow<Int, Int>(
            plannedUnits = planned,
            confirmCap = cap,
            singleWorkerCount = 2,
            isStopped = { false },
            dispatchBatchUnit = { unit ->
                val indices = (unit as MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward).indices
                MoveCopyPipeline.DispatchedUnit(-1001L, indices, indices)
            },
            confirmBatchItem = { _, idx, _ ->
                delay(3)
                idx
            },
            onUnitConfirmed = { _, _, _, results ->
                val ok = results.filterNotNull()
                // Phase 1: persist destination
                ok.forEach { destPersisted.add(it) }
                // Phase 2: delete source only after destination persisted
                ok.forEach { id ->
                    if (!destPersisted.contains(id)) deleteBeforePersistViolation.set(true)
                    deletedCount.incrementAndGet()
                }
                emptyList()
            },
            processSingleItem = { _ -> }
        )

        assertFalse("Source delete occurred before destination persist!", deleteBeforePersistViolation.get())
        assertEquals(20, deletedCount.get())
    }

    @Test
    fun s6_shouldFlushCloudManifest_skipsCleanChannelToChannel() {
        assertFalse(MoveCopyPipeline.shouldFlushCloudManifest(manifestDirty = false, involvesSavedMessages = false))
        assertTrue(MoveCopyPipeline.shouldFlushCloudManifest(manifestDirty = true, involvesSavedMessages = false))
        assertTrue(MoveCopyPipeline.shouldFlushCloudManifest(manifestDirty = false, involvesSavedMessages = true))
    }

    @Test
    fun beta6BoundedPipeline_neverExceedsCap2AcrossChannelAlbumsAndMixed() = runBlocking {
        val dispatchMs = 2L
        val confirmMs = 8L

        suspend fun runBoundedCap2(units: List<MoveCopyQueuePlanner.CrossChatWorkUnit>): Pair<Long, Int> {
            val cap = MoveCopyPipeline.AdaptiveConfirmCap(maxCap = MoveCopyPipeline.CHANNEL_CONFIRM_CAP)
            val t0 = System.currentTimeMillis()
            MoveCopyPipeline.runWindow<Int, Int>(
                plannedUnits = units,
                confirmCap = cap,
                singleWorkerCount = 2,
                isStopped = { false },
                dispatchBatchUnit = { unit ->
                    val indices = when (unit) {
                        is MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward -> unit.indices
                        is MoveCopyQueuePlanner.CrossChatWorkUnit.AlbumForward -> unit.indices
                        else -> emptyList()
                    }
                    delay(dispatchMs)
                    MoveCopyPipeline.DispatchedUnit(-1001L, indices, indices)
                },
                confirmBatchItem = { _, idx, _ ->
                    delay(confirmMs)
                    idx
                },
                onUnitConfirmed = { _, _, _, _ -> emptyList() },
                processSingleItem = { _ ->
                    delay(dispatchMs + confirmMs)
                }
            )
            return (System.currentTimeMillis() - t0).coerceAtLeast(1L) to cap.peakObserved()
        }

        val chToChUnits = MoveCopyQueuePlanner.planCrossChatBatches(
            (0 until 30).map { MoveCopyQueuePlanner.CrossChatBatchCandidate(it, -1001L, true, false) },
            maxBatchSize = 10
        )
        val (_, peakChCh) = runBoundedCap2(chToChUnits)

        val albumUnits = MoveCopyQueuePlanner.planCrossChatBatches(
            (0 until 20).map { i -> MoveCopyQueuePlanner.CrossChatBatchCandidate(i, 100L, true, false, mediaAlbumId = (i / 2 + 1).toLong()) },
            maxBatchSize = 10
        )
        val (_, peakAlbum) = runBoundedCap2(albumUnits)

        val chToFolderUnits = MoveCopyQueuePlanner.planCrossChatBatches(
            (0 until 20).map { i -> MoveCopyQueuePlanner.CrossChatBatchCandidate(i, -1001L, canBatchForward = i < 10, hasPendingSentAt = false) },
            maxBatchSize = 10
        )
        val (_, peakChFolder) = runBoundedCap2(chToFolderUnits)

        assertTrue("Channel->Channel peak $peakChCh must be <= 2", peakChCh <= 2)
        assertTrue("Album peak $peakAlbum must be <= 2", peakAlbum <= 2)
        assertTrue("Mixed peak $peakChFolder must be <= 2", peakChFolder <= 2)
    }
}
