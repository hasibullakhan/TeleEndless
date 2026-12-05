package com.awd.teledrive.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.TimeZone

class CaptureTimeParserTest {

    private val utc = TimeZone.getTimeZone("UTC")

    @Test
    fun exifWithOffsetGivesInstantAndLocalTime() {
        val c = CaptureTimeParser.fromExif("2026:06:15 23:30:00", "5", "+02:00")!!
        assertEquals(CaptureSource.EXIF_WITH_OFFSET, c.source)
        assertEquals(120, c.offsetMinutes)
        assertEquals("20260615T233000.500", CaptureTimeParser.formatWallClock(c.localWallClockMs!!))
        // 23:30 at +02:00 is 21:30 UTC
        assertEquals(CaptureTimeParser.parseWallClock("20260615T213000.500"), c.instantMs)
    }

    @Test
    fun placeholderDatesAreMissing() {
        assertNull(CaptureTimeParser.fromExif("0000:00:00 00:00:00", null, null))
        assertNull(CaptureTimeParser.fromExif("    :  :     :  :  ", null, null))
        assertNull(CaptureTimeParser.fromExif("", null, null))
        assertNull(CaptureTimeParser.fromExif("2026:02:30 10:00:00", null, null))
        assertNull(CaptureTimeParser.fromVideoDate("19040101T000000.000Z"))
        assertNull(CaptureTimeParser.fromDeviceTaken(0L, 0L, 33))
    }

    @Test
    fun videoDateIsUtc() {
        val c = CaptureTimeParser.fromVideoDate("20260615T213000.000Z")!!
        assertEquals(CaptureTimeParser.parseWallClock("20260615T213000"), c.instantMs)
        val iso = CaptureTimeParser.fromVideoDate("2026-06-15T23:30:00+02:00")!!
        assertEquals(c.instantMs, iso.instantMs)
    }

    @Test
    fun oldAndroidModifiedTimeIsNotACaptureDate() {
        val mtimeSec = 1_780_000_000L
        assertNull(CaptureTimeParser.fromDeviceTaken(mtimeSec * 1000, mtimeSec, 28))
        assertNotNull(CaptureTimeParser.fromDeviceTaken(mtimeSec * 1000, mtimeSec, 29))
        assertNotNull(CaptureTimeParser.fromDeviceTaken(mtimeSec * 1000 - 86_400_000L, mtimeSec, 28))
    }

    @Test
    fun resolveOrder() {
        val exif = CaptureTimeParser.fromExif("2026:06:15 10:00:00", null, null)
        val video = CaptureTimeParser.fromVideoDate("20260101T000000Z")
        val device = CaptureTimeParser.fromDeviceTaken(1_780_000_000_000L, 0, 33)
        assertEquals(exif, CaptureTimeParser.resolve(exif, video, device))
        assertEquals(video, CaptureTimeParser.resolve(null, video, device))
        assertEquals(device, CaptureTimeParser.resolve(null, null, device))
        assertEquals(CaptureTime.UNKNOWN, CaptureTimeParser.resolve(null, null, null))
    }

    @Test
    fun lateNightPhotoStaysOnItsDay() {
        // Taken 15 June 23:30 at +02:00, viewed on a phone in New York or Tokyo: still 15 June.
        val c = CaptureTimeParser.fromExif("2026:06:15 23:30:00", null, "+02:00")!!
        val expected = CaptureTimeParser.Day(2026, 6, 15)
        assertEquals(expected, CaptureTimeParser.dayOf(c, TimeZone.getTimeZone("America/New_York")))
        assertEquals(expected, CaptureTimeParser.dayOf(c, TimeZone.getTimeZone("Asia/Tokyo")))
    }

    @Test
    fun instantOnlyUsesViewerZone() {
        val c = CaptureTimeParser.fromVideoDate("20260615T233000Z")!!
        assertEquals(CaptureTimeParser.Day(2026, 6, 15), CaptureTimeParser.dayOf(c, utc))
        assertEquals(CaptureTimeParser.Day(2026, 6, 16), CaptureTimeParser.dayOf(c, TimeZone.getTimeZone("Asia/Dhaka")))
        assertNull(CaptureTimeParser.dayOf(CaptureTime.UNKNOWN, utc))
    }

    @Test
    fun offsets() {
        assertEquals(330, CaptureTimeParser.parseOffsetMinutes("+05:30"))
        assertEquals(-300, CaptureTimeParser.parseOffsetMinutes("-0500"))
        assertEquals(0, CaptureTimeParser.parseOffsetMinutes("Z"))
        assertEquals(120, CaptureTimeParser.parseOffsetMinutes("+2"))
        assertNull(CaptureTimeParser.parseOffsetMinutes("+15:00"))
        assertNull(CaptureTimeParser.parseOffsetMinutes("abc"))
        assertEquals("+0530", CaptureTimeParser.formatOffset(330))
        assertEquals("-0045", CaptureTimeParser.formatOffset(-45))
    }

    @Test
    fun withFileDateFallback_keepsPictureOnItsFileDay() {
        val fm = 1_577_880_000_000L // 2020-01-01T12:00:00Z
        val fallback = CaptureTimeParser.withFileDateFallback(CaptureTime.UNKNOWN, fm)
        assertEquals(fm, fallback.instantMs)
        assertEquals(CaptureTimeParser.Day(2020, 1, 1), CaptureTimeParser.dayOf(fallback, java.util.TimeZone.getTimeZone("UTC")))
        // A real capture date always wins over the file date.
        val exif = CaptureTime(1_560_000_000_000L, null, null, CaptureSource.EXIF_LOCAL)
        assertEquals(exif, CaptureTimeParser.withFileDateFallback(exif, fm))
        // No file date either: stays unknown.
        assertEquals(CaptureTime.UNKNOWN, CaptureTimeParser.withFileDateFallback(CaptureTime.UNKNOWN, null))
    }

    @Test
    fun restoreInstant_prefersCaptureThenFileDate() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val dhaka = java.util.TimeZone.getTimeZone("Asia/Dhaka")
        // Exact instant known.
        val instant = CaptureTime(null, null, 1_546_286_400_000L, CaptureSource.VIDEO_UTC)
        assertEquals(1_546_286_400_000L, CaptureTimeParser.restoreInstantMs(instant, 1L, utc))
        // Wall clock 2019-06-15 12:00 with offset +06:00 -> 06:00Z.
        val wall = 1_560_600_000_000L // 2019-06-15T12:00:00 as "UTC-encoded" wall clock
        val withOffset = CaptureTime(wall, 360, null, CaptureSource.EXIF_WITH_OFFSET)
        assertEquals(wall - 360 * 60_000L, CaptureTimeParser.restoreInstantMs(withOffset, null, utc))
        // Wall clock without offset: read in the phone's zone (Dhaka is +06:00, no DST).
        val noOffset = CaptureTime(wall, null, null, CaptureSource.EXIF_LOCAL)
        assertEquals(wall - 6 * 3_600_000L, CaptureTimeParser.restoreInstantMs(noOffset, null, dhaka))
        // Nothing but the file date.
        assertEquals(1_577_880_000_000L, CaptureTimeParser.restoreInstantMs(CaptureTime.UNKNOWN, 1_577_880_000_000L, utc))
        // Nothing plausible at all.
        assertNull(CaptureTimeParser.restoreInstantMs(CaptureTime.UNKNOWN, 0L, utc))
    }
}
