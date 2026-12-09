package com.awd.teledrive.gallery

/**
 * Pure decision rule for [GalleryBackupEngine] after searching Telegram for an existing backup
 * copy by SHA-256 (#28).
 */
object GalleryServerDedupDecision {
    enum class Action {
        /** A complete backup copy was confirmed on Telegram — mark queue item DONE. */
        MARK_DONE,
        /** Search definitively found no copy — safe to upload. */
        UPLOAD,
        /** Search failed or timed out — defer item as PENDING without uploading a duplicate. */
        DEFER_RETRY
    }

    fun decide(
        outcome: GalleryBackupEngine.ServerSearchOutcome,
        hasCompleteCopy: Boolean
    ): Action = when (outcome) {
        GalleryBackupEngine.ServerSearchOutcome.FOUND -> if (hasCompleteCopy) Action.MARK_DONE else Action.UPLOAD
        GalleryBackupEngine.ServerSearchOutcome.NOT_FOUND -> Action.UPLOAD
        GalleryBackupEngine.ServerSearchOutcome.UNKNOWN -> Action.DEFER_RETRY
    }
}
