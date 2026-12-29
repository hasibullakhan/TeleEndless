package com.awd.teledrive.data.repository

import android.content.Context
import android.net.Uri
import com.awd.teledrive.core.CrashLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Privacy-safe upload lifecycle event logger (T-UPLOAD-02).
 *
 * Emits concise, fixed-token diagnostic breadcrumbs through [CrashLog.record] without touching
 * the `core/diagnostics/` package or `core/CrashLog.kt`. Never logs filenames, URIs, file paths, or secrets —
 * only short opaque transfer/job keys, counts, byte totals, and durations.
 */
object UploadLifecycleLogger {
    @Volatile
    internal var testObserver: ((String) -> Unit)? = null

    internal fun shortKey(raw: String): String {
        val clean = raw.replace(Regex("[^A-Za-z0-9_-]"), "")
        return if (clean.length <= 14) clean else clean.take(4) + "_" + clean.takeLast(9)
    }

    private fun emit(line: String) {
        testObserver?.invoke(line)
        runCatching { CrashLog.record(line) }
    }

    fun enqueue(key: String, count: Int = 1, totalBytes: Long = 0L) {
        emit("upload ev=enqueue key=${shortKey(key)} n=$count bytes=${totalBytes.coerceAtLeast(0L)}")
    }

    fun workerPickup(key: String, waitMs: Long) {
        emit("upload ev=worker_pickup key=${shortKey(key)} wait_ms=${waitMs.coerceAtLeast(0L)}")
    }

    fun copyStart(key: String, totalBytes: Long) {
        emit("upload ev=copy_start key=${shortKey(key)} bytes=${totalBytes.coerceAtLeast(0L)}")
    }

    fun firstByte(key: String, sinceEnqueueMs: Long, bytes: Long) {
        emit("upload ev=first_byte key=${shortKey(key)} since_enq_ms=${sinceEnqueueMs.coerceAtLeast(0L)} bytes=${bytes.coerceAtLeast(0L)}")
    }

    fun sendStart(key: String, sinceEnqueueMs: Long) {
        emit("upload ev=send_start key=${shortKey(key)} since_enq_ms=${sinceEnqueueMs.coerceAtLeast(0L)}")
    }

    fun cancelReq(key: String, count: Int = 1) {
        emit("upload ev=cancel_req key=${shortKey(key)} n=$count")
    }

    fun cancelVisible(key: String, count: Int = 1, latencyMs: Long = 0L) {
        emit("upload ev=cancel_visible key=${shortKey(key)} n=$count lat_ms=${latencyMs.coerceAtLeast(0L)}")
    }

    fun cleanupDone(key: String, count: Int = 1, latencyMs: Long = 0L) {
        emit("upload ev=cleanup_done key=${shortKey(key)} n=$count lat_ms=${latencyMs.coerceAtLeast(0L)}")
    }

    fun send404Enter(key: String, sinceSendMs: Long, allBytesSent: Boolean, hasUniqueId: Boolean) {
        emit(
            "upload ev=send_404_enter key=${shortKey(key)} since_send_ms=${sinceSendMs.coerceAtLeast(0L)} " +
                "all_bytes=${if (allBytesSent) 1 else 0} has_uid=${if (hasUniqueId) 1 else 0}"
        )
    }

    fun reconcileAttempt(key: String, attempt: Int, connected: Boolean) {
        emit("upload ev=reconcile_try key=${shortKey(key)} try=$attempt conn=${if (connected) 1 else 0}")
    }

    fun reconcileHit(key: String, source: String, matchKind: String, pages: Int, elapsedMs: Long) {
        emit(
            "upload ev=reconcile_hit key=${shortKey(key)} src=$source kind=$matchKind " +
                "pages=${pages.coerceAtLeast(0)} ms=${elapsedMs.coerceAtLeast(0L)}"
        )
    }

    fun reconcileMiss(key: String, reason: String, attempts: Int, elapsedMs: Long) {
        emit(
            "upload ev=reconcile_miss key=${shortKey(key)} reason=$reason " +
                "tries=${attempts.coerceAtLeast(0)} ms=${elapsedMs.coerceAtLeast(0L)}"
        )
    }

    fun sendResultLag(key: String, lagMs: Long, late: Boolean) {
        emit("upload ev=send_result_lag key=${shortKey(key)} lag_ms=${lagMs.coerceAtLeast(0L)} late=${if (late) 1 else 0}")
    }

    fun retryBlockedDuplicate(key: String, source: String) {
        emit("upload ev=retry_blocked_dup key=${shortKey(key)} src=$source")
    }
}

/**
 * Pure, Vault-parity single-pass stream copy & URI open helpers for Home uploads (T-UPLOAD-02).
 *
 * Key properties matching Vault's fast upload worker:
 * - Plain 64 KB buffered loop — zero per-chunk `withTimeoutOrNull` or `withContext(Dispatchers.IO)` overhead.
 * - Single per-file watchdog coroutine that aborts stalled ContentProviders ([readStallTimeoutMs])
 *   and closes the active [InputStream] immediately on [cancelSignal] completion.
 * - Cancel check on every 64 KB chunk + throttled live byte progress callback.
 */
object HomeUploadPipeline {
    const val COPY_BUFFER_BYTES = 64 * 1024
    const val OPEN_TIMEOUT_MS = 15_000L
    const val READ_STALL_TIMEOUT_MS = 25_000L
    const val PROGRESS_INTERVAL_MS = 150L
    const val IMAGE_THUMB_TIMEOUT_MS = 3_000L
    const val VIDEO_THUMB_TIMEOUT_MS = 5_000L
    const val CANCEL_POLL_INTERVAL_MS = 400L

    /** Thrown when user cancellation interrupts stream open or copy. */
    class CopyCancelledException : Exception("Upload copy cancelled by user")

    /**
     * Opens a [ContentResolver] stream with a bounded timeout ([openTimeoutMs]) and immediate
     * wakeup on [cancelSignal]. Closes any late-arriving stream if timed out or cancelled.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun openUriStreamWithTimeout(
        context: Context,
        uri: Uri,
        scope: CoroutineScope,
        cancelSignal: CompletableDeferred<Unit>,
        isCancelled: () -> Boolean,
        openTimeoutMs: Long = OPEN_TIMEOUT_MS
    ): InputStream {
        if (isCancelled() || cancelSignal.isCompleted) throw CopyCancelledException()
        val opened = withTimeoutOrNull(openTimeoutMs) {
            val deferred = CompletableDeferred<InputStream?>()
            scope.launch(Dispatchers.IO) {
                try {
                    val stream = context.contentResolver.openInputStream(uri)
                    if (!deferred.complete(stream)) {
                        runCatching { stream?.close() }
                    }
                } catch (t: Throwable) {
                    if (!deferred.completeExceptionally(t)) {
                        // Caller already cancelled or timed out.
                    }
                }
            }
            select<InputStream?> {
                deferred.onAwait { it }
                cancelSignal.onAwait { throw CopyCancelledException() }
            }
        }
        if (isCancelled() || cancelSignal.isCompleted) {
            runCatching { opened?.close() }
            throw CopyCancelledException()
        }
        return opened ?: throw IOException("Source file did not respond in time")
    }

    /**
     * Copies [input] directly into [targetFile] in a single pass with a plain 64 KB buffer.
     * Checks [isCancelled] on every chunk, enforces a single-coroutine [readStallTimeoutMs]
     * watchdog, and reports live byte progress via [onProgress] and [onFirstByte].
     */
    suspend fun copyStreamCancellable(
        input: InputStream,
        targetFile: File,
        expectedBytes: Long,
        scope: CoroutineScope,
        cancelSignal: CompletableDeferred<Unit>,
        isCancelled: () -> Boolean,
        readStallTimeoutMs: Long = READ_STALL_TIMEOUT_MS,
        watchdogPollMs: Long = 1_000L,
        onFirstByte: (Long) -> Unit = {},
        onProgress: (copiedBytes: Long, expectedBytes: Long) -> Unit = { _, _ -> }
    ): Long {
        if (isCancelled() || cancelSignal.isCompleted) {
            runCatching { input.close() }
            throw CopyCancelledException()
        }
        val activeStream = AtomicReference<InputStream?>(input)
        val lastActivityMs = AtomicLong(System.currentTimeMillis())
        val timedOut = AtomicBoolean(false)
        val finished = AtomicBoolean(false)

        val cancelHook = scope.launch(Dispatchers.IO) {
            runCatching { cancelSignal.await() }
            if (!finished.get()) {
                runCatching { activeStream.getAndSet(null)?.close() }
            }
        }
        val watchdog = scope.launch(Dispatchers.IO) {
            val poll = watchdogPollMs.coerceAtLeast(25L)
            while (!finished.get()) {
                delay(poll)
                if (finished.get()) break
                if (isCancelled() || cancelSignal.isCompleted) {
                    runCatching { activeStream.getAndSet(null)?.close() }
                    break
                }
                if (readStallTimeoutMs > 0L && System.currentTimeMillis() - lastActivityMs.get() >= readStallTimeoutMs) {
                    timedOut.set(true)
                    runCatching { activeStream.getAndSet(null)?.close() }
                    break
                }
            }
        }

        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var copied = 0L
        var firstByteReported = false
        var lastProgressMs = 0L
        try {
            targetFile.parentFile?.mkdirs()
            input.use { ins ->
                targetFile.outputStream().use { outs ->
                    while (true) {
                        if (isCancelled() || cancelSignal.isCompleted) throw CopyCancelledException()
                        currentCoroutineContext().ensureActive()
                        val n = try {
                            ins.read(buffer)
                        } catch (e: IOException) {
                            if (isCancelled() || cancelSignal.isCompleted) throw CopyCancelledException()
                            if (timedOut.get()) throw IOException("Timed out reading source file", e)
                            throw e
                        }
                        if (n < 0) break
                        lastActivityMs.set(System.currentTimeMillis())
                        if (n > 0) {
                            outs.write(buffer, 0, n)
                            copied += n
                            if (!firstByteReported) {
                                firstByteReported = true
                                onFirstByte(copied)
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastProgressMs >= PROGRESS_INTERVAL_MS) {
                                lastProgressMs = now
                                onProgress(copied, expectedBytes)
                            }
                        }
                    }
                }
            }
            if (isCancelled() || cancelSignal.isCompleted) throw CopyCancelledException()
            if (timedOut.get()) throw IOException("Timed out reading source file")
            onProgress(copied, maxOf(expectedBytes, copied))
            return copied
        } catch (t: Throwable) {
            runCatching { targetFile.delete() }
            throw t
        } finally {
            finished.set(true)
            activeStream.set(null)
            cancelHook.cancel()
            watchdog.cancel()
        }
    }
}
