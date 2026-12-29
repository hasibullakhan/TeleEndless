package com.awd.teledrive.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Unit test suite for T-UPLOAD-03 (TeleEndless 3.18.3-beta.1):
 * - Slice 1: HomeUploadReconcile matching & monotonicity guards, UploadJobStore saveIfAbsent/upsert
 *   race fix, UploadResumePlan extended matcher, HomeIncomingUpload CONFIRMING/UNCONFIRMED state
 *   invariants, TransferBatchSessionTracker neutral UNCONFIRMED accounting.
 * - Slice 2: UploadLifecycleLogger privacy-safe reconcile & send-result lag diagnostics.
 */
class TUpload03ReconcileAndConfirmTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // -------------------------------------------------------------------------
    // 1. HomeUploadReconcile matcher & monotonic preSendMaxConfirmedMsgId guard
    // -------------------------------------------------------------------------

    @Test
    fun reconcile_matchesByRemoteUniqueIdFirst_evenWhenSizeIsZero() {
        val target = HomeUploadReconcile.Target(
            chatId = 100L,
            slot = "default",
            virtualFolderId = "vf_hot",
            fileName = "42185.png",
            expectedCaption = "42185.png [VF:vf_hot] [OTIME:1767047800]",
            expectedByteSize = 2_500_000L,
            isEncrypted = false,
            remoteUniqueId = "AgAD_unique_42185",
            attemptStartedAtMs = 1_767_047_800_000L,
            preSendMaxConfirmedMsgId = 5000L
        )
        val wrongOlder = HomeUploadReconcile.Candidate(
            messageId = 4999L,
            chatId = 100L,
            isConfirmed = true,
            dateSec = 1_767_047_790L,
            caption = "42185.png [VF:vf_hot] [OTIME:1767047800]",
            fileName = "42185.png",
            virtualFolderId = "vf_hot",
            byteSize = 2_500_000L,
            remoteUniqueId = "AgAD_older"
        )
        val rightUniqueId = HomeUploadReconcile.Candidate(
            messageId = 5012L,
            chatId = 100L,
            isConfirmed = true,
            dateSec = 1_767_047_810L,
            caption = "42185.png [VF:vf_hot]",
            fileName = "42185.png",
            virtualFolderId = "vf_hot",
            byteSize = 0L, // TDLib history sometimes reports 0 until hydrated
            remoteUniqueId = "AgAD_unique_42185"
        )

        val match = HomeUploadReconcile.findBestMatch(target, listOf(wrongOlder, rightUniqueId))
        assertNotNull(match)
        assertEquals(5012L, match!!.candidate.messageId)
        assertEquals(HomeUploadReconcile.MatchConfidence.UNIQUE_ID, match.confidence)
    }

    @Test
    fun reconcile_matchesByExactCaptionAndSize_andRejectsPreExistingSameFile() {
        val target = HomeUploadReconcile.Target(
            chatId = 100L,
            slot = "default",
            virtualFolderId = "vf_hot",
            fileName = "42045.jpg",
            expectedCaption = "42045.jpg [VF:vf_hot] [OTIME:1766870000]",
            expectedByteSize = 842_854L,
            isEncrypted = false,
            remoteUniqueId = null,
            attemptStartedAtMs = 1_767_047_800_000L,
            preSendMaxConfirmedMsgId = 9000L
        )
        // Intentional manual re-upload: an older copy with identical name/caption/size exists BEFORE send
        val preExisting = HomeUploadReconcile.Candidate(
            messageId = 9000L,
            chatId = 100L,
            isConfirmed = true,
            dateSec = 1_767_047_799L,
            caption = "42045.jpg [VF:vf_hot] [OTIME:1766870000]",
            fileName = "42045.jpg",
            virtualFolderId = "vf_hot",
            byteSize = 842_854L
        )
        assertNull(
            "Pre-existing copy at or below preSendMaxConfirmedMsgId must never match a new send",
            HomeUploadReconcile.findBestMatch(target, listOf(preExisting))
        )

        val newConfirmed = preExisting.copy(
            messageId = 9004L,
            dateSec = 1_767_047_812L
        )
        val match = HomeUploadReconcile.findBestMatch(target, listOf(preExisting, newConfirmed))
        assertNotNull(match)
        assertEquals(9004L, match!!.candidate.messageId)
        assertEquals(HomeUploadReconcile.MatchConfidence.CAPTION_SIZE, match.confidence)
    }

    @Test
    fun reconcile_matchesByFolderNameSize_andRejectsDifferentFolderOrSize() {
        val target = HomeUploadReconcile.Target(
            chatId = 100L,
            slot = "default",
            virtualFolderId = "vf_hot",
            fileName = "42041.jpg",
            expectedCaption = "42041.jpg [VF:vf_hot] [OTIME:1766870000]",
            expectedByteSize = 701_000L,
            isEncrypted = false,
            remoteUniqueId = null,
            attemptStartedAtMs = 1_767_047_800_000L,
            preSendMaxConfirmedMsgId = 100L
        )
        val wrongFolder = HomeUploadReconcile.Candidate(
            messageId = 105L,
            chatId = 100L,
            isConfirmed = true,
            dateSec = 1_767_047_805L,
            caption = "42041.jpg [VF:vf_other]",
            fileName = "42041.jpg",
            virtualFolderId = "vf_other",
            byteSize = 701_000L
        )
        val wrongSize = HomeUploadReconcile.Candidate(
            messageId = 106L,
            chatId = 100L,
            isConfirmed = true,
            dateSec = 1_767_047_805L,
            caption = "42041.jpg [VF:vf_hot]",
            fileName = "42041.jpg",
            virtualFolderId = "vf_hot",
            byteSize = 999_999L
        )
        assertNull(HomeUploadReconcile.findBestMatch(target, listOf(wrongFolder, wrongSize)))

        val rightFolderAndSize = HomeUploadReconcile.Candidate(
            messageId = 107L,
            chatId = 100L,
            isConfirmed = true,
            dateSec = 1_767_047_806L,
            caption = "42041.jpg [VF:vf_hot]",
            fileName = "42041.jpg",
            virtualFolderId = "vf_hot",
            byteSize = 701_000L
        )
        val match = HomeUploadReconcile.findBestMatch(target, listOf(wrongFolder, wrongSize, rightFolderAndSize))
        assertNotNull(match)
        assertEquals(107L, match!!.candidate.messageId)
        assertEquals(HomeUploadReconcile.MatchConfidence.FOLDER_NAME_SIZE, match.confidence)
    }

    @Test
    fun reconcile_handlesEncryptedAndEmptyZeroBytePayloads_andEffectiveFileSize() {
        val encTarget = HomeUploadReconcile.Target(
            chatId = 100L,
            slot = "default",
            virtualFolderId = "vf_hot",
            fileName = "secret.png",
            expectedCaption = "[ENC] secret.png [VF:vf_hot]",
            expectedByteSize = 2_500_028L,
            isEncrypted = true,
            remoteUniqueId = null,
            attemptStartedAtMs = 1_767_047_800_000L,
            preSendMaxConfirmedMsgId = 200L
        )
        val encCandidate = HomeUploadReconcile.Candidate(
            messageId = 205L,
            chatId = 100L,
            isConfirmed = true,
            dateSec = 1_767_047_802L,
            caption = "[ENC] secret.png [VF:vf_hot]",
            fileName = "secret.png",
            virtualFolderId = "vf_hot",
            byteSize = HomeUploadReconcile.effectiveTelegramFileSize(size = 0L, expectedSize = 2_500_028L),
            isEncrypted = true
        )
        val encMatch = HomeUploadReconcile.findBestMatch(encTarget, listOf(encCandidate))
        assertNotNull(encMatch)
        assertEquals(HomeUploadReconcile.MatchConfidence.CAPTION_SIZE, encMatch!!.confidence)

        val emptyTarget = HomeUploadReconcile.Target(
            chatId = 100L,
            slot = "default",
            virtualFolderId = "0",
            fileName = "empty.txt",
            expectedCaption = "[EMPTY0] empty.txt",
            expectedByteSize = 1L,
            isEncrypted = false,
            remoteUniqueId = null,
            attemptStartedAtMs = 1_767_047_800_000L,
            preSendMaxConfirmedMsgId = 200L
        )
        val emptyCandidate = HomeUploadReconcile.Candidate(
            messageId = 206L,
            chatId = 100L,
            isConfirmed = true,
            dateSec = 1_767_047_803L,
            caption = "[EMPTY0] empty.txt",
            fileName = "empty.txt",
            virtualFolderId = "0",
            byteSize = 1L
        )
        val emptyMatch = HomeUploadReconcile.findBestMatch(emptyTarget, listOf(emptyCandidate))
        assertNotNull(emptyMatch)
        assertEquals(206L, emptyMatch!!.candidate.messageId)
    }

    @Test
    fun reconcile_scheduleAndHistoryBounds_matchSpec() {
        assertEquals(6, HomeUploadReconcile.RECONCILE_DELAYS_MS.size)
        assertEquals(90_000L, HomeUploadReconcile.RECONCILE_DELAYS_MS.sum())
        assertEquals(15, HomeUploadReconcile.HISTORY_MAX_PAGES)
        assertEquals(60, HomeUploadReconcile.HISTORY_TARGET_SCAN_COUNT)
        assertEquals(2_500_000L, HomeUploadReconcile.effectiveTelegramFileSize(0L, 2_500_000L))
        assertEquals(2_600_000L, HomeUploadReconcile.effectiveTelegramFileSize(2_600_000L, 2_500_000L))
    }

    // -------------------------------------------------------------------------
    // 2. UploadJobStore.saveIfAbsent & upsert eliminate async overwrite race
    // -------------------------------------------------------------------------

    @Test
    fun uploadJobStore_saveIfAbsentDoesNotClobberUpdatedJob_andUpsertPersistsNewFields() {
        val dir = tmp.newFolder("jobs")
        val store = UploadJobStore(dir)
        val key = "inc_race_1"
        val initialJob = UploadJob(
            key = key,
            slot = "default",
            fileName = "42185.png",
            chatId = 100L,
            virtualFolderId = "vf_hot",
            size = 2_500_000L,
            sourcePath = "",
            caption = "42185.png [VF:vf_hot]",
            createdAt = 1_767_047_800_000L,
            selectionOrder = 1L,
            sourceUri = "content://media/42185"
        )

        // Worker updates the job BEFORE the delayed async initialJob save runs
        val upserted = store.upsert(key, fallback = { initialJob }) { cur ->
            cur.copy(
                sourcePath = "/data/staged/42185.png",
                sentCaption = "42185.png [VF:vf_hot] [OTIME:1767047800]",
                sentAt = 1_767_047_801_000L,
                remoteUniqueId = "AgAD_live_42185",
                preSendMaxConfirmedMsgId = 7777L,
                sentByteSize = 2_500_000L
            )
        }
        assertEquals("/data/staged/42185.png", upserted.sourcePath)
        assertEquals("AgAD_live_42185", upserted.remoteUniqueId)
        assertEquals(7777L, upserted.preSendMaxConfirmedMsgId)

        // Late async initialJob save fires via saveIfAbsent -> MUST NOT overwrite!
        val saved = store.saveIfAbsent(initialJob)
        assertFalse("saveIfAbsent must return false when job already exists", saved)

        // Reload from disk to verify persisted JSON retained all reconcile fields
        val reloaded = UploadJobStore(dir).load(key)
        assertNotNull(reloaded)
        assertEquals("/data/staged/42185.png", reloaded!!.sourcePath)
        assertEquals("42185.png [VF:vf_hot] [OTIME:1767047800]", reloaded.sentCaption)
        assertEquals("AgAD_live_42185", reloaded.remoteUniqueId)
        assertEquals(7777L, reloaded.preSendMaxConfirmedMsgId)
        assertEquals(2_500_000L, reloaded.sentByteSize)
        assertEquals(1_767_047_801_000L, reloaded.sentAt)
    }

    // -------------------------------------------------------------------------
    // 3. UploadResumePlan extended matcher honors preSendMaxConfirmedMsgId & uniqueId
    // -------------------------------------------------------------------------

    @Test
    fun uploadResumePlan_extendedMatchesCopy_blocksPreExistingAndMatchesUniqueId() {
        val job = UploadJob(
            key = "inc_resume_1",
            slot = "default",
            fileName = "42183.png",
            chatId = 100L,
            virtualFolderId = "vf_hot",
            size = 2_600_000L,
            sourcePath = "/data/staged/42183.png",
            caption = "42183.png [VF:vf_hot]",
            createdAt = 1_767_047_800_000L,
            sentCaption = "42183.png [VF:vf_hot]",
            sentAt = 1_767_047_800_000L,
            remoteUniqueId = "AgAD_42183",
            preSendMaxConfirmedMsgId = 8000L,
            sentByteSize = 2_600_000L
        )

        // Pre-existing copy before send must be rejected
        assertFalse(
            UploadResumePlan.matchesCopy(
                job = job,
                messageId = 8000L,
                messageDateSec = 1_767_047_805L,
                messageCaption = "42183.png [VF:vf_hot]",
                messageSize = 2_600_000L,
                messageUniqueId = "AgAD_old"
            )
        )

        // New copy with matching remoteUniqueId matches even if TDLib reports size=0
        assertTrue(
            UploadResumePlan.matchesCopy(
                job = job,
                messageId = 8001L,
                messageDateSec = 1_767_047_805L,
                messageCaption = "42183.png [VF:vf_hot]",
                messageSize = 0L,
                messageUniqueId = "AgAD_42183"
            )
        )

        // Legacy 4-arg overload stays backward-compatible
        assertTrue(
            UploadResumePlan.matchesCopy(
                job = job,
                messageDateSec = 1_767_047_805L,
                messageCaption = "42183.png [VF:vf_hot]",
                messageSize = 2_600_000L
            )
        )
    }

    // -------------------------------------------------------------------------
    // 4. HomeIncomingUpload CONFIRMING & UNCONFIRMED state invariants
    // -------------------------------------------------------------------------

    @Test
    fun homeIncomingUpload_confirmingAndUnconfirmedInvariants_neverTriggerRedFailOrBlindRetry() {
        val base = HomeIncomingUpload(
            id = "inc_1",
            slot = "default",
            targetChatId = 100L,
            targetVirtualFolderId = "vf_hot",
            fileName = "42185.png",
            mimeType = "image/png",
            totalSize = 2_500_000L,
            encrypted = false,
            retryUri = "content://media/42185",
            retryFilePath = "/data/staged/42185.png"
        )

        val confirming = base.copy(phase = HomeIncomingPhase.CONFIRMING, progress = 0.99f)
        assertTrue(confirming.isActive)
        assertTrue(confirming.isConfirming)
        assertFalse(confirming.isUnconfirmed)
        assertFalse(confirming.isTerminalFailureOrCancel)
        assertFalse("Retry must be blocked while CONFIRMING", confirming.canRetry)
        assertFalse(confirming.canUploadAgainAfterVerifiedAbsent)
        assertFalse("CONFIRMING uses indeterminate indicator, not 100% pct", IncomingUploadMatcher.showsPercentage(confirming.phase))

        val unconfirmedUnchecked = base.copy(phase = HomeIncomingPhase.UNCONFIRMED, verifiedAbsent = false)
        assertFalse(unconfirmedUnchecked.isActive)
        assertFalse(unconfirmedUnchecked.isConfirming)
        assertTrue(unconfirmedUnchecked.isUnconfirmed)
        assertFalse("UNCONFIRMED is neutral, never terminal failure", unconfirmedUnchecked.isTerminalFailureOrCancel)
        assertFalse("Blind retry must stay blocked on unverified UNCONFIRMED", unconfirmedUnchecked.canRetry)
        assertFalse(
            "Upload again must stay locked until reconcile proves absence",
            unconfirmedUnchecked.canUploadAgainAfterVerifiedAbsent
        )

        val unconfirmedVerifiedAbsent = unconfirmedUnchecked.copy(verifiedAbsent = true)
        assertFalse(unconfirmedVerifiedAbsent.isTerminalFailureOrCancel)
        assertFalse(unconfirmedVerifiedAbsent.canRetry)
        assertTrue(
            "Explicit Upload again unlocks ONLY after reconcile proved absence + retry source exists",
            unconfirmedVerifiedAbsent.canUploadAgainAfterVerifiedAbsent
        )

        val unconfirmedNoSource = unconfirmedVerifiedAbsent.copy(retryUri = null, retryFilePath = null, splitGroupId = null)
        assertFalse(unconfirmedNoSource.canUploadAgainAfterVerifiedAbsent)

        // Transfers projection: CONFIRMING stays visible as active; UNCONFIRMED settles in folder
        val unbound = IncomingUploadMatcher.unboundActiveForTransfers(
            incoming = listOf(confirming, unconfirmedUnchecked),
            activeSlot = "default",
            existingTransferKeys = emptySet(),
            aliases = emptyMap()
        )
        assertEquals(listOf("inc_1"), unbound.map { it.id })
        assertEquals(HomeIncomingPhase.CONFIRMING, unbound.single().phase)
    }

    // -------------------------------------------------------------------------
    // 5. TransferBatchSessionTracker: UNCONFIRMED is NEVER counted as FAILED
    // -------------------------------------------------------------------------

    @Test
    fun batchTracker_unconfirmedItemsNeverCountAsFailed_andResolveToCompletedWhenLateConfirmed() {
        var now = 10_000L
        val tracker = TransferBatchSessionTracker(isDownload = false, clockMs = { now })

        val initialItems = (1..11).map { i ->
            BatchTrackableItem(
                key = "k_$i",
                fileName = "photo_$i.png",
                totalBytes = 2_000_000L,
                doneBytes = 1_000_000L,
                progress = 0.5f,
                state = BatchItemState.ACTIVE_RUNNING
            )
        }
        val running = tracker.update(initialItems, emptyMap())
        assertNotNull(running)
        assertEquals(11, running!!.totalCount)
        assertEquals(0, running.failedCount)
        assertEquals(0, running.unconfirmedCount)

        // Reproduce 29 Dec scenario: 7 confirmed + 4 unconfirmed past reconcile window
        now += 5_000L
        val partialItems = (1..11).map { i ->
            if (i <= 7) {
                BatchTrackableItem(
                    key = "k_$i",
                    fileName = "photo_$i.png",
                    totalBytes = 2_000_000L,
                    doneBytes = 2_000_000L,
                    progress = 1f,
                    state = BatchItemState.COMPLETED
                )
            } else {
                BatchTrackableItem(
                    key = "k_$i",
                    fileName = "photo_$i.png",
                    totalBytes = 2_000_000L,
                    doneBytes = 1_980_000L,
                    progress = 0.99f,
                    state = BatchItemState.UNCONFIRMED
                )
            }
        }
        val partial = tracker.update(partialItems, emptyMap())
        assertNotNull(partial)
        assertEquals(7, partial!!.completedCount)
        assertEquals(4, partial.unconfirmedCount)
        assertEquals("UNCONFIRMED items must NEVER inflate failedCount", 0, partial.failedCount)
        assertEquals(OperationPhase.PARTIAL, partial.terminalPhase)
        assertTrue(partial.isTerminal)

        // If all 4 later confirm via reconcile or late UpdateMessageSendSucceeded, batch settles cleanly
        now += 1_000L
        val allConfirmed = (1..11).map { i ->
            BatchTrackableItem(
                key = "k_$i",
                fileName = "photo_$i.png",
                totalBytes = 2_000_000L,
                doneBytes = 2_000_000L,
                progress = 1f,
                state = BatchItemState.COMPLETED
            )
        }
        val settled = tracker.update(allConfirmed, emptyMap())
        assertNotNull(settled)
        assertEquals(11, settled!!.completedCount)
        assertEquals(0, settled.unconfirmedCount)
        assertEquals(0, settled.failedCount)
    }

    // -------------------------------------------------------------------------
    // 6. Slice 2 privacy-safe diagnostics breadcrumbs (zero PII/filenames/URIs)
    // -------------------------------------------------------------------------

    @Test
    fun uploadLifecycleLogger_slice2Events_emitStructuredPrivacySafeBreadcrumbs() {
        val lines = mutableListOf<String>()
        val prev = UploadLifecycleLogger.testObserver
        UploadLifecycleLogger.testObserver = { lines.add(it) }
        try {
            UploadLifecycleLogger.send404Enter(key = "inc_42185", sinceSendMs = 15_200L, allBytesSent = true, hasUniqueId = true)
            UploadLifecycleLogger.reconcileAttempt(key = "inc_42185", attempt = 2, connected = true)
            UploadLifecycleLogger.reconcileHit(key = "inc_42185", source = "history", matchKind = "caption_size", pages = 2, elapsedMs = 8_120L)
            UploadLifecycleLogger.reconcileMiss(key = "inc_42183", reason = "absent", attempts = 6, elapsedMs = 90_000L)
            UploadLifecycleLogger.sendResultLag(key = "msg_991", lagMs = 1_450L, late = true)
            UploadLifecycleLogger.retryBlockedDuplicate(key = "inc_42045", source = "room")
        } finally {
            UploadLifecycleLogger.testObserver = prev
        }

        assertEquals(6, lines.size)
        assertTrue(lines[0].contains("ev=send_404_enter") && lines[0].contains("all_bytes=1") && lines[0].contains("has_uid=1"))
        assertTrue(lines[1].contains("ev=reconcile_try") && lines[1].contains("try=2") && lines[1].contains("conn=1"))
        assertTrue(lines[2].contains("ev=reconcile_hit") && lines[2].contains("src=history") && lines[2].contains("kind=caption_size"))
        assertTrue(lines[3].contains("ev=reconcile_miss") && lines[3].contains("reason=absent") && lines[3].contains("tries=6"))
        assertTrue(lines[4].contains("ev=send_result_lag") && lines[4].contains("lag_ms=1450") && lines[4].contains("late=1"))
        assertTrue(lines[5].contains("ev=retry_blocked_dup") && lines[5].contains("src=room"))

        // Privacy guarantee: no raw filenames, paths, or URIs anywhere
        val combined = lines.joinToString("\n")
        assertFalse(combined.contains(".png"))
        assertFalse(combined.contains(".jpg"))
        assertFalse(combined.contains("content://"))
        assertFalse(combined.contains("/storage/"))
    }
}
