package com.awd.teledrive.gallery

/**
 * Where a Gallery item's capture time came from. Stored in the cloud caption so the same
 * chronology comes back after a reinstall or on another phone.
 */
enum class CaptureSource(val code: String) {
    /** EXIF/XMP DateTimeOriginal together with OffsetTimeOriginal: exact instant and local time. */
    EXIF_WITH_OFFSET("exo"),
    /** EXIF DateTimeOriginal without an offset: wall-clock time only, the timezone is unknown. */
    EXIF_LOCAL("exl"),
    /** Video container creation time (MP4/MOV "creation_time"), always UTC. */
    VIDEO_UTC("vid"),
    /** The phone's own media capture date (MediaStore DATE_TAKEN), an instant. */
    DEVICE_TAKEN("dev"),
    /** No reliable capture date. Shown as "Date unknown". */
    UNKNOWN("unk");

    companion object {
        fun fromCode(code: String?): CaptureSource = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/**
 * The capture time of one photo or video, kept exactly as precise as the source allowed.
 *
 * - [localWallClockMs]: the local date and time on the camera's clock, encoded as if it were UTC
 *   (so 15 June 23:30 local is stored as 15 June 23:30 UTC). Used for date headings, so a photo
 *   taken just before midnight stays on its own day on every phone and in every timezone.
 * - [offsetMinutes]: the camera's UTC offset when the file recorded one. Never guessed.
 * - [instantMs]: the real moment (epoch ms) when it is known.
 */
data class CaptureTime(
    val localWallClockMs: Long?,
    val offsetMinutes: Int?,
    val instantMs: Long?,
    val source: CaptureSource
) {
    val isKnown: Boolean get() = source != CaptureSource.UNKNOWN && (localWallClockMs != null || instantMs != null)

    /** Chronological sort key (newest = largest). Unknown dates return null and sort last. */
    val sortKey: Long? get() = instantMs ?: localWallClockMs

    companion object {
        val UNKNOWN = CaptureTime(null, null, null, CaptureSource.UNKNOWN)
    }
}

/**
 * The machine-readable part of a Gallery Backup caption: `[GB:v=1;...]`.
 *
 * Every Gallery upload carries this tag next to the original file name. It marks the message as a
 * Gallery item (never a Drive file), and keeps what is needed to rebuild the Gallery after a
 * reinstall: content hash, original byte length and type, capture time with its source and
 * precision, the source file's modification time and, for files split into parts, the part order.
 * It holds no location or other sensitive metadata (that stays inside the original file only).
 */
data class GalleryTag(
    val version: Int = CURRENT_VERSION,
    val sha256: String?,
    val byteLength: Long,
    val mimeType: String?,
    val capture: CaptureTime,
    val fileModifiedMs: Long? = null,
    val partIndex: Int = 0,
    val partCount: Int = 1,
    val groupId: String? = null,
    /** Camera that took it (EXIF make + model), when the file says so. */
    val camera: String? = null,
    /** Phone model that made the backup. */
    val device: String? = null,
    /** Phone folder (album) it came from. */
    val folder: String? = null
) {
    val isSplit: Boolean get() = partCount > 1

    fun encode(): String {
        val fields = ArrayList<String>(12)
        fields += "v=$version"
        sha256?.takeIf { isHex64(it) }?.let { fields += "sha=${it.lowercase()}" }
        if (byteLength > 0L) fields += "len=$byteLength"
        mimeType?.let(::cleanValue)?.takeIf { it.isNotEmpty() }?.let { fields += "mt=$it" }
        fields += "ds=${capture.source.code}"
        capture.localWallClockMs?.let { fields += "lt=${CaptureTimeParser.formatWallClock(it)}" }
        capture.offsetMinutes?.let { fields += "of=${CaptureTimeParser.formatOffset(it)}" }
        capture.instantMs?.let { fields += "it=$it" }
        fileModifiedMs?.takeIf { it > 0L }?.let { fields += "fm=$it" }
        if (partCount > 1) {
            fields += "p=$partIndex/$partCount"
            groupId?.let(::cleanValue)?.takeIf { it.isNotEmpty() }?.let { fields += "g=$it" }
        }
        camera?.let(::cleanText)?.takeIf { it.isNotEmpty() }?.let { fields += "cam=$it" }
        device?.let(::cleanText)?.takeIf { it.isNotEmpty() }?.let { fields += "dev=$it" }
        folder?.let(::cleanText)?.takeIf { it.isNotEmpty() }?.let { fields += "fd=$it" }
        return "$PREFIX${fields.joinToString(";")}]"
    }

    companion object {
        const val CURRENT_VERSION = 1
        const val PREFIX = "[GB:"
        private val TAG_REGEX = Regex("\\[GB:[^\\]\\n]*\\]")

        fun containsTag(caption: String?): Boolean = caption != null && caption.contains(PREFIX)

        /** Removes every Gallery tag from a caption (used to show the plain file name). */
        fun strip(caption: String): String = caption.replace(TAG_REGEX, "").trim()

        /** Caption text sent to Telegram: the original file name followed by the tag. */
        fun buildCaption(displayName: String, tag: GalleryTag): String {
            val name = displayName.replace('\n', ' ').replace('\r', ' ').trim().take(MAX_NAME_CHARS)
            return "$name ${tag.encode()}"
        }

        /** Parses the last Gallery tag in [caption]; null when there is none or it is unreadable. */
        fun parse(caption: String?): GalleryTag? {
            if (caption.isNullOrEmpty()) return null
            val match = TAG_REGEX.findAll(caption).lastOrNull() ?: return null
            val body = match.value.removePrefix(PREFIX).removeSuffix("]")
            val map = HashMap<String, String>()
            body.split(';').forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) map[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
            }
            val version = map["v"]?.toIntOrNull() ?: return null
            val source = CaptureSource.fromCode(map["ds"])
            val local = map["lt"]?.let(CaptureTimeParser::parseWallClock)
            val offset = map["of"]?.let(CaptureTimeParser::parseOffsetMinutes)
            val instant = map["it"]?.toLongOrNull()
            val capture = if (source == CaptureSource.UNKNOWN || (local == null && instant == null)) {
                CaptureTime.UNKNOWN
            } else {
                CaptureTime(local, offset, instant, source)
            }
            var partIndex = 0
            var partCount = 1
            map["p"]?.split('/')?.takeIf { it.size == 2 }?.let { (i, n) ->
                val pi = i.toIntOrNull()
                val pn = n.toIntOrNull()
                if (pi != null && pn != null && pn in 1..10_000 && pi in 0 until pn) {
                    partIndex = pi
                    partCount = pn
                }
            }
            return GalleryTag(
                version = version,
                sha256 = map["sha"]?.takeIf { isHex64(it) }?.lowercase(),
                byteLength = map["len"]?.toLongOrNull() ?: 0L,
                mimeType = map["mt"]?.takeIf { it.isNotEmpty() },
                capture = capture,
                fileModifiedMs = map["fm"]?.toLongOrNull(),
                partIndex = partIndex,
                partCount = partCount,
                groupId = map["g"]?.takeIf { it.isNotEmpty() },
                camera = map["cam"]?.takeIf { it.isNotEmpty() },
                device = map["dev"]?.takeIf { it.isNotEmpty() },
                folder = map["fd"]?.takeIf { it.isNotEmpty() }
            )
        }

        private const val MAX_NAME_CHARS = 255
        private const val MAX_TEXT_CHARS = 48

        /** Free text (camera, phone, folder): no tag separators, one line, short. */
        private fun cleanText(raw: String): String = cleanValue(raw.replace('[', '(')).replace(Regex("\\s+"), " ").trim().take(MAX_TEXT_CHARS).trim()

        private fun cleanValue(raw: String): String = raw.filter { it != ';' && it != ']' && it != '=' && it != '\n' && it != '\r' }.trim()

        private fun isHex64(s: String): Boolean = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
}
