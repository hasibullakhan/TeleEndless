package com.awd.teledrive.data.repository

/**
 * Pure parser, builder, and renamer for TeleEndless Drive captions:
 *   `[TD_SPLIT|ID:<group>|PART:<index>/<total>|NAME:<name>][VF:<vf>] [OTIME:<ms>] [ENC]`
 *   `<name> [VF:<vf>] [OTIME:<ms>] [ENC]`
 *
 * Strips known trailing tags (`[ENC]`, `[OTIME:<digits>]`, `[VF:<id>]`) from the right first so
 * filenames containing `]` or `|` (e.g. `movie [1080p] | cut.mp4`) are never truncated, while
 * keeping the exact existing wire format 100% backward compatible.
 */
object SplitCaption {

    data class SplitMeta(
        val groupId: String,
        val partIndex: Int,
        val totalParts: Int,
        val originalName: String
    )

    private val trailingEncRegex = Regex("\\s*\\[ENC\\]\\s*$")
    private val trailingOtimeRegex = Regex("\\s*\\[OTIME:(\\d+)\\]\\s*$")
    private val trailingVfRegex = Regex("\\s*\\[VF:([^\\]]+)\\]\\s*$")

    private data class StrippedTrailing(
        val body: String,
        val vf: String?,
        val otime: Long?,
        val encrypted: Boolean
    )

    /** Peels off known trailing metadata tags from the end of [caption] in any order. */
    private fun stripTrailingTags(caption: String): StrippedTrailing {
        var remaining = caption.trimEnd()
        var vf: String? = null
        var otime: Long? = null
        var encrypted = false
        while (true) {
            val encMatch = trailingEncRegex.find(remaining)
            if (encMatch != null) {
                encrypted = true
                remaining = remaining.substring(0, encMatch.range.first).trimEnd()
                continue
            }
            val otimeMatch = trailingOtimeRegex.find(remaining)
            if (otimeMatch != null) {
                if (otime == null) otime = otimeMatch.groupValues[1].toLongOrNull()
                remaining = remaining.substring(0, otimeMatch.range.first).trimEnd()
                continue
            }
            val vfMatch = trailingVfRegex.find(remaining)
            if (vfMatch != null) {
                if (vf == null) vf = vfMatch.groupValues[1]
                remaining = remaining.substring(0, vfMatch.range.first).trimEnd()
                continue
            }
            break
        }
        return StrippedTrailing(remaining, vf, otime, encrypted)
    }

    /** Parses `[TD_SPLIT|ID:...|PART:i/n|NAME:...]` even when the filename contains `]` or `|`. */
    fun parseSplitMetadata(caption: String): SplitMeta? {
        val start = caption.indexOf("[TD_SPLIT|")
        if (start == -1) return null
        val stripped = stripTrailingTags(caption)
        val block = stripped.body.substring(start)
        val closeIdx = block.lastIndexOf(']')
        if (closeIdx <= 0) return null
        val inner = block.substring(1, closeIdx) // TD_SPLIT|ID:...|PART:...|NAME:...

        val idMarker = "|ID:"
        val partMarker = "|PART:"
        val nameMarker = "|NAME:"
        val idStart = inner.indexOf(idMarker)
        val partStart = if (idStart != -1) inner.indexOf(partMarker, idStart + idMarker.length) else -1
        val nameStart = if (partStart != -1) inner.indexOf(nameMarker, partStart + partMarker.length) else -1
        if (idStart == -1 || partStart == -1 || nameStart == -1) return null

        val id = inner.substring(idStart + idMarker.length, partStart)
        val partInfo = inner.substring(partStart + partMarker.length, nameStart)
        val partIndex = partInfo.substringBefore('/').toIntOrNull() ?: 0
        val totalParts = partInfo.substringAfter('/').toIntOrNull() ?: 1
        val originalName = inner.substring(nameStart + nameMarker.length)
        return SplitMeta(id, partIndex, totalParts, originalName)
    }

    /** Extracts the trailing `[OTIME:<ms>]` value without colliding with filenames containing `[...]`. */
    fun parseOriginalTimestampTag(caption: String): Long? {
        stripTrailingTags(caption).otime?.let { return it }
        val startTag = "[OTIME:"
        val startIndex = caption.lastIndexOf(startTag)
        if (startIndex == -1) return null
        val endIndex = caption.indexOf(']', startIndex)
        if (endIndex == -1) return null
        return caption.substring(startIndex + startTag.length, endIndex).toLongOrNull()
    }

    /** Extracts the trailing `[VF:<id>]` value without colliding with filenames containing `[...]`. */
    fun parseVirtualFolderTag(caption: String): String? {
        stripTrailingTags(caption).vf?.let { return it }
        val startTag = "[VF:"
        val startIndex = caption.lastIndexOf(startTag)
        if (startIndex == -1) return null
        val endIndex = caption.indexOf(']', startIndex)
        if (endIndex == -1) return null
        return caption.substring(startIndex + startTag.length, endIndex)
    }

    /** Rebuilds a caption for move/copy while preserving `[TD_SPLIT|...]` with `]` or `|` in its name. */
    fun buildTargetCaption(
        existingCaption: String,
        fileName: String,
        targetVirtualFolderId: String,
        isEncrypted: Boolean,
        originalTimestamp: Long = 0L
    ): String {
        val splitMeta = parseSplitMetadata(existingCaption)
        val existingOtime = parseOriginalTimestampTag(existingCaption)
        val otime = existingOtime ?: originalTimestamp.takeIf { it > 0L }
        val vfTag = if (targetVirtualFolderId != "0" && targetVirtualFolderId.isNotBlank()) "[VF:$targetVirtualFolderId]" else ""
        val otimeTag = otime?.let { "[OTIME:$it]" }
        val encTag = if (isEncrypted) "[ENC]" else ""
        return if (splitMeta != null) {
            val splitTag = "[TD_SPLIT|ID:${splitMeta.groupId}|PART:${splitMeta.partIndex}/${splitMeta.totalParts}|NAME:${splitMeta.originalName}]"
            buildString {
                append(splitTag)
                if (vfTag.isNotEmpty()) append(vfTag)
                if (otimeTag != null) append(" ").append(otimeTag)
                if (encTag.isNotEmpty()) append(" ").append(encTag)
            }.trim()
        } else {
            buildString {
                append(fileName)
                if (vfTag.isNotEmpty()) append(" ").append(vfTag)
                if (otimeTag != null) append(" ").append(otimeTag)
                if (encTag.isNotEmpty()) append(" ").append(encTag)
            }.trim()
        }
    }

    /** Renames a file's caption while preserving all trailing metadata tags and `[TD_SPLIT|...]` structure. */
    fun renameCaption(currentCaption: String, newName: String): String {
        val stripped = stripTrailingTags(currentCaption)
        val splitMeta = parseSplitMetadata(currentCaption)
        val vfTag = stripped.vf?.let { "[VF:$it]" } ?: ""
        val otimeTag = stripped.otime?.let { "[OTIME:$it]" }
        val encTag = if (stripped.encrypted) "[ENC]" else ""
        return if (splitMeta != null) {
            val splitTag = "[TD_SPLIT|ID:${splitMeta.groupId}|PART:${splitMeta.partIndex}/${splitMeta.totalParts}|NAME:$newName]"
            buildString {
                append(splitTag)
                if (vfTag.isNotEmpty()) append(vfTag)
                if (otimeTag != null) append(" ").append(otimeTag)
                if (encTag.isNotEmpty()) append(" ").append(encTag)
            }.trim()
        } else {
            buildString {
                append(newName)
                if (vfTag.isNotEmpty()) append(" ").append(vfTag)
                if (otimeTag != null) append(" ").append(otimeTag)
                if (encTag.isNotEmpty()) append(" ").append(encTag)
            }.trim()
        }
    }
}
