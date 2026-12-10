package com.awd.teledrive.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadLaneSchedulerTest {

    @Test
    fun isBigFile_respects256MiBThresholdAndSplitFlag() {
        val threshold = UploadLaneScheduler.BIG_FILE_THRESHOLD_BYTES
        assertEquals(256L * 1024L * 1024L, threshold)
        assertFalse(UploadLaneScheduler.isBigFile(threshold - 1L, isSplit = false))
        assertTrue(UploadLaneScheduler.isBigFile(threshold, isSplit = false))
        assertTrue(UploadLaneScheduler.isBigFile(1024L, isSplit = true))
    }

    @Test
    fun threeSmallUploadsStartInParallel_fourthWaitsFifo() {
        val scheduler = UploadLaneScheduler()
        assertTrue(scheduler.enqueue("s1", isBig = false))
        assertTrue(scheduler.enqueue("s2", isBig = false))
        assertTrue(scheduler.enqueue("s3", isBig = false))
        assertTrue(scheduler.enqueue("s4", isBig = false))
        assertTrue(scheduler.enqueue("s5", isBig = false))

        val firstBatch = scheduler.pickNextToStart().map { it.key }
        assertEquals(listOf("s1", "s2", "s3"), firstBatch)
        assertEquals(3, scheduler.activeCount())
        assertEquals(3, scheduler.activeSmallCount())
        assertEquals(0, scheduler.activeBigCount())
        assertEquals(listOf("s4", "s5"), scheduler.queuedKeys())

        // No more lanes open yet
        assertTrue(scheduler.pickNextToStart().isEmpty())

        // Finishing one opens a lane for s4 (FIFO)
        assertTrue(scheduler.markFinished("s2"))
        assertEquals(listOf("s4"), scheduler.pickNextToStart().map { it.key })
        assertEquals(listOf("s5"), scheduler.queuedKeys())
    }

    @Test
    fun oneBigAndTwoSmallRunInParallel_secondBigWaitsWhileSmallKeepsFlowing() {
        val scheduler = UploadLaneScheduler()
        scheduler.enqueue("big1", isBig = true)
        scheduler.enqueue("big2", isBig = true)
        scheduler.enqueue("s1", isBig = false)
        scheduler.enqueue("s2", isBig = false)
        scheduler.enqueue("s3", isBig = false)

        // big1 takes the 1 big lane; big2 is skipped so s1 and s2 immediately take the 2 small lanes
        val started = scheduler.pickNextToStart().map { it.key }
        assertEquals(listOf("big1", "s1", "s2"), started)
        assertEquals(1, scheduler.activeBigCount())
        assertEquals(2, scheduler.activeSmallCount())
        assertEquals(listOf("big2", "s3"), scheduler.queuedKeys())

        // When s1 finishes while big1 is still running, s3 starts (big2 still waits)
        assertTrue(scheduler.markFinished("s1"))
        val next = scheduler.pickNextToStart().map { it.key }
        assertEquals(listOf("s3"), next)
        assertEquals(1, scheduler.activeBigCount())
        assertEquals(2, scheduler.activeSmallCount())
        assertEquals(listOf("big2"), scheduler.queuedKeys())
    }

    @Test
    fun completingBigStartsNextWaitingBigInFifoOrder() {
        val scheduler = UploadLaneScheduler()
        scheduler.enqueue("big1", isBig = true)
        scheduler.enqueue("big2", isBig = true)
        scheduler.enqueue("big3", isBig = true)

        assertEquals(listOf("big1"), scheduler.pickNextToStart().map { it.key })
        assertEquals(1, scheduler.activeBigCount())
        assertEquals(listOf("big2", "big3"), scheduler.queuedKeys())

        assertTrue(scheduler.markFinished("big1"))
        assertEquals(listOf("big2"), scheduler.pickNextToStart().map { it.key })
        assertEquals(1, scheduler.activeBigCount())
        assertEquals(listOf("big3"), scheduler.queuedKeys())
    }

    @Test
    fun renamePreservesActiveLaneClassAndQueueOrder() {
        val scheduler = UploadLaneScheduler()
        scheduler.enqueue("big_tmp", isBig = true)
        scheduler.enqueue("s1", isBig = false)
        scheduler.enqueue("s2", isBig = false)
        scheduler.enqueue("q1_tmp", isBig = false)
        scheduler.enqueue("q2", isBig = false)

        scheduler.pickNextToStart()
        scheduler.rename("big_tmp", "big_real")
        scheduler.rename("q1_tmp", "q1_real")

        assertTrue(scheduler.isActive("big_real"))
        assertFalse(scheduler.isActive("big_tmp"))
        assertEquals(1, scheduler.activeBigCount())
        assertEquals(listOf("q1_real", "q2"), scheduler.queuedKeys())

        // Releasing big_real frees the big lane properly
        assertTrue(scheduler.markFinished("big_real"))
        assertEquals(0, scheduler.activeBigCount())
        assertEquals(listOf("q1_real"), scheduler.pickNextToStart().map { it.key })
    }

    @Test
    fun cancelQueuedVsActiveFreesLane() {
        val scheduler = UploadLaneScheduler()
        scheduler.enqueue("s1", isBig = false)
        scheduler.enqueue("s2", isBig = false)
        scheduler.enqueue("s3", isBig = false)
        scheduler.enqueue("s4", isBig = false)
        scheduler.enqueue("s5", isBig = false)
        scheduler.pickNextToStart()

        assertEquals(UploadLaneScheduler.CancelResult.REMOVED_FROM_QUEUE, scheduler.cancel("s4"))
        assertEquals(UploadLaneScheduler.CancelResult.NOT_FOUND, scheduler.cancel("missing"))
        assertEquals(UploadLaneScheduler.CancelResult.WAS_ACTIVE, scheduler.cancel("s1"))

        assertEquals(2, scheduler.activeCount())
        assertEquals(listOf("s5"), scheduler.pickNextToStart().map { it.key })
    }

    @Test
    fun duplicateEnqueueIsIgnored() {
        val scheduler = UploadLaneScheduler()
        assertTrue(scheduler.enqueue("dup", isBig = false))
        assertFalse(scheduler.enqueue("dup", isBig = false))
        scheduler.pickNextToStart()
        assertFalse(scheduler.enqueue("dup", isBig = true))
    }

    @Test
    fun clearReturnsWaitingKeysAndResetsToIdle() {
        val scheduler = UploadLaneScheduler()
        scheduler.enqueue("s1", isBig = false)
        scheduler.enqueue("s2", isBig = false)
        scheduler.enqueue("s3", isBig = false)
        scheduler.enqueue("s4", isBig = false)
        scheduler.pickNextToStart()

        val waiting = scheduler.clear()
        assertEquals(listOf("s4"), waiting)
        assertTrue(scheduler.isIdle())
        assertEquals(0, scheduler.activeCount())
        assertEquals(0, scheduler.queuedCount())
    }
}
