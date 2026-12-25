package com.awd.teledrive.data.local

import android.database.sqlite.SQLiteBlobTooBigException
import com.awd.teledrive.core.CrashLog

/**
 * Bounded keyset-paged reader that keeps every SQLite CursorWindow well below Android's
 * 2 MB fixed CursorWindow cap, eliminating `IllegalStateException: Couldn't read row N, col 0
 * from CursorWindow` on wide 26-column [DriveItemEntity] queries (e.g. 2,663-file folders,
 * 2,964-item Trash, or whole-drive queries).
 *
 * Guarantees:
 * 1. Normal operation reads in fixed [DEFAULT_PAGE_SIZE] (250) keyset chunks ordered by
 *    primary key `(id, parentChatId)` — O(N) single index scan with zero OFFSET cost.
 * 2. If a chunk unexpectedly hits a `CursorWindow` overflow (e.g., rows with unusually long
 *    strings), adaptively halves the page size down to 1 and retries the exact cursor position.
 * 3. If even a single pathological row exceeds 2 MB, invokes [fetchSingleSafeRow] (a SQL
 *    `SUBSTR`-bounded fallback projection) so real user items are NEVER silently dropped into
 *    an empty/stale drive state.
 */
object CursorWindowSafeReader {

    const val DEFAULT_PAGE_SIZE = 250
    const val MIN_PAGE_SIZE = 1
    const val ANDROID_CURSOR_WINDOW_BYTES = 2 * 1024 * 1024
    private const val MAX_PAGES_GUARD = 50_000

    fun isCursorWindowError(t: Throwable): Boolean {
        if (t is SQLiteBlobTooBigException) return true
        val msg = t.message.orEmpty()
        return t is IllegalStateException && (
            msg.contains("CursorWindow", ignoreCase = true) ||
                msg.contains("Couldn't read row", ignoreCase = true) ||
                msg.contains("Row too big", ignoreCase = true)
            )
    }

    /**
     * Reads all rows matching a keyset-ordered query without ever loading more than [initialPageSize]
     * rows into a single Android `CursorWindow`.
     */
    suspend fun <T> readAllKeysetPaged(
        initialPageSize: Int = DEFAULT_PAGE_SIZE,
        idOf: (T) -> Long,
        chatIdOf: (T) -> Long,
        fetchPage: suspend (hasCursor: Boolean, lastId: Long, lastChatId: Long, limit: Int) -> List<T>,
        fetchSingleSafeRow: (suspend (hasCursor: Boolean, lastId: Long, lastChatId: Long) -> T?)? = null
    ): List<T> {
        val result = ArrayList<T>()
        val seen = HashSet<Pair<Long, Long>>()
        var hasCursor = false
        var lastId = Long.MIN_VALUE
        var lastChatId = Long.MIN_VALUE
        var pageSize = initialPageSize.coerceAtLeast(MIN_PAGE_SIZE)
        var pages = 0

        while (pages < MAX_PAGES_GUARD) {
            pages++
            val batch: List<T> = try {
                fetchPage(hasCursor, lastId, lastChatId, pageSize)
            } catch (t: Throwable) {
                if (!isCursorWindowError(t)) throw t
                if (pageSize > MIN_PAGE_SIZE) {
                    val nextSize = (pageSize / 2).coerceAtLeast(MIN_PAGE_SIZE)
                    CrashLog.record("cursor_window_shrink from=$pageSize to=$nextSize rows=${result.size}")
                    pageSize = nextSize
                    continue
                }
                if (fetchSingleSafeRow != null) {
                    CrashLog.record("cursor_window_safe_row rows=${result.size}")
                    val safeRow = fetchSingleSafeRow(hasCursor, lastId, lastChatId) ?: break
                    listOf(safeRow)
                } else {
                    throw t
                }
            }

            if (batch.isEmpty()) break

            var progressed = false
            for (row in batch) {
                val rId = idOf(row)
                val rChat = chatIdOf(row)
                if (seen.add(rChat to rId)) {
                    result.add(row)
                }
                if (!hasCursor || rId > lastId || (rId == lastId && rChat > lastChatId)) {
                    lastId = rId
                    lastChatId = rChat
                    hasCursor = true
                    progressed = true
                }
            }

            if (!progressed) break
            if (batch.size < pageSize) break

            // Gradually recover page size after a localized wide-row shrink.
            if (pageSize < initialPageSize) {
                pageSize = (pageSize * 2).coerceAtMost(initialPageSize)
            }
        }
        return result
    }

    /**
     * Estimates the serialized byte footprint of one 26-column [DriveItemEntity] inside Android's
     * native `CursorWindow` (16-byte FieldSlot per column × 26 columns = 416 B header overhead +
     * UTF-8 bytes + null terminator for every non-null TEXT column + 8 B per INTEGER column).
     */
    fun estimateEntityCursorWindowBytes(entity: DriveItemEntity): Int {
        // 26 columns × 16-byte FieldSlot struct + 16-byte row-slot directory overhead
        var bytes = 26 * 16 + 16
        // 16 integer/boolean/long columns (8 bytes each in CursorWindow)
        bytes += 16 * 8
        fun addText(s: String?) {
            if (s != null) bytes += s.toByteArray(Charsets.UTF_8).size + 1
        }
        addText(entity.name)
        addText(entity.mimeType)
        addText(entity.thumbnailPath)
        addText(entity.localPath)
        addText(entity.remoteUniqueId)
        addText(entity.thumbnailRemoteUniqueId)
        addText(entity.splitGroupId)
        addText(entity.virtualId)
        addText(entity.virtualParentId)
        addText(entity.offlinePath)
        return bytes
    }

    /**
     * Simulates Android `SQLiteCursor.fillWindow` + `DatabaseUtils.cursorPickFillWindowStartPosition`
     * over [rows] with a fixed [windowBytes] buffer (2 MB on Android API 28+).
     * Returns the first failing row index if the cursor window refill fails to reach `requiredPos`
     * (throwing `IllegalStateException: Couldn't read row <idx>, col 0 from CursorWindow`), or `null`
     * if every row can be read safely.
     */
    fun simulateAndroidCursorWindowFailureRow(
        rows: List<DriveItemEntity>,
        windowBytes: Int = ANDROID_CURSOR_WINDOW_BYTES
    ): Int? {
        if (rows.isEmpty()) return null
        val rowSizes = IntArray(rows.size) { estimateEntityCursorWindowBytes(rows[it]) }

        fun fillWindow(startPos: Int): Int {
            var used = 0
            var count = 0
            var idx = startPos
            while (idx < rowSizes.size) {
                val sz = rowSizes[idx]
                if (used + sz > windowBytes) break
                used += sz
                count++
                idx++
            }
            return count
        }

        var windowStart = 0
        var windowCount = fillWindow(0)
        val initialCapacity = windowCount
        if (windowCount == 0) return 0

        for (pos in rows.indices) {
            if (pos < windowStart || pos >= windowStart + windowCount) {
                // Exact Android DatabaseUtils.cursorPickFillWindowStartPosition(requiredPos, capacity)
                val newStart = (pos - initialCapacity / 3).coerceAtLeast(0)
                val newCount = fillWindow(newStart)
                windowStart = newStart
                windowCount = newCount
                if (pos < windowStart || pos >= windowStart + windowCount) {
                    return pos
                }
            }
        }
        return null
    }

    /**
     * Computes peak single-page `CursorWindow` bytes across all chunks of size [pageSize].
     */
    fun peakChunkWindowBytes(rows: List<DriveItemEntity>, pageSize: Int = DEFAULT_PAGE_SIZE): Int {
        if (rows.isEmpty()) return 0
        var peak = 0
        var i = 0
        while (i < rows.size) {
            val end = (i + pageSize).coerceAtMost(rows.size)
            var sum = 0
            for (j in i until end) {
                sum += estimateEntityCursorWindowBytes(rows[j])
            }
            if (sum > peak) peak = sum
            i = end
        }
        return peak
    }
}
