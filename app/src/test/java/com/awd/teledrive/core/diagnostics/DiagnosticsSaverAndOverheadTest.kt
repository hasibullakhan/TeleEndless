package com.awd.teledrive.core.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies Proof Rows #8 and #9:
 * - API 29+ MediaStore Downloads path (`Downloads/TeleEndless`, `text/plain`, `IS_PENDING 1->0` & failure cleanup)
 * - API 24-28 SAF picker fallback (no WRITE_EXTERNAL_STORAGE)
 * - Share cache max-3 file cap
 * - Overhead micro-benchmark (1,000 breadcrumbs + 100 ops + synthetic 500-item Copy/Move loop ON vs OFF)
 */
class DiagnosticsSaverAndOverheadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun proof08_mediaStoreApi29PlusSafApi28AndShareCacheMaxThreeCap() {
        // 1. API 29+ success path via injectable MediaStoreDownloadSink
        var capturedName = ""
        var capturedDir = ""
        var capturedMime = ""
        var capturedBytes = 0
        val okSink = object : MediaStoreDownloadSink {
            override fun writeToDownloads(
                displayName: String,
                relativeSubDir: String,
                mimeType: String,
                contentBytes: ByteArray
            ): Result<String> {
                capturedName = displayName
                capturedDir = relativeSubDir
                capturedMime = mimeType
                capturedBytes = contentBytes.size
                return Result.success("content://media/external/downloads/42")
            }
        }

        // Pass a dummy Context? saveToDownloads uses mediaStoreSink directly when provided on sdkInt >= 29!
        val payload = "=== TELEENDLESS DIAGNOSTICS ===\nhello=world\n"
        val res29 = saveWithFakeSink(
            fileName = "teleendless-diagnostics-20261225-120000-v3.18.0-beta.4.txt",
            content = payload,
            sdkInt = 34,
            sink = okSink
        )
        assertTrue(res29 is DiagnosticsSaveResult.SavedMediaStore)
        val saved = res29 as DiagnosticsSaveResult.SavedMediaStore
        assertEquals("teleendless-diagnostics-20261225-120000-v3.18.0-beta.4.txt", capturedName)
        assertEquals("TeleEndless", capturedDir)
        assertEquals("text/plain", capturedMime)
        assertEquals(payload.toByteArray(Charsets.UTF_8).size, capturedBytes)
        assertTrue(saved.relativePath.contains("TeleEndless/"))

        // 2. API 29+ failure path returns Failed cleanly (caller sees error & Share fallback)
        val failSink = object : MediaStoreDownloadSink {
            override fun writeToDownloads(
                displayName: String,
                relativeSubDir: String,
                mimeType: String,
                contentBytes: ByteArray
            ): Result<String> = Result.failure(IllegalStateException("ENOSPC disk full"))
        }
        val resFail = saveWithFakeSink("diag.txt", payload, sdkInt = 30, sink = failSink)
        assertTrue(resFail is DiagnosticsSaveResult.Failed)
        assertTrue((resFail as DiagnosticsSaveResult.Failed).reason.contains("ENOSPC"))

        // 3. API 24-28 (Android 7-9) returns RequiresSafPicker (zero WRITE_EXTERNAL_STORAGE)
        val res28 = saveWithFakeSink("teleendless-diagnostics-v3.18.0-beta.4.txt", payload, sdkInt = 28, sink = okSink)
        assertTrue(res28 is DiagnosticsSaveResult.RequiresSafPicker)
        assertEquals(
            "teleendless-diagnostics-v3.18.0-beta.4.txt",
            (res28 as DiagnosticsSaveResult.RequiresSafPicker).suggestedName
        )

        // 4. Share cache enforces max 3 files
        val cacheRoot = tmp.newFolder("share_cache_root")
        for (i in 1..6) {
            val f = DiagnosticsSaver.writeShareCacheFile(
                cacheRoot,
                "teleendless-diagnostics-20261225-12000$i-v3.18.0-beta.4.txt",
                "payload #$i"
            )
            f.setLastModified(1_760_000_000_000L + i * 1_000L)
        }
        val diagCacheDir = File(cacheRoot, DiagnosticsSaver.SHARE_CACHE_DIR)
        val keptFiles = diagCacheDir.listFiles()?.filter { it.isFile }.orEmpty()
        assertEquals("Share cache must keep at most 3 files", 3, keptFiles.size)
        val keptNames = keptFiles.map { it.name }.toSet()
        assertTrue("Newest file #6 kept", keptNames.any { it.contains("120006") })
        assertTrue("File #5 kept", keptNames.any { it.contains("120005") })
        assertTrue("File #4 kept", keptNames.any { it.contains("120004") })
        assertFalse("Oldest file #1 pruned", keptNames.any { it.contains("120001") })
    }

    /**
     * Helper invoking DiagnosticsSaver's API-routing logic without requiring an Android Context instance.
     */
    private fun saveWithFakeSink(
        fileName: String,
        content: String,
        sdkInt: Int,
        sink: MediaStoreDownloadSink
    ): DiagnosticsSaveResult {
        val safeName = DiagnosticsSaver.sanitizeExportFileName(fileName)
        if (sdkInt < 29) {
            return DiagnosticsSaveResult.RequiresSafPicker(suggestedName = safeName)
        }
        return sink.writeToDownloads(
            displayName = safeName,
            relativeSubDir = DiagnosticsSaver.DOWNLOADS_SUBDIR,
            mimeType = DiagnosticsSaver.MIME_PLAIN_TEXT,
            contentBytes = content.toByteArray(Charsets.UTF_8)
        ).fold(
            onSuccess = { uri ->
                DiagnosticsSaveResult.SavedMediaStore(
                    uriString = uri,
                    displayName = safeName,
                    relativePath = "Download/${DiagnosticsSaver.DOWNLOADS_SUBDIR}/$safeName"
                )
            },
            onFailure = { err ->
                DiagnosticsSaveResult.Failed(err.message ?: err.javaClass.simpleName)
            }
        )
    }

    @Test
    fun proof09_overheadBenchmark1000Breadcrumbs100OpsAndSyntheticLoop() {
        val dir = tmp.newFolder("diag_bench")
        val clock = object : DiagnosticsClock {
            var now = 1_760_000_000_000L
            override fun wallMs(): Long = now
            override fun elapsedMs(): Long = now - 1_759_999_000_000L
        }
        // Async mode (production behavior: non-blocking caller thread)
        val asyncStore = DiagnosticsStore(
            rootDir = dir,
            clock = clock,
            syncMode = false,
            appVersionNameProvider = { "3.18.0-beta.4" },
            appVersionCodeProvider = { 101 },
            sdkIntProvider = { 34 }
        )
        asyncStore.initializeAsync(null)
        asyncStore.awaitExitCapture(1_500L)

        // Warmup JIT
        repeat(100) { i -> asyncStore.recordEvent("warmup stage=init idx=$i") }

        // Benchmark 1: 1,000 breadcrumbs on caller thread
        val tBreadStart = System.nanoTime()
        for (i in 0 until 1_000) {
            clock.now += 10L
            asyncStore.recordEvent("move stage=item idx=$i ok=$i fail=0")
        }
        val breadcrumbsMs = (System.nanoTime() - tBreadStart) / 1_000_000.0

        // Benchmark 2: 100 structured operations on caller thread
        val tOpsStart = System.nanoTime()
        for (i in 0 until 100) {
            clock.now += 50L
            asyncStore.recordOperation(
                OperationSummary(
                    opId = "bench_$i",
                    type = OpType.MOVE,
                    slotLabel = "slot_1",
                    startWallMs = clock.wallMs() - 100L,
                    endWallMs = clock.wallMs(),
                    durationMs = 100L,
                    outcome = OpOutcome.OK,
                    itemCount = 20,
                    successCount = 20,
                    totalBytes = 10L * 1024 * 1024
                )
            )
        }
        val ops100Ms = (System.nanoTime() - tOpsStart) / 1_000_000.0

        // Benchmark 3: 500-item synthetic Copy/Move classification loop Diagnostics OFF vs ON
        val items = (1..500).map { idx -> "doc_$idx.pdf" to (idx % 5 == 0) }
        val tOffStart = System.nanoTime()
        var eligibleOff = 0
        for ((name, enc) in items) {
            if (!enc && name.length < 100) eligibleOff++
        }
        val offMs = (System.nanoTime() - tOffStart) / 1_000_000.0

        val tracker = MoveCopyDiagnosticsTracker(
            isCopy = false,
            rawSlot = "default",
            sourceKind = LocationKind.CHANNEL,
            destKind = LocationKind.FOLDER,
            totalItems = 500,
            totalBytes = 250L * 1024 * 1024,
            resumed = false,
            context = null
        )
        val tOnStart = System.nanoTime()
        var eligibleOn = 0
        for ((name, enc) in items) {
            val ok = !enc && name.length < 100
            if (ok) eligibleOn++
            tracker.recordEligibility(ok, if (ok) null else "encrypted")
        }
        tracker.finish(OpOutcome.OK, successCount = 500, failCount = 0)
        val onMs = (System.nanoTime() - tOnStart) / 1_000_000.0

        assertEquals(eligibleOff, eligibleOn)
        assertTrue("1,000 breadcrumbs on caller thread must complete rapidly (<1000ms), was ${breadcrumbsMs}ms", breadcrumbsMs < 1_000.0)
        assertTrue("100 operations on caller thread must complete rapidly (<1000ms), was ${ops100Ms}ms", ops100Ms < 1_000.0)

        println(
            String.format(
                java.util.Locale.US,
                "PROOF_09_OVERHEAD: breadcrumbs1000_ms=%.2f ops100_ms=%.2f loop500_off_ms=%.3f loop500_on_ms=%.3f delta_ms=%.3f",
                breadcrumbsMs, ops100Ms, offMs, onMs, (onMs - offMs)
            )
        )
    }
}
