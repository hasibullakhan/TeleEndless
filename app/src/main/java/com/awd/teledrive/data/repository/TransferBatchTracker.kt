package com.awd.teledrive.data.repository

import androidx.compose.runtime.Immutable

/**
 * Pure, direction-scoped session tracker for in-app transfer banners (Home Uploads,
 * Home Downloads, and Vault Uploads).
 *
 * Keeps an accurate whole-batch `completed / total` count and byte-weighted progress
 * across parallel lanes without leaking old completed history from earlier batches.
 */
enum class BatchItemState {
    ACTIVE_RUNNING,
    ACTIVE_WAITING,
    COMPLETED,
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
    val singleFileName: String? = null
) {
    val percentage: Int
        get() = kotlin.math.floor(progressFraction.toDouble() * 100.0 + 1e-6).toInt().coerceIn(0, 100)
}

/**
 * Stateful pure-Kotlin accumulator that tracks one active transfer session at a time.
 *
 * Rules:
 * - A session begins when at least one active item (`ACTIVE_RUNNING` / `ACTIVE_WAITING`) exists.
 * - Pre-existing `COMPLETED` items from previous batches (not already in this session) are ignored.
 * - Once a session member reaches `COMPLETED`, its count and bytes stay in the session totals until
 *   all active items in the session finish.
 * - Key renames (e.g., incoming placeholder id -> temporary upload key -> TDLib remoteUniqueId)
 *   are folded via [keyAliases] so an item is never double-counted.
 * - Items that fail or are cancelled (`TERMINAL_OTHER`) are dropped from the active batch totals.
 * - When no active items remain, the session resets cleanly and returns `null`.
 */
class TransferBatchSessionTracker(
    private val isDownload: Boolean
) {
    private data class SessionEntry(
        val fileName: String,
        val totalBytes: Long,
        val doneBytes: Long,
        val progress: Float,
        val state: BatchItemState
    )

    private val sessionEntries = LinkedHashMap<String, SessionEntry>()

    @Synchronized
    fun reset() {
        sessionEntries.clear()
    }

    @Synchronized
    fun update(
        items: List<BatchTrackableItem>,
        keyAliases: Map<String, String> = emptyMap()
    ): TransferBatchSummary? {
        // 1. Fold any migrated keys (e.g., incomingId -> tempTransferKey -> remoteUniqueId)
        if (keyAliases.isNotEmpty() && sessionEntries.isNotEmpty()) {
            val existingKeys = sessionEntries.keys.toList()
            for (oldKey in existingKeys) {
                val resolved = resolveAlias(oldKey, keyAliases)
                if (resolved != oldKey) {
                    val moved = sessionEntries.remove(oldKey) ?: continue
                    if (!sessionEntries.containsKey(resolved)) {
                        sessionEntries[resolved] = moved
                    }
                }
            }
        }

        // 2. Canonicalize incoming items by resolved key (prefer active over completed if both appear)
        val byKey = LinkedHashMap<String, BatchTrackableItem>(items.size)
        for (raw in items) {
            val key = resolveAlias(raw.key, keyAliases)
            val prev = byKey[key]
            if (prev == null || statePriority(raw.state) >= statePriority(prev.state)) {
                byKey[key] = raw.copy(key = key)
            }
        }

        val hasActiveInput = byKey.values.any {
            it.state == BatchItemState.ACTIVE_RUNNING || it.state == BatchItemState.ACTIVE_WAITING
        }
        if (!hasActiveInput) {
            sessionEntries.clear()
            return null
        }

        // 3. Remove active entries that disappeared completely (cancelled/cleared without COMPLETED)
        val iterator = sessionEntries.entries.iterator()
        while (iterator.hasNext()) {
            val (key, entry) = iterator.next()
            val current = byKey[key]
            if (current == null) {
                if (entry.state != BatchItemState.COMPLETED) {
                    iterator.remove()
                }
            } else if (current.state == BatchItemState.TERMINAL_OTHER) {
                iterator.remove()
            }
        }

        // 4. Upsert all active items and update status of existing session members that completed
        for ((key, item) in byKey) {
            val safeTotal = item.totalBytes.coerceAtLeast(0L)
            val safeProgress = item.progress.coerceIn(0f, 1f)
            val safeDone = when (item.state) {
                BatchItemState.COMPLETED -> safeTotal
                BatchItemState.ACTIVE_RUNNING, BatchItemState.ACTIVE_WAITING -> {
                    val fromProgress = if (safeTotal > 0L) (safeProgress * safeTotal).toLong() else 0L
                    maxOf(item.doneBytes.coerceAtLeast(0L), fromProgress).coerceIn(0L, safeTotal)
                }
                BatchItemState.TERMINAL_OTHER -> 0L
            }

            when (item.state) {
                BatchItemState.ACTIVE_RUNNING, BatchItemState.ACTIVE_WAITING -> {
                    val prev = sessionEntries[key]
                    val mergedTotal = if (safeTotal > 0L) safeTotal else (prev?.totalBytes ?: 0L)
                    val mergedDone = safeDone.coerceIn(0L, mergedTotal)
                    sessionEntries[key] = SessionEntry(
                        fileName = item.fileName.ifBlank { prev?.fileName.orEmpty() },
                        totalBytes = mergedTotal,
                        doneBytes = mergedDone,
                        progress = safeProgress,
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
                BatchItemState.TERMINAL_OTHER -> {
                    sessionEntries.remove(key)
                }
            }
        }

        val entries = sessionEntries.values.toList()
        val activeCount = entries.count {
            it.state == BatchItemState.ACTIVE_RUNNING || it.state == BatchItemState.ACTIVE_WAITING
        }
        if (activeCount == 0) {
            sessionEntries.clear()
            return null
        }

        val completedCount = entries.count { it.state == BatchItemState.COMPLETED }
        val runningCount = entries.count { it.state == BatchItemState.ACTIVE_RUNNING }
        val totalCount = entries.size
        val totalBytes = entries.sumOf { it.totalBytes }
        val transferredBytes = entries.sumOf { entry ->
            if (entry.state == BatchItemState.COMPLETED) entry.totalBytes else entry.doneBytes
        }.coerceIn(0L, totalBytes)

        val rawFraction = when {
            totalCount == 1 -> entries.first().progress.coerceIn(0f, 1f)
            totalBytes > 0L -> (transferredBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            totalCount > 0 -> {
                val sumProgress = entries.sumOf { entry ->
                    if (entry.state == BatchItemState.COMPLETED) 1.0 else entry.progress.toDouble()
                }
                (sumProgress / totalCount.toDouble()).toFloat().coerceIn(0f, 1f)
            }
            else -> 0f
        }
        // Keep multi-file progress at max 99% while at least one file is still active.
        val progressFraction = if (totalCount > 1 && activeCount > 0) {
            rawFraction.coerceIn(0f, 0.99f)
        } else {
            rawFraction.coerceIn(0f, 1f)
        }

        return TransferBatchSummary(
            isDownload = isDownload,
            completedCount = completedCount,
            totalCount = totalCount,
            activeCount = activeCount,
            runningCount = runningCount,
            transferredBytes = transferredBytes,
            totalBytes = totalBytes,
            progressFraction = progressFraction,
            singleFileName = if (totalCount == 1) entries.first().fileName.takeIf { it.isNotBlank() } else null
        )
    }

    private fun statePriority(state: BatchItemState): Int = when (state) {
        BatchItemState.ACTIVE_RUNNING -> 4
        BatchItemState.ACTIVE_WAITING -> 3
        BatchItemState.COMPLETED -> 2
        BatchItemState.TERMINAL_OTHER -> 1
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
