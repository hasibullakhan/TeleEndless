package com.awd.teledrive.data.repository

import com.awd.teledrive.data.model.TransferInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferUpdateMatcherTest {

    private fun preview(key: String, fileId: Int) = TransferInfo(
        fileId = fileId,
        remoteUniqueId = key,
        fileName = "img.jpg",
        progress = 0.2f,
        isDownload = true,
        status = "DOWNLOADING"
    )

    @Test
    fun matchPreviewKey_sameFileIdDifferentSlot_neverCollides() {
        val previews = mapOf(
            "u_a" to preview("u_a", fileId = 42),
            "u_b" to preview("u_b", fileId = 42)
        )
        val slots = mapOf("u_a" to "slot_a", "u_b" to "slot_b")

        assertEquals(
            "u_a",
            TransferUpdateMatcher.matchPreviewKey("slot_a", 42, "", previews, slots, activeSlot = "slot_b")
        )
        assertEquals(
            "u_b",
            TransferUpdateMatcher.matchPreviewKey("slot_b", 42, "", previews, slots, activeSlot = "slot_a")
        )
        assertNull(
            TransferUpdateMatcher.matchPreviewKey("slot_c", 42, "", previews, slots, activeSlot = "slot_a")
        )
    }

    @Test
    fun matchPreviewKey_uniqueIdStillRespectsOwningSlot() {
        val previews = mapOf("u_a" to preview("u_a", fileId = 7))
        val slots = mapOf("u_a" to "slot_a")

        assertNull(TransferUpdateMatcher.matchPreviewKey("slot_b", 7, "u_a", previews, slots, activeSlot = "slot_a"))
        assertEquals("u_a", TransferUpdateMatcher.matchPreviewKey("slot_a", 7, "u_a", previews, slots, activeSlot = "slot_b"))
    }

    @Test
    fun canMatchTransferByFileId_blocksCrossAccountSlot() {
        assertTrue(TransferUpdateMatcher.canMatchTransferByFileId("slot_1", "slot_1", activeSlot = "slot_2"))
        assertFalse(TransferUpdateMatcher.canMatchTransferByFileId("slot_2", "slot_1", activeSlot = "slot_2"))
        assertTrue(TransferUpdateMatcher.canMatchTransferByFileId("default", null, activeSlot = "default"))
        assertFalse(TransferUpdateMatcher.canMatchTransferByFileId("slot_2", null, activeSlot = "default"))
    }

    @Test
    fun dedupeSafExtension_avoidsDoubleExtensionsAndPreservesDotfiles() {
        assertEquals("movie", TransferUpdateMatcher.dedupeSafExtension("movie.mp4", "mp4"))
        assertEquals("PHOTO", TransferUpdateMatcher.dedupeSafExtension("PHOTO.JPG", "jpg"))
        assertEquals("archive.tar.gz", TransferUpdateMatcher.dedupeSafExtension("archive.tar.gz", "zip"))
        assertEquals(".mp4", TransferUpdateMatcher.dedupeSafExtension(".mp4", "mp4"))
        assertEquals("notes.txt", TransferUpdateMatcher.dedupeSafExtension("notes.txt", null))
    }
}
