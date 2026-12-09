package com.awd.teledrive.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TdErrorsTest {
    @Test fun readsRetryAfter() = assertEquals(35, TdErrors.retryAfterSec(429, "Too Many Requests: retry after 35"))
    @Test fun readsFloodWait() = assertEquals(12, TdErrors.retryAfterSec(420, "FLOOD_WAIT_12"))
    @Test fun bare429WaitsAFewSeconds() = assertEquals(5, TdErrors.retryAfterSec(429, "Too Many Requests"))
    @Test fun otherErrorsAreNotFloodWaits() = assertNull(TdErrors.retryAfterSec(400, "MESSAGE_TOO_LONG"))
    @Test fun zeroBecomesOneSecond() = assertEquals(1, TdErrors.retryAfterSec(429, "retry after 0"))
}
