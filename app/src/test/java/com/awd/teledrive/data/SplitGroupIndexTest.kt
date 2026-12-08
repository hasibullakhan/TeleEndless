package com.awd.teledrive.data

import com.awd.teledrive.data.repository.SplitGroupIndex
import com.awd.teledrive.data.repository.SplitGroupIndex.Part
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitGroupIndexTest {
    private val gb = 1_000_000_000L

    @Test
    fun onlyFirstPartInTelegramIsIncompleteWithItsRealSize() {
        // The owner's case: a 3.24 GB file, only part 0 (1.95 GB) arrived, no master record.
        val index = SplitGroupIndex.build(listOf(Part(1L, "g", 0, 2, 2_044_723_200L)))
        val info = index.info(1L, "g", 2, 2_044_723_200L, masterSize = null, uploadingSize = null)
        assertTrue(info.incomplete)
        assertEquals(1, info.partsPresent)
        assertEquals(2, info.totalParts)
        assertEquals(2_044_723_200L, info.size) // never part x parts (that showed 4.1 GB)
    }

    @Test
    fun allPartsWithoutMasterAreCompleteAndSummed() {
        val index = SplitGroupIndex.build(listOf(Part(1L, "g", 0, 2, 2 * gb), Part(1L, "g", 1, 2, 1_240_000_000L)))
        val info = index.info(1L, "g", 2, 2 * gb, null, null)
        assertFalse(info.incomplete)
        assertEquals(3_240_000_000L, info.size)
    }

    @Test
    fun masterSizeWins() {
        val index = SplitGroupIndex.build(listOf(Part(1L, "g", 0, 2, 2 * gb)))
        val info = index.info(1L, "g", 2, 2 * gb, masterSize = 3_240_000_000L, uploadingSize = null)
        assertFalse(info.incomplete)
        assertEquals(3_240_000_000L, info.size)
    }

    @Test
    fun runningUploadIsNotIncomplete() {
        val index = SplitGroupIndex.build(listOf(Part(1L, "g", 0, 3, 2 * gb)))
        val info = index.info(1L, "g", 3, 2 * gb, null, uploadingSize = 5 * gb)
        assertFalse(info.incomplete)
        assertEquals(5 * gb, info.size)
    }

    @Test
    fun duplicateRowsCountOnceAndChatsAreSeparate() {
        val index = SplitGroupIndex.build(
            listOf(
                Part(1L, "g", 0, 2, 10L), Part(1L, "g", 0, 2, 10L),
                Part(2L, "g", 1, 2, 5L)
            )
        )
        val a = index.info(1L, "g", 2, 10L, null, null)
        assertTrue(a.incomplete)
        assertEquals(10L, a.size)
        val b = index.info(2L, "g", 2, 5L, null, null)
        assertTrue(b.incomplete)
    }

    @Test
    fun unknownGroupIsNeverCalledBroken() {
        val info = SplitGroupIndex.EMPTY.info(1L, "g", 2, 7L, null, null)
        assertFalse(info.incomplete)
        assertEquals(7L, info.size)
    }
}
