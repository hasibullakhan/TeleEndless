package com.awd.teledrive.core.utils

/**
 * The cache size rule, like a security-camera recorder: everything that counts as cache is sorted
 * from newest to oldest, the newest are kept until the limit is reached, everything older goes.
 *
 * Pure logic (no Android), tested in CachePlanTest.
 */
object CachePlan {

    /** One cached file. [owner] says who may delete it (an account's Telegram cache or the app). */
    data class Entry(val owner: String, val size: Long, val modifiedMs: Long, val path: String = "")

    data class Result(
        /** Files that have to go, oldest first. */
        val remove: List<Entry>,
        /** Bytes that stay, per owner (used as Telegram's own size limit for that account). */
        val keptBytesByOwner: Map<String, Long>,
        val totalBytes: Long,
        val keptBytes: Long
    )

    /**
     * @param budget bytes the trimmable files may use together (limit minus what cannot be trimmed).
     * @param protectNewerThanMs files changed after this time are never removed (a download or a
     *   preview that is being written right now); they still count.
     */
    fun plan(entries: List<Entry>, budget: Long, protectNewerThanMs: Long = Long.MAX_VALUE): Result {
        val total = entries.sumOf { it.size.coerceAtLeast(0L) }
        val kept = LinkedHashMap<String, Long>()
        val remove = ArrayList<Entry>()
        var used = 0L
        // Newest first; for equal times the bigger file goes first, so the result is stable.
        val sorted = entries.sortedWith(compareByDescending<Entry> { it.modifiedMs }.thenBy { it.size }.thenBy { it.path })
        for (e in sorted) {
            val size = e.size.coerceAtLeast(0L)
            val fits = used + size <= budget.coerceAtLeast(0L)
            if (fits || e.modifiedMs > protectNewerThanMs) {
                used += size
                kept[e.owner] = (kept[e.owner] ?: 0L) + size
            } else {
                remove += e
            }
        }
        // Owners whose files all go still get an entry (0 bytes).
        entries.forEach { kept.putIfAbsent(it.owner, 0L) }
        return Result(remove.sortedBy { it.modifiedMs }, kept, total, used)
    }
}
