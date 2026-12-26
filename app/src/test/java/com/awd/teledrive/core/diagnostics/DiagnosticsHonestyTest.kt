package com.awd.teledrive.core.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.TimeZone
import kotlin.io.path.createTempDirectory

class DiagnosticsHonestyTest {

    @Test
    fun cancelledZeroConfirmedOp_reportsZeroIpsAndZeroMbpsNotPlannedTotals() {
        val dir = createTempDirectory("diag_honesty").toFile()
        try {
            val store = DiagnosticsStore(
                rootDir = dir,
                appVersionNameProvider = { "3.18.0-beta.5" },
                appVersionCodeProvider = { 102 }
            )
            val summary = OperationSummary(
                opId = "copy_cancel_1",
                type = OpType.COPY,
                slotLabel = "s1",
                startWallMs = 1_000L,
                endWallMs = 45_000L,
                durationMs = 44_000L,
                outcome = OpOutcome.CANCEL,
                sourceKind = LocationKind.CHANNEL,
                destKind = LocationKind.CHANNEL,
                itemCount = 247,
                totalBytes = 10_000_000L,
                confirmedBytes = 0L,
                successCount = 0,
                failCount = 0,
                cancelStage = "cross_chat",
                cancelDoneCount = 0
            )
            val line = store.formatOperationLine(summary)
            assertTrue("Must keep planned items=247: $line", line.contains("|items=247|ok=0|"))
            assertTrue("Must emit ok_bytes=0: $line", line.contains("|bytes=10000000|ok_bytes=0|"))
            assertFalse("Cancelled op MUST NOT emit misleading ips=: $line", line.contains("|ips="))
            assertFalse("Cancelled op MUST NOT emit misleading mbps=: $line", line.contains("|mbps="))

            val okWithGate = summary.copy(
                opId = "copy_ok_gate",
                outcome = OpOutcome.OK,
                successCount = 100,
                confirmedBytes = 5_000_000L,
                copyMove = CopyMoveTelemetry(
                    gateTier = "own_private",
                    gateRateIps = 2.50,
                    gatePeakConc = 2,
                    floodServerSec = 0,
                    floodUntilMs = 0L,
                    resumeRateIps = 0.0,
                    itemsBeforeFlood = 0,
                    countdownSource = "none"
                )
            )
            val okLine = store.formatOperationLine(okWithGate)
            assertTrue("Expected gate_tier in $okLine", okLine.contains("|gate_tier=own_private|"))
            assertTrue("Expected gate_ips in $okLine", okLine.contains("|gate_ips=2.50|"))
            assertTrue("Expected gate_peak_conc in $okLine", okLine.contains("|gate_peak_conc=2|"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun suggestFileName_usesLocalTimeAndExplicitTimezoneTag() {
        val tzRome = TimeZone.getTimeZone("GMT+01:00")
        val utcMs = 1_798_229_911_000L // 2026-12-25 20:18:31 UTC -> 21:18:31 GMT+01:00
        val name = DiagnosticsExportBuilder.suggestFileName(
            versionName = "3.18.0-beta.5",
            nowWallMs = utcMs,
            timeZone = tzRome
        )
        assertTrue("Expected local time + UTC+0100 tag in $name", name.contains("20261225-211831-UTC+0100-v3.18.0-beta.5.txt"))
        assertFalse("Filename must not contain colons: $name", name.contains(':'))
    }

    @Test
    fun formatUpgradedFrom_distinguishesFreshInstallPreDiagUpgradeAndTrackedVersion() {
        assertEquals(
            "3.18.0-beta.4",
            DiagnosticsExportBuilder.formatUpgradedFrom("3.18.0-beta.4", 1_000L, 500_000L)
        )
        assertEquals(
            "pre_diag_upgrade",
            DiagnosticsExportBuilder.formatUpgradedFrom("", 1_000L, 500_000L)
        )
        assertEquals(
            "fresh_install",
            DiagnosticsExportBuilder.formatUpgradedFrom("", 1_000L, 1_000L)
        )
    }

    @Test
    fun mergeHashedTokens_prioritizesProblemItemsBeforeBaseline() {
        val testKey = ByteArray(32) { it.toByte() }
        val baseline = listOf("a.jpg", "b.jpg", "c.jpg", "d.jpg", "e.jpg").map { DiagnosticsRedactor.hashFilename(it, testKey) }
        val merged = OperationTracker.mergeHashedTokens(
            problemNames = listOf("failed_1.mkv", "failed_2.mkv"),
            baselineTokens = baseline,
            keyBytes = testKey
        )
        assertEquals(5, merged.size)
        assertEquals(DiagnosticsRedactor.hashFilename("failed_1.mkv", testKey), merged[0])
        assertEquals(DiagnosticsRedactor.hashFilename("failed_2.mkv", testKey), merged[1])
        assertEquals(baseline[0], merged[2])
    }
}
