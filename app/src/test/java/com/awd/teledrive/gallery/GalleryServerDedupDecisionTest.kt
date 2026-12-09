package com.awd.teledrive.gallery

import org.junit.Assert.assertEquals
import org.junit.Test

class GalleryServerDedupDecisionTest {

    @Test
    fun unknownServerSearch_defersWithoutUploadingDuplicate() {
        assertEquals(
            GalleryServerDedupDecision.Action.DEFER_RETRY,
            GalleryServerDedupDecision.decide(
                outcome = GalleryBackupEngine.ServerSearchOutcome.UNKNOWN,
                hasCompleteCopy = false
            )
        )
    }

    @Test
    fun notFound_allowsUpload() {
        assertEquals(
            GalleryServerDedupDecision.Action.UPLOAD,
            GalleryServerDedupDecision.decide(
                outcome = GalleryBackupEngine.ServerSearchOutcome.NOT_FOUND,
                hasCompleteCopy = false
            )
        )
    }

    @Test
    fun foundComplete_marksDone_whileFoundIncomplete_uploads() {
        assertEquals(
            GalleryServerDedupDecision.Action.MARK_DONE,
            GalleryServerDedupDecision.decide(
                outcome = GalleryBackupEngine.ServerSearchOutcome.FOUND,
                hasCompleteCopy = true
            )
        )
        assertEquals(
            GalleryServerDedupDecision.Action.UPLOAD,
            GalleryServerDedupDecision.decide(
                outcome = GalleryBackupEngine.ServerSearchOutcome.FOUND,
                hasCompleteCopy = false
            )
        )
    }
}
