package com.awd.teledrive.data.repository

import com.awd.teledrive.domain.model.DriveItem
import com.awd.teledrive.domain.model.DriveRestoreStatus
import com.awd.teledrive.domain.model.ItemMarks
import com.awd.teledrive.domain.model.ManifestStateLogic
import com.awd.teledrive.domain.model.TeleDriveManifest
import org.junit.Assert.*
import org.junit.Test
import kotlin.io.path.createTempDirectory

class DriveReliabilityTest {
    private val planner = MoveCopyQueuePlanner
    private val old = PrimaryFile(10, 100, "old-file")
    private val newest = PrimaryFile(20, 200, "new-file")
    private val file = DriveItem.File(23, 100, "photo.jpg", 80, "image/jpeg", 2)
    private val item = MoveCopyJobItem(100, 23, fileName = "photo.jpg", size = 80, mimeType = "image/jpeg")

    @Test fun recentVerifiedRefreshOnlyReusesCurrentSession() {
        assertTrue(VerificationPolicy.fresh(true, 1, 300000))
        assertFalse(VerificationPolicy.fresh(true, 1, 300001))
        assertFalse(VerificationPolicy.fresh(false, 1, 100))
        assertFalse(VerificationPolicy.fresh(true, 0, 100))
        assertFalse(VerificationPolicy.fresh(true, 200, 100))
    }

    @Test fun olderUnreadableFileRequiresExactConfirmedCanonicalMerge() {
        val primary = TeleDriveManifest(stateVersion = 2,
            items = mapOf("f:100_23" to ItemMarks(tr = 1700000000000L)))
        val result = ManifestStateLogic.mergeCloudCandidates(
            local = TeleDriveManifest(), fileManifests = listOf(primary), textManifests = emptyList(),
            savedMessagesChatId = 100
        )
        val checksum = result.merged.stateChecksum
        val proof = setOf(old.receipt(newest.id, checksum))
        assertTrue(VerificationPolicy.superseded(old, newest, checksum, proof))
        assertFalse(VerificationPolicy.superseded(old, newest, checksum, emptySet()))
        assertFalse(VerificationPolicy.superseded(old.copy(remoteId = "edited"), newest, checksum, proof))
        assertFalse(VerificationPolicy.superseded(old, newest, "changed", proof))
        assertFalse(VerificationPolicy.superseded(old, newest.copy(date = 99), checksum, proof))
        assertFalse(VerificationPolicy.superseded(old, newest.copy(id = 21), checksum, proof))
    }

    @Test fun newestFailureCannotBeSupersededEvenWithReceipt() {
        assertFalse(VerificationPolicy.superseded(newest, newest, "abc", setOf(newest.receipt(20, "abc"))))
        assertFalse(VerificationPolicy.superseded(newest, old, "abc", setOf(newest.receipt(10, "abc"))))
    }

    @Test fun backoffCapsAndRequiresOnlineForeground() {
        assertEquals(listOf(5, 15, 30, 60, 300, 300, 300), (1..7).map(VerificationPolicy::retrySeconds))
        assertFalse(VerificationPolicy.canRetry(false, true))
        assertFalse(VerificationPolicy.canRetry(true, false))
        assertFalse(VerificationPolicy.canRetry(false, false))
        assertTrue(VerificationPolicy.canRetry(true, true))
    }

    @Test fun settingsRetainsTimestampAndShowsFailureDetails() {
        assertEquals("Not verified yet", driveStateText(DriveRestoreStatus.Idle, "", ""))
        assertEquals("Verified · 09:00", driveStateText(DriveRestoreStatus.Idle, "09:00", ""))
        assertEquals("Verifying", driveStateText(DriveRestoreStatus.Syncing, "09:00", ""))
        assertEquals("Retrying · attempt 4 · 60s\n1/2 files · 20 decode",
            driveStateText(DriveRestoreStatus.Retrying(4, 60), "09:00", "1/2 files · 20 decode"))
    }

    @Test fun duplicateKeysDoNotCollapseDifferentChats() {
        val other = file.copy(parentChatId = -10)
        val folder = DriveItem.Folder(1, name = "test", isVirtual = true, virtualId = "vf_1")
        assertEquals(listOf(file, other, folder), uniqueDriveItems(
            listOf(file, file.copy(name = "stale"), other, folder, folder.copy(id = 2))))
    }

    @Test fun stalePreviewPageIsEmptyAfterLastOrOnlyItemIsDeleted() {
        val pages = listOf(file, file.copy(id = 24), file.copy(id = 25))
        assertEquals(25L, previewFileAt(pages, 2)?.id)
        assertNull(previewFileAt(pages.dropLast(1), 2))
        assertNull(previewFileAt(pages.take(1).drop(1), 0))
        assertNull(previewFileAt(pages, -1))
        assertEquals(25L, previewFileAt(pages.filterNot { it.id == 24L }, 1)?.id)
    }

    @Test fun uploadAndMoveWaitersAreIsolatedAcrossChatsAndSlots() {
        val upload = SendKey("default", 100, -1)
        val move = SendKey("default", -10, -1)
        val other = SendKey("second", 100, -1)
        val pending = java.util.concurrent.ConcurrentHashMap<SendKey, String>()
        pending[upload] = "upload"
        pending[move] = "move"
        pending[other] = "second"
        assertEquals("move", pending.remove(SendKey("default", -10, -1)))
        assertEquals("second", pending.remove(other))
        assertEquals("upload", pending.remove(upload))
    }

    @Test fun channelSourcesAlwaysUseChannelPacingAndResumedReducesConcurrency() {
        for (destination in listOf(false, true)) {
            val p = planner.profile(true, destination, false)
            assertEquals(2, p.workers)
            assertEquals(10, p.batchSize)
            assertTrue(p.channelPacing)
            assertEquals(20, p.window)
            val resumed = planner.profile(true, destination, true)
            assertEquals(1, resumed.workers)
            assertEquals(4, resumed.batchSize)
            assertEquals(10, resumed.window)
        }
        assertEquals(2, planner.profile(false, true, false).workers)
    }

    @Test fun protectedChatsAvoidBatchForwardWhileAlbumsStayTogetherAndShortRepliesAreAmbiguous() {
        assertTrue(planner.allowBatch(20, false))
        assertFalse(planner.allowBatch(0, true))
        assertTrue(planner.allowBatch(0, false))
        assertFalse(planner.alignedReply(10, 9))
        assertFalse(planner.alignedReply(10, null))
        assertTrue(planner.alignedReply(10, 10))
    }

    @Test fun unloadedChatIsRetryableButPermissionDenialIsTerminal() {
        assertFalse(planner.isTerminalTelegramError(400, "Chat not found"))
        assertFalse(planner.isTerminalTelegramError(404, "CHAT_NOT_LOADED"))
        assertTrue(planner.isTerminalTelegramError(403, "CHAT_WRITE_FORBIDDEN"))
    }

    @Test fun captionKeepsAllMarkersAndDoesNotSplitEmojiAtLimit() {
        val tags = " [VF:vf_3] [OTIME:1700000000000] [ENC]"
        val name = "a".repeat(1024 - tags.length - 1) + "📷".repeat(50)
        val original = SplitCaption.buildTargetCaption("", name, "vf_3", true, 1700000000000)
        val fitted = planner.fitCaption(original, name)
        assertTrue(fitted.length <= 1024)
        assertTrue(fitted.contains("[VF:vf_3]"))
        assertTrue(fitted.contains("[OTIME:1700000000000]"))
        assertTrue(fitted.contains("[ENC]"))
        assertFalse(Character.isHighSurrogate(fitted.last()))
        val exact = "b".repeat(1024)
        assertEquals(exact, planner.fitCaption(exact, exact))
        val oversized = planner.fitCaption("x [VF:" + exact + "]", "x")
        assertTrue(oversized.length <= 1024)
    }

    @Test fun restartAtCheckpointOnlyDeletesConfirmedSource() {
        val dir = createTempDirectory().toFile()
        try {
            val store = MoveCopyJobStore(dir)
            val rows = (1..25).map { i ->
                item.copy(sourceChatId = -1, sourceMessageId = i.toLong(),
                    state = if (i <= 10) MoveCopyItemState.COPIED_AWAITING_DELETE else MoveCopyItemState.PENDING,
                    destMessageId = if (i <= 10) 1000L + i else null)
            }
            store.save(MoveCopyJob("test", "default", false, 100, "0", "Saved", 100, items = rows))
            val restarted = MoveCopyJobStore(dir).load("test")!!
            val resume = (planner.evaluateResumeLaunch(restarted) as MoveCopyQueuePlanner.ResumeLaunchDecision.Launch).updatedJob
            val deletes = resume.items.filter {
                planner.classifyItem(it, false, 100) == MoveCopyQueuePlanner.ResumeAction.DELETE_CONFIRMED_SOURCE
            }
            assertEquals(rows.take(10), deletes)
            assertEquals(4, planner.profile(true, false, resume.totalResumeCount > 0).batchSize)
            assertEquals(MoveCopyQueuePlanner.ResumeAction.SKIP_UNSUPPORTED_SPLIT,
                planner.classifyItem(item.copy(isSplit = true), false, -1))
            assertEquals(MoveCopyQueuePlanner.ResumeAction.COPY_OR_MOVE_SPLIT,
                planner.classifyItem(item.copy(isSplit = true, splitGroupId = "grp_1", totalParts = 3), false, -1))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun savedToSavedGoldenMoveAndCopyPlanAndCaption() {
        assertEquals(MoveCopyQueuePlanner.ResumeAction.SYNC_CAPTION, planner.classifyItem(item, false, 100))
        assertEquals(MoveCopyQueuePlanner.ResumeAction.COPY_OR_MOVE, planner.classifyItem(item, true, 100))
        assertEquals(MoveCopyQueuePlanner.TransferProfile(20, 2, 20, true), planner.profile(false, false, false))
        assertEquals(MoveCopyQueuePlanner.TransferProfile(4, 1, 10, true), planner.profile(false, false, true))
        assertFalse(planner.shouldSkipBlockingSameChatCaptionSync(15))
        assertTrue(planner.shouldSkipBlockingSameChatCaptionSync(16))
        assertArrayEquals("photo.jpg [VF:vf_7] [OTIME:1700000000000] [ENC]".toByteArray(),
            SplitCaption.buildTargetCaption("", "photo.jpg", "vf_7", true, 1700000000000).toByteArray())
    }
}
