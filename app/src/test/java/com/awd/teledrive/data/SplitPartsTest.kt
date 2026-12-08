package com.awd.teledrive.data

import com.awd.teledrive.data.repository.SplitParts
import com.awd.teledrive.data.repository.SplitUploadJob
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SplitPartsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun partCountAndLengths() {
        assertEquals(0, SplitParts.partCount(0, 10))
        assertEquals(1, SplitParts.partCount(10, 10))
        assertEquals(2, SplitParts.partCount(11, 10))
        // 3.24 GB with 1950 MiB parts = 2 parts; 6 GB = 3 parts.
        val part = 1950L * 1024 * 1024
        assertEquals(2, SplitParts.partCount(3_240_000_000L, part))
        assertEquals(3, SplitParts.partCount(6_000_000_000L, part))
        assertEquals(10L, SplitParts.partLength(25, 10, 1))
        assertEquals(5L, SplitParts.partLength(25, 10, 2))
        assertEquals(0L, SplitParts.partLength(25, 10, 3))
    }

    @Test
    fun cutPartsJoinBackToTheSameBytes() {
        val data = ByteArray(2_500_000) { (it * 31 % 251).toByte() }
        val source = File(tmp.root, "source").apply { writeBytes(data) }
        val partSize = 1_000_000L
        val count = SplitParts.partCount(source.length(), partSize)
        assertEquals(3, count)
        val joined = (0 until count).map { i ->
            SplitParts.cut(source, i, partSize, File(tmp.root, "p$i")).readBytes()
        }.reduce { a, b -> a + b }
        assertArrayEquals(data, joined)
        assertEquals(500_000L, File(tmp.root, "p2").length())
    }

    @Test
    fun partFileNameIsSafe() {
        val job = SplitUploadJob(groupId = "g", slot = "default", fileName = "../a:b.mkv", chatId = 1L, totalSize = 1L, partCount = 1)
        assertEquals("a_b.mkv.part0", job.partFileName(0))
    }
}
