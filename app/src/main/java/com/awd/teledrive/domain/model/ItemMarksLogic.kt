package com.awd.teledrive.domain.model

/**
 * Pure rules for [ItemMarks]: how two copies merge, what is in the trash or starred, and how the
 * plain trash lists of older app versions are taken over. No Android or Telegram code here, so it is
 * covered by unit tests.
 */
object ItemMarksLogic {
    const val FILE = "f:"
    const val VFOLDER = "v:"
    const val CHAT = "c:"

    fun fileKey(chatId: Long, messageId: Long): String = "$FILE${chatId}_$messageId"
    fun vfKey(virtualId: String): String = "$VFOLDER$virtualId"
    fun chatKey(chatId: Long): String = "$CHAT$chatId"
    fun galleryKey(sha256: String, length: Long): String = "${sha256.lowercase()}:$length"

    fun isDriveKey(key: String): Boolean = key.startsWith(FILE) || key.startsWith(VFOLDER) || key.startsWith(CHAT)

    /**
     * Gallery: all cloud copies were deleted for good, and since then the bytes were neither allowed
     * again ("back up again") nor put in the trash again (a copy that came back and was trashed gets
     * its normal 30 days).
     */
    fun isPurged(m: ItemMarks?): Boolean = m != null && m.pg > 0L && m.pg > m.un && m.pg > m.tr

    fun isTrashed(m: ItemMarks?): Boolean = m != null && m.tr > m.un && !isPurged(m)

    /** null when the user never starred or unstarred the item. */
    fun starState(m: ItemMarks?): Boolean? = when {
        m == null -> null
        m.st == 0L && m.us == 0L -> null
        else -> m.st > m.us
    }

    fun isStarred(m: ItemMarks?): Boolean = starState(m) == true

    /** Trash entries that may be deleted for good automatically: in the trash since before [cutoffMs]. */
    fun autoDeleteDue(m: ItemMarks?, cutoffMs: Long): Boolean = isTrashed(m) && !m!!.lg && m.tr < cutoffMs

    // Each change gets a time later than the opposite change it replaces, so a phone whose clock is
    // behind another phone's still sees its own action take effect.
    fun trashed(m: ItemMarks?, nowMs: Long): ItemMarks {
        val b = m ?: ItemMarks()
        return b.copy(tr = maxOf(nowMs, b.un + 1, b.pg + 1, b.tr), lg = false)
    }

    fun restored(m: ItemMarks?, nowMs: Long): ItemMarks {
        val b = m ?: ItemMarks()
        return b.copy(un = maxOf(nowMs, b.tr + 1, b.pg + 1, b.un))
    }

    fun purged(m: ItemMarks?, nowMs: Long): ItemMarks {
        val b = m ?: ItemMarks()
        return b.copy(pg = maxOf(nowMs, b.un + 1, b.tr + 1, b.pg))
    }

    fun starred(m: ItemMarks?, star: Boolean, nowMs: Long): ItemMarks {
        val b = m ?: ItemMarks()
        return if (star) b.copy(st = maxOf(nowMs, b.us + 1, b.st)) else b.copy(us = maxOf(nowMs, b.st + 1, b.us))
    }

    fun placed(m: ItemMarks?, virtualId: String, nowMs: Long): ItemMarks {
        val b = m ?: ItemMarks()
        return b.copy(vf = virtualId.ifBlank { "0" }, vfAt = maxOf(nowMs, b.vfAt + 1))
    }

    /** Field by field: the later change wins. Same result in any order (commutative, idempotent). */
    fun merge(a: ItemMarks, b: ItemMarks): ItemMarks {
        val lg = when {
            a.tr > b.tr -> a.lg
            b.tr > a.tr -> b.lg
            else -> a.lg && b.lg
        }
        val (vf, vfAt) = when {
            a.vfAt > b.vfAt -> a.vf to a.vfAt
            b.vfAt > a.vfAt -> b.vf to b.vfAt
            // Same time on two phones: pick one in a fixed way so both end up equal.
            else -> listOfNotNull(a.vf, b.vf).maxOrNull() to a.vfAt
        }
        return ItemMarks(
            tr = maxOf(a.tr, b.tr),
            un = maxOf(a.un, b.un),
            st = maxOf(a.st, b.st),
            us = maxOf(a.us, b.us),
            vf = vf,
            vfAt = vfAt,
            lg = lg,
            pg = maxOf(a.pg, b.pg)
        )
    }

    fun mergeMaps(a: Map<String, ItemMarks>, b: Map<String, ItemMarks>): Map<String, ItemMarks> {
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val out = HashMap<String, ItemMarks>(a.size + b.size)
        out.putAll(a)
        b.forEach { (k, m) -> out[k] = out[k]?.let { merge(it, m) } ?: m }
        return out
    }

    /** "chatId_messageId" -> (chatId, messageId), or null for anything else (message-id-only keys). */
    fun parseChatMessageKey(key: String): Pair<Long, Long>? {
        val sep = key.lastIndexOf('_')
        if (sep <= 0 || sep == key.length - 1) return null
        val chat = key.substring(0, sep).toLongOrNull() ?: return null
        val msg = key.substring(sep + 1).toLongOrNull() ?: return null
        return chat to msg
    }

    /**
     * Normalizes a Unix epoch timestamp to milliseconds.
     * Real Unix epoch seconds (2001..5138: 1_000_000_000L..99_999_999_999L) are scaled to ms.
     * Values already in ms (>= 100_000_000_000L) or small synthetic test numbers (< 1_000_000_000L) stay unchanged.
     */
    fun normalizeEpochMs(raw: Long): Long = when {
        raw <= 0L -> 0L
        raw in 1_000_000_000L..99_999_999_999L -> raw * 1000L
        else -> raw
    }

    /** Converts manifest updatedAt (normally seconds, or ms if already >= 1e11) to milliseconds without overflow. */
    fun updatedAtToMs(rawSecOrMs: Long): Long = when {
        rawSecOrMs <= 0L -> 0L
        rawSecOrMs >= 100_000_000_000L -> rawSecOrMs
        else -> rawSecOrMs * 1000L
    }

    /**
     * Trash marks from the plain trash lists of an older manifest. Keys that hold only a message id
     * are left out: the same id exists in many chats, and older versions always wrote the
     * "chatId_messageId" key next to it.
     */
    fun fromLegacyTrash(
        trashedFileIds: Map<String, Long>,
        trashedFolderIds: Map<String, Long>,
        savedMessagesChatId: Long = 0L
    ): Map<String, ItemMarks> {
        val out = HashMap<String, ItemMarks>()
        trashedFileIds.forEach { (key, at) ->
            val (rawChat, msg) = parseChatMessageKey(key) ?: return@forEach
            val chat = if (rawChat == 0L && savedMessagesChatId != 0L) savedMessagesChatId else rawChat
            val normalizedAt = normalizeEpochMs(at)
            if (normalizedAt > 0L) {
                val markKey = fileKey(chat, msg)
                val incoming = ItemMarks(tr = normalizedAt, lg = true)
                out[markKey] = out[markKey]?.let { merge(it, incoming) } ?: incoming
            }
        }
        trashedFolderIds.forEach { (key, at) ->
            val normalizedAt = normalizeEpochMs(at)
            if (normalizedAt <= 0L) return@forEach
            when {
                key.startsWith("vf_") -> {
                    val markKey = vfKey(key)
                    val incoming = ItemMarks(tr = normalizedAt, lg = true)
                    out[markKey] = out[markKey]?.let { merge(it, incoming) } ?: incoming
                }
                key.toLongOrNull() != null -> {
                    val markKey = chatKey(key.toLong())
                    val incoming = ItemMarks(tr = normalizedAt, lg = true)
                    out[markKey] = out[markKey]?.let { merge(it, incoming) } ?: incoming
                }
            }
        }
        return out
    }

    /**
     * Rewrites legacy/uninitialized "f:0_<msgId>" keys to "f:<savedMessagesChatId>_<msgId>" so keys
     * created before Saved Messages chat id was known always match after reinstall.
     */
    fun normalizeZeroChatKeys(items: Map<String, ItemMarks>, savedMessagesChatId: Long): Map<String, ItemMarks> {
        if (savedMessagesChatId == 0L || items.isEmpty()) return items
        val zeroPrefix = "${FILE}0_"
        if (items.keys.none { it.startsWith(zeroPrefix) }) return items
        val out = HashMap<String, ItemMarks>(items.size)
        items.forEach { (k, m) ->
            val targetKey = if (k.startsWith(zeroPrefix)) {
                "$FILE${savedMessagesChatId}_${k.removePrefix(zeroPrefix)}"
            } else {
                k
            }
            out[targetKey] = out[targetKey]?.let { merge(it, m) } ?: m
        }
        return out
    }

    /**
     * Merges the item marks of two manifests. A manifest written by an older version (no marks) only
     * shows a restore by leaving the entry out, so:
     * - an older-version manifest that is NEWER than the other side restores the other side's trash
     *   entries from before it that it does not list (only when that legacy side has a proven
     *   non-zero timestamp and [allowBaseLegacyRestore]/[allowOtherLegacyRestore] permits it);
     * - an older-version manifest that is OLDER than the other side only adds trash entries made after
     *   the other side was written (the other side had seen and removed the rest).
     */
    fun mergeManifestItems(
        baseItems: Map<String, ItemMarks>, baseLegacy: Boolean, baseLegacyFiles: Map<String, Long>, baseLegacyFolders: Map<String, Long>, baseUpdatedAtSec: Long,
        otherItems: Map<String, ItemMarks>, otherLegacy: Boolean, otherLegacyFiles: Map<String, Long>, otherLegacyFolders: Map<String, Long>, otherUpdatedAtSec: Long,
        savedMessagesChatId: Long = 0L,
        allowBaseLegacyRestore: Boolean = true,
        allowOtherLegacyRestore: Boolean = true
    ): Map<String, ItemMarks> {
        val bMs = updatedAtToMs(baseUpdatedAtSec)
        val oMs = updatedAtToMs(otherUpdatedAtSec)
        var b = normalizeZeroChatKeys(
            if (baseLegacy) fromLegacyTrash(baseLegacyFiles, baseLegacyFolders, savedMessagesChatId) else baseItems,
            savedMessagesChatId
        )
        var o = normalizeZeroChatKeys(
            if (otherLegacy) fromLegacyTrash(otherLegacyFiles, otherLegacyFolders, savedMessagesChatId) else otherItems,
            savedMessagesChatId
        )
        val bLegacyKeys = if (baseLegacy) b.keys.toSet() else emptySet()
        val oLegacyKeys = if (otherLegacy) o.keys.toSet() else emptySet()
        if (allowOtherLegacyRestore && otherLegacy && oMs > 0L && oMs < bMs) o = o.filter { (k, m) -> k in b || m.tr > bMs }
        if (allowBaseLegacyRestore && baseLegacy && bMs > 0L && bMs < oMs) b = b.filter { (k, m) -> k in o || m.tr > oMs }
        var merged = mergeMaps(b, o)
        val otherCanRestore = otherLegacy && allowOtherLegacyRestore && oMs > 0L &&
            (if (!baseLegacy) oMs > bMs else oMs >= bMs)
        val baseCanRestore = baseLegacy && allowBaseLegacyRestore && bMs > 0L &&
            (if (!otherLegacy) bMs > oMs else bMs >= oMs)
        if (otherCanRestore) merged = legacyRestores(merged, oLegacyKeys, oMs)
        if (baseCanRestore) merged = legacyRestores(merged, bLegacyKeys, bMs)
        return merged
    }

    private fun legacyRestores(items: Map<String, ItemMarks>, listed: Set<String>, legacyMs: Long): Map<String, ItemMarks> {
        if (legacyMs <= 0L) return items
        return items.mapValues { (k, m) ->
            if (isDriveKey(k) && isTrashed(m) && m.tr <= legacyMs && k !in listed) m.copy(un = maxOf(m.un, legacyMs)) else m
        }
    }

    /** Plain trash lists for older readers: "chatId_messageId" -> trashed at. */
    fun trashedFiles(items: Map<String, ItemMarks>): Map<String, Long> {
        val out = HashMap<String, Long>()
        items.forEach { (k, m) -> if (k.startsWith(FILE) && isTrashed(m)) out[k.removePrefix(FILE)] = m.tr }
        return out
    }

    /** Virtual folder id or channel chat id -> trashed at. */
    fun trashedFolders(items: Map<String, ItemMarks>): Map<String, Long> {
        val out = HashMap<String, Long>()
        items.forEach { (k, m) ->
            if (!isTrashed(m)) return@forEach
            when {
                k.startsWith(VFOLDER) -> out[k.removePrefix(VFOLDER)] = m.tr
                k.startsWith(CHAT) -> out[k.removePrefix(CHAT)] = m.tr
            }
        }
        return out
    }

    /** True when [m] carries any durable mark (trash, restore, star, unstar, placement, or purge). */
    fun isNonEmpty(m: ItemMarks): Boolean =
        m.tr != 0L || m.st != 0L || m.us != 0L || m.vfAt != 0L || m.pg != 0L ||
            // A restore only matters while an older trash entry could still arrive from another copy.
            m.un != 0L

    /** Drops marks that no longer say anything (never starred, not in the trash, no own place). */
    fun compact(items: Map<String, ItemMarks>): Map<String, ItemMarks> = items.filterValues(::isNonEmpty)

    data class IncrementalMarksResult(
        val items: Map<String, ItemMarks>,
        val trashedFileIds: Map<String, Long>,
        val trashedFolderIds: Map<String, Long>,
        val changed: Boolean,
        val folderMarkChanged: Boolean
    )

    /**
     * Applies [transform] only to [keys] and incrementally updates [currentItems],
     * [currentTrashedFiles], and [currentTrashedFolders] without scanning or rebuilding
     * untouched entries. Unmodified maps are returned by reference with zero allocations.
     */
    fun applyIncrementalDelta(
        currentItems: Map<String, ItemMarks>,
        currentTrashedFiles: Map<String, Long>,
        currentTrashedFolders: Map<String, Long>,
        keys: Collection<String>,
        transform: (String, ItemMarks?) -> ItemMarks?
    ): IncrementalMarksResult {
        if (keys.isEmpty()) {
            return IncrementalMarksResult(
                items = currentItems,
                trashedFileIds = currentTrashedFiles,
                trashedFolderIds = currentTrashedFolders,
                changed = false,
                folderMarkChanged = false
            )
        }
        var nextItems: HashMap<String, ItemMarks>? = null
        var nextTrashedFiles: HashMap<String, Long>? = null
        var nextTrashedFolders: HashMap<String, Long>? = null
        var changed = false
        var folderMarkChanged = false

        for (key in keys) {
            val existing = (nextItems ?: currentItems)[key]
            val rawUpdated = transform(key, existing)
            val normalized = rawUpdated?.takeIf(::isNonEmpty)
            if (normalized == existing) continue

            changed = true
            val itemsMap = nextItems ?: HashMap(currentItems).also { nextItems = it }
            if (normalized == null) {
                itemsMap.remove(key)
            } else {
                itemsMap[key] = normalized
            }

            when {
                key.startsWith(FILE) -> {
                    val plainKey = key.removePrefix(FILE)
                    val newTrashAt = if (isTrashed(normalized)) normalized!!.tr else null
                    val existingTrashAt = (nextTrashedFiles ?: currentTrashedFiles)[plainKey]
                    if (newTrashAt != existingTrashAt) {
                        val tfMap = nextTrashedFiles ?: HashMap(currentTrashedFiles).also { nextTrashedFiles = it }
                        if (newTrashAt == null) tfMap.remove(plainKey) else tfMap[plainKey] = newTrashAt
                    }
                }
                key.startsWith(VFOLDER) -> {
                    folderMarkChanged = true
                    val plainKey = key.removePrefix(VFOLDER)
                    val newTrashAt = if (isTrashed(normalized)) normalized!!.tr else null
                    val existingTrashAt = (nextTrashedFolders ?: currentTrashedFolders)[plainKey]
                    if (newTrashAt != existingTrashAt) {
                        val tfdMap = nextTrashedFolders ?: HashMap(currentTrashedFolders).also { nextTrashedFolders = it }
                        if (newTrashAt == null) tfdMap.remove(plainKey) else tfdMap[plainKey] = newTrashAt
                    }
                }
                key.startsWith(CHAT) -> {
                    folderMarkChanged = true
                    val plainKey = key.removePrefix(CHAT)
                    val newTrashAt = if (isTrashed(normalized)) normalized!!.tr else null
                    val existingTrashAt = (nextTrashedFolders ?: currentTrashedFolders)[plainKey]
                    if (newTrashAt != existingTrashAt) {
                        val tfdMap = nextTrashedFolders ?: HashMap(currentTrashedFolders).also { nextTrashedFolders = it }
                        if (newTrashAt == null) tfdMap.remove(plainKey) else tfdMap[plainKey] = newTrashAt
                    }
                }
            }
        }

        return IncrementalMarksResult(
            items = nextItems ?: currentItems,
            trashedFileIds = nextTrashedFiles ?: currentTrashedFiles,
            trashedFolderIds = nextTrashedFolders ?: currentTrashedFolders,
            changed = changed,
            folderMarkChanged = folderMarkChanged
        )
    }
}
