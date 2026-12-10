package com.awd.teledrive.data.repository

/**
 * Pure scheduler for Home Drive uploads.
 *
 * Rules:
 * - Up to [MAX_PARALLEL_UPLOADS] (3) uploads can run at the same time.
 * - At most [MAX_BIG_UPLOADS] (1) "big" upload can run at once (any file >= [BIG_FILE_THRESHOLD_BYTES]
 *   or any split upload > 2 GB), leaving at least 2 lanes open for smaller files.
 * - Queue order is preserved within each lane class (FIFO for small, FIFO for big). When the single
 *   big lane is busy, waiting big uploads are skipped so queued small uploads can still use free lanes.
 *
 * Caller must hold its own synchronization lock around calls to this class.
 */
class UploadLaneScheduler(
    val maxParallelUploads: Int = MAX_PARALLEL_UPLOADS,
    val maxBigUploads: Int = MAX_BIG_UPLOADS,
    val bigFileThresholdBytes: Long = BIG_FILE_THRESHOLD_BYTES
) {
    companion object {
        const val MAX_PARALLEL_UPLOADS = 3
        const val MAX_BIG_UPLOADS = 1
        const val BIG_FILE_THRESHOLD_BYTES = 256L * 1024L * 1024L

        fun isBigFile(sizeBytes: Long, isSplit: Boolean = false): Boolean =
            isSplit || sizeBytes >= BIG_FILE_THRESHOLD_BYTES
    }

    data class Entry(
        val key: String,
        val isBig: Boolean
    )

    enum class CancelResult {
        NOT_FOUND,
        REMOVED_FROM_QUEUE,
        WAS_ACTIVE
    }

    private val activeSmall = LinkedHashSet<String>()
    private val activeBig = LinkedHashSet<String>()
    private val queued = LinkedHashMap<String, Entry>()

    fun isBig(sizeBytes: Long, isSplit: Boolean = false): Boolean =
        isSplit || sizeBytes >= bigFileThresholdBytes

    fun contains(key: String): Boolean =
        key in activeSmall || key in activeBig || queued.containsKey(key)

    fun isActive(key: String): Boolean =
        key in activeSmall || key in activeBig

    fun isQueued(key: String): Boolean =
        queued.containsKey(key)

    fun activeCount(): Int = activeSmall.size + activeBig.size

    fun activeBigCount(): Int = activeBig.size

    fun activeSmallCount(): Int = activeSmall.size

    fun queuedCount(): Int = queued.size

    fun isIdle(): Boolean = activeCount() == 0 && queued.isEmpty()

    fun activeKeys(): Set<String> = LinkedHashSet<String>(activeCount()).apply {
        addAll(activeSmall)
        addAll(activeBig)
    }

    fun queuedKeys(): List<String> = queued.keys.toList()

    /** Adds [key] to the waiting queue. Returns false if [key] is already active or queued. */
    fun enqueue(key: String, isBig: Boolean): Boolean {
        if (contains(key)) return false
        queued[key] = Entry(key, isBig)
        return true
    }

    /**
     * Picks every queued upload that can legally start right now and marks them active.
     * Big uploads never starve small uploads when the big lane is already occupied.
     */
    fun pickNextToStart(): List<Entry> {
        if (queued.isEmpty() || activeCount() >= maxParallelUploads) return emptyList()
        val started = ArrayList<Entry>(maxParallelUploads)
        val iterator = queued.entries.iterator()
        while (iterator.hasNext() && activeCount() < maxParallelUploads) {
            val entry = iterator.next().value
            if (entry.isBig) {
                if (activeBig.size < maxBigUploads) {
                    iterator.remove()
                    activeBig.add(entry.key)
                    started.add(entry)
                }
            } else {
                iterator.remove()
                activeSmall.add(entry.key)
                started.add(entry)
            }
        }
        return started
    }

    /** Updates an active or queued key when TDLib assigns a real remote uniqueId. */
    fun rename(oldKey: String, newKey: String) {
        if (oldKey == newKey) return
        if (activeSmall.remove(oldKey)) {
            activeSmall.add(newKey)
        }
        if (activeBig.remove(oldKey)) {
            activeBig.add(newKey)
        }
        val existing = queued[oldKey]
        if (existing != null && !queued.containsKey(newKey)) {
            // Preserve exact insertion order in queued LinkedHashMap.
            val rebuilt = LinkedHashMap<String, Entry>(queued.size)
            for ((k, v) in queued) {
                if (k == oldKey) {
                    rebuilt[newKey] = v.copy(key = newKey)
                } else {
                    rebuilt[k] = v
                }
            }
            queued.clear()
            queued.putAll(rebuilt)
        }
    }

    /** Releases the lane held by [key]. Returns true if [key] was active. */
    fun markFinished(key: String): Boolean {
        val removedSmall = activeSmall.remove(key)
        val removedBig = activeBig.remove(key)
        return removedSmall || removedBig
    }

    /** Cancels [key] from either the waiting queue or the active set. */
    fun cancel(key: String): CancelResult {
        if (queued.remove(key) != null) return CancelResult.REMOVED_FROM_QUEUE
        if (activeSmall.remove(key) || activeBig.remove(key)) return CancelResult.WAS_ACTIVE
        return CancelResult.NOT_FOUND
    }

    /** Clears all active and queued entries; returns keys that were still waiting in the queue. */
    fun clear(): List<String> {
        val waiting = queued.keys.toList()
        queued.clear()
        activeSmall.clear()
        activeBig.clear()
        return waiting
    }
}
