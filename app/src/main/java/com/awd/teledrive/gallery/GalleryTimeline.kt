package com.awd.teledrive.gallery

import java.util.TimeZone

/**
 * Orders Gallery items by when they were taken (never by upload time) and groups them by day.
 * Pure Kotlin, unit tested.
 */
object GalleryTimeline {

    data class Info(
        val capture: CaptureTime,
        /** The source file's modification time, used only to order items without a capture date. */
        val fileModifiedMs: Long?,
        val uploadedAt: Long,
        val sha256: String?
    )

    data class Section<T>(
        /** Null for the "Date unknown" section, which always comes last. */
        val day: CaptureTimeParser.Day?,
        val items: List<T>
    ) {
        val key: String get() = day?.let { "d_${it.year}_${it.month}_${it.dayOfMonth}" } ?: "d_unknown"
    }

    /**
     * Local wall-clock time used to order items inside the viewer's day: the camera's own local time
     * when known, else the instant shown in the viewer's timezone (with that date's DST rules).
     */
    fun displayKey(capture: CaptureTime, zone: TimeZone): Long? {
        capture.localWallClockMs?.let { return it }
        val instant = capture.instantMs ?: return null
        return instant + zone.getOffset(instant)
    }

    /** Removes duplicate copies of the same content (keeps the earliest upload). */
    fun <T> dedupe(items: List<T>, info: (T) -> Info): List<T> {
        val seen = HashSet<String>()
        return items.sortedBy { info(it).uploadedAt }.filter { item ->
            val sha = info(item).sha256 ?: return@filter true
            seen.add(sha)
        }
    }

    /** Newest first; items without a capture date at the end, newest file date first. */
    fun <T> sort(items: List<T>, zone: TimeZone, info: (T) -> Info): List<T> {
        val keyed = items.map { it to displayKey(info(it).capture, zone) }
        val known = keyed.filter { it.second != null }
            .sortedWith(compareByDescending<Pair<T, Long?>> { it.second }.thenByDescending { info(it.first).uploadedAt })
            .map { it.first }
        val unknown = keyed.filter { it.second == null }
            .sortedWith(compareByDescending<Pair<T, Long?>> { info(it.first).fileModifiedMs ?: Long.MIN_VALUE }.thenByDescending { info(it.first).uploadedAt })
            .map { it.first }
        return known + unknown
    }

    fun <T> group(items: List<T>, zone: TimeZone, info: (T) -> Info): List<Section<T>> {
        val sorted = sort(dedupe(items, info), zone, info)
        val sections = ArrayList<Section<T>>()
        var currentDay: CaptureTimeParser.Day? = null
        var current = ArrayList<T>()
        var inUnknown = false
        for (item in sorted) {
            val day = CaptureTimeParser.dayOf(info(item).capture, zone)
            if (day == null) {
                if (!inUnknown) {
                    if (current.isNotEmpty()) sections += Section(currentDay, current)
                    current = ArrayList()
                    currentDay = null
                    inUnknown = true
                }
                current += item
                continue
            }
            if (day != currentDay || current.isEmpty()) {
                if (current.isNotEmpty()) sections += Section(currentDay, current)
                current = ArrayList()
                currentDay = day
            }
            current += item
        }
        if (current.isNotEmpty()) sections += Section(if (inUnknown) null else currentDay, current)
        return sections
    }
}
