package com.awd.teledrive.data.repository

import com.awd.teledrive.data.local.DriveDao
import com.awd.teledrive.data.local.DriveItemEntity
import com.awd.teledrive.domain.model.DriveItem
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * Typed delete operation outcome surfaced to UI (A-06).
 * Guarantees honest counts, reason, and retryability instead of silent abort or toast-only errors.
 */
enum class DeleteOutcomeKind {
    SUCCESS,
    PARTIAL,
    UNVERIFIED,
    OFFLINE,
    PERMISSION_DENIED,
    ALREADY_IN_PROGRESS,
    ACCOUNT_CHANGED
}

data class DeleteOutcome(
    val id: Long = System.nanoTime(),
    val operation: String,
    val kind: DeleteOutcomeKind,
    val requestedCount: Int,
    val deletedCount: Int,
    val failedCount: Int,
    val reason: String = "",
    val permissionDeniedChannels: List<String> = emptyList(),
    val retryItems: List<DriveItem> = emptyList(),
    val isPermanent: Boolean = false
) {
    val isFullSuccess: Boolean get() = kind == DeleteOutcomeKind.SUCCESS && failedCount == 0
}

/**
 * Pure iterative post-order virtual folder tree traversal with explicit visited set and cycle guard (A-05).
 * Replaces bounded recursion (`depth >= 100`) so deeply nested folder trees (500+ levels) are deleted
 * safely without stack overflow or silent truncation, while cycles never infinite-loop.
 */
object IterativeVirtualFolderTree {

    const val DEFAULT_MAX_NODES = 10_000

    data class TraversalResult(
        /** Virtual folder IDs ordered children-first (post-order), ending with [rootVirtualId]. */
        val postOrderIds: List<String>,
        val cycleDetected: Boolean,
        val truncated: Boolean
    )

    /**
     * Walks virtual folder descendants iteratively starting at [rootVirtualId].
     * Calls [childVirtualIdsOf] at most once per visited folder.
     */
    suspend fun collectPostOrder(
        rootVirtualId: String,
        maxNodes: Int = DEFAULT_MAX_NODES,
        childVirtualIdsOf: suspend (String) -> List<String>
    ): TraversalResult {
        if (rootVirtualId.isBlank()) {
            return TraversalResult(emptyList(), cycleDetected = false, truncated = false)
        }
        val visited = LinkedHashSet<String>()
        val postOrder = ArrayList<String>()
        // Stack frames: (virtualId, expandedChildrenAlready)
        val stack = ArrayDeque<Pair<String, Boolean>>()
        var cycleDetected = false
        var truncated = false

        visited.add(rootVirtualId)
        stack.push(rootVirtualId to false)

        while (stack.isNotEmpty()) {
            val (current, expanded) = stack.pop()
            if (expanded) {
                postOrder.add(current)
                continue
            }
            stack.push(current to true)
            val children = childVirtualIdsOf(current)
            // Push in reverse so children are visited in their original order.
            for (i in children.indices.reversed()) {
                val childId = children[i]
                if (childId.isBlank()) continue
                if (childId in visited) {
                    cycleDetected = true
                    continue
                }
                if (visited.size >= maxNodes) {
                    truncated = true
                    break
                }
                visited.add(childId)
                stack.push(childId to false)
            }
        }
        return TraversalResult(
            postOrderIds = postOrder,
            cycleDetected = cycleDetected,
            truncated = truncated
        )
    }

    /**
     * Pure synchronous BFS descendant collector with cycle guard (no arbitrary 500-node truncation).
     */
    fun collectDescendantsBfs(
        rootVirtualId: String,
        childrenByParent: Map<String, Collection<String>>,
        maxNodes: Int = DEFAULT_MAX_NODES
    ): Set<String> {
        if (rootVirtualId.isBlank()) return emptySet()
        val result = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        result.add(rootVirtualId)
        queue.addLast(rootVirtualId)
        while (queue.isNotEmpty() && result.size < maxNodes) {
            val current = queue.removeFirst()
            val kids = childrenByParent[current] ?: continue
            for (kid in kids) {
                if (kid.isBlank()) continue
                if (result.size >= maxNodes) break
                if (result.add(kid)) {
                    queue.addLast(kid)
                }
            }
        }
        return result
    }
}

/**
 * Common lookup interface for folder item-count & logical-size stats.
 */
interface FolderStatsLookup {
    val splits: SplitGroupIndex
    fun getVirtualStats(virtualId: String): Pair<Int, Long>
    fun getPhysicalStats(chatId: Long): Pair<Int, Long>
}

/**
 * Lightweight folder item-count & logical-size index computed exclusively from SQL GROUP BY
 * aggregates (~60 rows) plus narrow split-part rows — completely eliminating wide `SELECT *`
 * whole-table `getAllFiles()` queries from folder badges and stats.
 */
class AggregateFolderStatsIndex(
    nonSplitAggs: List<DriveDao.FolderFileAggregateRow>,
    splitRows: List<DriveDao.SplitPartStatRow>,
    allFolders: List<DriveItemEntity>,
    manifestVirtualFolderParents: Map<String, String>,
    override val splits: SplitGroupIndex,
    private val splitSizeResolver: (parentChatId: Long, splitGroupId: String, totalParts: Int, headSize: Long) -> Long
) : FolderStatsLookup {
    private val nonSplitCountByVirtual = HashMap<String, Int>()
    private val nonSplitSizeByVirtual = HashMap<String, Long>()
    private val nonSplitCountByChat = HashMap<Long, Int>()
    private val nonSplitSizeByChat = HashMap<Long, Long>()

    private val splitHeadsByVirtual: Map<String, List<DriveDao.SplitPartStatRow>>
    private val splitHeadsByChat: Map<Long, List<DriveDao.SplitPartStatRow>>
    private val childrenByParent: Map<String, Set<String>>
    private val virtualStatsCache = ConcurrentHashMap<String, Pair<Int, Long>>()
    private val chatStatsCache = ConcurrentHashMap<Long, Pair<Int, Long>>()

    init {
        for (row in nonSplitAggs) {
            val vid = row.virtualParentId ?: "0"
            nonSplitCountByVirtual[vid] = (nonSplitCountByVirtual[vid] ?: 0) + row.fileCount
            nonSplitSizeByVirtual[vid] = (nonSplitSizeByVirtual[vid] ?: 0L) + row.totalSize
            nonSplitCountByChat[row.parentChatId] = (nonSplitCountByChat[row.parentChatId] ?: 0) + row.fileCount
            nonSplitSizeByChat[row.parentChatId] = (nonSplitSizeByChat[row.parentChatId] ?: 0L) + row.totalSize
        }

        val uniqueSplitHeads = splitRows
            .asSequence()
            .filter { it.partIndex == 0 }
            .distinctBy { "${it.parentChatId}_${it.id}" }
            .toList()
        splitHeadsByVirtual = uniqueSplitHeads.groupBy { it.virtualParentId ?: "0" }
        splitHeadsByChat = uniqueSplitHeads.groupBy { it.parentChatId }

        val tree = HashMap<String, MutableSet<String>>()
        for (folder in allFolders) {
            if (folder.isVirtual && folder.virtualId != null) {
                val pid = folder.virtualParentId ?: "0"
                tree.getOrPut(pid) { LinkedHashSet() }.add(folder.virtualId)
            }
        }
        for ((vid, rawParent) in manifestVirtualFolderParents) {
            val pid = rawParent.ifBlank { "0" }
            tree.getOrPut(pid) { LinkedHashSet() }.add(vid)
        }
        childrenByParent = tree
    }

    override fun getVirtualStats(virtualId: String): Pair<Int, Long> {
        virtualStatsCache[virtualId]?.let { return it }
        val descendants = IterativeVirtualFolderTree.collectDescendantsBfs(virtualId, childrenByParent)
        var count = 0
        var total = 0L
        val seenGroups = HashSet<String>()
        for (vid in descendants) {
            count += nonSplitCountByVirtual[vid] ?: 0
            total += nonSplitSizeByVirtual[vid] ?: 0L
            splitHeadsByVirtual[vid]?.forEach { head ->
                count++
                if (seenGroups.add("${head.parentChatId}|${head.splitGroupId}")) {
                    total += splitSizeResolver(head.parentChatId, head.splitGroupId, head.totalParts, head.size)
                }
            }
        }
        val res = count to total
        virtualStatsCache[virtualId] = res
        return res
    }

    override fun getPhysicalStats(chatId: Long): Pair<Int, Long> {
        chatStatsCache[chatId]?.let { return it }
        var count = nonSplitCountByChat[chatId] ?: 0
        var total = nonSplitSizeByChat[chatId] ?: 0L
        val seenGroups = HashSet<String>()
        splitHeadsByChat[chatId]?.forEach { head ->
            count++
            if (seenGroups.add("${head.parentChatId}|${head.splitGroupId}")) {
                total += splitSizeResolver(head.parentChatId, head.splitGroupId, head.totalParts, head.size)
            }
        }
        val res = count to total
        chatStatsCache[chatId] = res
        return res
    }

    companion object {
        fun buildSplitIndexFromRows(rows: List<DriveDao.SplitPartStatRow>): SplitGroupIndex {
            if (rows.isEmpty()) return SplitGroupIndex.EMPTY
            val parts = rows.map { r ->
                SplitGroupIndex.Part(r.parentChatId, r.splitGroupId, r.partIndex, r.totalParts, r.size)
            }
            return SplitGroupIndex.build(parts)
        }
    }
}

/**
 * Pure category-stats aggregator matching [DriveRepository.getCloudFileTypeStats] identically
 * using SQL `GROUP BY` aggregates + narrow split heads instead of reading all 26-column rows.
 */
object CloudCategoryStatsComputer {
    val ORDERED_CATEGORIES = listOf("Images", "Videos", "Audio", "Documents", "APKs", "Others")

    fun compute(
        nonSplitCategoryAggs: List<DriveDao.CloudCategoryAggregateRow>,
        activeSplitHeadRows: List<DriveDao.SplitPartStatRow>,
        splitSizeResolver: (DriveDao.SplitPartStatRow) -> Long,
        categoryClassifier: (mimeType: String, nameOrExt: String) -> String
    ): List<DriveDao.FileTypeStat> {
        val sizeByCategory = HashMap<String, Long>(8)
        val countByCategory = HashMap<String, Int>(8)

        for (row in nonSplitCategoryAggs) {
            sizeByCategory[row.category] = (sizeByCategory[row.category] ?: 0L) + row.totalSize.coerceAtLeast(0L)
            countByCategory[row.category] = (countByCategory[row.category] ?: 0) + row.fileCount
        }

        val processedGroups = HashSet<String>()
        val uniqueHeads = activeSplitHeadRows
            .asSequence()
            .filter { it.partIndex == 0 }
            .distinctBy { "${it.parentChatId}_${it.id}" }
        for (head in uniqueHeads) {
            if (processedGroups.add("${head.parentChatId}|${head.splitGroupId}")) {
                val logicalSize = splitSizeResolver(head).coerceAtLeast(0L)
                val cat = categoryClassifier(head.mimeType, head.nameExt)
                sizeByCategory[cat] = (sizeByCategory[cat] ?: 0L) + logicalSize
                countByCategory[cat] = (countByCategory[cat] ?: 0) + 1
            }
        }

        return ORDERED_CATEGORIES.map { category ->
            DriveDao.FileTypeStat(
                category = category,
                totalSize = sizeByCategory[category] ?: 0L,
                count = countByCategory[category] ?: 0
            )
        }
    }
}

/**
 * Sanitized CrashLog delete-stage breadcrumb builder (Part A #6).
 * Reports only stage, counts, and JVM heap usage — NEVER filenames, paths, or user identifiers.
 */
object DeleteStageDiagnostics {
    fun formatBreadcrumb(
        stage: String,
        requested: Int = 0,
        deleted: Int = 0,
        failed: Int = 0,
        chunkIndex: Int = 0,
        chunkTotal: Int = 0,
        extra: String = ""
    ): String {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        val sb = StringBuilder(96)
        sb.append("del stage=").append(stage)
        if (requested > 0) sb.append(" req=").append(requested)
        if (deleted > 0 || failed > 0) sb.append(" ok=").append(deleted).append(" fail=").append(failed)
        if (chunkTotal > 0) sb.append(" chunk=").append(chunkIndex).append('/').append(chunkTotal)
        sb.append(" heap=").append(usedMb).append('/').append(maxMb).append("MB")
        if (extra.isNotBlank()) sb.append(' ').append(extra)
        return sb.toString()
    }
}

/**
 * Non-cancelling, slot-isolated, latest-wins local manifest save queue.
 *
 * Replaces `manifestDiskFlushJob?.cancel(); scope.launch { save(...) }` (which could not stop
 * an in-flight blocking `FileOutputStream`/`fd.sync()` and risked overlapping writers or wrong-slot
 * writes). Each enqueued snapshot carries its own captured `(slot, seq, manifest)` and a single
 * sequential drainer writes only the newest snapshot per slot via [ManifestFileStore.saveIfLatest].
 */
class LocalManifestSaveCoalescer(
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    private val coalesceDelayMs: Long = 150L,
    private val writer: (slot: String, seq: Long, manifest: com.awd.teledrive.domain.model.TeleDriveManifest) -> Boolean
) {
    private data class PendingSave(
        val slot: String,
        val seq: Long,
        val manifest: com.awd.teledrive.domain.model.TeleDriveManifest
    )

    private val lock = Any()
    private val pendingBySlot = LinkedHashMap<String, PendingSave>()
    private var drainJob: kotlinx.coroutines.Job? = null

    fun enqueue(slot: String, seq: Long, manifest: com.awd.teledrive.domain.model.TeleDriveManifest) {
        synchronized(lock) {
            val prev = pendingBySlot[slot]
            if (prev == null || seq > prev.seq) {
                pendingBySlot[slot] = PendingSave(slot, seq, manifest)
            }
            if (drainJob?.isActive != true) {
                drainJob = scope.launch(dispatcher) { drainLoop() }
            }
        }
    }

    suspend fun awaitIdle() {
        val job = synchronized(lock) { drainJob }
        job?.join()
    }

    private suspend fun drainLoop() {
        while (true) {
            if (coalesceDelayMs > 0L) {
                kotlinx.coroutines.delay(coalesceDelayMs)
            }
            val next = synchronized(lock) {
                val it = pendingBySlot.entries.iterator()
                if (!it.hasNext()) {
                    drainJob = null
                    return
                }
                val entry = it.next()
                it.remove()
                entry.value
            }
            runCatching {
                writer(next.slot, next.seq, next.manifest)
            }
        }
    }
}
