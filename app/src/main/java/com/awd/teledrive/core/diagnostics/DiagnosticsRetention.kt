package com.awd.teledrive.core.diagnostics

import android.os.StatFs
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Clock abstraction enabling deterministic 35+ day and clock-skew retention unit tests.
 */
interface DiagnosticsClock {
    fun wallMs(): Long
    fun elapsedMs(): Long

    companion object {
        val SYSTEM = object : DiagnosticsClock {
            override fun wallMs(): Long = System.currentTimeMillis()
            override fun elapsedMs(): Long = try {
                android.os.SystemClock.elapsedRealtime()
            } catch (_: Throwable) {
                System.nanoTime() / 1_000_000L
            }
        }
    }
}

/**
 * Storage free-space abstraction enabling deterministic <500 MB / <5% / <100 MB pressure tests.
 */
interface FreeSpaceProvider {
    /** Returns Pair(availableBytes, totalBytes). Negative values indicate unknown. */
    fun querySpace(dir: File): Pair<Long, Long>

    companion object {
        val SYSTEM = object : FreeSpaceProvider {
            override fun querySpace(dir: File): Pair<Long, Long> = runCatching {
                val target = if (dir.exists()) dir else (dir.parentFile ?: dir)
                val stat = StatFs(target.absolutePath)
                stat.availableBytes to stat.totalBytes
            }.getOrDefault(-1L to -1L)
        }
    }
}

data class PruneReport(
    val deletedFiles: Int = 0,
    val freedBytes: Long = 0L,
    val finalDirBytes: Long = 0L,
    val detailedPoolBytes: Long = 0L,
    val pressure: StoragePressure = StoragePressure.NORMAL
)

/**
 * Enforces tiered diagnostics retention and the 5,000,000 B (5 MB) hard directory cap (Section 7).
 *
 * Pool ceilings:
 * - Detailed segments (`segments/`): max 30 days OR 3.5 MB (halved to 1.75 MB under storage pressure).
 * - Crashes (`crashes/`): last 5, max 90 days, <=48 KB each.
 * - TDLib & non-fatal errors (`errors/`): last 5 TDLib + last 5 non-fatal, max 90 days, <=32 KB each.
 * - Exits (`exits/`): last 20, max 90 days, trace head <=8 KB each.
 * - Daily aggregates (`aggregates/daily.jsonl`): 180 days.
 * - Session summaries (`sessions/sessions.jsonl`): last 50 or 90 days.
 * - Hard total directory cap: NEVER exceeds 5,000,000 B.
 * - Latest crash and latest exit are NEVER pruned until a newer one replaces them.
 */
object DiagnosticsRetention {
    const val HARD_DIR_CAP_BYTES = 5_000_000L
    const val DETAILED_CAP_NORMAL_BYTES = 3_500_000L
    const val DETAILED_CAP_PRESSURE_BYTES = 1_750_000L

    const val DETAILED_MAX_DAYS = 30
    const val CRASH_MAX_COUNT = 5
    const val CRASH_MAX_DAYS = 90
    const val CRASH_MAX_BYTES = 48_000

    const val ERROR_MAX_COUNT_PER_KIND = 5
    const val ERROR_MAX_DAYS = 90
    const val ERROR_MAX_BYTES = 32_000

    const val EXIT_MAX_COUNT = 20
    const val EXIT_MAX_DAYS = 90
    const val EXIT_TRACE_MAX_BYTES = 8 * 1024

    const val AGGREGATE_MAX_DAYS = 180
    const val SESSION_MAX_COUNT = 50
    const val SESSION_MAX_DAYS = 90

    const val PRESSURE_LOW_FREE_BYTES = 500L * 1024L * 1024L
    const val PRESSURE_CRITICAL_FREE_BYTES = 100L * 1024L * 1024L
    const val PRESSURE_LOW_FREE_PCT = 5L

    const val DAY_MS = 24L * 60L * 60L * 1000L

    const val DIR_SEGMENTS = "segments"
    const val DIR_CRASHES = "crashes"
    const val DIR_ERRORS = "errors"
    const val DIR_EXITS = "exits"
    const val DIR_AGGREGATES = "aggregates"
    const val DIR_SESSIONS = "sessions"
    const val FILE_META = "meta.json"
    const val FILE_EXITS_JSONL = "history.jsonl"
    const val FILE_AGGREGATES_JSONL = "daily.jsonl"
    const val FILE_SESSIONS_JSONL = "sessions.jsonl"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun evaluateStoragePressure(freeBytes: Long, totalBytes: Long): StoragePressure {
        if (freeBytes < 0L) return StoragePressure.NORMAL
        if (freeBytes < PRESSURE_CRITICAL_FREE_BYTES) return StoragePressure.CRITICAL_PAUSE_DETAILED
        val lowByPct = totalBytes > 0L && (freeBytes * 100L / totalBytes) < PRESSURE_LOW_FREE_PCT
        if (freeBytes < PRESSURE_LOW_FREE_BYTES || lowByPct) return StoragePressure.LOW_HALF
        return StoragePressure.NORMAL
    }

    fun activeDetailedCapBytes(pressure: StoragePressure): Long = when (pressure) {
        StoragePressure.NORMAL -> DETAILED_CAP_NORMAL_BYTES
        StoragePressure.LOW_HALF -> DETAILED_CAP_PRESSURE_BYTES
        StoragePressure.CRITICAL_PAUSE_DETAILED -> DETAILED_CAP_PRESSURE_BYTES
    }

    fun formatDayKey(wallMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return sdf.format(Date(wallMs.coerceAtLeast(0L)))
    }

    fun parseDayKeyEpochDays(dayKey: String): Long? = runCatching {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
        val d = sdf.parse(dayKey) ?: return null
        d.time / DAY_MS
    }.getOrNull()

    /**
     * Advances the monotonic day sequence in [meta] using both wall clock and monotonic elapsed time.
     * Prevents wall-clock rollbacks or jumps from making retention infinite (Section 7.1).
     */
    fun advanceDayAnchor(meta: DiagnosticsMeta, nowWallMs: Long, nowElapsedMs: Long): Pair<DiagnosticsMeta, Pair<String, Long>> {
        val dayKey = formatDayKey(nowWallMs)
        val prevSeq = meta.monotonicSeqDay.coerceAtLeast(1L)
        val elapsedDeltaDays = if (meta.lastElapsedMs > 0L && nowElapsedMs >= meta.lastElapsedMs) {
            (nowElapsedMs - meta.lastElapsedMs) / DAY_MS
        } else {
            0L
        }
        val wallDeltaDays = if (meta.lastWallMs > 0L && nowWallMs >= meta.lastWallMs) {
            ((nowWallMs - meta.lastWallMs) / DAY_MS).coerceAtMost(365L)
        } else {
            0L
        }
        val dayChanged = meta.lastDayKey.isNotEmpty() && meta.lastDayKey != dayKey
        val advanced = maxOf(elapsedDeltaDays, wallDeltaDays, if (dayChanged) 1L else 0L)
        val nextSeq = prevSeq + advanced
        val updated = meta.copy(
            lastWallMs = nowWallMs,
            lastElapsedMs = nowElapsedMs,
            monotonicSeqDay = nextSeq,
            lastDayKey = dayKey
        )
        return updated to (dayKey to nextSeq)
    }

    /**
     * Segment file name format: `<YYYY-MM-DD>_s<seqDay>.log`.
     * Embedding `seqDay` makes age checks immune to wall-clock rollback.
     */
    fun segmentFileName(dayKey: String, seqDay: Long): String = "${dayKey}_s${seqDay}.log"

    fun parseSegmentMeta(fileName: String): Pair<String, Long>? {
        if (!fileName.endsWith(".log")) return null
        val base = fileName.removeSuffix(".log")
        val idx = base.indexOf("_s")
        return if (idx > 0) {
            val day = base.substring(0, idx)
            val seq = base.substring(idx + 2).toLongOrNull() ?: 0L
            day to seq
        } else {
            base to 0L
        }
    }

    fun dirSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        dir.listFiles()?.forEach { total += dirSizeBytes(it) }
        return total
    }

    /**
     * Executes full tiered retention + hard 5 MB directory enforcement.
     * Pruning order (Section 7.1):
     * (a) detailed segments > 30 days (wall OR monotonic seq)
     * (b) oldest detailed segments until detailed pool <= cap
     * (c) crash / error / exit entries > 90 days or > count cap (protecting latest crash & latest exit)
     * (d) daily aggregates > 180 days & sessions > 50 or > 90 days
     * (e) global hard-cap sweep if total dir > 5,000,000 B (never deleting latest crash or latest exit)
     */
    fun enforce(
        rootDir: File,
        nowWallMs: Long,
        currentSeqDay: Long,
        pressure: StoragePressure
    ): PruneReport {
        if (!rootDir.exists()) return PruneReport(pressure = pressure)
        var deleted = 0
        var freed = 0L

        fun removeFile(f: File): Boolean {
            if (!f.exists()) return false
            val len = f.length()
            val ok = runCatching { f.delete() }.getOrDefault(false)
            if (ok) {
                deleted++
                freed += len
            }
            return ok
        }

        val todayEpochDay = nowWallMs / DAY_MS
        val segDir = File(rootDir, DIR_SEGMENTS)
        val detailedCap = activeDetailedCapBytes(pressure)

        // (a) Detailed segments older than 30 days (by wall date OR monotonic sequence OR corrupt name)
        val segFiles = segDir.listFiles()?.filter { it.isFile && it.name.endsWith(".log") }
            ?.sortedBy { it.name }
            ?.toMutableList() ?: mutableListOf()

        val segIter = segFiles.iterator()
        while (segIter.hasNext()) {
            val f = segIter.next()
            val parsed = parseSegmentMeta(f.name)
            if (parsed == null) {
                if (removeFile(f)) segIter.remove()
                continue
            }
            val (dayKey, seqDay) = parsed
            val wallAgeDays = parseDayKeyEpochDays(dayKey)?.let { todayEpochDay - it }
            val seqAgeDays = if (seqDay > 0L && currentSeqDay >= seqDay) currentSeqDay - seqDay else 0L
            val wallExpired = wallAgeDays != null && (wallAgeDays >= DETAILED_MAX_DAYS || wallAgeDays < -2L)
            val seqExpired = seqAgeDays >= DETAILED_MAX_DAYS
            if (wallExpired || seqExpired) {
                if (removeFile(f)) segIter.remove()
            }
        }

        // (b) Oldest detailed segments until detailed pool <= detailedCap
        segFiles.sortWith(compareBy<File> { parseSegmentMeta(it.name)?.second ?: 0L }.thenBy { it.name })
        var detailedBytes = segFiles.sumOf { it.length() }
        while (detailedBytes > detailedCap && segFiles.isNotEmpty()) {
            val oldest = segFiles.removeAt(0)
            val len = oldest.length()
            if (removeFile(oldest)) {
                detailedBytes -= len
            }
        }
        // If even a single active today segment exceeds detailedCap, tail-trim it atomically so cap holds
        if (detailedBytes > detailedCap && segFiles.size == 1) {
            val activeSeg = segFiles[0]
            val trimmedFreed = tailTrimFile(activeSeg, detailedCap)
            freed += trimmedFreed
            detailedBytes = activeSeg.length()
        }

        // (c) Crash reports: last 5, max 90 days; LATEST crash is never pruned
        val crashDir = File(rootDir, DIR_CRASHES)
        val crashFiles = crashDir.listFiles()?.filter { it.isFile && it.name.endsWith(".txt") }
            ?.sortedByDescending { parseTimestampFromPrefixedName(it.name, it.lastModified()) }
            ?.toMutableList() ?: mutableListOf()
        val latestCrash = crashFiles.firstOrNull()
        val crashCutoffMs = nowWallMs - CRASH_MAX_DAYS * DAY_MS
        for (i in crashFiles.indices.reversed()) {
            val f = crashFiles[i]
            if (f == latestCrash) continue
            val ts = parseTimestampFromPrefixedName(f.name, f.lastModified())
            val overCount = i >= CRASH_MAX_COUNT
            val expired = ts > 0L && ts < crashCutoffMs
            if (overCount || expired) {
                if (removeFile(f)) crashFiles.removeAt(i)
            }
        }

        // (c.2) TDLib & non-fatal errors: last 5 each, max 90 days
        val errDir = File(rootDir, DIR_ERRORS)
        val errCutoffMs = nowWallMs - ERROR_MAX_DAYS * DAY_MS
        for (prefix in listOf("td_", "nf_")) {
            val files = errDir.listFiles()?.filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".txt") }
                ?.sortedByDescending { parseTimestampFromPrefixedName(it.name, it.lastModified()) }
                ?: emptyList()
            for (i in files.indices) {
                val f = files[i]
                val ts = parseTimestampFromPrefixedName(f.name, f.lastModified())
                if (i >= ERROR_MAX_COUNT_PER_KIND || (ts > 0L && ts < errCutoffMs)) {
                    removeFile(f)
                }
            }
        }

        // (c.3) Exit history: last 20, max 90 days; LATEST exit is never pruned
        val exitDir = File(rootDir, DIR_EXITS)
        val exitFile = File(exitDir, FILE_EXITS_JSONL)
        if (exitFile.isFile) {
            val rawExits = readExits(exitFile).sortedByDescending { it.timestampMs }
            val latestExit = rawExits.firstOrNull()
            val exitCutoffMs = nowWallMs - EXIT_MAX_DAYS * DAY_MS
            val kept = ArrayList<ExitRecord>(EXIT_MAX_COUNT)
            for (rec in rawExits) {
                if (rec == latestExit) {
                    kept.add(rec)
                    continue
                }
                val expired = (rec.timestampMs > 0L && rec.timestampMs < exitCutoffMs) ||
                    (rec.recordedSeqDay > 0L && currentSeqDay - rec.recordedSeqDay >= EXIT_MAX_DAYS)
                if (!expired && kept.size < EXIT_MAX_COUNT) {
                    kept.add(rec)
                }
            }
            if (kept.size != rawExits.size) {
                writeLinesAtomic(exitFile, kept.map { json.encodeToString(it) })
            }
            val keptTraces = kept.mapNotNull { it.traceFile.takeIf { n -> n.isNotBlank() } }.toHashSet()
            exitDir.listFiles()?.filter { it.isFile && it.name.startsWith("trace_") }?.forEach { tf ->
                if (tf.name !in keptTraces) removeFile(tf)
            }
        }

        // (d) Daily aggregates: max 180 days
        val aggFile = File(File(rootDir, DIR_AGGREGATES), FILE_AGGREGATES_JSONL)
        if (aggFile.isFile) {
            val allAggs = readAggregates(aggFile)
            val kept = allAggs.filter { agg ->
                val wallAge = parseDayKeyEpochDays(agg.dayKey)?.let { todayEpochDay - it }
                val seqAge = if (agg.seqDay > 0L && currentSeqDay >= agg.seqDay) currentSeqDay - agg.seqDay else 0L
                val wallOk = wallAge == null || (wallAge in -2L until AGGREGATE_MAX_DAYS.toLong())
                val seqOk = seqAge < AGGREGATE_MAX_DAYS
                wallOk && seqOk
            }.sortedBy { it.dayKey }.takeLast(AGGREGATE_MAX_DAYS)
            if (kept.size != allAggs.size) {
                writeLinesAtomic(aggFile, kept.map { json.encodeToString(it) })
            }
        }

        // (d.2) Session summaries: last 50 or 90 days
        val sessFile = File(File(rootDir, DIR_SESSIONS), FILE_SESSIONS_JSONL)
        if (sessFile.isFile) {
            val allSess = readSessions(sessFile)
            val sessCutoffMs = nowWallMs - SESSION_MAX_DAYS * DAY_MS
            val kept = allSess.filter { s ->
                val wallOk = s.startWallMs <= 0L || s.startWallMs >= sessCutoffMs
                val seqOk = s.recordedSeqDay <= 0L || (currentSeqDay - s.recordedSeqDay) < SESSION_MAX_DAYS
                wallOk && seqOk
            }.sortedBy { it.startWallMs }.takeLast(SESSION_MAX_COUNT)
            if (kept.size != allSess.size) {
                writeLinesAtomic(sessFile, kept.map { json.encodeToString(it) })
            }
        }

        // (e) Global 5,000,000 B directory hard cap sweep
        var totalBytes = dirSizeBytes(rootDir)
        if (totalBytes > HARD_DIR_CAP_BYTES) {
            // 1. Prune oldest detailed segments first
            val remainingSegs = segDir.listFiles()?.filter { it.isFile && it.name.endsWith(".log") }
                ?.sortedWith(compareBy<File> { parseSegmentMeta(it.name)?.second ?: 0L }.thenBy { it.name })
                ?.toMutableList() ?: mutableListOf()
            while (totalBytes > HARD_DIR_CAP_BYTES && remainingSegs.isNotEmpty()) {
                val oldest = remainingSegs.removeAt(0)
                val len = oldest.length()
                if (removeFile(oldest)) totalBytes -= len
            }
            // 2. Prune oldest non-latest error files
            if (totalBytes > HARD_DIR_CAP_BYTES) {
                val errs = errDir.listFiles()?.filter { it.isFile }
                    ?.sortedBy { parseTimestampFromPrefixedName(it.name, it.lastModified()) }
                    ?: emptyList()
                for (ef in errs) {
                    if (totalBytes <= HARD_DIR_CAP_BYTES) break
                    val len = ef.length()
                    if (removeFile(ef)) totalBytes -= len
                }
            }
            // 3. Prune oldest non-latest exit traces (never the latest exit!)
            if (totalBytes > HARD_DIR_CAP_BYTES && exitFile.isFile) {
                val exits = readExits(exitFile).sortedByDescending { it.timestampMs }
                val latestTrace = exits.firstOrNull()?.traceFile.orEmpty()
                val oldTraces = exitDir.listFiles()
                    ?.filter { it.isFile && it.name.startsWith("trace_") && it.name != latestTrace }
                    ?.sortedBy { it.lastModified() }
                    ?: emptyList()
                for (tf in oldTraces) {
                    if (totalBytes <= HARD_DIR_CAP_BYTES) break
                    val len = tf.length()
                    if (removeFile(tf)) totalBytes -= len
                }
            }
            // 4. Prune oldest non-latest crashes (never the latest crash!)
            if (totalBytes > HARD_DIR_CAP_BYTES) {
                val crashes = crashDir.listFiles()?.filter { it.isFile && it.name.endsWith(".txt") }
                    ?.sortedBy { parseTimestampFromPrefixedName(it.name, it.lastModified()) }
                    ?: emptyList()
                val protectedLatest = crashes.lastOrNull()
                for (cf in crashes) {
                    if (totalBytes <= HARD_DIR_CAP_BYTES) break
                    if (cf == protectedLatest) continue
                    val len = cf.length()
                    if (removeFile(cf)) totalBytes -= len
                }
            }
            // 5. Cleanup any orphan .tmp files
            if (totalBytes > HARD_DIR_CAP_BYTES) {
                rootDir.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.forEach { tmp ->
                    if (totalBytes > HARD_DIR_CAP_BYTES) {
                        val len = tmp.length()
                        if (removeFile(tmp)) totalBytes -= len
                    }
                }
            }
        }

        val finalDetailed = dirSizeBytes(segDir)
        val finalDir = dirSizeBytes(rootDir)
        return PruneReport(
            deletedFiles = deleted,
            freedBytes = freed,
            finalDirBytes = finalDir,
            detailedPoolBytes = finalDetailed,
            pressure = pressure
        )
    }

    /**
     * Tail-trims an oversized single segment file to <= [maxBytes] on a clean newline boundary.
     */
    internal fun tailTrimFile(file: File, maxBytes: Long): Long {
        if (!file.isFile || file.length() <= maxBytes || maxBytes <= 0L) return 0L
        return runCatching {
            val originalLen = file.length()
            val allBytes = file.readBytes()
            val targetKeep = (maxBytes * 85L / 100L).toInt().coerceAtLeast(1024).coerceAtMost(allBytes.size)
            val startIdx = (allBytes.size - targetKeep).coerceAtLeast(0)
            var nl = startIdx
            while (nl < allBytes.size && allBytes[nl] != '\n'.code.toByte()) nl++
            val sliceStart = if (nl + 1 < allBytes.size) nl + 1 else startIdx
            val trimmed = allBytes.copyOfRange(sliceStart, allBytes.size)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeBytes(trimmed)
            if (!tmp.renameTo(file)) {
                file.writeBytes(trimmed)
                tmp.delete()
            }
            (originalLen - file.length()).coerceAtLeast(0L)
        }.getOrDefault(0L)
    }

    internal fun parseTimestampFromPrefixedName(name: String, fallbackMs: Long): Long {
        // Matches e.g. crash_00001_1735123456789.txt or td_00002_1735123456789.txt
        val stem = name.substringBeforeLast('.')
        val lastPart = stem.substringAfterLast('_')
        return lastPart.toLongOrNull()?.takeIf { it > 1_000_000_000_000L } ?: fallbackMs
    }

    fun readExits(file: File): List<ExitRecord> {
        if (!file.isFile) return emptyList()
        return runCatching {
            file.readLines().mapNotNull { line ->
                if (line.isBlank()) null
                else runCatching { json.decodeFromString<ExitRecord>(line) }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    fun readAggregates(file: File): List<DailyAggregate> {
        if (!file.isFile) return emptyList()
        return runCatching {
            file.readLines().mapNotNull { line ->
                if (line.isBlank()) null
                else runCatching { json.decodeFromString<DailyAggregate>(line) }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    fun readSessions(file: File): List<SessionSummary> {
        if (!file.isFile) return emptyList()
        return runCatching {
            file.readLines().mapNotNull { line ->
                if (line.isBlank()) null
                else runCatching { json.decodeFromString<SessionSummary>(line) }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    fun writeLinesAtomic(target: File, lines: List<String>) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val content = if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n"
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.writeText(content)
            tmp.delete()
        }
    }
}
