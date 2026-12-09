package com.awd.teledrive.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryPaginationGuardTest {

    @Test
    fun strictlyDecreasingIds_continueBeyondOld200kCap() {
        val guard = HistoryPaginationGuard()
        var pages = 0
        var id = 300_000L
        while (id > 0L) {
            val step = guard.nextStep(id)
            assertEquals(HistoryPaginationGuard.Step.Continue(id), step)
            pages++
            id -= 100L
        }
        assertEquals(3_000, pages) // 300,000 messages = 3,000 pages of 100
        assertEquals(HistoryPaginationGuard.Step.Stop, guard.nextStep(0L))
    }

    @Test
    fun repeatedOrIncreasingOrNullId_stopsImmediately() {
        val guard = HistoryPaginationGuard()
        assertEquals(HistoryPaginationGuard.Step.Continue(500L), guard.nextStep(500L))
        assertEquals(HistoryPaginationGuard.Step.Stop, guard.nextStep(500L))
        assertEquals(HistoryPaginationGuard.Step.Stop, guard.nextStep(600L))
        assertEquals(HistoryPaginationGuard.Step.Stop, guard.nextStep(null))
        assertEquals(HistoryPaginationGuard.Step.Stop, guard.nextStep(-1L))
    }
}
