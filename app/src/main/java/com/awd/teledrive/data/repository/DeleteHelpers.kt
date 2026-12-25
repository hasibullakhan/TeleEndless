package com.awd.teledrive.data.repository

import com.awd.teledrive.domain.model.DriveItem
import java.util.ArrayDeque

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
