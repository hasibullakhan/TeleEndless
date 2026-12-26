package com.awd.teledrive.data.repository

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.floor

enum class OperationKind {
    UPLOAD,
    DOWNLOAD,
    COPY,
    MOVE
}

enum class OperationPhase {
    PREPARING,
    RUNNING,
    PAUSED,
    COMPLETED,
    PARTIAL,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == PARTIAL || this == FAILED || this == CANCELLED
}

enum class ItemProgressState {
    QUEUED,
    RUNNING,
    CONFIRMING,
    DONE,
    FAILED,
    CANCELLED,
    SKIPPED;

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == CONFIRMING

    val isTerminal: Boolean
        get() = !isActive
}

data class OperationItemSpec(
    val key: String,
    val fileName: String,
    /**
     * Known byte size (`>= 0L`), or `< 0L` if genuinely unknown after PREPARING.
     */
    val sizeBytes: Long
)

/**
 * Single-truth, immutable progress snapshot shared across Home banners, Transfers cards,
 * and TransferService foreground notifications.
 *
 * Q3 contract:
 * - File count (`doneCount / totalCount`) and size percentage (`percentage`) are two
 *   independent truths.
 * - `percentage` is derived strictly from bytes (`bytes / totalBytes`), NEVER from file count.
 * - `totalCount` and `totalBytes` are frozen once PREPARING completes and never shrink on failure,
 *   cancellation, or skip.
 * - `failedCount`, `cancelledCount`, and `skippedCount` are tracked separately and never counted
 *   in `doneCount` or `confirmedBytes`.
 * - While `RUNNING` or `PAUSED`, `percentage` is monotonic (live floor never drops on mid-file
 *   failure) and capped at `99%`.
 * - Terminal `100%` is reached ONLY when `doneCount == totalCount` with zero failures, cancels,
 *   and skips.
 */
@Immutable
data class OperationProgressSnapshot(
    val opId: String,
    val slot: String,
    val kind: OperationKind,
    val phase: OperationPhase,
    val destLabel: String = "",
    val startedAtMs: Long = 0L,
    val terminalAtMs: Long? = null,
    val preparingScannedCount: Int = 0,
    val totalCount: Int = 0,
    val queuedCount: Int = 0,
    val runningCount: Int = 0,
    val confirmingCount: Int = 0,
    val doneCount: Int = 0,
    val failedCount: Int = 0,
    val cancelledCount: Int = 0,
    val skippedCount: Int = 0,
    val totalBytes: Long = 0L,
    val confirmedBytes: Long = 0L,
    val liveBytes: Long = 0L,
    val hasUnknownSizes: Boolean = false,
    val isIndeterminate: Boolean = false,
    val percentage: Int = 0,
    val progressFraction: Float = 0f,
    val currentFileName: String = "",
    val singleFileName: String? = null,
    val itemsPerSec: Float = 0f,
    val bytesPerSec: Long = 0L,
    val etaSeconds: Int = -1,
    val waitingForNetwork: Boolean = false,
    val waitingFloodSec: Int = 0,
    val waitingTelegramPacing: Boolean = false
) {
    val activeCount: Int get() = queuedCount + runningCount + confirmingCount
    val terminalCount: Int get() = doneCount + failedCount + cancelledCount + skippedCount
    val isCleanAllDone: Boolean
        get() = totalCount > 0 &&
            doneCount == totalCount &&
            failedCount == 0 &&
            cancelledCount == 0 &&
            skippedCount == 0

    fun hasValidInvariant(): Boolean {
        if (phase == OperationPhase.PREPARING) return true
        if (totalCount < 0 || doneCount < 0 || failedCount < 0 || cancelledCount < 0 || skippedCount < 0) {
            return false
        }
        val sum = queuedCount + runningCount + confirmingCount + doneCount + failedCount + cancelledCount + skippedCount
        if (sum != totalCount) return false
        if (confirmedBytes < 0L || confirmedBytes > totalBytes) return false
        if (percentage !in 0..100) return false
        if (percentage == 100 && (!phase.isTerminal || !isCleanAllDone)) return false
        return true
    }
}

/**
 * Engine-owned, O(1)-incremental progress registry for Upload, Download, Copy, and Move.
 *
 * Q4 contract:
 * - Terminal snapshots (`COMPLETED`, `PARTIAL`, `FAILED`, `CANCELLED`) remain visible for
 *   [terminalDisplayMs] (default 2,500 ms) and then disappear automatically.
 * - `PAUSED` operations do NOT auto-expire here; resumable Copy/Move jobs persist separately on
 *   disk in `noBackupFilesDir`.
 */
class OperationProgressStore(
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val terminalDisplayMs: Long = DEFAULT_TERMINAL_DISPLAY_MS
) {
    companion object {
        const val DEFAULT_TERMINAL_DISPLAY_MS: Long = 2_500L

        fun floorSizePercent(bytes: Long, totalBytes: Long): Int {
            if (totalBytes <= 0L || bytes <= 0L) return 0
            if (bytes >= totalBytes) return 100
            return floor((bytes.toDouble() * 100.0) / totalBytes.toDouble()).toInt().coerceIn(0, 100)
        }

        fun floorCountPercent(doneCount: Int, totalCount: Int): Int {
            if (totalCount <= 0 || doneCount <= 0) return 0
            if (doneCount >= totalCount) return 100
            return floor((doneCount.toDouble() * 100.0) / totalCount.toDouble()).toInt().coerceIn(0, 100)
        }
    }

    private data class ItemRecord(
        val key: String,
        val fileName: String,
        val knownSizeBytes: Long,
        val sizeUnknown: Boolean,
        var state: ItemProgressState,
        var streamedBytes: Long = 0L
    )

    private class MutableOpEntry(
        val opId: String,
        val slot: String,
        val kind: OperationKind,
        var phase: OperationPhase,
        var destLabel: String,
        val startedAtMs: Long
    ) {
        var terminalAtMs: Long? = null
        var preparingScannedCount: Int = 0
        var totalCount: Int = 0
        var queuedCount: Int = 0
        var runningCount: Int = 0
        var confirmingCount: Int = 0
        var doneCount: Int = 0
        var failedCount: Int = 0
        var cancelledCount: Int = 0
        var skippedCount: Int = 0
        var totalBytes: Long = 0L
        var confirmedBytes: Long = 0L
        var activeStreamedBytes: Long = 0L
        var maxLiveBytesFloor: Long = 0L
        var maxLivePctFloor: Int = 0
        var hasUnknownSizes: Boolean = false
        var currentFileName: String = ""
        var singleFileName: String? = null
        var waitingForNetwork: Boolean = false
        var waitingFloodSec: Int = 0
        var waitingTelegramPacing: Boolean = false
        var rateBaselineAtMs: Long = startedAtMs
        var rateBaselineDone: Int = 0
        var rateBaselineBytes: Long = 0L
        val items = LinkedHashMap<String, ItemRecord>()
        val aliases = HashMap<String, String>()

        fun resolveKey(rawKey: String): String {
            var cur = rawKey
            var hops = 0
            while (hops < 16) {
                val next = aliases[cur] ?: break
                if (next == cur) break
                cur = next
                hops++
            }
            return cur
        }

        fun decrementBucket(state: ItemProgressState) {
            when (state) {
                ItemProgressState.QUEUED -> queuedCount = (queuedCount - 1).coerceAtLeast(0)
                ItemProgressState.RUNNING -> runningCount = (runningCount - 1).coerceAtLeast(0)
                ItemProgressState.CONFIRMING -> confirmingCount = (confirmingCount - 1).coerceAtLeast(0)
                ItemProgressState.DONE -> doneCount = (doneCount - 1).coerceAtLeast(0)
                ItemProgressState.FAILED -> failedCount = (failedCount - 1).coerceAtLeast(0)
                ItemProgressState.CANCELLED -> cancelledCount = (cancelledCount - 1).coerceAtLeast(0)
                ItemProgressState.SKIPPED -> skippedCount = (skippedCount - 1).coerceAtLeast(0)
            }
        }

        fun incrementBucket(state: ItemProgressState) {
            when (state) {
                ItemProgressState.QUEUED -> queuedCount++
                ItemProgressState.RUNNING -> runningCount++
                ItemProgressState.CONFIRMING -> confirmingCount++
                ItemProgressState.DONE -> doneCount++
                ItemProgressState.FAILED -> failedCount++
                ItemProgressState.CANCELLED -> cancelledCount++
                ItemProgressState.SKIPPED -> skippedCount++
            }
        }

        fun toSnapshot(nowMs: Long): OperationProgressSnapshot {
            if (phase == OperationPhase.PREPARING) {
                return OperationProgressSnapshot(
                    opId = opId,
                    slot = slot,
                    kind = kind,
                    phase = phase,
                    destLabel = destLabel,
                    startedAtMs = startedAtMs,
                    preparingScannedCount = preparingScannedCount,
                    isIndeterminate = true,
                    percentage = 0,
                    progressFraction = 0f,
                    currentFileName = currentFileName,
                    waitingForNetwork = waitingForNetwork,
                    waitingFloodSec = waitingFloodSec,
                    waitingTelegramPacing = waitingTelegramPacing
                )
            }

            val cleanAllDone = totalCount > 0 &&
                doneCount == totalCount &&
                failedCount == 0 &&
                cancelledCount == 0 &&
                skippedCount == 0

            val elapsedSec = ((nowMs - rateBaselineAtMs).coerceAtLeast(1L)) / 1000.0
            val deltaDone = (doneCount - rateBaselineDone).coerceAtLeast(0)
            val deltaBytes = (confirmedBytes - rateBaselineBytes).coerceAtLeast(0L)
            val ips = if (deltaDone > 0 && elapsedSec >= 1.0) (deltaDone / elapsedSec).toFloat() else 0f
            val bps = if (deltaBytes > 0L && elapsedSec >= 1.0) (deltaBytes / elapsedSec).toLong() else 0L
            val remainingItems = (queuedCount + runningCount + confirmingCount).coerceAtLeast(0)
            val remainingBytes = (totalBytes - confirmedBytes).coerceAtLeast(0L)
            val eta = when {
                phase.isTerminal || remainingItems == 0 -> 0
                bps > 0L && remainingBytes > 0L -> (remainingBytes / bps).toInt().coerceAtLeast(1)
                ips > 0.01f && remainingItems > 0 -> (remainingItems / ips).toInt().coerceAtLeast(1)
                else -> -1
            }

            val isCountBasedPercent = kind == OperationKind.COPY || kind == OperationKind.MOVE
            if (phase.isTerminal) {
                val pct = when {
                    cleanAllDone -> 100
                    isCountBasedPercent && totalCount > 0 -> floorCountPercent(doneCount, totalCount).coerceIn(0, 99)
                    !isCountBasedPercent && totalBytes > 0L -> floorSizePercent(confirmedBytes, totalBytes).coerceIn(0, 99)
                    else -> 0
                }
                val fraction = when {
                    cleanAllDone -> 1f
                    isCountBasedPercent && totalCount > 0 -> (doneCount.toDouble() / totalCount.toDouble()).toFloat().coerceIn(0f, 0.99f)
                    !isCountBasedPercent && totalBytes > 0L -> (confirmedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 0.99f)
                    else -> 0f
                }
                return OperationProgressSnapshot(
                    opId = opId,
                    slot = slot,
                    kind = kind,
                    phase = phase,
                    destLabel = destLabel,
                    startedAtMs = startedAtMs,
                    terminalAtMs = terminalAtMs,
                    preparingScannedCount = preparingScannedCount,
                    totalCount = totalCount,
                    queuedCount = queuedCount,
                    runningCount = runningCount,
                    confirmingCount = confirmingCount,
                    doneCount = doneCount,
                    failedCount = failedCount,
                    cancelledCount = cancelledCount,
                    skippedCount = skippedCount,
                    totalBytes = totalBytes,
                    confirmedBytes = confirmedBytes,
                    liveBytes = confirmedBytes,
                    hasUnknownSizes = hasUnknownSizes,
                    isIndeterminate = false,
                    percentage = pct,
                    progressFraction = fraction,
                    currentFileName = currentFileName,
                    singleFileName = singleFileName,
                    itemsPerSec = ips,
                    bytesPerSec = bps,
                    etaSeconds = 0,
                    waitingForNetwork = false,
                    waitingFloodSec = 0,
                    waitingTelegramPacing = false
                )
            }

            // RUNNING or PAUSED:
            // - COPY/MOVE: strictly file-count percentage (beta.6 rule), monotonic, capped at 99%.
            // - UPLOAD/DOWNLOAD: strictly byte-size percentage, monotonic, capped at 99%.
            if (isCountBasedPercent) {
                val indeterminate = totalCount <= 0
                val rawPct = if (indeterminate) 0 else floorCountPercent(doneCount, totalCount).coerceIn(0, 99)
                val effectivePct = maxOf(maxLivePctFloor, rawPct).coerceIn(0, 99)
                maxLivePctFloor = effectivePct
                val effectiveFraction = if (indeterminate) 0f else (doneCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 0.99f)
                val rawLiveBytes = (confirmedBytes + activeStreamedBytes).coerceIn(0L, totalBytes.coerceAtLeast(0L))
                val effectiveLiveBytes = maxOf(maxLiveBytesFloor, rawLiveBytes).coerceIn(0L, totalBytes.coerceAtLeast(0L))
                maxLiveBytesFloor = effectiveLiveBytes
                return OperationProgressSnapshot(
                    opId = opId,
                    slot = slot,
                    kind = kind,
                    phase = phase,
                    destLabel = destLabel,
                    startedAtMs = startedAtMs,
                    preparingScannedCount = preparingScannedCount,
                    totalCount = totalCount,
                    queuedCount = queuedCount,
                    runningCount = runningCount,
                    confirmingCount = confirmingCount,
                    doneCount = doneCount,
                    failedCount = failedCount,
                    cancelledCount = cancelledCount,
                    skippedCount = skippedCount,
                    totalBytes = totalBytes,
                    confirmedBytes = confirmedBytes,
                    liveBytes = effectiveLiveBytes,
                    hasUnknownSizes = hasUnknownSizes,
                    isIndeterminate = indeterminate,
                    percentage = effectivePct,
                    progressFraction = effectiveFraction,
                    currentFileName = currentFileName,
                    singleFileName = singleFileName,
                    itemsPerSec = ips,
                    bytesPerSec = bps,
                    etaSeconds = eta,
                    waitingForNetwork = waitingForNetwork,
                    waitingFloodSec = waitingFloodSec,
                    waitingTelegramPacing = waitingTelegramPacing
                )
            }

            if (totalBytes <= 0L) {
                return OperationProgressSnapshot(
                    opId = opId,
                    slot = slot,
                    kind = kind,
                    phase = phase,
                    destLabel = destLabel,
                    startedAtMs = startedAtMs,
                    preparingScannedCount = preparingScannedCount,
                    totalCount = totalCount,
                    queuedCount = queuedCount,
                    runningCount = runningCount,
                    confirmingCount = confirmingCount,
                    doneCount = doneCount,
                    failedCount = failedCount,
                    cancelledCount = cancelledCount,
                    skippedCount = skippedCount,
                    totalBytes = 0L,
                    confirmedBytes = 0L,
                    liveBytes = 0L,
                    hasUnknownSizes = hasUnknownSizes,
                    isIndeterminate = true,
                    percentage = 0,
                    progressFraction = 0f,
                    currentFileName = currentFileName,
                    singleFileName = singleFileName,
                    itemsPerSec = ips,
                    bytesPerSec = bps,
                    etaSeconds = eta,
                    waitingForNetwork = waitingForNetwork,
                    waitingFloodSec = waitingFloodSec,
                    waitingTelegramPacing = waitingTelegramPacing
                )
            }

            val rawLiveBytes = (confirmedBytes + activeStreamedBytes).coerceIn(0L, totalBytes)
            val effectiveLiveBytes = maxOf(maxLiveBytesFloor, rawLiveBytes).coerceIn(0L, totalBytes)
            maxLiveBytesFloor = effectiveLiveBytes

            val rawPct = floorSizePercent(effectiveLiveBytes, totalBytes).coerceIn(0, 99)
            val effectivePct = maxOf(maxLivePctFloor, rawPct).coerceIn(0, 99)
            maxLivePctFloor = effectivePct

            val rawFraction = (effectiveLiveBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 0.99f)
            val effectiveFraction = maxOf(rawFraction, effectivePct / 100f).coerceIn(0f, 0.99f)

            return OperationProgressSnapshot(
                opId = opId,
                slot = slot,
                kind = kind,
                phase = phase,
                destLabel = destLabel,
                startedAtMs = startedAtMs,
                preparingScannedCount = preparingScannedCount,
                totalCount = totalCount,
                queuedCount = queuedCount,
                runningCount = runningCount,
                confirmingCount = confirmingCount,
                doneCount = doneCount,
                failedCount = failedCount,
                cancelledCount = cancelledCount,
                skippedCount = skippedCount,
                totalBytes = totalBytes,
                confirmedBytes = confirmedBytes,
                liveBytes = effectiveLiveBytes,
                hasUnknownSizes = hasUnknownSizes,
                isIndeterminate = false,
                percentage = effectivePct,
                progressFraction = effectiveFraction,
                currentFileName = currentFileName,
                singleFileName = singleFileName,
                itemsPerSec = ips,
                bytesPerSec = bps,
                etaSeconds = eta,
                waitingForNetwork = waitingForNetwork,
                waitingFloodSec = waitingFloodSec,
                waitingTelegramPacing = waitingTelegramPacing
            )
        }
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, MutableOpEntry>()
    private val expiryJobs = HashMap<String, Job>()
    private val _operations = MutableStateFlow<Map<String, OperationProgressSnapshot>>(emptyMap())
    val operations: StateFlow<Map<String, OperationProgressSnapshot>> = _operations.asStateFlow()

    fun snapshotOf(opId: String): OperationProgressSnapshot? = _operations.value[opId]

    fun startPreparing(
        opId: String,
        slot: String,
        kind: OperationKind,
        destLabel: String = ""
    ): OperationProgressSnapshot = synchronized(lock) {
        cancelExpiryLocked(opId)
        val now = clockMs()
        val entry = MutableOpEntry(
            opId = opId,
            slot = slot.ifBlank { "default" },
            kind = kind,
            phase = OperationPhase.PREPARING,
            destLabel = destLabel,
            startedAtMs = now
        )
        entries[opId] = entry
        publishLocked(now)[opId]!!
    }

    fun updatePreparingCount(
        opId: String,
        scannedCount: Int,
        currentFileName: String = ""
    ): OperationProgressSnapshot? = synchronized(lock) {
        val entry = entries[opId] ?: return null
        if (entry.phase != OperationPhase.PREPARING) return _operations.value[opId]
        entry.preparingScannedCount = maxOf(entry.preparingScannedCount, scannedCount.coerceAtLeast(0))
        if (currentFileName.isNotBlank()) entry.currentFileName = currentFileName
        publishLocked(clockMs())[opId]
    }

    /**
     * Atomically freezes `(totalCount = items.size, totalBytes = sum(knownSize))` and enters
     * [OperationPhase.RUNNING]. Calling this after [startPreparing] preserves `startedAtMs`
     * while resetting throughput baseline to the start of actual work.
     */
    fun freezeAndStart(
        opId: String,
        slot: String,
        kind: OperationKind,
        items: List<OperationItemSpec>,
        destLabel: String = "",
        initialStates: Map<String, ItemProgressState> = emptyMap()
    ): OperationProgressSnapshot = synchronized(lock) {
        cancelExpiryLocked(opId)
        val now = clockMs()
        val prev = entries[opId]
        val entry = MutableOpEntry(
            opId = opId,
            slot = slot.ifBlank { prev?.slot ?: "default" },
            kind = kind,
            phase = OperationPhase.RUNNING,
            destLabel = destLabel.ifBlank { prev?.destLabel.orEmpty() },
            startedAtMs = prev?.startedAtMs ?: now
        )
        entry.preparingScannedCount = maxOf(prev?.preparingScannedCount ?: 0, items.size)
        entry.rateBaselineAtMs = now

        var sumBytes = 0L
        var anyUnknown = false
        for (spec in items) {
            val unknown = spec.sizeBytes < 0L
            val knownSize = if (unknown) 0L else spec.sizeBytes
            if (unknown) anyUnknown = true
            sumBytes += knownSize
            val initState = initialStates[spec.key] ?: ItemProgressState.QUEUED
            val rec = ItemRecord(
                key = spec.key,
                fileName = spec.fileName,
                knownSizeBytes = knownSize,
                sizeUnknown = unknown,
                state = initState,
                streamedBytes = if (initState == ItemProgressState.DONE) knownSize else 0L
            )
            entry.items[spec.key] = rec
            entry.incrementBucket(initState)
            if (initState == ItemProgressState.DONE) {
                entry.confirmedBytes += knownSize
            }
        }
        entry.totalCount = entry.items.size
        entry.totalBytes = sumBytes
        entry.hasUnknownSizes = anyUnknown
        entry.singleFileName = if (entry.totalCount == 1) {
            entry.items.values.firstOrNull()?.fileName?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        entry.currentFileName = entry.items.values.firstOrNull { it.state.isActive }?.fileName
            ?: entry.items.values.firstOrNull()?.fileName.orEmpty()
        entry.rateBaselineDone = entry.doneCount
        entry.rateBaselineBytes = entry.confirmedBytes

        entries[opId] = entry
        publishLocked(now)[opId]!!
    }

    fun registerAlias(opId: String, oldKey: String, newKey: String) = synchronized(lock) {
        if (oldKey.isBlank() || newKey.isBlank() || oldKey == newKey) return
        val entry = entries[opId] ?: return
        entry.aliases[newKey] = entry.resolveKey(oldKey)
    }

    fun updateItemState(
        opId: String,
        key: String,
        state: ItemProgressState,
        currentFileName: String? = null,
        streamedBytes: Long? = null
    ): OperationProgressSnapshot? = synchronized(lock) {
        val entry = entries[opId] ?: return null
        if (entry.phase.isTerminal) return _operations.value[opId]
        applyItemUpdateLocked(entry, key, state, currentFileName, streamedBytes)
        publishLocked(clockMs())[opId]
    }

    fun updateBatchItemStates(
        opId: String,
        updates: List<Triple<String, ItemProgressState, String?>>
    ): OperationProgressSnapshot? = synchronized(lock) {
        val entry = entries[opId] ?: return null
        if (entry.phase.isTerminal || updates.isEmpty()) return _operations.value[opId]
        for ((key, state, name) in updates) {
            applyItemUpdateLocked(entry, key, state, name, streamedBytes = null)
        }
        publishLocked(clockMs())[opId]
    }

    fun updateStatusOverlay(
        opId: String,
        waitingForNetwork: Boolean? = null,
        waitingFloodSec: Int? = null,
        waitingTelegramPacing: Boolean? = null,
        currentFileName: String? = null
    ): OperationProgressSnapshot? = synchronized(lock) {
        val entry = entries[opId] ?: return null
        if (entry.phase.isTerminal) return _operations.value[opId]
        waitingForNetwork?.let { entry.waitingForNetwork = it }
        waitingFloodSec?.let { entry.waitingFloodSec = it.coerceAtLeast(0) }
        waitingTelegramPacing?.let { entry.waitingTelegramPacing = it }
        if (!currentFileName.isNullOrBlank()) entry.currentFileName = currentFileName
        publishLocked(clockMs())[opId]
    }

    fun pause(opId: String): OperationProgressSnapshot? = synchronized(lock) {
        val entry = entries[opId] ?: return null
        cancelExpiryLocked(opId)
        entry.phase = OperationPhase.PAUSED
        publishLocked(clockMs())[opId]
    }

    /**
     * Marks the operation terminal, converts any remaining active items to [ItemProgressState.CANCELLED]
     * (if [cancelled]) or [ItemProgressState.FAILED] (otherwise), publishes the exact confirmed
     * final snapshot, and schedules automatic removal after [terminalDisplayMs] (Q4 = 2.5s).
     */
    fun finish(
        opId: String,
        cancelled: Boolean = false
    ): OperationProgressSnapshot? {
        val snapshot = synchronized(lock) {
            val entry = entries[opId] ?: return null
            val now = clockMs()
            if (entry.phase != OperationPhase.PREPARING) {
                val fallbackState = if (cancelled) ItemProgressState.CANCELLED else ItemProgressState.FAILED
                for (rec in entry.items.values) {
                    if (rec.state.isActive) {
                        entry.activeStreamedBytes = (entry.activeStreamedBytes - rec.streamedBytes).coerceAtLeast(0L)
                        rec.streamedBytes = 0L
                        entry.decrementBucket(rec.state)
                        rec.state = fallbackState
                        entry.incrementBucket(fallbackState)
                    }
                }
            }
            entry.phase = when {
                cancelled -> OperationPhase.CANCELLED
                entry.totalCount > 0 &&
                    entry.doneCount == entry.totalCount &&
                    entry.failedCount == 0 &&
                    entry.cancelledCount == 0 &&
                    entry.skippedCount == 0 -> OperationPhase.COMPLETED
                entry.doneCount > 0 -> OperationPhase.PARTIAL
                else -> OperationPhase.FAILED
            }
            entry.terminalAtMs = now
            entry.waitingForNetwork = false
            entry.waitingFloodSec = 0
            entry.waitingTelegramPacing = false
            val map = publishLocked(now)
            scheduleExpiryLocked(opId, now)
            map[opId]
        }
        return snapshot
    }

    fun removeImmediately(opId: String) = synchronized(lock) {
        cancelExpiryLocked(opId)
        if (entries.remove(opId) != null) {
            publishLocked(clockMs())
        }
    }

    private fun applyItemUpdateLocked(
        entry: MutableOpEntry,
        rawKey: String,
        nextState: ItemProgressState,
        currentFileName: String?,
        streamedBytes: Long?
    ) {
        val resolved = entry.resolveKey(rawKey)
        val rec = entry.items[resolved] ?: return
        val prevState = rec.state

        // Monotonic state protection: terminal DONE never regresses; any terminal state never returns to active.
        if (prevState == ItemProgressState.DONE) return
        if (prevState.isTerminal && nextState.isActive) return

        if (prevState != nextState) {
            if (prevState.isActive) {
                entry.activeStreamedBytes = (entry.activeStreamedBytes - rec.streamedBytes).coerceAtLeast(0L)
            }
            entry.decrementBucket(prevState)
            rec.state = nextState
            entry.incrementBucket(nextState)

            when (nextState) {
                ItemProgressState.DONE -> {
                    rec.streamedBytes = rec.knownSizeBytes
                    entry.confirmedBytes = (entry.confirmedBytes + rec.knownSizeBytes).coerceAtMost(entry.totalBytes)
                }
                ItemProgressState.FAILED,
                ItemProgressState.CANCELLED,
                ItemProgressState.SKIPPED -> {
                    rec.streamedBytes = 0L
                }
                ItemProgressState.QUEUED,
                ItemProgressState.RUNNING,
                ItemProgressState.CONFIRMING -> {
                    entry.activeStreamedBytes += rec.streamedBytes
                }
            }
        }

        if (rec.state.isActive && streamedBytes != null && !rec.sizeUnknown && rec.knownSizeBytes > 0L) {
            val maxActiveBytes = (rec.knownSizeBytes - 1L).coerceAtLeast(0L)
            val clamped = streamedBytes.coerceIn(0L, maxActiveBytes)
            if (clamped > rec.streamedBytes) {
                val delta = clamped - rec.streamedBytes
                rec.streamedBytes = clamped
                entry.activeStreamedBytes += delta
            }
        }

        if (!currentFileName.isNullOrBlank()) {
            entry.currentFileName = currentFileName
        } else if (rec.fileName.isNotBlank()) {
            entry.currentFileName = rec.fileName
        }
    }

    private fun scheduleExpiryLocked(opId: String, terminalAtMs: Long) {
        cancelExpiryLocked(opId)
        val delayMs = terminalDisplayMs.coerceAtLeast(0L)
        expiryJobs[opId] = scope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            synchronized(lock) {
                val entry = entries[opId]
                if (entry != null && entry.phase.isTerminal && entry.terminalAtMs == terminalAtMs) {
                    entries.remove(opId)
                    expiryJobs.remove(opId)
                    publishLocked(clockMs())
                }
            }
        }
    }

    private fun cancelExpiryLocked(opId: String) {
        expiryJobs.remove(opId)?.cancel()
    }

    private fun publishLocked(nowMs: Long): Map<String, OperationProgressSnapshot> {
        val next = LinkedHashMap<String, OperationProgressSnapshot>(entries.size)
        for ((id, entry) in entries) {
            next[id] = entry.toSnapshot(nowMs)
        }
        _operations.value = next
        return next
    }
}
