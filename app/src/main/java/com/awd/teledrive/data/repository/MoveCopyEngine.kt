package com.awd.teledrive.data.repository

import com.awd.teledrive.core.TdErrors
import com.awd.teledrive.domain.model.VirtualFolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.Serializable
import org.drinkless.tdlib.TdApi

/**
 * Typed classification for per-item Copy/Move errors so no single-item failure ever aborts a whole
 * job or surfaces an opaque crash.
 */
@Serializable
enum class MoveCopyErrorKind {
    FLOOD_WAIT,
    PEER_FLOOD,
    PROTECTED_CONTENT,
    CAPTION_LIMIT,
    NOT_FOUND,
    PERMISSION_DENIED,
    NETWORK,
    UNSUPPORTED_SPLIT,
    UNKNOWN
}

data class ClassifiedTdError(
    val kind: MoveCopyErrorKind,
    val retryable: Boolean,
    val retryAfterSec: Int? = null,
    val userReason: String
)

/**
 * Job-level terminal/paused status for durable Move/Copy jobs.
 */
@Serializable
enum class MoveCopyJobStatus {
    RUNNING,
    COMPLETED,
    COMPLETED_WITH_SKIPS,
    PAUSED_BY_USER,
    PAUSED_ERROR,
    FAILED_WITH_REASON
}

/**
 * Explicit opt-in offer shown ONLY after a channel-folder Move finishes with 100% verified copies
 * and zero skips. Moving a folder NEVER automatically calls TdApi.DeleteChat on the source channel.
 */
data class ChannelDeleteOffer(
    val channelChatId: Long,
    val channelName: String,
    val movedCount: Int
)

/**
 * Pure, unit-tested building blocks for the redesigned Google Drive-style Copy/Move engine.
 */
object MoveCopyEngine {

    const val MAX_CAPTION_UTF16 = 1024
    const val LARGE_MEDIA_THRESHOLD_BYTES = 50L * 1024L * 1024L // 50 MB
    const val TELEGRAM_MAX_ALBUM_SIZE = 10

    private val PRESERVED_MARKER_REGEX = Regex(
        """(\[TD_SPLIT\|[^\]]*\]|\[VF:[^\]]*\]|\[OTIME:\d+\]|\[ENC\]|\[EMPTY0\])"""
    )

    /**
     * Classifies a TDLib error code/message into a typed [MoveCopyErrorKind] with retry semantics
     * and a plain-language reason shown in the job summary.
     */
    fun classifyTdError(code: Int, message: String?, retryAfterHintSec: Double = 0.0): ClassifiedTdError {
        if (TdErrors.isPeerFlood(message)) {
            return ClassifiedTdError(
                kind = MoveCopyErrorKind.PEER_FLOOD,
                retryable = false,
                retryAfterSec = null,
                userReason = "Telegram account spam limit (PEER_FLOOD). Check @SpamBot and pause bulk operations for 24+ hours."
            )
        }
        if (TdErrors.isPremiumFloodWait(message)) {
            val sec = TdErrors.premiumFloodRetryAfterSec(message, retryAfterHintSec) ?: 5
            return ClassifiedTdError(
                kind = MoveCopyErrorKind.NETWORK,
                retryable = true,
                retryAfterSec = sec,
                userReason = "Telegram file-transfer bandwidth wait (${sec}s)"
            )
        }
        val retrySec = TdErrors.retryAfterSec(code, message, retryAfterHintSec)
        if (retrySec != null || code == 429) {
            val sec = retrySec ?: 5
            return ClassifiedTdError(
                kind = MoveCopyErrorKind.FLOOD_WAIT,
                retryable = true,
                retryAfterSec = sec,
                userReason = "Telegram rate limit (wait ${sec}s)"
            )
        }
        val norm = message.orEmpty().uppercase().replace('_', ' ').replace('\u2019', '\'')
        return when {
            norm.contains("PROTECTED CONTENT") ||
                norm.contains("CHAT FORWARDS RESTRICTED") ||
                norm.contains("MESSAGE COPY FORBIDDEN") ||
                norm.contains("FORWARDS RESTRICTED") -> ClassifiedTdError(
                kind = MoveCopyErrorKind.PROTECTED_CONTENT,
                retryable = false,
                userReason = "Source chat has protected content (Telegram blocks copying)"
            )
            norm.contains("MEDIA CAPTION TOO LONG") || norm.contains("CAPTION TOO LONG") -> ClassifiedTdError(
                kind = MoveCopyErrorKind.CAPTION_LIMIT,
                retryable = false,
                userReason = "Caption exceeded Telegram 1024-character limit"
            )
            code == 404 ||
                norm.contains("MESSAGE ID INVALID") ||
                norm.contains("MESSAGE NOT FOUND") ||
                norm.contains("MEDIA EMPTY") ||
                norm.contains("FILE ID INVALID") -> ClassifiedTdError(
                kind = MoveCopyErrorKind.NOT_FOUND,
                retryable = false,
                userReason = "Original file was deleted or not found on Telegram"
            )
            code == 403 ||
                norm.contains("CHAT WRITE FORBIDDEN") ||
                norm.contains("HAVE NO RIGHT") ||
                norm.contains("USER BANNED IN CHANNEL") ||
                norm.contains("CHANNEL PRIVATE") ||
                norm.contains("CHAT ADMIN REQUIRED") -> ClassifiedTdError(
                kind = MoveCopyErrorKind.PERMISSION_DENIED,
                retryable = false,
                userReason = "No permission to copy or modify files in this chat"
            )
            code <= 0 || code >= 500 ||
                norm.contains("TIMEOUT") ||
                norm.contains("NETWORK") ||
                norm.contains("CONNECTION") ||
                norm.contains("FILE REFERENCE EXPIRED") ||
                norm.contains("CHAT NOT FOUND") ||
                norm.contains("CHAT NOT LOADED") -> ClassifiedTdError(
                kind = MoveCopyErrorKind.NETWORK,
                retryable = true,
                userReason = "Network or Telegram timeout"
            )
            else -> ClassifiedTdError(
                kind = MoveCopyErrorKind.UNKNOWN,
                retryable = code !in 400..499,
                userReason = message?.takeIf { it.isNotBlank() }?.take(120) ?: "Telegram error ($code)"
            )
        }
    }

    /**
     * Fits [caption] into [maxLength] UTF-16 code units (Telegram's hard 1024-char caption limit)
     * while strictly preserving all TeleEndless metadata markers (`[TD_SPLIT|...]`, `[VF:...]`,
     * `[OTIME:...]`, `[ENC]`, `[EMPTY0]`). Only descriptive text/filename is truncated, and UTF-16
     * surrogate pairs are never split.
     */
    fun fitCaptionPreservingMarkers(caption: String, maxLength: Int = MAX_CAPTION_UTF16): String {
        if (caption.length <= maxLength) return caption
        val markers = PRESERVED_MARKER_REGEX.findAll(caption).map { it.value }.toList()
        if (markers.isEmpty()) {
            return safeTruncateUtf16(caption, maxLength)
        }
        val markerBlock = markers.joinToString(" ")
        if (markerBlock.length >= maxLength) {
            return safeTruncateUtf16(markerBlock, maxLength)
        }
        val descriptive = PRESERVED_MARKER_REGEX.replace(caption, "")
            .replace(Regex("[ \\t]{2,}"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
        if (descriptive.isEmpty()) {
            return markerBlock
        }
        val separator = "\n"
        val budget = maxLength - markerBlock.length - separator.length
        if (budget <= 0) {
            return markerBlock
        }
        val trimmedDesc = safeTruncateUtf16(descriptive, budget).trimEnd()
        return if (trimmedDesc.isEmpty()) markerBlock else "$trimmedDesc$separator$markerBlock"
    }

    fun safeTruncateUtf16(text: String, maxLength: Int): String {
        if (maxLength <= 0) return ""
        if (text.length <= maxLength) return text
        var end = maxLength
        if (end > 0 && text[end - 1].isHighSurrogate()) {
            end--
        }
        return text.substring(0, end)
    }

    /**
     * Checks whether moving virtual folder [movingVirtualId] into [targetParentId] would create a
     * cycle (moving into itself or any of its own descendants).
     */
    fun hasVirtualFolderCycle(
        movingVirtualId: String,
        targetParentId: String,
        virtualFolders: Map<String, VirtualFolder>
    ): Boolean {
        if (movingVirtualId.isBlank()) return false
        if (targetParentId == movingVirtualId) return true
        var cursor = targetParentId
        val visited = HashSet<String>()
        var depth = 0
        while (cursor.startsWith("vf_") && depth < 200 && visited.add(cursor)) {
            if (cursor == movingVirtualId) return true
            cursor = virtualFolders[cursor]?.parentId ?: break
            depth++
        }
        return false
    }

    /**
     * Reconciles `COPIED_AWAITING_DELETE` items against live destination message IDs returned by
     * `TdApi.GetMessages(destChatId, ...)`.
     *
     * - Present on Telegram (`destMessageId in liveDestIds`) -> safe to delete source.
     * - Missing on Telegram -> MUST re-copy from source (never abort job, never delete source).
     */
    data class ResumeReconciliation(
        val readyToDeleteIndices: List<Int>,
        val missingDestToRecopyIndices: List<Int>
    )

    fun reconcileAwaitingDelete(
        awaiting: List<Pair<Int, Long?>>,
        liveDestIds: Set<Long>
    ): ResumeReconciliation {
        val ready = ArrayList<Int>(awaiting.size)
        val recopy = ArrayList<Int>()
        for ((idx, destId) in awaiting) {
            if (destId != null && destId > 0L && destId in liveDestIds) {
                ready.add(idx)
            } else {
                recopy.add(idx)
            }
        }
        return ResumeReconciliation(ready, recopy)
    }

    /**
     * Scales bounded worker concurrency by item size and sector type.
     * - Saved -> Saved stays fast (up to 4 workers for small files, 2 for large).
     * - Channel-involved transfers stay conservative (1 worker for large media >= 50 MB, up to 2 for small files).
     */
    fun workerCountFor(
        itemSizes: List<Long>,
        sourceIsChannel: Boolean,
        destIsChannel: Boolean,
        resumed: Boolean
    ): Int {
        if (itemSizes.isEmpty()) return 0
        val hasLargeMedia = itemSizes.any { it >= LARGE_MEDIA_THRESHOLD_BYTES }
        val involvesChannel = sourceIsChannel || destIsChannel
        val cap = when {
            resumed || hasLargeMedia -> 1
            involvesChannel -> 2
            else -> 2
        }
        return minOf(cap, itemSizes.size)
    }

    /**
     * Adaptive per-chat pacer that tracks BOTH source and destination chats independently.
     * - Saved -> Saved keeps the fast golden path with zero channel drag.
     * - Channel-involved transfers start conservative, speed up on sustained fast successes,
     *   and back off hard on FLOOD_WAIT (honoring exact retry-after seconds).
     */
    class AdaptivePerChatPacer(
        private val savedMessagesChatId: Long
    ) {
        private data class ChatLane(
            var dispatched: Int = 0,
            var nextAllowedAtMs: Long = 0L,
            var intervalMs: Long,
            val minIntervalMs: Long,
            val maxIntervalMs: Long,
            val burstAllowance: Int,
            var fastStreak: Int = 0,
            var floodUntilMs: Long = 0L,
            var dynamicBatchSize: Int,
            val minBatchSize: Int,
            val maxBatchSize: Int
        )

        private val lanes = HashMap<Long, ChatLane>()

        private fun laneFor(chatId: Long): ChatLane = lanes.getOrPut(chatId) {
            val isSaved = chatId == savedMessagesChatId && savedMessagesChatId != 0L
            if (isSaved) {
                ChatLane(
                    intervalMs = 80L,
                    minIntervalMs = 40L,
                    maxIntervalMs = 1_500L,
                    burstAllowance = 20,
                    dynamicBatchSize = 20,
                    minBatchSize = 10,
                    maxBatchSize = 20
                )
            } else {
                ChatLane(
                    intervalMs = 240L,
                    minIntervalMs = 90L,
                    maxIntervalMs = 2_500L,
                    burstAllowance = 10,
                    dynamicBatchSize = 10,
                    minBatchSize = 5,
                    maxBatchSize = 20
                )
            }
        }

        @Synchronized
        fun currentBatchSize(sourceChatId: Long, destChatId: Long): Int {
            val src = laneFor(sourceChatId)
            val dst = laneFor(destChatId)
            return minOf(src.dynamicBatchSize, dst.dynamicBatchSize)
        }

        /**
         * Reserves the next dispatch slot across BOTH [sourceChatId] and [destChatId].
         * Returns the delay in milliseconds the caller should wait before sending.
         */
        @Synchronized
        fun reserveDelayMs(sourceChatId: Long, destChatId: Long, nowMs: Long): Long {
            val chatIds = if (sourceChatId == destChatId) listOf(sourceChatId) else listOf(sourceChatId, destChatId)
            var waitUntil = nowMs
            for (cid in chatIds) {
                val lane = laneFor(cid)
                lane.dispatched++
                if (lane.floodUntilMs > waitUntil) {
                    waitUntil = lane.floodUntilMs
                }
                if (lane.dispatched > lane.burstAllowance && lane.nextAllowedAtMs > waitUntil) {
                    waitUntil = lane.nextAllowedAtMs
                }
            }
            for (cid in chatIds) {
                val lane = laneFor(cid)
                lane.nextAllowedAtMs = if (lane.dispatched <= lane.burstAllowance) {
                    maxOf(lane.nextAllowedAtMs, waitUntil)
                } else {
                    waitUntil + lane.intervalMs
                }
            }
            return (waitUntil - nowMs).coerceAtLeast(0L)
        }

        @Synchronized
        fun recordSuccess(sourceChatId: Long, destChatId: Long, latencyMs: Long) {
            // S3 fix: Telegram channel confirmations routinely take 3-30s even with zero
            // rate limiting. Normal successful calls must NEVER trigger exponential pacing
            // backoff; only real FLOOD_WAIT (429) or explicit send errors back off.
            val chatIds = if (sourceChatId == destChatId) listOf(sourceChatId) else listOf(sourceChatId, destChatId)
            for (cid in chatIds) {
                val lane = laneFor(cid)
                lane.fastStreak++
                val threshold = if (latencyMs <= 1_800L) 4 else 6
                if (lane.fastStreak >= threshold) {
                    lane.fastStreak = 0
                    lane.intervalMs = ((lane.intervalMs * 85L) / 100L)
                        .coerceIn(lane.minIntervalMs, lane.maxIntervalMs)
                    if (lane.dynamicBatchSize < lane.maxBatchSize) {
                        lane.dynamicBatchSize = (lane.dynamicBatchSize + 2).coerceAtMost(lane.maxBatchSize)
                    }
                }
            }
        }

        @Synchronized
        fun recordTransientError(sourceChatId: Long, destChatId: Long) {
            val chatIds = if (sourceChatId == destChatId) listOf(sourceChatId) else listOf(sourceChatId, destChatId)
            for (cid in chatIds) {
                val lane = laneFor(cid)
                lane.fastStreak = 0
                lane.intervalMs = ((lane.intervalMs * 125L) / 100L)
                    .coerceIn(lane.minIntervalMs, lane.maxIntervalMs)
            }
        }

        @Synchronized
        fun recordFloodWait(sourceChatId: Long, destChatId: Long, retryAfterSec: Int, nowMs: Long) {
            val waitSec = (retryAfterSec + 1).coerceIn(2, MoveCopyQueuePlanner.MAX_FLOOD_WAIT_SEC)
            val until = nowMs + waitSec * 1000L
            val chatIds = if (sourceChatId == destChatId) listOf(sourceChatId) else listOf(sourceChatId, destChatId)
            for (cid in chatIds) {
                val lane = laneFor(cid)
                lane.fastStreak = 0
                lane.floodUntilMs = maxOf(lane.floodUntilMs, until)
                lane.intervalMs = ((lane.intervalMs * 165L) / 100L)
                    .coerceIn(lane.minIntervalMs, lane.maxIntervalMs)
                lane.dynamicBatchSize = (lane.dynamicBatchSize / 2).coerceAtLeast(lane.minBatchSize)
            }
        }

        @Synchronized
        fun currentIntervalMs(chatId: Long): Long = laneFor(chatId).intervalMs

        @Synchronized
        fun floodRemainingSec(sourceChatId: Long, destChatId: Long, nowMs: Long): Int {
            val until = maxOf(laneFor(sourceChatId).floodUntilMs, laneFor(destChatId).floodUntilMs)
            val rem = until - nowMs
            return if (rem > 0L) ((rem + 999L) / 1000L).toInt() else 0
        }
    }

    /**
     * Insertion-order bounded tracker for TDLib pending/completed/failed message sends.
     *
     * Key guarantees:
     * 1. Deterministic FIFO eviction (never arbitrary `ConcurrentHashMap` order).
     * 2. NEVER evicts an actively awaited [CompletableDeferred] send.
     * 3. Metadata entries belonging to actively awaited sends are protected from eviction.
     */
    class PendingSendTracker<M>(
        private val maxCompleted: Int = 500,
        private val maxFailed: Int = 500,
        private val maxMeta: Int = 2_000
    ) {
        private val lock = Any()
        private val pending = LinkedHashMap<SendKey, CompletableDeferred<TdApi.Message?>>()
        private val completed = LinkedHashMap<SendKey, TdApi.Message>()
        private val failed = LinkedHashMap<SendKey, TdApi.Error>()
        private val meta = LinkedHashMap<SendKey, M>()

        fun getOrCreateDeferred(key: SendKey): CompletableDeferred<TdApi.Message?> = synchronized(lock) {
            pending.getOrPut(key) { CompletableDeferred() }
        }

        fun removeDeferred(key: SendKey): CompletableDeferred<TdApi.Message?>? = synchronized(lock) {
            pending.remove(key)
        }

        fun putMeta(key: SendKey, value: M) = synchronized(lock) {
            meta.remove(key)
            meta[key] = value
            evictMetaLocked()
        }

        fun removeMeta(key: SendKey): M? = synchronized(lock) {
            meta.remove(key)
        }

        fun markSucceeded(key: SendKey, message: TdApi.Message): CompletableDeferred<TdApi.Message?>? = synchronized(lock) {
            completed.remove(key)
            completed[key] = message
            evictFifoLocked(completed, maxCompleted)
            pending.remove(key)
        }

        fun markFailed(key: SendKey, error: TdApi.Error): CompletableDeferred<TdApi.Message?>? = synchronized(lock) {
            failed.remove(key)
            failed[key] = error
            evictFifoLocked(failed, maxFailed)
            meta.remove(key)
            pending.remove(key)
        }

        fun consumeCompleted(key: SendKey): TdApi.Message? = synchronized(lock) {
            completed.remove(key)
        }

        fun peekCompleted(key: SendKey): TdApi.Message? = synchronized(lock) {
            completed[key]
        }

        fun consumeFailed(key: SendKey): TdApi.Error? = synchronized(lock) {
            failed.remove(key)
        }

        fun clearFailed(key: SendKey) = synchronized(lock) {
            failed.remove(key)
        }

        fun hasPending(key: SendKey): Boolean = synchronized(lock) { pending.containsKey(key) }
        fun pendingCount(): Int = synchronized(lock) { pending.size }
        fun completedCount(): Int = synchronized(lock) { completed.size }
        fun failedCount(): Int = synchronized(lock) { failed.size }
        fun metaCount(): Int = synchronized(lock) { meta.size }

        fun cancelAllForSlot(slot: String) {
            val toComplete = synchronized(lock) {
                val keys = pending.keys.filter { it.slot == slot }
                keys.mapNotNull { pending.remove(it) }
            }
            toComplete.forEach { it.complete(null) }
        }

        private fun <V> evictFifoLocked(map: LinkedHashMap<SendKey, V>, limit: Int) {
            val it = map.entries.iterator()
            while (map.size > limit && it.hasNext()) {
                it.next()
                it.remove()
            }
        }

        private fun evictMetaLocked() {
            if (meta.size <= maxMeta) return
            val it = meta.entries.iterator()
            while (meta.size > maxMeta && it.hasNext()) {
                val entry = it.next()
                if (!pending.containsKey(entry.key)) {
                    it.remove()
                }
            }
        }
    }

    /**
     * Thread-safe insertion-order bounded map used to replace arbitrary ConcurrentHashMap eviction.
     * Oldest entries are evicted in strict FIFO order while skipping any key for which
     * [isProtected] returns true (e.g., an actively awaited pending send).
     */
    class FifoBoundedMap<K, V>(
        private val maxSize: Int,
        private val isProtected: (K) -> Boolean = { false }
    ) {
        private val lock = Any()
        private val map = LinkedHashMap<K, V>()

        operator fun get(key: K): V? = synchronized(lock) { map[key] }

        operator fun set(key: K, value: V) = put(key, value)

        fun put(key: K, value: V): V? = synchronized(lock) {
            val prev = map.remove(key)
            map[key] = value
            if (map.size > maxSize) {
                val it = map.entries.iterator()
                while (map.size > maxSize && it.hasNext()) {
                    val e = it.next()
                    if (!isProtected(e.key)) {
                        it.remove()
                    }
                }
            }
            prev
        }

        fun remove(key: K): V? = synchronized(lock) { map.remove(key) }

        fun containsKey(key: K): Boolean = synchronized(lock) { map.containsKey(key) }

        fun isNotEmpty(): Boolean = synchronized(lock) { map.isNotEmpty() }

        val size: Int get() = synchronized(lock) { map.size }

        val keys: Set<K> get() = synchronized(lock) { map.keys.toList().toSet() }

        fun forEach(action: (Map.Entry<K, V>) -> Unit) {
            val snapshot = synchronized(lock) { map.entries.toList() }
            snapshot.forEach(action)
        }

        fun clear() = synchronized(lock) { map.clear() }
    }

    /**
     * Live throughput and ETA estimator for background Move/Copy progress banners.
     */
    class TransferRateEstimator(
        private val startedAtMs: Long,
        private val initialCompleted: Int
    ) {
        fun estimate(completed: Int, total: Int, nowMs: Long): Pair<Float, Int> {
            val elapsedSec = ((nowMs - startedAtMs).coerceAtLeast(1L)) / 1000f
            val delta = (completed - initialCompleted).coerceAtLeast(0)
            if (delta <= 0 || elapsedSec < 1f) return 0f to -1
            val rate = delta / elapsedSec
            val remaining = (total - completed).coerceAtLeast(0)
            val eta = if (rate > 0.01f && remaining > 0) (remaining / rate).toInt().coerceAtLeast(1) else 0
            return rate to eta
        }
    }

    /**
     * Plain-language completion summary text combining done count, skipped count, and top skip
     * reasons (never fake success, never silent skips).
     */
    fun formatCompletionSummary(
        isCopy: Boolean,
        doneCount: Int,
        skippedCount: Int,
        skipReasons: Map<String, Int>,
        destLabel: String
    ): String {
        val verb = if (isCopy) "Copied" else "Moved"
        val target = destLabel.takeIf { it.isNotBlank() }?.let { " to $it" }.orEmpty()
        if (skippedCount <= 0) {
            return "$verb $doneCount item(s)$target"
        }
        val topReason = skipReasons.entries.maxByOrNull { it.value }?.key
        val reasonPart = if (!topReason.isNullOrBlank()) " ($topReason)" else ""
        return if (doneCount > 0) {
            "$verb $doneCount item(s)$target · $skippedCount skipped$reasonPart"
        } else {
            "Could not ${if (isCopy) "copy" else "move"} $skippedCount item(s)$reasonPart"
        }
    }
}
