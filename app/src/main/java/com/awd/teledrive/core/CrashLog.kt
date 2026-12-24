package com.awd.teledrive.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.Executors

/** Private, bounded diagnostics. Only included when the user explicitly sends feedback. */
object CrashLog {
    private const val MAX_CHARS = 32_000
    private const val FILE = "last_crash.txt"
    private const val TRAIL = "events.txt"
    private val worker = Executors.newSingleThreadExecutor()
    private val events = ArrayDeque<String>()
    private var scheduled = false
    private var directory: File? = null

    fun install(context: Context) {
        val app = context.applicationContext
        val dir = File(app.noBackupFilesDir, "crash_log")
        synchronized(this) {
            directory = dir
            worker.execute {
                runCatching {
                    val previous = File(dir, TRAIL).takeIf { it.isFile }?.readLines().orEmpty()
                    val reason = if (Build.VERSION.SDK_INT >= 30) {
                        val manager = app.getSystemService(ActivityManager::class.java)
                        val exit = manager?.getHistoricalProcessExitReasons(app.packageName, 0, 10)
                            ?.firstOrNull { it.processName == app.packageName }
                        "exit=${exit?.reason} at=${exit?.timestamp} status=${exit?.status} pssKB=${exit?.pss}"
                    } else "exit unavailable"
                    synchronized(this) {
                        val merged = (previous + "start ${System.currentTimeMillis()} $reason" + events).takeLast(96)
                        events.clear()
                        events.addAll(merged)
                        record("session ready")
                    }
                }
            }
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val trace = error.stackTraceToString()
                val clipped = if (trace.length > MAX_CHARS) trace.take(16000) + "\n…\n" + trace.takeLast(16000) else trace
                val header = "${java.util.Date()} Android ${Build.VERSION.SDK_INT} ${thread.name} " +
                    "v${com.awd.teledrive.BuildConfig.VERSION_NAME}\n"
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

    /** Only structural counters/stages here. No names, captions, account IDs or paths. */
    @Synchronized fun record(event: String) {
        val dir = directory ?: return
        if (events.size >= 96) events.removeFirst()
        events.addLast("${System.currentTimeMillis()} ${event.take(240)}")
        if (scheduled) return
        scheduled = true
        worker.execute {
            val text = synchronized(this) {
                scheduled = false
                snapshot()
            }
            runCatching {
                dir.mkdirs()
                val tmp = File(dir, "$TRAIL.tmp")
                tmp.writeText(text)
                tmp.renameTo(File(dir, TRAIL))
            }
        }
    }

    @Synchronized private fun snapshot() = events.joinToString("\n")

    // Feedback has a 5000-character server budget. Preserve exit, recent stages and root cause.
    fun read(context: Context): String? = runCatching {
        val dir = File(context.noBackupFilesDir, "crash_log")
        fun readFile(name: String) = File(dir, name).takeIf { it.isFile }?.readText().orEmpty()
        val log = snapshot().lines()
        val trace = readFile(FILE)
        val exit = log.lastOrNull { it.startsWith("start ") }.orEmpty()
        val recent = log.filter { "items size=" !in it }.takeLast(8).joinToString("\n")
        val crash = if (trace.length > 1350) trace.take(650) + "\n…\n" + trace.takeLast(700) else trace
        "$exit\n$crash\n${readFile("at_crash").takeLast(420)}\n$recent\n${log.lastOrNull().orEmpty()}".trim().ifBlank { null }
    }.getOrNull()

    fun clear(context: Context) {
        val dir = File(context.noBackupFilesDir, "crash_log")
        listOf(FILE, "$FILE.1", "$FILE.2", "at_crash").forEach { runCatching { File(dir, it).delete() } }
        synchronized(this) { events.clear() }
        worker.execute { runCatching { File(dir, TRAIL).delete() } }
    }
}
