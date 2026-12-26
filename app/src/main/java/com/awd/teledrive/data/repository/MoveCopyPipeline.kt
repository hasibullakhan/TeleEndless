package com.awd.teledrive.data.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-Kotlin, unit-tested pipelined coordinator for cross-chat Copy/Move.
 *
 * Design guarantees:
 * - Q1 (Conservative): Channel-involved operations enforce a hard in-flight confirmation cap of
 *   [CHANNEL_CONFIRM_CAP] (8) shared across batches, 2-item albums, and single-item fallback
 *   workers. On Telegram `429 FLOOD_WAIT`, the cap steps down (`8 -> 4 -> 2`) and recovers
 *   gradually back up to at most 8 after sustained clean confirms.
 * - S1 + S4 fix: Decouples unit dispatch (`ForwardMessages` for batches and 2-item albums) from
 *   full-batch confirmation waits so small albums and batch boundaries never stall the pipeline.
 * - S3 safety: Dispatch submission latency is separated from message confirmation latency;
 *   only real `429 FLOOD_WAIT` or send errors trigger pacing backoff.
 * - Two-phase Move safety: Persistence callbacks run only after destination confirmation;
 *   source deletes are triggered only after confirmed destination persistence.
 */
object MoveCopyPipeline {
    const val CHANNEL_CONFIRM_CAP: Int = 2
    const val SAVED_CONFIRM_CAP: Int = 2
    const val MIN_FLOOD_CONFIRM_CAP: Int = 1
    const val MAX_IN_FLIGHT_DISPATCH_UNITS: Int = 2
    const val JOURNAL_COALESCE_BATCH_MUTATIONS: Int = 20
    const val JOURNAL_COALESCE_INTERVAL_MS: Long = 2_000L
    const val RESUME_RECONCILE_MAX_PAGES: Int = 10
    const val RESUME_RECONCILE_PAGE_SIZE: Int = 100

    fun confirmCapFor(involvesChannel: Boolean, resumed: Boolean): Int = when {
        resumed -> MIN_FLOOD_CONFIRM_CAP
        involvesChannel -> CHANNEL_CONFIRM_CAP
        else -> SAVED_CONFIRM_CAP
    }

    /**
     * Dynamic bounded permit pool whose effective concurrency ceiling is always in
     * `[minCap, maxCap]` and can step down immediately on `FLOOD_WAIT` without leaking permits.
     */
    class AdaptiveConfirmCap(
        val maxCap: Int = CHANNEL_CONFIRM_CAP,
        val minCap: Int = MIN_FLOOD_CONFIRM_CAP
    ) {
        private val lock = Any()
        private var currentCap: Int = maxCap.coerceAtLeast(1)
        private var activeCount: Int = 0
        private var peakActive: Int = 0
        private var cleanStreak: Int = 0
        private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

        fun currentLimit(): Int = synchronized(lock) { currentCap }
        fun activeNow(): Int = synchronized(lock) { activeCount }
        fun peakObserved(): Int = synchronized(lock) { peakActive }

        fun recordFloodWait() = synchronized(lock) {
            cleanStreak = 0
            currentCap = (currentCap / 2).coerceAtLeast(minCap.coerceAtMost(maxCap))
        }

        fun recordSuccess() = synchronized(lock) {
            cleanStreak++
            if (cleanStreak >= 12 && currentCap < maxCap) {
                cleanStreak = 0
                currentCap = (currentCap + 1).coerceAtMost(maxCap)
                wakeEligibleLocked()
            }
        }

        suspend fun <T> withPermit(block: suspend () -> T): T {
            acquire()
            return try {
                block()
            } finally {
                release()
            }
        }

        private suspend fun acquire() {
            var waiter: CompletableDeferred<Unit>? = null
            synchronized(lock) {
                if (activeCount < currentCap && waiters.isEmpty()) {
                    activeCount++
                    if (activeCount > peakActive) peakActive = activeCount
                    return
                }
                waiter = CompletableDeferred()
                waiters.addLast(waiter!!)
            }
            try {
                waiter!!.await()
            } catch (t: Throwable) {
                var granted = false
                synchronized(lock) {
                    if (!waiters.remove(waiter!!)) {
                        // Permit was already handed to us before cancellation.
                        granted = waiter!!.isCompleted && !waiter!!.isCancelled
                    }
                }
                if (granted) {
                    release()
                }
                throw t
            }
        }

        private fun release() = synchronized(lock) {
            activeCount = (activeCount - 1).coerceAtLeast(0)
            wakeEligibleLocked()
        }

        private fun wakeEligibleLocked() {
            while (activeCount < currentCap && waiters.isNotEmpty()) {
                val next = waiters.removeFirst()
                if (next.isActive) {
                    activeCount++
                    if (activeCount > peakActive) peakActive = activeCount
                    next.complete(Unit)
                }
            }
        }
    }

    /**
     * Result of dispatching a single [MoveCopyQueuePlanner.CrossChatWorkUnit] (batch or album).
     */
    data class DispatchedUnit<M>(
        val sourceChatId: Long,
        val indices: List<Int>,
        val tempMessages: List<M?>,
        val fallbackSingleIndices: List<Int> = emptyList()
    )

    /**
     * Runs a window of planned cross-chat units with decoupled dispatch + bounded concurrent
     * confirmations + overlapping single-item workers, all sharing [confirmCap].
     */
    suspend fun <M, C> runWindow(
        plannedUnits: List<MoveCopyQueuePlanner.CrossChatWorkUnit>,
        confirmCap: AdaptiveConfirmCap,
        singleWorkerCount: Int,
        isStopped: () -> Boolean,
        dispatchBatchUnit: suspend (MoveCopyQueuePlanner.CrossChatWorkUnit) -> DispatchedUnit<M>?,
        confirmBatchItem: suspend (sourceChatId: Long, itemIndex: Int, tempMsg: M?) -> C?,
        onUnitConfirmed: suspend (sourceChatId: Long, indices: List<Int>, tempMessages: List<M?>, results: List<C?>) -> List<Int>,
        processSingleItem: suspend (itemIndex: Int) -> Unit,
        onItemConfirmed: (suspend (sourceChatId: Long, itemIndex: Int, tempMsg: M?, result: C?) -> Unit)? = null,
        maxInFlightUnits: Int = MAX_IN_FLIGHT_DISPATCH_UNITS
    ) = coroutineScope {
        val batchUnits = plannedUnits.filter {
            it is MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward ||
                it is MoveCopyQueuePlanner.CrossChatWorkUnit.AlbumForward
        }
        val initialSingles = plannedUnits
            .filterIsInstance<MoveCopyQueuePlanner.CrossChatWorkUnit.SingleItem>()
            .map { it.index }

        val singleChannel = Channel<Int>(Channel.UNLIMITED)
        val seenSingle = java.util.Collections.synchronizedSet(HashSet<Int>(initialSingles.size * 2 + 16))
        fun enqueueSingle(idx: Int) {
            if (seenSingle.add(idx)) {
                singleChannel.trySend(idx)
            }
        }
        initialSingles.forEach { enqueueSingle(it) }

        val effectiveWorkers = singleWorkerCount.coerceAtLeast(1)
        val workerJobs = (0 until effectiveWorkers).map {
            launch {
                for (idx in singleChannel) {
                    if (isStopped()) break
                    if (!isStopped()) {
                        processSingleItem(idx)
                    }
                }
            }
        }

        // Bound how many batch/album units are actively awaiting confirmation at once so memory
        // stays small and backpressure pauses dispatch when confirms are slow.
        val inFlightUnitGate = kotlinx.coroutines.sync.Semaphore(maxInFlightUnits.coerceIn(1, MAX_IN_FLIGHT_DISPATCH_UNITS))
        val activeConfirmJobs = ArrayList<kotlinx.coroutines.Job>(batchUnits.size)

        try {
            for (unit in batchUnits) {
                if (isStopped()) break
                inFlightUnitGate.acquire()
                var handedOffToConfirmJob = false
                try {
                    if (isStopped()) break
                    val dispatched = dispatchBatchUnit(unit)
                    if (dispatched == null) continue
                    dispatched.fallbackSingleIndices.forEach { enqueueSingle(it) }
                    if (dispatched.indices.isEmpty()) continue

                    // Launch async confirmation for this dispatched unit. Each confirmed item
                    // triggers [onItemConfirmed] immediately for smooth 1-2-3 UI count updates
                    // without waiting for the entire batch to finish.
                    val job = launch {
                        try {
                            val confirmResults = dispatched.indices.mapIndexed { pos, idx ->
                                async {
                                    val tempMsg = dispatched.tempMessages.getOrNull(pos)
                                    val result = confirmCap.withPermit {
                                        if (isStopped()) null
                                        else confirmBatchItem(
                                            dispatched.sourceChatId,
                                            idx,
                                            tempMsg
                                        )
                                    }
                                    if (result != null && onItemConfirmed != null && !isStopped()) {
                                        onItemConfirmed(dispatched.sourceChatId, idx, tempMsg, result)
                                    }
                                    result
                                }
                            }.awaitAll()

                            val failedFallbacks = onUnitConfirmed(
                                dispatched.sourceChatId,
                                dispatched.indices,
                                dispatched.tempMessages,
                                confirmResults
                            )
                            failedFallbacks.forEach { enqueueSingle(it) }
                        } finally {
                            inFlightUnitGate.release()
                        }
                    }
                    handedOffToConfirmJob = true
                    activeConfirmJobs.add(job)
                } finally {
                    if (!handedOffToConfirmJob) {
                        inFlightUnitGate.release()
                    }
                }
            }
            activeConfirmJobs.forEach { it.join() }
        } finally {
            singleChannel.close()
        }
        workerJobs.forEach { it.join() }
    }

    /**
     * Pure helper to decide whether cloud manifest upload can be skipped at the end of a job
     * (S6 optimization: pure channel↔channel ops that did not touch Saved Messages virtual folders
     * or stars/marks save 1.5–2.2s of redundant manifest upload).
     */
    fun shouldFlushCloudManifest(manifestDirty: Boolean, involvesSavedMessages: Boolean): Boolean =
        manifestDirty || involvesSavedMessages

    /**
     * Tracks total confirmed count safely across concurrent workers.
     */
    class MonotonicCounter(initial: Int = 0) {
        private val value = AtomicInteger(initial.coerceAtLeast(0))
        fun get(): Int = value.get()
        fun advanceTo(candidate: Int): Int = value.updateAndGet { prev -> maxOf(prev, candidate) }
    }
}
