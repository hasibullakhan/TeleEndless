package com.awd.teledrive.data

import com.awd.teledrive.data.stream.SplitStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SplitStreamTest {
    private class Fake(val data: List<ByteArray>) : SplitStream.PartReader {
        var closed = false
        override fun read(part: Int, offset: Long, dst: ByteArray, dstOffset: Int, len: Int): Int {
            System.arraycopy(data[part], offset.toInt(), dst, dstOffset, len)
            return len
        }
        override fun close() { closed = true }
    }

    private fun stream(): Pair<SplitStream, Fake> {
        val parts = listOf(ByteArray(10) { it.toByte() }, ByteArray(10) { (10 + it).toByte() }, ByteArray(4) { (20 + it).toByte() })
        val fake = Fake(parts)
        return SplitStream(longArrayOf(10, 10, 4), fake) to fake
    }

    @Test
    fun totalIsTheSumOfTheParts() {
        assertEquals(24L, stream().first.totalSize)
    }

    @Test
    fun locateFindsPartAndOffset() {
        val s = stream().first
        assertEquals(0 to 0L, s.locate(0))
        assertEquals(0 to 9L, s.locate(9))
        assertEquals(1 to 0L, s.locate(10))
        assertEquals(2 to 3L, s.locate(23))
        assertNull(s.locate(24))
        assertNull(s.locate(-1))
    }

    @Test
    fun readNeverCrossesIntoTheNextPartInOneCall() {
        val s = stream().first
        val buf = ByteArray(8)
        assertEquals(2, s.read(8, buf, 0, 8))
        assertEquals(8, buf[0].toInt())
        assertEquals(9, buf[1].toInt())
        assertEquals(8, s.read(10, buf, 0, 8))
        assertEquals(10, buf[0].toInt())
        assertEquals(-1, s.read(24, buf, 0, 8))
    }

    @Test
    fun closeClosesTheReader() {
        val (s, f) = stream()
        s.close()
        assertEquals(true, f.closed)
    }
}
