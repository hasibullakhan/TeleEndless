package com.awd.teledrive.core.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies Proof Rows #2, #3, #4 (Tiered Retention, 5 MB Hard Cap, Pruning Order,
 * Latest Crash/Exit Protection, Monotonic Clock-Skew Rollback, and Storage Pressure).
 */
class DiagnosticsRetentionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeClock(var wall: Long, var elapsed: Long) : DiagnosticsClock {
        override fun wallMs(): Long = wall
        override fun elapsedMs(): Long = elapsed
        fun advanceDays(days: Long) {
            val delta = days * DiagnosticsRetention.DAY_MS
            wall += delta
            elapsed += delta
        }
    }

    private class FakeFreeSpace(var available: Long, var total: Long) : FreeSpaceProvider {
        override fun querySpace(dir: File): Pair<Long, Long> = available to total
    }

    @Test
    fun proof02_thirtyFiveDayHeavySyntheticLoadNeverExceedsDetailedOrFiveMbHardCap() {
        val dir = tmp.newFolder("diag_heavy_35d")
        val clock = FakeClock(wall = 1_760_000_000_000L, elapsed = 10_000L)
        val space = FakeFreeSpace(available = 8L * 1024 * 1024 * 1024, total = 64L * 1024 * 1024 * 1024)
        val store = DiagnosticsStore(
            rootDir = dir,
            clock = clock,
            freeSpaceProvider = space,
            syncMode = true,
            appVersionNameProvider = { "3.18.0-beta.4" },
            appVersionCodeProvider = { 101 },
            sdkIntProvider = { 34 }
        )
        store.initializeAsync(null)

        var maxDirBytesSeen = 0L
        var maxDetailedBytesSeen = 0L

        // Simulate 38 days of 10x heavy activity (operations + breadcrumbs + crashes + errors)
        for (day in 0 until 38) {
            for (opIdx in 0 until 35) {
                store.recordOperation(
                    OperationSummary(
                        opId = "mc_d${day}_$opIdx",
                        type = if (opIdx % 2 == 0) OpType.MOVE else OpType.COPY,
                        slotLabel = "slot_1",
                        startWallMs = clock.wall - 5_000L,
                        endWallMs = clock.wall,
                        durationMs = 5_000L,
                        outcome = if (opIdx % 10 == 0) OpOutcome.PARTIAL else OpOutcome.OK,
                        sourceKind = LocationKind.CHANNEL,
                        destKind = LocationKind.FOLDER,
                        itemCount = 120,
                        totalBytes = 250L * 1024 * 1024,
                        successCount = 118,
                        failCount = if (opIdx % 10 == 0) 2 else 0,
                        copyMove = CopyMoveTelemetry(
                            eligibleCount = 90,
                            ineligibleCount = 30,
                            ineligibleReasons = mapOf("caption_mismatch" to 20, "encrypted" to 10),
                            batchSize = 20,
                            windowCount = 4,
                            barrierWaitMaxMs = 8200L,
                            barrierWaitSumMs = 19400L,
                            execMode = "mixed",
                            plannedWorkers = 4,
                            actualWorkers = 3,
                            confirmConcurrency = 4,
                            channelCapacity = 2048,
                            phaseMs = mapOf("warmup" to 300L, "cross_chat" to 4200L)
                        )
                    )
                )
            }
            // Write additional bulk padding into today's segment to simulate 10x bursty daily traffic (~220 KB/day)
            val segs = store.listSegmentFiles()
            val newestSeg = segs.lastOrNull()
            if (newestSeg != null) {
                val bulk = buildString {
                    repeat(900) { n ->
                        append("EV|").append(clock.wall + n)
                            .append("|burst_event day=").append(day).append(" idx=").append(n)
                            .append(" stage=cross_chat_window heap=142/512MB\n")
                    }
                }
                newestSeg.appendText(bulk)
            }
            if (day % 4 == 0) {
                store.recordUncaughtCrashSync("main", IllegalStateException("Synthetic crash day $day"))
            }
            if (day % 3 == 0) {
                store.recordTdException("default", RuntimeException("Synthetic TD error day $day"))
                store.recordNonFatal("sync_warn", IllegalArgumentException("Synthetic NF day $day"), "default")
            }

            val report = store.enforceRetentionNow()
            if (report.finalDirBytes > maxDirBytesSeen) maxDirBytesSeen = report.finalDirBytes
            if (report.detailedPoolBytes > maxDetailedBytesSeen) maxDetailedBytesSeen = report.detailedPoolBytes

            assertTrue(
                "Total diagnostics dir (${report.finalDirBytes} B) exceeded 5,000,000 B on day $day",
                report.finalDirBytes <= DiagnosticsRetention.HARD_DIR_CAP_BYTES
            )
            assertTrue(
                "Detailed pool (${report.detailedPoolBytes} B) exceeded 3,500,000 B on day $day",
                report.detailedPoolBytes <= DiagnosticsRetention.DETAILED_CAP_NORMAL_BYTES
            )
            clock.advanceDays(1)
        }

        // Verify pool count caps
        assertTrue("Segments must be <= 30 days", store.listSegmentFiles().size <= DiagnosticsRetention.DETAILED_MAX_DAYS)
        assertTrue("Crashes capped at 5", store.listCrashFiles().size <= DiagnosticsRetention.CRASH_MAX_COUNT)
        assertTrue("TDLib errors capped at 5", store.listErrorFiles("td_").size <= DiagnosticsRetention.ERROR_MAX_COUNT_PER_KIND)
        assertTrue("Non-fatal errors capped at 5", store.listErrorFiles("nf_").size <= DiagnosticsRetention.ERROR_MAX_COUNT_PER_KIND)
        assertTrue("Daily aggregates kept across all 38 days", store.readDailyAggregates().size >= 35)

        println("PROOF_02_RETENTION_38D: maxDirBytes=$maxDirBytesSeen maxDetailedBytes=$maxDetailedBytesSeen segments=${store.listSegmentFiles().size} crashes=${store.listCrashFiles().size} aggDays=${store.readDailyAggregates().size}")
    }

    @Test
    fun proof03_pruningProtectsLatestCrashAndLatestExitAndHandlesClockRollback() {
        val dir = tmp.newFolder("diag_skew_protect")
        val clock = FakeClock(wall = 1_760_000_000_000L, elapsed = 1_000L)
        val space = FakeFreeSpace(available = 4L * 1024 * 1024 * 1024, total = 32L * 1024 * 1024 * 1024)
        val store = DiagnosticsStore(
            rootDir = dir,
            clock = clock,
            freeSpaceProvider = space,
            syncMode = true,
            appVersionNameProvider = { "3.18.0-beta.4" },
            appVersionCodeProvider = { 101 },
            sdkIntProvider = { 34 }
        )
        store.initializeAsync(null)

        // Seed an old crash and an old exit (>120 days old) — they are the ONLY (latest) crash & exit, so MUST survive
        store.recordUncaughtCrashSync("main", NullPointerException("latest_protected_crash"))
        val exitFile = File(File(dir, DiagnosticsRetention.DIR_EXITS), DiagnosticsRetention.FILE_EXITS_JSONL)
        val traceFile = File(File(dir, DiagnosticsRetention.DIR_EXITS), "trace_1760000000000_1234.txt")
        traceFile.writeText("ANR main thread trace protected")
        DiagnosticsRetention.writeLinesAtomic(
            exitFile,
            listOf(
                kotlinx.serialization.json.Json.encodeToString(
                    ExitRecord.serializer(),
                    ExitRecord(
                        timestampMs = clock.wall,
                        pid = 1234,
                        reasonCode = 6,
                        reasonName = "ANR",
                        description = "protected_latest_exit",
                        traceFile = traceFile.name,
                        traceBytes = traceFile.length().toInt(),
                        recordedSeqDay = 1L
                    )
                )
            )
        )

        // Create Day 1 segment
        store.recordEvent("day1_marker_event", forceFlush = true)
        val day1SegmentName = store.listSegmentFiles().single().name

        // Now simulate wall clock rolling BACK 10 days while monotonic elapsed time advances 35 days!
        clock.elapsed += 35L * DiagnosticsRetention.DAY_MS
        clock.wall -= 10L * DiagnosticsRetention.DAY_MS
        store.recordEvent("post_rollback_event", forceFlush = true)
        store.enforceRetentionNow()

        val remainingSegNames = store.listSegmentFiles().map { it.name }
        assertFalse(
            "Day 1 segment must be pruned via monotonic seqDay even when wall clock rolled backward",
            day1SegmentName in remainingSegNames
        )

        // Advance wall clock 120 days forward and force global >5MB pressure with an oversized segment
        clock.advanceDays(120)
        val hugeSeg = File(File(dir, DiagnosticsRetention.DIR_SEGMENTS), "2026-12-25_s999.log")
        hugeSeg.writeBytes(ByteArray(5_200_000) { 'A'.code.toByte() })
        val report = store.enforceRetentionNow()
        assertTrue("Hard 5 MB cap enforced after spike: ${report.finalDirBytes}", report.finalDirBytes <= DiagnosticsRetention.HARD_DIR_CAP_BYTES)
        assertEquals("Latest crash MUST NEVER be pruned", 1, store.listCrashFiles().size)
        assertEquals("Latest exit MUST NEVER be pruned", 1, store.readAllExits().size)
        assertTrue("Latest exit trace MUST remain intact", traceFile.isFile)
    }

    @Test
    fun proof04_storagePressureHalvesDetailedCapAndPausesDetailedUnder100Mb() {
        val dir = tmp.newFolder("diag_pressure")
        val clock = FakeClock(wall = 1_760_000_000_000L, elapsed = 5_000L)
        // Start with <500 MB free (LOW_HALF pressure)
        val space = FakeFreeSpace(available = 300L * 1024 * 1024, total = 64L * 1024 * 1024 * 1024)
        val store = DiagnosticsStore(
            rootDir = dir,
            clock = clock,
            freeSpaceProvider = space,
            syncMode = true,
            appVersionNameProvider = { "3.18.0-beta.4" },
            appVersionCodeProvider = { 101 },
            sdkIntProvider = { 34 }
        )
        store.initializeAsync(null)
        assertEquals(StoragePressure.LOW_HALF, store.currentStoragePressure())

        // Write 3 segments totaling 2.7 MB -> LOW_HALF must prune detailed pool to <= 1.75 MB
        val segDir = File(dir, DiagnosticsRetention.DIR_SEGMENTS)
        for (i in 1..3) {
            val f = File(segDir, "2025-10-0${i}_s$i.log")
            f.writeBytes(ByteArray(900_000) { 'x'.code.toByte() })
        }
        val lowReport = store.enforceRetentionNow()
        assertEquals(StoragePressure.LOW_HALF, lowReport.pressure)
        assertTrue(
            "Under <500 MB free, detailed pool (${lowReport.detailedPoolBytes}) must be <= 1,750,000 B",
            lowReport.detailedPoolBytes <= DiagnosticsRetention.DETAILED_CAP_PRESSURE_BYTES
        )

        // Also check <5% free triggers LOW_HALF even if free > 500 MB (e.g., 600 MB of 20 GB = 3%)
        assertEquals(
            StoragePressure.LOW_HALF,
            DiagnosticsRetention.evaluateStoragePressure(600L * 1024 * 1024, 20L * 1024 * 1024 * 1024)
        )

        // Now drop below 100 MB free (CRITICAL_PAUSE_DETAILED)
        space.available = 50L * 1024 * 1024
        clock.elapsed += 60_000L
        assertEquals(StoragePressure.CRITICAL_PAUSE_DETAILED, store.currentStoragePressure())

        val detailedBefore = DiagnosticsRetention.dirSizeBytes(segDir)
        store.recordEvent("should_pause_detailed_write", forceFlush = true)
        val detailedAfter = DiagnosticsRetention.dirSizeBytes(segDir)
        assertEquals("Detailed segment writes MUST pause below 100 MB free", detailedBefore, detailedAfter)

        // Crashes MUST STILL be recorded below 100 MB free!
        store.recordUncaughtCrashSync("main", OutOfMemoryError("critical_low_storage_crash"))
        assertEquals("Crashes must still persist under <100 MB free", 1, store.listCrashFiles().size)
    }
}
