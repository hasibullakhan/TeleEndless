package com.awd.teledrive.core

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Keeps the stack trace of the last crash on this phone (app-private storage, never uploaded by
 * itself). The next feedback the user sends carries it, so a crash can be found and fixed.
 */
object CrashLog {
    private const val DIR = "crash_log"
    private const val FILE = "last_crash.txt"
    private const val MAX_CHARS = 6_000

    private fun file(context: Context): File = File(File(context.noBackupFilesDir, DIR), FILE)

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { write(app, thread, error) }
            if (previous != null) previous.uncaughtException(thread, error)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    private fun write(context: Context, thread: Thread, error: Throwable) {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
        val text = buildString {
            append("Crash at ").append(java.util.Date()).append('\n')
            append("App ").append(version).append(" · Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(") · ")
                .append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
            append("Thread: ").append(thread.name).append('\n')
            append(trace)
        }.take(MAX_CHARS)
        val target = file(context)
        target.parentFile?.mkdirs()
        target.writeText(text)
    }

    fun read(context: Context): String? =
        runCatching { file(context).takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() } }.getOrNull()

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }
}
