package com.awd.teledrive.core.utils

/**
 * The cache size rule, like a security-camera recorder: everything that counts as cache is sorted
 * from newest to oldest, the newest are kept until the limit is reached, everything older goes.
 *
 * Previews (thumbnails, sharp grid pictures) are tiny and make every grid look right, so they are
 * kept before big cached files: opened videos, photos and documents are removed first (oldest
 * first), previews only when the limit cannot be met otherwise.
 *
 * Pure logic (no Android), tested in CachePlanTest.
 */
object CachePlan {

    /**
     * One cached file. [owner] says who may delete it (an account's Telegram cache or the app).
     * [preview] marks small preview pictures, which stay longer than big cached files.
     */
    data class Entry(
        val owner: String,
        val size: Long,
        val modifiedMs: Long,
        val path: String = "",
        val preview: Boolean = false
    )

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
        val cap = budget.coerceAtLeast(0L)
        // Files being written right now always stay (and count first).
        val (protectedFiles, others) = entries.partition { it.modifiedMs > protectNewerThanMs }
        protectedFiles.forEach {
            val size = it.size.coerceAtLeast(0L)
            used += size
            kept[it.owner] = (kept[it.owner] ?: 0L) + size
        }
        // Previews first, then the rest; within each group newest first (for equal times the
        // smaller file first, so the result is stable).
        val sorted = others.sortedWith(
            compareByDescending<Entry> { it.preview }
                .thenByDescending { it.modifiedMs }
                .thenBy { it.size }
                .thenBy { it.path }
        )
        for (e in sorted) {
            val size = e.size.coerceAtLeast(0L)
            if (used + size <= cap) {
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
