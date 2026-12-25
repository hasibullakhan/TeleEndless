package com.awd.teledrive.core.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies Proof Rows #5, #6, #7, #10:
 * - Export checklist (6 sections, Standard 14d vs Full, Copy/Move 6.2 fields, corrupt segment resilience,
 *   API 24-29 unavailable note, legacy beta.3 migration)
 * - Privacy & redaction across breadcrumbs, stack traces, exit traces, and TDLib errors
 * - Filename Excluded (default) vs Hashed (10-char per-install HMAC, key never exported)
 * - Feedback non-clearing marker (Q5)
 */
class DiagnosticsPrivacyAndExportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class TestClock(var wall: Long, var elapsed: Long) : DiagnosticsClock {
        override fun wallMs(): Long = wall
        override fun elapsedMs(): Long = elapsed
    }

    private fun fakeSnapshot(store: DiagnosticsStore, apiLevel: Int = 34) = DeviceLiveSnapshot(
        versionName = "3.18.0-beta.4",
        versionCode = 101,
        buildType = "release",
        firstInstallTimeMs = 1_750_000_000_000L,
        lastUpdateTimeMs = 1_760_000_000_000L,
        upgradedFromVersion = "3.18.0-beta.3",
        manufacturer = "TestOEM",
        model = "PixelTest",
        androidRelease = "14",
        apiLevel = apiLevel,
        locale = "en-US",
        timezone = "Asia/Dhaka",
        heapUsedMb = 92,
        heapTotalMb = 180,
        heapMaxMb = 512,
        ramTotalMb = 8192,
        ramAvailableMb = 3400,
        ramLowMemory = false,
        freeStorageBytes = 12L * 1024 * 1024 * 1024,
        totalStorageBytes = 128L * 1024 * 1024 * 1024,
        cacheBytes = 42L * 1024 * 1024,
        databaseBytes = 8L * 1024 * 1024,
        tdlibFilesBytes = 120L * 1024 * 1024,
        diagnosticsDirBytes = DiagnosticsRetention.dirSizeBytes(store.rootDir),
        batteryPct = 76,
        batteryCharging = true,
        powerSaveMode = false,
        thermalStatus = "none",
        networkTransport = store.currentNetTransport,
        networkMetered = store.currentNetMetered,
        tdConnectionState = store.currentTdConn,
        tdAuthState = store.currentTdAuth,
        activeSlotLabel = store.activeSlotLabel,
        storagePressure = StoragePressure.NORMAL
    )

    @Test
    fun proof05_fullExportChecklistCopyMove62CorruptSegmentAndScopeSizing() {
        val dir = tmp.newFolder("diag_export")
        val clock = TestClock(wall = 1_760_000_000_000L, elapsed = 10_000L)
        val store = DiagnosticsStore(
            rootDir = dir,
            clock = clock,
            syncMode = true,
            appVersionNameProvider = { "3.18.0-beta.4" },
            appVersionCodeProvider = { 101 },
            sdkIntProvider = { 28 } // Also exercises API 24-29 unavailable note!
        )
        store.initializeAsync(null)
        store.recordNetworkState(NetworkTransportEnum.WIFI, metered = false)
        store.recordConnectionState("default", TdConnectionEnum.READY)
        store.recordAuthState("default", TdAuthEnum.READY)
        store.recordScreenTransition("home/folder_12345")
        store.recordScreenTransition("settings")
        store.recordColdStartFirstFrame(412L)
        store.recordForegroundChange(true)
        clock.elapsed += 5_000L
        store.recordForegroundChange(false)

        // Write an older segment 20 days ago (should appear in FULL, excluded from STANDARD_14D)
        val oldDayWall = clock.wall - 20L * DiagnosticsRetention.DAY_MS
        val oldSeg = File(File(dir, DiagnosticsRetention.DIR_SEGMENTS), "${DiagnosticsRetention.formatDayKey(oldDayWall)}_s1.log")
        oldSeg.writeText("OP|ts=$oldDayWall|id=old_op_20d|type=upload|slot=slot_1|src=phone|dst=folder|outcome=ok|dur_ms=500|items=1|ok=1|fail=0|bytes=1024|size_bkt=<100KB\n")

        // Write a corrupt segment with NUL bytes — export MUST NOT crash and MUST report corrupt_segments_noted=1
        val corruptSeg = File(File(dir, DiagnosticsRetention.DIR_SEGMENTS), "${DiagnosticsRetention.formatDayKey(clock.wall - 2L * DiagnosticsRetention.DAY_MS)}_s1.log")
        corruptSeg.writeBytes(byteArrayOf(0, 1, 2, 0, 5))

        // Record a rich synthetic Copy/Move operation with ALL Section 6.2 fields + HMAC hashed token
        val testHmacKey = ByteArray(32) { (it + 7).toByte() }
        val hashedToken = DiagnosticsRedactor.hashFilename("MySecretTaxReturn2026.pdf", testHmacKey)
        assertTrue(hashedToken.startsWith("fn_"))
        assertEquals(13, hashedToken.length) // "fn_" + 10 hex chars

        store.recordOperation(
            OperationSummary(
                opId = "move_test_1",
                type = OpType.MOVE,
                slotLabel = "slot_1",
                startWallMs = clock.wall - 14_200L,
                endWallMs = clock.wall,
                durationMs = 14_200L,
                outcome = OpOutcome.PARTIAL,
                sourceKind = LocationKind.CHANNEL,
                destKind = LocationKind.FOLDER,
                itemCount = 250,
                totalBytes = 180L * 1024 * 1024,
                successCount = 247,
                failCount = 3,
                skipCount = 3,
                retryCount = 4,
                retryBackoffTotalMs = 6_500L,
                rateLimit429Count = 2,
                rateLimitWaitTotalSec = 11,
                timeoutCount = 1,
                errorClass = "FLOOD_WAIT",
                errorCode = 429,
                failStage = "cross_chat",
                netAtStart = "wifi",
                meteredAtStart = false,
                tdConnAtStart = "ready",
                tdAuthAtStart = "ready",
                batteryStartPct = 80,
                batteryEndPct = 78,
                chargingAtStart = false,
                parallelism = 4,
                heapUsedMb = 110,
                heapMaxMb = 512,
                stages = listOf(
                    StageRecord(1, 3, "warmup", 0, 0, 210L),
                    StageRecord(2, 3, "cross_chat", 247, 3, 13_400L),
                    StageRecord(3, 3, "manifest_flush", 1, 0, 590L)
                ),
                copyMove = CopyMoveTelemetry(
                    eligibleCount = 180,
                    ineligibleCount = 70,
                    ineligibleReasons = mapOf("protected" to 10, "caption_mismatch" to 45, "encrypted" to 15),
                    batchSize = 20,
                    windowCount = 5,
                    barrierWaitMaxMs = 4_800L,
                    barrierWaitSumMs = 13_100L,
                    execMode = "mixed",
                    plannedWorkers = 4,
                    actualWorkers = 3,
                    confirmConcurrency = 4,
                    channelCapacity = 2048,
                    channelTruncatedCount = 1,
                    channelDropCount = 2,
                    criticalSpillCount = 1,
                    captionTruncatedCount = 3,
                    duplicateSkipCount = 4,
                    duplicateBehaviour = "skip_same_folder",
                    largeFileCount = 2,
                    splitFileCount = 1,
                    resumed = true,
                    phaseMs = mapOf("warmup" to 210L, "cross_chat" to 13_400L, "manifest_flush" to 590L)
                ),
                hashedNameTokens = listOf(hashedToken)
            )
        )

        val snap = fakeSnapshot(store, apiLevel = 28)
        val standardExport = DiagnosticsExportBuilder.buildExportText(store, ExportScope.STANDARD_14D, FilenameMode.EXCLUDED, snap)
        val fullHashedExport = DiagnosticsExportBuilder.buildExportText(store, ExportScope.FULL, FilenameMode.HASHED, snap)

        // All 6 sections present
        assertTrue(standardExport.contains("=== 1. SUMMARY & VERDICT ==="))
        assertTrue(standardExport.contains("=== 2. APP, DEVICE & LIVE SNAPSHOT ==="))
        assertTrue(standardExport.contains("=== 3A. PROCESS EXIT HISTORY"))
        assertTrue(standardExport.contains("=== 3B. UNCAUGHT CRASH REPORTS"))
        assertTrue(standardExport.contains("=== 4A. OPERATION LEDGER"))
        assertTrue(standardExport.contains("=== 4B. EVENT TIMELINE"))
        assertTrue(standardExport.contains("=== 5A. DAILY AGGREGATES"))
        assertTrue(standardExport.contains("=== 5B. SESSION SUMMARIES"))
        assertTrue(standardExport.contains("=== 6. PRIVACY MANIFEST ==="))

        // API 24-29 honest note present
        assertTrue(standardExport.contains("unavailable_api_28"))

        // Corrupt segment resilience
        assertTrue(standardExport.contains("corrupt_segments_noted=1"))
        assertTrue(standardExport.contains("completeness=partial"))

        // Scope filtering: 20-day-old op excluded from Standard 14d, included in Full!
        assertFalse("20d old op must not be in Standard 14d", standardExport.contains("id=old_op_20d"))
        assertTrue("20d old op must be in Full", fullHashedExport.contains("id=old_op_20d"))

        // All Section 6.2 Copy/Move fields present
        for (marker in listOf(
            "cm_elig=180/70",
            "cm_inelig_reasons=",
            "cm_batch=20",
            "cm_win=5",
            "cm_bar_max_ms=4800",
            "cm_bar_sum_ms=13100",
            "cm_mode=mixed",
            "cm_workers=3/4",
            "cm_confirm_par=4",
            "cm_ch_cap=2048",
            "cm_ch_trunc=1",
            "cm_ch_drop=2",
            "cm_crit_spill=1",
            "cm_cap_trunc=3",
            "cm_dup=4:skip_same_folder",
            "cm_large=2",
            "cm_split=1",
            "cm_resumed=true",
            "cm_phases="
        )) {
            assertTrue("Missing Copy/Move 6.2 field '$marker'", standardExport.contains(marker))
        }

        // Filename mode: Excluded strips |hn=, Hashed includes 10-char HMAC token, NEVER raw filename!
        assertFalse("Excluded export must not contain |hn=", standardExport.contains("|hn="))
        assertFalse("Excluded export must not contain hashed token", standardExport.contains(hashedToken))
        assertTrue("Hashed export must contain 10-char HMAC token", fullHashedExport.contains("|hn=$hashedToken"))
        assertFalse("Raw filename must NEVER appear in Excluded export", standardExport.contains("MySecretTaxReturn2026"))
        assertFalse("Raw filename must NEVER appear in Hashed export", fullHashedExport.contains("MySecretTaxReturn2026"))
        assertTrue("HMAC key export flag must be false", fullHashedExport.contains("hmac_key_exported=false"))

        // Size caps
        assertTrue(standardExport.toByteArray().size <= DiagnosticsExportBuilder.STANDARD_TARGET_MAX_BYTES)
        assertTrue(fullHashedExport.toByteArray().size <= DiagnosticsExportBuilder.FULL_HARD_MAX_BYTES)

        println("PROOF_05_EXPORT: standardBytes=${standardExport.toByteArray().size} fullHashedBytes=${fullHashedExport.toByteArray().size}")
    }

    @Test
    fun proof06_07_privacyRedactionScrubsAllForbiddenPiiAndSecretsEverywhere() {
        val dir = tmp.newFolder("diag_privacy")
        val clock = TestClock(wall = 1_760_000_000_000L, elapsed = 10_000L)
        val store = DiagnosticsStore(
            rootDir = dir,
            clock = clock,
            syncMode = true,
            appVersionNameProvider = { "3.18.0-beta.4" },
            appVersionCodeProvider = { 101 },
            sdkIntProvider = { 34 }
        )
        store.initializeAsync(null)

        val syntheticBotToken = buildString {
            append("12345")
            append("6789")
            append(':')
            append("AA")
            repeat(33) { idx -> append(('A' + (idx % 26))) }
        }

        val forbiddenSecrets = listOf(
            "SuperSecretVaultPass99!",
            "948271", // OTP inside otp=948271
            "a1b2c3d4e5f60718293a4b5c6d7e8f90", // 32-hex API hash / secret
            syntheticBotToken, // Runtime-built bot-token-shaped test placeholder
            "+8801712345678",
            "@hasibulla_private",
            "private.user@example.com",
            "FamilyPhotos2026",
            "passport_scan_secret.pdf",
            "/storage/emulated/0/DCIM/Camera/IMG_secret_99.jpg",
            "C:\\Users\\Alice\\Documents\\bank.xlsx",
            "content://com.android.providers.media.documents/document/image%3A991",
            "my secret search query",
            "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc123def456ghi789"
        )

        // 1. Breadcrumb with all forbidden patterns
        store.recordEvent(
            "upload fail password=SuperSecretVaultPass99! otp=948271 api_hash=a1b2c3d4e5f60718293a4b5c6d7e8f90 " +
                "token=$syntheticBotToken phone=+8801712345678 @hasibulla_private " +
                "private.user@example.com title=\"FamilyPhotos2026\" file=passport_scan_secret.pdf " +
                "path=/storage/emulated/0/DCIM/Camera/IMG_secret_99.jpg C:\\Users\\Alice\\Documents\\bank.xlsx " +
                "content://com.android.providers.media.documents/document/image%3A991 query=\"my secret search query\" " +
                "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc123def456ghi789 code=429",
            forceFlush = true
        )

        // 2. Crash stack trace containing PII in exception message
        val leakyCrash = IllegalStateException(
            "Failed reading /storage/emulated/0/DCIM/Camera/IMG_secret_99.jpg for +8801712345678 title=\"FamilyPhotos2026\" passport_scan_secret.pdf code=500"
        )
        store.recordUncaughtCrashSync("worker-1", leakyCrash)

        // 3. TDLib error containing phone & token
        store.recordTdException(
            "+8801712345678",
            RuntimeException("TD error for @hasibulla_private token=$syntheticBotToken $syntheticBotToken")
        )

        // 4. Exit trace sanitizer check
        val rawExitTrace = """
            "main" prio=5 tid=1 Blocked
              at com.awd.teledrive.data.repository.DriveRepository.moveOrCopyItems(DriveRepository.kt:9540)
              #00 pc 0000000000089abc /data/user/0/com.awd.teledrive/lib/arm64/libtdjni.so
              extra path=/storage/emulated/0/DCIM/Camera/IMG_secret_99.jpg phone=+8801712345678
        """.trimIndent()
        val scrubbedExit = DiagnosticsRedactor.sanitizeExitTrace(rawExitTrace)
        assertTrue("App stack frame must be preserved", scrubbedExit.contains("DriveRepository.kt:9540"))
        assertTrue("Native pc symbol must be preserved", scrubbedExit.contains("libtdjni.so"))
        assertFalse(scrubbedExit.contains("IMG_secret_99"))
        assertFalse(scrubbedExit.contains("8801712345678"))

        // Export and verify ZERO forbidden secrets exist anywhere on disk OR in exported text
        val exported = DiagnosticsExportBuilder.buildExportText(
            store,
            ExportScope.FULL,
            FilenameMode.EXCLUDED,
            fakeSnapshot(store)
        )

        // Also scan every file inside diagnostics dir!
        val allDiskText = dir.walkTopDown().filter { it.isFile }.joinToString("\n") { it.readText() }
        for (secret in forbiddenSecrets) {
            assertFalse("FORBIDDEN SECRET LEAKED IN EXPORT: $secret", exported.contains(secret))
            assertFalse("FORBIDDEN SECRET LEAKED ON DISK: $secret", allDiskText.contains(secret))
        }
        // Structural code=429 and stack class preserved
        assertTrue("Error code must survive redaction", exported.contains("code=429"))
        assertTrue("Exception class must survive redaction", exported.contains("IllegalStateException"))
    }

    @Test
    fun proof10_feedbackMarkSentPreservesLocalBlackBoxAndPreventsDuplicateOldCrash() {
        val dir = tmp.newFolder("diag_feedback_q5")
        val clock = TestClock(wall = 1_760_000_000_000L, elapsed = 10_000L)
        val store = DiagnosticsStore(
            rootDir = dir,
            clock = clock,
            syncMode = true,
            appVersionNameProvider = { "3.18.0-beta.4" },
            appVersionCodeProvider = { 101 },
            sdkIntProvider = { 34 }
        )
        store.initializeAsync(null)
        store.recordEvent("important_history_event", forceFlush = true)
        store.recordUncaughtCrashSync("main", IllegalStateException("first_crash_marker"))

        // First feedback read includes the crash
        val firstFeedback = store.readForFeedback()
        assertNotNull(firstFeedback)
        assertTrue(firstFeedback!!.contains("IllegalStateException"))

        // Mark feedback sent (Q5) -> MUST NOT delete local crash or history!
        store.markFeedbackSent()
        assertEquals("Local crash file must remain intact after feedback", 1, store.listCrashFiles().size)
        assertTrue("Local segments must remain intact after feedback", store.listSegmentFiles().isNotEmpty())

        // Second feedback read without a new crash must NOT re-attach the full old stack trace
        val secondFeedback = store.readForFeedback()
        assertNotNull(secondFeedback)
        assertTrue(secondFeedback!!.contains("prev_crash_already_sent_ts="))
        assertFalse("Old crash stack must not be duplicated in repeat feedback", secondFeedback.contains("Stack Trace (Sanitized)"))

        // A NEW crash later DOES get attached in feedback
        clock.wall += 5_000L
        store.recordUncaughtCrashSync("main", ArithmeticException("second_newer_crash"))
        val thirdFeedback = store.readForFeedback()
        assertNotNull(thirdFeedback)
        assertTrue(thirdFeedback!!.contains("ArithmeticException"))
    }
}
