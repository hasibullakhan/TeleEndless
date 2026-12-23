package com.awd.teledrive.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryTelegramOutcomeTest {

    @Test
    fun resolveSendErrorPreservesNumericRetryAfterForFloodWaits() {
        val resolved = GalleryTelegram.resolveSendError(
            errorCode = 400,
            errorMessage = "Send failed",
            retryAfterSecDouble = 17.3
        )
        assertEquals(429, resolved.code)
        assertEquals(18, resolved.retryAfterSec)
        assertTrue(resolved.message.contains("retry after 18"))

        // Feeding resolved code/message into TelegramError preserves retryAfterSec
        val ex = GalleryTelegram.TelegramError(resolved.code, resolved.message)
        assertEquals(18, ex.retryAfterSec)
    }

    @Test
    fun resolveSendErrorKeepsExistingTelegramErrorDetails() {
        val flood = GalleryTelegram.resolveSendError(
            errorCode = 429,
            errorMessage = "Too Many Requests: retry after 42",
            retryAfterSecDouble = 0.0
        )
        assertEquals(429, flood.code)
        assertEquals(42, flood.retryAfterSec)
        assertEquals("Too Many Requests: retry after 42", flood.message)

        val realErr = GalleryTelegram.resolveSendError(
            errorCode = 403,
            errorMessage = "CHAT_WRITE_FORBIDDEN",
            retryAfterSecDouble = 0.0
        )
        assertEquals(403, realErr.code)
        assertEquals("CHAT_WRITE_FORBIDDEN", realErr.message)
        assertNull(realErr.retryAfterSec)

        val fallback = GalleryTelegram.resolveSendError(0, null, 0.0)
        assertEquals(400, fallback.code)
        assertEquals("Send failed", fallback.message)
        assertNull(fallback.retryAfterSec)
    }

    @Test
    fun classifySendingStateRecognizesSentFailedAndPending() {
        assertEquals(
            GalleryTelegram.PollMessageDecision.SENT,
            GalleryTelegram.classifySendingState(hasSendingState = false, isFailedState = false)
        )
        assertEquals(
            GalleryTelegram.PollMessageDecision.FAILED,
            GalleryTelegram.classifySendingState(hasSendingState = true, isFailedState = true)
        )
        assertEquals(
            GalleryTelegram.PollMessageDecision.PENDING,
            GalleryTelegram.classifySendingState(hasSendingState = true, isFailedState = false)
        )
    }

    @Test
    fun isMessageDisappearedErrorDistinguishesNotFoundFromTransientErrors() {
        assertTrue(GalleryTelegram.isMessageDisappearedError(404, "Not Found"))
        assertTrue(GalleryTelegram.isMessageDisappearedError(400, "Message not found"))
        assertTrue(GalleryTelegram.isMessageDisappearedError(400, "MESSAGE_ID_INVALID"))

        assertFalse(GalleryTelegram.isMessageDisappearedError(429, "Too Many Requests: retry after 12"))
        assertFalse(GalleryTelegram.isMessageDisappearedError(500, "INTERNAL"))
        assertFalse(GalleryTelegram.isMessageDisappearedError(502, "Bad Gateway"))
        assertFalse(GalleryTelegram.isMessageDisappearedError(0, "Network error"))
    }
}
