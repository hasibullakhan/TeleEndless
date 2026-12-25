package com.awd.teledrive.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferBatchTrackerTest {

    @Test
    fun hundredFileBatch_100MB_halfUploaded_shows50PercentAndNeverDropsToZeroWhenLaneFinishes() {
        val tracker = TransferBatchSessionTracker(isDownload = false)
        val mb = 1_000_000L

        // Start 100 files of 1 MB each: 3 running, 97 waiting
        val initial = (1..100).map { i ->
            BatchTrackableItem(
                key = "f_$i",
                fileName = "photo_$i.jpg",
                totalBytes = mb,
                doneBytes = 0L,
                progress = 0f,
                state = if (i <= 3) BatchItemState.ACTIVE_RUNNING else BatchItemState.ACTIVE_WAITING
            )
        }
        val s0 = tracker.update(initial)
        assertNotNull(s0)
        assertEquals(0, s0!!.completedCount)
        assertEquals(100, s0.totalCount)
        assertEquals(100, s0.activeCount)
        assertEquals(100 * mb, s0.totalBytes)
        assertEquals(0L, s0.transferredBytes)
        assertEquals(0, s0.percentage)

        // 49 files finished, 3 running (1 at 50%, 1 at 50%, 1 at 0% -> 50 MB total), 48 waiting
        val midpoint = (1..100).map { i ->
            when {
                i <= 49 -> BatchTrackableItem("f_$i", "photo_$i.jpg", mb, mb, 1f, BatchItemState.COMPLETED)
                i == 50 || i == 51 -> BatchTrackableItem("f_$i", "photo_$i.jpg", mb, mb / 2, 0.5f, BatchItemState.ACTIVE_RUNNING)
                i == 52 -> BatchTrackableItem("f_$i", "photo_$i.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_RUNNING)
                else -> BatchTrackableItem("f_$i", "photo_$i.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            }
        }
        val sMid = tracker.update(midpoint)
        assertNotNull(sMid)
        assertEquals(49, sMid!!.completedCount)
        assertEquals(100, sMid.totalCount)
        assertEquals(50 * mb, sMid.transferredBytes)
        assertEquals(50, sMid.percentage)

        // Lane 50 finishes and lane 53 starts at 0% — percentage MUST NOT drop to 0%!
        val nextTick = (1..100).map { i ->
            when {
                i <= 50 -> BatchTrackableItem("f_$i", "photo_$i.jpg", mb, mb, 1f, BatchItemState.COMPLETED)
                i == 51 -> BatchTrackableItem("f_$i", "photo_$i.jpg", mb, mb / 2, 0.5f, BatchItemState.ACTIVE_RUNNING)
                i == 52 || i == 53 -> BatchTrackableItem("f_$i", "photo_$i.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_RUNNING)
                else -> BatchTrackableItem("f_$i", "photo_$i.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            }
        }
        val sNext = tracker.update(nextTick)
        assertNotNull(sNext)
        assertEquals(50, sNext!!.completedCount)
        assertEquals(100, sNext.totalCount)
        assertTrue(sNext.transferredBytes >= sMid.transferredBytes)
        assertEquals(50, sNext.percentage)
    }

    @Test
    fun hundredGigabyteBatch_tracksExactByteWeightedPercentages() {
        val tracker = TransferBatchSessionTracker(isDownload = false)
        val gb = 1_000_000_000L

        // 10 files of 10 GB each = 100 GB total. 1 GB uploaded on file 1 -> 1%.
        val tick1 = (1..10).map { i ->
            if (i == 1) {
                BatchTrackableItem("v_$i", "video_$i.mkv", 10 * gb, 1 * gb, 0.1f, BatchItemState.ACTIVE_RUNNING)
            } else {
                BatchTrackableItem("v_$i", "video_$i.mkv", 10 * gb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            }
        }
        val s1 = tracker.update(tick1)!!
        assertEquals(0, s1.completedCount)
        assertEquals(10, s1.totalCount)
        assertEquals(1 * gb, s1.transferredBytes)
        assertEquals(100 * gb, s1.totalBytes)
        assertEquals(1, s1.percentage)

        // 2 files finished (20 GB) -> 20%.
        val tick2 = (1..10).map { i ->
            when {
                i <= 2 -> BatchTrackableItem("v_$i", "video_$i.mkv", 10 * gb, 10 * gb, 1f, BatchItemState.COMPLETED)
                i == 3 -> BatchTrackableItem("v_$i", "video_$i.mkv", 10 * gb, 0L, 0f, BatchItemState.ACTIVE_RUNNING)
                else -> BatchTrackableItem("v_$i", "video_$i.mkv", 10 * gb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            }
        }
        val s2 = tracker.update(tick2)!!
        assertEquals(2, s2.completedCount)
        assertEquals(10, s2.totalCount)
        assertEquals(20 * gb, s2.transferredBytes)
        assertEquals(20, s2.percentage)

        // 99.8% done while file 10 is still active -> capped at 99% until all finish.
        val tick99 = (1..10).map { i ->
            if (i <= 9) {
                BatchTrackableItem("v_$i", "video_$i.mkv", 10 * gb, 10 * gb, 1f, BatchItemState.COMPLETED)
            } else {
                BatchTrackableItem("v_$i", "video_$i.mkv", 10 * gb, (9.9 * gb).toLong(), 0.99f, BatchItemState.ACTIVE_RUNNING)
            }
        }
        val s99 = tracker.update(tick99)!!
        assertEquals(9, s99.completedCount)
        assertEquals(99, s99.percentage)
    }

    @Test
    fun preExistingCompletedItemsFromEarlierBatch_areIgnoredInNewBatch() {
        val tracker = TransferBatchSessionTracker(isDownload = true)
        val mb = 1_000_000L

        val oldCompleted = (1..20).map { i ->
            BatchTrackableItem("old_$i", "old_$i.pdf", mb, mb, 1f, BatchItemState.COMPLETED)
        }
        // No active items -> null
        assertNull(tracker.update(oldCompleted))

        // New batch of 5 files starts while 20 old completed items remain in TransferRepository
        val newActive = (1..5).map { i ->
            BatchTrackableItem("new_$i", "new_$i.pdf", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
        }
        val s = tracker.update(oldCompleted + newActive)!!
        assertEquals(0, s.completedCount)
        assertEquals(5, s.totalCount)
        assertEquals(5 * mb, s.totalBytes)
        assertEquals(true, s.isDownload)
    }

    @Test
    fun keyMigrationAliases_foldWithoutDoubleCounting() {
        val tracker = TransferBatchSessionTracker(isDownload = false)
        val mb = 2_000_000L

        // Frame 1: Incoming placeholders inc_1, inc_2
        val s1 = tracker.update(
            listOf(
                BatchTrackableItem("inc_1", "a.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING),
                BatchTrackableItem("inc_2", "b.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            )
        )!!
        assertEquals(2, s1.totalCount)

        // Frame 2: inc_1 bound to up_1, then up_1 migrated to remote_1 and completed
        val aliases = mapOf("inc_1" to "up_1", "up_1" to "remote_1", "inc_2" to "up_2")
        val s2 = tracker.update(
            listOf(
                BatchTrackableItem("remote_1", "a.jpg", mb, mb, 1f, BatchItemState.COMPLETED),
                BatchTrackableItem("up_2", "b.jpg", mb, mb / 2, 0.5f, BatchItemState.ACTIVE_RUNNING)
            ),
            keyAliases = aliases
        )!!
        assertEquals(1, s2.completedCount)
        assertEquals(2, s2.totalCount)
        assertEquals(3 * mb / 2, s2.transferredBytes)
        assertEquals(75, s2.percentage)
    }

    @Test
    fun cancellingOrFailingItem_keepsFixedTotals_tracksSeparateIssues_andAutoExpiresIn2500ms() {
        var nowMs = 10_000L
        val tracker = TransferBatchSessionTracker(
            isDownload = false,
            clockMs = { nowMs },
            terminalDisplayMs = 2_500L
        )

        // 4 zero-byte files: indeterminate while running (percent never calculated from file count, Q3)
        val s0 = tracker.update(
            listOf(
                BatchTrackableItem("z1", "empty1.txt", 0L, 0L, 0f, BatchItemState.ACTIVE_RUNNING),
                BatchTrackableItem("z2", "empty2.txt", 0L, 0L, 0f, BatchItemState.ACTIVE_WAITING),
                BatchTrackableItem("z3", "empty3.txt", 0L, 0L, 0f, BatchItemState.ACTIVE_WAITING),
                BatchTrackableItem("z4", "empty4.txt", 0L, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            )
        )!!
        assertEquals(4, s0.totalCount)
        assertEquals(0L, s0.totalBytes)
        assertEquals(true, s0.isIndeterminate)
        assertEquals(0, s0.percentage)

        // z1 completes, z2 fails, z3 & z4 still active -> total stays 4 (never shrinks to 3), failed=1 separate
        val s1 = tracker.update(
            listOf(
                BatchTrackableItem("z1", "empty1.txt", 0L, 0L, 1f, BatchItemState.COMPLETED),
                BatchTrackableItem("z2", "empty2.txt", 0L, 0L, 0f, BatchItemState.FAILED),
                BatchTrackableItem("z3", "empty3.txt", 0L, 0L, 0f, BatchItemState.ACTIVE_RUNNING),
                BatchTrackableItem("z4", "empty4.txt", 0L, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            )
        )!!
        assertEquals(1, s1.completedCount)
        assertEquals(4, s1.totalCount)
        assertEquals(1, s1.failedCount)
        assertEquals(true, s1.isIndeterminate)
        assertEquals(0, s1.percentage)

        // Remaining items cancelled -> honest terminal PARTIAL/CANCELLED card held for ~2.5s (Q4), never fake 100%
        val terminalItems = listOf(
            BatchTrackableItem("z1", "empty1.txt", 0L, 0L, 1f, BatchItemState.COMPLETED),
            BatchTrackableItem("z2", "empty2.txt", 0L, 0L, 0f, BatchItemState.FAILED),
            BatchTrackableItem("z3", "empty3.txt", 0L, 0L, 0f, BatchItemState.CANCELLED),
            BatchTrackableItem("z4", "empty4.txt", 0L, 0L, 0f, BatchItemState.CANCELLED)
        )
        val sTerm = tracker.update(terminalItems)!!
        assertEquals(true, sTerm.isTerminal)
        assertEquals(1, sTerm.completedCount)
        assertEquals(4, sTerm.totalCount)
        assertEquals(1, sTerm.failedCount)
        assertEquals(2, sTerm.cancelledCount)
        assertTrue(sTerm.percentage < 100)

        // Still visible at t + 2,499 ms
        nowMs += 2_499L
        assertNotNull(tracker.update(terminalItems))

        // Auto-disappears at t + 2,500 ms (Q4)
        nowMs += 1L
        assertNull(tracker.update(terminalItems))
    }

    @Test
    fun singleFileBatch_andFloatBoundaryPercentages_areExact() {
        val tracker = TransferBatchSessionTracker(isDownload = true)
        val s = tracker.update(
            listOf(
                BatchTrackableItem("only", "movie.mp4", 100_000_000L, 29_000_000L, 0.29f, BatchItemState.ACTIVE_RUNNING)
            )
        )!!
        assertEquals(1, s.totalCount)
        assertEquals("movie.mp4", s.singleFileName)
        assertEquals(29, s.percentage)

        val s57 = tracker.update(
            listOf(
                BatchTrackableItem("only", "movie.mp4", 100_000_000L, 57_000_000L, 0.57f, BatchItemState.ACTIVE_RUNNING)
            )
        )!!
        assertEquals(57, s57.percentage)
    }

    @Test
    fun addingMoreFilesMidBatch_expandsTotalCountAndBytes() {
        val tracker = TransferBatchSessionTracker(isDownload = false)
        val mb = 1_000_000L

        tracker.update(
            listOf(
                BatchTrackableItem("a", "a.jpg", mb, mb / 2, 0.5f, BatchItemState.ACTIVE_RUNNING),
                BatchTrackableItem("b", "b.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            )
        )

        // User picks 2 more files while "a" finishes
        val s = tracker.update(
            listOf(
                BatchTrackableItem("a", "a.jpg", mb, mb, 1f, BatchItemState.COMPLETED),
                BatchTrackableItem("b", "b.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_RUNNING),
                BatchTrackableItem("c", "c.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING),
                BatchTrackableItem("d", "d.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            )
        )!!
        assertEquals(1, s.completedCount)
        assertEquals(4, s.totalCount)
        assertEquals(4 * mb, s.totalBytes)
        assertEquals(1 * mb, s.transferredBytes)
        assertEquals(25, s.percentage)
    }

    @Test
    fun prunedRepositoryAliasesMidBatch_keepTotalAndCompletedStableWithoutPlusMinusOneBounce() {
        val tracker = TransferBatchSessionTracker(isDownload = false)
        val mb = 2_000_000L

        // Frame 1: 3 incoming uploads start
        val s1 = tracker.update(
            listOf(
                BatchTrackableItem("inc_1", "a.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_RUNNING),
                BatchTrackableItem("inc_2", "b.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING),
                BatchTrackableItem("inc_3", "c.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            )
        )!!
        assertEquals(0, s1.completedCount)
        assertEquals(3, s1.totalCount)

        // Frame 2: inc_1 bound to up_1 -> remote_1 and finishes; aliases still contain up_1 -> remote_1
        val s2 = tracker.update(
            listOf(
                BatchTrackableItem("remote_1", "a.jpg", mb, mb, 1f, BatchItemState.COMPLETED),
                BatchTrackableItem("up_2", "b.jpg", mb, mb / 2, 0.5f, BatchItemState.ACTIVE_RUNNING),
                BatchTrackableItem("inc_3", "c.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            ),
            keyAliases = mapOf("inc_1" to "up_1", "up_1" to "remote_1", "inc_2" to "up_2")
        )!!
        assertEquals(1, s2.completedCount)
        assertEquals(3, s2.totalCount)
        assertEquals(50, s2.percentage)

        // Frame 3: Repository prunes up_1 -> remote_1 on completion, while inc_1 still lingers in handover grace
        val s3 = tracker.update(
            listOf(
                BatchTrackableItem("remote_1", "a.jpg", mb, mb, 1f, BatchItemState.COMPLETED),
                BatchTrackableItem("inc_1", "a.jpg", mb, mb, 1f, BatchItemState.COMPLETED),
                BatchTrackableItem("up_2", "b.jpg", mb, mb / 2, 0.5f, BatchItemState.ACTIVE_RUNNING),
                BatchTrackableItem("inc_3", "c.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            ),
            keyAliases = mapOf("inc_1" to "up_1", "inc_2" to "up_2")
        )!!
        // Session-sticky aliases MUST fold inc_1 -> up_1 -> remote_1 so total stays 3 (never 4 -> 3)!
        assertEquals(1, s3.completedCount)
        assertEquals(3, s3.totalCount)
        assertEquals(50, s3.percentage)

        // Frame 4: inc_1 disappears after handover grace — counts MUST stay rock solid at 1 / 3
        val s4 = tracker.update(
            listOf(
                BatchTrackableItem("remote_1", "a.jpg", mb, mb, 1f, BatchItemState.COMPLETED),
                BatchTrackableItem("up_2", "b.jpg", mb, mb * 3 / 4, 0.75f, BatchItemState.ACTIVE_RUNNING),
                BatchTrackableItem("inc_3", "c.jpg", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            ),
            keyAliases = mapOf("inc_2" to "up_2")
        )!!
        assertEquals(1, s4.completedCount)
        assertEquals(3, s4.totalCount)
        assertTrue(s4.percentage >= s3.percentage)
    }

    @Test
    fun laggingActiveItemSnapshot_neverTicksTransferredBytesBackwards() {
        val tracker = TransferBatchSessionTracker(isDownload = true)
        val mb = 10_000_000L

        val s1 = tracker.update(
            listOf(
                BatchTrackableItem("dl_1", "big.zip", mb, 6_000_000L, 0.6f, BatchItemState.ACTIVE_RUNNING),
                BatchTrackableItem("dl_2", "big2.zip", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            )
        )!!
        assertEquals(30, s1.percentage)

        // Suppose a lagging snapshot briefly reports 40% instead of 60% for dl_1
        val s2 = tracker.update(
            listOf(
                BatchTrackableItem("dl_1", "big.zip", mb, 4_000_000L, 0.4f, BatchItemState.ACTIVE_RUNNING),
                BatchTrackableItem("dl_2", "big2.zip", mb, 0L, 0f, BatchItemState.ACTIVE_WAITING)
            )
        )!!
        assertEquals(6_000_000L, s2.transferredBytes)
        assertEquals(30, s2.percentage)
    }
}

