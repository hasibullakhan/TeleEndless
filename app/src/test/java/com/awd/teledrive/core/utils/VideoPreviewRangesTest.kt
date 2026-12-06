package com.awd.teledrive.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class VideoPreviewRangesTest {
    private val mb = 1024L * 1024

    private fun box(out: ByteArrayOutputStream, type: String, size: Long, bodyBytesWritten: Int = 0) {
        if (size > 0xFFFFFFFFL) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(type.toByteArray(Charsets.ISO_8859_1))
            for (i in 7 downTo 0) out.write(((size shr (8 * i)) and 0xFF).toInt())
        } else {
            for (i in 3 downTo 0) out.write(((size shr (8 * i)) and 0xFF).toInt())
            out.write(type.toByteArray(Charsets.ISO_8859_1))
        }
        repeat(bodyBytesWritten) { out.write(0) }
    }

    @Test
    fun smallFilesAreDownloadedWhole() {
        assertEquals(listOf(VideoPreviewRanges.Range(0, 5 * mb)), VideoPreviewRanges.plan(ByteArray(0), 5 * mb))
    }

    @Test
    fun phoneVideoWithIndexAtTheEnd() {
        val size = 200 * mb
        val out = ByteArrayOutputStream()
        box(out, "ftyp", 24, 16)
        val mdatSize = size - 24 - 300_000
        box(out, "mdat", mdatSize)
        val ranges = VideoPreviewRanges.plan(out.toByteArray(), size)!!
        assertEquals(2, ranges.size)
        assertEquals(VideoPreviewRanges.Range(0, 24 + 8 + VideoPreviewRanges.FIRST_FRAME_BYTES), ranges[0])
        assertEquals(VideoPreviewRanges.Range(24 + mdatSize, 300_000), ranges[1])
    }

    @Test
    fun largeMdatUses64BitSize() {
        val size = 6000 * mb
        val out = ByteArrayOutputStream()
        box(out, "ftyp", 24, 16)
        val mdatSize = size - 24 - 1_000_000
        box(out, "mdat", mdatSize)
        val ranges = VideoPreviewRanges.plan(out.toByteArray(), size)!!
        assertEquals(VideoPreviewRanges.Range(24 + mdatSize, 1_000_000), ranges[1])
        assertEquals(24L + 16 + VideoPreviewRanges.FIRST_FRAME_BYTES, ranges[0].length)
    }

    @Test
    fun streamingVideoWithIndexFirst() {
        val size = 100 * mb
        val out = ByteArrayOutputStream()
        box(out, "ftyp", 24, 16)
        box(out, "moov", 2 * mb)
        val ranges = VideoPreviewRanges.plan(out.toByteArray(), size)!!
        assertEquals(listOf(VideoPreviewRanges.Range(0, 24 + 2 * mb + VideoPreviewRanges.FIRST_FRAME_BYTES)), ranges)
    }

    @Test
    fun hugeIndexIsNotWorthIt() {
        val out = ByteArrayOutputStream()
        box(out, "ftyp", 24, 16)
        box(out, "moov", 40 * mb)
        assertNull(VideoPreviewRanges.plan(out.toByteArray(), 500 * mb))
    }

    @Test
    fun otherFormatsTakeStartAndEnd() {
        val head = ByteArray(1024) { 0x1A }
        val size = 300 * mb
        assertEquals(
            listOf(
                VideoPreviewRanges.Range(0, VideoPreviewRanges.GENERIC_HEAD_BYTES),
                VideoPreviewRanges.Range(size - VideoPreviewRanges.GENERIC_TAIL_BYTES, VideoPreviewRanges.GENERIC_TAIL_BYTES)
            ),
            VideoPreviewRanges.plan(head, size)
        )
    }
}
