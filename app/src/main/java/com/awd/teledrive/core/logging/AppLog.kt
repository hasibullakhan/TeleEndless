package com.awd.teledrive.core.logging

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

object AppLog {
    private const val MAX_ENTRIES = 500
    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_ENTRIES + 1)
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs = _logs.asStateFlow()

    // SimpleDateFormat is NOT thread-safe; always accessed exclusively while holding [lock].
    private val dateFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun d(tag: String, message: String) {
        if (com.awd.teledrive.BuildConfig.DEBUG) {
            runCatching { android.util.Log.d(tag, message) }
        }
        addLog("DEBUG", tag, message)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        runCatching { android.util.Log.e(tag, message, throwable) }
        addLog("ERROR", tag, message + (throwable?.let { "\n${it.stackTraceToString()}" } ?: ""))
    }

    fun i(tag: String, message: String) {
        if (com.awd.teledrive.BuildConfig.DEBUG) {
            runCatching { android.util.Log.i(tag, message) }
        }
        addLog("INFO", tag, message)
    }

    private fun addLog(level: String, tag: String, message: String) {
        val snapshot: List<String> = synchronized(lock) {
            val time = dateFormat.format(Date())
            val logEntry = "[$time] $level/$tag: $message"
            ring.addFirst(logEntry)
            while (ring.size > MAX_ENTRIES) {
                ring.removeLast()
            }
            ArrayList(ring)
        }
        _logs.value = snapshot
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
        }
        _logs.value = emptyList()
    }
}
