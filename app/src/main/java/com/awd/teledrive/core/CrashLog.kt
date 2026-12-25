package com.awd.teledrive.core

import android.app.ApplicationExitInfo
import android.content.Context
import android.net.Uri
import com.awd.teledrive.core.diagnostics.DeviceLiveSnapshot
import com.awd.teledrive.core.diagnostics.DiagnosticsExportBuilder
import com.awd.teledrive.core.diagnostics.DiagnosticsPreviewInfo
import com.awd.teledrive.core.diagnostics.DiagnosticsRedactor
import com.awd.teledrive.core.diagnostics.DiagnosticsSaveResult
import com.awd.teledrive.core.diagnostics.DiagnosticsSaver
import com.awd.teledrive.core.diagnostics.DiagnosticsStore
import com.awd.teledrive.core.diagnostics.ExportScope
import com.awd.teledrive.core.diagnostics.FilenameMode
import com.awd.teledrive.core.diagnostics.LocationKind
import com.awd.teledrive.core.diagnostics.NetworkTransportEnum
import com.awd.teledrive.core.diagnostics.OpOutcome
import com.awd.teledrive.core.diagnostics.OpType
import com.awd.teledrive.core.diagnostics.OperationSummary
import com.awd.teledrive.core.diagnostics.OperationTracker
import com.awd.teledrive.core.diagnostics.TdAuthEnum
import com.awd.teledrive.core.diagnostics.TdConnectionEnum
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Facade for TeleEndless's local-first, bounded (<=5 MB) Diagnostics Black Box.
 *
 * Preserves full backward compatibility with Slice 1 durable delete stages (`delete_stage.txt`),
 * `formatExitReason`, `sanitizeBreadcrumb`, `read`, `buildFullDiagnostics`, and `exportDiagnosticsFile`,
 * while backing everything with tiered retention, privacy redaction, operation ledgering,
 * daily aggregates, session summaries, and API-aware Downloads/Share exports.
 */
object CrashLog {
    private const val MAX_DELETE_STAGES = 16
    private const val DELETE_STAGE_FILE = "delete_stage.txt"

    private val deleteStageLock = Any()
    private val deleteStages = ArrayDeque<String>(MAX_DELETE_STAGES)
    private val deleteStageWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "teledrive-del-stage").apply { isDaemon = true }
    }

    @Volatile
    private var store: DiagnosticsStore? = null

    @Volatile
    private var rootDirectory: File? = null

    // Tracks passive delete start timestamps for bridging Slice 1 durable delete stages into the op ledger
    @Volatile
    private var deleteBridgeStartMs: Long = 0L

    private val stageTokenRegex = Regex("""\bstage=([A-Za-z0-9_]+)""")
    private val reqTokenRegex = Regex("""\breq=(\d+)""")
    private val okTokenRegex = Regex("""\bok=(\d+)""")
    private val failTokenRegex = Regex("""\bfail=(\d+)""")

    /**
     * Strips accidental PII (file paths, phone numbers, quoted names, tokens, sensitive fields)
     * so breadcrumbs contain only structural stages, counts, sizes, error codes, and heap telemetry.
     */
    fun sanitizeBreadcrumb(raw: String): String = DiagnosticsRedactor.sanitizeLine(raw, 240)

    fun formatExitReason(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        else -> "REASON_$reason"
    }

    fun formatExitInfo(
        reason: Int,
        timestamp: Long,
        status: Int,
        pssKb: Long,
        rssKb: Long,
        description: String?,
        traceHead: String?
    ): String {
        val desc = sanitizeBreadcrumb(description.orEmpty()).ifBlank { "none" }
        val base = "exit=${formatExitReason(reason)}($reason) at=$timestamp status=$status pssKB=$pssKb rssKB=$rssKb desc=$desc"
        return if (!traceHead.isNullOrBlank()) "$base traceBytes=${traceHead.length}" else base
    }

    private fun heapSummary(): String {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        return "heap=${usedMb}/${maxMb}MB"
    }

    fun install(context: Context) {
        val app = context.applicationContext
        val dir = File(app.noBackupFilesDir, "crash_log")
        val diagStore = synchronized(this) {
            rootDirectory = dir
            store ?: DiagnosticsStore(rootDir = dir).also { store = it }
        }
        diagStore.initializeAsync(app)

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                diagStore.recordUncaughtCrashSync(thread.name, error)
            }
            if (previous != null) previous.uncaughtException(thread, error)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    private fun ensureStore(context: Context): DiagnosticsStore {
        store?.let { return it }
        val dir = File(context.applicationContext.noBackupFilesDir, "crash_log")
        return synchronized(this) {
            rootDirectory = dir
            store ?: DiagnosticsStore(rootDir = dir).also {
                store = it
                it.initializeAsync(context.applicationContext)
            }
        }
    }

    /** Records a TDLib callback exception (anonymizes slot, sanitizes stack trace, stores in last-5 pool). */
    fun recordTdException(slot: String, throwable: Throwable?) {
        store?.recordTdException(slot, throwable)
    }

    /** Records a non-fatal caught exception into the last-5 non-fatal error pool. */
    fun recordNonFatal(tag: String, throwable: Throwable?, slot: String? = null) {
        store?.recordNonFatal(tag, throwable, slot)
    }

    /** Records a sanitized structural event with 5s coalescing and debounced segment persistence. */
    fun record(event: String) {
        store?.recordEvent(event, forceFlush = false)
    }

    /** Records a high-priority sanitized event with immediate flush. */
    fun recordImmediate(event: String) {
        store?.recordEvent(event, forceFlush = true)
    }

    /** Records a completed/failed/cancelled operation summary into the daily segment & aggregates. */
    fun recordOperation(summary: OperationSummary) {
        store?.recordOperation(summary)
    }

    /**
     * Immediately persists a sanitized delete-stage breadcrumb to `delete_stage.txt` with
     * `FileOutputStream` + `fd.sync()` (Slice 1 invariant) AND passively bridges terminal
     * delete/trash/restore stages into the Diagnostics Black Box operation ledger without
     * modifying the frozen Slice 1 delete path.
     */
    fun recordDurableDeleteStage(event: String, overrideDir: File? = null) {
        val safe = sanitizeBreadcrumb(event)
        if (safe.isEmpty()) return
        if (overrideDir == null) {
            store?.recordEvent(safe, forceFlush = true)
            bridgeDeleteStageToOperationLedger(safe)
        }
        val line = if (safe.contains("heap=")) {
            "${System.currentTimeMillis()} $safe"
        } else {
            "${System.currentTimeMillis()} $safe ${heapSummary()}"
        }
        val payload = synchronized(deleteStageLock) {
            if (deleteStages.size >= MAX_DELETE_STAGES) deleteStages.removeFirst()
            deleteStages.addLast(line)
            deleteStages.joinToString("\n")
        }
        val dir = overrideDir ?: rootDirectory ?: return
        val writeBlock = {
            synchronized(deleteStageLock) {
                runCatching {
                    dir.mkdirs()
                    val target = File(dir, DELETE_STAGE_FILE)
                    val tmp = File(dir, "$DELETE_STAGE_FILE.tmp")
                    val bytes = payload.toByteArray(Charsets.UTF_8)
                    FileOutputStream(tmp).use { out ->
                        out.write(bytes)
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                    if (!tmp.renameTo(target)) {
                        target.delete()
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                    }
                }
            }
        }
        val isMainThread = runCatching {
            android.os.Looper.getMainLooper()?.thread == Thread.currentThread()
        }.getOrDefault(false)
        if (isMainThread) {
            deleteStageWorker.execute { writeBlock() }
        } else {
            writeBlock()
        }
    }

    /**
     * Passively converts Slice 1 `DeleteStageDiagnostics` breadcrumbs into structured OperationSummary
     * records so delete/trash/restore operations appear in the Operation Ledger & Daily Aggregates
     * with zero changes to frozen Slice 1 delete code.
     */
    private fun bridgeDeleteStageToOperationLedger(safeBreadcrumb: String) {
        val activeStore = store ?: return
        val stage = stageTokenRegex.find(safeBreadcrumb)?.groupValues?.getOrNull(1)?.lowercase() ?: return
        val nowMs = System.currentTimeMillis()
        if (stage.endsWith("_start")) {
            deleteBridgeStartMs = nowMs
            return
        }
        val isTerminal = stage.endsWith("_done") || stage.endsWith("_complete") ||
            stage.endsWith("_fail") || stage.endsWith("_error") || stage.endsWith("_cancel")
        if (!isTerminal) return

        val req = reqTokenRegex.find(safeBreadcrumb)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val ok = okTokenRegex.find(safeBreadcrumb)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val fail = failTokenRegex.find(safeBreadcrumb)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val opType = when {
            stage.contains("restore") -> OpType.RESTORE
            stage.contains("trash") && !stage.contains("empty") && !stage.contains("perm") -> OpType.TRASH
            else -> OpType.DELETE
        }
        val outcome = when {
            stage.endsWith("_cancel") -> OpOutcome.CANCEL
            stage.endsWith("_fail") || stage.endsWith("_error") -> OpOutcome.FAIL
            fail > 0 && ok > 0 -> OpOutcome.PARTIAL
            fail > 0 -> OpOutcome.FAIL
            else -> OpOutcome.OK
        }
        val srcKind = if (opType == OpType.RESTORE || stage.contains("empty")) LocationKind.TRASH else LocationKind.FOLDER
        val dstKind = when (opType) {
            OpType.TRASH -> LocationKind.TRASH
            OpType.RESTORE -> LocationKind.FOLDER
            else -> LocationKind.UNKNOWN
        }
        val startMs = deleteBridgeStartMs.takeIf { it > 0L && nowMs >= it } ?: nowMs
        deleteBridgeStartMs = 0L
        val (heapUsed, heapMax) = OperationTracker.heapMbPair()
        activeStore.recordOperation(
            OperationSummary(
                opId = OperationTracker.nextOpId(opType),
                type = opType,
                slotLabel = activeStore.activeSlotLabel,
                startWallMs = startMs,
                endWallMs = nowMs,
                durationMs = (nowMs - startMs).coerceAtLeast(0L),
                outcome = outcome,
                sourceKind = srcKind,
                destKind = dstKind,
                itemCount = maxOf(req, ok + fail),
                successCount = ok,
                failCount = fail,
                failStage = if (outcome == OpOutcome.FAIL || outcome == OpOutcome.PARTIAL) stage else "",
                cancelStage = if (outcome == OpOutcome.CANCEL) stage else "",
                netAtStart = activeStore.currentNetTransport,
                meteredAtStart = activeStore.currentNetMetered,
                tdConnAtStart = activeStore.currentTdConn,
                tdAuthAtStart = activeStore.currentTdAuth,
                heapUsedMb = heapUsed,
                heapMaxMb = heapMax
            )
        )
    }

    // --- Live telemetry & lifecycle passive reporters ---

    fun anonymizeSlot(rawSlot: String?): String = store?.anonymizeSlot(rawSlot) ?: "slot_1"

    fun recordConnectionState(rawSlot: String?, state: TdConnectionEnum) {
        store?.recordConnectionState(rawSlot, state)
    }

    fun recordAuthState(rawSlot: String?, state: TdAuthEnum) {
        store?.recordAuthState(rawSlot, state)
    }

    fun recordNetworkState(transport: NetworkTransportEnum, metered: Boolean) {
        store?.recordNetworkState(transport, metered)
    }

    fun recordScreenTransition(rawRoute: String?) {
        store?.recordScreenTransition(rawRoute)
    }

    fun recordUserAction(actionTag: String) {
        store?.recordUserAction(actionTag)
    }

    fun recordForegroundChange(inForeground: Boolean) {
        store?.recordForegroundChange(inForeground)
    }

    fun recordColdStartFirstFrame(durationMs: Long) {
        store?.recordColdStartFirstFrame(durationMs)
    }

    fun recordMemoryTrim(level: Int) {
        store?.recordMemoryTrim(level)
    }

    fun recordTdChannelStats(
        fileDropCount: Long,
        criticalSpillCount: Long,
        emitMissCount: Long,
        fileInboxCapacity: Int = 2048,
        criticalInboxCapacity: Int = 4096
    ) {
        store?.recordTdChannelStats(fileDropCount, criticalSpillCount, emitMissCount, fileInboxCapacity, criticalInboxCapacity)
    }

    fun currentNetTransport(): String = store?.currentNetTransport ?: NetworkTransportEnum.UNKNOWN.wire
    fun currentNetMetered(): Boolean = store?.currentNetMetered ?: false
    fun currentTdConnection(): String = store?.currentTdConn ?: TdConnectionEnum.UNKNOWN.wire
    fun currentTdAuth(): String = store?.currentTdAuth ?: TdAuthEnum.UNKNOWN.wire
    fun currentTdFileDrops(): Long = store?.tdFileDropCount ?: 0L
    fun currentTdCriticalSpills(): Long = store?.tdCriticalSpillCount ?: 0L
    fun currentTdFileInboxCapacity(): Int = store?.tdFileInboxCapacity ?: 2048

    fun breadcrumbsSnapshot(): List<String> = store?.breadcrumbsSnapshot().orEmpty()

    // --- Preview, Export, Save, Share, Feedback & Explicit Clear ---

    fun buildPreview(
        context: Context,
        scope: ExportScope = ExportScope.STANDARD_14D,
        filenameMode: FilenameMode = FilenameMode.EXCLUDED
    ): DiagnosticsPreviewInfo {
        val active = ensureStore(context)
        return DiagnosticsExportBuilder.buildPreview(active, scope, filenameMode)
    }

    fun buildFullDiagnostics(
        context: Context,
        scope: ExportScope = ExportScope.STANDARD_14D,
        filenameMode: FilenameMode = FilenameMode.EXCLUDED
    ): String {
        val active = ensureStore(context)
        val snapshot: DeviceLiveSnapshot = DiagnosticsExportBuilder.captureLiveSnapshot(context, active)
        return DiagnosticsExportBuilder.buildExportText(active, scope, filenameMode, snapshot)
    }

    fun saveDiagnosticsToDownloads(
        context: Context,
        scope: ExportScope = ExportScope.STANDARD_14D,
        filenameMode: FilenameMode = FilenameMode.EXCLUDED
    ): Pair<DiagnosticsSaveResult, String> {
        val active = ensureStore(context)
        val snapshot = DiagnosticsExportBuilder.captureLiveSnapshot(context, active)
        val fileName = DiagnosticsExportBuilder.suggestFileName(snapshot.versionName, active.clockWallMs())
        val content = DiagnosticsExportBuilder.buildExportText(active, scope, filenameMode, snapshot, fileName)
        val result = DiagnosticsSaver.saveToDownloads(context, fileName, content)
        return result to content
    }

    fun writeDiagnosticsToSafUri(context: Context, uri: Uri, content: String): Result<Unit> =
        DiagnosticsSaver.writeToSafUri(context, uri, content)

    /** Writes diagnostics to cacheDir/diagnostics/ (max 3 files) for Android Share Sheet. */
    fun exportDiagnosticsFile(
        context: Context,
        scope: ExportScope = ExportScope.STANDARD_14D,
        filenameMode: FilenameMode = FilenameMode.EXCLUDED
    ): File {
        val active = ensureStore(context)
        val snapshot = DiagnosticsExportBuilder.captureLiveSnapshot(context, active)
        val fileName = DiagnosticsExportBuilder.suggestFileName(snapshot.versionName, active.clockWallMs())
        val content = DiagnosticsExportBuilder.buildExportText(active, scope, filenameMode, snapshot, fileName)
        return DiagnosticsSaver.writeShareCacheFile(context.applicationContext.cacheDir, fileName, content)
    }

    /** Compact <=5000-char summary for in-app Feedback submission (never clears local black box). */
    fun read(context: Context): String? = ensureStore(context).readForFeedback(5_000)

    /** Marks in-app Feedback as sent while keeping all local diagnostics intact (Q5). */
    fun markFeedbackSent(context: Context) {
        ensureStore(context).markFeedbackSent()
    }

    /** Explicitly deletes all local diagnostics data — called ONLY on explicit user Clear action. */
    fun clear(context: Context) {
        synchronized(deleteStageLock) { deleteStages.clear() }
        ensureStore(context).clearAll()
    }
}
