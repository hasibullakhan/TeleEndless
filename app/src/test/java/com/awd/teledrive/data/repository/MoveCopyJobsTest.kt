package com.awd.teledrive.data.repository

import com.awd.teledrive.core.TdErrors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class MoveCopyJobsTest {

    private fun sampleItem(
        sourceChatId: Long = 100L,
        sourceMessageId: Long = 10L,
        state: MoveCopyItemState = MoveCopyItemState.PENDING,
        isSplit: Boolean = false,
        sentAtMs: Long = 0L,
        remoteUniqueId: String = "uniq_$sourceMessageId"
    ) = MoveCopyJobItem(
        sourceChatId = sourceChatId,
        sourceMessageId = sourceMessageId,
        sourceVirtualId = "0",
        fileName = "photo_$sourceMessageId.jpg",
        size = 4096L,
        mimeType = "image/jpeg",
        isEncrypted = false,
        originalTimestamp = 1_700_000_000_000L,
        remoteUniqueId = remoteUniqueId,
        state = state,
        sentAtMs = sentAtMs,
        isSplit = isSplit
    )

    @Test
    fun storeRoundTripSaveUpdateLoadSlotIsolationAndDelete() {
        val dir = createTempDirectory("move_copy_store_test").toFile()
        try {
            val store = MoveCopyJobStore(dir)
            val jobA = MoveCopyJob(
                jobId = "mc_1",
                slot = "default",
                isCopy = false,
                destChatId = 100L,
                destVirtualId = "vf_dest",
                destLabel = "Work",
                createdAt = 1000L,
                items = listOf(sampleItem(sourceMessageId = 1L), sampleItem(sourceMessageId = 2L))
            )
            val jobB = MoveCopyJob(
                jobId = "mc_2",
                slot = "acc2",
                isCopy = true,
                destChatId = 200L,
                destVirtualId = "0",
                destLabel = "Backup",
                createdAt = 2000L,
                items = listOf(sampleItem(sourceChatId = 100L, sourceMessageId = 3L))
            )

            store.save(jobA)
            store.save(jobB)

            val loadedA = store.load("mc_1")
            assertNotNull(loadedA)
            assertEquals(jobA, loadedA)
            assertEquals(listOf("mc_1"), store.loadForSlot("default").map { it.jobId })
            assertEquals(listOf("mc_2"), store.loadForSlot("acc2").map { it.jobId })

            // Simulate surviving a process kill mid-job after 1 item completed
            store.update("mc_1") { job ->
                job.copy(
                    sameChatBatchedLocally = true,
                    items = job.items.mapIndexed { idx, item ->
                        if (idx == 0) item.copy(state = MoveCopyItemState.DONE)
                        else item.copy(state = MoveCopyItemState.PENDING_CAPTION_SYNC)
                    }
                )
            }

            val reloaded = store.load("mc_1")!!
            assertTrue(reloaded.sameChatBatchedLocally)
            assertEquals(1, reloaded.doneCount)
            assertEquals(1, reloaded.remainingCount)
            assertFalse(reloaded.isComplete)

            // Orphan directory detection
            val orphan = File(dir, "orphan_partial").apply { mkdirs() }
            assertEquals(listOf(orphan), store.orphanDirs())

            // Slot deletion only removes that account's journals
            store.deleteForSlot("acc2")
            assertNull(store.load("mc_2"))
            assertNotNull(store.load("mc_1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun plannerClassifiesSameChatCrossChatSplitAndTwoPhaseStates() {
        val pendingSameChat = sampleItem(sourceChatId = 100L, state = MoveCopyItemState.PENDING)
        assertEquals(
            MoveCopyQueuePlanner.ResumeAction.SYNC_CAPTION,
            MoveCopyQueuePlanner.classifyItem(pendingSameChat, isCopy = false, destChatId = 100L)
        )
        assertEquals(
            MoveCopyQueuePlanner.ResumeAction.COPY_OR_MOVE,
            MoveCopyQueuePlanner.classifyItem(pendingSameChat, isCopy = true, destChatId = 100L)
        )
        assertEquals(
            MoveCopyQueuePlanner.ResumeAction.COPY_OR_MOVE,
            MoveCopyQueuePlanner.classifyItem(pendingSameChat, isCopy = false, destChatId = 999L)
        )

        val splitItem = sampleItem(sourceChatId = 100L, isSplit = true)
        assertEquals(
            MoveCopyQueuePlanner.ResumeAction.SKIP_UNSUPPORTED_SPLIT,
            MoveCopyQueuePlanner.classifyItem(splitItem, isCopy = true, destChatId = 100L)
        )
        assertEquals(
            MoveCopyQueuePlanner.ResumeAction.SYNC_CAPTION,
            MoveCopyQueuePlanner.classifyItem(splitItem, isCopy = false, destChatId = 100L)
        )

        val awaitingDelete = sampleItem(state = MoveCopyItemState.COPIED_AWAITING_DELETE)
        assertEquals(
            MoveCopyQueuePlanner.ResumeAction.DELETE_CONFIRMED_SOURCE,
            MoveCopyQueuePlanner.classifyItem(awaitingDelete, isCopy = false, destChatId = 999L)
        )

        assertEquals(MoveCopyItemState.DONE, MoveCopyQueuePlanner.nextStateAfterCopyConfirmed(isCopy = true))
        assertEquals(MoveCopyItemState.COPIED_AWAITING_DELETE, MoveCopyQueuePlanner.nextStateAfterCopyConfirmed(isCopy = false))
    }

    @Test
    fun errorClassificationAndBackoffProtectAgainstFloodWaitAndOfflineDrops() {
        assertFalse(MoveCopyQueuePlanner.isTerminalTelegramError(429, "Too Many Requests: retry after 18"))
        assertFalse(MoveCopyQueuePlanner.isTerminalTelegramError(500, "INTERNAL"))
        assertFalse(MoveCopyQueuePlanner.isTerminalTelegramError(0, "Network timeout"))
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(400, "MESSAGE_ID_INVALID"))
        assertTrue(MoveCopyQueuePlanner.isMessageNotModified(400, "MESSAGE_NOT_MODIFIED"))

        // Beta.6 safety margin: X + max(30s, 10%X) + default jitter(2s) => 18 + 30 + 2 = 50s
        assertEquals(50_000L, MoveCopyQueuePlanner.computeBackoffMs(attempt = 0, floodWaitSec = 18))
        // Beta.6 non-flood exponential backoff: 2s, 4s, 8s, 16s, 32s (cap 60s)
        assertEquals(2_000L, MoveCopyQueuePlanner.computeBackoffMs(attempt = 0, floodWaitSec = null))
        assertEquals(4_000L, MoveCopyQueuePlanner.computeBackoffMs(attempt = 1, floodWaitSec = null))
        assertTrue(MoveCopyQueuePlanner.computeBackoffMs(attempt = 10, floodWaitSec = null) <= 60_000L)
    }

    @Test
    fun crashDedupMatchesInterruptedDestinationMessageWithoutFalsePositives() {
        val sentAtMs = 1_700_000_500_000L // sec = 1_700_000_500
        val item = sampleItem(sentAtMs = sentAtMs, remoteUniqueId = "AgAD12345")
        val caption = "photo_10.jpg\n[VF:vf_1]"

        // Matching recent message with same caption and remoteUniqueId
        assertTrue(
            MoveCopyQueuePlanner.matchesInterruptedDestinationCopy(
                item = item,
                expectedCaption = caption,
                candidateCaption = caption,
                candidateDateSec = 1_700_000_502L,
                candidateRemoteUniqueId = "AgAD12345"
            )
        )

        // Different caption must NOT match
        assertFalse(
            MoveCopyQueuePlanner.matchesInterruptedDestinationCopy(
                item = item,
                expectedCaption = caption,
                candidateCaption = "photo_10.jpg\n[VF:other]",
                candidateDateSec = 1_700_000_502L,
                candidateRemoteUniqueId = "AgAD12345"
            )
        )

        // Old message from before sentAtMs window must NOT match
        assertFalse(
            MoveCopyQueuePlanner.matchesInterruptedDestinationCopy(
                item = item,
                expectedCaption = caption,
                candidateCaption = caption,
                candidateDateSec = 1_700_000_000L,
                candidateRemoteUniqueId = "AgAD12345"
            )
        )

        // Different remoteUniqueId must NOT match
        assertFalse(
            MoveCopyQueuePlanner.matchesInterruptedDestinationCopy(
                item = item,
                expectedCaption = caption,
                candidateCaption = caption,
                candidateDateSec = 1_700_000_502L,
                candidateRemoteUniqueId = "AgAD99999"
            )
        )

        // Item that was never sent yet must NOT match
        assertFalse(
            MoveCopyQueuePlanner.matchesInterruptedDestinationCopy(
                item = item.copy(sentAtMs = 0L),
                expectedCaption = caption,
                candidateCaption = caption,
                candidateDateSec = 1_700_000_502L,
                candidateRemoteUniqueId = "AgAD12345"
            )
        )
    }

    @Test
    fun crashDedupClassifiesPendingAndFailedCandidatesSafely() {
        val sentAtMs = 1_700_000_500_000L
        val item = sampleItem(sentAtMs = sentAtMs, remoteUniqueId = "AgAD12345")
        val caption = "photo_10.jpg\n[VF:vf_1]"

        assertEquals(
            MoveCopyQueuePlanner.InterruptedCopyMatch.CONFIRMED_SENT,
            MoveCopyQueuePlanner.classifyInterruptedDestinationCopy(
                item, caption, caption, 1_700_000_505L, "AgAD12345",
                MoveCopyQueuePlanner.CandidateSendState.SENT
            )
        )
        assertEquals(
            MoveCopyQueuePlanner.InterruptedCopyMatch.STILL_PENDING,
            MoveCopyQueuePlanner.classifyInterruptedDestinationCopy(
                item, caption, caption, 1_700_000_505L, "AgAD12345",
                MoveCopyQueuePlanner.CandidateSendState.PENDING
            )
        )
        assertEquals(
            MoveCopyQueuePlanner.InterruptedCopyMatch.FAILED_COPY,
            MoveCopyQueuePlanner.classifyInterruptedDestinationCopy(
                item, caption, caption, 1_700_000_505L, "AgAD12345",
                MoveCopyQueuePlanner.CandidateSendState.FAILED
            )
        )
        assertFalse(
            MoveCopyQueuePlanner.matchesInterruptedDestinationCopy(
                item, caption, caption, 1_700_000_505L, "AgAD12345",
                MoveCopyQueuePlanner.CandidateSendState.PENDING
            )
        )
        assertFalse(
            MoveCopyQueuePlanner.matchesInterruptedDestinationCopy(
                item, caption, caption, 1_700_000_505L, "AgAD12345",
                MoveCopyQueuePlanner.CandidateSendState.FAILED
            )
        )
    }

    @Test
    fun terminalErrorsAndAttemptCapPreventInfiniteRetryLoops() {
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(403, "Forbidden"))
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(404, "Not Found"))
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(400, "Message not found"))
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(400, "Message can't be edited"))
        assertFalse(MoveCopyQueuePlanner.isTerminalTelegramError(400, "CHAT_NOT_FOUND"))
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(400, "MESSAGE_ID_INVALID"))
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(400, "CHAT_WRITE_FORBIDDEN"))
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(400, "CHAT_FORWARDS_RESTRICTED"))
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(400, "MESSAGE_COPY_FORBIDDEN"))
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(400, "MEDIA_EMPTY"))
        assertTrue(MoveCopyQueuePlanner.isTerminalTelegramError(400, "PROTECTED_CONTENT"))
        assertFalse(MoveCopyQueuePlanner.isTerminalTelegramError(400, "FILE_REFERENCE_EXPIRED"))
        assertFalse(MoveCopyQueuePlanner.isTerminalTelegramError(429, "Too Many Requests: retry after 10"))
        assertFalse(MoveCopyQueuePlanner.isTerminalTelegramError(502, "Bad Gateway"))

        assertEquals(5, MoveCopyQueuePlanner.MAX_NON_FLOOD_ATTEMPTS)
        assertFalse(MoveCopyQueuePlanner.hasReachedAttemptCap(MoveCopyQueuePlanner.MAX_NON_FLOOD_ATTEMPTS - 1))
        assertTrue(MoveCopyQueuePlanner.hasReachedAttemptCap(MoveCopyQueuePlanner.MAX_NON_FLOOD_ATTEMPTS))
        assertTrue(MoveCopyQueuePlanner.hasReachedAttemptCap(MoveCopyQueuePlanner.MAX_NON_FLOOD_ATTEMPTS + 2))
    }

    @Test
    fun displayCompletedCount_countsStrictlyConfirmedDoneOnly_andTracksSizePercentageSeparately() {
        val total = 30
        fun makeJob(done: Int, awaitingDelete: Int, skipped: Int = 0): MoveCopyJob {
            val items = (1..total).map { i ->
                val state = when {
                    i <= done -> MoveCopyItemState.DONE
                    i <= done + skipped -> MoveCopyItemState.SKIPPED
                    i <= done + skipped + awaitingDelete -> MoveCopyItemState.COPIED_AWAITING_DELETE
                    else -> MoveCopyItemState.PENDING
                }
                sampleItem(sourceChatId = 100L, sourceMessageId = i.toLong(), state = state).copy(
                    size = if (i == 1) 1_000L else 10L
                )
            }
            return MoveCopyJob(
                jobId = "mc_confirmed_only",
                slot = "default",
                isCopy = false,
                destChatId = 200L,
                destVirtualId = "0",
                destLabel = "Target",
                createdAt = 1000L,
                items = items
            )
        }

        // Beta.6 Q3=A: COPIED_AWAITING_DELETE counts smoothly on confirmed copy (batched source deletes run behind),
        // while 100% is STILL withheld until all source deletes complete (isComplete && doneCount == totalCount)!
        assertEquals(0, makeJob(done = 0, awaitingDelete = 0).displayCompletedCount)
        val jAwaiting = makeJob(done = 0, awaitingDelete = 24)
        assertEquals(24, jAwaiting.displayCompletedCount)
        assertEquals(80, jAwaiting.fileCountPercentage) // floor(24*100/30) = 80%
        assertEquals(24, jAwaiting.progressUnits)
        val jAllCopiedNotDeleted = makeJob(done = 0, awaitingDelete = 30)
        assertEquals(30, jAllCopiedNotDeleted.displayCompletedCount)
        assertEquals(99, jAllCopiedNotDeleted.fileCountPercentage) // capped at 99% until source deletes finish!

        // Once 1 huge file (1000B out of 1290B total) is confirmed DONE: fileCountPercentage=3% (1/30), sizePercentage=77%!
        val jOneHuge = makeJob(done = 1, awaitingDelete = 0)
        assertEquals(1, jOneHuge.displayCompletedCount)
        assertEquals(3, jOneHuge.fileCountPercentage)
        assertEquals(77, jOneHuge.sizePercentage)

        // Skipped items are NEVER counted as done and terminal partial job never fakes 100%.
        val jPartial = makeJob(done = 28, awaitingDelete = 0, skipped = 2)
        assertEquals(28, jPartial.displayCompletedCount)
        assertEquals(2, jPartial.skippedCount)
        assertTrue(jPartial.isComplete)
        assertEquals(93, jPartial.fileCountPercentage)
        assertTrue(jPartial.sizePercentage < 100)

        // Clean 30/30 completion reaches 100%.
        val jClean = makeJob(done = 30, awaitingDelete = 0)
        assertEquals(30, jClean.displayCompletedCount)
        assertTrue(jClean.isComplete)
        assertEquals(100, jClean.fileCountPercentage)
        assertEquals(100, jClean.sizePercentage)
    }

    @Test
    fun `journal written before isStarred existed still loads, unstarred`() {
        val dir = createTempDirectory("mcjobs_star").toFile()
        try {
            val store = MoveCopyJobStore(dir)
            val jobDir = File(dir, "mc_old").apply { mkdirs() }
            File(jobDir, "job.json").writeText(
                """{"jobId":"mc_old","slot":"default","isCopy":false,"destChatId":5,"destVirtualId":"0",""" +
                    """"destLabel":"X","createdAt":1,"items":[{"sourceChatId":1,"sourceMessageId":2,""" +
                    """"fileName":"a.txt","size":3,"mimeType":"text/plain"}]}"""
            )
            val loaded = store.load("mc_old")
            assertNotNull(loaded)
            assertFalse(loaded!!.items.single().isStarred)

            val starred = loaded.copy(items = loaded.items.map { it.copy(isStarred = true) })
            store.save(starred)
            assertTrue(store.load("mc_old")!!.items.single().isStarred)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crashLoopCircuitBreakerResetsOnProgressAndAbortsRepeatedStalls() {
        val baseJob = MoveCopyJob(
            jobId = "mc_crash",
            slot = "default",
            isCopy = false,
            destChatId = 200L,
            destVirtualId = "0",
            destLabel = "Saved",
            createdAt = 1000L,
            items = listOf(
                sampleItem(sourceMessageId = 1L, state = MoveCopyItemState.PENDING),
                sampleItem(sourceMessageId = 2L, state = MoveCopyItemState.PENDING)
            )
        )

        // Initial resume from persisted legacy/fresh state sets count=1, total=1, progress=0
        val launch1 = MoveCopyQueuePlanner.evaluateResumeLaunch(baseJob)
        assertTrue(launch1 is MoveCopyQueuePlanner.ResumeLaunchDecision.Launch)
        val after1 = (launch1 as MoveCopyQueuePlanner.ResumeLaunchDecision.Launch).updatedJob
        assertEquals(1, after1.resumeLaunchCount)
        assertEquals(1, after1.totalResumeCount)
        assertEquals(0, after1.lastLaunchProgressCount)
        assertFalse(after1.pausedDueToCrash)

        // Second resume with no progress still allowed (count = MAX_CONSECUTIVE_CRASH_RESUMES)
        val launch2 = MoveCopyQueuePlanner.evaluateResumeLaunch(after1)
        assertTrue(launch2 is MoveCopyQueuePlanner.ResumeLaunchDecision.Launch)
        val after2 = (launch2 as MoveCopyQueuePlanner.ResumeLaunchDecision.Launch).updatedJob
        assertEquals(MoveCopyQueuePlanner.MAX_CONSECUTIVE_CRASH_RESUMES, after2.resumeLaunchCount)
        assertEquals(2, after2.totalResumeCount)
        assertFalse(after2.pausedDueToCrash)

        // Third consecutive launch with zero progress aborts immediately
        val abortZeroProgress = MoveCopyQueuePlanner.evaluateResumeLaunch(after2)
        assertTrue(abortZeroProgress is MoveCopyQueuePlanner.ResumeLaunchDecision.AbortCrashLoop)
        assertTrue((abortZeroProgress as MoveCopyQueuePlanner.ResumeLaunchDecision.AbortCrashLoop).updatedJob.pausedDueToCrash)

        // Already paused jobs remain aborted
        assertTrue(MoveCopyQueuePlanner.evaluateResumeLaunch(abortZeroProgress.updatedJob) is MoveCopyQueuePlanner.ResumeLaunchDecision.AbortCrashLoop)
    }

    @Test
    fun crashLoopCircuitBreakerAbortsRepeatedPartialProgressCrashes() {
        fun jobWithDone(doneCount: Int, base: MoveCopyJob): MoveCopyJob = base.copy(
            items = (1..10).map { i ->
                sampleItem(
                    sourceMessageId = i.toLong(),
                    state = if (i <= doneCount) MoveCopyItemState.DONE else MoveCopyItemState.PENDING
                )
            }
        )

        var job = MoveCopyJob(
            jobId = "mc_partial_loop",
            slot = "default",
            isCopy = false,
            destChatId = 200L,
            destVirtualId = "0",
            destLabel = "Channel",
            createdAt = 1000L,
            items = (1..10).map { sampleItem(sourceMessageId = it.toLong(), state = MoveCopyItemState.PENDING) },
            resumeLaunchCount = 1,
            totalResumeCount = 0,
            lastLaunchProgressCount = 0
        )

        // Even if every reopen transfers a few files before crashing, auto-resume MUST cap at MAX_TOTAL_AUTO_RESUMES
        for (resumeIdx in 1..MoveCopyQueuePlanner.MAX_TOTAL_AUTO_RESUMES) {
            job = jobWithDone(resumeIdx * 2, job)
            val decision = MoveCopyQueuePlanner.evaluateResumeLaunch(job)
            assertTrue("Resume #$resumeIdx should launch", decision is MoveCopyQueuePlanner.ResumeLaunchDecision.Launch)
            job = (decision as MoveCopyQueuePlanner.ResumeLaunchDecision.Launch).updatedJob
            assertEquals(resumeIdx, job.totalResumeCount)
            assertEquals(1, job.resumeLaunchCount)
            assertFalse(job.pausedDueToCrash)
        }

        // Next crash recovery after partial progress MUST pause cleanly instead of looping forever
        job = jobWithDone(8, job)
        val aborted = MoveCopyQueuePlanner.evaluateResumeLaunch(job)
        assertTrue(aborted is MoveCopyQueuePlanner.ResumeLaunchDecision.AbortCrashLoop)
        val paused = (aborted as MoveCopyQueuePlanner.ResumeLaunchDecision.AbortCrashLoop).updatedJob
        assertTrue(paused.pausedDueToCrash)
        assertEquals(MoveCopyQueuePlanner.MAX_TOTAL_AUTO_RESUMES + 1, paused.totalResumeCount)
    }

    @Test
    fun legacyMoveCopyJobJsonWithoutCrashFieldsLoadsCleanly() {
        val dir = createTempDirectory("mcjobs_legacy_crash").toFile()
        try {
            val store = MoveCopyJobStore(dir)
            val jobDir = File(dir, "mc_legacy").apply { mkdirs() }
            File(jobDir, "job.json").writeText(
                """{"jobId":"mc_legacy","slot":"default","isCopy":true,"destChatId":9,"destVirtualId":"0",""" +
                    """"destLabel":"Dest","createdAt":42,"items":[{"sourceChatId":1,"sourceMessageId":2,""" +
                    """"fileName":"b.pdf","size":128,"mimeType":"application/pdf"}]}"""
            )
            val loaded = store.load("mc_legacy")
            assertNotNull(loaded)
            assertEquals(0, loaded!!.resumeLaunchCount)
            assertEquals(0, loaded.totalResumeCount)
            assertEquals(-1, loaded.lastLaunchProgressCount)
            assertFalse(loaded.pausedDueToCrash)
            assertFalse(loaded.items.single().isStarred)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crossChatWorkerCountBoundsChannelDestinationsAndKeepsSavedMessagesParallel() {
        assertEquals(0, MoveCopyQueuePlanner.crossChatWorkerCount(0, destIsChannel = false))
        assertEquals(0, MoveCopyQueuePlanner.crossChatWorkerCount(0, destIsChannel = true))
        assertEquals(1, MoveCopyQueuePlanner.crossChatWorkerCount(1, destIsChannel = true))
        assertEquals(2, MoveCopyQueuePlanner.crossChatWorkerCount(50, destIsChannel = true))
        assertEquals(1, MoveCopyQueuePlanner.crossChatWorkerCount(1, destIsChannel = false))
        assertEquals(3, MoveCopyQueuePlanner.crossChatWorkerCount(3, destIsChannel = false))
        assertEquals(4, MoveCopyQueuePlanner.crossChatWorkerCount(50, destIsChannel = false))
    }

    @Test
    fun adaptiveRatePacerAllowsInitialBurstSlowsOnLatencyOrFloodAndRecovers() {
        val profile = MoveCopyQueuePlanner.PacingProfile.SAVED_MESSAGES_SEND
        val pacer = MoveCopyQueuePlanner.AdaptiveRatePacer(profile)

        // Small batches within burstAllowance dispatch with zero delay
        repeat(profile.burstAllowance) {
            assertEquals(0L, pacer.reserveDelayMs(10_000L))
        }

        // After burstAllowance, subsequent dispatches space out by currentIntervalMs
        assertEquals(0L, pacer.reserveDelayMs(10_000L))
        assertEquals(profile.baseIntervalMs, pacer.reserveDelayMs(10_000L))
        assertEquals(profile.baseIntervalMs * 2L, pacer.reserveDelayMs(10_000L))

        // Slow Telegram confirmation (>= 3.5s) proactively slows down
        val beforeSlow = pacer.currentIntervalMs()
        pacer.recordSuccess(latencyMs = 4_000L)
        val afterSlow = pacer.currentIntervalMs()
        assertTrue(afterSlow > beforeSlow)

        // Explicit flood wait slows down further
        pacer.recordFloodWait()
        val afterFlood = pacer.currentIntervalMs()
        assertTrue(afterFlood > afterSlow)

        // 7 fast confirmations do not speed up yet; 8th speeds back up smoothly
        repeat(7) { pacer.recordSuccess(latencyMs = 400L) }
        assertEquals(afterFlood, pacer.currentIntervalMs())
        pacer.recordSuccess(latencyMs = 400L)
        assertTrue(pacer.currentIntervalMs() < afterFlood)

        // Clamped within [minIntervalMs, maxIntervalMs]
        repeat(20) { pacer.recordFloodWait() }
        assertEquals(profile.maxIntervalMs, pacer.currentIntervalMs())
        repeat(250) { pacer.recordSuccess(latencyMs = 200L) }
        assertEquals(profile.minIntervalMs, pacer.currentIntervalMs())
    }

    @Test
    fun planCrossChatBatchesGroupsSameChatMatchingCaptionsAndSplitsMixedItems() {
        val candidates = buildList {
            // 12 consecutive eligible items from chat 10 -> chunk of 10 + chunk of 2
            for (i in 0 until 12) {
                add(MoveCopyQueuePlanner.CrossChatBatchCandidate(index = i, sourceChatId = 10L, canBatchForward = true))
            }
            // Different chat (single eligible before an ineligible item) -> both SingleItem
            add(MoveCopyQueuePlanner.CrossChatBatchCandidate(index = 12, sourceChatId = 20L, canBatchForward = true))
            add(MoveCopyQueuePlanner.CrossChatBatchCandidate(index = 13, sourceChatId = 20L, canBatchForward = false))
            // Item with pending sentAtMs must stay single (for crash-dedup), leaving next single item unbatched
            add(MoveCopyQueuePlanner.CrossChatBatchCandidate(index = 14, sourceChatId = 30L, canBatchForward = true, hasPendingSentAt = true))
            add(MoveCopyQueuePlanner.CrossChatBatchCandidate(index = 15, sourceChatId = 30L, canBatchForward = true))
            // Two consecutive eligible items in chat 30 after a break -> batched together
            add(MoveCopyQueuePlanner.CrossChatBatchCandidate(index = 16, sourceChatId = 30L, canBatchForward = true))
        }

        val plan = MoveCopyQueuePlanner.planCrossChatBatches(candidates)
        assertEquals(
            listOf(
                MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward(10L, (0..9).toList()),
                MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward(10L, listOf(10, 11)),
                MoveCopyQueuePlanner.CrossChatWorkUnit.SingleItem(12),
                MoveCopyQueuePlanner.CrossChatWorkUnit.SingleItem(13),
                MoveCopyQueuePlanner.CrossChatWorkUnit.SingleItem(14),
                MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward(30L, listOf(15, 16))
            ),
            plan
        )
    }

    @Test
    fun tdErrorsRetryAfterHonoursNumericRetryAfterDouble() {
        assertEquals(13, TdErrors.retryAfterSec(400, "Send failed", retryAfterSecDouble = 12.2))
        assertEquals(15, TdErrors.retryAfterSec(429, "Too Many Requests: retry after 8", retryAfterSecDouble = 15.0))
        assertEquals(20, TdErrors.retryAfterSec(429, "Too Many Requests: retry after 20", retryAfterSecDouble = 5.0))
        assertEquals(5, TdErrors.retryAfterSec(429, "Too Many Requests", retryAfterSecDouble = 0.0))
        assertNull(TdErrors.retryAfterSec(400, "BAD_REQUEST", retryAfterSecDouble = 0.0))
    }

    @Test
    fun prepareForwardChunkSortsAscendingAndDivertsDuplicateMessageIds() {
        val messageIds = mapOf(
            0 to 500L,
            1 to 200L,
            2 to 400L,
            3 to 200L, // duplicate ID must be diverted to overflow
            4 to 100L
        )
        val plan = MoveCopyQueuePlanner.prepareForwardChunk(listOf(0, 1, 2, 3, 4)) { messageIds.getValue(it) }
        assertEquals(listOf(4, 1, 2, 0), plan.sortedIndices)
        assertEquals(listOf(100L, 200L, 400L, 500L), plan.sortedMessageIds.toList())
        assertEquals(listOf(3), plan.overflowSingleIndices)
    }

    @Test
    fun canFastBatchForwardCaptionAllowsMatchingNameAndEncryptionAcrossVirtualFolderChanges() {
        // Moving from a Saved Messages virtual folder to a Channel root (different [VF:...]) stays eligible
        assertTrue(
            MoveCopyQueuePlanner.canFastBatchForwardCaption(
                existingCaption = "vacation.mp4\n[VF:vf_saved_1]\n[OTIME:1700000000000]",
                fileName = "vacation.mp4",
                isEncrypted = false
            )
        )
        // Encrypted file with matching [ENC] tag is eligible
        assertTrue(
            MoveCopyQueuePlanner.canFastBatchForwardCaption(
                existingCaption = "secret.pdf\n[ENC]\n[VF:vf_old]",
                fileName = "secret.pdf",
                isEncrypted = true
            )
        )
        // Empty caption cannot be batch-forwarded (needs caption set via SendMessage)
        assertFalse(
            MoveCopyQueuePlanner.canFastBatchForwardCaption(
                existingCaption = "",
                fileName = "photo.jpg",
                isEncrypted = false
            )
        )
        // Mismatched encryption flag or renamed filename falls back to single-item SendMessage
        assertFalse(
            MoveCopyQueuePlanner.canFastBatchForwardCaption(
                existingCaption = "secret.pdf\n[VF:vf_old]",
                fileName = "secret.pdf",
                isEncrypted = true
            )
        )
        assertFalse(
            MoveCopyQueuePlanner.canFastBatchForwardCaption(
                existingCaption = "old_name.jpg\n[VF:vf_old]",
                fileName = "renamed.jpg",
                isEncrypted = false
            )
        )
    }

    @Test
    fun forwardBatchSizeAndSameChatCaptionSkipThresholdMatchLimits() {
        assertEquals(MoveCopyQueuePlanner.CHANNEL_FORWARD_BATCH_SIZE, MoveCopyQueuePlanner.forwardBatchSize(destIsChannel = true))
        assertEquals(MoveCopyQueuePlanner.SAVED_MESSAGES_FORWARD_BATCH_SIZE, MoveCopyQueuePlanner.forwardBatchSize(destIsChannel = false))
        assertFalse(MoveCopyQueuePlanner.shouldSkipBlockingSameChatCaptionSync(1))
        assertFalse(MoveCopyQueuePlanner.shouldSkipBlockingSameChatCaptionSync(MoveCopyQueuePlanner.SAME_CHAT_INLINE_CAPTION_LIMIT))
        assertTrue(MoveCopyQueuePlanner.shouldSkipBlockingSameChatCaptionSync(MoveCopyQueuePlanner.SAME_CHAT_INLINE_CAPTION_LIMIT + 1))
        assertTrue(MoveCopyQueuePlanner.shouldSkipBlockingSameChatCaptionSync(1000))
    }
}
