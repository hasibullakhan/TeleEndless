package com.awd.teledrive.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadResumePlanTest {
    private fun sampleJob(
        encrypt: Boolean = false,
        createdAt: Long = 1_700_000_000_000L,
        sentAt: Long = 1_700_000_600_000L, // 10 min after createdAt
        size: Long = 4096L,
        sentCaption: String = "photo.jpg [OTIME:1700000000000]"
    ) = UploadJob(
        key = "up_test",
        slot = "default",
        fileName = "photo.jpg",
        chatId = 123L,
        virtualFolderId = "0",
        encrypt = encrypt,
        originalTimestampMillis = 1_700_000_000_000L,
        size = size,
        sourcePath = "/tmp/photo.jpg",
        caption = sentCaption.removeSuffix(" [ENC]"),
        createdAt = createdAt,
        sentCaption = sentCaption,
        sentAt = sentAt
    )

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

    @Test
    fun encryptedReupload_doesNotMatchOneHourOldCopy() {
        val job = sampleJob(
            encrypt = true,
            sentAt = 1_700_003_600_000L,
            sentCaption = "secret.pdf [ENC]"
        )
        val oneHourEarlierSec = (job.sentAt / 1000L) - 3600L
        assertFalse(
            UploadResumePlan.matchesCopy(
                job = job,
                messageDateSec = oneHourEarlierSec,
                messageCaption = "secret.pdf [ENC]",
                messageSize = 9999L // encrypted size differs from plaintext source size
            )
        )
    }

    @Test
    fun encryptedCopyWithinSlackWindow_matchesEvenWhenSizeDiffers() {
        val job = sampleJob(
            encrypt = true,
            sentAt = 1_700_003_600_000L,
            sentCaption = "secret.pdf [ENC]"
        )
        val withinSlackSec = (job.sentAt / 1000L) - 60L
        assertTrue(
            UploadResumePlan.matchesCopy(
                job = job,
                messageDateSec = withinSlackSec,
                messageCaption = "secret.pdf [ENC]",
                messageSize = job.size + 64L
            )
        )
    }

    @Test
    fun plainCopyRequiresExactSizeAndWindow() {
        val job = sampleJob(encrypt = false, size = 4096L)
        val okSec = (job.sentAt / 1000L) - 10L
        assertTrue(UploadResumePlan.matchesCopy(job, okSec, job.sentCaption!!, 4096L))
        assertFalse(UploadResumePlan.matchesCopy(job, okSec, job.sentCaption!!, 4097L))
        assertEquals((job.sentAt / 1000L) - UploadResumePlan.COPY_WINDOW_SLACK_SEC, UploadResumePlan.searchCutoffSec(job))
    }

    @Test
    fun emptyZeroPlaceholderMatchesOneByteOnTelegram() {
        val job = sampleJob(
            encrypt = false,
            size = 0L,
            sentCaption = "blank.txt [OTIME:1700000000000] [EMPTY0]"
        )
        val okSec = (job.sentAt / 1000L) - 5L
        assertTrue(UploadResumePlan.matchesCopy(job, okSec, job.sentCaption!!, 1L))
        assertFalse(UploadResumePlan.matchesCopy(job, okSec, job.sentCaption!!, 2L))
    }
}
