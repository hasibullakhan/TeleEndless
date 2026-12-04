package com.awd.teledrive.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.TimeZone

class GalleryTimelineTest {

    private data class Item(val name: String, val capture: CaptureTime, val modified: Long? = null, val uploaded: Long = 0L, val sha: String? = null)

    private fun info(i: Item) = GalleryTimeline.Info(i.capture, i.modified, i.uploaded, i.sha)
    private val zone = TimeZone.getTimeZone("Europe/Rome")

    @Test
    fun captureDateDecidesTheDayNotUploadTime() {
        // Taken 15 June, uploaded 4 December: it belongs under 15 June.
        val june = Item("june", CaptureTimeParser.fromExif("2026:06:15 10:00:00", null, "+02:00")!!, uploaded = CaptureTimeParser.parseWallClock("20261204T120000")!!)
        val dec = Item("dec", CaptureTimeParser.fromExif("2026:12:03 09:00:00", null, null)!!, uploaded = 1L)
        val sections = GalleryTimeline.group(listOf(june, dec), zone, ::info)
        assertEquals(listOf("dec", "june"), sections.flatMap { s -> s.items.map { it.name } })
        assertEquals(CaptureTimeParser.Day(2026, 6, 15), sections[1].day)
    }

    @Test
    fun unknownDatesComeLastOrderedByFileDate() {
        val known = Item("known", CaptureTimeParser.fromVideoDate("20200101T000000Z")!!)
        val u1 = Item("u1", CaptureTime.UNKNOWN, modified = 100L)
        val u2 = Item("u2", CaptureTime.UNKNOWN, modified = 200L)
        val sections = GalleryTimeline.group(listOf(u1, known, u2), zone, ::info)
        assertEquals(2, sections.size)
        assertNull(sections.last().day)
        assertEquals(listOf("u2", "u1"), sections.last().items.map { it.name })
    }

    @Test
    fun duplicatesShownOnce() {
        val c = CaptureTimeParser.fromVideoDate("20200101T000000Z")!!
        val a = Item("a", c, uploaded = 1L, sha = "x")
        val b = Item("b", c, uploaded = 2L, sha = "x")
        val sections = GalleryTimeline.group(listOf(b, a), zone, ::info)
        assertEquals(listOf("a"), sections.single().items.map { it.name })
    }

    @Test
    fun sameDayItemsShareOneHeader() {
        val a = Item("a", CaptureTimeParser.fromExif("2026:06:15 23:30:00", null, null)!!)
        val b = Item("b", CaptureTimeParser.fromExif("2026:06:15 08:00:00", null, "+02:00")!!)
        val sections = GalleryTimeline.group(listOf(b, a), zone, ::info)
        assertEquals(1, sections.size)
        assertEquals(listOf("a", "b"), sections.single().items.map { it.name })
    }
}
