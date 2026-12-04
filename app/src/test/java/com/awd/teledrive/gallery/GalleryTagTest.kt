package com.awd.teledrive.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryTagTest {

    private val sha = "a".repeat(64)

    @Test
    fun roundTripKeepsEveryField() {
        val wall = CaptureTimeParser.parseWallClock("20260615T233000.123")!!
        val capture = CaptureTime(wall, 120, wall - 120 * 60_000L, CaptureSource.EXIF_WITH_OFFSET)
        val tag = GalleryTag(
            sha256 = sha,
            byteLength = 4_000_000_000L,
            mimeType = "video/mp4",
            capture = capture,
            fileModifiedMs = 1_780_000_000_000L,
            partIndex = 1,
            partCount = 3,
            groupId = "abc123"
        )
        val caption = GalleryTag.buildCaption("VID_20260615.mp4", tag)
        val parsed = GalleryTag.parse(caption)
        assertNotNull(parsed)
        assertEquals(tag, parsed)
        assertEquals("VID_20260615.mp4", GalleryTag.strip(caption))
    }

    @Test
    fun unknownDateStaysUnknown() {
        val tag = GalleryTag(sha256 = sha, byteLength = 10, mimeType = "image/jpeg", capture = CaptureTime.UNKNOWN, fileModifiedMs = 5_000L)
        val parsed = GalleryTag.parse(GalleryTag.buildCaption("a.jpg", tag))!!
        assertFalse(parsed.capture.isKnown)
        assertNull(parsed.capture.sortKey)
        assertEquals(5_000L, parsed.fileModifiedMs)
    }

    @Test
    fun localOnlyCaptureHasNoInventedOffset() {
        val capture = CaptureTimeParser.fromExif("2026:06:15 23:30:00", null, null)!!
        val parsed = GalleryTag.parse(GalleryTag.buildCaption("a.jpg", GalleryTag(sha256 = sha, byteLength = 1, mimeType = null, capture = capture)))!!
        assertEquals(CaptureSource.EXIF_LOCAL, parsed.capture.source)
        assertNull(parsed.capture.offsetMinutes)
        assertNull(parsed.capture.instantMs)
        assertEquals(capture.localWallClockMs, parsed.capture.localWallClockMs)
    }

    @Test
    fun captionsWithoutTagAreNotGallery() {
        assertNull(GalleryTag.parse(null))
        assertNull(GalleryTag.parse("holiday.jpg"))
        assertNull(GalleryTag.parse("file [VF:12] [OTIME:5]"))
        assertFalse(GalleryTag.containsTag("holiday.jpg"))
        assertTrue(GalleryTag.containsTag("x [GB:v=1;ds=unk]"))
    }

    @Test
    fun badValuesAreIgnored() {
        val parsed = GalleryTag.parse("x [GB:v=1;sha=xyz;len=abc;p=5/3;ds=dev;it=1780000000000]")!!
        assertNull(parsed.sha256)
        assertEquals(0L, parsed.byteLength)
        assertEquals(0, parsed.partIndex)
        assertEquals(1, parsed.partCount)
        assertEquals(CaptureSource.DEVICE_TAKEN, parsed.capture.source)
        assertEquals(1_780_000_000_000L, parsed.capture.instantMs)
        assertNull(GalleryTag.parse("x [GB:ds=dev]"))
    }

    @Test
    fun nameCannotBreakTheTag() {
        val tag = GalleryTag(sha256 = sha, byteLength = 1, mimeType = "image/jpeg", capture = CaptureTime.UNKNOWN)
        val caption = GalleryTag.buildCaption("weird]\nname;=.jpg", tag)
        assertFalse(caption.contains('\n'))
        assertEquals(sha, GalleryTag.parse(caption)!!.sha256)
    }

    @Test
    fun cameraPhoneAndFolderRoundTrip() {
        val tag = GalleryTag(
            sha256 = "a".repeat(64), byteLength = 10, mimeType = "image/jpeg", capture = CaptureTime.UNKNOWN,
            camera = "Samsung SM-S918B", device = "Xiaomi 2201117TG", folder = "Camera"
        )
        val parsed = GalleryTag.parse(GalleryTag.buildCaption("IMG_1.jpg", tag))!!
        assertEquals("Samsung SM-S918B", parsed.camera)
        assertEquals("Xiaomi 2201117TG", parsed.device)
        assertEquals("Camera", parsed.folder)
    }

    @Test
    fun freeTextCannotBreakTheTag() {
        val tag = GalleryTag(
            sha256 = "b".repeat(64), byteLength = 10, mimeType = "image/jpeg", capture = CaptureTime.UNKNOWN,
            camera = "Evil;len=1]x", folder = "My [Trip]=2024"
        )
        val parsed = GalleryTag.parse(GalleryTag.buildCaption("x.jpg", tag))!!
        assertEquals(10L, parsed.byteLength)
        assertEquals("Evillen1x", parsed.camera)
        assertEquals("My (Trip2024", parsed.folder)
    }

    @Test
    fun olderTagsWithoutNewFieldsStillParse() {
        val parsed = GalleryTag.parse("IMG.jpg [GB:v=1;sha=${"c".repeat(64)};len=5;ds=unk]")!!
        assertEquals(null, parsed.camera)
        assertEquals(null, parsed.device)
        assertEquals(null, parsed.folder)
    }
}
