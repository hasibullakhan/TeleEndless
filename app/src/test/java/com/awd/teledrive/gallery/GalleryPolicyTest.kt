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

    @Test
    fun galleryNetworkModes() {
        assertEquals(NetworkDecision.ALLOWED, GalleryPolicy.decide(GalleryPolicy.NetworkMode.WIFI_AND_MOBILE, cell))
        assertEquals(NetworkDecision.ALLOWED, GalleryPolicy.decide(GalleryPolicy.NetworkMode.WIFI_AND_MOBILE, wifi))
        assertEquals(NetworkDecision.ALLOWED, GalleryPolicy.decide(GalleryPolicy.NetworkMode.WIFI_ONLY, wifi))
        assertEquals(NetworkDecision.WAIT_FOR_WIFI, GalleryPolicy.decide(GalleryPolicy.NetworkMode.WIFI_ONLY, cell))
        assertEquals(NetworkDecision.ALLOWED, GalleryPolicy.decide(GalleryPolicy.NetworkMode.MOBILE_ONLY, cell))
        assertEquals(NetworkDecision.WAIT_FOR_MOBILE, GalleryPolicy.decide(GalleryPolicy.NetworkMode.MOBILE_ONLY, wifi))
        assertEquals(NetworkDecision.WAIT_FOR_MOBILE, GalleryPolicy.decide(GalleryPolicy.NetworkMode.MOBILE_ONLY, wifi.copy(wifi = false, ethernet = true)))
        for (m in GalleryPolicy.NetworkMode.entries) assertEquals(NetworkDecision.OFFLINE, GalleryPolicy.decide(m, offline))
    }

    @Test
    fun filtersSkipOnlyWhatIsLeftOut() {
        assertFalse(GalleryPolicy.isSkipped(isVideo = true, dateAddedSec = 100, types = GalleryPolicy.MediaTypes.PHOTOS_AND_VIDEOS, onlyNewSinceSec = 0))
        assertTrue(GalleryPolicy.isSkipped(isVideo = true, dateAddedSec = 100, types = GalleryPolicy.MediaTypes.PHOTOS_ONLY, onlyNewSinceSec = 0))
        assertTrue(GalleryPolicy.isSkipped(isVideo = false, dateAddedSec = 100, types = GalleryPolicy.MediaTypes.VIDEOS_ONLY, onlyNewSinceSec = 0))
        // "Only new": older files are left out, newer and unknown dates are kept.
        assertTrue(GalleryPolicy.isSkipped(isVideo = false, dateAddedSec = 100, types = GalleryPolicy.MediaTypes.PHOTOS_AND_VIDEOS, onlyNewSinceSec = 200))
        assertFalse(GalleryPolicy.isSkipped(isVideo = false, dateAddedSec = 200, types = GalleryPolicy.MediaTypes.PHOTOS_AND_VIDEOS, onlyNewSinceSec = 200))
        assertFalse(GalleryPolicy.isSkipped(isVideo = false, dateAddedSec = 0, types = GalleryPolicy.MediaTypes.PHOTOS_AND_VIDEOS, onlyNewSinceSec = 200))
    }

    @Test
    fun speedAndEta() {
        assertEquals(500_000L, GalleryPolicy.speedBytesPerSec(1_000_000L, 2_000L))
        assertEquals(0L, GalleryPolicy.speedBytesPerSec(0L, 1_000L))
        assertEquals(3L, GalleryPolicy.etaSeconds(1_500_000L, 500_000L))
        assertEquals(null, GalleryPolicy.etaSeconds(1_000L, 0L))
    }

    @Test
    fun waitingStatesForMobileAndCharging() {
        val base = GalleryPolicy.StatusInput(
            setupDone = true, enabled = true, hasMediaPermission = true, hasOriginalAccess = true,
            selectionEmpty = false, signedIn = true, network = NetworkDecision.ALLOWED, isRunning = false,
            pendingCount = 3, failedCount = 0, blockedOriginalCount = 0
        )
        assertEquals(GalleryPolicy.Overall.PENDING, GalleryPolicy.overall(base))
        assertEquals(GalleryPolicy.Overall.WAITING_FOR_MOBILE, GalleryPolicy.overall(base.copy(network = NetworkDecision.WAIT_FOR_MOBILE)))
        assertEquals(GalleryPolicy.Overall.WAITING_FOR_CHARGING, GalleryPolicy.overall(base.copy(chargingOnly = true, charging = false)))
        assertEquals(GalleryPolicy.Overall.PENDING, GalleryPolicy.overall(base.copy(chargingOnly = true, charging = true)))
        assertEquals(GalleryPolicy.Overall.BACKING_UP, GalleryPolicy.overall(base.copy(isRunning = true, chargingOnly = true, charging = false)))
    }

    @Test
    fun cloudCopyMissing_detectsDeletedBackups() {
        val indexed = setOf(10L, 11L, 12L)
        // Every recorded message is still there: still backed up.
        assertFalse(GalleryPolicy.cloudCopyMissing("10", indexed))
        assertFalse(GalleryPolicy.cloudCopyMissing("10,11, 12", indexed))
        // One part of a split backup was deleted in Telegram.
        assertTrue(GalleryPolicy.cloudCopyMissing("11,13", indexed))
        // The single message was deleted.
        assertTrue(GalleryPolicy.cloudCopyMissing("99", indexed))
        // Nothing recorded at all.
        assertTrue(GalleryPolicy.cloudCopyMissing(null, indexed))
        assertTrue(GalleryPolicy.cloudCopyMissing("", indexed))
    }

    @Test
    fun trash_keepsItemsThirtyDays() {
        val day = 24 * 3_600_000L
        val t0 = 1_700_000_000_000L
        assertFalse(GalleryPolicy.isTrashExpired(t0, t0))
        assertFalse(GalleryPolicy.isTrashExpired(t0, t0 + 30 * day - 1))
        assertTrue(GalleryPolicy.isTrashExpired(t0, t0 + 30 * day))
        assertTrue(GalleryPolicy.isTrashExpired(t0, t0 + 400 * day))
        assertEquals(30, GalleryPolicy.trashDaysLeft(t0, t0))
        assertEquals(30, GalleryPolicy.trashDaysLeft(t0, t0 + 1))
        assertEquals(29, GalleryPolicy.trashDaysLeft(t0, t0 + day))
        assertEquals(1, GalleryPolicy.trashDaysLeft(t0, t0 + 30 * day - 1))
        assertEquals(0, GalleryPolicy.trashDaysLeft(t0, t0 + 30 * day))
        // A clock that went backwards never shows more than 30 days.
        assertEquals(30, GalleryPolicy.trashDaysLeft(t0, t0 - 5 * day))
    }

    private data class Row(val key: String, val id: Long, val onPhone: Boolean)

    @Test
    fun presence_findsFilesThatLeftOrCameBack() {
        val rows = listOf(Row("a", 1, true), Row("b", 2, true), Row("c", 3, false), Row("d", 4, false))
        // 2 was deleted (or moved to the phone's trash), 3 came back, 4 is still away.
        val (left, back) = GalleryPolicy.presenceChanges(rows, setOf(1L, 3L), { it.id }, { it.onPhone })
        assertEquals(listOf("b"), left.map { it.key })
        assertEquals(listOf("c"), back.map { it.key })
        val (none1, none2) = GalleryPolicy.presenceChanges(rows, setOf(1L, 2L), { it.id }, { it.onPhone })
        assertTrue(none1.isEmpty() && none2.isEmpty())
    }

    @Test
    fun presence_distrustsSuddenEmptyAnswer() {
        assertTrue(GalleryPolicy.presenceAnswerTrusted(presentCount = 5, knownOnPhone = 500))
        assertTrue(GalleryPolicy.presenceAnswerTrusted(presentCount = 0, knownOnPhone = 3))
        assertFalse(GalleryPolicy.presenceAnswerTrusted(presentCount = 0, knownOnPhone = 500))
    }

    private fun part(chat: Long, msg: Long, sha: String, len: Long = 10, idx: Int = 0, n: Int = 1, group: String? = null, at: Long = msg) =
        GalleryPolicy.CopyPart(chat, msg, sha, len, idx, n, group, at)

    @Test
    fun duplicates_keepOldestSingleCopy() {
        val plan = GalleryPolicy.duplicateMessages(listOf(part(1, 5, "a"), part(1, 9, "a"), part(2, 3, "a", at = 100), part(1, 7, "b")))
        assertEquals(setOf(1L to 9L, 2L to 3L), plan.toSet())
    }

    @Test
    fun duplicates_sameShaDifferentLengthAreDifferentFiles() {
        assertTrue(GalleryPolicy.duplicateMessages(listOf(part(1, 1, "a", len = 10), part(1, 2, "a", len = 11))).isEmpty())
    }

    @Test
    fun duplicates_splitCopies() {
        val first = listOf(part(1, 1, "s", idx = 0, n = 2, group = "g1"), part(1, 2, "s", idx = 1, n = 2, group = "g1"))
        val second = listOf(part(1, 10, "s", idx = 0, n = 2, group = "g2"), part(1, 11, "s", idx = 1, n = 2, group = "g2"))
        val incomplete = listOf(part(1, 20, "s", idx = 0, n = 2, group = "g3"))
        val plan = GalleryPolicy.duplicateMessages(first + second + incomplete)
        assertEquals(setOf(1L to 10L, 1L to 11L), plan.toSet())
    }

    @Test
    fun duplicates_noneWhenNoCompleteCopy() {
        val plan = GalleryPolicy.duplicateMessages(listOf(part(1, 1, "s", idx = 0, n = 2, group = "g1"), part(1, 2, "s", idx = 0, n = 2, group = "g2")))
        assertTrue(plan.isEmpty())
    }
}
