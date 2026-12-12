package com.awd.teledrive.data.repository

import com.awd.teledrive.data.model.TransferInfo

/**
 * Pure matching helpers for [TransferRepository]:
 * - Keeps TDLib's per-account `fileId` strictly isolated to its owning account slot (A1).
 * - Deduplicates SAF filenames so providers that auto-append MIME extensions do not create
 *   double extensions such as `video.mp4.mp4` (A3).
 */
object TransferUpdateMatcher {

    /**
     * Resolves which preview entry in [previews] belongs to a TDLib file update from [updateSlot].
     * Prefers globally unique [uniqueId] (still verifying owning slot if known), and only matches
     * by per-database [fileId] when the preview belongs to the same [updateSlot].
     */
    fun matchPreviewKey(
        updateSlot: String,
        fileId: Int,
        uniqueId: String,
        previews: Map<String, TransferInfo>,
        previewSlots: Map<String, String>,
        activeSlot: String
    ): String? {
        val normUpdateSlot = updateSlot.ifBlank { "default" }
        val normActiveSlot = activeSlot.ifBlank { "default" }
        if (uniqueId.isNotEmpty() && previews.containsKey(uniqueId)) {
            val owner = previewSlots[uniqueId]?.ifBlank { normActiveSlot } ?: normActiveSlot
            if (owner == normUpdateSlot) return uniqueId
        }
        if (fileId == 0) return null
        return previews.entries.firstOrNull { (key, info) ->
            info.fileId == fileId && (previewSlots[key]?.ifBlank { normActiveSlot } ?: normActiveSlot) == normUpdateSlot
        }?.key
    }

    /**
     * True only when a transfer row may be matched by TDLib's per-database [fileId] for an update
     * originating from [updateSlot]. Never matches across different account slots.
     */
    fun canMatchTransferByFileId(
        updateSlot: String,
        transferSlot: String?,
        activeSlot: String
    ): Boolean {
        val normUpdateSlot = updateSlot.ifBlank { "default" }
        val owner = transferSlot?.ifBlank { activeSlot.ifBlank { "default" } } ?: activeSlot.ifBlank { "default" }
        return owner == normUpdateSlot
    }

    /**
     * Slot-scoped fast-path lookup for [TransferRepository]'s in-memory transfer index.
     * Ensures [localPath], [uniqueId], and [fileId] matches ONLY resolve to a transfer owned by
     * [updateSlot] (remote uniqueIds are identical when two accounts hold the same Telegram file).
     */
    fun matchInMemoryTransferKey(
        updateSlot: String,
        localPath: String,
        uniqueId: String,
        fileId: Int,
        keyBySlotLocalPath: Map<Pair<String, String>, String>,
        keyBySlotUniqueId: Map<Pair<String, String>, String>,
        keyBySlotFileId: Map<Pair<String, Int>, String>,
        inMemoryKeys: Set<String>,
        transferSlots: Map<String, String>,
        activeSlot: String
    ): String? {
        val normUpdateSlot = updateSlot.ifBlank { "default" }
        val normActiveSlot = activeSlot.ifBlank { "default" }

        fun ownsKey(key: String): Boolean {
            if (key !in inMemoryKeys) return false
            val owner = transferSlots[key]?.ifBlank { normActiveSlot } ?: normActiveSlot
            return owner == normUpdateSlot
        }

        if (localPath.isNotEmpty()) {
            keyBySlotLocalPath[normUpdateSlot to localPath]?.takeIf { ownsKey(it) }?.let { return it }
        }
        if (uniqueId.isNotEmpty()) {
            keyBySlotUniqueId[normUpdateSlot to uniqueId]?.takeIf { ownsKey(it) }?.let { return it }
            if (ownsKey(uniqueId)) return uniqueId
        }
        if (fileId != 0) {
            keyBySlotFileId[normUpdateSlot to fileId]?.takeIf { ownsKey(it) }?.let { return it }
        }
        return null
    }

    /**
     * Removes a trailing extension matching [extFromMime] before calling `DocumentFile.createFile`,
     * preventing SAF document providers from producing `name.mp4.mp4`. Keeps the full name if
     * stripping would leave it blank (e.g. `.mp4`).
     */
    fun dedupeSafExtension(fileName: String, extFromMime: String?): String {
        val ext = extFromMime?.trim()?.trimStart('.').orEmpty()
        if (ext.isEmpty()) return fileName
        if (!fileName.endsWith(".$ext", ignoreCase = true)) return fileName
        val stripped = fileName.dropLast(ext.length + 1)
        return stripped.ifEmpty { fileName }
    }
}
