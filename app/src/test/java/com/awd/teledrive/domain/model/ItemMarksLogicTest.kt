package com.awd.teledrive.domain.model

import com.awd.teledrive.domain.model.ItemMarksLogic as L
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ItemMarksLogicTest {

    private val f1 = L.fileKey(-1001, 2097152)
    private val f2 = L.fileKey(-1002, 2097152) // same message id in another channel

    @Test
    fun trashThenRestoreThenTrash() {
        var m = L.trashed(null, 1_000)
        assertTrue(L.isTrashed(m))
        m = L.restored(m, 2_000)
        assertFalse(L.isTrashed(m))
        m = L.trashed(m, 3_000)
        assertTrue(L.isTrashed(m))
        assertFalse(m.lg)
    }

    @Test
    fun ownActionWinsEvenWithClockBehind() {
        val other = L.restored(L.trashed(null, 10_000), 20_000) // another phone restored at 20 s
        val mine = L.trashed(other, 5_000) // this phone's clock says 5 s
        assertTrue(L.isTrashed(mine))
        val unstar = L.starred(L.starred(null, true, 9_000), false, 1_000)
        assertFalse(L.isStarred(unstar))
    }

    @Test
    fun mergeIsOrderIndependent() {
        val a = mapOf(f1 to L.trashed(null, 100), f2 to L.starred(null, true, 50))
        val b = mapOf(f1 to L.restored(L.trashed(null, 100), 200), L.vfKey("vf_1") to L.trashed(null, 300))
        val ab = L.mergeMaps(a, b)
        val ba = L.mergeMaps(b, a)
        assertEquals(ab, ba)
        assertFalse(L.isTrashed(ab[f1]))
        assertTrue(L.isStarred(ab[f2]))
        assertTrue(L.isTrashed(ab[L.vfKey("vf_1")]))
        assertEquals(ab, L.mergeMaps(ab, ab))
    }

    @Test
    fun placementLaterWins() {
        val a = L.placed(null, "vf_a", 100)
        val b = L.placed(null, "vf_b", 200)
        assertEquals("vf_b", L.merge(a, b).vf)
        assertEquals("vf_b", L.merge(b, a).vf)
        // equal times pick the same value in both orders
        val c = ItemMarks(vf = "vf_c", vfAt = 5)
        val d = ItemMarks(vf = "vf_d", vfAt = 5)
        assertEquals(L.merge(c, d).vf, L.merge(d, c).vf)
    }

    @Test
    fun legacyMessageOnlyKeysAreIgnored() {
        val m = L.fromLegacyTrash(mapOf("-1001_2097152" to 10L, "2097152" to 10L), mapOf("vf_9" to 5L, "-1003" to 7L))
        assertTrue(L.isTrashed(m[f1]))
        assertNull(m[f2])
        assertEquals(3, m.size)
        assertTrue(m.values.all { it.lg })
        assertTrue(L.isTrashed(m[L.chatKey(-1003)]))
    }

    @Test
    fun legacyEntriesAreNeverDeletedAutomatically() {
        val legacy = L.fromLegacyTrash(mapOf("1_2" to 10L), emptyMap()).getValue(L.fileKey(1, 2))
        assertFalse(L.autoDeleteDue(legacy, 1_000_000))
        val explicit = L.trashed(null, 10)
        assertTrue(L.autoDeleteDue(explicit, 1_000_000))
        assertFalse(L.autoDeleteDue(explicit, 5))
    }

    @Test
    fun freshInstallTakesCloudTrash() {
        // Empty local manifest (updatedAt 0) and a cloud manifest from an older version.
        val merged = L.mergeManifestItems(
            emptyMap(), true, emptyMap(), emptyMap(), 0L,
            emptyMap(), true, mapOf("1_2" to 5_000L, "2" to 5_000L), mapOf("vf_1" to 6_000L), 100L
        )
        assertTrue(L.isTrashed(merged[L.fileKey(1, 2)]))
        assertTrue(L.isTrashed(merged[L.vfKey("vf_1")]))
    }

    @Test
    fun newerLegacyManifestRestoresWhatItDoesNotList() {
        val base = mapOf(L.fileKey(1, 2) to L.trashed(null, 5_000), L.fileKey(1, 3) to L.trashed(null, 300_000))
        val merged = L.mergeManifestItems(
            base, false, emptyMap(), emptyMap(), 10L,
            emptyMap(), true, emptyMap(), emptyMap(), 100L // written at 100 s, lists nothing
        )
        assertFalse(L.isTrashed(merged[L.fileKey(1, 2)])) // trashed before 100 s, not listed -> restored there
        assertTrue(L.isTrashed(merged[L.fileKey(1, 3)])) // trashed after it was written -> stays
    }

    @Test
    fun olderLegacyManifestDoesNotBringBackRestoredItems() {
        val base = mapOf(L.fileKey(1, 4) to L.trashed(null, 900_000))
        val merged = L.mergeManifestItems(
            base, false, emptyMap(), emptyMap(), 1_000L,
            emptyMap(), true, mapOf("1_2" to 5_000L, "1_5" to 2_000_000L), emptyMap(), 50L
        )
        assertNull(merged[L.fileKey(1, 2)]) // old entry the newer side had removed
        assertTrue(L.isTrashed(merged[L.fileKey(1, 5)])) // trashed after the newer side was written
        assertTrue(L.isTrashed(merged[L.fileKey(1, 4)]))
    }

    @Test
    fun derivedTrashLists() {
        val items = mapOf(
            L.fileKey(-5, 7) to L.trashed(null, 11),
            L.vfKey("vf_3") to L.trashed(null, 12),
            L.chatKey(-9) to L.trashed(null, 13),
            L.fileKey(-5, 8) to L.restored(L.trashed(null, 1), 2)
        )
        assertEquals(mapOf("-5_7" to 11L), L.trashedFiles(items))
        assertEquals(mapOf("vf_3" to 12L, "-9" to 13L), L.trashedFolders(items))
    }

    @Test
    fun galleryPurgeAndBackUpAgain() {
        val k = L.galleryKey("ABC", 10)
        assertEquals("abc:10", k)
        var m = L.trashed(null, 100)
        m = L.purged(m, 200)
        assertTrue(L.isPurged(m))
        assertFalse(L.isTrashed(m))
        m = L.restored(m, 150) // "back up again" with a clock behind
        assertFalse(L.isPurged(m))
        assertFalse(L.isTrashed(m))
    }

    @Test
    fun trashAfterOldPurgeKeepsThirtyDays() {
        // Deleted for good on one phone (clock ahead), later a copy came back and was trashed.
        var m = L.purged(null, 500)
        m = L.trashed(m, 300)
        assertFalse(L.isPurged(m))
        assertTrue(L.isTrashed(m))
        assertFalse(L.autoDeleteDue(m, 400))
        // The purge after those 30 days wins again.
        m = L.purged(m, 450)
        assertTrue(L.isPurged(m))
        assertFalse(L.isTrashed(m))
    }

    @Test
    fun parseChatMessageKey() {
        assertEquals(-100123L to 456L, L.parseChatMessageKey("-100123_456"))
        assertNull(L.parseChatMessageKey("456"))
        assertNull(L.parseChatMessageKey("vf_1"))
    }

    @Test
    fun legacyTimestampsInSecondsAndMsNormalizeConsistently() {
        val secTime = 1_700_000_000L
        val msTime = 1_700_000_000_000L
        val fromSec = L.fromLegacyTrash(mapOf("100_1" to secTime), mapOf("vf_sec" to secTime))
        val fromMs = L.fromLegacyTrash(mapOf("100_1" to msTime), mapOf("vf_sec" to msTime))
        assertEquals(msTime, fromSec[L.fileKey(100, 1)]?.tr)
        assertEquals(msTime, fromMs[L.fileKey(100, 1)]?.tr)
        assertEquals(msTime, fromSec[L.vfKey("vf_sec")]?.tr)
        // Legacy entries remain protected from automatic purge even when normalized to old epoch ms
        assertFalse(L.autoDeleteDue(fromSec[L.fileKey(100, 1)], msTime + 90L * 24 * 60 * 60 * 1000))
    }

    @Test
    fun zeroChatKeysNormalizeToSavedMessagesChatId() {
        val legacy = L.fromLegacyTrash(mapOf("0_42" to 1_700_000_100_000L), emptyMap(), savedMessagesChatId = 777L)
        assertTrue(L.isTrashed(legacy[L.fileKey(777L, 42L)]))
        assertNull(legacy[L.fileKey(0L, 42L)])
    }

    @Test
    fun unprovenOrSameSecondLegacyNeverUntrashesV2Items() {
        val v2Items = mapOf(
            L.fileKey(1, 10) to L.trashed(null, 1_700_000_000_000L),
            L.vfKey("vf_trashed") to L.trashed(null, 1_700_000_000_000L)
        )
        // Same-second legacy manifest must NOT un-trash v2 items
        val sameSec = L.mergeManifestItems(
            v2Items, false, emptyMap(), emptyMap(), 1_700_000_000L,
            emptyMap(), true, emptyMap(), emptyMap(), 1_700_000_000L
        )
        assertTrue(L.isTrashed(sameSec[L.fileKey(1, 10)]))
        assertTrue(L.isTrashed(sameSec[L.vfKey("vf_trashed")]))

        // Zero-updatedAt (empty fresh) legacy manifest must NOT un-trash v2 items
        val zeroTime = L.mergeManifestItems(
            v2Items, false, emptyMap(), emptyMap(), 1_700_000_000L,
            emptyMap(), true, emptyMap(), emptyMap(), 0L
        )
        assertTrue(L.isTrashed(zeroTime[L.fileKey(1, 10)]))
        assertTrue(L.isTrashed(zeroTime[L.vfKey("vf_trashed")]))

        // Explicit allowOtherLegacyRestore=false protects v2 even if legacy updatedAt is higher
        val blocked = L.mergeManifestItems(
            v2Items, false, emptyMap(), emptyMap(), 1_700_000_000L,
            emptyMap(), true, emptyMap(), emptyMap(), 1_800_000_000L,
            allowOtherLegacyRestore = false
        )
        assertTrue(L.isTrashed(blocked[L.fileKey(1, 10)]))
        assertTrue(L.isTrashed(blocked[L.vfKey("vf_trashed")]))
    }
}
