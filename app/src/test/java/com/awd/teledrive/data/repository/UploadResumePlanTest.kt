package com.awd.teledrive.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class UploadResumePlanTest {
    @Test
    fun nothingThere_sendAgain() {
        assertEquals(UploadResumePlan.Plan(UploadResumePlan.Action.Send, emptyList()), UploadResumePlan.plan(emptyList()))
    }

    @Test
    fun sentCopy_isDone_andExtrasGo() {
        val plan = UploadResumePlan.plan(listOf(SentCopy.Failed(1), SentCopy.Sent(5), SentCopy.Sent(3), SentCopy.Pending(9)))
        assertEquals(UploadResumePlan.Action.Done(3), plan.action)
        assertEquals(setOf(1L, 5L, 9L), plan.deleteIds.toSet())
    }

    @Test
    fun pendingCopy_isWaitedFor_neverSentAgain() {
        val plan = UploadResumePlan.plan(listOf(SentCopy.Pending(7), SentCopy.Failed(2)))
        assertEquals(UploadResumePlan.Action.Wait(7), plan.action)
        assertEquals(listOf(2L), plan.deleteIds)
    }

    @Test
    fun onlyFailedCopies_deleteThemAndSend() {
        val plan = UploadResumePlan.plan(listOf(SentCopy.Failed(2), SentCopy.Failed(4)))
        assertEquals(UploadResumePlan.Action.Send, plan.action)
        assertEquals(listOf(2L, 4L), plan.deleteIds)
    }
}
