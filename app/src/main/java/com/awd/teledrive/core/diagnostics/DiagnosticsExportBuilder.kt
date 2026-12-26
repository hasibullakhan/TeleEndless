package com.awd.teledrive.core.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import com.awd.teledrive.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Generates the single plain-text diagnostics `.txt` report and live preview metadata (Sections 8 & 10).
 *
 * Guarantees:
 * - Awaits startup ApplicationExitInfo capture barrier (<=1.5 s) before reading.
 * - Never includes raw filenames; strips HMAC tokens (`|hn=...`) unless `FilenameMode.HASHED` is chosen.
 * - Keeps Standard 14-day exports <=1.5 MB and Full exports <=5.0 MB by trimming oldest non-op timeline
 *   events first so crashes, exits, operations, aggregates, sessions, and privacy manifest remain intact.
 * - Tolerates corrupt or partially written segments and reports their count in the Privacy Manifest.
 */
object DiagnosticsExportBuilder {
    const val STANDARD_DAYS = 14
    const val STANDARD_TARGET_MAX_BYTES = 1_500_000
    const val FULL_HARD_MAX_BYTES = 5_000_000

    private val hashedNamesFieldRegex = Regex("""\|hn=[^|\r\n]*""")

    fun suggestFileName(
        versionName: String = BuildConfig.VERSION_NAME,
        nowWallMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val sdf = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
            this.timeZone = timeZone
        }
        val offsetMs = timeZone.getOffset(nowWallMs)
        val totalMin = offsetMs / 60_000
        val sign = if (totalMin >= 0) "+" else "-"
        val absMin = kotlin.math.abs(totalMin)
        val tzTag = String.format(Locale.US, "UTC%s%02d%02d", sign, absMin / 60, absMin % 60)
        val safeVer = versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "teleendless-diagnostics-${sdf.format(Date(nowWallMs))}-$tzTag-v$safeVer.txt"
    }

    internal fun formatUpgradedFrom(
        upgradedFromVersion: String,
        firstInstallTimeMs: Long,
        lastUpdateTimeMs: Long
    ): String = when {
        upgradedFromVersion.isNotBlank() -> upgradedFromVersion
        firstInstallTimeMs > 0L && lastUpdateTimeMs > firstInstallTimeMs + 60_000L -> "pre_diag_upgrade"
        else -> "fresh_install"
    }

    fun captureLiveSnapshot(context: Context, store: DiagnosticsStore): DeviceLiveSnapshot {
        val app = context.applicationContext
        val meta = store.currentMetaSnapshot()
        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                app.packageManager.getPackageInfo(app.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                app.packageManager.getPackageInfo(app.packageName, 0)
            }
        }.getOrNull()

        val rt = Runtime.getRuntime()
        val heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val heapTotalMb = rt.totalMemory() / (1024L * 1024L)
        val heapMaxMb = rt.maxMemory() / (1024L * 1024L)

        val memInfo = ActivityManager.MemoryInfo()
        val am = runCatching { app.getSystemService(ActivityManager::class.java) }.getOrNull()
        runCatching { am?.getMemoryInfo(memInfo) }
        val ramTotalMb = memInfo.totalMem / (1024L * 1024L)
        val ramAvailMb = memInfo.availMem / (1024L * 1024L)

        val (freeStorage, totalStorage) = runCatching {
            val stat = StatFs(app.filesDir.absolutePath)
            stat.availableBytes to stat.totalBytes
        }.getOrDefault(-1L to -1L)

        val cacheBytes = runCatching { DiagnosticsRetention.dirSizeBytes(app.cacheDir) }.getOrDefault(0L)
        val dbDir = runCatching { app.getDatabasePath("teledrive.db").parentFile }.getOrNull()
        val dbBytes = if (dbDir != null && dbDir.exists()) DiagnosticsRetention.dirSizeBytes(dbDir) else 0L
        val tdDir = File(app.filesDir, "tdlib")
        val tdBytes = if (tdDir.exists()) DiagnosticsRetention.dirSizeBytes(tdDir) else 0L
        val diagBytes = DiagnosticsRetention.dirSizeBytes(store.rootDir)

        val batIntent = runCatching { app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val batLevel = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val batScale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batStatus = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val batPct = if (batLevel >= 0 && batScale > 0) (batLevel * 100 / batScale).coerceIn(0, 100) else -1
        val batCharging = batStatus == BatteryManager.BATTERY_STATUS_CHARGING || batStatus == BatteryManager.BATTERY_STATUS_FULL

        val pm = runCatching { app.getSystemService(PowerManager::class.java) }.getOrNull()
        val powerSave = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        val thermal = if (Build.VERSION.SDK_INT >= 29) {
            when (runCatching { pm?.currentThermalStatus }.getOrNull()) {
                PowerManager.THERMAL_STATUS_NONE -> "none"
                PowerManager.THERMAL_STATUS_LIGHT -> "light"
                PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
                PowerManager.THERMAL_STATUS_SEVERE -> "severe"
                PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
                PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
                else -> "unknown"
            }
        } else {
            "unavailable_api_${Build.VERSION.SDK_INT}"
        }

        return DeviceLiveSnapshot(
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            buildType = if (BuildConfig.DEBUG) "debug" else "release",
            firstInstallTimeMs = pkgInfo?.firstInstallTime ?: 0L,
            lastUpdateTimeMs = pkgInfo?.lastUpdateTime ?: 0L,
            upgradedFromVersion = meta.upgradedFromVersion,
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            apiLevel = Build.VERSION.SDK_INT,
            locale = Locale.getDefault().toLanguageTag(),
            timezone = TimeZone.getDefault().id,
            heapUsedMb = heapUsedMb,
            heapTotalMb = heapTotalMb,
            heapMaxMb = heapMaxMb,
            ramTotalMb = ramTotalMb,
            ramAvailableMb = ramAvailMb,
            ramLowMemory = memInfo.lowMemory,
            freeStorageBytes = freeStorage,
            totalStorageBytes = totalStorage,
            cacheBytes = cacheBytes,
            databaseBytes = dbBytes,
            tdlibFilesBytes = tdBytes,
            diagnosticsDirBytes = diagBytes,
            batteryPct = batPct,
            batteryCharging = batCharging,
            powerSaveMode = powerSave,
            thermalStatus = thermal,
            networkTransport = store.currentNetTransport,
            networkMetered = store.currentNetMetered,
            tdConnectionState = store.currentTdConn,
            tdAuthState = store.currentTdAuth,
            activeSlotLabel = store.activeSlotLabel,
            storagePressure = DiagnosticsRetention.evaluateStoragePressure(freeStorage, totalStorage)
        )
    }

    fun buildPreview(
        store: DiagnosticsStore,
        scope: ExportScope,
        filenameMode: FilenameMode,
        versionName: String = BuildConfig.VERSION_NAME
    ): DiagnosticsPreviewInfo {
        store.awaitExitCapture(1_500L)
        store.flushPendingNow()
        val nowWall = store.clockWallMs()
        val parsed = readScopedSegments(store, scope, nowWall)
        val crashes = store.listCrashFiles()
        val exits = store.readAllExits()
        val tdErrs = store.listErrorFiles("td_")
        val nfErrs = store.listErrorFiles("nf_")
        val aggs = store.readDailyAggregates()
        val sessions = store.readSessionSummaries()

        val crashExitTs = (crashes.map { DiagnosticsRetention.parseTimestampFromPrefixedName(it.name, it.lastModified()) } +
            exits.map { it.timestampMs }).filter { it > 0L }
        val crashExitRange = if (crashExitTs.isEmpty()) {
            "none"
        } else {
            "${DiagnosticsRetention.formatDayKey(crashExitTs.min())} .. ${DiagnosticsRetention.formatDayKey(crashExitTs.max())}"
        }

        val rawEstimate = parsed.totalRawBytes +
            crashes.sumOf { it.length() } +
            tdErrs.sumOf { it.length() } +
            nfErrs.sumOf { it.length() } +
            exits.size * 600L +
            aggs.size * 220L +
            sessions.size * 180L +
            4_096L
        val maxCap = if (scope == ExportScope.STANDARD_14D) STANDARD_TARGET_MAX_BYTES.toLong() else FULL_HARD_MAX_BYTES.toLong()
        val estimatedBytes = rawEstimate.coerceAtMost(maxCap)

        val fnSummary = when (filenameMode) {
            FilenameMode.EXCLUDED -> "Filenames & folder names: EXCLUDED."
            FilenameMode.HASHED -> "Filenames: HASHED (10-char per-install HMAC; key never exported)."
        }

        return DiagnosticsPreviewInfo(
            fileName = suggestFileName(versionName, nowWall),
            scope = scope,
            filenameMode = filenameMode,
            detailedDateFrom = parsed.minDayKey.ifBlank { "none" },
            detailedDateTo = parsed.maxDayKey.ifBlank { "none" },
            crashExitDateRange = crashExitRange,
            estimatedSizeBytes = estimatedBytes,
            operationCount = parsed.operations.size,
            timelineEventCount = parsed.events.size,
            crashCount = crashes.size,
            exitCount = exits.size,
            tdErrorCount = tdErrs.size,
            nonFatalErrorCount = nfErrs.size,
            aggregateDayCount = aggs.size,
            sessionCount = sessions.size,
            storageDirBytes = DiagnosticsRetention.dirSizeBytes(store.rootDir),
            corruptSegmentsNoted = parsed.corruptSegments,
            privacySummaryPlain = "Includes: app/device stats, crash & exit traces (sanitized), operation metrics, timelines, daily summaries. " +
                "Never includes: passwords, OTPs, tokens, vault keys, phone numbers, usernames, chat titles, captions, search queries, or file paths. $fnSummary"
        )
    }

    fun buildExportText(
        store: DiagnosticsStore,
        scope: ExportScope,
        filenameMode: FilenameMode,
        snapshot: DeviceLiveSnapshot,
        fileName: String = suggestFileName(snapshot.versionName, store.clockWallMs())
    ): String {
        store.awaitExitCapture(1_500L)
        store.flushPendingNow()
        val nowWall = store.clockWallMs()
        val meta = store.currentMetaSnapshot()
        val parsed = readScopedSegments(store, scope, nowWall)
        val crashes = store.listCrashFiles()
        val tdErrs = store.listErrorFiles("td_")
        val nfErrs = store.listErrorFiles("nf_")
        val exits = store.readAllExits()
        val aggs = store.readDailyAggregates()
        val sessions = store.readSessionSummaries()
        val deleteStages = store.readDurableDeleteStages()

        val completeness = computeCompleteness(
            hasOps = parsed.operations.isNotEmpty(),
            hasEvents = parsed.events.isNotEmpty() || store.breadcrumbsSnapshot().isNotEmpty(),
            hasCrashes = crashes.isNotEmpty(),
            hasExits = exits.isNotEmpty(),
            corruptSegments = parsed.corruptSegments,
            storagePressure = snapshot.storagePressure
        )

        val opsRendered = parsed.operations.map { line ->
            if (filenameMode == FilenameMode.EXCLUDED) {
                line.replace(hashedNamesFieldRegex, "")
            } else {
                line
            }
        }
        val eventsSource = parsed.events.ifEmpty { store.breadcrumbsSnapshot() }

        // Build non-trimmable sections first so we know exact remaining budget for timeline events
        val headerAndMeta = buildSection1And2(
            fileName = fileName,
            nowWall = nowWall,
            scope = scope,
            filenameMode = filenameMode,
            completeness = completeness,
            snapshot = snapshot,
            store = store,
            meta = meta,
            crashes = crashes,
            exits = exits,
            opsCount = opsRendered.size,
            failedOpsCount = opsRendered.count { it.contains("|outcome=fail") || it.contains("|outcome=partial") },
            cancelledOpsCount = opsRendered.count { it.contains("|outcome=cancel") },
            corruptSegments = parsed.corruptSegments,
            detailedRange = "${parsed.minDayKey.ifBlank { "none" }}..${parsed.maxDayKey.ifBlank { "none" }}"
        )
        val section3 = buildSection3ExitsAndErrors(store, meta, exits, crashes, tdErrs, nfErrs)
        val section5 = buildSection5AggregatesAndSessions(aggs, sessions)
        val section6 = buildSection6PrivacyManifest(
            scope = scope,
            filenameMode = filenameMode,
            corruptSegments = parsed.corruptSegments,
            meta = meta
        )

        val maxCap = if (scope == ExportScope.STANDARD_14D) STANDARD_TARGET_MAX_BYTES else FULL_HARD_MAX_BYTES
        val fixedOverhead = headerAndMeta.length + section3.length + section5.length + section6.length + 2_048
        val opsBlock = buildString {
            appendLine("=== 4A. OPERATION LEDGER (${opsRendered.size}) ===")
            if (opsRendered.isEmpty()) {
                appendLine("(none)")
            } else {
                for (op in opsRendered) appendLine(op)
            }
            appendLine()
            appendLine("=== 4C. DURABLE DELETE STAGES (${deleteStages.size}) ===")
            if (deleteStages.isEmpty()) {
                appendLine("(none)")
            } else {
                for (st in deleteStages) appendLine(st)
            }
            appendLine()
        }

        val remainingForTimeline = (maxCap - fixedOverhead - opsBlock.length).coerceAtLeast(8_192)
        val trimmedEvents = trimTimelineToBudget(eventsSource, remainingForTimeline)
        val section4 = buildString {
            append(opsBlock)
            appendLine("=== 4B. EVENT TIMELINE (${trimmedEvents.kept.size}/${eventsSource.size}) ===")
            if (trimmedEvents.omittedCount > 0) {
                appendLine("[trimmed ${trimmedEvents.omittedCount} oldest timeline events to fit ${scope.wire} size target]")
            }
            if (trimmedEvents.kept.isEmpty()) {
                appendLine("(none)")
            } else {
                for (ev in trimmedEvents.kept) appendLine(ev)
            }
            appendLine()
        }

        return buildString(minOf(maxCap, headerAndMeta.length + section3.length + section4.length + section5.length + section6.length + 256)) {
            append(headerAndMeta)
            append(section3)
            append(section4)
            append(section5)
            append(section6)
        }
    }

    private data class ScopedSegmentData(
        val operations: List<String>,
        val events: List<String>,
        val minDayKey: String,
        val maxDayKey: String,
        val corruptSegments: Int,
        val totalRawBytes: Long
    )

    private fun readScopedSegments(store: DiagnosticsStore, scope: ExportScope, nowWallMs: Long): ScopedSegmentData {
        val allSegs = store.listSegmentFiles()
        val meta = store.currentMetaSnapshot()
        val todayEpochDay = nowWallMs / DiagnosticsRetention.DAY_MS
        val maxDays = if (scope == ExportScope.STANDARD_14D) STANDARD_DAYS else DiagnosticsRetention.DETAILED_MAX_DAYS

        val ops = ArrayList<String>()
        val events = ArrayList<String>()
        var minDay = ""
        var maxDay = ""
        var corrupt = 0
        var rawBytes = 0L

        for (seg in allSegs) {
            val parsedName = DiagnosticsRetention.parseSegmentMeta(seg.name)
            if (parsedName == null) {
                corrupt++
                continue
            }
            val (dayKey, seqDay) = parsedName
            val wallAge = DiagnosticsRetention.parseDayKeyEpochDays(dayKey)?.let { todayEpochDay - it }
            val seqAge = if (seqDay > 0L && meta.monotonicSeqDay >= seqDay) meta.monotonicSeqDay - seqDay else 0L
            val inWindow = (wallAge == null || wallAge in -2L until maxDays.toLong()) && seqAge < maxDays
            if (!inWindow) continue

            val readOk = runCatching {
                val text = seg.readText(Charsets.UTF_8)
                // Detect binary corruption / NUL bytes
                if (text.indexOf('\u0000') >= 0) {
                    corrupt++
                } else {
                    rawBytes += seg.length()
                    if (minDay.isEmpty() || dayKey < minDay) minDay = dayKey
                    if (maxDay.isEmpty() || dayKey > maxDay) maxDay = dayKey
                    text.lineSequence().forEach { line ->
                        val t = line.trim()
                        when {
                            t.isEmpty() -> Unit
                            t.startsWith("OP|") -> ops.add(t)
                            t.startsWith("EV|") -> events.add(t)
                            else -> events.add("EV|0|${DiagnosticsRedactor.sanitizeLine(t)}")
                        }
                    }
                }
            }.isSuccess
            if (!readOk) corrupt++
        }

        return ScopedSegmentData(
            operations = ops,
            events = events,
            minDayKey = minDay,
            maxDayKey = maxDay,
            corruptSegments = corrupt,
            totalRawBytes = rawBytes
        )
    }

    private fun computeCompleteness(
        hasOps: Boolean,
        hasEvents: Boolean,
        hasCrashes: Boolean,
        hasExits: Boolean,
        corruptSegments: Int,
        storagePressure: StoragePressure
    ): String = when {
        corruptSegments > 0 || storagePressure == StoragePressure.CRITICAL_PAUSE_DETAILED -> "partial"
        hasOps && hasEvents -> "complete"
        hasExits && !hasOps && !hasEvents -> "exit_only"
        hasEvents && !hasOps && !hasCrashes -> "breadcrumb_only"
        else -> "complete"
    }

    private fun buildSection1And2(
        fileName: String,
        nowWall: Long,
        scope: ExportScope,
        filenameMode: FilenameMode,
        completeness: String,
        snapshot: DeviceLiveSnapshot,
        store: DiagnosticsStore,
        meta: DiagnosticsMeta,
        crashes: List<File>,
        exits: List<ExitRecord>,
        opsCount: Int,
        failedOpsCount: Int,
        cancelledOpsCount: Int,
        corruptSegments: Int,
        detailedRange: String
    ): String = buildString {
        appendLine("========================================================================")
        appendLine("TELEENDLESS DIAGNOSTICS BLACK BOX REPORT")
        appendLine("========================================================================")
        appendLine("=== 1. SUMMARY & VERDICT ===")
        appendLine("file_name=$fileName")
        val localTimeStr = runCatching {
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US).format(java.util.Date(nowWall))
        }.getOrElse { formatIsoUtc(nowWall) }
        appendLine("generated_utc=${formatIsoUtc(nowWall)} generated_local=$localTimeStr generated_ms=$nowWall")
        appendLine("schema_version=${DiagnosticsSchema.SCHEMA_VERSION} redaction_version=${DiagnosticsSchema.REDACTION_VERSION}")
        appendLine("export_scope=${scope.wire} filename_mode=${filenameMode.wire} completeness=$completeness")
        appendLine("detailed_date_range=$detailedRange ops_in_scope=$opsCount failed_or_partial=$failedOpsCount cancelled=$cancelledOpsCount")
        appendLine("crashes_stored=${crashes.size} exits_stored=${exits.size} corrupt_segments=$corruptSegments diag_write_fails=${store.currentWriteFailCount()}")
        val latestAbnormalExit = exits.firstOrNull {
            it.reasonName in setOf("ANR", "CRASH", "CRASH_NATIVE", "LOW_MEMORY", "EXCESSIVE_RESOURCE", "INIT_FAILURE")
        }
        appendLine(
            "verdict_latest_abnormal_exit=" + if (latestAbnormalExit != null) {
                "${latestAbnormalExit.reasonName}(${latestAbnormalExit.reasonCode}) at=${formatIsoUtc(latestAbnormalExit.timestampMs)} pssKB=${latestAbnormalExit.pssKb} desc=${latestAbnormalExit.description}"
            } else {
                "none"
            }
        )
        if (meta.crashRepeatCounts.isNotEmpty()) {
            val topFp = meta.crashRepeatCounts.entries.maxByOrNull { it.value }
            appendLine("verdict_top_crash_fingerprint=${topFp?.key} repeat_count=${topFp?.value}")
        }
        appendLine("verdict_storage_pressure=${snapshot.storagePressure.wire} td_channel_drops=${store.tdFileDropCount} td_critical_spills=${store.tdCriticalSpillCount} td_emit_misses=${store.tdEmitMissCount}")
        appendLine()

        appendLine("=== 2. APP, DEVICE & LIVE SNAPSHOT ===")
        val upgradedLabel = formatUpgradedFrom(
            upgradedFromVersion = snapshot.upgradedFromVersion,
            firstInstallTimeMs = snapshot.firstInstallTimeMs,
            lastUpdateTimeMs = snapshot.lastUpdateTimeMs
        )
        appendLine("app=v${snapshot.versionName} code=${snapshot.versionCode} build=${snapshot.buildType} upgraded_from=$upgradedLabel")
        appendLine("install_utc=${formatIsoUtc(snapshot.firstInstallTimeMs)} update_utc=${formatIsoUtc(snapshot.lastUpdateTimeMs)}")
        appendLine("device=${snapshot.manufacturer} ${snapshot.model} android=${snapshot.androidRelease} api=${snapshot.apiLevel}")
        appendLine("locale=${snapshot.locale} tz=${snapshot.timezone}")
        appendLine("heap_mb=used:${snapshot.heapUsedMb}/total:${snapshot.heapTotalMb}/max:${snapshot.heapMaxMb}")
        appendLine("ram_mb=avail:${snapshot.ramAvailableMb}/total:${snapshot.ramTotalMb} low_mem=${snapshot.ramLowMemory}")
        appendLine("storage_internal=free:${formatMb(snapshot.freeStorageBytes)}/total:${formatMb(snapshot.totalStorageBytes)} bucket=${DiagnosticsBuckets.storageFreeBucket(snapshot.freeStorageBytes)} pressure=${snapshot.storagePressure.wire}")
        appendLine("storage_app=cache:${formatMb(snapshot.cacheBytes)} db:${formatMb(snapshot.databaseBytes)} tdlib:${formatMb(snapshot.tdlibFilesBytes)} diag_dir:${snapshot.diagnosticsDirBytes}B")
        appendLine("power=battery:${snapshot.batteryPct}% charging=${snapshot.batteryCharging} power_save=${snapshot.powerSaveMode} thermal=${snapshot.thermalStatus}")
        appendLine("live_state=slot:${snapshot.activeSlotLabel} net:${snapshot.networkTransport} metered=${snapshot.networkMetered} td_conn:${snapshot.tdConnectionState} td_auth:${snapshot.tdAuthState}")
        appendLine("td_channels=file_cap:${store.tdFileInboxCapacity} file_drops:${store.tdFileDropCount} crit_cap:${store.tdCriticalInboxCapacity} crit_spills:${store.tdCriticalSpillCount} emit_misses:${store.tdEmitMissCount}")
        appendLine()
    }

    private fun buildSection3ExitsAndErrors(
        store: DiagnosticsStore,
        meta: DiagnosticsMeta,
        exits: List<ExitRecord>,
        crashes: List<File>,
        tdErrs: List<File>,
        nfErrs: List<File>
    ): String = buildString {
        appendLine("=== 3A. PROCESS EXIT HISTORY (${exits.size}) ===")
        if (meta.exitApiUnavailableNote.isNotBlank()) {
            appendLine("note=${meta.exitApiUnavailableNote} (ApplicationExitInfo requires Android 11 / API 30+)")
        }
        val anrCount = exits.count { it.reasonName == "ANR" }
        val lowMemCount = exits.count { it.reasonName == "LOW_MEMORY" || it.reasonName == "EXCESSIVE_RESOURCE" }
        val nativeCount = exits.count { it.reasonName == "CRASH_NATIVE" }
        appendLine("exit_counts=total:${exits.size} anr:$anrCount low_mem:$lowMemCount native_crash:$nativeCount")
        if (exits.isEmpty()) {
            appendLine("(none)")
        } else {
            for ((idx, ex) in exits.withIndex()) {
                appendLine("[exit #${idx + 1}] utc=${formatIsoUtc(ex.timestampMs)} pid=${ex.pid} reason=${ex.reasonName}(${ex.reasonCode}) status=${ex.status} pssKB=${ex.pssKb} rssKB=${ex.rssKb} desc=${ex.description} traceBytes=${ex.traceBytes}")
                if (ex.traceFile.isNotBlank()) {
                    val trace = store.readExitTrace(ex.traceFile)
                    if (trace.isNotBlank()) {
                        appendLine("--- exit trace head #${idx + 1} ---")
                        appendLine(trace)
                        appendLine("--- end exit trace #${idx + 1} ---")
                    }
                }
            }
        }
        appendLine()

        appendLine("=== 3B. UNCAUGHT CRASH REPORTS (${crashes.size}) ===")
        if (crashes.isEmpty()) {
            appendLine("(none)")
        } else {
            for ((idx, cf) in crashes.withIndex()) {
                appendLine("--- crash #${idx + 1} (${cf.name}) ---")
                appendLine(runCatching { cf.readText().trim() }.getOrDefault("[unreadable crash file]"))
                appendLine()
            }
        }

        appendLine("=== 3C. TDLIB CALLBACK ERRORS (${tdErrs.size}) ===")
        if (tdErrs.isEmpty()) {
            appendLine("(none)")
        } else {
            for ((idx, ef) in tdErrs.withIndex()) {
                appendLine("--- td_error #${idx + 1} (${ef.name}) ---")
                appendLine(runCatching { ef.readText().trim() }.getOrDefault("[unreadable error file]"))
                appendLine()
            }
        }

        appendLine("=== 3D. NON-FATAL ERRORS (${nfErrs.size}) ===")
        if (nfErrs.isEmpty()) {
            appendLine("(none)")
        } else {
            for ((idx, ef) in nfErrs.withIndex()) {
                appendLine("--- non_fatal #${idx + 1} (${ef.name}) ---")
                appendLine(runCatching { ef.readText().trim() }.getOrDefault("[unreadable error file]"))
                appendLine()
            }
        }
    }

    private fun buildSection5AggregatesAndSessions(
        aggs: List<DailyAggregate>,
        sessions: List<SessionSummary>
    ): String = buildString {
        appendLine("=== 5A. DAILY AGGREGATES (${aggs.size} days, up to 180d) ===")
        if (aggs.isEmpty()) {
            appendLine("(none)")
        } else {
            for (d in aggs) {
                val ops = d.opCounts.entries.joinToString(",") { "${it.key}:${it.value}" }.ifBlank { "none" }
                val cmDur = d.copyMoveDurBuckets.entries.joinToString(",") { "${it.key}:${it.value}" }.ifBlank { "none" }
                val errs = d.errorClasses.entries.joinToString(",") { "${it.key}:${it.value}" }.ifBlank { "none" }
                val nets = d.netOpCounts.entries.joinToString(",") { "${it.key}:${it.value}" }.ifBlank { "none" }
                val vers = d.versionsSeen.joinToString(",").ifBlank { "unknown" }
                appendLine(
                    "DAY|${d.dayKey}|ops=[$ops]|ok=${d.okCount}|fail=${d.failCount}|cancel=${d.cancelCount}" +
                        "|items=${d.itemCountTotal}|bytes_bkt=${DiagnosticsBuckets.bytesBucket(d.bytesTotal)}" +
                        "|cm_dur=[$cmDur]|errs=[$errs]|crashes=${d.crashCount}|exits=${d.exitCount}(anr=${d.anrExitCount},lm=${d.lowMemExitCount},nat=${d.nativeCrashExitCount})" +
                        "|net=[$nets]|td_reconn=${d.tdReconnectCount}|offline_s=${d.offlineTotalSec}" +
                        "|min_free=${DiagnosticsBuckets.storageFreeBucket(d.minFreeStorageBytes)}|heap_press=${d.heapPressureCount}" +
                        "|diag_wfail=${d.diagWriteFailCount}|sessions=${d.sessionCount}|fg_bkt=${DiagnosticsBuckets.foregroundBucketSec(d.foregroundTotalSec)}|vers=[$vers]"
                )
            }
        }
        appendLine()

        appendLine("=== 5B. SESSION SUMMARIES (${sessions.size}, last 50) ===")
        if (sessions.isEmpty()) {
            appendLine("(none)")
        } else {
            for (s in sessions) {
                val dwell = s.screenDwellSec.entries.joinToString(",") { "${it.key}:${it.value}s" }.ifBlank { "none" }
                appendLine(
                    "SESS|${s.sessionId}|start=${formatIsoUtc(s.startWallMs)}|dur_s=${s.durationSec}|fg_s=${s.foregroundSec}" +
                        "|ver=${s.appVersion}(${s.versionCode})|slot=${s.slotLabel}|ops=${s.opCount}|errs=${s.errorCount}" +
                        "|cold_ff_ms=${s.coldStartFirstFrameMs}|last_act=${s.lastAction}|dwell=[$dwell]"
                )
            }
        }
        appendLine()
    }

    private fun buildSection6PrivacyManifest(
        scope: ExportScope,
        filenameMode: FilenameMode,
        corruptSegments: Int,
        meta: DiagnosticsMeta
    ): String = buildString {
        appendLine("=== 6. PRIVACY MANIFEST ===")
        appendLine("schema_version=${DiagnosticsSchema.SCHEMA_VERSION}")
        appendLine("redaction_version=${DiagnosticsSchema.REDACTION_VERSION}")
        appendLine("export_scope=${scope.wire}")
        appendLine("filename_mode=${filenameMode.wire}")
        appendLine("hmac_key_exported=false")
        appendLine("corrupt_segments_noted=$corruptSegments")
        appendLine("last_feedback_sent_utc=${if (meta.lastFeedbackSentAtMs > 0L) formatIsoUtc(meta.lastFeedbackSentAtMs) else "never"}")
        appendLine("INCLUDED: app_version, build_type, device_model, android_version, locale, timezone, heap_ram_storage_metrics, battery_charging_thermal_state, network_transport_metered, tdlib_connection_auth_enums, anonymized_slot_labels(slot_1..N), sanitized_exit_traces_and_stack_traces, operation_counts_sizes_timings_stages_error_codes, copy_move_batch_window_worker_channel_telemetry, allowlisted_screen_names, daily_aggregates, session_summaries" +
            if (filenameMode == FilenameMode.HASHED) ", hashed_filename_tokens(per_install_hmac_10hex)" else "")
        appendLine("EXCLUDED: passwords, otps, telegram_api_id_hash, session_tokens, auth_headers, vault_keys_recovery_codes, phone_numbers, usernames, chat_titles, message_and_caption_content, search_queries, exact_file_paths" +
            if (filenameMode == FilenameMode.EXCLUDED) ", filenames_and_folder_names" else ", raw_filenames_and_folder_names")
        appendLine("========================================================================")
    }

    private data class TrimmedTimeline(val kept: List<String>, val omittedCount: Int)

    private fun trimTimelineToBudget(events: List<String>, maxChars: Int): TrimmedTimeline {
        var total = 0
        for (e in events) total += e.length + 1
        if (total <= maxChars) return TrimmedTimeline(events, 0)
        // Keep newest events that fit within budget
        val kept = ArrayDeque<String>()
        var used = 0
        for (i in events.indices.reversed()) {
            val line = events[i]
            val cost = line.length + 1
            if (used + cost > maxChars) break
            kept.addFirst(line)
            used += cost
        }
        return TrimmedTimeline(kept.toList(), (events.size - kept.size).coerceAtLeast(0))
    }

    private fun formatIsoUtc(wallMs: Long): String {
        if (wallMs <= 0L) return "unknown"
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return sdf.format(Date(wallMs))
    }

    private fun formatMb(bytes: Long): String {
        if (bytes < 0L) return "unknown"
        return String.format(Locale.US, "%.1fMB", bytes.toDouble() / (1024.0 * 1024.0))
    }
}
