package com.awd.teledrive.core

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Private, bounded diagnostics with full ApplicationExitInfo capture, TDLib callback error capture,
 * and a sanitized ~64-event breadcrumb ring (zero filenames, captions, chat titles, or phone numbers).
 * Included in feedback (trimmed to server budget) or exported untruncated on explicit user request.
 */
object CrashLog {
    private const val MAX_CHARS = 48_000
    private const val MAX_BREADCRUMBS = 64
    private const val MAX_DELETE_STAGES = 16
    private const val MAX_EXIT_TRACE_BYTES = 8 * 1024
    private const val FLUSH_DEBOUNCE_MS = 1_200L
    private const val FILE = "last_crash.txt"
    private const val TD_FILE = "last_td_error.txt"
    private const val EXIT_TRACE_FILE = "last_exit_trace.txt"
    private const val DELETE_STAGE_FILE = "delete_stage.txt"
    private const val TRAIL = "events.txt"

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val events = ArrayDeque<String>(MAX_BREADCRUMBS)
    private val deleteStageLock = Any()
    private val deleteStages = ArrayDeque<String>(MAX_DELETE_STAGES)
    private var flushScheduled = false
    private var directory: File? = null
    @Volatile private var lastExitSummary: String = ""

    private val phonePattern = Regex("\\+?\\d[\\d\\s\\-()]{6,}\\d")
    private val pathPattern = Regex("(/[A-Za-z0-9._\\- ]+){2,}")
    private val sensitiveFieldPattern = Regex(
        """\b(name|file|filename|caption|title|chatTitle|phone|user|username|path)=([^,\s;]+|"[^"]*")""",
        RegexOption.IGNORE_CASE
    )
    private val quotedStringPattern = Regex(""""[^"]{1,160}"""")

    /**
     * Strips any accidental PII (file paths, phone numbers, quoted names, name/caption/title fields)
     * so breadcrumbs contain only structural stages, counts, sizes, error codes, and heap telemetry.
     */
    fun sanitizeBreadcrumb(raw: String): String {
        val cleaned = raw
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace(sensitiveFieldPattern) { m -> "${m.groupValues[1]}=<redacted>" }
            .replace(quotedStringPattern, "\"<redacted>\"")
            .replace(pathPattern, "<path>")
            .replace(phonePattern, "<phone>")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.take(240)
    }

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
        synchronized(this) {
            directory = dir
        }
        worker.execute {
            runCatching {
                dir.mkdirs()
                val previous = File(dir, TRAIL).takeIf { it.isFile }?.readLines().orEmpty()
                val exitSummary = if (Build.VERSION.SDK_INT >= 30) {
                    val manager = app.getSystemService(ActivityManager::class.java)
                    val exit = manager?.getHistoricalProcessExitReasons(app.packageName, 0, 10)
                        ?.firstOrNull { it.processName == app.packageName }
                    if (exit != null) {
                        val traceHead = runCatching {
                            exit.traceInputStream?.use { stream ->
                                val buf = ByteArray(MAX_EXIT_TRACE_BYTES)
                                val read = stream.read(buf)
                                if (read > 0) String(buf, 0, read, Charsets.UTF_8) else ""
                            }.orEmpty()
                        }.getOrDefault("")
                        if (traceHead.isNotBlank()) {
                            runCatching { File(dir, EXIT_TRACE_FILE).writeText(traceHead) }
                        }
                        formatExitInfo(
                            reason = exit.reason,
                            timestamp = exit.timestamp,
                            status = exit.status,
                            pssKb = exit.pss,
                            rssKb = exit.rss,
                            description = exit.description,
                            traceHead = traceHead
                        )
                    } else {
                        "exit=none"
                    }
                } else {
                    "exit=unavailable_api_${Build.VERSION.SDK_INT}"
                }
                lastExitSummary = exitSummary
                synchronized(this@CrashLog) {
                    val merged = (previous + "start ${System.currentTimeMillis()} $exitSummary ${heapSummary()}" + events)
                        .takeLast(MAX_BREADCRUMBS)
                    events.clear()
                    events.addAll(merged)
                }
                record("session ready")
            }
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val trace = error.stackTraceToString()
                val clipped = if (trace.length > MAX_CHARS) trace.take(24_000) + "\n…\n" + trace.takeLast(24_000) else trace
                val header = "${java.util.Date()} Android ${Build.VERSION.SDK_INT} ${thread.name} " +
                    "v${com.awd.teledrive.BuildConfig.VERSION_NAME} ${heapSummary()}\n"
                dir.mkdirs()
                File(dir, "$FILE.1").renameTo(File(dir, "$FILE.2"))
                File(dir, FILE).renameTo(File(dir, "$FILE.1"))
                File(dir, FILE).writeText(header + clipped)
                File(dir, "at_crash").writeText(snapshot())
            }
            if (previous != null) previous.uncaughtException(thread, error)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    /** Records a TDLib callback exception (never drops silently to Logcat only). */
    fun recordTdException(slot: String, throwable: Throwable?) {
        val kind = throwable?.javaClass?.simpleName ?: "UnknownError"
        val topFrame = throwable?.stackTrace?.firstOrNull()?.let { "${it.className.substringAfterLast('.')}:${it.lineNumber}" } ?: "no_frame"
        record("tdlib_exception kind=$kind at=$topFrame")
        val dir = synchronized(this) { directory } ?: return
        val trace = throwable?.stackTraceToString().orEmpty().take(MAX_CHARS)
        worker.execute {
            runCatching {
                dir.mkdirs()
                val header = "${java.util.Date()} Android ${Build.VERSION.SDK_INT} v${com.awd.teledrive.BuildConfig.VERSION_NAME} ${heapSummary()}\n"
                File(dir, TD_FILE).writeText(header + sanitizeBreadcrumb(kind) + " at " + topFrame + "\n" + trace)
            }
        }
    }

    /** Only structural counters/stages here. Automatically sanitized against PII and debounced on disk. */
    @Synchronized
    fun record(event: String) {
        val safe = sanitizeBreadcrumb(event)
        if (safe.isEmpty()) return
        if (events.size >= MAX_BREADCRUMBS) events.removeFirst()
        val line = if (safe.contains("heap=")) {
            "${System.currentTimeMillis()} $safe"
        } else {
            "${System.currentTimeMillis()} $safe ${heapSummary()}"
        }
        events.addLast(line)
        val dir = directory ?: return
        if (flushScheduled) return
        flushScheduled = true
        worker.schedule({
            val text = synchronized(this) {
                flushScheduled = false
                snapshot()
            }
            runCatching {
                dir.mkdirs()
                val tmp = File(dir, "$TRAIL.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(File(dir, TRAIL))) {
                    File(dir, TRAIL).writeText(text)
                    tmp.delete()
                }
            }
        }, FLUSH_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
    }

    /**
     * Immediately persists a sanitized delete-stage breadcrumb to `delete_stage.txt` with
     * `FileOutputStream` + `fd.sync()` so rapid process death after a delete stage never loses
     * the last completed stage (unlike the 1200ms-debounced `events.txt` ring).
     * Never performs blocking disk IO on Android's main thread.
     */
    fun recordDurableDeleteStage(event: String, overrideDir: File? = null) {
        val safe = sanitizeBreadcrumb(event)
        if (safe.isEmpty()) return
        record(safe)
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
        val dir = overrideDir ?: synchronized(this) { directory } ?: return
        val writeBlock = {
            synchronized(deleteStageLock) {
                runCatching {
                    dir.mkdirs()
                    val target = File(dir, DELETE_STAGE_FILE)
                    val tmp = File(dir, "$DELETE_STAGE_FILE.tmp")
                    val bytes = payload.toByteArray(Charsets.UTF_8)
                    java.io.FileOutputStream(tmp).use { out ->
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
            worker.execute { writeBlock() }
        } else {
            writeBlock()
        }
    }

    @Synchronized
    fun breadcrumbsSnapshot(): List<String> = events.toList()

    @Synchronized
    private fun snapshot(): String = events.joinToString("\n")

    /** Full untruncated diagnostics report for user-initiated export from Settings. */
    fun buildFullDiagnostics(context: Context): String {
        val dir = File(context.noBackupFilesDir, "crash_log")
        fun readFile(name: String) = File(dir, name).takeIf { it.isFile }?.readText().orEmpty().trim()
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val totalMb = rt.totalMemory() / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        val trail = snapshot().ifBlank { readFile(TRAIL) }
        return buildString {
            appendLine("=== TeleEndless Diagnostics ===")
            appendLine("App: v${com.awd.teledrive.BuildConfig.VERSION_NAME} (${com.awd.teledrive.BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Heap: used=${usedMb}MB total=${totalMb}MB max=${maxMb}MB")
            appendLine("Generated: ${java.util.Date()}")
            if (lastExitSummary.isNotBlank()) {
                appendLine("Last Process Exit: $lastExitSummary")
            }
            appendLine()

            val exitTrace = readFile(EXIT_TRACE_FILE)
            if (exitTrace.isNotEmpty()) {
                appendLine("=== Last Process Exit Trace Head ===")
                appendLine(exitTrace)
                appendLine()
            }

            val crash = readFile(FILE)
            if (crash.isNotEmpty()) {
                appendLine("=== Last Uncaught Crash ===")
                appendLine(crash)
                appendLine()
            }
            val atCrash = readFile("at_crash")
            if (atCrash.isNotEmpty()) {
                appendLine("=== Breadcrumbs At Crash ===")
                appendLine(atCrash)
                appendLine()
            }
            val prevCrash = readFile("$FILE.1")
            if (prevCrash.isNotEmpty()) {
                appendLine("=== Previous Uncaught Crash ===")
                appendLine(prevCrash)
                appendLine()
            }
            val tdErr = readFile(TD_FILE)
            if (tdErr.isNotEmpty()) {
                appendLine("=== Last TDLib Callback Error ===")
                appendLine(tdErr)
                appendLine()
            }
            val delStages = readFile(DELETE_STAGE_FILE)
            if (delStages.isNotEmpty()) {
                appendLine("=== Durable Delete Stages (${delStages.lines().count { it.isNotBlank() }}) ===")
                appendLine(delStages)
                appendLine()
            }
            appendLine("=== Recent Sanitized Breadcrumbs (${trail.lines().count { it.isNotBlank() }}) ===")
            appendLine(trail.ifBlank { "(none)" })
        }
    }

    /** Writes full untruncated diagnostics to cache for Android Share Sheet / file save. */
    fun exportDiagnosticsFile(context: Context): File {
        val outDir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        // Keep only the latest 3 exported files so cache stays tiny.
        outDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { runCatching { it.delete() } }
        val outFile = File(outDir, "teleendless_diagnostics_${System.currentTimeMillis()}.txt")
        outFile.writeText(buildFullDiagnostics(context))
        return outFile
    }

    // Feedback has a 5000-character server budget. Preserve exit, recent stages, TDLib error and root cause.
    fun read(context: Context): String? = runCatching {
        val dir = File(context.noBackupFilesDir, "crash_log")
        fun readFile(name: String) = File(dir, name).takeIf { it.isFile }?.readText().orEmpty()
        val log = snapshot().ifBlank { readFile(TRAIL) }.lines().filter { it.isNotBlank() }
        val trace = readFile(FILE)
        val tdErr = readFile(TD_FILE)
        val delStages = readFile(DELETE_STAGE_FILE).lines().filter { it.isNotBlank() }.takeLast(6).joinToString("\n")
        val exit = log.lastOrNull { it.startsWith("start ") }.orEmpty().ifBlank { lastExitSummary }
        val recent = log.takeLast(14).joinToString("\n")
        val crash = if (trace.length > 1350) trace.take(650) + "\n…\n" + trace.takeLast(700) else trace
        val tdClip = if (tdErr.length > 500) tdErr.take(500) else tdErr
        listOf(exit, crash, tdClip, delStages, readFile("at_crash").takeLast(420), recent)
            .filter { it.isNotBlank() }
            .joinToString("\n")
            .trim()
            .ifBlank { null }
    }.getOrNull()

    fun clear(context: Context) {
        val dir = File(context.noBackupFilesDir, "crash_log")
        listOf(FILE, "$FILE.1", "$FILE.2", "at_crash", TD_FILE, EXIT_TRACE_FILE, DELETE_STAGE_FILE)
            .forEach { runCatching { File(dir, it).delete() } }
        lastExitSummary = ""
        synchronized(deleteStageLock) { deleteStages.clear() }
        synchronized(this) { events.clear() }
        worker.execute { runCatching { File(dir, TRAIL).delete() } }
    }
}
