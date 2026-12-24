package com.awd.teledrive.data.repository

import android.app.ApplicationExitInfo
import com.awd.teledrive.core.CrashLog
import com.awd.teledrive.data.remote.SlotLifecycleCoordinator
import com.awd.teledrive.domain.model.DriveItem
import com.awd.teledrive.domain.model.ItemMarks
import com.awd.teledrive.domain.model.ItemMarksLogic
import com.awd.teledrive.domain.model.ManifestStateLogic
import com.awd.teledrive.domain.model.TeleDriveManifest
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class Update1P0RegressionTest {

    // A-01 + A-08: Viewer page safety on deletion/shrink
    @Test
    fun a01_a08_viewerPageAccessHandlesEmptyAndShrunkListsWithoutCrash() {
        val f1 = DriveItem.File(1L, 100L, "one.jpg", 10L, "image/jpeg", 1)
        val f2 = DriveItem.File(2L, 100L, "two.jpg", 20L, "image/jpeg", 2)
        assertNull(previewFileAt(emptyList(), 0))
        assertNull(previewFileAt(listOf(f1), 1))
        assertEquals(f1, previewFileAt(listOf(f1, f2), 0))
        // Deleting the last item while viewing index 1 -> page must safely resolve null before clamp
        assertNull(previewFileAt(listOf(f1), 1))
    }

    // A-02: DeleteOperationResult never masks permission denial or partial failure
    @Test
    fun a02_deleteOperationResultAccuratelyReflectsFailuresAndPermissionDenial() {
        val ok = DeleteOperationResult(deletedCount = 5, failedCount = 0)
        assertTrue(ok.isFullSuccess)

        val permDenied = DeleteOperationResult(
            deletedCount = 1,
            failedCount = 1,
            permissionDeniedChannels = listOf("Team Channel")
        )
        assertFalse(permDenied.isFullSuccess)

        val blocked = DeleteOperationResult(blockedReason = "Cloud state not verified")
        assertFalse(blocked.isFullSuccess)
    }

    // A-03: Non-Saved channel files keep chat-scoped keys and never collide across chats
    @Test
    fun a03_placementAwareDedupAndNonSavedChannelKeyIsolation() {
        val savedFile = DriveItem.File(42L, 100L, "saved.jpg", 10L, "image/jpeg", 1, virtualParentId = "0")
        val channelFile = DriveItem.File(42L, -100123L, "channel.jpg", 10L, "image/jpeg", 1, virtualParentId = "0")
        val sameSavedOtherVirtual = savedFile.copy(virtualParentId = "vf_work")

        val unique = uniqueDriveItems(listOf(savedFile, savedFile.copy(name = "dup"), channelFile, sameSavedOtherVirtual))
        assertEquals(3, unique.size)
        assertEquals(listOf(savedFile, channelFile, sameSavedOtherVirtual), unique)

        // ItemMarks keys for Saved vs Channel with identical messageId=42 must stay disjoint
        val savedKey = ItemMarksLogic.fileKey(100L, 42L)
        val channelKey = ItemMarksLogic.fileKey(-100123L, 42L)
        assertNotEquals(savedKey, channelKey)
        val manifest = TeleDriveManifest(
            stateVersion = 2,
            items = mapOf(
                savedKey to ItemMarks(tr = 1_700_000_000_000L),
                channelKey to ItemMarks(st = 1_700_000_000_000L)
            )
        )
        val merged = ManifestStateLogic.mergeCloudCandidates(
            local = TeleDriveManifest(),
            fileManifests = listOf(manifest),
            textManifests = emptyList(),
            savedMessagesChatId = 100L
        ).merged
        assertEquals(1_700_000_000_000L, merged.items[savedKey]?.tr)
        assertEquals(0L, merged.items[channelKey]?.tr)
        assertEquals(1_700_000_000_000L, merged.items[channelKey]?.st)
    }

    // C-02 + C-04: Corrupt older orphan or 10-page cap never deadlocks verification; network error stays unverified
    @Test
    fun c02_c04_manifestVerificationEvaluatorHandlesCorruptOrphansPendingAndNetworkFailures() {
        val newestValidWithCorruptOlder = ManifestVerificationEvaluator.evaluate(
            discoveryRpcSucceeded = true,
            discoveryComplete = false,
            orderedNewestFirst = listOf(
                300L to ManifestVerificationEvaluator.CandidateOutcome.PENDING_SENDING,
                200L to ManifestVerificationEvaluator.CandidateOutcome.VALID,
                100L to ManifestVerificationEvaluator.CandidateOutcome.CORRUPT_UNREADABLE
            )
        )
        assertTrue(newestValidWithCorruptOlder.verified)
        assertEquals(setOf(100L), newestValidWithCorruptOlder.corruptOrphanIds)

        val newestDownloadFailed = ManifestVerificationEvaluator.evaluate(
            discoveryRpcSucceeded = true,
            discoveryComplete = true,
            orderedNewestFirst = listOf(
                200L to ManifestVerificationEvaluator.CandidateOutcome.NETWORK_DOWNLOAD_FAILED,
                100L to ManifestVerificationEvaluator.CandidateOutcome.VALID
            )
        )
        assertFalse(newestDownloadFailed.verified)

        val rpcFailed = ManifestVerificationEvaluator.evaluate(
            discoveryRpcSucceeded = false,
            discoveryComplete = false,
            orderedNewestFirst = emptyList()
        )
        assertFalse(rpcFailed.verified)

        val freshAccountClean = ManifestVerificationEvaluator.evaluate(
            discoveryRpcSucceeded = true,
            discoveryComplete = true,
            orderedNewestFirst = listOf(50L to ManifestVerificationEvaluator.CandidateOutcome.PENDING_SENDING)
        )
        assertTrue(freshAccountClean.verified)
    }

    // E-01: Encrypted preview codec never writes plaintext JPEG magic bytes and rejects tampering/wrong key
    @Test
    fun e01_encryptedPreviewCodecEncryptsAuthenticatedAndNeverLeaksJpegHeader() {
        val key = EncryptedPreviewCodec.generateKey()
        val wrongKey = EncryptedPreviewCodec.generateKey()
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4, 5, 6)

        val blob = EncryptedPreviewCodec.encrypt(fakeJpeg, key)
        // Must start with TNPREV1 magic, NEVER FF D8 FF JPEG magic
        assertEquals("TNPREV1", String(blob, 0, 7, Charsets.US_ASCII))
        assertFalse(blob[0] == 0xFF.toByte() && blob[1] == 0xD8.toByte())

        assertArrayEquals(fakeJpeg, EncryptedPreviewCodec.decrypt(blob, key))
        assertNull(EncryptedPreviewCodec.decrypt(blob, wrongKey))

        // Tampering any ciphertext byte must fail GCM authentication
        val tampered = blob.copyOf()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0xFF).toByte()
        assertNull(EncryptedPreviewCodec.decrypt(tampered, key))

        // Disk round-trip
        val dir = createTempDirectory("eprev_test").toFile()
        try {
            val target = File(dir, "secret.eprev")
            assertTrue(EncryptedPreviewCodec.writeEncrypted(fakeJpeg, key, target))
            val onDisk = target.readBytes()
            assertEquals("TNPREV1", String(onDisk, 0, 7, Charsets.US_ASCII))
            assertArrayEquals(fakeJpeg, EncryptedPreviewCodec.readDecrypted(target, key))
        } finally {
            dir.deleteRecursively()
        }
    }

    // F-01: SlotLifecycleCoordinator serializes close/recreate and awaits AuthorizationStateClosed
    @Test
    fun f01_slotLifecycleCoordinatorSerializesAndAwaitsAuthorizationStateClosed() = runBlocking {
        val coordinator = SlotLifecycleCoordinator(closeTimeoutMs = 2_000L)
        val events = mutableListOf<String>()

        val job = async {
            coordinator.recreateSlot(
                slotId = "default",
                sendClose = {
                    events.add("close_sent")
                    true
                },
                createClient = {
                    events.add("client_created")
                }
            )
        }

        // Wait until sendClose runs; client_created must NOT run yet
        var spins = 0
        while ("close_sent" !in events && spins++ < 50) delay(10L)
        assertTrue(coordinator.isClosingOrRecreating("default"))
        assertEquals(listOf("close_sent"), events)

        // Emit TDLib AuthorizationStateClosed -> unblocks client creation
        coordinator.onAuthorizationStateClosed("default")
        assertTrue(job.await())
        assertEquals(listOf("close_sent", "client_created"), events)
        assertFalse(coordinator.isClosingOrRecreating("default"))

        // Timeout fallback never hangs indefinitely when TDLib never responds
        val fastCoordinator = SlotLifecycleCoordinator(closeTimeoutMs = 60L)
        val closedObserved = fastCoordinator.closeSlotAndAwait("acc2", timeoutMs = 60L) { true }
        assertFalse(closedObserved)
        assertFalse(fastCoordinator.isClosingOrRecreating("acc2"))
    }

    // G-01: CrashLog exit formatting and PII scrubbing
    @Test
    fun g01_crashLogFormatsExitReasonsAndScrubsPiiFromBreadcrumbs() {
        assertEquals("LOW_MEMORY", CrashLog.formatExitReason(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertEquals("CRASH_NATIVE", CrashLog.formatExitReason(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertEquals("ANR", CrashLog.formatExitReason(ApplicationExitInfo.REASON_ANR))

        val scrubbed = CrashLog.sanitizeBreadcrumb(
            """move failed file="passport_scan.pdf" path=/storage/emulated/0/DCIM/secret.jpg phone=+8801712345678 code=429"""
        )
        assertFalse(scrubbed.contains("passport_scan"))
        assertFalse(scrubbed.contains("/storage/emulated"))
        assertFalse(scrubbed.contains("8801712345678"))
        assertTrue(scrubbed.contains("code=429"))
    }

    // Diff regression: bounded Flow retry constants
    @Test
    fun diffRegression_flowRetryIsBoundedWithExponentialBackoff() {
        assertEquals(3, VerificationPolicy.FLOW_MAX_RETRIES)
        assertTrue(VerificationPolicy.flowRetryBackoffMs(0L) < VerificationPolicy.flowRetryBackoffMs(1L))
        assertTrue(VerificationPolicy.flowRetryBackoffMs(1L) < VerificationPolicy.flowRetryBackoffMs(2L))
    }
}
