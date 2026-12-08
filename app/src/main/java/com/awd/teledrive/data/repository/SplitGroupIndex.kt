package com.awd.teledrive.data.repository

/**
 * Which parts of every big file (stored in parts) are in the database, and how big they are together
 * (pure, unit-tested). Used to show ONE item with the real size, and to tell a complete file from one
 * where a part never arrived in Telegram.
 */
class SplitGroupIndex private constructor(private val groups: Map<String, Group>) {

    data class Part(val chatId: Long, val groupId: String, val partIndex: Int, val totalParts: Int, val size: Long)

    private class Group(val totalParts: Int, val sizes: Map<Int, Long>)

    data class Info(
        /** Size to show for the whole file. */
        val size: Long,
        val partsPresent: Int,
        val totalParts: Int,
        /** A part is missing in Telegram and no upload is running for it: the file cannot be opened. */
        val incomplete: Boolean
    )

    /**
     * [masterSize]: the size in the master record (written only when every part arrived);
     * [uploadingSize]: the size of an upload of this file that is still running or paused.
     */
    fun info(chatId: Long, groupId: String, totalParts: Int, fallbackSize: Long, masterSize: Long?, uploadingSize: Long?): Info {
        val g = groups[key(chatId, groupId)]
        val total = maxOf(totalParts, g?.totalParts ?: 0, 1)
        val present = g?.sizes?.size ?: 0
        val sum = g?.sizes?.values?.sum() ?: 0L
        return when {
            masterSize != null && masterSize > 0L -> Info(masterSize, present, total, false)
            uploadingSize != null && uploadingSize > 0L -> Info(uploadingSize, present, total, false)
            // Not known here (for example the parts were not read yet): never call it broken.
            g == null -> Info(fallbackSize, present, total, false)
            present >= total -> Info(sum, present, total, false)
            else -> Info(sum, present, total, true)
        }
    }

    companion object {
        val EMPTY = SplitGroupIndex(emptyMap())

        private fun key(chatId: Long, groupId: String) = "$chatId|$groupId"

        fun build(parts: List<Part>): SplitGroupIndex {
            val totals = HashMap<String, Int>()
            val sizes = HashMap<String, HashMap<Int, Long>>()
            for (p in parts) {
                if (p.groupId.isBlank() || p.partIndex < 0) continue
                val k = key(p.chatId, p.groupId)
                totals[k] = maxOf(totals[k] ?: 0, p.totalParts)
                val m = sizes.getOrPut(k) { HashMap() }
                // The same message can have two rows: count each part once.
                m[p.partIndex] = maxOf(m[p.partIndex] ?: 0L, p.size)
            }
            return SplitGroupIndex(sizes.mapValues { (k, v) -> Group(totals[k] ?: 0, v) })
        }
    }
}
