package com.awd.teledrive.data

import com.awd.teledrive.data.repository.PartCopy
import com.awd.teledrive.data.repository.SplitResumePlan
import com.awd.teledrive.data.repository.SplitResumePlan.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitResumePlanTest {
    @Test
    fun freshJobSendsPartZero() {
        val plan = SplitResumePlan.next(2, emptyList(), emptyMap())
        assertEquals(Action.Send(0), plan.action)
        assertTrue(plan.doneIds.isEmpty())
        assertTrue(plan.deleteIds.isEmpty())
    }

    @Test
    fun sentPartFoundInTelegramIsTakenEvenWithoutJournal() {
        val plan = SplitResumePlan.next(2, emptyList(), mapOf(0 to listOf(PartCopy.Sent(100))))
        assertEquals(listOf(100L), plan.doneIds)
        assertEquals(Action.Send(1), plan.action)
    }

    @Test
    fun pendingPartIsWaitedForNeverSentAgain() {
        val plan = SplitResumePlan.next(2, listOf(100L), mapOf(0 to listOf(PartCopy.Sent(100)), 1 to listOf(PartCopy.Pending(-5))))
        assertEquals(Action.Wait(1, -5), plan.action)
        assertEquals(listOf(100L), plan.doneIds)
    }

    @Test
    fun failedCopyIsDeletedAndSentAgain() {
        val plan = SplitResumePlan.next(2, listOf(100L), mapOf(1 to listOf(PartCopy.Failed(-7))))
        assertEquals(Action.Send(1), plan.action)
        assertEquals(listOf(-7L), plan.deleteIds)
        assertEquals(listOf(100L), plan.doneIds) // journal trusted when search does not show part 0 yet
    }

    @Test
    fun duplicateSentCopiesKeepTheJournalOne() {
        val plan = SplitResumePlan.next(1, listOf(200L), mapOf(0 to listOf(PartCopy.Sent(150), PartCopy.Sent(200))))
        assertEquals(Action.Complete, plan.action)
        assertEquals(listOf(200L), plan.doneIds)
        assertEquals(listOf(150L), plan.deleteIds)
    }

    @Test
    fun allPartsSentIsComplete() {
        val plan = SplitResumePlan.next(2, emptyList(), mapOf(0 to listOf(PartCopy.Sent(1)), 1 to listOf(PartCopy.Sent(2))))
        assertEquals(Action.Complete, plan.action)
        assertEquals(listOf(1L, 2L), plan.doneIds)
    }

    @Test
    fun pendingCopyOfAnArrivedPartIsRemoved() {
        val plan = SplitResumePlan.next(1, emptyList(), mapOf(0 to listOf(PartCopy.Sent(9), PartCopy.Pending(-1))))
        assertEquals(Action.Complete, plan.action)
        assertEquals(listOf(-1L), plan.deleteIds)
    }
}
