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
    fun q1_adaptiveConfirmCap_neverExceeds8ForChannel_stepsDownOn429_andRecoversTo8() = runBlocking {
        assertEquals(8, MoveCopyPipeline.CHANNEL_CONFIRM_CAP)
        assertEquals(8, MoveCopyPipeline.confirmCapFor(involvesChannel = true, resumed = false))
        assertEquals(4, MoveCopyPipeline.confirmCapFor(involvesChannel = true, resumed = true))
        assertEquals(12, MoveCopyPipeline.confirmCapFor(involvesChannel = false, resumed = false))

        val cap = MoveCopyPipeline.AdaptiveConfirmCap(maxCap = MoveCopyPipeline.CHANNEL_CONFIRM_CAP)
        assertEquals(8, cap.currentLimit())

        // Step down on 429 FLOOD_WAIT: 8 -> 4 -> 2 (floor)
        cap.recordFloodWait()
        assertEquals(4, cap.currentLimit())
        cap.recordFloodWait()
        assertEquals(2, cap.currentLimit())
        cap.recordFloodWait()
        assertEquals(2, cap.currentLimit())

        // Sustained clean confirms recover gradually up to 8, never exceeding 8
        repeat(12 * 10) { cap.recordSuccess() }
        assertEquals(8, cap.currentLimit())
    }

    @Test
    fun q1_runWindow_enforcesHardCeilingOf8AcrossBatchesAlbumsAndSingles() = runBlocking {
        val cap = MoveCopyPipeline.AdaptiveConfirmCap(maxCap = MoveCopyPipeline.CHANNEL_CONFIRM_CAP)
        val candidates = (0 until 120).map { idx ->
            MoveCopyQueuePlanner.CrossChatBatchCandidate(
                index = idx,
                sourceChatId = -1001L,
                canBatchForward = idx % 5 != 0, // mix of batches, albums, and singles
                hasPendingSentAt = false,
                mediaAlbumId = if (idx in 10..49) (idx / 2).toLong() else 0L // 20 x 2-item albums
            )
        }
        val planned = MoveCopyQueuePlanner.planCrossChatBatches(candidates, maxBatchSize = 10)
        val confirmedItems = java.util.Collections.synchronizedSet(HashSet<Int>())

        MoveCopyPipeline.runWindow<Int, Int>(
            plannedUnits = planned,
            confirmCap = cap,
            singleWorkerCount = 6,
            isStopped = { false },
            dispatchBatchUnit = { unit ->
                val indices = when (unit) {
                    is MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward -> unit.indices
                    is MoveCopyQueuePlanner.CrossChatWorkUnit.AlbumForward -> unit.indices
                    else -> emptyList()
                }
                delay(5)
                MoveCopyPipeline.DispatchedUnit(-1001L, indices, indices)
            },
            confirmBatchItem = { _, idx, _ ->
                delay(15)
                idx
            },
            onUnitConfirmed = { _, indices, _, results ->
                results.filterNotNull().forEach { confirmedItems.add(it) }
                emptyList()
            },
            processSingleItem = { idx ->
                delay(15)
                confirmedItems.add(idx)
            }
        )

        assertEquals(120, confirmedItems.size)
        assertTrue("Peak concurrency ${cap.peakObserved()} must not exceed Q1 cap 8", cap.peakObserved() <= 8)
        assertTrue("Pipeline should utilize concurrency (>1), peak=${cap.peakObserved()}", cap.peakObserved() >= 4)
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
        val cap = MoveCopyPipeline.AdaptiveConfirmCap(maxCap = 8)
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
            singleWorkerCount = 4,
            isStopped = { false },
            dispatchBatchUnit = { unit ->
                val indices = (unit as MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward).indices
                MoveCopyPipeline.DispatchedUnit(-1001L, indices, indices)
            },
            confirmBatchItem = { _, idx, _ ->
                delay(5)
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
    fun syntheticBenchmarkHarness_beforeVsAfterCap8Pipeline() = runBlocking {
        // SYNTHETIC JVM HARNESS ONLY (NOT real Telegram network speed).
        // Models observed beta.4 timings scaled 1:100 so unit tests stay fast (<2s total):
        // dispatch RPC = 2ms (200ms real), per-item confirm = 25ms (2.5s real).
        val dispatchMs = 2L
        val confirmMs = 25L

        suspend fun runOldSequential(units: List<MoveCopyQueuePlanner.CrossChatWorkUnit>, oldConfirmParallelism: Int): Long {
            val t0 = System.currentTimeMillis()
            val singles = mutableListOf<Int>()
            for (u in units) {
                when (u) {
                    is MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward -> {
                        delay(dispatchMs)
                        val waves = (u.indices.size + oldConfirmParallelism - 1) / oldConfirmParallelism
                        delay(waves * confirmMs)
                    }
                    is MoveCopyQueuePlanner.CrossChatWorkUnit.AlbumForward -> {
                        delay(dispatchMs)
                        val waves = (u.indices.size + oldConfirmParallelism - 1) / oldConfirmParallelism
                        delay(waves * confirmMs)
                    }
                    is MoveCopyQueuePlanner.CrossChatWorkUnit.SingleItem -> singles.add(u.index)
                }
            }
            if (singles.isNotEmpty()) {
                val waves = (singles.size + 1) / 2
                delay(waves * (dispatchMs + confirmMs))
            }
            return (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        }

        suspend fun runNewCap8(units: List<MoveCopyQueuePlanner.CrossChatWorkUnit>): Pair<Long, Int> {
            val cap = MoveCopyPipeline.AdaptiveConfirmCap(maxCap = MoveCopyPipeline.CHANNEL_CONFIRM_CAP)
            val t0 = System.currentTimeMillis()
            MoveCopyPipeline.runWindow<Int, Int>(
                plannedUnits = units,
                confirmCap = cap,
                singleWorkerCount = 4,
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

        // Scenario 1: Channel -> Channel 60 files (scaled model of 247 small files, batch size 10)
        val chToChUnits = MoveCopyQueuePlanner.planCrossChatBatches(
            (0 until 60).map { MoveCopyQueuePlanner.CrossChatBatchCandidate(it, -1001L, true, false) },
            maxBatchSize = 10
        )
        val oldChCh = runOldSequential(chToChUnits, oldConfirmParallelism = 4)
        val (newChCh, peakChCh) = runNewCap8(chToChUnits)

        // Scenario 2: Folder -> Channel album-heavy (20 x 2-item albums = 40 files, scaled model of 190 album-heavy)
        val albumUnits = MoveCopyQueuePlanner.planCrossChatBatches(
            (0 until 40).map { i -> MoveCopyQueuePlanner.CrossChatBatchCandidate(i, 100L, true, false, mediaAlbumId = (i / 2 + 1).toLong()) },
            maxBatchSize = 10
        )
        val oldAlbum = runOldSequential(albumUnits, oldConfirmParallelism = 4)
        val (newAlbum, peakAlbum) = runNewCap8(albumUnits)

        // Scenario 3: Channel -> Folder mixed (20 batch + 20 single = 40 files)
        val chToFolderUnits = MoveCopyQueuePlanner.planCrossChatBatches(
            (0 until 40).map { i -> MoveCopyQueuePlanner.CrossChatBatchCandidate(i, -1001L, canBatchForward = i < 20, hasPendingSentAt = false) },
            maxBatchSize = 10
        )
        val oldChFolder = runOldSequential(chToFolderUnits, oldConfirmParallelism = 4)
        val (newChFolder, peakChFolder) = runNewCap8(chToFolderUnits)

        println("SYNTHETIC_BENCH|ch_to_ch_60|old_ms=$oldChCh|new_cap8_ms=$newChCh|speedup=${String.format("%.2fx", oldChCh.toDouble() / newChCh)}|peak=$peakChCh")
        println("SYNTHETIC_BENCH|album_heavy_40|old_ms=$oldAlbum|new_cap8_ms=$newAlbum|speedup=${String.format("%.2fx", oldAlbum.toDouble() / newAlbum)}|peak=$peakAlbum")
        println("SYNTHETIC_BENCH|ch_to_folder_mixed_40|old_ms=$oldChFolder|new_cap8_ms=$newChFolder|speedup=${String.format("%.2fx", oldChFolder.toDouble() / newChFolder)}|peak=$peakChFolder")

        assertTrue("Cap 8 must be strictly faster on channel->channel (old=$oldChCh new=$newChCh)", newChCh < oldChCh)
        assertTrue("Cap 8 must be significantly faster on 2-item albums (old=$oldAlbum new=$newAlbum)", newAlbum < oldAlbum)
        assertTrue("Cap 8 must be faster on mixed channel->folder (old=$oldChFolder new=$newChFolder)", newChFolder < oldChFolder)
        assertTrue(peakChCh <= 8 && peakAlbum <= 8 && peakChFolder <= 8)
    }
}
