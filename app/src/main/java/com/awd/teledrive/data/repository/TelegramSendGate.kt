package com.awd.teledrive.data.repository

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Destination classification for TeleEndless beta.6 flood-safe pacing (Option B + Owner Adaptive).
 *
 * Fail-safe default: unknown or unresolved chat metadata always maps to [PUBLIC] (stricter tier).
 */
@Serializable
enum class DestinationTier(
    val wireName: String,
    val bucketCapacity: Double,
    val baseRefillPerMin: Double,
    val startBurstRatePerSec: Double,
    val maxBurstRatePerSec: Double,
    val maxBatchSize: Int,
    val burstConcurrency: Int,
    val sustainedConcurrency: Int
) {
    OWN_PRIVATE(
        wireName = "own_private",
        bucketCapacity = 400.0,
        baseRefillPerMin = 60.0,
        startBurstRatePerSec = 2.0,
        maxBurstRatePerSec = 3.0,
        maxBatchSize = 20,
        burstConcurrency = 2,
        sustainedConcurrency = 1
    ),
    PUBLIC(
        wireName = "public",
        bucketCapacity = 200.0,
        baseRefillPerMin = 30.0,
        startBurstRatePerSec = 1.5,
        maxBurstRatePerSec = 2.0,
        maxBatchSize = 10,
        burstConcurrency = 2,
        sustainedConcurrency = 1
    );

    val baseRefillPerSec: Double get() = baseRefillPerMin / 60.0
}

enum class VolumeStepDownTier(val wireName: String, val refillMultiplier: Double, val burstAllowed: Boolean) {
    NORMAL("normal", 1.0, true),
    STEP_DOWN_1("step_1500", 0.5, false),
    STEP_DOWN_2("step_2500", 0.25, false)
}

@Serializable
data class PersistedBucketState(
    val tokens: Double,
    val lastRefillMs: Long
)

@Serializable
data class PersistedSlotGateState(
    val slot: String,
    val globalBucket: PersistedBucketState,
    val destBuckets: Map<Long, PersistedBucketState> = emptyMap(),
    /** Rolling 60-minute cross-chat item counts keyed by epoch minute (`nowMs / 60_000L`). */
    val rollingMinuteCounts: Map<Long, Int> = emptyMap(),
    /** Persisted exact epoch ms when account-global flood pause ends (NEVER clamped to 900s). */
    val floodUntilMs: Long = 0L,
    /** Raw server-demanded retry_after seconds for the active/last flood event. */
    val lastFloodServerSec: Int = 0,
    /** Source label for countdown diagnostics (e.g. `server_429`, `persisted_restart`, `cooldown_2500`). */
    val floodSource: String = "none",
    /** Persisted 5-minute cool-down pause epoch ms triggered every 250 items above 2,500/hr. */
    val coolDownUntilMs: Long = 0L,
    /** Items sent while above the 2,500/hr threshold since the last 5-minute cool-down. */
    val itemsSinceLastCoolDown: Int = 0,
    /** True if the previous session hit a flood wait -> next session begins with empty bucket. */
    val floodedInLastSession: Boolean = false,
    /** Last recorded flood rate (items/sec) by destination tier wireName. */
    val lastFloodRateByTier: Map<String, Double> = emptyMap()
)

interface SlotGatePersistence {
    fun load(slot: String): PersistedSlotGateState?
    fun save(slot: String, state: PersistedSlotGateState)
    fun clear(slot: String)
}

class InMemorySlotGatePersistence : SlotGatePersistence {
    private val map = HashMap<String, PersistedSlotGateState>()
    @Synchronized override fun load(slot: String): PersistedSlotGateState? = map[slot]
    @Synchronized override fun save(slot: String, state: PersistedSlotGateState) { map[slot] = state }
    @Synchronized override fun clear(slot: String) { map.remove(slot) }
}

class SharedPreferencesSlotGatePersistence(context: Context) : SlotGatePersistence {
    private val prefs = context.applicationContext.getSharedPreferences("teledrive_send_gate_v1", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Synchronized
    override fun load(slot: String): PersistedSlotGateState? {
        val raw = prefs.getString(keyFor(slot), null) ?: return null
        return runCatching { json.decodeFromString<PersistedSlotGateState>(raw) }.getOrNull()
    }

    @Synchronized
    override fun save(slot: String, state: PersistedSlotGateState) {
        val encoded = runCatching { json.encodeToString(state) }.getOrNull() ?: return
        // commit() guarantees floodUntil survives an immediate swipe-kill / process exit.
        prefs.edit().putString(keyFor(slot), encoded).commit()
    }

    @Synchronized
    override fun clear(slot: String) {
        prefs.edit().remove(keyFor(slot)).commit()
    }

    private fun keyFor(slot: String): String = "gate_${slot.ifBlank { "default" }}"
}

/**
 * Per-job runtime pacing & recovery state attached to a single Copy/Move execution while sharing
 * the account-global [TelegramSendGate].
 */
class JobPacingContext(
    val jobId: String,
    val tier: DestinationTier
) {
    @Volatile var adaptiveBurstRatePerSec: Double = tier.startBurstRatePerSec
    @Volatile var lastRampAtMs: Long = 0L
    @Volatile var confirmLatencyEmaMs: Double = 800.0
    @Volatile var confirmLatencyBaselineMs: Double = 800.0
    @Volatile var latencyBrakeActive: Boolean = false
    @Volatile var latencyBrakeSevere: Boolean = false
    @Volatile var cleanConfirmStreakAfterBrake: Int = 0
    @Volatile var cleanLatencySinceMs: Long = 0L
    @Volatile var floodCountInJob: Int = 0
    @Volatile var burstDisabledForJob: Boolean = false
    @Volatile var postFloodRefillFactor: Double = 1.0
    @Volatile var postFloodBatchCap: Int = tier.maxBatchSize
    @Volatile var cleanItemsSinceLastRecoveryStep: Int = 0
    @Volatile var lastRecoveryStepAtMs: Long = 0L
    @Volatile var itemsDispatchedBeforeFirstFlood: Int = 0
    @Volatile var lastFloodWaitServerSec: Int = 0
    @Volatile var lastFloodUntilMs: Long = 0L
    @Volatile var lastResumeRatePerSec: Double = 0.0
    @Volatile var lastCountdownSource: String = "none"
    @Volatile var observedPeakConcurrency: Int = 0
    @Volatile var observedMaxBatch: Int = 0
    @Volatile var peerFloodHit: Boolean = false
    @Volatile var floodLimitExceeded: Boolean = false
}

/**
 * Snapshot of current wait state on an account slot (flood wait or hourly cool-down).
 */
data class GateWaitStatus(
    val remainingSec: Int,
    val untilEpochMs: Long,
    val isCoolDown: Boolean,
    val source: String
)

/**
 * Reservation decision returned by [TelegramSendGate.reserveForItems].
 */
data class GateReservation(
    val waitMs: Long,
    val effectiveRatePerSec: Double,
    val maxBatchAllowed: Int,
    val maxConcurrencyAllowed: Int,
    val volumeTier: VolumeStepDownTier,
    val burstMode: Boolean,
    val floodWaitStatus: GateWaitStatus? = null
)

/**
 * Account-global, persistent, flood-safe Telegram Send Gate for TeleEndless beta.6.
 *
 * Enforces:
 * 1. Dual token buckets (Account-Global 400/60min + Per-Destination Own 400/60min or Public 200/30min)
 *    persisted across jobs and app restarts. Cost = 1 token per item (never 1 per RPC).
 * 2. Owner Final Adaptive burst pacing: start 2.0/s (own) / 1.5/s (public), +0.25/s per 30s clean
 *    up to 3.0/s (own) / 2.0/s (public), with proactive confirm-latency EMA brake.
 * 3. Rolling 60-minute cross-chat volume step-downs:
 *    - >= 1,500/hr -> refill halves, burst off
 *    - >= 2,500/hr -> refill quarters + 5-min cool-down every 250 items
 * 4. Strict flood gate: exact `X + max(30s, 10%X) + jitter(1..5s)` persisted without 900s clamp;
 *    zero sends/probes during wait; auto-resume <= 30 min (Q2=A), pause > 30 min; half-rate resume
 *    with 1-item trial batch; 2nd flood quarter-rate; 3rd flood or PEER_FLOOD stops job.
 * 5. Bounded in-flight send RPC concurrency: max 2 in burst, max 1 in sustained/stepped-down/post-flood,
 *    with permits always released before sleeping on flood/cool-down.
 */
class TelegramSendGate(
    private val persistence: SlotGatePersistence,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val jitterSecProvider: () -> Int = { Random.nextInt(1, 6) }
) {
    companion object {
        const val GLOBAL_BUCKET_CAPACITY: Double = 400.0
        const val GLOBAL_BASE_REFILL_PER_MIN: Double = 60.0
        const val STEP_DOWN_1_THRESHOLD_PER_HOUR: Int = 1_500
        const val STEP_DOWN_2_THRESHOLD_PER_HOUR: Int = 2_500
        const val COOLDOWN_EVERY_ITEMS: Int = 250
        const val COOLDOWN_DURATION_MS: Long = 5L * 60L * 1000L // 5 minutes
        const val AUTO_RESUME_MAX_WAIT_SEC: Int = 30 * 60 // 30 minutes (Q2=A)
        const val MAX_AUTO_FLOOD_RESUMES_PER_JOB: Int = 3
        const val ADAPTIVE_RAMP_INTERVAL_MS: Long = 30_000L
        const val ADAPTIVE_RAMP_STEP_PER_SEC: Double = 0.25
        const val LATENCY_SOFT_BRAKE_MS: Double = 2_500.0
        const val LATENCY_HARD_BRAKE_MS: Double = 5_000.0
        const val RECOVERY_STEP_ITEMS: Int = 500
        const val RECOVERY_STEP_WINDOW_MS: Long = 10L * 60L * 1000L // 10 minutes
        const val POST_FLOOD_MAX_BATCH: Int = 10
        const val MAX_NON_FLOOD_ATTEMPTS: Int = 5

        /**
         * Pure formula for flood pause duration: `X + max(30s, ceil(10% of X)) + jitter(1..5s)`.
         * NEVER clamped to 900s!
         */
        fun computeFloodPauseSec(serverRetryAfterSec: Int, jitterSec: Int = 2): Int {
            val safeX = serverRetryAfterSec.coerceAtLeast(1)
            val margin = max(30, ceil(safeX * 0.10).toInt())
            val jitter = jitterSec.coerceIn(0, 5)
            return safeX + margin + jitter
        }

        /**
         * Non-flood transient error exponential backoff: 2s, 4s, 8s, 16s, 32s (cap 60s) + jitter.
         */
        fun computeNonFloodBackoffMs(attempt: Int, jitterMs: Long = Random.nextLong(150L, 650L)): Long {
            val shift = (attempt - 1).coerceIn(0, 5)
            val base = (2_000L shl shift).coerceAtMost(60_000L)
            return (base + jitterMs.coerceIn(0L, 1_500L)).coerceAtMost(60_000L)
        }

        /**
         * Classifies destination chat into [DestinationTier.OWN_PRIVATE] vs [DestinationTier.PUBLIC].
         * Fail-safe: missing chat info defaults to [DestinationTier.PUBLIC].
         */
        fun classifyDestination(
            destChatId: Long,
            savedMessagesChatId: Long,
            isPrivateChat: Boolean?,
            hasPublicUsername: Boolean?
        ): DestinationTier {
            if (savedMessagesChatId != 0L && destChatId == savedMessagesChatId) {
                return DestinationTier.OWN_PRIVATE
            }
            if (isPrivateChat == true) {
                return DestinationTier.OWN_PRIVATE
            }
            if (isPrivateChat == false && hasPublicUsername == false) {
                // Private/owned channel or private group (no public @username)
                return DestinationTier.OWN_PRIVATE
            }
            // Public channel/group OR unresolved chat metadata -> fail-safe stricter tier
            return DestinationTier.PUBLIC
        }

        /**
         * Formats countdown duration cleanly (`4m 12s` or `45s` or `1h 05m`).
         */
        fun formatWaitCountdown(seconds: Int): String {
            val s = seconds.coerceAtLeast(0)
            val h = s / 3600
            val m = (s % 3600) / 60
            val rem = s % 60
            return when {
                h > 0 -> "${h}h ${m}m ${rem}s"
                m > 0 -> "${m}m ${rem}s"
                else -> "${rem}s"
            }
        }
    }

    private class MutableBucket(
        var tokens: Double,
        var lastRefillMs: Long
    ) {
        fun refill(nowMs: Long, capacity: Double, refillPerMin: Double) {
            if (nowMs <= lastRefillMs) return
            val elapsedMin = (nowMs - lastRefillMs).toDouble() / 60_000.0
            tokens = min(capacity, tokens + elapsedMin * refillPerMin)
            lastRefillMs = nowMs
        }

        fun toPersisted(): PersistedBucketState = PersistedBucketState(tokens = tokens, lastRefillMs = lastRefillMs)
    }

    private class SlotRuntime(
        val slot: String,
        val globalBucket: MutableBucket,
        val destBuckets: HashMap<Long, MutableBucket>,
        val rollingMinuteCounts: HashMap<Long, Int>,
        var floodUntilMs: Long,
        var lastFloodServerSec: Int,
        var floodSource: String,
        var coolDownUntilMs: Long,
        var itemsSinceLastCoolDown: Int,
        var floodedInLastSession: Boolean,
        val lastFloodRateByTier: HashMap<String, Double>,
        var nextDispatchAtMs: Long = 0L,
        var activeSendRpcs: Int = 0,
        var peakSendRpcs: Int = 0,
        var currentPermitLimit: Int = 2,
        val permitWaiters: ArrayDeque<CompletableDeferred<Unit>> = ArrayDeque(),
        var dirtySaves: Int = 0,
        var lastPersistedAtMs: Long = 0L
    ) {
        fun toPersisted(): PersistedSlotGateState = PersistedSlotGateState(
            slot = slot,
            globalBucket = globalBucket.toPersisted(),
            destBuckets = destBuckets.entries
                .sortedByDescending { it.value.lastRefillMs }
                .take(32)
                .associate { it.key to it.value.toPersisted() },
            rollingMinuteCounts = HashMap(rollingMinuteCounts),
            floodUntilMs = floodUntilMs,
            lastFloodServerSec = lastFloodServerSec,
            floodSource = floodSource,
            coolDownUntilMs = coolDownUntilMs,
            itemsSinceLastCoolDown = itemsSinceLastCoolDown,
            floodedInLastSession = floodedInLastSession,
            lastFloodRateByTier = HashMap(lastFloodRateByTier)
        )
    }

    private val lock = Any()
    private val slots = HashMap<String, SlotRuntime>()

    private fun slotRuntimeLocked(rawSlot: String, nowMs: Long): SlotRuntime {
        val clean = rawSlot.ifBlank { "default" }
        slots[clean]?.let { return it }
        val loaded = persistence.load(clean)
        val runtime = if (loaded != null) {
            val destMap = HashMap<Long, MutableBucket>()
            for ((cid, b) in loaded.destBuckets) {
                destMap[cid] = MutableBucket(
                    tokens = if (loaded.floodedInLastSession && loaded.floodUntilMs > nowMs) 0.0 else b.tokens.coerceAtLeast(0.0),
                    lastRefillMs = b.lastRefillMs.coerceAtLeast(0L)
                )
            }
            val startTokens = if (loaded.floodedInLastSession) {
                0.0
            } else {
                loaded.globalBucket.tokens.coerceIn(0.0, GLOBAL_BUCKET_CAPACITY)
            }
            val startRefillMs = if (loaded.floodedInLastSession) {
                max(loaded.globalBucket.lastRefillMs, loaded.floodUntilMs)
            } else {
                loaded.globalBucket.lastRefillMs
            }
            SlotRuntime(
                slot = clean,
                globalBucket = MutableBucket(startTokens, startRefillMs),
                destBuckets = destMap,
                rollingMinuteCounts = HashMap(loaded.rollingMinuteCounts),
                floodUntilMs = loaded.floodUntilMs,
                lastFloodServerSec = loaded.lastFloodServerSec,
                floodSource = if (loaded.floodUntilMs > nowMs) "persisted_restart" else loaded.floodSource,
                coolDownUntilMs = loaded.coolDownUntilMs,
                itemsSinceLastCoolDown = loaded.itemsSinceLastCoolDown,
                floodedInLastSession = loaded.floodedInLastSession,
                lastFloodRateByTier = HashMap(loaded.lastFloodRateByTier),
                lastPersistedAtMs = nowMs
            )
        } else {
            SlotRuntime(
                slot = clean,
                globalBucket = MutableBucket(GLOBAL_BUCKET_CAPACITY, nowMs),
                destBuckets = HashMap(),
                rollingMinuteCounts = HashMap(),
                floodUntilMs = 0L,
                lastFloodServerSec = 0,
                floodSource = "none",
                coolDownUntilMs = 0L,
                itemsSinceLastCoolDown = 0,
                floodedInLastSession = false,
                lastFloodRateByTier = HashMap(),
                lastPersistedAtMs = nowMs
            )
        }
        slots[clean] = runtime
        return runtime
    }

    private fun pruneAndSumRollingHourLocked(rt: SlotRuntime, nowMs: Long): Int {
        val currentMinute = nowMs / 60_000L
        val cutoffMinute = currentMinute - 59L
        val it = rt.rollingMinuteCounts.entries.iterator()
        var total = 0
        while (it.hasNext()) {
            val e = it.next()
            if (e.key < cutoffMinute) {
                it.remove()
            } else {
                total += e.value.coerceAtLeast(0)
            }
        }
        return total
    }

    private fun volumeTierForLocked(rt: SlotRuntime, nowMs: Long): VolumeStepDownTier {
        val hourVol = pruneAndSumRollingHourLocked(rt, nowMs)
        return when {
            hourVol >= STEP_DOWN_2_THRESHOLD_PER_HOUR -> VolumeStepDownTier.STEP_DOWN_2
            hourVol >= STEP_DOWN_1_THRESHOLD_PER_HOUR -> VolumeStepDownTier.STEP_DOWN_1
            else -> VolumeStepDownTier.NORMAL
        }
    }

    private fun destBucketLocked(rt: SlotRuntime, destChatId: Long, tier: DestinationTier, nowMs: Long): MutableBucket {
        return rt.destBuckets.getOrPut(destChatId) {
            val initial = if (rt.floodedInLastSession) 0.0 else tier.bucketCapacity
            MutableBucket(initial, nowMs)
        }
    }

    private fun persistLocked(rt: SlotRuntime, nowMs: Long, force: Boolean) {
        rt.dirtySaves++
        if (force || rt.dirtySaves >= 5 || nowMs - rt.lastPersistedAtMs >= 5_000L) {
            rt.dirtySaves = 0
            rt.lastPersistedAtMs = nowMs
            persistence.save(rt.slot, rt.toPersisted())
        }
    }

    /** Returns active flood or cool-down wait status for [slot], or null if gate is open. */
    fun activeWaitStatus(slot: String, nowMs: Long = clockMs()): GateWaitStatus? = synchronized(lock) {
        val rt = slotRuntimeLocked(slot, nowMs)
        val floodRemMs = rt.floodUntilMs - nowMs
        if (floodRemMs > 0L) {
            return GateWaitStatus(
                remainingSec = ((floodRemMs + 999L) / 1000L).toInt().coerceAtLeast(1),
                untilEpochMs = rt.floodUntilMs,
                isCoolDown = false,
                source = rt.floodSource.ifBlank { "server_429" }
            )
        }
        val coolRemMs = rt.coolDownUntilMs - nowMs
        if (coolRemMs > 0L) {
            return GateWaitStatus(
                remainingSec = ((coolRemMs + 999L) / 1000L).toInt().coerceAtLeast(1),
                untilEpochMs = rt.coolDownUntilMs,
                isCoolDown = true,
                source = "cooldown_2500"
            )
        }
        null
    }

    fun floodUntilMs(slot: String): Long = synchronized(lock) {
        slotRuntimeLocked(slot, clockMs()).floodUntilMs
    }

    fun rollingHourCount(slot: String, nowMs: Long = clockMs()): Int = synchronized(lock) {
        val rt = slotRuntimeLocked(slot, nowMs)
        pruneAndSumRollingHourLocked(rt, nowMs)
    }

    fun availableTokens(slot: String, destChatId: Long, tier: DestinationTier, nowMs: Long = clockMs()): Double = synchronized(lock) {
        val rt = slotRuntimeLocked(slot, nowMs)
        val volTier = volumeTierForLocked(rt, nowMs)
        val globalRefill = GLOBAL_BASE_REFILL_PER_MIN * volTier.refillMultiplier
        val destRefill = tier.baseRefillPerMin * volTier.refillMultiplier
        rt.globalBucket.refill(nowMs, GLOBAL_BUCKET_CAPACITY, globalRefill)
        val db = destBucketLocked(rt, destChatId, tier, nowMs)
        db.refill(nowMs, tier.bucketCapacity, destRefill)
        min(rt.globalBucket.tokens, db.tokens)
    }

    /**
     * Evaluates current recommended batch cap & concurrency for [jobCtx] without spending tokens.
     */
    fun currentPlanLimits(
        slot: String,
        destChatId: Long,
        jobCtx: JobPacingContext,
        nowMs: Long = clockMs()
    ): Pair<Int, Int> = synchronized(lock) {
        val rt = slotRuntimeLocked(slot, nowMs)
        val volTier = volumeTierForLocked(rt, nowMs)
        val globalRefill = GLOBAL_BASE_REFILL_PER_MIN * volTier.refillMultiplier
        val destRefill = jobCtx.tier.baseRefillPerMin * volTier.refillMultiplier
        rt.globalBucket.refill(nowMs, GLOBAL_BUCKET_CAPACITY, globalRefill)
        val db = destBucketLocked(rt, destChatId, jobCtx.tier, nowMs)
        db.refill(nowMs, jobCtx.tier.bucketCapacity, destRefill)
        val tokens = min(rt.globalBucket.tokens, db.tokens)

        val burstActive = volTier.burstAllowed &&
            !jobCtx.burstDisabledForJob &&
            !rt.floodedInLastSession &&
            !jobCtx.latencyBrakeSevere &&
            tokens >= 2.0

        val baseMaxBatch = when {
            jobCtx.floodCountInJob > 0 -> jobCtx.postFloodBatchCap.coerceIn(1, min(POST_FLOOD_MAX_BATCH, jobCtx.tier.maxBatchSize))
            jobCtx.latencyBrakeSevere -> (jobCtx.tier.maxBatchSize / 4).coerceAtLeast(2)
            jobCtx.latencyBrakeActive -> (jobCtx.tier.maxBatchSize / 2).coerceAtLeast(4)
            !burstActive -> min(10, jobCtx.tier.maxBatchSize)
            else -> jobCtx.tier.maxBatchSize
        }
        val concurrency = if (burstActive) jobCtx.tier.burstConcurrency else jobCtx.tier.sustainedConcurrency
        baseMaxBatch to concurrency
    }

    /**
     * Gate check + per-item token reservation + spacing calculation.
     *
     * If a flood wait or cool-down is currently active, returns [GateReservation.floodWaitStatus]
     * without deducting tokens so the caller waits outside concurrency permits.
     */
    fun reserveForItems(
        slot: String,
        destChatId: Long,
        itemCount: Int,
        jobCtx: JobPacingContext,
        nowMs: Long = clockMs()
    ): GateReservation = synchronized(lock) {
        val safeItems = itemCount.coerceAtLeast(1)
        val rt = slotRuntimeLocked(slot, nowMs)
        val activeWait = activeWaitStatusLocked(rt, nowMs)
        if (activeWait != null) {
            jobCtx.lastCountdownSource = activeWait.source
            return GateReservation(
                waitMs = (activeWait.untilEpochMs - nowMs).coerceAtLeast(1L),
                effectiveRatePerSec = 0.0,
                maxBatchAllowed = 1,
                maxConcurrencyAllowed = 1,
                volumeTier = volumeTierForLocked(rt, nowMs),
                burstMode = false,
                floodWaitStatus = activeWait
            )
        }

        val volTier = volumeTierForLocked(rt, nowMs)
        val globalRefillPerMin = GLOBAL_BASE_REFILL_PER_MIN * volTier.refillMultiplier * jobCtx.postFloodRefillFactor
        val destRefillPerMin = jobCtx.tier.baseRefillPerMin * volTier.refillMultiplier * jobCtx.postFloodRefillFactor
        val effectiveRefillPerMin = min(globalRefillPerMin, destRefillPerMin).coerceAtLeast(4.0)
        val effectiveRefillPerSec = effectiveRefillPerMin / 60.0

        rt.globalBucket.refill(nowMs, GLOBAL_BUCKET_CAPACITY, globalRefillPerMin)
        val db = destBucketLocked(rt, destChatId, jobCtx.tier, nowMs)
        db.refill(nowMs, jobCtx.tier.bucketCapacity, destRefillPerMin)

        // Check adaptive 30s clean ramp when eligible
        if (jobCtx.lastRampAtMs == 0L) {
            jobCtx.lastRampAtMs = nowMs
        } else if (
            volTier.burstAllowed &&
            !jobCtx.burstDisabledForJob &&
            !jobCtx.latencyBrakeActive &&
            !jobCtx.latencyBrakeSevere &&
            nowMs - jobCtx.lastRampAtMs >= ADAPTIVE_RAMP_INTERVAL_MS
        ) {
            val steps = ((nowMs - jobCtx.lastRampAtMs) / ADAPTIVE_RAMP_INTERVAL_MS).toInt().coerceAtLeast(1)
            jobCtx.adaptiveBurstRatePerSec = (jobCtx.adaptiveBurstRatePerSec + steps * ADAPTIVE_RAMP_STEP_PER_SEC)
                .coerceAtMost(jobCtx.tier.maxBurstRatePerSec)
            jobCtx.lastRampAtMs = nowMs
        }

        val minAvailable = min(rt.globalBucket.tokens, db.tokens)
        val canBurst = volTier.burstAllowed &&
            !jobCtx.burstDisabledForJob &&
            !rt.floodedInLastSession &&
            !jobCtx.latencyBrakeSevere &&
            minAvailable >= safeItems.toDouble()

        val effectiveRatePerSec = if (canBurst) {
            jobCtx.adaptiveBurstRatePerSec.coerceIn(effectiveRefillPerSec, jobCtx.tier.maxBurstRatePerSec)
        } else {
            effectiveRefillPerSec
        }

        // Token wait if bucket is below requested items
        val globalDeficit = (safeItems.toDouble() - rt.globalBucket.tokens).coerceAtLeast(0.0)
        val destDeficit = (safeItems.toDouble() - db.tokens).coerceAtLeast(0.0)
        val globalTokenWaitMs = if (globalDeficit > 0.0) ceil((globalDeficit / (globalRefillPerMin / 60.0)) * 1000.0).toLong() else 0L
        val destTokenWaitMs = if (destDeficit > 0.0) ceil((destDeficit / (destRefillPerMin / 60.0)) * 1000.0).toLong() else 0L
        val tokenWaitMs = max(globalTokenWaitMs, destTokenWaitMs)

        // Spacing rule: next batch start >= previous start + (items / effectiveRatePerSec)
        val scheduledStartMs = max(nowMs + tokenWaitMs, rt.nextDispatchAtMs)
        val spacingDurationMs = ceil((safeItems.toDouble() / effectiveRatePerSec) * 1000.0).toLong().coerceAtLeast(100L)
        rt.nextDispatchAtMs = scheduledStartMs + spacingDurationMs

        // Deduct 1 token per item from BOTH buckets (never below -safeItems to avoid debt runaway)
        rt.globalBucket.tokens = (rt.globalBucket.tokens - safeItems.toDouble()).coerceAtLeast(0.0)
        db.tokens = (db.tokens - safeItems.toDouble()).coerceAtLeast(0.0)

        // Update rolling 60-minute volume ledger
        val minuteKey = scheduledStartMs / 60_000L
        rt.rollingMinuteCounts[minuteKey] = (rt.rollingMinuteCounts[minuteKey] ?: 0) + safeItems
        val newHourVol = pruneAndSumRollingHourLocked(rt, scheduledStartMs)

        // Trigger 5-minute cool-down every 250 items once above 2,500/hr
        if (newHourVol >= STEP_DOWN_2_THRESHOLD_PER_HOUR) {
            rt.itemsSinceLastCoolDown += safeItems
            if (rt.itemsSinceLastCoolDown >= COOLDOWN_EVERY_ITEMS) {
                rt.itemsSinceLastCoolDown -= COOLDOWN_EVERY_ITEMS
                rt.coolDownUntilMs = max(rt.coolDownUntilMs, scheduledStartMs + spacingDurationMs + COOLDOWN_DURATION_MS)
            }
        } else {
            rt.itemsSinceLastCoolDown = 0
        }

        if (jobCtx.floodCountInJob == 0) {
            jobCtx.itemsDispatchedBeforeFirstFlood += safeItems
        }
        if (safeItems > jobCtx.observedMaxBatch) {
            jobCtx.observedMaxBatch = safeItems
        }

        val maxConc = if (canBurst) jobCtx.tier.burstConcurrency else jobCtx.tier.sustainedConcurrency
        rt.currentPermitLimit = maxConc
        val maxBatch = when {
            jobCtx.floodCountInJob > 0 -> jobCtx.postFloodBatchCap.coerceIn(1, min(POST_FLOOD_MAX_BATCH, jobCtx.tier.maxBatchSize))
            jobCtx.latencyBrakeSevere -> (jobCtx.tier.maxBatchSize / 4).coerceAtLeast(2)
            jobCtx.latencyBrakeActive -> (jobCtx.tier.maxBatchSize / 2).coerceAtLeast(4)
            !canBurst -> min(10, jobCtx.tier.maxBatchSize)
            else -> jobCtx.tier.maxBatchSize
        }

        persistLocked(rt, nowMs, force = newHourVol >= STEP_DOWN_1_THRESHOLD_PER_HOUR)

        GateReservation(
            waitMs = (scheduledStartMs - nowMs).coerceAtLeast(0L),
            effectiveRatePerSec = effectiveRatePerSec,
            maxBatchAllowed = maxBatch,
            maxConcurrencyAllowed = maxConc,
            volumeTier = volTier,
            burstMode = canBurst,
            floodWaitStatus = null
        )
    }

    /**
     * Records a non-item control/delete RPC into the same slot pacing budget (e.g. Move source delete
     * checkpoint or caption edit) so deletes never burst outside account limits.
     */
    fun reserveControlRpcDelayMs(slot: String, destChatId: Long, tier: DestinationTier, weightItems: Int = 1, nowMs: Long = clockMs()): Long =
        synchronized(lock) {
            val rt = slotRuntimeLocked(slot, nowMs)
            val wait = activeWaitStatusLocked(rt, nowMs)
            if (wait != null) return (wait.untilEpochMs - nowMs).coerceAtLeast(1L)
            val volTier = volumeTierForLocked(rt, nowMs)
            val ratePerSec = (min(GLOBAL_BASE_REFILL_PER_MIN, tier.baseRefillPerMin) * volTier.refillMultiplier / 60.0).coerceAtLeast(0.25)
            val scheduled = max(nowMs, rt.nextDispatchAtMs)
            val costMs = ceil((weightItems.coerceAtLeast(1) / ratePerSec) * 1000.0).toLong().coerceAtLeast(150L)
            rt.nextDispatchAtMs = scheduled + costMs
            (scheduled - nowMs).coerceAtLeast(0L)
        }

    /**
     * Feeds real Telegram message-confirmation latency (dispatch -> `UpdateMessageSendSucceeded`)
     * into the proactive latency brake and post-flood slow recovery controller.
     */
    fun recordConfirmedItem(
        slot: String,
        jobCtx: JobPacingContext,
        confirmLatencyMs: Long,
        confirmedItemsInBatch: Int = 1,
        nowMs: Long = clockMs()
    ) = synchronized(lock) {
        val safeLatency = confirmLatencyMs.coerceIn(50L, 60_000L).toDouble()
        jobCtx.confirmLatencyEmaMs = (jobCtx.confirmLatencyEmaMs * 0.75) + (safeLatency * 0.25)
        if (safeLatency < jobCtx.confirmLatencyBaselineMs) {
            jobCtx.confirmLatencyBaselineMs = max(500.0, (jobCtx.confirmLatencyBaselineMs * 0.85) + (safeLatency * 0.15))
        }

        val rt = slotRuntimeLocked(slot, nowMs)
        val volTier = volumeTierForLocked(rt, nowMs)
        val floorRate = (min(GLOBAL_BASE_REFILL_PER_MIN, jobCtx.tier.baseRefillPerMin) * volTier.refillMultiplier / 60.0).coerceAtLeast(0.25)

        when {
            jobCtx.confirmLatencyEmaMs >= LATENCY_HARD_BRAKE_MS -> {
                jobCtx.latencyBrakeSevere = true
                jobCtx.latencyBrakeActive = true
                jobCtx.cleanLatencySinceMs = 0L
                jobCtx.adaptiveBurstRatePerSec = floorRate
                jobCtx.lastRampAtMs = nowMs
                rt.currentPermitLimit = jobCtx.tier.sustainedConcurrency
            }
            jobCtx.confirmLatencyEmaMs >= LATENCY_SOFT_BRAKE_MS ||
                (jobCtx.confirmLatencyEmaMs >= 1_500.0 && jobCtx.confirmLatencyEmaMs >= jobCtx.confirmLatencyBaselineMs * 2.0) -> {
                jobCtx.latencyBrakeActive = true
                jobCtx.latencyBrakeSevere = false
                jobCtx.cleanLatencySinceMs = 0L
                jobCtx.adaptiveBurstRatePerSec = max(floorRate, jobCtx.adaptiveBurstRatePerSec * 0.70)
                jobCtx.lastRampAtMs = nowMs
            }
            jobCtx.confirmLatencyEmaMs < 1_500.0 -> {
                if (jobCtx.latencyBrakeActive || jobCtx.latencyBrakeSevere) {
                    if (jobCtx.cleanLatencySinceMs == 0L) {
                        jobCtx.cleanLatencySinceMs = nowMs
                    } else if (nowMs - jobCtx.cleanLatencySinceMs >= ADAPTIVE_RAMP_INTERVAL_MS) {
                        jobCtx.latencyBrakeSevere = false
                        jobCtx.latencyBrakeActive = false
                        jobCtx.lastRampAtMs = nowMs
                    }
                }
            }
        }

        // Post-flood gradual batch & refill recovery
        if (jobCtx.floodCountInJob > 0) {
            if (confirmedItemsInBatch >= 1 && jobCtx.postFloodBatchCap < min(POST_FLOOD_MAX_BATCH, jobCtx.tier.maxBatchSize)) {
                jobCtx.cleanConfirmStreakAfterBrake++
                if (jobCtx.cleanConfirmStreakAfterBrake >= 2) {
                    jobCtx.cleanConfirmStreakAfterBrake = 0
                    val nextBatch = when {
                        jobCtx.postFloodBatchCap < 2 -> 2
                        jobCtx.postFloodBatchCap < 4 -> 4
                        jobCtx.postFloodBatchCap < 6 -> 6
                        jobCtx.postFloodBatchCap < 8 -> 8
                        else -> min(POST_FLOOD_MAX_BATCH, jobCtx.tier.maxBatchSize)
                    }
                    jobCtx.postFloodBatchCap = nextBatch.coerceAtMost(jobCtx.tier.maxBatchSize)
                }
            }
            jobCtx.cleanItemsSinceLastRecoveryStep += confirmedItemsInBatch.coerceAtLeast(1)
            if (jobCtx.lastRecoveryStepAtMs == 0L) jobCtx.lastRecoveryStepAtMs = nowMs
            if (
                jobCtx.cleanItemsSinceLastRecoveryStep >= RECOVERY_STEP_ITEMS &&
                nowMs - jobCtx.lastRecoveryStepAtMs >= RECOVERY_STEP_WINDOW_MS &&
                jobCtx.postFloodRefillFactor < 1.0
            ) {
                jobCtx.cleanItemsSinceLastRecoveryStep = 0
                jobCtx.lastRecoveryStepAtMs = nowMs
                jobCtx.postFloodRefillFactor = min(1.0, jobCtx.postFloodRefillFactor + 0.10)
            }
        } else if (rt.floodedInLastSession && jobCtx.itemsDispatchedBeforeFirstFlood >= 50) {
            // Clean run clears prior-session flood flag after sustained clean traffic
            rt.floodedInLastSession = false
            persistLocked(rt, nowMs, force = false)
        }
    }

    /**
     * Records a real Telegram flood signal (`FLOOD_WAIT_X`, `429`, `SLOWMODE_WAIT_X`, or
     * `MessageSendingStateFailed.retryAfter`).
     *
     * Immediately closes the account-global gate for `X + max(30s, 10%X) + jitter`, persists to
     * disk, empties buckets, disables burst for the rest of [jobCtx], halves recovery refill rate,
     * and sets trial batch size to `1`.
     *
     * @return [FloodHandlingVerdict] telling the caller whether to wait & auto-resume (<= 30m)
     *         or pause the job honestly (> 30m or >= 3 floods in this job).
     */
    fun recordFloodWait(
        slot: String,
        destChatId: Long,
        serverRetryAfterSec: Int,
        jobCtx: JobPacingContext?,
        source: String = "server_429",
        nowMs: Long = clockMs()
    ): FloodHandlingVerdict = synchronized(lock) {
        val rt = slotRuntimeLocked(slot, nowMs)
        val pauseSec = computeFloodPauseSec(serverRetryAfterSec, jitterSecProvider())
        val untilMs = max(rt.floodUntilMs, nowMs + pauseSec * 1000L)
        rt.floodUntilMs = untilMs
        rt.lastFloodServerSec = serverRetryAfterSec.coerceAtLeast(1)
        rt.floodSource = source
        rt.floodedInLastSession = true
        rt.nextDispatchAtMs = max(rt.nextDispatchAtMs, untilMs)

        // Empty global and destination buckets immediately
        rt.globalBucket.tokens = 0.0
        rt.globalBucket.lastRefillMs = untilMs
        rt.destBuckets.values.forEach {
            it.tokens = 0.0
            it.lastRefillMs = untilMs
        }
        if (jobCtx != null) {
            destBucketLocked(rt, destChatId, jobCtx.tier, untilMs).apply {
                tokens = 0.0
                lastRefillMs = untilMs
            }
            rt.lastFloodRateByTier[jobCtx.tier.wireName] = jobCtx.adaptiveBurstRatePerSec
            jobCtx.floodCountInJob++
            jobCtx.burstDisabledForJob = true
            jobCtx.postFloodBatchCap = 1
            jobCtx.cleanConfirmStreakAfterBrake = 0
            jobCtx.cleanItemsSinceLastRecoveryStep = 0
            jobCtx.lastRecoveryStepAtMs = untilMs
            jobCtx.postFloodRefillFactor = when (jobCtx.floodCountInJob) {
                1 -> 0.50
                2 -> 0.25
                else -> 0.25
            }
            val volTier = volumeTierForLocked(rt, nowMs)
            val resumeRefillPerSec = (min(GLOBAL_BASE_REFILL_PER_MIN, jobCtx.tier.baseRefillPerMin) *
                volTier.refillMultiplier * jobCtx.postFloodRefillFactor / 60.0).coerceAtLeast(0.10)
            jobCtx.adaptiveBurstRatePerSec = resumeRefillPerSec
            jobCtx.lastFloodWaitServerSec = serverRetryAfterSec
            jobCtx.lastFloodUntilMs = untilMs
            jobCtx.lastResumeRatePerSec = resumeRefillPerSec
            jobCtx.lastCountdownSource = source
            rt.currentPermitLimit = jobCtx.tier.sustainedConcurrency
            if (jobCtx.floodCountInJob >= MAX_AUTO_FLOOD_RESUMES_PER_JOB) {
                jobCtx.floodLimitExceeded = true
            }
        } else {
            rt.currentPermitLimit = 1
        }

        persistLocked(rt, nowMs, force = true)

        val totalRemSec = ((untilMs - nowMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        val exceededResumes = (jobCtx?.floodCountInJob ?: 0) >= MAX_AUTO_FLOOD_RESUMES_PER_JOB
        val exceedsAutoResumeCap = totalRemSec > AUTO_RESUME_MAX_WAIT_SEC
        val shouldPauseJob = exceededResumes || exceedsAutoResumeCap
        val pauseMessage = when {
            exceededResumes ->
                "Paused after ${MAX_AUTO_FLOOD_RESUMES_PER_JOB} Telegram rate limits to protect your account (wait ${formatWaitCountdown(totalRemSec)})."
            exceedsAutoResumeCap ->
                "Paused to protect your account · Telegram wait ${formatWaitCountdown(totalRemSec)} (resume once countdown finishes)."
            else -> ""
        }
        FloodHandlingVerdict(
            serverRetryAfterSec = serverRetryAfterSec.coerceAtLeast(1),
            totalWaitSec = totalRemSec,
            floodUntilMs = untilMs,
            shouldPauseJob = shouldPauseJob,
            exceededMaxResumes = exceededResumes,
            pauseReason = pauseMessage
        )
    }

    /**
     * Records a `PEER_FLOOD` hard-stop event: closes slot gate for 24h warning or stops job
     * immediately without retrying so the account is protected.
     */
    fun recordPeerFlood(slot: String, jobCtx: JobPacingContext?, nowMs: Long = clockMs()): String = synchronized(lock) {
        val rt = slotRuntimeLocked(slot, nowMs)
        rt.floodedInLastSession = true
        rt.globalBucket.tokens = 0.0
        rt.globalBucket.lastRefillMs = nowMs
        rt.destBuckets.values.forEach {
            it.tokens = 0.0
            it.lastRefillMs = nowMs
        }
        jobCtx?.peerFloodHit = true
        jobCtx?.burstDisabledForJob = true
        jobCtx?.lastCountdownSource = "peer_flood"
        persistLocked(rt, nowMs, force = true)
        "Stopped to protect your Telegram account (PEER_FLOOD). Please check @SpamBot and avoid bulk transfers for 24+ hours."
    }

    /**
     * Acquires a bounded in-flight send RPC permit (`<= 2` in burst, `<= 1` in sustained/post-flood).
     * Callers MUST release permits before sleeping for any flood wait or cool-down.
     */
    suspend fun <T> withSendPermit(slot: String, jobCtx: JobPacingContext? = null, block: suspend () -> T): T {
        acquirePermit(slot, jobCtx)
        return try {
            block()
        } finally {
            releasePermit(slot)
        }
    }

    private suspend fun acquirePermit(slot: String, jobCtx: JobPacingContext?) {
        var waiter: CompletableDeferred<Unit>? = null
        synchronized(lock) {
            val rt = slotRuntimeLocked(slot, clockMs())
            val limit = rt.currentPermitLimit.coerceIn(1, 2)
            if (rt.activeSendRpcs < limit && rt.permitWaiters.isEmpty()) {
                rt.activeSendRpcs++
                if (rt.activeSendRpcs > rt.peakSendRpcs) rt.peakSendRpcs = rt.activeSendRpcs
                if (jobCtx != null && rt.activeSendRpcs > jobCtx.observedPeakConcurrency) {
                    jobCtx.observedPeakConcurrency = rt.activeSendRpcs
                }
                return
            }
            waiter = CompletableDeferred()
            rt.permitWaiters.addLast(waiter!!)
        }
        try {
            waiter!!.await()
            synchronized(lock) {
                val rt = slotRuntimeLocked(slot, clockMs())
                if (jobCtx != null && rt.activeSendRpcs > jobCtx.observedPeakConcurrency) {
                    jobCtx.observedPeakConcurrency = rt.activeSendRpcs
                }
            }
        } catch (t: Throwable) {
            var granted = false
            synchronized(lock) {
                val rt = slotRuntimeLocked(slot, clockMs())
                if (!rt.permitWaiters.remove(waiter!!)) {
                    granted = waiter!!.isCompleted && !waiter!!.isCancelled
                }
            }
            if (granted) releasePermit(slot)
            throw t
        }
    }

    private fun releasePermit(slot: String) = synchronized(lock) {
        val rt = slotRuntimeLocked(slot, clockMs())
        rt.activeSendRpcs = (rt.activeSendRpcs - 1).coerceAtLeast(0)
        val limit = rt.currentPermitLimit.coerceIn(1, 2)
        while (rt.activeSendRpcs < limit && rt.permitWaiters.isNotEmpty()) {
            val next = rt.permitWaiters.removeFirst()
            if (next.isActive) {
                rt.activeSendRpcs++
                if (rt.activeSendRpcs > rt.peakSendRpcs) rt.peakSendRpcs = rt.activeSendRpcs
                next.complete(Unit)
            }
        }
    }

    /**
     * Lightweight global flood gate wait for non-Copy/Move send RPCs (Uploads, Gallery Backup,
     * Vault sends, Cloud Manifest sync) so they never hammer Telegram while an account-wide
     * `floodUntil` lock is active.
     */
    suspend fun awaitGlobalFloodGateOnly(
        slot: String,
        isStopped: () -> Boolean = { false }
    ) {
        while (!isStopped()) {
            val wait = activeWaitStatus(slot) ?: return
            if (wait.isCoolDown) return // Hourly cross-chat cool-down only applies to bulk Copy/Move
            val remMs = (wait.untilEpochMs - clockMs()).coerceAtLeast(0L)
            if (remMs <= 0L) return
            delay(min(remMs, 1_000L))
        }
    }

    /**
     * Honest ETA estimator that accounts for remaining burst tokens, sustained refill rate,
     * rolling-hour step-downs (1,500/hr & 2,500/hr), and 5-minute cool-downs every 250 items.
     */
    fun estimateRemainingSec(
        slot: String,
        destChatId: Long,
        remainingItems: Int,
        jobCtx: JobPacingContext,
        nowMs: Long = clockMs()
    ): Int = synchronized(lock) {
        if (remainingItems <= 0) return 0
        val rt = slotRuntimeLocked(slot, nowMs)
        var hourVol = pruneAndSumRollingHourLocked(rt, nowMs)
        val volTier = volumeTierForLocked(rt, nowMs)
        val gRefill = GLOBAL_BASE_REFILL_PER_MIN * volTier.refillMultiplier * jobCtx.postFloodRefillFactor
        val dRefill = jobCtx.tier.baseRefillPerMin * volTier.refillMultiplier * jobCtx.postFloodRefillFactor
        rt.globalBucket.refill(nowMs, GLOBAL_BUCKET_CAPACITY, gRefill)
        val db = destBucketLocked(rt, destChatId, jobCtx.tier, nowMs)
        db.refill(nowMs, jobCtx.tier.bucketCapacity, dRefill)

        var left = remainingItems
        var totalSec = 0.0
        val wait = activeWaitStatusLocked(rt, nowMs)
        if (wait != null) totalSec += wait.remainingSec

        // Phase 1: remaining burst tokens (if eligible)
        val availTokens = min(rt.globalBucket.tokens, db.tokens)
        val canBurst = volTier.burstAllowed && !jobCtx.burstDisabledForJob && !rt.floodedInLastSession && !jobCtx.latencyBrakeSevere
        val baseRefillPerSec = (min(GLOBAL_BASE_REFILL_PER_MIN, jobCtx.tier.baseRefillPerMin) * jobCtx.postFloodRefillFactor / 60.0)
            .coerceAtLeast(0.15)
        if (canBurst && availTokens >= 1.0 && hourVol < STEP_DOWN_1_THRESHOLD_PER_HOUR) {
            val burstRate = jobCtx.adaptiveBurstRatePerSec.coerceIn(baseRefillPerSec + 0.1, jobCtx.tier.maxBurstRatePerSec)
            val netDrainPerSec = (burstRate - baseRefillPerSec).coerceAtLeast(0.1)
            val maxBurstDurationSec = availTokens / netDrainPerSec
            val maxBurstItems = floor(maxBurstDurationSec * burstRate).toInt()
            val burstItems = minOf(left, maxBurstItems, (STEP_DOWN_1_THRESHOLD_PER_HOUR - hourVol).coerceAtLeast(0))
            if (burstItems > 0) {
                totalSec += burstItems / burstRate
                left -= burstItems
                hourVol += burstItems
            }
        }

        // Phase 2: sustained normal up to 1,500/hr
        if (left > 0 && hourVol < STEP_DOWN_1_THRESHOLD_PER_HOUR) {
            val take = min(left, STEP_DOWN_1_THRESHOLD_PER_HOUR - hourVol)
            totalSec += take / baseRefillPerSec
            left -= take
            hourVol += take
        }

        // Phase 3: step-down 1 (1,500..2,500/hr at 0.5x refill)
        if (left > 0 && hourVol < STEP_DOWN_2_THRESHOLD_PER_HOUR) {
            val take = min(left, STEP_DOWN_2_THRESHOLD_PER_HOUR - hourVol)
            totalSec += take / (baseRefillPerSec * 0.5)
            left -= take
            hourVol += take
        }

        // Phase 4: step-down 2 (>2,500/hr at 0.25x refill + 5m cooldown every 250 items)
        if (left > 0) {
            totalSec += left / (baseRefillPerSec * 0.25)
            val coolDowns = ((rt.itemsSinceLastCoolDown + left - 1) / COOLDOWN_EVERY_ITEMS).coerceAtLeast(0)
            totalSec += coolDowns * (COOLDOWN_DURATION_MS / 1000.0)
        }

        ceil(totalSec).toInt().coerceAtLeast(1)
    }

    fun flushPersistence(slot: String) = synchronized(lock) {
        val now = clockMs()
        slots[slot.ifBlank { "default" }]?.let { persistLocked(it, now, force = true) }
    }

    fun resetSlotForLogout(slot: String) = synchronized(lock) {
        val clean = slot.ifBlank { "default" }
        slots.remove(clean)
        persistence.clear(clean)
    }

    private fun activeWaitStatusLocked(rt: SlotRuntime, nowMs: Long): GateWaitStatus? {
        val floodRemMs = rt.floodUntilMs - nowMs
        if (floodRemMs > 0L) {
            return GateWaitStatus(
                remainingSec = ((floodRemMs + 999L) / 1000L).toInt().coerceAtLeast(1),
                untilEpochMs = rt.floodUntilMs,
                isCoolDown = false,
                source = rt.floodSource.ifBlank { "server_429" }
            )
        }
        val coolRemMs = rt.coolDownUntilMs - nowMs
        if (coolRemMs > 0L) {
            return GateWaitStatus(
                remainingSec = ((coolRemMs + 999L) / 1000L).toInt().coerceAtLeast(1),
                untilEpochMs = rt.coolDownUntilMs,
                isCoolDown = true,
                source = "cooldown_2500"
            )
        }
        return null
    }
}

data class FloodHandlingVerdict(
    val serverRetryAfterSec: Int,
    val totalWaitSec: Int,
    val floodUntilMs: Long,
    val shouldPauseJob: Boolean,
    val exceededMaxResumes: Boolean,
    val pauseReason: String
)
