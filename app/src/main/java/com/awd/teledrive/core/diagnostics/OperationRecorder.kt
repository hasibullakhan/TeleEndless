package com.awd.teledrive.core.diagnostics

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.awd.teledrive.core.CrashLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight passive operation tracker for non-Copy/Move operations (upload, download,
 * manifest sync, cloud backup/restore, gallery backup/restore, vault operations).
 * Strictly observational — never alters execution order, pacing, or retries.
 */
class OperationTracker(
    private val type: OpType,
    private val rawSlot: String? = null,
    private val sourceKind: LocationKind = LocationKind.UNKNOWN,
    private val destKind: LocationKind = LocationKind.UNKNOWN,
    private val itemCount: Int = 0,
    private val totalBytes: Long = 0L,
    private val queueWaitingAtStart: Int = 0,
    private val parallelism: Int = 1,
    private val context: Context? = null,
    sampleNamesForHmac: List<String> = emptyList()
) {
    private val opId = nextOpId(type)
    private val startWallMs = System.currentTimeMillis()
    private val startElapsedMs = safeElapsedMs()
    private val netAtStart = CrashLog.currentNetTransport()
    private val meteredAtStart = CrashLog.currentNetMetered()
    private val tdConnAtStart = CrashLog.currentTdConnection()
    private val tdAuthAtStart = CrashLog.currentTdAuth()
    private val batteryStart = if (totalBytes >= LARGE_OP_BYTES || itemCount >= LARGE_OP_ITEMS) {
        sampleBattery(context)
    } else {
        -1 to false
    }
    private val hashedTokens = sampleNamesForHmac
        .asSequence()
        .filter { it.isNotBlank() }
        .take(5)
        .map { DiagnosticsRedactor.hashFilename(it) }
        .filter { it != "fn_nokey" && it != "fn_empty" }
        .toList()

    private val retries = AtomicInteger(0)
    private val retryBackoffMs = AtomicLong(0L)
    private val rl429Count = AtomicInteger(0)
    private val rl429WaitSec = AtomicInteger(0)
    private val timeouts = AtomicInteger(0)
    private var finished = false

    fun recordRetry(backoffMs: Long = 0L) {
        retries.incrementAndGet()
        if (backoffMs > 0L) retryBackoffMs.addAndGet(backoffMs)
    }

    fun recordRateLimit429(waitSec: Int) {
        rl429Count.incrementAndGet()
        if (waitSec > 0) rl429WaitSec.addAndGet(waitSec)
    }

    fun recordTimeout() {
        timeouts.incrementAndGet()
    }

    fun finish(
        outcome: OpOutcome,
        items: Int = itemCount,
        bytes: Long = totalBytes,
        confirmedBytes: Long = if (outcome == OpOutcome.OK) bytes else 0L,
        successCount: Int = if (outcome == OpOutcome.OK) items else 0,
        failCount: Int = if (outcome == OpOutcome.FAIL) (items - successCount).coerceAtLeast(1) else 0,
        skipCount: Int = 0,
        conflictCount: Int = 0,
        errorClass: String = "",
        errorCode: Int = 0,
        failStage: String = "",
        cancelStage: String = "",
        cancelDoneCount: Int = 0,
        stages: List<StageRecord> = emptyList(),
        problemNamesForHmac: List<String> = emptyList()
    ) {
        if (finished) return
        finished = true
        val endWall = System.currentTimeMillis()
        val durMs = (safeElapsedMs() - startElapsedMs).coerceAtLeast(0L)
        val batteryEnd = if (batteryStart.first >= 0) sampleBattery(context).first else -1
        val (heapUsed, heapMax) = heapMbPair()
        val finalHashedTokens = mergeHashedTokens(problemNamesForHmac, hashedTokens)
        CrashLog.recordOperation(
            OperationSummary(
                opId = opId,
                type = type,
                slotLabel = CrashLog.anonymizeSlot(rawSlot),
                startWallMs = startWallMs,
                endWallMs = endWall,
                durationMs = durMs,
                outcome = outcome,
                sourceKind = sourceKind,
                destKind = destKind,
                itemCount = items,
                totalBytes = bytes,
                confirmedBytes = confirmedBytes.coerceAtLeast(0L),
                successCount = successCount,
                failCount = failCount,
                skipCount = skipCount,
                conflictCount = conflictCount,
                retryCount = retries.get(),
                retryBackoffTotalMs = retryBackoffMs.get(),
                rateLimit429Count = rl429Count.get(),
                rateLimitWaitTotalSec = rl429WaitSec.get(),
                timeoutCount = timeouts.get(),
                errorClass = errorClass,
                errorCode = errorCode,
                failStage = failStage,
                cancelStage = cancelStage,
                cancelDoneCount = cancelDoneCount,
                netAtStart = netAtStart,
                meteredAtStart = meteredAtStart,
                tdConnAtStart = tdConnAtStart,
                tdAuthAtStart = tdAuthAtStart,
                batteryStartPct = batteryStart.first,
                batteryEndPct = batteryEnd,
                chargingAtStart = batteryStart.second,
                queueWaitingAtStart = queueWaitingAtStart,
                parallelism = parallelism,
                heapUsedMb = heapUsed,
                heapMaxMb = heapMax,
                stages = stages,
                hashedNameTokens = finalHashedTokens
            )
        )
    }

    companion object {
        internal fun mergeHashedTokens(
            problemNames: List<String>,
            baselineTokens: List<String>,
            keyBytes: ByteArray? = null
        ): List<String> {
            if (problemNames.isEmpty()) return baselineTokens
            val problemTokens = problemNames
                .asSequence()
                .filter { it.isNotBlank() }
                .map {
                    if (keyBytes != null) DiagnosticsRedactor.hashFilename(it, keyBytes)
                    else DiagnosticsRedactor.hashFilename(it)
                }
                .filter { it != "fn_nokey" && it != "fn_empty" }
                .distinct()
                .take(5)
                .toList()
            if (problemTokens.isEmpty()) return baselineTokens
            return (problemTokens + baselineTokens).distinct().take(5)
        }
        private const val LARGE_OP_BYTES = 50L * 1024L * 1024L
        private const val LARGE_OP_ITEMS = 20
        private val opSeq = AtomicLong(0L)

        internal fun nextOpId(type: OpType): String {
            val n = opSeq.incrementAndGet()
            val prefix = type.wire.take(4)
            return "${prefix}_${(System.currentTimeMillis() % 1_000_000L).toString(36)}_$n"
        }

        internal fun safeElapsedMs(): Long = try {
            android.os.SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }

        internal fun heapMbPair(): Pair<Long, Long> {
            val rt = Runtime.getRuntime()
            val used = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
            val max = rt.maxMemory() / (1024L * 1024L)
            return used to max
        }

        internal fun sampleBattery(context: Context?): Pair<Int, Boolean> {
            if (context == null) return -1 to false
            return runCatching {
                val intent = context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val pct = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else -1
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                pct to charging
            }.getOrDefault(-1 to false)
        }
    }
}

/**
 * Passive observer specifically capturing all Section 6.1 & 6.2 Copy/Move telemetry fields
 * without touching Copy/Move engine batching, ordering, eligibility, pacing, or retry logic.
 * Keeping telemetry state inside this helper also avoids enlarging DriveRepository's coroutine IR.
 */
class MoveCopyDiagnosticsTracker(
    private val isCopy: Boolean,
    private val rawSlot: String?,
    private val sourceKind: LocationKind,
    private val destKind: LocationKind,
    private val totalItems: Int,
    private val totalBytes: Long,
    private val resumed: Boolean,
    private val context: Context?,
    sampleNamesForHmac: List<String> = emptyList()
) {
    private val opType = if (isCopy) OpType.COPY else OpType.MOVE
    private val opId = OperationTracker.nextOpId(opType)
    private val startWallMs = System.currentTimeMillis()
    private val startElapsedMs = OperationTracker.safeElapsedMs()
    private val netAtStart = CrashLog.currentNetTransport()
    private val meteredAtStart = CrashLog.currentNetMetered()
    private val tdConnAtStart = CrashLog.currentTdConnection()
    private val tdAuthAtStart = CrashLog.currentTdAuth()
    private val tdDropsAtStart = CrashLog.currentTdFileDrops()
    private val tdSpillsAtStart = CrashLog.currentTdCriticalSpills()
    private val batteryStart = if (totalBytes >= 50L * 1024L * 1024L || totalItems >= 20) {
        OperationTracker.sampleBattery(context)
    } else {
        -1 to false
    }
    private val hashedTokens = sampleNamesForHmac
        .asSequence()
        .filter { it.isNotBlank() }
        .take(5)
        .map { DiagnosticsRedactor.hashFilename(it) }
        .filter { it != "fn_nokey" && it != "fn_empty" }
        .toList()

    private val eligibleCount = AtomicInteger(0)
    private val ineligibleCount = AtomicInteger(0)
    private val ineligibleReasons = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile private var batchSizeMax: Int = 0
    private val windowCount = AtomicInteger(0)
    private val barrierWaitMaxMs = AtomicLong(0L)
    private val barrierWaitSumMs = AtomicLong(0L)

    @Volatile private var usedSameChatLocal: Boolean = false
    @Volatile private var usedBatchSeq: Boolean = false
    @Volatile private var usedSingleParallel: Boolean = false
    @Volatile private var plannedWorkers: Int = 1
    @Volatile private var actualWorkers: Int = 1
    @Volatile private var confirmConcurrency: Int = 0

    private val channelTruncatedCount = AtomicInteger(0)
    private val captionTruncatedCount = AtomicInteger(0)
    private val duplicateSkipCount = AtomicInteger(0)
    @Volatile private var duplicateBehaviour: String = "none"
    private val largeFileCount = AtomicInteger(0)
    private val splitFileCount = AtomicInteger(0)

    private val retries = AtomicInteger(0)
    private val retryBackoffMs = AtomicLong(0L)
    private val rl429Count = AtomicInteger(0)
    private val rl429WaitSec = AtomicInteger(0)
    private val timeouts = AtomicInteger(0)
    private val conflicts = AtomicInteger(0)

    private val phaseMs = ConcurrentHashMap<String, Long>()
    private val stages = java.util.Collections.synchronizedList(ArrayList<StageRecord>())
    @Volatile private var activeStageName: String = "init"
    @Volatile private var lastErrorClass: String = ""
    @Volatile private var lastErrorCode: Int = 0
    @Volatile private var finished: Boolean = false

    @Volatile private var gateTier: String = ""
    @Volatile private var gateRateIps: Double = 0.0
    @Volatile private var gatePeakConc: Int = 0
    @Volatile private var floodServerSec: Int = 0
    @Volatile private var floodUntilMs: Long = 0L
    @Volatile private var resumeRateIps: Double = 0.0
    @Volatile private var itemsBeforeFlood: Int = 0
    @Volatile private var countdownSource: String = ""

    fun recordGateSnapshot(
        tier: String,
        rateIps: Double,
        observedPeakConc: Int,
        floodServerSec: Int,
        floodUntilMs: Long,
        resumeRateIps: Double,
        itemsBeforeFlood: Int,
        countdownSource: String
    ) {
        gateTier = tier
        gateRateIps = rateIps
        if (observedPeakConc > gatePeakConc) gatePeakConc = observedPeakConc
        if (floodServerSec > 0) this.floodServerSec = floodServerSec
        if (floodUntilMs > this.floodUntilMs) this.floodUntilMs = floodUntilMs
        if (resumeRateIps > 0.0) this.resumeRateIps = resumeRateIps
        if (itemsBeforeFlood > this.itemsBeforeFlood) this.itemsBeforeFlood = itemsBeforeFlood
        if (countdownSource.isNotBlank() && countdownSource != "none") this.countdownSource = countdownSource
    }

    fun recordEligibility(eligible: Boolean, reason: String? = null) {
        if (eligible) {
            eligibleCount.incrementAndGet()
        } else {
            ineligibleCount.incrementAndGet()
            val key = reason.orEmpty().ifBlank { "other" }
            ineligibleReasons.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
        }
    }

    fun recordLargeAndSplitCounts(largeCount: Int, splitCount: Int) {
        if (largeCount > 0) largeFileCount.addAndGet(largeCount)
        if (splitCount > 0) splitFileCount.addAndGet(splitCount)
    }

    fun recordDuplicateSkips(count: Int, behaviour: String) {
        if (count > 0) {
            duplicateSkipCount.addAndGet(count)
            duplicateBehaviour = behaviour
        }
    }

    fun recordChannelTruncation() {
        channelTruncatedCount.incrementAndGet()
    }

    fun recordCaptionTruncation(count: Int = 1) {
        if (count > 0) captionTruncatedCount.addAndGet(count)
    }

    fun recordSameChatLocalUsed() {
        usedSameChatLocal = true
    }

    fun recordBatchPlan(maxBatchSize: Int, totalWindows: Int, confirmParallelism: Int = 4) {
        usedBatchSeq = true
        if (maxBatchSize > batchSizeMax) batchSizeMax = maxBatchSize
        if (totalWindows > 0) windowCount.addAndGet(totalWindows)
        if (confirmParallelism > confirmConcurrency) confirmConcurrency = confirmParallelism
    }

    fun recordWindowBarrierWait(waitMs: Long) {
        if (waitMs <= 0L) return
        barrierWaitSumMs.addAndGet(waitMs)
        while (true) {
            val cur = barrierWaitMaxMs.get()
            if (waitMs <= cur || barrierWaitMaxMs.compareAndSet(cur, waitMs)) break
        }
    }

    fun recordSingleWorkers(planned: Int, actual: Int) {
        usedSingleParallel = true
        if (planned > plannedWorkers) plannedWorkers = planned
        if (actual > actualWorkers) actualWorkers = actual
    }

    fun markStage(name: String) {
        activeStageName = name
    }

    fun recordPhase(name: String, durationMs: Long, ok: Int = 0, fail: Int = 0) {
        val safeDur = durationMs.coerceAtLeast(0L)
        phaseMs[name] = (phaseMs[name] ?: 0L) + safeDur
        val idx = stages.size + 1
        stages.add(StageRecord(index = idx, total = idx, name = name, ok = ok, fail = fail, durationMs = safeDur))
    }

    fun recordError(errorClass: String, errorCode: Int = 0, isTimeout: Boolean = false, rateLimitSec: Int = 0) {
        if (errorClass.isNotBlank()) lastErrorClass = errorClass
        if (errorCode != 0) lastErrorCode = errorCode
        if (isTimeout) timeouts.incrementAndGet()
        if (rateLimitSec > 0) {
            rl429Count.incrementAndGet()
            rl429WaitSec.addAndGet(rateLimitSec)
        }
    }

    fun recordRetry(backoffMs: Long = 0L) {
        retries.incrementAndGet()
        if (backoffMs > 0L) retryBackoffMs.addAndGet(backoffMs)
    }

    fun finish(
        outcome: OpOutcome,
        successCount: Int,
        failCount: Int,
        skipCount: Int = 0,
        cancelDoneCount: Int = 0,
        confirmedBytes: Long = if (outcome == OpOutcome.OK) totalBytes else 0L,
        problemNamesForHmac: List<String> = emptyList()
    ) {
        if (finished) return
        finished = true
        val endWall = System.currentTimeMillis()
        val durMs = (OperationTracker.safeElapsedMs() - startElapsedMs).coerceAtLeast(0L)
        val batteryEnd = if (batteryStart.first >= 0) OperationTracker.sampleBattery(context).first else -1
        val (heapUsed, heapMax) = OperationTracker.heapMbPair()

        val execMode = when {
            usedBatchSeq && usedSingleParallel -> "mixed"
            usedBatchSeq -> "batch_seq"
            usedSingleParallel -> "single_parallel"
            usedSameChatLocal -> "same_chat_local"
            else -> "unknown"
        }
        val finalStages = synchronized(stages) {
            val total = stages.size
            stages.mapIndexed { i, st -> st.copy(index = i + 1, total = total) }
        }
        val dropDelta = (CrashLog.currentTdFileDrops() - tdDropsAtStart).coerceAtLeast(0L).toInt()
        val spillDelta = (CrashLog.currentTdCriticalSpills() - tdSpillsAtStart).coerceAtLeast(0L).toInt()
        val finalHashedTokens = OperationTracker.mergeHashedTokens(problemNamesForHmac, hashedTokens)

        val observedPar = maxOf(gatePeakConc, confirmConcurrency, 1)
        val cm = CopyMoveTelemetry(
            eligibleCount = eligibleCount.get(),
            ineligibleCount = ineligibleCount.get(),
            ineligibleReasons = ineligibleReasons.entries.associate { it.key to it.value.get() },
            batchSize = batchSizeMax,
            windowCount = windowCount.get(),
            barrierWaitMaxMs = barrierWaitMaxMs.get(),
            barrierWaitSumMs = barrierWaitSumMs.get(),
            execMode = execMode,
            plannedWorkers = plannedWorkers,
            actualWorkers = actualWorkers,
            confirmConcurrency = if (gatePeakConc > 0) gatePeakConc else confirmConcurrency,
            channelCapacity = CrashLog.currentTdFileInboxCapacity(),
            channelTruncatedCount = channelTruncatedCount.get(),
            channelDropCount = dropDelta,
            criticalSpillCount = spillDelta,
            captionTruncatedCount = captionTruncatedCount.get(),
            duplicateSkipCount = duplicateSkipCount.get(),
            duplicateBehaviour = duplicateBehaviour,
            largeFileCount = largeFileCount.get(),
            splitFileCount = splitFileCount.get(),
            resumed = resumed,
            phaseMs = LinkedHashMap(phaseMs),
            gateTier = gateTier,
            gateRateIps = gateRateIps,
            gatePeakConc = gatePeakConc,
            floodServerSec = floodServerSec,
            floodUntilMs = floodUntilMs,
            resumeRateIps = resumeRateIps,
            itemsBeforeFlood = itemsBeforeFlood,
            countdownSource = countdownSource
        )

        CrashLog.recordOperation(
            OperationSummary(
                opId = opId,
                type = opType,
                slotLabel = CrashLog.anonymizeSlot(rawSlot),
                startWallMs = startWallMs,
                endWallMs = endWall,
                durationMs = durMs,
                outcome = outcome,
                sourceKind = sourceKind,
                destKind = destKind,
                itemCount = totalItems,
                totalBytes = totalBytes,
                confirmedBytes = confirmedBytes.coerceAtLeast(0L),
                successCount = successCount,
                failCount = failCount,
                skipCount = skipCount,
                conflictCount = conflicts.get(),
                retryCount = retries.get(),
                retryBackoffTotalMs = retryBackoffMs.get(),
                rateLimit429Count = rl429Count.get(),
                rateLimitWaitTotalSec = rl429WaitSec.get(),
                timeoutCount = timeouts.get(),
                errorClass = lastErrorClass,
                errorCode = lastErrorCode,
                failStage = if (outcome == OpOutcome.FAIL || outcome == OpOutcome.PARTIAL) activeStageName else "",
                cancelStage = if (outcome == OpOutcome.CANCEL) activeStageName else "",
                cancelDoneCount = if (outcome == OpOutcome.CANCEL) cancelDoneCount else 0,
                netAtStart = netAtStart,
                meteredAtStart = meteredAtStart,
                tdConnAtStart = tdConnAtStart,
                tdAuthAtStart = tdAuthAtStart,
                batteryStartPct = batteryStart.first,
                batteryEndPct = batteryEnd,
                chargingAtStart = batteryStart.second,
                parallelism = observedPar,
                heapUsedMb = heapUsed,
                heapMaxMb = heapMax,
                stages = finalStages,
                copyMove = cm,
                hashedNameTokens = finalHashedTokens
            )
        )
    }
}
