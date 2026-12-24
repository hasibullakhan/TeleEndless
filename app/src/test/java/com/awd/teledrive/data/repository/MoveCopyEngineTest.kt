package com.awd.teledrive.data.repository

import com.awd.teledrive.domain.model.VirtualFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoveCopyEngineTest {

    @Test
    fun classifyTdErrorSeparatesFloodProtectedCaptionNotFoundPermissionAndNetwork() {
        val flood = MoveCopyEngine.classifyTdError(429, "Too Many Requests: retry after 27")
        assertEquals(MoveCopyErrorKind.FLOOD_WAIT, flood.kind)
        assertTrue(flood.retryable)
        assertEquals(27, flood.retryAfterSec)

        val prot = MoveCopyEngine.classifyTdError(400, "CHAT_FORWARDS_RESTRICTED")
        assertEquals(MoveCopyErrorKind.PROTECTED_CONTENT, prot.kind)
        assertFalse(prot.retryable)
        assertTrue(prot.userReason.contains("protected content", ignoreCase = true))

        val cap = MoveCopyEngine.classifyTdError(400, "MEDIA_CAPTION_TOO_LONG")
        assertEquals(MoveCopyErrorKind.CAPTION_LIMIT, cap.kind)
        assertFalse(cap.retryable)

        val notFound = MoveCopyEngine.classifyTdError(404, "MESSAGE_NOT_FOUND")
        assertEquals(MoveCopyErrorKind.NOT_FOUND, notFound.kind)
        assertFalse(notFound.retryable)

        val perm = MoveCopyEngine.classifyTdError(403, "CHAT_WRITE_FORBIDDEN")
        assertEquals(MoveCopyErrorKind.PERMISSION_DENIED, perm.kind)
        assertFalse(perm.retryable)

        val net = MoveCopyEngine.classifyTdError(0, "Connection reset by peer")
        assertEquals(MoveCopyErrorKind.NETWORK, net.kind)
        assertTrue(net.retryable)
    }

    @Test
    fun fitCaptionPreservingMarkersPreservesAllAppTagsAndSurrogatePairs() {
        val prefix = "My very long description " + "🔥".repeat(600)
        val caption = "$prefix\n[TD_SPLIT|ID:abc|PART:1/3|NAME:movie.mkv|SIZE:3000000000] [VF:vf_42] [OTIME:1700000000000] [ENC]"
        val fitted = MoveCopyEngine.fitCaptionPreservingMarkers(caption)
        assertTrue(fitted.length <= MoveCopyEngine.MAX_CAPTION_UTF16)
        assertTrue(fitted.contains("[TD_SPLIT|ID:abc|PART:1/3|NAME:movie.mkv|SIZE:3000000000]"))
        assertTrue(fitted.contains("[VF:vf_42]"))
        assertTrue(fitted.contains("[OTIME:1700000000000]"))
        assertTrue(fitted.contains("[ENC]"))
        assertFalse(Character.isHighSurrogate(fitted.last()))
        // Ensure no lone high surrogate anywhere in the string
        for (i in fitted.indices) {
            if (Character.isHighSurrogate(fitted[i])) {
                assertTrue("Unpaired high surrogate at $i", i + 1 < fitted.length && Character.isLowSurrogate(fitted[i + 1]))
            }
        }
    }

    @Test
    fun virtualFolderCycleCheckBlocksSelfAndDescendantAndAllowsSiblings() {
        val folders = listOf(
            VirtualFolder(id = "vf_a", name = "A", parentId = "0"),
            VirtualFolder(id = "vf_b", name = "B", parentId = "vf_a"),
            VirtualFolder(id = "vf_c", name = "C", parentId = "vf_b"),
            VirtualFolder(id = "vf_other", name = "Other", parentId = "0")
        ).associateBy { it.id }
        assertTrue(MoveCopyEngine.hasVirtualFolderCycle("vf_a", "vf_a", folders))
        assertTrue(MoveCopyEngine.hasVirtualFolderCycle("vf_a", "vf_b", folders))
        assertTrue(MoveCopyEngine.hasVirtualFolderCycle("vf_a", "vf_c", folders))
        assertFalse(MoveCopyEngine.hasVirtualFolderCycle("vf_a", "vf_other", folders))
        assertFalse(MoveCopyEngine.hasVirtualFolderCycle("vf_a", "0", folders))
        assertFalse(MoveCopyEngine.hasVirtualFolderCycle("vf_c", "vf_a", folders))
    }

    @Test
    fun adaptivePerChatPacerTracksBothSourceAndDestinationAndHonorsFloodWait() {
        val savedId = 100L
        val srcChannel = -1001L
        val dstChannel = -1002L
        val pacer = MoveCopyEngine.AdaptivePerChatPacer(savedMessagesChatId = savedId)

        // Saved -> Saved stays fast
        val savedDelay = pacer.reserveDelayMs(savedId, savedId, nowMs = 10_000L)
        assertEquals(0L, savedDelay)
        assertTrue(pacer.currentIntervalMs(savedId) < pacer.currentIntervalMs(srcChannel))

        // Channel flood wait applies exact wait to BOTH source and destination
        pacer.recordFloodWait(srcChannel, dstChannel, retryAfterSec = 12, nowMs = 20_000L)
        assertEquals(13, pacer.floodRemainingSec(srcChannel, dstChannel, nowMs = 20_000L))
        assertEquals(13_000L, pacer.reserveDelayMs(srcChannel, savedId, nowMs = 20_000L))
        assertEquals(13_000L, pacer.reserveDelayMs(savedId, dstChannel, nowMs = 20_000L))

        // Sustained fast confirmations ramp channel pacing back down smoothly
        val slowedInterval = pacer.currentIntervalMs(dstChannel)
        repeat(12) { pacer.recordSuccess(srcChannel, dstChannel, latencyMs = 300L) }
        assertTrue(pacer.currentIntervalMs(dstChannel) < slowedInterval)
    }

    @Test
    fun fifoBoundedMapEvictsOldestUnprotectedAndNeverEvictsProtectedKeys() {
        val protectedKeys = mutableSetOf("k2")
        val map = MoveCopyEngine.FifoBoundedMap<String, Int>(
            maxSize = 3,
            isProtected = { it in protectedKeys }
        )
        map["k1"] = 1
        map["k2"] = 2
        map["k3"] = 3
        map["k4"] = 4 // k1 evicted (oldest unprotected)
        assertNull(map["k1"])
        assertEquals(2, map["k2"])
        assertEquals(3, map["k3"])
        assertEquals(4, map["k4"])

        map["k5"] = 5 // k2 is protected, so k3 is evicted instead!
        assertEquals(2, map["k2"])
        assertNull(map["k3"])
        assertEquals(4, map["k4"])
        assertEquals(5, map["k5"])
    }

    @Test
    fun pendingSendTrackerProtectsActiveDeferredFromEviction() {
        val tracker = MoveCopyEngine.PendingSendTracker<String>(maxCompleted = 2, maxFailed = 2, maxMeta = 2)
        val k1 = SendKey("default", 100L, 1L)
        val k2 = SendKey("default", 100L, 2L)
        val k3 = SendKey("default", 100L, 3L)

        val d1 = tracker.getOrCreateDeferred(k1)
        tracker.putMeta(k1, "active_send")
        tracker.putMeta(k2, "idle_send_2")
        tracker.putMeta(k3, "idle_send_3")

        // k1 meta is protected because d1 is actively awaited; k2 should be evicted before k1
        assertEquals("active_send", tracker.removeMeta(k1))
        assertNull(tracker.removeMeta(k2))
        assertEquals("idle_send_3", tracker.removeMeta(k3))
        assertFalse(d1.isCompleted)
        tracker.removeDeferred(k1)
    }

    @Test
    fun albumMembersStayGroupedInSingleAlbumForwardUnit() {
        val candidates = listOf(
            MoveCopyQueuePlanner.CrossChatBatchCandidate(0, sourceChatId = -50L, canBatchForward = true, mediaAlbumId = 999L),
            MoveCopyQueuePlanner.CrossChatBatchCandidate(1, sourceChatId = -50L, canBatchForward = true, mediaAlbumId = 999L),
            MoveCopyQueuePlanner.CrossChatBatchCandidate(2, sourceChatId = -50L, canBatchForward = true, mediaAlbumId = 999L),
            MoveCopyQueuePlanner.CrossChatBatchCandidate(3, sourceChatId = -50L, canBatchForward = true, mediaAlbumId = 0L),
            MoveCopyQueuePlanner.CrossChatBatchCandidate(4, sourceChatId = -50L, canBatchForward = true, mediaAlbumId = 0L)
        )
        val plan = MoveCopyQueuePlanner.planCrossChatBatches(candidates)
        assertEquals(
            listOf(
                MoveCopyQueuePlanner.CrossChatWorkUnit.AlbumForward(-50L, 999L, listOf(0, 1, 2)),
                MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward(-50L, listOf(3, 4))
            ),
            plan
        )
    }

    @Test
    fun reconcileAwaitingDeleteDeletesOnlyVerifiedDestinationsAndRecopiesMissingOnes() {
        val items = listOf(
            MoveCopyJobItem(100L, 1L, fileName = "a.jpg", size = 10, mimeType = "image/jpeg", state = MoveCopyItemState.COPIED_AWAITING_DELETE, destMessageId = 501L),
            MoveCopyJobItem(100L, 2L, fileName = "b.jpg", size = 10, mimeType = "image/jpeg", state = MoveCopyItemState.COPIED_AWAITING_DELETE, destMessageId = 502L),
            MoveCopyJobItem(100L, 3L, fileName = "c.jpg", size = 10, mimeType = "image/jpeg", state = MoveCopyItemState.COPIED_AWAITING_DELETE, destMessageId = null),
            MoveCopyJobItem(100L, 4L, fileName = "d.jpg", size = 10, mimeType = "image/jpeg", state = MoveCopyItemState.PENDING)
        )
        val awaiting = items.mapIndexedNotNull { idx, it ->
            if (it.state == MoveCopyItemState.COPIED_AWAITING_DELETE) idx to it.destMessageId else null
        }
        val rec = MoveCopyEngine.reconcileAwaitingDelete(awaiting, liveDestIds = setOf(501L))
        assertEquals(listOf(0), rec.readyToDeleteIndices)
        assertEquals(listOf(1, 2), rec.missingDestToRecopyIndices)
    }

    @Test
    fun manualResumeCapsRepeatedZeroProgressAttemptsToPreventInfiniteLoops() {
        var job = MoveCopyJob(
            jobId = "mc_manual",
            slot = "default",
            isCopy = false,
            destChatId = -200L,
            destVirtualId = "0",
            destLabel = "Archive",
            createdAt = 1000L,
            items = listOf(MoveCopyJobItem(100L, 1L, fileName = "x.pdf", size = 100, mimeType = "application/pdf")),
            lastLaunchProgressCount = 0,
            pausedDueToCrash = true
        )
        // Allowed up to MAX_CONSECUTIVE_CRASH_RESUMES + 1 zero-progress manual retries
        repeat(MoveCopyQueuePlanner.MAX_CONSECUTIVE_CRASH_RESUMES + 1) {
            val d = MoveCopyQueuePlanner.evaluateManualResume(job)
            assertTrue(d is MoveCopyQueuePlanner.ResumeLaunchDecision.Launch)
            job = (d as MoveCopyQueuePlanner.ResumeLaunchDecision.Launch).updatedJob
        }
        // Next zero-progress manual resume pauses cleanly with report instead of infinite loop
        val stopped = MoveCopyQueuePlanner.evaluateManualResume(job)
        assertTrue(stopped is MoveCopyQueuePlanner.ResumeLaunchDecision.AbortCrashLoop)
        val pausedJob = (stopped as MoveCopyQueuePlanner.ResumeLaunchDecision.AbortCrashLoop).updatedJob
        assertTrue(pausedJob.pausedDueToCrash)
        assertTrue(pausedJob.pauseReason.contains("zero-progress", ignoreCase = true))
    }

    @Test
    fun completionSummaryAndPerItemVirtualIdAndRateEstimatorWorkAccurately() {
        assertEquals(
            "Moved 12 item(s) to Work",
            MoveCopyEngine.formatCompletionSummary(false, 12, 0, emptyMap(), "Work")
        )
        assertEquals(
            "Copied 8 item(s) to Backup · 2 skipped (Source chat has protected content)",
            MoveCopyEngine.formatCompletionSummary(
                isCopy = true,
                doneCount = 8,
                skippedCount = 2,
                skipReasons = mapOf("Source chat has protected content" to 2),
                destLabel = "Backup"
            )
        )
        assertEquals(
            "Could not move 3 item(s) (Original file was deleted)",
            MoveCopyEngine.formatCompletionSummary(
                isCopy = false,
                doneCount = 0,
                skippedCount = 3,
                skipReasons = mapOf("Original file was deleted" to 3),
                destLabel = "Root"
            )
        )

        val job = MoveCopyJob(
            jobId = "mc_nested",
            slot = "default",
            isCopy = true,
            destChatId = 100L,
            destVirtualId = "vf_parent",
            destLabel = "Parent",
            createdAt = 1L,
            items = listOf(
                MoveCopyJobItem(100L, 1L, fileName = "root.txt", size = 1, mimeType = "text/plain", destVirtualId = null),
                MoveCopyJobItem(100L, 2L, fileName = "nested.txt", size = 1, mimeType = "text/plain", destVirtualId = "vf_child")
            )
        )
        assertEquals("vf_parent", job.effectiveDestVirtualIdFor(job.items[0]))
        assertEquals("vf_child", job.effectiveDestVirtualIdFor(job.items[1]))

        val estimator = MoveCopyEngine.TransferRateEstimator(startedAtMs = 1_000L, initialCompleted = 0)
        val (rate, eta) = estimator.estimate(completed = 20, total = 100, nowMs = 11_000L)
        assertEquals(2.0f, rate, 0.01f)
        assertEquals(40, eta)
        assertEquals(2, MoveCopyEngine.workerCountFor(List(10) { 1024L }, sourceIsChannel = true, destIsChannel = false, resumed = false))
        assertEquals(1, MoveCopyEngine.workerCountFor(List(10) { MoveCopyEngine.LARGE_MEDIA_THRESHOLD_BYTES + 1L }, sourceIsChannel = true, destIsChannel = false, resumed = false))
        assertEquals(4, MoveCopyEngine.workerCountFor(List(10) { 1024L }, sourceIsChannel = false, destIsChannel = false, resumed = false))
    }
}
