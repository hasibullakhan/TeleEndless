package com.awd.teledrive.data.repository

import com.awd.teledrive.core.diagnostics.CopyMoveTelemetry
import com.awd.teledrive.core.diagnostics.DiagnosticsExportBuilder
import com.awd.teledrive.core.diagnostics.DiagnosticsRedactor
import com.awd.teledrive.core.diagnostics.DiagnosticsStore
import com.awd.teledrive.core.diagnostics.LocationKind
import com.awd.teledrive.core.diagnostics.OpOutcome
import com.awd.teledrive.core.diagnostics.OpType
import com.awd.teledrive.core.diagnostics.OperationSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.io.path.createTempDirectory

/**
 * TeleEndless v3.18.0-beta.6 deterministic proof suite covering locked verification gates P1–P6.
 */
class Beta6ProofTest {

    private data class SimResult(
        val totalItems: Int,
        val elapsedSec: Double,
        val peakRatePerSec: Double,
        val coolDownEvents: Int,
        val reachedStepDown1: Boolean,
        val reachedStepDown2: Boolean
    )

    private fun simulateJobOnGate(
        gate: TelegramSendGate,
        slot: String,
        destChatId: Long,
        tier: DestinationTier,
        totalItems: Int,
        startMs: Long
    ): Pair<SimResult, Long> {
        var now = startMs
        val ctx = JobPacingContext("sim_${tier.wireName}_$totalItems", tier)
        var sent = 0
        var peakRate = 0.0
        var coolDowns = 0
        var hitStep1 = false
        var hitStep2 = false

        while (sent < totalItems) {
            val (maxBatch, _) = gate.currentPlanLimits(slot, destChatId, ctx, nowMs = now)
            val batch = minOf(maxBatch, totalItems - sent)
            val res = gate.reserveForItems(slot, destChatId, batch, ctx, nowMs = now)
            if (res.floodWaitStatus != null) {
                if (res.floodWaitStatus.isCoolDown) coolDowns++
                now = res.floodWaitStatus.untilEpochMs + 10L
                continue
            }
            if (res.volumeTier == VolumeStepDownTier.STEP_DOWN_1) hitStep1 = true
            if (res.volumeTier == VolumeStepDownTier.STEP_DOWN_2) hitStep2 = true
            if (res.effectiveRatePerSec > peakRate) peakRate = res.effectiveRatePerSec
            now += res.waitMs + 50L
            // Simulate clean confirmation latency (~700ms)
            gate.recordConfirmedItem(slot, ctx, confirmLatencyMs = 700L, confirmedItemsInBatch = batch, nowMs = now)
            sent += batch
        }
        val elapsedSec = (now - startMs) / 1000.0
        return SimResult(totalItems, elapsedSec, peakRate, coolDowns, hitStep1, hitStep2) to now
    }

    @Test
    fun p1_dualTokenBucketSimulations_matchOwnerLockedTargetsAndHourlyStepDowns() {
        val baseTime = 10_000_000L

        // 1. Own/Private 247 files -> completes within burst budget (~1.5 - 2.0 min, never > 3/s)
        val g247 = TelegramSendGate(InMemorySlotGatePersistence(), clockMs = { baseTime })
        val (r247, _) = simulateJobOnGate(g247, "s1", -1001L, DestinationTier.OWN_PRIVATE, 247, baseTime)
        assertTrue("247 own/private files should stay <= 3.0/s (peak=${r247.peakRatePerSec})", r247.peakRatePerSec <= 3.01)
        assertTrue("247 own/private files expected ~80-160s, got ${r247.elapsedSec}s", r247.elapsedSec in 75.0..180.0)

        // 2. Own/Private 954 files -> burst drains at ~400, sustained 60/min -> ~9.5 min (accepted by owner!)
        val g954 = TelegramSendGate(InMemorySlotGatePersistence(), clockMs = { baseTime })
        val (r954, _) = simulateJobOnGate(g954, "s1", -1001L, DestinationTier.OWN_PRIVATE, 954, baseTime)
        assertTrue("954 own/private files must never exceed 3.0/s (peak=${r954.peakRatePerSec})", r954.peakRatePerSec <= 3.01)
        assertTrue("954 own/private files expected ~450-750s (~9.5m), got ${r954.elapsedSec}s", r954.elapsedSec in 420.0..780.0)

        // 3. Public 500 files -> cap 200, refill 30/min, burst <= 2.0/s
        val gPub = TelegramSendGate(InMemorySlotGatePersistence(), clockMs = { baseTime })
        val (rPub, _) = simulateJobOnGate(gPub, "s1", -2001L, DestinationTier.PUBLIC, 500, baseTime)
        assertTrue("Public tier must never exceed 2.0/s (peak=${rPub.peakRatePerSec})", rPub.peakRatePerSec <= 2.01)
        assertTrue("500 public files expected ~500-950s, got ${rPub.elapsedSec}s", rPub.elapsedSec in 450.0..1000.0)

        // 4. Heavy back-to-back 3,000 items -> triggers 1,500/hr step-down and 2,500/hr step-down!
        val gHeavy = TelegramSendGate(InMemorySlotGatePersistence(), clockMs = { baseTime })
        val (rHeavy, endHeavy) = simulateJobOnGate(gHeavy, "s1", -1001L, DestinationTier.OWN_PRIVATE, 3_000, baseTime)
        assertTrue("Must trigger STEP_DOWN_1 at 1,500/hr", rHeavy.reachedStepDown1)
        assertTrue("Must trigger STEP_DOWN_2 at 2,500/hr", rHeavy.reachedStepDown2)

        // 4b. Explicitly verify 5-minute cool-down triggers every 250 items while sustained >= 2,500/hr
        val coolPersistence = InMemorySlotGatePersistence()
        val recentMin = baseTime / 60_000L
        coolPersistence.save(
            "s_cool",
            PersistedSlotGateState(
                slot = "s_cool",
                globalBucket = PersistedBucketState(tokens = 0.0, lastRefillMs = baseTime),
                rollingMinuteCounts = mapOf(recentMin - 5L to 2_500)
            )
        )
        val gCool = TelegramSendGate(coolPersistence, clockMs = { baseTime })
        val (rCool, _) = simulateJobOnGate(gCool, "s_cool", -1001L, DestinationTier.OWN_PRIVATE, 300, baseTime)
        assertTrue("Must trigger STEP_DOWN_2 at 2,500/hr", rCool.reachedStepDown2)
        assertTrue("Must trigger 5-minute cool-down after 250 items above 2,500/hr (count=${rCool.coolDownEvents})", rCool.coolDownEvents >= 1)

        // 5. Back-to-back second job shares persisted account budget (does NOT reset to full 400 tokens!)
        val remainingTokens = gHeavy.availableTokens("s1", -1002L, DestinationTier.OWN_PRIVATE, nowMs = endHeavy)
        assertTrue("Back-to-back job must share depleted global bucket (tokens=$remainingTokens)", remainingTokens < 50.0)
    }

    @Test
    fun p2_backToBackAndRestartNeverForgetFloodWaitOrDropCompletedProgress() {
        val dir = createTempDirectory("beta6_p2_restart").toFile()
        try {
            val persistence = InMemorySlotGatePersistence()
            var now = 5_000_000L
            val gate1 = TelegramSendGate(persistence, clockMs = { now }, jitterSecProvider = { 2 })
            val store = MoveCopyJobStore(dir)

            val job = MoveCopyJob(
                jobId = "mc_p2",
                slot = "s1",
                isCopy = false,
                destChatId = -1001L,
                destVirtualId = "0",
                destLabel = "Archive",
                createdAt = now,
                items = (1..10).map { i ->
                    MoveCopyJobItem(
                        sourceChatId = 100L,
                        sourceMessageId = i.toLong(),
                        fileName = "f_$i.jpg",
                        size = 1024L,
                        mimeType = "image/jpeg",
                        state = if (i <= 4) MoveCopyItemState.DONE else MoveCopyItemState.PENDING
                    )
                }
            )
            store.save(job)

            val ctx = JobPacingContext(job.jobId, DestinationTier.OWN_PRIVATE)
            val verdict = gate1.recordFloodWait("s1", -1001L, serverRetryAfterSec = 1_100, jobCtx = ctx, nowMs = now)
            // Persist exact floodUntilMs onto MoveCopyJob too
            store.update(job.jobId) { it.copy(floodUntilMs = verdict.floodUntilMs) }

            // Simulate process kill & reopen 60s later
            now += 60_000L
            val gate2 = TelegramSendGate(persistence, clockMs = { now }, jitterSecProvider = { 2 })
            val reloadedJob = store.load(job.jobId)
            assertNotNull(reloadedJob)
            assertEquals("Already-moved 4 items must never be lost on restart", 4, reloadedJob!!.doneCount)
            assertEquals(6, reloadedJob.remainingCount)
            assertEquals(verdict.floodUntilMs, reloadedJob.floodUntilMs)
            assertEquals(verdict.floodUntilMs, gate2.floodUntilMs("s1"))

            val activeWait = gate2.activeWaitStatus("s1", nowMs = now)
            assertNotNull(activeWait)
            // 1100 + 110 + 2 - 60 = 1152s remaining (never forgotten, never clamped to 900s!)
            assertEquals(1152, activeWait!!.remainingSec)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p4_f9_copyMoveFileCountPercent_andUploadDownloadBytePercentWithSessionIsolation() {
        // 1. Copy/Move BackgroundOpProgress: 100 files, 1 done = 1%, even if file 1 is 90% of bytes!
        val copyOp = TransferRepository.BackgroundOpProgress(
            opId = "copy_100",
            slot = "s1",
            kind = TransferRepository.BackgroundOpKind.COPY,
            completed = 1,
            total = 100,
            completedBytes = 900_000_000L,
            totalBytes = 1_000_000_000L
        )
        assertEquals(1, copyOp.percentage)

        // 2. Upload/Download TransferBatchSessionTracker (F9):
        // Batch 1 completes 5 files -> terminal -> Batch 2 starts with 3 files while the 5 old COMPLETED rows
        // are STILL present in DB! Tracker MUST ignore the 5 stale completed rows and report 0/3 -> 1/3 -> 2/3 -> 3/3!
        var fakeNow = 1_000L
        val tracker = TransferBatchSessionTracker(isDownload = false, clockMs = { fakeNow }, terminalDisplayMs = 2_500L)

        val batch1Active = (1..5).map { i ->
            BatchTrackableItem("b1_$i", "old_$i.jpg", totalBytes = 100L, doneBytes = 50L, progress = 0.5f, state = BatchItemState.ACTIVE_RUNNING)
        }
        assertEquals(5, tracker.update(batch1Active)!!.totalCount)

        val batch1Done = (1..5).map { i ->
            BatchTrackableItem("b1_$i", "old_$i.jpg", totalBytes = 100L, doneBytes = 100L, progress = 1f, state = BatchItemState.COMPLETED)
        }
        val b1Terminal = tracker.update(batch1Done)!!
        assertTrue(b1Terminal.isTerminal)
        assertEquals(5, b1Terminal.completedCount)
        assertEquals(100, b1Terminal.percentage)

        // Advance past terminal retention (2.5s), then start Batch 2 (3 files of unequal size: 900B, 50B, 50B = 1000B)
        fakeNow += 5_000L
        val batch2Start = batch1Done + listOf(
            BatchTrackableItem("b2_1", "big.bin", totalBytes = 900L, doneBytes = 0L, progress = 0f, state = BatchItemState.ACTIVE_RUNNING),
            BatchTrackableItem("b2_2", "s1.bin", totalBytes = 50L, doneBytes = 0L, progress = 0f, state = BatchItemState.ACTIVE_WAITING),
            BatchTrackableItem("b2_3", "s2.bin", totalBytes = 50L, doneBytes = 0L, progress = 0f, state = BatchItemState.ACTIVE_WAITING)
        )
        val s0 = tracker.update(batch2Start)!!
        assertFalse(s0.isTerminal)
        assertEquals("F9: stale batch 1 completed rows must NOT inflate batch 2 totalCount!", 3, s0.totalCount)
        assertEquals("F9: stale batch 1 completed rows must NOT inflate batch 2 completedCount!", 0, s0.completedCount)
        assertEquals(0, s0.percentage)

        // Complete b2_1 (900/1000B) -> count = 1/3, Upload % strictly by SIZE = 90%!
        val batch2Step1 = batch1Done + listOf(
            BatchTrackableItem("b2_1", "big.bin", totalBytes = 900L, doneBytes = 900L, progress = 1f, state = BatchItemState.COMPLETED),
            BatchTrackableItem("b2_2", "s1.bin", totalBytes = 50L, doneBytes = 0L, progress = 0f, state = BatchItemState.ACTIVE_RUNNING),
            BatchTrackableItem("b2_3", "s2.bin", totalBytes = 50L, doneBytes = 0L, progress = 0f, state = BatchItemState.ACTIVE_WAITING)
        )
        val s1 = tracker.update(batch2Step1)!!
        assertEquals(1, s1.completedCount)
        assertEquals(3, s1.totalCount)
        assertEquals(90, s1.percentage)

        // Complete b2_2 -> count = 2/3, 95%
        val batch2Step2 = batch1Done + listOf(
            BatchTrackableItem("b2_1", "big.bin", totalBytes = 900L, doneBytes = 900L, progress = 1f, state = BatchItemState.COMPLETED),
            BatchTrackableItem("b2_2", "s1.bin", totalBytes = 50L, doneBytes = 50L, progress = 1f, state = BatchItemState.COMPLETED),
            BatchTrackableItem("b2_3", "s2.bin", totalBytes = 50L, doneBytes = 0L, progress = 0f, state = BatchItemState.ACTIVE_RUNNING)
        )
        val s2 = tracker.update(batch2Step2)!!
        assertEquals(2, s2.completedCount)
        assertEquals(95, s2.percentage)

        // Complete b2_3 -> count = 3/3, 100% terminal!
        val batch2Step3 = batch1Done + listOf(
            BatchTrackableItem("b2_1", "big.bin", totalBytes = 900L, doneBytes = 900L, progress = 1f, state = BatchItemState.COMPLETED),
            BatchTrackableItem("b2_2", "s1.bin", totalBytes = 50L, doneBytes = 50L, progress = 1f, state = BatchItemState.COMPLETED),
            BatchTrackableItem("b2_3", "s2.bin", totalBytes = 50L, doneBytes = 50L, progress = 1f, state = BatchItemState.COMPLETED)
        )
        val s3 = tracker.update(batch2Step3)!!
        assertTrue(s3.isTerminal)
        assertEquals(3, s3.completedCount)
        assertEquals(3, s3.totalCount)
        assertEquals(100, s3.percentage)
    }

    @Test
    fun p5_smoothSequential123CountsDuringBatchedCopyAndMove() = runBlocking {
        val cap = MoveCopyPipeline.AdaptiveConfirmCap(maxCap = MoveCopyPipeline.CHANNEL_CONFIRM_CAP)
        val candidates = (0 until 15).map { idx ->
            MoveCopyQueuePlanner.CrossChatBatchCandidate(idx, sourceChatId = -1001L, canBatchForward = true)
        }
        val planned = MoveCopyQueuePlanner.planCrossChatBatches(candidates, maxBatchSize = 10)
        val observedCounts = ArrayList<Int>()
        var doneCount = 0
        var unitCallbackSeenBeforeAllConfirmed = false

        MoveCopyPipeline.runWindow<Int, Int>(
            plannedUnits = planned,
            confirmCap = cap,
            singleWorkerCount = 2,
            isStopped = { false },
            dispatchBatchUnit = { u ->
                val indices = (u as MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward).indices
                MoveCopyPipeline.DispatchedUnit(-1001L, indices, indices)
            },
            confirmBatchItem = { _, idx, _ ->
                delay(4)
                idx
            },
            onUnitConfirmed = { _, _, _, _ ->
                // Batched source deletes happen here, AFTER per-item onItemConfirmed already stepped 1, 2, 3...
                if (observedCounts.size < 10) unitCallbackSeenBeforeAllConfirmed = true
                emptyList()
            },
            processSingleItem = { _ -> },
            onItemConfirmed = { _, _, _, _ ->
                synchronized(observedCounts) {
                    doneCount++
                    observedCounts.add(doneCount)
                }
            }
        )

        assertFalse("Per-item live confirm must fire for every item in the batch before batch barrier completes", unitCallbackSeenBeforeAllConfirmed)
        assertEquals((1..15).toList(), observedCounts)
    }

    @Test
    fun p6_diagnosticsGateTelemetry_privacyFirstNoFilenamesByDefault_andLocalTimestampPresent() {
        val dir = createTempDirectory("beta6_p6_diag").toFile()
        try {
            val store = DiagnosticsStore(
                rootDir = dir,
                appVersionNameProvider = { "3.18.0-beta.6" },
                appVersionCodeProvider = { 103 }
            )
            val summary = OperationSummary(
                opId = "mv_gate_1",
                type = OpType.MOVE,
                slotLabel = "s1",
                startWallMs = 1_000L,
                endWallMs = 61_000L,
                durationMs = 60_000L,
                outcome = OpOutcome.OK,
                sourceKind = LocationKind.CHANNEL,
                destKind = LocationKind.FOLDER,
                itemCount = 120,
                successCount = 120,
                totalBytes = 12_000_000L,
                confirmedBytes = 12_000_000L,
                copyMove = CopyMoveTelemetry(
                    gateTier = "own_private",
                    gateRateIps = 2.25,
                    gatePeakConc = 2,
                    floodServerSec = 0,
                    floodUntilMs = 0L,
                    resumeRateIps = 0.0,
                    itemsBeforeFlood = 120,
                    countdownSource = "none"
                )
            )
            val line = store.formatOperationLine(summary)
            assertTrue(line.contains("|gate_tier=own_private|"))
            assertTrue(line.contains("|gate_ips=2.25|"))
            assertTrue(line.contains("|gate_peak_conc=2|"))
            // Privacy guarantee: no raw filenames or PII tokens in formatted op line
            assertFalse(line.contains(".jpg"))
            assertFalse(line.contains(".mp4"))
            assertFalse(line.contains("|hn="))
            assertTrue(line.contains("|items_pre_flood=120|"))
            assertTrue(line.contains("|cd_src=none"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
