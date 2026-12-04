package com.awd.teledrive.gallery

import com.awd.teledrive.gallery.GalleryPolicy.NetworkDecision
import com.awd.teledrive.gallery.GalleryPolicy.NetworkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryPolicyTest {

    private val wifi = NetworkState(connected = true, wifi = true, ethernet = false, cellular = false)
    private val cell = NetworkState(connected = true, wifi = false, ethernet = false, cellular = true)
    private val offline = NetworkState(connected = false, wifi = false, ethernet = false, cellular = false)

    @Test
    fun wifiOnlyNeverUsesMobileData() {
        assertEquals(NetworkDecision.ALLOWED, GalleryPolicy.decide(true, wifi))
        assertEquals(NetworkDecision.WAIT_FOR_WIFI, GalleryPolicy.decide(true, cell))
        assertEquals(NetworkDecision.OFFLINE, GalleryPolicy.decide(true, offline))
        assertEquals(NetworkDecision.ALLOWED, GalleryPolicy.decide(false, cell))
        assertEquals(NetworkDecision.ALLOWED, GalleryPolicy.decide(true, wifi.copy(wifi = false, ethernet = true)))
    }

    @Test
    fun folderSelection() {
        val selected = GalleryPolicy.FolderSelection(GalleryPolicy.FolderMode.SELECTED, setOf("external_primary|1"))
        assertTrue(selected.includes("external_primary|1"))
        assertFalse(selected.includes("1234-ABCD|1"))
        assertTrue(GalleryPolicy.FolderSelection(GalleryPolicy.FolderMode.ALL, emptySet()).includes("anything|9"))
        assertTrue(GalleryPolicy.FolderSelection(GalleryPolicy.FolderMode.SELECTED, emptySet()).isEmpty)
        assertEquals("external|5", GalleryPolicy.bucketKey("", 5))
    }

    @Test
    fun retryDelaysGrow() {
        var previous = 0L
        for (attempt in 1..GalleryPolicy.MAX_AUTOMATIC_ATTEMPTS) {
            val d = GalleryPolicy.retryDelayMs(attempt)
            assertTrue(d > previous)
            previous = d
        }
    }

    @Test
    fun partCount() {
        assertEquals(1, GalleryPolicy.partCount(10, 10))
        assertEquals(2, GalleryPolicy.partCount(11, 10))
        assertEquals(3, GalleryPolicy.partCount(30, 10))
    }

    @Test
    fun overallStatusPriority() {
        val base = GalleryPolicy.StatusInput(
            setupDone = true, enabled = true, hasMediaPermission = true, hasOriginalAccess = true,
            selectionEmpty = false, signedIn = true, network = NetworkDecision.ALLOWED, isRunning = false,
            pendingCount = 0, failedCount = 0, blockedOriginalCount = 0
        )
        assertEquals(GalleryPolicy.Overall.UP_TO_DATE, GalleryPolicy.overall(base))
        assertEquals(GalleryPolicy.Overall.NOT_SET_UP, GalleryPolicy.overall(base.copy(setupDone = false, enabled = false)))
        assertEquals(GalleryPolicy.Overall.PAUSED, GalleryPolicy.overall(base.copy(enabled = false, pendingCount = 4)))
        assertEquals(GalleryPolicy.Overall.WAITING_FOR_WIFI, GalleryPolicy.overall(base.copy(pendingCount = 2, network = NetworkDecision.WAIT_FOR_WIFI)))
        assertEquals(GalleryPolicy.Overall.FAILED, GalleryPolicy.overall(base.copy(failedCount = 1)))
        assertEquals(GalleryPolicy.Overall.NO_PERMISSION, GalleryPolicy.overall(base.copy(hasMediaPermission = false, failedCount = 1)))
    }
}
