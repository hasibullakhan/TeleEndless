package com.awd.teledrive.data.remote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure per-slot TDLib client lifecycle gate (F-01).
 *
 * Guarantees that:
 * 1. Only one close/recreate/create sequence runs at a time per account slot (per-slot [Mutex]).
 * 2. Closing a client waits for TDLib's asynchronous `AuthorizationStateClosed` update (bounded
 *    by [closeTimeoutMs]) rather than returning right after `Close()` RPC acknowledgement, so a
 *    new `Client` is never opened against the same `td.binlog` while native teardown is still live.
 */
class SlotLifecycleCoordinator(
    private val closeTimeoutMs: Long = DEFAULT_CLOSE_TIMEOUT_MS
) {
    private val slotMutexes = ConcurrentHashMap<String, Mutex>()
    private val closingSignals = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val closingSlots = ConcurrentHashMap.newKeySet<String>()
    private val recreatingSlots = ConcurrentHashMap.newKeySet<String>()

    private fun mutexFor(slotId: String): Mutex =
        slotMutexes.getOrPut(slotId.ifBlank { "default" }) { Mutex() }

    fun isClosingOrRecreating(slotId: String): Boolean {
        val clean = slotId.ifBlank { "default" }
        return clean in closingSlots || clean in recreatingSlots
    }

    fun isRecreating(slotId: String): Boolean =
        slotId.ifBlank { "default" } in recreatingSlots

    /** Signals that TDLib emitted `AuthorizationStateClosed` for [slotId]. */
    fun onAuthorizationStateClosed(slotId: String) {
        val clean = slotId.ifBlank { "default" }
        closingSignals.remove(clean)?.complete(Unit)
    }

    /**
     * Serializes closing the existing client for [slotId], awaiting `AuthorizationStateClosed`,
     * and creating the replacement client.
     *
     * @param sendClose sends `TdApi.Close()` on the old client and returns `true` if a live client existed.
     * @param createClient creates and registers the replacement client once teardown finishes.
     * @return `true` if `AuthorizationStateClosed` was observed (or no client existed), `false` on timeout.
     */
    suspend fun recreateSlot(
        slotId: String,
        sendClose: suspend () -> Boolean,
        createClient: suspend () -> Unit
    ): Boolean {
        val clean = slotId.ifBlank { "default" }
        return mutexFor(clean).withLock {
            recreatingSlots.add(clean)
            closingSlots.add(clean)
            val closedSignal = CompletableDeferred<Unit>()
            closingSignals[clean] = closedSignal
            var observedClosed = true
            try {
                val hadClient = sendClose()
                if (hadClient) {
                    observedClosed = withTimeoutOrNull(closeTimeoutMs) {
                        closedSignal.await()
                        true
                    } ?: false
                }
            } finally {
                closingSignals.remove(clean, closedSignal)
                closingSlots.remove(clean)
            }
            try {
                createClient()
            } finally {
                recreatingSlots.remove(clean)
            }
            observedClosed
        }
    }

    /**
     * Serializes closing a slot without recreating it (e.g. during logout / account removal).
     * Returns `true` if `AuthorizationStateClosed` was observed (or no client existed).
     */
    suspend fun closeSlotAndAwait(
        slotId: String,
        timeoutMs: Long = closeTimeoutMs,
        sendCloseOrLogout: suspend () -> Boolean
    ): Boolean {
        val clean = slotId.ifBlank { "default" }
        return mutexFor(clean).withLock {
            closingSlots.add(clean)
            val closedSignal = CompletableDeferred<Unit>()
            closingSignals[clean] = closedSignal
            try {
                val hadClient = sendCloseOrLogout()
                if (!hadClient) return@withLock true
                withTimeoutOrNull(timeoutMs) {
                    closedSignal.await()
                    true
                } ?: false
            } finally {
                closingSignals.remove(clean, closedSignal)
                closingSlots.remove(clean)
            }
        }
    }

    companion object {
        const val DEFAULT_CLOSE_TIMEOUT_MS = 6_000L
    }
}
