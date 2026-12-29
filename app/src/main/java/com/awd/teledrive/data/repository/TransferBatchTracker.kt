package com.awd.teledrive.data.repository

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.floor

/**
 * Pure, direction-scoped session tracker for in-app transfer banners (Home Uploads,
 * Home Downloads, and Vault Uploads).
 *
 * Q3 + Q4 rules:
 * - File count (`completedCount / totalCount`) and percentage (`percentage`) are independent truths.
 * - `percentage` is derived strictly from bytes (`bytes / totalBytes`), NEVER from file count.
 * - `totalCount` and `totalBytes` NEVER shrink when items fail, cancel, or skip.
 * - `failedCount`, `cancelledCount`, and `skippedCount` are tracked separately and never counted as done.
 * - While active, `percentage` is monotonic (live floor never drops on mid-file failure) and capped at 99%.
 * - Terminal `100%` is reached ONLY when every selected item completed cleanly with zero failures/cancels/skips.
 * - Terminal summary stays visible for [terminalDisplayMs] (default 2,500 ms) and then resets automatically.
 */
enum class BatchItemState {
    ACTIVE_RUNNING,
    ACTIVE_WAITING,
    COMPLETED,
    UNCONFIRMED,
    FAILED,
    CANCELLED,
    SKIPPED,
    /** Legacy alias kept for Vault compatibility; treated as FAILED (never shrinks total). */
    TERMINAL_OTHER
}

data class BatchTrackableItem(
    val key: String,
    val fileName: String,
    val totalBytes: Long,
    val doneBytes: Long,
    val progress: Float,
    val state: BatchItemState
)

@Immutable
data class TransferBatchSummary(
    val isDownload: Boolean,
    val completedCount: Int,
    val totalCount: Int,
    val activeCount: Int,
    val runningCount: Int,
    val transferredBytes: Long,
    val totalBytes: Long,
    val progressFraction: Float,
    val singleFileName: String? = null,
    val failedCount: Int = 0,
    val cancelledCount: Int = 0,
    val skippedCount: Int = 0,
    val unconfirmedCount: Int = 0,
    val confirmedBytes: Long = transferredBytes,
    val isIndeterminate: Boolean = false,
    val isTerminal: Boolean = false,
    val terminalPhase: OperationPhase? = null,
    val explicitPercentage: Int? = null
) {
    val percentage: Int
        get() = explicitPercentage
            ?: if (isIndeterminate) 0
            else floor(progressFraction.toDouble() * 100.0 + 1e-6).toInt().coerceIn(0, 100)
}

/**
 * Classifies a TransferEntity/TransferInfo status string into [BatchItemState].
 * Any non-terminal custom phase (`Waiting`, `Encrypting`, `Splitting X%`, `Merging`, `Retrying`,
 * `Flood wait`) is treated as [BatchItemState.ACTIVE_RUNNING] so it never drops out of batch totals.
 */
fun classifyTransferStatus(status: String): BatchItemState = when {
    status == TransferRepository.Status.COMPLETED || status == "Selesai" -> BatchItemState.COMPLETED
    status == TransferRepository.Status.CANCELLED || status == "Dibatalkan" -> BatchItemState.CANCELLED
    status == TransferRepository.Status.FAILED ||
        status.startsWith(TransferRepository.Status.FAILED) ||
        status.startsWith("Failed") ||
        status.startsWith("Gagal") -> BatchItemState.FAILED
    status == TransferRepository.Status.QUEUED -> BatchItemState.ACTIVE_WAITING
    else -> BatchItemState.ACTIVE_RUNNING
}

/**
 * Stateful pure-Kotlin accumulator that tracks one transfer session at a time with fixed totals,
 * size-only monotonic percentage (Q3), and short auto-expiring terminal retention (Q4 = 2.5s).
 */
class TransferBatchSessionTracker(
    private val isDownload: Boolean,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val terminalDisplayMs: Long = OperationProgressStore.DEFAULT_TERMINAL_DISPLAY_MS
) {
    private data class SessionEntry(
        val fileName: String,
        val totalBytes: Long,
        val doneBytes: Long,
        val progress: Float,
        val state: BatchItemState
    )

    private val sessionEntries = LinkedHashMap<String, SessionEntry>()
    private val sessionAliases = HashMap<String, String>()
    private var maxLiveBytesFloor: Long = 0L
    private var maxLivePctFloor: Int = 0
    private var terminalSinceMs: Long? = null
    private var lastTerminalSummary: TransferBatchSummary? = null

    @Synchronized
    fun reset() {
        sessionEntries.clear()
        sessionAliases.clear()
        maxLiveBytesFloor = 0L
        maxLivePctFloor = 0
        terminalSinceMs = null
        lastTerminalSummary = null
    }

    @Synchronized
    fun isAwaitingTerminalExpiry(nowMs: Long = clockMs()): Boolean {
        val since = terminalSinceMs ?: return false
        return (nowMs - since) < terminalDisplayMs
    }

    @Synchronized
    fun remainingTerminalMs(nowMs: Long = clockMs()): Long {
        val since = terminalSinceMs ?: return 0L
        return (terminalDisplayMs - (nowMs - since)).coerceAtLeast(0L)
    }

    @Synchronized
    fun update(
        items: List<BatchTrackableItem>,
        keyAliases: Map<String, String> = emptyMap()
    ): TransferBatchSummary? {
        val now = clockMs()

        // 0. Merge incoming aliases into session-sticky map so pruning never breaks key folding.
        if (keyAliases.isNotEmpty()) {
            for ((from, to) in keyAliases) {
                if (from.isNotEmpty() && to.isNotEmpty() && from != to && !wouldCreateCycle(from, to)) {
                    sessionAliases[from] = to
                }
            }
        }

        // 1. Fold any migrated keys
        if (sessionAliases.isNotEmpty() && sessionEntries.isNotEmpty()) {
            val existingKeys = sessionEntries.keys.toList()
            for (oldKey in existingKeys) {
                val resolved = resolveAlias(oldKey, sessionAliases)
                if (resolved != oldKey) {
                    val moved = sessionEntries.remove(oldKey) ?: continue
                    val existing = sessionEntries[resolved]
                    sessionEntries[resolved] = if (existing == null) moved else mergeFoldedEntries(existing, moved)
                }
            }
        }

        // 2. Canonicalize incoming items by resolved key (COMPLETED & terminal states dominate lagging active snapshots!)
        val byKey = LinkedHashMap<String, BatchTrackableItem>(items.size)
        for (raw in items) {
            val key = resolveAlias(raw.key, sessionAliases)
            val normState = normalizeState(raw.state)
            val norm = raw.copy(key = key, state = normState)
            val prev = byKey[key]
            if (prev == null || statePriority(norm.state) >= statePriority(prev.state)) {
                byKey[key] = norm
            }
        }

        val hasActiveInput = byKey.values.any { isActiveState(it.state) }

        // If a previous session was in its 2.5s terminal display window:
        // - A brand-new active batch immediately supersedes it.
        // - Otherwise keep showing it until terminalDisplayMs elapses, then clear cleanly.
        if (terminalSinceMs != null) {
            if (hasActiveInput) {
                reset()
            } else {
                val elapsed = now - (terminalSinceMs ?: now)
                if (elapsed < terminalDisplayMs) {
                    val hasLateConfirmPromotion = (lastTerminalSummary?.unconfirmedCount ?: 0) > 0 &&
                        sessionEntries.any { (k, entry) ->
                            entry.state == BatchItemState.UNCONFIRMED &&
                                byKey[k]?.state == BatchItemState.COMPLETED
                        }
                    if (!hasLateConfirmPromotion) {
                        return lastTerminalSummary
                    }
                    // Fall through to promote UNCONFIRMED -> COMPLETED and refresh terminal summary.
                } else {
                    reset()
                    return null
                }
            }
        }

        // No active session yet and no active inputs -> ignore pre-existing completed/failed history.
        if (sessionEntries.isEmpty() && !hasActiveInput) {
            return null
        }

        // 3. Reconcile existing session entries that disappeared from input (e.g., cancelled/cleared).
        // NEVER remove them from sessionEntries (totalCount & totalBytes stay fixed!).
        for ((key, entry) in sessionEntries.entries.toList()) {
            val current = byKey[key]
            if (current == null && isActiveState(entry.state)) {
                sessionEntries[key] = entry.copy(
                    doneBytes = 0L,
                    progress = 0f,
                    state = BatchItemState.CANCELLED
                )
            }
        }

        // 4. Upsert active items and update terminal status of existing session members.
        for ((key, item) in byKey) {
            val safeTotal = item.totalBytes.coerceAtLeast(0L)
            val safeProgress = item.progress.coerceIn(0f, 1f)
            when (item.state) {
                BatchItemState.ACTIVE_RUNNING, BatchItemState.ACTIVE_WAITING -> {
                    val prev = sessionEntries[key]
                    if (prev != null && isTerminalState(prev.state)) {
                        // Monotonic: never regress a completed/failed/cancelled item back to active.
                        continue
                    }
                    val mergedTotal = if (safeTotal > 0L) safeTotal else (prev?.totalBytes ?: 0L)
                    val maxActiveBytes = (mergedTotal - 1L).coerceAtLeast(0L)
                    val fromProgress = if (mergedTotal > 0L) (safeProgress * mergedTotal).toLong() else 0L
                    val reportedDone = maxOf(item.doneBytes.coerceAtLeast(0L), fromProgress).coerceIn(0L, maxActiveBytes)
                    val prevDone = prev?.doneBytes ?: 0L
                    val prevProgress = prev?.progress ?: 0f
                    sessionEntries[key] = SessionEntry(
                        fileName = item.fileName.ifBlank { prev?.fileName.orEmpty() },
                        totalBytes = mergedTotal,
                        doneBytes = maxOf(reportedDone, prevDone).coerceIn(0L, maxActiveBytes),
                        progress = maxOf(safeProgress, prevProgress).coerceIn(0f, 0.99f),
                        state = item.state
                    )
                }
                BatchItemState.COMPLETED -> {
                    val prev = sessionEntries[key]
                    if (prev != null) {
                        val mergedTotal = if (safeTotal > 0L) safeTotal else prev.totalBytes
                        sessionEntries[key] = prev.copy(
                            fileName = item.fileName.ifBlank { prev.fileName },
                            totalBytes = mergedTotal,
                            doneBytes = mergedTotal,
                            progress = 1f,
                            state = BatchItemState.COMPLETED
                        )
                    }
                }
                BatchItemState.UNCONFIRMED,
                BatchItemState.FAILED,
                BatchItemState.CANCELLED,
                BatchItemState.SKIPPED,
                BatchItemState.TERMINAL_OTHER -> {
                    val prev = sessionEntries[key]
                    if (prev != null && prev.state != BatchItemState.COMPLETED) {
                        val mergedTotal = if (safeTotal > 0L) safeTotal else prev.totalBytes
                        sessionEntries[key] = prev.copy(
                            fileName = item.fileName.ifBlank { prev.fileName },
                            totalBytes = mergedTotal,
                            doneBytes = 0L,
                            progress = 0f,
                            state = normalizeState(item.state)
                        )
                    }
                }
            }
        }

        val entries = sessionEntries.values.toList()
        if (entries.isEmpty()) return null

        val completedCount = entries.count { it.state == BatchItemState.COMPLETED }
        val failedCount = entries.count { it.state == BatchItemState.FAILED }
        val cancelledCount = entries.count { it.state == BatchItemState.CANCELLED }
        val skippedCount = entries.count { it.state == BatchItemState.SKIPPED }
        val unconfirmedCount = entries.count { it.state == BatchItemState.UNCONFIRMED }
        val runningCount = entries.count { it.state == BatchItemState.ACTIVE_RUNNING }
        val activeCount = entries.count { isActiveState(it.state) }
        val totalCount = entries.size
        val totalBytes = entries.sumOf { it.totalBytes }
        val confirmedBytes = entries.sumOf { if (it.state == BatchItemState.COMPLETED) it.totalBytes else 0L }
            .coerceIn(0L, totalBytes)
        val singleName = if (totalCount == 1) entries.first().fileName.takeIf { it.isNotBlank() } else null

        if (activeCount == 0) {
            // Terminal transition: compute honest confirmed size-percent, hold for terminalDisplayMs (2.5s).
            val cleanAllDone = completedCount == totalCount &&
                failedCount == 0 &&
                cancelledCount == 0 &&
                skippedCount == 0 &&
                unconfirmedCount == 0
            val phase = when {
                cleanAllDone -> OperationPhase.COMPLETED
                cancelledCount > 0 && failedCount == 0 && completedCount == 0 && unconfirmedCount == 0 -> OperationPhase.CANCELLED
                completedCount > 0 || unconfirmedCount > 0 -> OperationPhase.PARTIAL
                cancelledCount > 0 -> OperationPhase.CANCELLED
                else -> OperationPhase.FAILED
            }
            val pct = when {
                cleanAllDone -> 100
                totalBytes > 0L -> OperationProgressStore.floorSizePercent(confirmedBytes, totalBytes).coerceIn(0, 99)
                else -> 0
            }
            val fraction = when {
                cleanAllDone -> 1f
                totalBytes > 0L -> (confirmedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 0.99f)
                else -> 0f
            }
            val terminal = TransferBatchSummary(
                isDownload = isDownload,
                completedCount = completedCount,
                totalCount = totalCount,
                activeCount = 0,
                runningCount = 0,
                transferredBytes = confirmedBytes,
                totalBytes = totalBytes,
                progressFraction = fraction,
                singleFileName = singleName,
                failedCount = failedCount,
                cancelledCount = cancelledCount,
                skippedCount = skippedCount,
                unconfirmedCount = unconfirmedCount,
                confirmedBytes = confirmedBytes,
                isIndeterminate = false,
                isTerminal = true,
                terminalPhase = phase,
                explicitPercentage = pct
            )
            if (terminalDisplayMs <= 0L) {
                reset()
                return null
            }
            terminalSinceMs = now
            lastTerminalSummary = terminal
            return terminal
        }

        // Active (RUNNING): Q3 strict size-only percentage with monotonic live floor, capped at 99%.
        if (totalBytes <= 0L) {
            return TransferBatchSummary(
                isDownload = isDownload,
                completedCount = completedCount,
                totalCount = totalCount,
                activeCount = activeCount,
                runningCount = runningCount,
                transferredBytes = 0L,
                totalBytes = 0L,
                progressFraction = 0f,
                singleFileName = singleName,
                failedCount = failedCount,
                cancelledCount = cancelledCount,
                skippedCount = skippedCount,
                unconfirmedCount = unconfirmedCount,
                confirmedBytes = 0L,
                isIndeterminate = true,
                isTerminal = false,
                terminalPhase = null,
                explicitPercentage = 0
            )
        }

        val activeStreamed = entries.sumOf { if (isActiveState(it.state)) it.doneBytes else 0L }
        val rawLiveBytes = (confirmedBytes + activeStreamed).coerceIn(0L, totalBytes)
        val effectiveLiveBytes = maxOf(maxLiveBytesFloor, rawLiveBytes).coerceIn(0L, totalBytes)
        maxLiveBytesFloor = effectiveLiveBytes

        val rawPct = OperationProgressStore.floorSizePercent(effectiveLiveBytes, totalBytes).coerceIn(0, 99)
        val effectivePct = maxOf(maxLivePctFloor, rawPct).coerceIn(0, 99)
        maxLivePctFloor = effectivePct

        val rawFraction = (effectiveLiveBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 0.99f)
        val effectiveFraction = maxOf(rawFraction, effectivePct / 100f).coerceIn(0f, 0.99f)

        return TransferBatchSummary(
            isDownload = isDownload,
            completedCount = completedCount,
            totalCount = totalCount,
            activeCount = activeCount,
            runningCount = runningCount,
            transferredBytes = effectiveLiveBytes,
            totalBytes = totalBytes,
            progressFraction = effectiveFraction,
            singleFileName = singleName,
            failedCount = failedCount,
            cancelledCount = cancelledCount,
            skippedCount = skippedCount,
            unconfirmedCount = unconfirmedCount,
            confirmedBytes = confirmedBytes,
            isIndeterminate = false,
            isTerminal = false,
            terminalPhase = null,
            explicitPercentage = effectivePct
        )
    }

    private fun normalizeState(state: BatchItemState): BatchItemState =
        if (state == BatchItemState.TERMINAL_OTHER) BatchItemState.FAILED else state

    private fun isActiveState(state: BatchItemState): Boolean =
        state == BatchItemState.ACTIVE_RUNNING || state == BatchItemState.ACTIVE_WAITING

    private fun isTerminalState(state: BatchItemState): Boolean = !isActiveState(state)

    private fun mergeFoldedEntries(a: SessionEntry, b: SessionEntry): SessionEntry {
        val mergedTotal = maxOf(a.totalBytes, b.totalBytes)
        val mergedName = a.fileName.ifBlank { b.fileName }
        if (a.state == BatchItemState.COMPLETED || b.state == BatchItemState.COMPLETED) {
            return SessionEntry(
                fileName = mergedName,
                totalBytes = mergedTotal,
                doneBytes = mergedTotal,
                progress = 1f,
                state = BatchItemState.COMPLETED
            )
        }
        val state = if (statePriority(a.state) >= statePriority(b.state)) a.state else b.state
        val maxActive = (mergedTotal - 1L).coerceAtLeast(0L)
        return SessionEntry(
            fileName = mergedName,
            totalBytes = mergedTotal,
            doneBytes = if (isActiveState(state)) maxOf(a.doneBytes, b.doneBytes).coerceIn(0L, maxActive) else 0L,
            progress = if (isActiveState(state)) maxOf(a.progress, b.progress).coerceIn(0f, 0.99f) else 0f,
            state = state
        )
    }

    private fun wouldCreateCycle(from: String, to: String): Boolean {
        var cur = to
        var hops = 0
        while (hops < 16) {
            if (cur == from) return true
            val next = sessionAliases[cur] ?: return false
            if (next == cur) return false
            cur = next
            hops++
        }
        return true
    }

    private fun statePriority(state: BatchItemState): Int = when (state) {
        BatchItemState.COMPLETED -> 5
        BatchItemState.FAILED, BatchItemState.TERMINAL_OTHER -> 4
        BatchItemState.UNCONFIRMED -> 4
        BatchItemState.CANCELLED -> 4
        BatchItemState.SKIPPED -> 4
        BatchItemState.ACTIVE_RUNNING -> 2
        BatchItemState.ACTIVE_WAITING -> 1
    }

    private fun resolveAlias(key: String, aliases: Map<String, String>): String {
        var cur = key
        var hops = 0
        while (hops < 16) {
            val next = aliases[cur] ?: break
            if (next == cur) break
            cur = next
            hops++
        }
        return cur
    }
}

/**
 * Emits structural changes (appear/disappear, file counts, percentage, filename, terminal state)
 * immediately with zero delay, while pacing purely byte-only updates to at most once every
 * [minIntervalMs] ms so high-frequency TDLib file packets never cause Compose UI lag.
 *
 * When a terminal summary arrives, also automatically clears to `null` after [terminalAutoClearMs]
 * (default 2,500 ms) so banners disappear cleanly even if no further upstream events fire.
 */
fun Flow<TransferBatchSummary?>.paceBatchSummary(
    minIntervalMs: Long = 250L,
    terminalAutoClearMs: Long = OperationProgressStore.DEFAULT_TERMINAL_DISPLAY_MS
): Flow<TransferBatchSummary?> = channelFlow {
    val emitMutex = Mutex()
    var lastEmitted: TransferBatchSummary? = null
    var hasEmitted = false
    var lastEmitMs = 0L
    var pendingSummary: TransferBatchSummary? = null
    var trailingJob: kotlinx.coroutines.Job? = null
    var terminalClearJob: kotlinx.coroutines.Job? = null

    collect { next ->
        val now = System.currentTimeMillis()
        var scheduleWaitMs: Long? = null
        var scheduleTerminalClear = false
        emitMutex.withLock {
            val prev = lastEmitted
            val structuralChange = !hasEmitted ||
                prev == null ||
                next == null ||
                next.completedCount != prev.completedCount ||
                next.totalCount != prev.totalCount ||
                next.activeCount != prev.activeCount ||
                next.failedCount != prev.failedCount ||
                next.cancelledCount != prev.cancelledCount ||
                next.skippedCount != prev.skippedCount ||
                next.unconfirmedCount != prev.unconfirmedCount ||
                next.isTerminal != prev.isTerminal ||
                next.isIndeterminate != prev.isIndeterminate ||
                next.percentage != prev.percentage ||
                next.singleFileName != prev.singleFileName

            if (next == null || !next.isTerminal) {
                terminalClearJob?.cancel()
                terminalClearJob = null
            }

            if (structuralChange || now - lastEmitMs >= minIntervalMs) {
                trailingJob?.cancel()
                trailingJob = null
                pendingSummary = null
                if (!hasEmitted || next != prev) {
                    hasEmitted = true
                    lastEmitted = next
                    lastEmitMs = now
                    send(next)
                    if (next != null && next.isTerminal && terminalAutoClearMs > 0L) {
                        scheduleTerminalClear = true
                    }
                }
            } else {
                pendingSummary = next
                if (trailingJob?.isActive != true) {
                    scheduleWaitMs = (minIntervalMs - (now - lastEmitMs)).coerceAtLeast(16L)
                }
            }
        }
        if (scheduleTerminalClear) {
            terminalClearJob?.cancel()
            terminalClearJob = launch {
                delay(terminalAutoClearMs)
                emitMutex.withLock {
                    if (lastEmitted?.isTerminal == true) {
                        lastEmitted = null
                        lastEmitMs = System.currentTimeMillis()
                        send(null)
                    }
                }
            }
        }
        val waitMs = scheduleWaitMs
        if (waitMs != null) {
            trailingJob = launch {
                delay(waitMs)
                emitMutex.withLock {
                    val flush = pendingSummary
                    pendingSummary = null
                    if (flush != null && flush != lastEmitted) {
                        hasEmitted = true
                        lastEmitted = flush
                        lastEmitMs = System.currentTimeMillis()
                        send(flush)
                    }
                }
            }
        }
    }
}
