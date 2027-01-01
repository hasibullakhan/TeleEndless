package com.awd.teledrive.data.repository

import com.awd.teledrive.data.local.DriveDao

/** Aggregated logical size and file count for Drive Trash (Bin). */
data class DriveBinStats(
    val totalSize: Long = 0L,
    val count: Int = 0
)

/** Classification of a file's container folder/channel for active Drive vs Drive Trash accounting. */
enum class DriveFileContainerState {
    /** Active Drive folder/channel: non-trashed files count toward Drive; trashed files count toward Drive Trash. */
    ACTIVE,
    /** Trashed Drive folder/channel: both trashed and non-trashed files inside count toward Drive Trash. */
    TRASHED_CONTAINER,
    /** Legacy chatId=0 placeholder (when Saved Messages is known), unknown non-Drive channel, or permanently deleted folder. */
    EXCLUDED
}

/**
 * Pure Drive Trash (Bin) statistics aggregator matching [CloudCategoryStatsComputer] so that
 * active Drive and Drive Trash partition Drive files cleanly with zero double-counting and
 * full logical sizes for multi-part split files.
 */
object DriveBinStatsComputer {

    fun compute(
        allNonSplitAggs: List<DriveDao.FolderFileAggregateRow>,
        activeNonSplitAggs: List<DriveDao.FolderFileAggregateRow>,
        allSplitRows: List<DriveDao.SplitPartStatRow>,
        savedMessagesChatId: Long,
        containerClassifier: (parentChatId: Long, virtualParentId: String?) -> DriveFileContainerState,
        isSplitManifestTrashed: (DriveDao.SplitPartStatRow) -> Boolean,
        splitSizeResolver: (DriveDao.SplitPartStatRow) -> Long
    ): DriveBinStats {
        var totalCount = 0
        var totalSize = 0L

        val allByBucket = LinkedHashMap<Pair<Long, String?>, DriveDao.FolderFileAggregateRow>(allNonSplitAggs.size * 2)
        for (row in allNonSplitAggs) {
            val key = row.parentChatId to row.virtualParentId
            val prev = allByBucket[key]
            allByBucket[key] = if (prev == null) {
                DriveDao.FolderFileAggregateRow(
                    parentChatId = row.parentChatId,
                    virtualParentId = row.virtualParentId,
                    fileCount = row.fileCount.coerceAtLeast(0),
                    totalSize = row.totalSize.coerceAtLeast(0L)
                )
            } else {
                DriveDao.FolderFileAggregateRow(
                    parentChatId = row.parentChatId,
                    virtualParentId = row.virtualParentId,
                    fileCount = prev.fileCount + row.fileCount.coerceAtLeast(0),
                    totalSize = prev.totalSize + row.totalSize.coerceAtLeast(0L)
                )
            }
        }

        val activeByBucket = HashMap<Pair<Long, String?>, DriveDao.FolderFileAggregateRow>(activeNonSplitAggs.size * 2)
        for (row in activeNonSplitAggs) {
            val key = row.parentChatId to row.virtualParentId
            val prev = activeByBucket[key]
            activeByBucket[key] = if (prev == null) {
                DriveDao.FolderFileAggregateRow(
                    parentChatId = row.parentChatId,
                    virtualParentId = row.virtualParentId,
                    fileCount = row.fileCount.coerceAtLeast(0),
                    totalSize = row.totalSize.coerceAtLeast(0L)
                )
            } else {
                DriveDao.FolderFileAggregateRow(
                    parentChatId = row.parentChatId,
                    virtualParentId = row.virtualParentId,
                    fileCount = prev.fileCount + row.fileCount.coerceAtLeast(0),
                    totalSize = prev.totalSize + row.totalSize.coerceAtLeast(0L)
                )
            }
        }

        // Non-split files (isFolder = 0, partIndex = 0, splitGroupId IS NULL):
        //   allRows = trashedDbRows (isTrashed = 1) + activeDbRows (isTrashed = 0).
        //   - trashedDbRows count toward Drive Trash (excluding legacy chatId=0 placeholders).
        //   - activeDbRows whose container is TRASHED_CONTAINER also count toward Drive Trash (excluded by active Drive).
        for ((key, row) in allByBucket) {
            if (savedMessagesChatId != 0L && row.parentChatId == 0L) continue
            val activeRow = activeByBucket[key]
            val activeDbCount = (activeRow?.fileCount ?: 0).coerceAtLeast(0)
            val activeDbSize = (activeRow?.totalSize ?: 0L).coerceAtLeast(0L)
            val trashedDbCount = (row.fileCount - activeDbCount).coerceAtLeast(0)
            val trashedDbSize = (row.totalSize - activeDbSize).coerceAtLeast(0L)

            totalCount += trashedDbCount
            totalSize += trashedDbSize

            if (activeDbCount > 0 || activeDbSize > 0L) {
                val state = containerClassifier(row.parentChatId, row.virtualParentId)
                if (state == DriveFileContainerState.TRASHED_CONTAINER) {
                    totalCount += activeDbCount
                    totalSize += activeDbSize
                }
            }
        }

        // Split files: resolve full logical size across all parts (never part 0 size alone),
        // deduplicated by (parentChatId, splitGroupId).
        val processedGroups = HashSet<String>()
        val uniqueHeads = allSplitRows
            .asSequence()
            .filter { it.partIndex == 0 }
            .distinctBy { "${it.parentChatId}_${it.id}" }

        for (head in uniqueHeads) {
            if (savedMessagesChatId != 0L && head.parentChatId == 0L) continue
            val inTrash = head.isTrashed ||
                isSplitManifestTrashed(head) ||
                containerClassifier(head.parentChatId, head.virtualParentId) == DriveFileContainerState.TRASHED_CONTAINER
            if (!inTrash) continue
            if (processedGroups.add("${head.parentChatId}|${head.splitGroupId}")) {
                totalCount += 1
                totalSize += splitSizeResolver(head).coerceAtLeast(0L)
            }
        }

        return DriveBinStats(totalSize = totalSize, count = totalCount)
    }
}
