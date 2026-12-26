package com.awd.teledrive.core.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Local-first, bounded, privacy-enforcing Diagnostics Black Box engine.
 *
 * Storage layout under `noBackupFilesDir/crash_log/` (hard cap: 5,000,000 B):
 * - `meta.json` — schema/redaction versions, monotonic day anchor, slot anonymizer map, feedback markers
 * - `segments/<YYYY-MM-DD>_s<seq>.log` — append-only daily timeline + operation records (30d / 3.5 MB)
 * - `crashes/crash_<seq>_<ts>.txt` — last 5 uncaught crashes (90d, <=48 KB each)
 * - `errors/td_<seq>_<ts>.txt`, `errors/nf_<seq>_<ts>.txt` — last 5 TDLib + 5 non-fatal errors (90d, <=32 KB)
 * - `exits/history.jsonl` + `exits/trace_<ts>.txt` — last 20 ApplicationExitInfo records (90d, <=8 KB trace)
 * - `aggregates/daily.jsonl` — 180-day daily rollups
 * - `sessions/sessions.jsonl` — last 50 session summaries (90d)
 * - `delete_stage.txt` & `events.txt` — preserved Slice 1 durable delete ring & fast recent-events mirror
 */
class DiagnosticsStore(
    val rootDir: File,
    private val clock: DiagnosticsClock = DiagnosticsClock.SYSTEM,
    private val freeSpaceProvider: FreeSpaceProvider = FreeSpaceProvider.SYSTEM,
    private val syncMode: Boolean = false,
    private val appVersionNameProvider: () -> String = { com.awd.teledrive.BuildConfig.VERSION_NAME },
    private val appVersionCodeProvider: () -> Int = { com.awd.teledrive.BuildConfig.VERSION_CODE },
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }
) {
    companion object {
        private const val MAX_MEMORY_RING = 96
        private const val FLUSH_DEBOUNCE_MS = 1_000L
        private const val COALESCE_WINDOW_MS = 5_000L
        private const val PRESSURE_CACHE_MS = 30_000L
        private const val RETENTION_CHECK_INTERVAL_OPS = 25
        private const val LEGACY_TRAIL = "events.txt"
        private const val DELETE_STAGE_FILE = "delete_stage.txt"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "teledrive-diag").apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY - 2).coerceAtLeast(Thread.MIN_PRIORITY)
        }
    }

    private val stateLock = Any()
    private val ioLock = Any()

    private val recentRing = ArrayDeque<String>(MAX_MEMORY_RING)
    private val pendingSegmentLines = ArrayList<String>(32)
    private var flushScheduled = false

    // 5-second identical-event coalescing
    private var lastEventText: String = ""
    private var lastEventWallMs: Long = 0L
    private var lastEventCount: Int = 0

    // Cached metadata & aggregates
    private var meta: DiagnosticsMeta = DiagnosticsMeta()
    private var metaLoaded = false
    private var cachedPressure: StoragePressure = StoragePressure.NORMAL
    private var lastPressureCheckMs: Long = 0L
    private var writesSinceRetention: Int = 0
    private val writeFailCount = AtomicInteger(0)

    // Live runtime state (strictly structural enums — zero PII)
    @Volatile var currentNetTransport: String = NetworkTransportEnum.UNKNOWN.wire
        private set
    @Volatile var currentNetMetered: Boolean = false
        private set
    @Volatile var currentTdConn: String = TdConnectionEnum.UNKNOWN.wire
        private set
    @Volatile var currentTdAuth: String = TdAuthEnum.UNKNOWN.wire
        private set
    @Volatile var activeSlotLabel: String = "slot_1"
        private set
    @Volatile var lastExitSummaryLine: String = ""
        private set

    // Session tracking
    private val sessionId: String = "s_" + (clock.wallMs() % 100_000_000L).toString(16)
    private val sessionStartWallMs: Long = clock.wallMs()
    private var foregroundStartElapsedMs: Long = 0L
    private var foregroundAccumulatedMs: Long = 0L
    private var currentScreenName: String = "Unknown"
    private var currentScreenEnteredElapsedMs: Long = 0L
    private val screenDwellMs = LinkedHashMap<String, Long>()
    private var lastActionTag: String = "none"
    private var sessionOpCount = AtomicInteger(0)
    private var sessionErrorCount = AtomicInteger(0)
    private var coldStartFirstFrameMs = AtomicLong(-1L)
    private var offlineStartElapsedMs: Long = 0L

    // Startup ApplicationExitInfo barrier
    private val exitCaptureLatch = CountDownLatch(1)

    // TDLib channel telemetry counters (cumulative since process start)
    @Volatile var tdFileDropCount: Long = 0L
        private set
    @Volatile var tdCriticalSpillCount: Long = 0L
        private set
    @Volatile var tdEmitMissCount: Long = 0L
        private set
    @Volatile var tdFileInboxCapacity: Int = 2048
        private set
    @Volatile var tdCriticalInboxCapacity: Int = 4096
        private set

    private fun runBg(task: () -> Unit) {
        if (syncMode) {
            safeIo { task() }
        } else {
            runCatching {
                worker.execute { safeIo { task() } }
            }.onFailure {
                writeFailCount.incrementAndGet()
            }
        }
    }

    private inline fun safeIo(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            writeFailCount.incrementAndGet()
        }
    }

    /**
     * Initializes metadata, migrates any legacy beta.3 files, captures ApplicationExitInfo (API 30+),
     * and releases the export barrier latch.
     */
    fun initializeAsync(context: Context?) {
        val app = context?.applicationContext
        if (app != null) {
            runCatching { DiagnosticsRedactor.ensureHmacKey(app) }
        }
        runBg {
            try {
                synchronized(ioLock) {
                    ensureDirs()
                    loadMetaLocked()
                    val nowWall = clock.wallMs()
                    val nowElapsed = clock.elapsedMs()
                    val currentVer = appVersionNameProvider()
                    val currentCode = appVersionCodeProvider()
                    if (meta.lastKnownVersionName.isNotBlank() && meta.lastKnownVersionName != currentVer) {
                        meta = meta.copy(upgradedFromVersion = meta.lastKnownVersionName)
                    }
                    meta = meta.copy(
                        lastKnownVersionName = currentVer,
                        lastKnownVersionCode = currentCode
                    )
                    val (advancedMeta, _) = DiagnosticsRetention.advanceDayAnchor(meta, nowWall, nowElapsed)
                    meta = advancedMeta

                    migrateLegacyFilesLocked(nowWall)
                    val exitLine = captureHistoricalExitsLocked(app, nowWall)
                    lastExitSummaryLine = exitLine
                    saveMetaLocked()

                    // Restore recent trail into memory ring
                    val prevTrail = File(rootDir, LEGACY_TRAIL)
                        .takeIf { it.isFile }
                        ?.readLines()
                        .orEmpty()
                        .takeLast(MAX_MEMORY_RING / 2)
                    synchronized(stateLock) {
                        if (prevTrail.isNotEmpty()) {
                            val existing = recentRing.toList()
                            recentRing.clear()
                            (prevTrail + existing).takeLast(MAX_MEMORY_RING).forEach { recentRing.addLast(it) }
                        }
                    }

                    // Record startup event and enforce retention
                    val pressure = refreshStoragePressureLocked()
                    val startLine = formatEventLine(
                        nowWall,
                        "start $exitLine ver=$currentVer($currentCode) pressure=${pressure.wire} ${heapSummary()}"
                    )
                    appendToRingAndSegmentLocked(startLine, forceFlush = true)
                    updateDailyAggregateLocked(nowWall) { agg ->
                        agg.versionsSeen.add(currentVer)
                        val (freeB, _) = freeSpaceProvider.querySpace(rootDir)
                        val nextMin = if (freeB >= 0L && (agg.minFreeStorageBytes < 0L || freeB < agg.minFreeStorageBytes)) {
                            freeB
                        } else {
                            agg.minFreeStorageBytes
                        }
                        agg.copy(
                            sessionCount = agg.sessionCount + 1,
                            minFreeStorageBytes = nextMin
                        )
                    }
                    DiagnosticsRetention.enforce(rootDir, nowWall, meta.monotonicSeqDay, pressure)
                }
            } finally {
                exitCaptureLatch.countDown()
            }
        }
    }

    /**
     * Waits briefly for startup ApplicationExitInfo capture to finish before exporting diagnostics.
     */
    fun awaitExitCapture(timeoutMs: Long = 1_500L): Boolean {
        return runCatching {
            exitCaptureLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
    }

    /**
     * Records a sanitized breadcrumb event with 5-second identical-event coalescing and debounced flush.
     */
    fun recordEvent(rawEvent: String, forceFlush: Boolean = false) {
        val safe = DiagnosticsRedactor.sanitizeLine(rawEvent)
        if (safe.isEmpty()) return
        val nowWall = clock.wallMs()
        var lineToEmit: String? = null
        var shouldSchedule = false

        synchronized(stateLock) {
            if (!forceFlush && safe == lastEventText && (nowWall - lastEventWallMs) in 0L..COALESCE_WINDOW_MS) {
                lastEventCount++
                lastEventWallMs = nowWall
                return
            }
            if (lastEventCount > 1 && lastEventText.isNotEmpty()) {
                val coalesced = formatEventLine(lastEventWallMs, "$lastEventText x$lastEventCount ${heapSummary()}")
                pushRingLocked(coalesced)
                pendingSegmentLines.add(coalesced)
            }
            lastEventText = safe
            lastEventWallMs = nowWall
            lastEventCount = 1

            val text = if (safe.contains("heap=")) safe else "$safe ${heapSummary()}"
            val line = formatEventLine(nowWall, text)
            pushRingLocked(line)
            pendingSegmentLines.add(line)
            lineToEmit = line
            if (!forceFlush && !flushScheduled) {
                flushScheduled = true
                shouldSchedule = true
            }
        }

        if (lineToEmit == null) return
        if (forceFlush || syncMode) {
            flushPendingNow()
        } else if (shouldSchedule) {
            runCatching {
                worker.schedule({ safeIo { flushPendingNow() } }, FLUSH_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
            }.onFailure {
                synchronized(stateLock) { flushScheduled = false }
                writeFailCount.incrementAndGet()
            }
        }
    }

    /**
     * Flushes all buffered events (including any pending coalesced tail) to today's segment and `events.txt`.
     */
    fun flushPendingNow() {
        val lines = drainPendingLines()
        if (lines.isEmpty()) return
        val writeTask = {
            synchronized(ioLock) {
                ensureDirs()
                loadMetaLocked()
                val nowWall = clock.wallMs()
                val (advancedMeta, dayPair) = DiagnosticsRetention.advanceDayAnchor(meta, nowWall, clock.elapsedMs())
                if (advancedMeta != meta) {
                    meta = advancedMeta
                    saveMetaLocked()
                }
                val pressure = refreshStoragePressureLocked()
                if (pressure != StoragePressure.CRITICAL_PAUSE_DETAILED) {
                    val segFile = File(File(rootDir, DiagnosticsRetention.DIR_SEGMENTS), DiagnosticsRetention.segmentFileName(dayPair.first, dayPair.second))
                    appendLinesToFile(segFile, lines)
                }
                writeRecentTrailLocked()
                writesSinceRetention += lines.size
                if (writesSinceRetention >= RETENTION_CHECK_INTERVAL_OPS) {
                    writesSinceRetention = 0
                    DiagnosticsRetention.enforce(rootDir, nowWall, meta.monotonicSeqDay, pressure)
                }
            }
        }
        if (syncMode) safeIo(writeTask) else runBg(writeTask)
    }

    /**
     * Records a completed/failed/cancelled structured operation into today's segment and daily aggregates.
     */
    fun recordOperation(summary: OperationSummary) {
        sessionOpCount.incrementAndGet()
        if (summary.outcome == OpOutcome.FAIL) sessionErrorCount.incrementAndGet()
        val formatted = formatOperationLine(summary)
        synchronized(stateLock) {
            pushRingLocked(formatted)
            pendingSegmentLines.add(formatted)
        }
        val task: () -> Unit = {
            synchronized(ioLock) {
                ensureDirs()
                loadMetaLocked()
                val nowWall = summary.endWallMs.takeIf { it > 0L } ?: clock.wallMs()
                val (advancedMeta, dayPair) = DiagnosticsRetention.advanceDayAnchor(meta, nowWall, clock.elapsedMs())
                if (advancedMeta != meta) {
                    meta = advancedMeta
                    saveMetaLocked()
                }
                val pending = drainPendingLines()
                val pressure = refreshStoragePressureLocked()
                if (pressure != StoragePressure.CRITICAL_PAUSE_DETAILED && pending.isNotEmpty()) {
                    val segFile = File(File(rootDir, DiagnosticsRetention.DIR_SEGMENTS), DiagnosticsRetention.segmentFileName(dayPair.first, dayPair.second))
                    appendLinesToFile(segFile, pending)
                }
                writeRecentTrailLocked()
                updateDailyAggregateLocked(nowWall) { agg ->
                    val typeKey = summary.type.wire
                    agg.opCounts[typeKey] = (agg.opCounts[typeKey] ?: 0) + 1
                    val netKey = summary.netAtStart.ifBlank { currentNetTransport }
                    agg.netOpCounts[netKey] = (agg.netOpCounts[netKey] ?: 0) + 1
                    if (summary.type == OpType.COPY || summary.type == OpType.MOVE) {
                        val b = DiagnosticsBuckets.durationBucketMs(summary.durationMs)
                        agg.copyMoveDurBuckets[b] = (agg.copyMoveDurBuckets[b] ?: 0) + 1
                    }
                    if (summary.errorClass.isNotBlank()) {
                        agg.errorClasses[summary.errorClass] = (agg.errorClasses[summary.errorClass] ?: 0) + 1
                    }
                    agg.versionsSeen.add(appVersionNameProvider())
                    val heapHigh = summary.heapMaxMb > 0L && (summary.heapUsedMb * 100L / summary.heapMaxMb) >= 80L
                    agg.copy(
                        okCount = agg.okCount + if (summary.outcome == OpOutcome.OK) 1 else 0,
                        failCount = agg.failCount + if (summary.outcome == OpOutcome.FAIL || summary.outcome == OpOutcome.PARTIAL) 1 else 0,
                        cancelCount = agg.cancelCount + if (summary.outcome == OpOutcome.CANCEL) 1 else 0,
                        itemCountTotal = agg.itemCountTotal + summary.itemCount.coerceAtLeast(0),
                        bytesTotal = agg.bytesTotal + summary.totalBytes.coerceAtLeast(0L),
                        heapPressureCount = agg.heapPressureCount + if (heapHigh) 1 else 0,
                        diagWriteFailCount = agg.diagWriteFailCount + writeFailCount.getAndSet(0)
                    )
                }
                DiagnosticsRetention.enforce(rootDir, nowWall, meta.monotonicSeqDay, pressure)
            }
        }
        if (syncMode) safeIo(task) else runBg(task)
    }

    /**
     * Synchronous minimal-I/O uncaught crash writer called directly from `UncaughtExceptionHandler`.
     */
    fun recordUncaughtCrashSync(threadName: String, error: Throwable) {
        safeIo {
            synchronized(ioLock) {
                ensureDirs()
                loadMetaLocked()
                val nowWall = clock.wallMs()
                val seq = nextSequenceLocked()
                val fp = DiagnosticsRedactor.computeCrashFingerprint(error)
                val repeatCount = (meta.crashRepeatCounts[fp] ?: 0) + 1
                meta.crashRepeatCounts[fp] = repeatCount
                val (advancedMeta, _) = DiagnosticsRetention.advanceDayAnchor(meta, nowWall, clock.elapsedMs())
                meta = advancedMeta
                saveMetaLocked()

                val safeThread = DiagnosticsRedactor.sanitizeLine(threadName, 64).ifBlank { "unknown" }
                val trace = DiagnosticsRedactor.sanitizeStackTrace(error.stackTraceToString(), DiagnosticsRetention.CRASH_MAX_BYTES - 4_000)
                val crumbs = breadcrumbsSnapshot().takeLast(40).joinToString("\n")
                val body = buildString {
                    appendLine("ts_ms=$nowWall iso=${formatIsoUtc(nowWall)}")
                    appendLine("app=v${appVersionNameProvider()}(${appVersionCodeProvider()}) api=${sdkIntProvider()} thread=$safeThread ${heapSummary()}")
                    appendLine("slot=$activeSlotLabel net=$currentNetTransport metered=$currentNetMetered td_conn=$currentTdConn td_auth=$currentTdAuth")
                    appendLine("fingerprint=$fp repeat_count=$repeatCount screen=$currentScreenName last_action=$lastActionTag")
                    appendLine("--- Stack Trace (Sanitized) ---")
                    appendLine(trace)
                    if (crumbs.isNotBlank()) {
                        appendLine("--- Breadcrumbs At Crash ---")
                        appendLine(crumbs)
                    }
                }.take(DiagnosticsRetention.CRASH_MAX_BYTES)

                val crashFile = File(File(rootDir, DiagnosticsRetention.DIR_CRASHES), "crash_${seq.toString().padStart(5, '0')}_$nowWall.txt")
                writeTextAtomic(crashFile, body)
                updateDailyAggregateLocked(nowWall) { agg ->
                    val errCls = error.javaClass.simpleName.ifBlank { "Throwable" }
                    agg.errorClasses[errCls] = (agg.errorClasses[errCls] ?: 0) + 1
                    agg.copy(crashCount = agg.crashCount + 1)
                }
                DiagnosticsRetention.enforce(rootDir, nowWall, meta.monotonicSeqDay, refreshStoragePressureLocked())
            }
        }
    }

    fun recordTdException(rawSlot: String?, throwable: Throwable?) {
        recordErrorInternal(kindPrefix = "td_", tag = "tdlib_exception", rawSlot = rawSlot, throwable = throwable)
    }

    fun recordNonFatal(tag: String, throwable: Throwable?, rawSlot: String? = null) {
        recordErrorInternal(kindPrefix = "nf_", tag = tag, rawSlot = rawSlot, throwable = throwable)
    }

    private fun recordErrorInternal(kindPrefix: String, tag: String, rawSlot: String?, throwable: Throwable?) {
        sessionErrorCount.incrementAndGet()
        val kind = throwable?.javaClass?.simpleName?.ifBlank { "Error" } ?: "UnknownError"
        val topFrame = throwable?.stackTrace?.firstOrNull()?.let {
            "${it.className.substringAfterLast('.')}:${it.lineNumber}"
        } ?: "no_frame"
        val safeTag = DiagnosticsRedactor.sanitizeLine(tag, 48).ifBlank { "error" }
        val sanitizedTrace = DiagnosticsRedactor.sanitizeStackTrace(
            throwable?.stackTraceToString().orEmpty(),
            DiagnosticsRetention.ERROR_MAX_BYTES - 1024
        )
        val fp = DiagnosticsRedactor.computeCrashFingerprint(throwable)
        val nowWall = clock.wallMs()

        val task: () -> Unit = {
            synchronized(ioLock) {
                ensureDirs()
                loadMetaLocked()
                val slotLabel = DiagnosticsRedactor.anonymizeSlot(rawSlot, meta.slotMap)
                val seq = nextSequenceLocked()
                val (advancedMeta, _) = DiagnosticsRetention.advanceDayAnchor(meta, nowWall, clock.elapsedMs())
                meta = advancedMeta
                saveMetaLocked()

                val body = buildString {
                    appendLine("ts_ms=$nowWall iso=${formatIsoUtc(nowWall)} tag=$safeTag slot=$slotLabel")
                    appendLine("app=v${appVersionNameProvider()}(${appVersionCodeProvider()}) api=${sdkIntProvider()} ${heapSummary()}")
                    appendLine("error=$kind at=$topFrame fingerprint=$fp")
                    if (sanitizedTrace.isNotBlank()) {
                        appendLine(sanitizedTrace)
                    }
                }.take(DiagnosticsRetention.ERROR_MAX_BYTES)

                val outFile = File(File(rootDir, DiagnosticsRetention.DIR_ERRORS), "${kindPrefix}${seq.toString().padStart(5, '0')}_$nowWall.txt")
                writeTextAtomic(outFile, body)
                updateDailyAggregateLocked(nowWall) { agg ->
                    agg.errorClasses[kind] = (agg.errorClasses[kind] ?: 0) + 1
                    agg
                }
                DiagnosticsRetention.enforce(rootDir, nowWall, meta.monotonicSeqDay, refreshStoragePressureLocked())
            }
        }
        recordEvent("$safeTag kind=$kind at=$topFrame fp=$fp", forceFlush = true)
        if (syncMode) safeIo(task) else runBg(task)
    }

    fun anonymizeSlot(rawSlot: String?): String = synchronized(ioLock) {
        loadMetaLocked()
        val label = DiagnosticsRedactor.anonymizeSlot(rawSlot, meta.slotMap)
        if (label.startsWith("slot_")) activeSlotLabel = label
        label
    }

    fun recordConnectionState(rawSlot: String?, state: TdConnectionEnum) {
        val prev = currentTdConn
        currentTdConn = state.wire
        val slotLabel = anonymizeSlot(rawSlot)
        if (prev != state.wire) {
            recordEvent("td_conn slot=$slotLabel $prev->${state.wire}")
            if (state == TdConnectionEnum.READY && prev != TdConnectionEnum.UNKNOWN.wire) {
                runBg {
                    synchronized(ioLock) {
                        ensureDirs()
                        loadMetaLocked()
                        updateDailyAggregateLocked(clock.wallMs()) { agg ->
                            agg.copy(tdReconnectCount = agg.tdReconnectCount + 1)
                        }
                    }
                }
            }
        }
    }

    fun recordAuthState(rawSlot: String?, state: TdAuthEnum) {
        val prev = currentTdAuth
        currentTdAuth = state.wire
        val slotLabel = anonymizeSlot(rawSlot)
        if (prev != state.wire) {
            recordEvent("td_auth slot=$slotLabel $prev->${state.wire}")
        }
    }

    fun recordNetworkState(transport: NetworkTransportEnum, metered: Boolean) {
        val prevTransport = currentNetTransport
        val prevMetered = currentNetMetered
        val nowElapsed = clock.elapsedMs()
        if (prevTransport == NetworkTransportEnum.OFFLINE.wire && transport != NetworkTransportEnum.OFFLINE && offlineStartElapsedMs > 0L) {
            val offlineSec = ((nowElapsed - offlineStartElapsedMs) / 1000L).coerceAtLeast(0L)
            offlineStartElapsedMs = 0L
            if (offlineSec > 0L) {
                runBg {
                    synchronized(ioLock) {
                        ensureDirs()
                        loadMetaLocked()
                        updateDailyAggregateLocked(clock.wallMs()) { agg ->
                            agg.copy(offlineTotalSec = agg.offlineTotalSec + offlineSec)
                        }
                    }
                }
            }
        } else if (transport == NetworkTransportEnum.OFFLINE && offlineStartElapsedMs == 0L) {
            offlineStartElapsedMs = nowElapsed
        }
        currentNetTransport = transport.wire
        currentNetMetered = metered
        if (prevTransport != transport.wire || prevMetered != metered) {
            recordEvent("net $prevTransport->${transport.wire} metered=$metered")
        }
    }

    fun recordScreenTransition(rawRoute: String?) {
        val normalized = DiagnosticsRedactor.normalizeScreenRoute(rawRoute)
        val nowElapsed = clock.elapsedMs()
        synchronized(stateLock) {
            if (currentScreenName == normalized) return
            if (currentScreenEnteredElapsedMs > 0L && currentScreenName != "Unknown") {
                val dwell = (nowElapsed - currentScreenEnteredElapsedMs).coerceAtLeast(0L)
                screenDwellMs[currentScreenName] = (screenDwellMs[currentScreenName] ?: 0L) + dwell
            }
            currentScreenName = normalized
            currentScreenEnteredElapsedMs = nowElapsed
        }
        recordEvent("screen=$normalized")
    }

    fun recordUserAction(actionTag: String) {
        val safe = DiagnosticsRedactor.sanitizeLine(actionTag, 48).replace(' ', '_')
        if (safe.isBlank()) return
        lastActionTag = safe
        recordEvent("action=$safe screen=$currentScreenName")
    }

    fun recordForegroundChange(inForeground: Boolean) {
        val nowElapsed = clock.elapsedMs()
        val nowWall = clock.wallMs()
        if (inForeground) {
            synchronized(stateLock) {
                if (foregroundStartElapsedMs == 0L) foregroundStartElapsedMs = nowElapsed
                if (currentScreenEnteredElapsedMs == 0L) currentScreenEnteredElapsedMs = nowElapsed
            }
            recordEvent("lifecycle=foreground")
        } else {
            var deltaFgSec = 0L
            val summary: SessionSummary
            synchronized(stateLock) {
                if (foregroundStartElapsedMs > 0L) {
                    val delta = (nowElapsed - foregroundStartElapsedMs).coerceAtLeast(0L)
                    foregroundAccumulatedMs += delta
                    deltaFgSec = delta / 1000L
                    foregroundStartElapsedMs = 0L
                }
                if (currentScreenEnteredElapsedMs > 0L && currentScreenName != "Unknown") {
                    val dwell = (nowElapsed - currentScreenEnteredElapsedMs).coerceAtLeast(0L)
                    screenDwellMs[currentScreenName] = (screenDwellMs[currentScreenName] ?: 0L) + dwell
                    currentScreenEnteredElapsedMs = 0L
                }
                val dwellSecMap = screenDwellMs.mapValues { it.value / 1000L }.filterValues { it > 0L }
                summary = SessionSummary(
                    sessionId = sessionId,
                    startWallMs = sessionStartWallMs,
                    endWallMs = nowWall,
                    durationSec = ((nowWall - sessionStartWallMs) / 1000L).coerceAtLeast(0L),
                    foregroundSec = (foregroundAccumulatedMs / 1000L).coerceAtLeast(0L),
                    appVersion = appVersionNameProvider(),
                    versionCode = appVersionCodeProvider(),
                    slotLabel = activeSlotLabel,
                    screenDwellSec = dwellSecMap,
                    lastAction = lastActionTag,
                    opCount = sessionOpCount.get(),
                    errorCount = sessionErrorCount.get(),
                    coldStartFirstFrameMs = coldStartFirstFrameMs.get(),
                    recordedSeqDay = meta.monotonicSeqDay
                )
            }
            recordEvent("lifecycle=background fg_sec=${summary.foregroundSec}", forceFlush = true)
            runBg {
                synchronized(ioLock) {
                    ensureDirs()
                    loadMetaLocked()
                    upsertSessionSummaryLocked(summary.copy(recordedSeqDay = meta.monotonicSeqDay))
                    if (deltaFgSec > 0L) {
                        updateDailyAggregateLocked(nowWall) { agg ->
                            agg.copy(foregroundTotalSec = agg.foregroundTotalSec + deltaFgSec)
                        }
                    }
                    DiagnosticsRetention.enforce(rootDir, nowWall, meta.monotonicSeqDay, refreshStoragePressureLocked())
                }
            }
        }
    }

    fun recordColdStartFirstFrame(durationMs: Long) {
        if (durationMs < 0L) return
        if (coldStartFirstFrameMs.compareAndSet(-1L, durationMs)) {
            recordEvent("cold_start_first_frame_ms=$durationMs")
        }
    }

    fun recordMemoryTrim(level: Int) {
        recordEvent("mem_trim level=$level ${heapSummary()}", forceFlush = level >= 15)
        if (level >= 15) {
            runBg {
                synchronized(ioLock) {
                    ensureDirs()
                    loadMetaLocked()
                    updateDailyAggregateLocked(clock.wallMs()) { agg ->
                        agg.copy(heapPressureCount = agg.heapPressureCount + 1)
                    }
                }
            }
        }
    }

    fun recordTdChannelStats(
        fileDropCount: Long,
        criticalSpillCount: Long,
        emitMissCount: Long,
        fileInboxCapacity: Int = 2048,
        criticalInboxCapacity: Int = 4096
    ) {
        tdFileDropCount = fileDropCount
        tdCriticalSpillCount = criticalSpillCount
        tdEmitMissCount = emitMissCount
        tdFileInboxCapacity = fileInboxCapacity
        tdCriticalInboxCapacity = criticalInboxCapacity
    }

    /**
     * Marks in-app Feedback as sent WITHOUT clearing or deleting any local diagnostics files (Q5).
     * Stores the latest crash timestamp so repeat feedback won't duplicate the same old crash.
     */
    fun markFeedbackSent() {
        val task = {
            synchronized(ioLock) {
                ensureDirs()
                loadMetaLocked()
                val latestCrashTs = latestCrashTimestampLocked()
                meta = meta.copy(
                    lastFeedbackSentAtMs = clock.wallMs(),
                    lastFeedbackSentCrashTs = maxOf(meta.lastFeedbackSentCrashTs, latestCrashTs)
                )
                saveMetaLocked()
            }
        }
        if (syncMode) safeIo(task) else runBg(task)
    }

    /**
     * Compact <=5000-char summary for in-app Feedback submission.
     * Respects `lastFeedbackSentCrashTs` so repeat feedback does not re-attach an already-sent crash.
     */
    fun readForFeedback(maxChars: Int = 5_000): String? = runCatching {
        synchronized(ioLock) {
            loadMetaLocked()
            val exits = readAllExits()
            val latestExit = exits.firstOrNull()?.let {
                "exit=${it.reasonName}(${it.reasonCode}) at=${it.timestampMs} pssKB=${it.pssKb} desc=${it.description}"
            }.orEmpty().ifBlank { lastExitSummaryLine }

            val crashes = listCrashFiles()
            val newestCrashFile = crashes.firstOrNull()
            val newestCrashTs = newestCrashFile?.let {
                DiagnosticsRetention.parseTimestampFromPrefixedName(it.name, it.lastModified())
            } ?: 0L
            val crashSection = when {
                newestCrashFile == null -> ""
                newestCrashTs > 0L && newestCrashTs <= meta.lastFeedbackSentCrashTs ->
                    "prev_crash_already_sent_ts=$newestCrashTs"
                else -> {
                    val raw = newestCrashFile.readText().trim()
                    if (raw.length > 1400) raw.take(680) + "\n…\n" + raw.takeLast(700) else raw
                }
            }

            val latestTd = listErrorFiles("td_").firstOrNull()?.readText()?.trim()?.take(500).orEmpty()
            val delStages = File(rootDir, DELETE_STAGE_FILE).takeIf { it.isFile }
                ?.readLines()?.filter { it.isNotBlank() }?.takeLast(6)?.joinToString("\n").orEmpty()
            val recent = breadcrumbsSnapshot().ifEmpty {
                File(rootDir, LEGACY_TRAIL).takeIf { it.isFile }?.readLines().orEmpty()
            }.filter { it.isNotBlank() }.takeLast(14).joinToString("\n")

            listOf(latestExit, crashSection, latestTd, delStages, recent)
                .filter { it.isNotBlank() }
                .joinToString("\n")
                .trim()
                .take(maxChars)
                .ifBlank { null }
        }
    }.getOrNull()

    /**
     * Explicitly clears all diagnostics data (called ONLY on explicit user Clear confirmation).
     */
    fun clearAll() {
        synchronized(stateLock) {
            recentRing.clear()
            pendingSegmentLines.clear()
            lastEventText = ""
            lastEventCount = 0
            screenDwellMs.clear()
        }
        lastExitSummaryLine = ""
        val task = {
            synchronized(ioLock) {
                runCatching {
                    rootDir.listFiles()?.forEach { child -> child.deleteRecursively() }
                }
                meta = DiagnosticsMeta(
                    lastKnownVersionName = appVersionNameProvider(),
                    lastKnownVersionCode = appVersionCodeProvider()
                )
                metaLoaded = true
                ensureDirs()
                saveMetaLocked()
            }
        }
        if (syncMode) safeIo(task) else runBg(task)
    }

    fun breadcrumbsSnapshot(): List<String> = synchronized(stateLock) { recentRing.toList() }

    fun currentMetaSnapshot(): DiagnosticsMeta = synchronized(ioLock) {
        loadMetaLocked()
        meta
    }

    fun currentStoragePressure(): StoragePressure = synchronized(ioLock) { refreshStoragePressureLocked(force = true) }

    fun enforceRetentionNow(): PruneReport = synchronized(ioLock) {
        ensureDirs()
        loadMetaLocked()
        val nowWall = clock.wallMs()
        val (advancedMeta, _) = DiagnosticsRetention.advanceDayAnchor(meta, nowWall, clock.elapsedMs())
        meta = advancedMeta
        saveMetaLocked()
        DiagnosticsRetention.enforce(rootDir, nowWall, meta.monotonicSeqDay, refreshStoragePressureLocked(force = true))
    }

    // --- Readers used by DiagnosticsExportBuilder ---

    fun listSegmentFiles(): List<File> = synchronized(ioLock) {
        File(rootDir, DiagnosticsRetention.DIR_SEGMENTS).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".log") }
            ?.sortedWith(compareBy<File> { DiagnosticsRetention.parseSegmentMeta(it.name)?.second ?: 0L }.thenBy { it.name })
            .orEmpty()
    }

    fun listCrashFiles(): List<File> = synchronized(ioLock) {
        File(rootDir, DiagnosticsRetention.DIR_CRASHES).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".txt") }
            ?.sortedByDescending { DiagnosticsRetention.parseTimestampFromPrefixedName(it.name, it.lastModified()) }
            .orEmpty()
    }

    fun listErrorFiles(prefix: String): List<File> = synchronized(ioLock) {
        File(rootDir, DiagnosticsRetention.DIR_ERRORS).listFiles()
            ?.filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".txt") }
            ?.sortedByDescending { DiagnosticsRetention.parseTimestampFromPrefixedName(it.name, it.lastModified()) }
            .orEmpty()
    }

    fun readAllExits(): List<ExitRecord> = synchronized(ioLock) {
        DiagnosticsRetention.readExits(File(File(rootDir, DiagnosticsRetention.DIR_EXITS), DiagnosticsRetention.FILE_EXITS_JSONL))
            .sortedByDescending { it.timestampMs }
    }

    fun readExitTrace(traceFileName: String): String = synchronized(ioLock) {
        if (traceFileName.isBlank()) return@synchronized ""
        runCatching {
            File(File(rootDir, DiagnosticsRetention.DIR_EXITS), traceFileName)
                .takeIf { it.isFile }?.readText().orEmpty().trim()
        }.getOrDefault("")
    }

    fun readDailyAggregates(): List<DailyAggregate> = synchronized(ioLock) {
        DiagnosticsRetention.readAggregates(
            File(File(rootDir, DiagnosticsRetention.DIR_AGGREGATES), DiagnosticsRetention.FILE_AGGREGATES_JSONL)
        ).sortedByDescending { it.dayKey }
    }

    fun readSessionSummaries(): List<SessionSummary> = synchronized(ioLock) {
        DiagnosticsRetention.readSessions(
            File(File(rootDir, DiagnosticsRetention.DIR_SESSIONS), DiagnosticsRetention.FILE_SESSIONS_JSONL)
        ).sortedByDescending { it.startWallMs }
    }

    fun readDurableDeleteStages(): List<String> = synchronized(ioLock) {
        runCatching {
            File(rootDir, DELETE_STAGE_FILE).takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }.orEmpty()
        }.getOrDefault(emptyList())
    }

    fun currentWriteFailCount(): Int = writeFailCount.get()

    fun clockWallMs(): Long = clock.wallMs()

    // --- Internal helpers ---

    private fun ensureDirs() {
        rootDir.mkdirs()
        File(rootDir, DiagnosticsRetention.DIR_SEGMENTS).mkdirs()
        File(rootDir, DiagnosticsRetention.DIR_CRASHES).mkdirs()
        File(rootDir, DiagnosticsRetention.DIR_ERRORS).mkdirs()
        File(rootDir, DiagnosticsRetention.DIR_EXITS).mkdirs()
        File(rootDir, DiagnosticsRetention.DIR_AGGREGATES).mkdirs()
        File(rootDir, DiagnosticsRetention.DIR_SESSIONS).mkdirs()
    }

    private fun loadMetaLocked() {
        if (metaLoaded) return
        val metaFile = File(rootDir, DiagnosticsRetention.FILE_META)
        meta = if (metaFile.isFile) {
            runCatching { json.decodeFromString<DiagnosticsMeta>(metaFile.readText()) }
                .getOrDefault(DiagnosticsMeta())
        } else {
            DiagnosticsMeta()
        }
        metaLoaded = true
    }

    private fun saveMetaLocked() {
        writeTextAtomic(File(rootDir, DiagnosticsRetention.FILE_META), json.encodeToString(meta))
    }

    private fun nextSequenceLocked(): Long {
        val next = meta.sequenceCounter + 1L
        meta = meta.copy(sequenceCounter = next)
        return next
    }

    private fun latestCrashTimestampLocked(): Long {
        val newest = File(rootDir, DiagnosticsRetention.DIR_CRASHES).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".txt") }
            ?.maxOfOrNull { DiagnosticsRetention.parseTimestampFromPrefixedName(it.name, it.lastModified()) }
        return newest ?: 0L
    }

    private fun refreshStoragePressureLocked(force: Boolean = false): StoragePressure {
        val now = clock.elapsedMs()
        if (!force && lastPressureCheckMs > 0L && (now - lastPressureCheckMs) < PRESSURE_CACHE_MS) {
            return cachedPressure
        }
        val (freeB, totalB) = freeSpaceProvider.querySpace(rootDir)
        cachedPressure = DiagnosticsRetention.evaluateStoragePressure(freeB, totalB)
        lastPressureCheckMs = now
        return cachedPressure
    }

    private fun drainPendingLines(): List<String> = synchronized(stateLock) {
        flushScheduled = false
        if (lastEventCount > 1 && lastEventText.isNotEmpty()) {
            val coalesced = formatEventLine(lastEventWallMs, "$lastEventText x$lastEventCount ${heapSummary()}")
            pushRingLocked(coalesced)
            pendingSegmentLines.add(coalesced)
            lastEventCount = 1
        }
        if (pendingSegmentLines.isEmpty()) return emptyList()
        val copy = ArrayList(pendingSegmentLines)
        pendingSegmentLines.clear()
        copy
    }

    private fun pushRingLocked(line: String) {
        if (recentRing.size >= MAX_MEMORY_RING) recentRing.removeFirst()
        recentRing.addLast(line)
    }

    private fun appendToRingAndSegmentLocked(line: String, forceFlush: Boolean) {
        synchronized(stateLock) {
            pushRingLocked(line)
            pendingSegmentLines.add(line)
        }
        if (forceFlush) {
            val lines = drainPendingLines()
            val pressure = refreshStoragePressureLocked()
            if (pressure != StoragePressure.CRITICAL_PAUSE_DETAILED && lines.isNotEmpty()) {
                val segFile = File(
                    File(rootDir, DiagnosticsRetention.DIR_SEGMENTS),
                    DiagnosticsRetention.segmentFileName(meta.lastDayKey.ifBlank { DiagnosticsRetention.formatDayKey(clock.wallMs()) }, meta.monotonicSeqDay)
                )
                appendLinesToFile(segFile, lines)
            }
            writeRecentTrailLocked()
        }
    }

    private fun writeRecentTrailLocked() {
        val text = synchronized(stateLock) { recentRing.joinToString("\n") }
        writeTextAtomic(File(rootDir, LEGACY_TRAIL), text)
    }

    private fun updateDailyAggregateLocked(wallMs: Long, transform: (DailyAggregate) -> DailyAggregate) {
        val dayKey = DiagnosticsRetention.formatDayKey(wallMs)
        val aggFile = File(File(rootDir, DiagnosticsRetention.DIR_AGGREGATES), DiagnosticsRetention.FILE_AGGREGATES_JSONL)
        val existing = DiagnosticsRetention.readAggregates(aggFile).associateBy { it.dayKey }.toMutableMap()
        val current = existing[dayKey] ?: DailyAggregate(dayKey = dayKey, seqDay = meta.monotonicSeqDay)
        existing[dayKey] = transform(current)
        val sorted = existing.values.sortedBy { it.dayKey }.takeLast(DiagnosticsRetention.AGGREGATE_MAX_DAYS)
        DiagnosticsRetention.writeLinesAtomic(aggFile, sorted.map { json.encodeToString(it) })
    }

    private fun upsertSessionSummaryLocked(summary: SessionSummary) {
        val sessFile = File(File(rootDir, DiagnosticsRetention.DIR_SESSIONS), DiagnosticsRetention.FILE_SESSIONS_JSONL)
        val existing = DiagnosticsRetention.readSessions(sessFile)
            .filterNot { it.sessionId == summary.sessionId }
            .toMutableList()
        existing.add(summary)
        val kept = existing.sortedBy { it.startWallMs }.takeLast(DiagnosticsRetention.SESSION_MAX_COUNT)
        DiagnosticsRetention.writeLinesAtomic(sessFile, kept.map { json.encodeToString(it) })
    }

    /**
     * Migrates any legacy beta.3 flat crash/error/exit files once into the tiered directories (sanitized).
     */
    private fun migrateLegacyFilesLocked(nowWall: Long) {
        val crashDir = File(rootDir, DiagnosticsRetention.DIR_CRASHES)
        val legacyCrashes = listOf("last_crash.txt", "last_crash.txt.1", "last_crash.txt.2")
        for ((idx, name) in legacyCrashes.withIndex()) {
            val f = File(rootDir, name)
            if (f.isFile) {
                val raw = runCatching { f.readText() }.getOrDefault("")
                if (raw.isNotBlank()) {
                    val sanitized = DiagnosticsRedactor.sanitizeStackTrace(raw, DiagnosticsRetention.CRASH_MAX_BYTES)
                    val ts = f.lastModified().takeIf { it > 1_000_000_000_000L } ?: (nowWall - (idx + 1) * 1000L)
                    val seq = nextSequenceLocked()
                    val dest = File(crashDir, "crash_${seq.toString().padStart(5, '0')}_$ts.txt")
                    writeTextAtomic(dest, "migrated_from=$name\n$sanitized")
                }
                runCatching { f.delete() }
            }
        }
        val legacyTd = File(rootDir, "last_td_error.txt")
        if (legacyTd.isFile) {
            val raw = runCatching { legacyTd.readText() }.getOrDefault("")
            if (raw.isNotBlank()) {
                val sanitized = DiagnosticsRedactor.sanitizeStackTrace(raw, DiagnosticsRetention.ERROR_MAX_BYTES)
                val ts = legacyTd.lastModified().takeIf { it > 1_000_000_000_000L } ?: nowWall
                val seq = nextSequenceLocked()
                val dest = File(File(rootDir, DiagnosticsRetention.DIR_ERRORS), "td_${seq.toString().padStart(5, '0')}_$ts.txt")
                writeTextAtomic(dest, "migrated_from=last_td_error.txt\n$sanitized")
            }
            runCatching { legacyTd.delete() }
        }
        listOf("at_crash", "last_exit_trace.txt").forEach { n ->
            File(rootDir, n).takeIf { it.isFile }?.let { runCatching { it.delete() } }
        }
    }

    /**
     * Captures up to 20 ApplicationExitInfo records on API 30+ (with complete loop read of <=8 KB trace),
     * deduplicates against history, and updates daily ANR/low-memory/native-crash counters.
     */
    private fun captureHistoricalExitsLocked(app: Context?, nowWall: Long): String {
        val sdk = sdkIntProvider()
        if (sdk < 30 || app == null) {
            meta = meta.copy(exitApiUnavailableNote = if (sdk < 30) "unavailable_api_$sdk" else "")
            return "exit=unavailable_api_$sdk"
        }
        val exitDir = File(rootDir, DiagnosticsRetention.DIR_EXITS)
        val exitFile = File(exitDir, DiagnosticsRetention.FILE_EXITS_JSONL)
        val existing = DiagnosticsRetention.readExits(exitFile).toMutableList()
        val seenKeys = existing.map { "${it.timestampMs}:${it.pid}:${it.reasonCode}" }.toHashSet()

        val manager = runCatching { app.getSystemService(ActivityManager::class.java) }.getOrNull()
        val reasons = runCatching {
            manager?.getHistoricalProcessExitReasons(app.packageName, 0, DiagnosticsRetention.EXIT_MAX_COUNT)
                ?.filter { it.processName == app.packageName }
                .orEmpty()
        }.getOrDefault(emptyList())

        var addedAnr = 0
        var addedLowMem = 0
        var addedNative = 0
        var addedTotal = 0

        for (info in reasons) {
            val key = "${info.timestamp}:${info.pid}:${info.reason}"
            if (key in seenKeys) continue
            seenKeys.add(key)

            val traceHead = readExitTraceHeadComplete(info, DiagnosticsRetention.EXIT_TRACE_MAX_BYTES)
            var traceFileName = ""
            if (traceHead.isNotBlank()) {
                val sanitizedTrace = DiagnosticsRedactor.sanitizeExitTrace(traceHead, DiagnosticsRetention.EXIT_TRACE_MAX_BYTES)
                traceFileName = "trace_${info.timestamp}_${info.pid}.txt"
                writeTextAtomic(File(exitDir, traceFileName), sanitizedTrace)
            }
            val desc = DiagnosticsRedactor.sanitizeLine(info.description.orEmpty(), 200).ifBlank { "none" }
            val record = ExitRecord(
                timestampMs = info.timestamp,
                pid = info.pid,
                reasonCode = info.reason,
                reasonName = formatExitReasonName(info.reason),
                status = info.status,
                pssKb = info.pss,
                rssKb = info.rss,
                description = desc,
                traceFile = traceFileName,
                traceBytes = traceHead.toByteArray(Charsets.UTF_8).size,
                recordedSeqDay = meta.monotonicSeqDay
            )
            existing.add(record)
            addedTotal++
            when (info.reason) {
                ApplicationExitInfo.REASON_ANR -> addedAnr++
                ApplicationExitInfo.REASON_LOW_MEMORY,
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> addedLowMem++
                ApplicationExitInfo.REASON_CRASH_NATIVE -> addedNative++
            }
        }

        val sorted = existing.sortedByDescending { it.timestampMs }.take(DiagnosticsRetention.EXIT_MAX_COUNT)
        DiagnosticsRetention.writeLinesAtomic(exitFile, sorted.map { json.encodeToString(it) })
        if (addedTotal > 0) {
            updateDailyAggregateLocked(nowWall) { agg ->
                agg.copy(
                    exitCount = agg.exitCount + addedTotal,
                    anrExitCount = agg.anrExitCount + addedAnr,
                    lowMemExitCount = agg.lowMemExitCount + addedLowMem,
                    nativeCrashExitCount = agg.nativeCrashExitCount + addedNative
                )
            }
        }

        val latest = sorted.firstOrNull() ?: return "exit=none"
        return "exit=${latest.reasonName}(${latest.reasonCode}) at=${latest.timestampMs} status=${latest.status} pssKB=${latest.pssKb} rssKB=${latest.rssKb} desc=${latest.description}" +
            if (latest.traceBytes > 0) " traceBytes=${latest.traceBytes}" else ""
    }

    /**
     * Reads `ApplicationExitInfo.traceInputStream` in a complete loop up to [maxBytes] (fixing
     * single-`read()` short-read truncation).
     */
    private fun readExitTraceHeadComplete(info: ApplicationExitInfo, maxBytes: Int): String = runCatching {
        info.traceInputStream?.use { stream ->
            val out = ByteArrayOutputStream(minOf(maxBytes, 4096))
            val buf = ByteArray(2048)
            var remaining = maxBytes
            while (remaining > 0) {
                val n = stream.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            out.toString(Charsets.UTF_8.name())
        }.orEmpty()
    }.getOrDefault("")

    fun formatOperationLine(s: OperationSummary): String = buildString {
        append("OP|ts=").append(s.endWallMs)
        append("|id=").append(s.opId)
        append("|type=").append(s.type.wire)
        append("|slot=").append(s.slotLabel)
        append("|src=").append(s.sourceKind.wire)
        append("|dst=").append(s.destKind.wire)
        append("|outcome=").append(s.outcome.wire)
        append("|dur_ms=").append(s.durationMs)
        append("|items=").append(s.itemCount)
        append("|ok=").append(s.successCount)
        append("|fail=").append(s.failCount)
        if (s.skipCount > 0) append("|skip=").append(s.skipCount)
        if (s.conflictCount > 0) append("|conflict=").append(s.conflictCount)
        val effectiveConfirmedBytes = when {
            s.confirmedBytes >= 0L -> s.confirmedBytes
            s.outcome == OpOutcome.OK && s.successCount > 0 -> s.totalBytes
            else -> 0L
        }
        append("|bytes=").append(s.totalBytes)
        if (effectiveConfirmedBytes != s.totalBytes || s.outcome != OpOutcome.OK) {
            append("|ok_bytes=").append(effectiveConfirmedBytes)
        }
        append("|size_bkt=").append(DiagnosticsBuckets.bytesBucket(s.totalBytes))
        if (s.outcome != OpOutcome.CANCEL) {
            append("|ips=").append(DiagnosticsBuckets.itemsPerSecString(s.successCount, s.durationMs))
            if (s.totalBytes > 0L) append("|mbps=").append(DiagnosticsBuckets.mbPerSecString(effectiveConfirmedBytes, s.durationMs))
        }
        if (s.retryCount > 0) append("|retry=").append(s.retryCount).append("|backoff_ms=").append(s.retryBackoffTotalMs)
        if (s.rateLimit429Count > 0) append("|rl429=").append(s.rateLimit429Count).append("|rl_wait_s=").append(s.rateLimitWaitTotalSec)
        if (s.timeoutCount > 0) append("|timeouts=").append(s.timeoutCount)
        if (s.errorClass.isNotBlank()) append("|err=").append(DiagnosticsRedactor.sanitizeLine(s.errorClass, 48))
        if (s.errorCode != 0) append("|err_code=").append(s.errorCode)
        if (s.failStage.isNotBlank()) append("|fail_stage=").append(DiagnosticsRedactor.sanitizeLine(s.failStage, 40))
        if (s.cancelStage.isNotBlank()) append("|cancel_stage=").append(DiagnosticsRedactor.sanitizeLine(s.cancelStage, 40)).append("|cancel_done=").append(s.cancelDoneCount)
        append("|net=").append(s.netAtStart).append("|metered=").append(s.meteredAtStart)
        append("|td=").append(s.tdConnAtStart).append("/").append(s.tdAuthAtStart)
        if (s.batteryStartPct >= 0) {
            append("|bat=").append(s.batteryStartPct)
            if (s.batteryEndPct >= 0) append("->").append(s.batteryEndPct)
            append(if (s.chargingAtStart) "chg" else "dis")
        }
        if (s.queueWaitingAtStart > 0) append("|q_wait=").append(s.queueWaitingAtStart)
        append("|par=").append(s.parallelism)
        append("|heap=").append(s.heapUsedMb).append('/').append(s.heapMaxMb).append("MB")

        if (s.stages.isNotEmpty()) {
            val st = s.stages.joinToString(",") {
                "${it.index}/${it.total}:${it.name}(ok=${it.ok},fail=${it.fail},${it.durationMs}ms)"
            }
            append("|stages=").append(st)
        }

        s.copyMove?.let { cm ->
            append("|cm_elig=").append(cm.eligibleCount).append('/').append(cm.ineligibleCount)
            if (cm.ineligibleReasons.isNotEmpty()) {
                val reasons = cm.ineligibleReasons.entries.joinToString(",") { "${it.key}:${it.value}" }
                append("|cm_inelig_reasons=").append(reasons)
            }
            append("|cm_batch=").append(cm.batchSize)
            append("|cm_win=").append(cm.windowCount)
            append("|cm_bar_max_ms=").append(cm.barrierWaitMaxMs)
            append("|cm_bar_sum_ms=").append(cm.barrierWaitSumMs)
            append("|cm_mode=").append(cm.execMode)
            append("|cm_workers=").append(cm.actualWorkers).append('/').append(cm.plannedWorkers)
            if (cm.confirmConcurrency > 0) append("|cm_confirm_par=").append(cm.confirmConcurrency)
            if (cm.channelCapacity > 0) append("|cm_ch_cap=").append(cm.channelCapacity)
            if (cm.channelTruncatedCount > 0) append("|cm_ch_trunc=").append(cm.channelTruncatedCount)
            if (cm.channelDropCount > 0) append("|cm_ch_drop=").append(cm.channelDropCount)
            if (cm.criticalSpillCount > 0) append("|cm_crit_spill=").append(cm.criticalSpillCount)
            if (cm.captionTruncatedCount > 0) append("|cm_cap_trunc=").append(cm.captionTruncatedCount)
            if (cm.duplicateSkipCount > 0 || cm.duplicateBehaviour != "none") {
                append("|cm_dup=").append(cm.duplicateSkipCount).append(':').append(cm.duplicateBehaviour)
            }
            if (cm.largeFileCount > 0) append("|cm_large=").append(cm.largeFileCount)
            if (cm.splitFileCount > 0) append("|cm_split=").append(cm.splitFileCount)
            if (cm.resumed) append("|cm_resumed=true")
            if (cm.phaseMs.isNotEmpty()) {
                val pm = cm.phaseMs.entries.joinToString(",") { "${it.key}:${it.value}ms" }
                append("|cm_phases=").append(pm)
            }
            if (cm.gateTier.isNotBlank()) append("|gate_tier=").append(cm.gateTier)
            if (cm.gateRateIps > 0.0) append("|gate_ips=").append(String.format(java.util.Locale.US, "%.2f", cm.gateRateIps))
            if (cm.gatePeakConc > 0) append("|gate_peak_conc=").append(cm.gatePeakConc)
            if (cm.floodServerSec > 0) append("|flood_srv_s=").append(cm.floodServerSec)
            if (cm.floodUntilMs > 0L) append("|flood_until_ms=").append(cm.floodUntilMs)
            if (cm.resumeRateIps > 0.0) append("|resume_ips=").append(String.format(java.util.Locale.US, "%.2f", cm.resumeRateIps))
            if (cm.itemsBeforeFlood > 0) append("|items_pre_flood=").append(cm.itemsBeforeFlood)
            if (cm.countdownSource.isNotBlank()) append("|cd_src=").append(cm.countdownSource)
        }

        if (s.hashedNameTokens.isNotEmpty()) {
            append("|hn=").append(s.hashedNameTokens.take(5).joinToString(","))
        }
    }

    private fun formatEventLine(wallMs: Long, safeText: String): String = "EV|$wallMs|$safeText"

    private fun appendLinesToFile(file: File, lines: List<String>) {
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { fos ->
            val sb = StringBuilder(lines.size * 96)
            for (line in lines) {
                sb.append(line).append('\n')
            }
            fos.write(sb.toString().toByteArray(Charsets.UTF_8))
            fos.flush()
        }
    }

    private fun writeTextAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.writeText(content)
            tmp.delete()
        }
    }

    private fun heapSummary(): String {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        return "heap=${usedMb}/${maxMb}MB"
    }

    private fun formatIsoUtc(wallMs: Long): String {
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        return sdf.format(java.util.Date(wallMs.coerceAtLeast(0L)))
    }

    private fun formatExitReasonName(reason: Int): String = when (reason) {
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
}
