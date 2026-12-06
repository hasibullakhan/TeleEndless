package com.awd.teledrive.core.utils

/**
 * Which parts of a video file are enough to draw its first picture, so a sharp grid preview needs
 * only a few MB instead of the whole video.
 *
 * MP4/MOV files are made of boxes. A player needs the `moov` box (the index) and the start of the
 * `mdat` box (the first key frame). Phones usually write `mdat` first and `moov` at the end;
 * streaming-friendly files put `moov` first. The top-level box headers in the first bytes of the
 * file tell which case it is and where `moov` lies.
 *
 * Pure logic (no Android), tested in VideoPreviewRangesTest.
 */
object VideoPreviewRanges {

    data class Range(val offset: Long, val length: Long)

    /** Bytes downloaded first to read the box layout. */
    const val PROBE_BYTES = 512L * 1024

    /** Room for the first key frame after the start of `mdat` (4K key frames stay below this). */
    const val FIRST_FRAME_BYTES = 3L * 1024 * 1024

    /** Above this the preview is not worth it (Telegram's own small thumbnail stays). */
    const val MAX_TOTAL_BYTES = 24L * 1024 * 1024

    /** Files up to this size are simply downloaded whole. */
    const val WHOLE_FILE_BYTES = 8L * 1024 * 1024

    /** For formats without readable boxes (MKV, WebM, AVI ...): the start and the end of the file. */
    const val GENERIC_HEAD_BYTES = 6L * 1024 * 1024
    const val GENERIC_TAIL_BYTES = 2L * 1024 * 1024

    /**
     * The ranges to download, or null when a preview would need too much.
     *
     * @param head the first bytes of the file (at least [PROBE_BYTES] when the file is that large).
     * @param fileSize the whole file size.
     */
    fun plan(head: ByteArray, fileSize: Long): List<Range>? {
        if (fileSize <= 0L) return null
        if (fileSize <= WHOLE_FILE_BYTES) return listOf(Range(0, fileSize))
        val boxes = topLevelBoxes(head, fileSize)
        val moov = boxes.firstOrNull { it.type == "moov" }
        val mdat = boxes.firstOrNull { it.type == "mdat" }
        val ranges = when {
            boxes.isEmpty() || boxes.first().type != "ftyp" -> generic(fileSize)
            moov != null && (mdat == null || moov.offset < mdat.offset) -> {
                // Index first: everything up to the end of moov, plus the first key frame after it.
                val end = minOf(fileSize, moov.offset + moov.size + FIRST_FRAME_BYTES)
                listOf(Range(0, end))
            }
            mdat != null -> {
                // Data first, index after it (written by phone cameras).
                val headEnd = minOf(fileSize, mdat.offset + mdat.headerSize + FIRST_FRAME_BYTES)
                val moovStart = mdat.offset + mdat.size
                if (moovStart >= fileSize) return null
                if (moovStart <= headEnd) listOf(Range(0, fileSize))
                else listOf(Range(0, headEnd), Range(moovStart, fileSize - moovStart))
            }
            else -> generic(fileSize)
        }
        return ranges.takeIf { r -> r.sumOf { it.length } <= MAX_TOTAL_BYTES }
    }

    private fun generic(fileSize: Long): List<Range> {
        if (fileSize <= GENERIC_HEAD_BYTES + GENERIC_TAIL_BYTES) return listOf(Range(0, fileSize))
        return listOf(Range(0, GENERIC_HEAD_BYTES), Range(fileSize - GENERIC_TAIL_BYTES, GENERIC_TAIL_BYTES))
    }

    data class Box(val type: String, val offset: Long, val size: Long, val headerSize: Int)

    /**
     * Reads the top-level box headers that lie inside [head]. Stops at the first header that is
     * not inside the downloaded bytes or does not look like a box.
     */
    fun topLevelBoxes(head: ByteArray, fileSize: Long): List<Box> {
        val out = ArrayList<Box>()
        var pos = 0L
        while (pos + 8 <= head.size && pos < fileSize) {
            val p = pos.toInt()
            var size = u32(head, p)
            val type = String(head, p + 4, 4, Charsets.ISO_8859_1)
            if (!type.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == ' ' }) break
            var headerSize = 8
            if (size == 1L) {
                if (pos + 16 > head.size) break
                size = u64(head, p + 8)
                headerSize = 16
            } else if (size == 0L) {
                size = fileSize - pos
            }
            if (size < headerSize || pos + size > fileSize) break
            out += Box(type, pos, size, headerSize)
            if (type == "mdat" || type == "moov") {
                // Enough to plan; the next header may be far away.
                if (out.any { it.type == "mdat" } && out.any { it.type == "moov" }) break
                if (type == "mdat") break
            }
            pos += size
        }
        return out
    }

    private fun u32(b: ByteArray, i: Int): Long =
        ((b[i].toLong() and 0xFF) shl 24) or ((b[i + 1].toLong() and 0xFF) shl 16) or
            ((b[i + 2].toLong() and 0xFF) shl 8) or (b[i + 3].toLong() and 0xFF)

    private fun u64(b: ByteArray, i: Int): Long = (u32(b, i) shl 32) or u32(b, i + 4)
}
