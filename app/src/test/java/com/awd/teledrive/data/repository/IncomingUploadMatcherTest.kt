package com.awd.teledrive.data.repository

import com.awd.teledrive.ui.screens.home.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingUploadMatcherTest {

    private fun sampleUpload(
        id: String = "inc_1",
        slot: String = "default",
        targetChatId: Long = 0L,
        targetVirtualFolderId: String = "0",
        fileName: String = "photo.jpg",
        mimeType: String = "image/jpeg",
        phase: HomeIncomingPhase = HomeIncomingPhase.UPLOADING,
        finalMessageId: Long? = null,
        splitGroupId: String? = null,
        createdAt: Long = 1000L
    ) = HomeIncomingUpload(
        id = id,
        slot = slot,
        targetChatId = targetChatId,
        targetVirtualFolderId = targetVirtualFolderId,
        fileName = fileName,
        mimeType = mimeType,
        totalSize = 1024L,
        encrypted = false,
        phase = phase,
        finalMessageId = finalMessageId,
        splitGroupId = splitGroupId,
        createdAt = createdAt
    )

    @Test
    fun matchesFolder_normalizesRootZeroAndSavedMessagesChatId() {
        val savedChatId = 999_001L
        val uploadWithZero = sampleUpload(targetChatId = 0L, targetVirtualFolderId = "0")
        val uploadWithSavedId = sampleUpload(targetChatId = savedChatId, targetVirtualFolderId = "0")

        // Both match when user is at Home root (currentFolderId == null or savedChatId)
        assertTrue(IncomingUploadMatcher.matchesFolder(uploadWithZero, "default", null, "0", savedChatId))
        assertTrue(IncomingUploadMatcher.matchesFolder(uploadWithSavedId, "default", null, "0", savedChatId))
        assertTrue(IncomingUploadMatcher.matchesFolder(uploadWithZero, "default", savedChatId, "0", savedChatId))
        assertTrue(IncomingUploadMatcher.matchesFolder(uploadWithSavedId, "default", savedChatId, "0", savedChatId))
    }

    @Test
    fun matchesFolder_isolatesSlotsVirtualFoldersAndChannelChats() {
        val savedChatId = 999_001L
        val upload = sampleUpload(
            slot = "slot_2",
            targetChatId = -10012345L,
            targetVirtualFolderId = "vf_work"
        )

        assertTrue(IncomingUploadMatcher.matchesFolder(upload, "slot_2", -10012345L, "vf_work", savedChatId))
        assertFalse(IncomingUploadMatcher.matchesFolder(upload, "default", -10012345L, "vf_work", savedChatId))
        assertFalse(IncomingUploadMatcher.matchesFolder(upload, "slot_2", -10099999L, "vf_work", savedChatId))
        assertFalse(IncomingUploadMatcher.matchesFolder(upload, "slot_2", -10012345L, "0", savedChatId))
        assertFalse(IncomingUploadMatcher.matchesFolder(upload, "slot_2", null, "vf_work", savedChatId))
    }

    @Test
    fun matchesQueryAndFilter_handlesSearchAndAllFilterTypes() {
        val photo = sampleUpload(fileName = "Beach.jpg", mimeType = "image/jpeg")
        val video = sampleUpload(fileName = "Trip.mp4", mimeType = "video/mp4")
        val audio = sampleUpload(fileName = "Song.mp3", mimeType = "audio/mpeg")
        val pdf = sampleUpload(fileName = "Invoice.pdf", mimeType = "application/pdf")
        val apk = sampleUpload(fileName = "App.apk", mimeType = "application/vnd.android.package-archive")

        assertTrue(IncomingUploadMatcher.matchesQueryAndFilter(photo, "beach", FilterType.PHOTOS))
        assertFalse(IncomingUploadMatcher.matchesQueryAndFilter(photo, "mountain", FilterType.PHOTOS))
        assertFalse(IncomingUploadMatcher.matchesQueryAndFilter(photo, "", FilterType.VIDEOS))

        assertTrue(IncomingUploadMatcher.matchesQueryAndFilter(video, "", FilterType.VIDEOS))
        assertTrue(IncomingUploadMatcher.matchesQueryAndFilter(audio, "", FilterType.AUDIO))
        assertTrue(IncomingUploadMatcher.matchesQueryAndFilter(pdf, "", FilterType.DOCUMENTS))
        assertFalse(IncomingUploadMatcher.matchesQueryAndFilter(apk, "", FilterType.DOCUMENTS))
        assertTrue(IncomingUploadMatcher.matchesQueryAndFilter(apk, "", FilterType.APKS))
        assertTrue(IncomingUploadMatcher.matchesQueryAndFilter(apk, "", FilterType.ALL))
    }

    @Test
    fun visibleForFolder_handsOverOnFinalMessageIdAndCompletedSplitGroup() {
        val active = sampleUpload(id = "a", createdAt = 100L)
        val confirmedSingle = sampleUpload(
            id = "b",
            phase = HomeIncomingPhase.COMPLETED,
            finalMessageId = 42L,
            createdAt = 200L
        )
        val pendingSplit = sampleUpload(
            id = "c",
            phase = HomeIncomingPhase.UPLOADING,
            splitGroupId = "grp_1",
            createdAt = 300L
        )
        val completedSplit = sampleUpload(
            id = "d",
            phase = HomeIncomingPhase.COMPLETED,
            splitGroupId = "grp_2",
            createdAt = 400L
        )

        val visible = IncomingUploadMatcher.visibleForFolder(
            uploads = listOf(active, confirmedSingle, pendingSplit, completedSplit),
            activeSlot = "default",
            currentFolderId = null,
            currentVirtualFolderId = "0",
            savedMessagesChatId = 777L,
            searchQuery = "",
            filterType = FilterType.ALL,
            realFileIds = setOf(42L),
            completedSplitGroups = setOf("grp_1", "grp_2")
        )

        // confirmedSingle (id 42 in realFileIds) and completedSplit (COMPLETED + grp_2) vanish;
        // pendingSplit stays because it is still UPLOADING; sorted newest first.
        assertEquals(listOf("c", "a"), visible.map { it.id })
    }

    @Test
    fun scaledProgress_hidesPercentageUntilUploadingAndReaches99Percent() {
        val waiting = IncomingUploadMatcher.scaledProgress(HomeIncomingPhase.WAITING, 0f, encrypted = true, stagedFromUri = true)
        val prepEnd = IncomingUploadMatcher.scaledProgress(HomeIncomingPhase.PREPARING, 1f, encrypted = true, stagedFromUri = true)
        val lockEnd = IncomingUploadMatcher.scaledProgress(HomeIncomingPhase.LOCKING, 1f, encrypted = true, stagedFromUri = true)
        val upStart = IncomingUploadMatcher.scaledProgress(HomeIncomingPhase.UPLOADING, 0f, encrypted = true, stagedFromUri = true)
        val upMid = IncomingUploadMatcher.scaledProgress(HomeIncomingPhase.UPLOADING, 0.5f, encrypted = true, stagedFromUri = true)
        val upEnd = IncomingUploadMatcher.scaledProgress(HomeIncomingPhase.UPLOADING, 1f, encrypted = true, stagedFromUri = true)
        val done = IncomingUploadMatcher.scaledProgress(HomeIncomingPhase.COMPLETED, 1f, encrypted = true, stagedFromUri = true)

        assertFalse(IncomingUploadMatcher.showsPercentage(HomeIncomingPhase.WAITING))
        assertFalse(IncomingUploadMatcher.showsPercentage(HomeIncomingPhase.PREPARING))
        assertFalse(IncomingUploadMatcher.showsPercentage(HomeIncomingPhase.LOCKING))
        assertTrue(IncomingUploadMatcher.showsPercentage(HomeIncomingPhase.UPLOADING))

        assertEquals(0f, waiting, 0.001f)
        assertEquals(0f, prepEnd, 0.001f)
        assertEquals(0f, lockEnd, 0.001f)
        assertEquals(0f, upStart, 0.001f)
        assertTrue(upMid > upStart && upMid < upEnd)
        assertEquals(0.99f, upEnd, 0.001f)
        assertEquals(1f, done, 0.001f)
    }

    @Test
    fun splitProgress_advancesAcrossPartsWithoutExceeding99Percent() {
        val p0Start = IncomingUploadMatcher.splitProgress(doneParts = 0, totalParts = 4, currentPartProgress = 0f)
        val p0Half = IncomingUploadMatcher.splitProgress(doneParts = 0, totalParts = 4, currentPartProgress = 0.5f)
        val p2Half = IncomingUploadMatcher.splitProgress(doneParts = 2, totalParts = 4, currentPartProgress = 0.5f)
        val p3End = IncomingUploadMatcher.splitProgress(doneParts = 3, totalParts = 4, currentPartProgress = 1f)

        assertEquals(0f, p0Start, 0.001f)
        assertTrue(p0Start < p0Half)
        assertTrue(p0Half < p2Half)
        assertTrue(p2Half < p3End)
        assertEquals(0.99f, p3End, 0.001f)
    }

    @Test
    fun visibleForFolder_excludesCancelledUploadsButKeepsFailedAndActive() {
        val active = sampleUpload(id = "a", phase = HomeIncomingPhase.UPLOADING, createdAt = 100L)
        val cancelled = sampleUpload(id = "b", phase = HomeIncomingPhase.CANCELLED, createdAt = 200L)
        val failed = sampleUpload(id = "c", phase = HomeIncomingPhase.FAILED, createdAt = 300L)

        val visible = IncomingUploadMatcher.visibleForFolder(
            uploads = listOf(active, cancelled, failed),
            activeSlot = "default",
            currentFolderId = null,
            currentVirtualFolderId = "0",
            savedMessagesChatId = 777L,
            searchQuery = "",
            filterType = FilterType.ALL,
            realFileIds = emptySet(),
            completedSplitGroups = emptySet()
        )

        assertEquals(listOf("c", "a"), visible.map { it.id })
    }
}
