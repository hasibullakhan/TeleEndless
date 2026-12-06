package com.awd.teledrive.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CachePlanTest {
    private fun e(owner: String, size: Long, t: Long) = CachePlan.Entry(owner, size, t, "$owner-$t")

    @Test
    fun underTheLimitNothingGoes() {
        val r = CachePlan.plan(listOf(e("a", 100, 1), e("a", 100, 2)), budget = 500)
        assertTrue(r.remove.isEmpty())
        assertEquals(200, r.keptBytes)
    }

    @Test
    fun oldestGoFirstNewestStay() {
        val files = listOf(e("a", 100, 1), e("a", 100, 2), e("a", 100, 3), e("a", 100, 4), e("a", 100, 5))
        val r = CachePlan.plan(files, budget = 300)
        assertEquals(listOf(1L, 2L), r.remove.map { it.modifiedMs })
        assertEquals(300, r.keptBytes)
    }

    @Test
    fun oneLimitForAllOwners() {
        val files = listOf(e("acc1", 200, 1), e("app", 200, 2), e("acc2", 200, 3))
        val r = CachePlan.plan(files, budget = 400)
        assertEquals(listOf("acc1"), r.remove.map { it.owner })
        assertEquals(0L, r.keptBytesByOwner["acc1"])
        assertEquals(200L, r.keptBytesByOwner["app"])
        assertEquals(200L, r.keptBytesByOwner["acc2"])
    }

    @Test
    fun aBigOldFileDoesNotPushOutNewerSmallOnes() {
        val files = listOf(e("a", 1000, 1), e("a", 10, 2), e("a", 10, 3))
        val r = CachePlan.plan(files, budget = 100)
        assertEquals(listOf(1L), r.remove.map { it.modifiedMs })
    }

    @Test
    fun filesBeingWrittenAreProtected() {
        val files = listOf(e("a", 300, 10), e("a", 300, 1))
        val r = CachePlan.plan(files, budget = 100, protectNewerThanMs = 5)
        assertEquals(listOf(1L), r.remove.map { it.modifiedMs })
        assertEquals(300, r.keptBytes)
    }

    @Test
    fun zeroBudgetRemovesEverythingOld() {
        val r = CachePlan.plan(listOf(e("a", 1, 1), e("b", 1, 2)), budget = 0)
        assertEquals(2, r.remove.size)
    }

    @Test
    fun previewsStayLongerThanBigFiles() {
        val files = listOf(
            CachePlan.Entry("a", 10, 1, "thumb-old", preview = true),
            CachePlan.Entry("a", 500, 5, "video-new"),
            CachePlan.Entry("a", 10, 2, "thumb-newer", preview = true)
        )
        val r = CachePlan.plan(files, budget = 100)
        assertEquals(listOf("video-new"), r.remove.map { it.path })
        assertEquals(20L, r.keptBytes)
    }

    @Test
    fun previewsGoOnlyWhenTheyAloneAreTooMuch() {
        val files = listOf(
            CachePlan.Entry("a", 60, 1, "p1", preview = true),
            CachePlan.Entry("a", 60, 2, "p2", preview = true),
            CachePlan.Entry("a", 5, 3, "doc")
        )
        val r = CachePlan.plan(files, budget = 100)
        assertEquals(listOf("p1"), r.remove.map { it.path })
    }
}
