package com.awd.teledrive.gallery

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * Pure parsing of capture dates (no Android classes, so it is unit tested on the JVM).
 *
 * Rules: never invent a timezone, never fall back to upload, message, worker or restore time,
 * and treat empty or placeholder dates ("0000:00:00 00:00:00", QuickTime's 1904 epoch) as missing.
 */
object CaptureTimeParser {

    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")

    /** Dates before this are placeholders written by cameras with an unset clock. */
    private const val MIN_VALID_YEAR = 1971
    private const val MAX_VALID_YEAR = 2200

    /**
     * EXIF/XMP "DateTimeOriginal" ("2026:06:15 23:30:00", also "2026-06-15T23:30:00"),
     * optional "SubSecTimeOriginal" ("123", "5", "123456") and optional "OffsetTimeOriginal"
     * ("+02:00", "-05:30", "Z").
     */
    fun fromExif(dateTime: String?, subSec: String?, offset: String?): CaptureTime? {
        val wallClock = parseExifWallClock(dateTime, subSec) ?: return null
        val offsetMin = offset?.let(::parseOffsetMinutes)
        return if (offsetMin != null) {
            CaptureTime(wallClock, offsetMin, wallClock - offsetMin * 60_000L, CaptureSource.EXIF_WITH_OFFSET)
        } else {
            CaptureTime(wallClock, null, null, CaptureSource.EXIF_LOCAL)
        }
    }

    /**
     * Video container date as returned by Android's MediaMetadataRetriever METADATA_KEY_DATE,
     * e.g. "20260615T213000.000Z" or "2026-06-15T21:30:00Z". Always UTC.
     */
    fun fromVideoDate(raw: String?): CaptureTime? {
        val instant = parseVideoInstant(raw) ?: return null
        return CaptureTime(null, null, instant, CaptureSource.VIDEO_UTC)
    }

    /**
     * MediaStore DATE_TAKEN (epoch ms). On Android 10+ the media provider only fills it from the
     * file's own capture metadata, so it is trustworthy. Before Android 10 the old scanner copied
     * the file modification time into it when a file had no capture date; such a value is not a
     * capture date and is rejected (it is kept separately as the modification time instead).
     */
    fun fromDeviceTaken(dateTakenMs: Long, dateModifiedSec: Long, sdkInt: Int): CaptureTime? {
        if (dateTakenMs <= 0L || !isPlausibleInstant(dateTakenMs)) return null
        if (sdkInt < 29 && dateModifiedSec > 0L && kotlin.math.abs(dateTakenMs - dateModifiedSec * 1000L) < 2_000L) {
            return null
        }
        return CaptureTime(null, null, dateTakenMs, CaptureSource.DEVICE_TAKEN)
    }

    /** Picks the most authoritative capture time available, in the documented order. */
    fun resolve(exif: CaptureTime?, video: CaptureTime?, device: CaptureTime?): CaptureTime {
        // EXIF (with or without offset) is the file's own capture tag. Without an offset only the
        // camera's wall clock is known; no offset is derived from other sources (that would be a guess).
        exif?.let { return it }
        video?.let { return it }
        device?.let { return it }
        return CaptureTime.UNKNOWN
    }

    /**
     * A backed-up item's timeline date: its capture date, else its file date. Phone items without a
     * capture date already show under their file date (as the phone's own gallery does), so a
     * picture without EXIF (WhatsApp, downloads) stays on the same day after it is backed up instead
     * of moving to "Date unknown".
     */
    fun withFileDateFallback(capture: CaptureTime, fileModifiedMs: Long?): CaptureTime {
        if (capture.isKnown) return capture
        val fm = fileModifiedMs ?: return capture
        // sdkInt 29: the pre-Android-10 "DATE_TAKEN equals mtime" rule is about MediaStore, not this.
        return fromDeviceTaken(fm, 0L, 29) ?: capture
    }

    /**
     * The instant to stamp on a restored file (MediaStore DATE_TAKEN / file time): the capture
     * instant, else the camera wall clock (with its offset, or read in [zone] when the offset is not
     * known), else the original file date. Null when nothing plausible is known.
     */
    fun restoreInstantMs(capture: CaptureTime, fileModifiedMs: Long?, zone: TimeZone): Long? {
        capture.instantMs?.let { if (isPlausibleInstant(it)) return it }
        capture.localWallClockMs?.let { local ->
            val offsetMs = capture.offsetMinutes?.let { it * 60_000L } ?: zone.getOffset(local - zone.rawOffset).toLong()
            val instant = local - offsetMs
            if (isPlausibleInstant(instant)) return instant
        }
        return fileModifiedMs?.takeIf { it > 0L && isPlausibleInstant(it) }
    }

    // ---- date heading helpers ---------------------------------------------------------------

    /** Calendar day used for the date heading, or null for "Date unknown". */
    data class Day(val year: Int, val month: Int, val dayOfMonth: Int) : Comparable<Day> {
        override fun compareTo(other: Day): Int =
            compareValuesBy(this, other, Day::year, Day::month, Day::dayOfMonth)
    }

    /**
     * The local wall clock decides the day when it is known (a photo taken at 23:30 on 15 June
     * stays on 15 June everywhere). Without it, the instant is shown in the viewer's timezone.
     */
    fun dayOf(capture: CaptureTime, viewerZone: TimeZone): Day? {
        val local = capture.localWallClockMs
        if (local != null) return dayIn(local, UTC)
        val instant = capture.instantMs ?: return null
        return dayIn(instant, viewerZone)
    }

    fun dayIn(epochMs: Long, zone: TimeZone): Day {
        val cal = GregorianCalendar(zone)
        cal.timeInMillis = epochMs
        return Day(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
    }

    // ---- wire format --------------------------------------------------------------------------

    /** "20260615T233000.123" (wall clock, millisecond precision). */
    fun formatWallClock(wallClockMs: Long): String {
        val cal = GregorianCalendar(UTC)
        cal.timeInMillis = wallClockMs
        return String.format(
            java.util.Locale.ROOT,
            "%04d%02d%02dT%02d%02d%02d.%03d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            cal.get(Calendar.SECOND),
            cal.get(Calendar.MILLISECOND)
        )
    }

    fun parseWallClock(raw: String): Long? {
        val m = Regex("^(\\d{4})(\\d{2})(\\d{2})T(\\d{2})(\\d{2})(\\d{2})(?:\\.(\\d{1,9}))?$").matchEntire(raw.trim()) ?: return null
        val g = m.groupValues
        return buildUtc(g[1].toInt(), g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt(), fractionToMillis(g[7]))
    }

    /** "+0200", "-0530", "+0000". */
    fun formatOffset(minutes: Int): String {
        val sign = if (minutes < 0) '-' else '+'
        val abs = kotlin.math.abs(minutes)
        return String.format(java.util.Locale.ROOT, "%c%02d%02d", sign, abs / 60, abs % 60)
    }

    /** Accepts "+02:00", "+0200", "-05:30", "+2", "Z". Returns null for anything else or out of range. */
    fun parseOffsetMinutes(raw: String): Int? {
        val s = raw.trim()
        if (s.equals("Z", ignoreCase = true)) return 0
        val m = Regex("^([+-])(\\d{1,2})(?::?(\\d{2}))?$").matchEntire(s) ?: return null
        val hours = m.groupValues[2].toInt()
        val mins = m.groupValues[3].takeIf { it.isNotEmpty() }?.toInt() ?: 0
        if (hours > 14 || mins > 59) return null
        val total = hours * 60 + mins
        if (total > 14 * 60) return null
        return if (m.groupValues[1] == "-") -total else total
    }

    // ---- internals -----------------------------------------------------------------------------

    internal fun parseExifWallClock(dateTime: String?, subSec: String?): Long? {
        val s = dateTime?.trim()?.trimEnd('\u0000')?.trim() ?: return null
        if (s.isEmpty()) return null
        val m = Regex("^(\\d{4})[:\\-/.](\\d{1,2})[:\\-/.](\\d{1,2})[ T](\\d{1,2}):(\\d{1,2})(?::(\\d{1,2}))?(?:\\.(\\d{1,9}))?$").matchEntire(s)
            ?: return null
        val g = m.groupValues
        val year = g[1].toInt()
        if (year < MIN_VALID_YEAR || year > MAX_VALID_YEAR) return null
        val millisFromMain = fractionToMillis(g[7])
        val millis = if (g[7].isEmpty()) {
            subSec?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.let(::fractionToMillis) ?: 0
        } else millisFromMain
        val second = g[6].takeIf { it.isNotEmpty() }?.toInt() ?: 0
        return buildUtc(year, g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt(), second, millis)
    }

    internal fun parseVideoInstant(raw: String?): Long? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty()) return null
        val compact = Regex("^(\\d{4})(\\d{2})(\\d{2})T(\\d{2})(\\d{2})(\\d{2})(?:\\.(\\d{1,9}))?(Z|[+-]\\d{2}:?\\d{2})?$").matchEntire(s)
        val iso = Regex("^(\\d{4})-(\\d{2})-(\\d{2})[T ](\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{1,9}))?(Z|[+-]\\d{2}:?\\d{2})?$").matchEntire(s)
        val g = (compact ?: iso)?.groupValues ?: return null
        val year = g[1].toInt()
        if (year < MIN_VALID_YEAR || year > MAX_VALID_YEAR) return null
        val utc = buildUtc(year, g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt(), fractionToMillis(g[7])) ?: return null
        val zone = g[8]
        val offset = if (zone.isEmpty()) 0 else parseOffsetMinutes(zone) ?: return null
        return utc - offset * 60_000L
    }

    private fun isPlausibleInstant(ms: Long): Boolean {
        val year = dayIn(ms, UTC).year
        return year in MIN_VALID_YEAR..MAX_VALID_YEAR
    }

    private fun fractionToMillis(fraction: String): Int {
        if (fraction.isEmpty()) return 0
        val padded = (fraction + "000").take(3)
        return padded.toIntOrNull() ?: 0
    }

    private fun buildUtc(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int, millis: Int): Long? {
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..60) return null
        val cal = GregorianCalendar(UTC)
        cal.isLenient = false
        cal.clear()
        return try {
            cal.set(year, month - 1, day, hour, minute, second.coerceAtMost(59))
            cal.set(Calendar.MILLISECOND, millis)
            cal.timeInMillis
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
