package com.awd.teledrive.core.utils

import android.content.Context
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.awd.teledrive.gallery.CaptureTimeParser
import java.io.File
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * Extracts and orders original phone timestamps for uploaded files (Home Drive & Vault).
 *
 * Priority per file:
 *  1. Embedded media capture date (image EXIF DateTimeOriginal / video METADATA_KEY_DATE)
 *  2. Provider capture / modified timestamp (MediaStore DATE_TAKEN -> Document last_modified -> DATE_MODIFIED)
 *  3. Filename date pattern (IMG_YYYYMMDD_HHMMSS, Screenshot_YYYY-MM-DD-HH-MM-SS, IMG-YYYYMMDD-WAxxxx, ...)
 *  4. Original local File.lastModified() (never a newly staged temp copy)
 *  5. Deterministic batch selection-order fallback when a file has no reliable date.
 */
object FileTimestampResolver {

    /** 2000-01-01T00:00:00Z — rejects unset 1970/1904 epoch placeholders. */
    const val MIN_VALID_MS = 946_684_800_000L

    /** Reject corrupt far-future timestamps more than 24 hours ahead of the clock. */
    const val MAX_FUTURE_SKEW_MS = 24L * 60 * 60 * 1000L

    private const val SECONDS_CUTOFF = 10_000_000_000L

    private val dateTimeNameRegex = Regex(
        """(?<!\d)(20\d{2}|199\d)[-_.]?(\d{2})[-_.]?(\d{2})[-_ T](\d{2})[-_.:]?(\d{2})[-_.:]?(\d{2})(?:[-_.](\d{1,3}))?(?!\d)"""
    )
    private val whatsappNameRegex = Regex(
        """(?i)(?:^|[^a-z0-9])(?:IMG|VID|AUD|DOC|PTT)[-_](20\d{2}|199\d)(\d{2})(\d{2})[-_]WA(\d{1,6})(?!\d)"""
    )
    private val dateOnlyNameRegex = Regex(
        """(?<!\d)(20\d{2}|199\d)[-_.]?(\d{2})[-_.]?(\d{2})(?!\d)"""
    )

    /** True when [ms] is a plausible epoch-millisecond timestamp (year >= 2000, not far future). */
    fun isPlausible(ms: Long?, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (ms == null || ms < MIN_VALID_MS) return false
        return ms <= nowMs + MAX_FUTURE_SKEW_MS
    }

    /** Normalizes epoch seconds (e.g. MediaStore DATE_MODIFIED) or milliseconds into milliseconds. */
    fun normalizeEpochToMillis(raw: Long?, nowMs: Long = System.currentTimeMillis()): Long? {
        if (raw == null || raw <= 0L) return null
        val ms = if (raw < SECONDS_CUTOFF) raw * 1000L else raw
        return ms.takeIf { isPlausible(it, nowMs) }
    }

    /**
     * Parses a plausible date-time embedded in common phone filenames:
     * - `IMG_20261210_143022.jpg`, `PXL_20261210_143022123.jpg`, `Screenshot_2026-12-10-22-05-57-319.jpg`
     * - `IMG-20261210-WA0014.jpg` (uses date at noon + sequence seconds so WA0001 < WA0002 < WA0014)
     * - `2026-12-10_report.pdf`
     */
    fun parseFilenameTimestampMillis(
        fileName: String,
        zone: TimeZone = TimeZone.getDefault(),
        nowMs: Long = System.currentTimeMillis()
    ): Long? {
        val base = fileName.substringAfterLast('/').substringBeforeLast('.', fileName)
        if (base.isBlank()) return null

        dateTimeNameRegex.find(base)?.let { m ->
            val g = m.groupValues
            val ms = buildLocalMillis(
                zone = zone,
                year = g[1].toInt(),
                month = g[2].toInt(),
                day = g[3].toInt(),
                hour = g[4].toInt(),
                minute = g[5].toInt(),
                second = g[6].toInt(),
                millis = g[7].takeIf { it.isNotEmpty() }?.padEnd(3, '0')?.take(3)?.toIntOrNull() ?: 0
            )
            if (isPlausible(ms, nowMs)) return ms
        }

        whatsappNameRegex.find(base)?.let { m ->
            val g = m.groupValues
            val seq = g[4].toIntOrNull()?.coerceIn(0, 43_199) ?: 0
            val hour = 12 + (seq / 3600)
            val minute = (seq % 3600) / 60
            val second = seq % 60
            val ms = buildLocalMillis(
                zone = zone,
                year = g[1].toInt(),
                month = g[2].toInt(),
                day = g[3].toInt(),
                hour = hour.coerceAtMost(23),
                minute = minute,
                second = second,
                millis = 0
            )
            if (isPlausible(ms, nowMs)) return ms
        }

        dateOnlyNameRegex.find(base)?.let { m ->
            val g = m.groupValues
            val ms = buildLocalMillis(
                zone = zone,
                year = g[1].toInt(),
                month = g[2].toInt(),
                day = g[3].toInt(),
                hour = 12,
                minute = 0,
                second = 0,
                millis = 0
            )
            if (isPlausible(ms, nowMs)) return ms
        }

        return null
    }

    /**
     * Resolves final timestamps (in ms) for a batch of picked files in user-selection order.
     *
     * - Items with a plausible phone timestamp keep their real phone timestamp.
     * - Items without a reliable timestamp receive deterministic timestamps anchored at [batchBaseMs]
     *   spaced 1 second apart (`batchBaseMs - index * 1000L`) so BOTH millisecond-based Home and
     *   second-based Vault keep the exact selection sequence under default newest-first (`Date ↓`)
     *   and oldest-first (`Date ↑`) sorting.
     */
    fun resolveBatchMillis(
        candidates: List<Long?>,
        batchBaseMs: Long = System.currentTimeMillis()
    ): List<Long> {
        if (candidates.isEmpty()) return emptyList()
        val safeBase = batchBaseMs.coerceAtLeast(MIN_VALID_MS)
        return candidates.mapIndexed { index, raw ->
            if (isPlausible(raw, safeBase)) {
                raw!!
            } else {
                // 1 second step keeps selection order intact even when stored at second precision (Vault).
                safeBase - index * 1000L
            }
        }
    }

    data class FastUriMeta(
        val displayName: String,
        val sizeBytes: Long,
        val mimeType: String,
        val timestampMillis: Long?
    )

    /** Pure timestamp priority helper for [inspectUriFast] (unit-testable without Android Context). */
    fun selectFastTimestamp(
        dateTakenMillis: Long?,
        fileName: String,
        docLastModifiedMillis: Long?,
        dateModifiedMillis: Long?,
        zone: TimeZone = TimeZone.getDefault(),
        nowMs: Long = System.currentTimeMillis()
    ): Long? {
        dateTakenMillis?.takeIf { isPlausible(it, nowMs) }?.let { return it }
        parseFilenameTimestampMillis(fileName, zone, nowMs)?.let { return it }
        docLastModifiedMillis?.takeIf { isPlausible(it, nowMs) }?.let { return it }
        dateModifiedMillis?.takeIf { isPlausible(it, nowMs) }?.let { return it }
        return null
    }

    /**
     * Reads display name, file size, MIME type, and best fast phone timestamp in a single
     * ContentResolver query (plus instant filename-date regex). Never opens streams, EXIF,
     * or MediaMetadataRetriever so picking 100+ mixed photos/videos finishes quickly before
     * the upload confirmation sheet opens.
     */
    fun inspectUriFast(context: Context, uri: Uri): FastUriMeta {
        val nowMs = System.currentTimeMillis()
        val zone = TimeZone.getDefault()
        var displayName: String? = null
        var size = -1L
        var dateTaken: Long? = null
        var docLastModified: Long? = null
        var dateModified: Long? = null

        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use
                fun readString(columnName: String): String? {
                    val idx = cursor.getColumnIndex(columnName)
                    if (idx < 0 || cursor.isNull(idx)) return null
                    return runCatching { cursor.getString(idx) }.getOrNull()?.takeIf { it.isNotBlank() }
                }
                fun readLong(columnName: String): Long? {
                    val idx = cursor.getColumnIndex(columnName)
                    if (idx < 0 || cursor.isNull(idx)) return null
                    return runCatching { cursor.getLong(idx) }.getOrNull()
                }

                displayName = readString(android.provider.OpenableColumns.DISPLAY_NAME)
                size = readLong(android.provider.OpenableColumns.SIZE) ?: -1L
                dateTaken = normalizeEpochToMillis(
                    readLong(MediaStore.MediaColumns.DATE_TAKEN) ?: readLong("datetaken"),
                    nowMs
                )
                docLastModified = normalizeEpochToMillis(
                    readLong(DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                    nowMs
                )
                dateModified = normalizeEpochToMillis(
                    readLong(MediaStore.MediaColumns.DATE_MODIFIED),
                    nowMs
                )
            }
        }

        val resolvedName = (displayName ?: FileUtils.resolveUriFileName(context, uri))
            .let { File(it).name }
            .takeUnless { it.isBlank() || it == "." || it == ".." }
            ?: "File"

        if (size < 0L) {
            size = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
            }.getOrNull() ?: -1L
        }

        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != "*/*" }
            ?: FileUtils.getMimeType(resolvedName)

        val bestTs = selectFastTimestamp(
            dateTakenMillis = dateTaken,
            fileName = resolvedName,
            docLastModifiedMillis = docLastModified,
            dateModifiedMillis = dateModified,
            zone = zone,
            nowMs = nowMs
        )

        return FastUriMeta(
            displayName = resolvedName,
            sizeBytes = size.coerceAtLeast(0L),
            mimeType = mime,
            timestampMillis = bestTs
        )
    }

    /**
     * Extracts the best available phone timestamp from a content [uri] BEFORE any temp copy is made.
     * Returns null when no trustworthy date exists so [resolveBatchMillis] can fall back to selection order.
     */
    fun extractFromUri(
        context: Context,
        uri: Uri,
        displayName: String,
        mimeType: String
    ): Long? {
        val nowMs = System.currentTimeMillis()
        val zone = TimeZone.getDefault()
        val lowerMime = mimeType.lowercase()

        // 1. Embedded capture metadata (EXIF for images, container date for videos)
        if (lowerMime.startsWith("image/")) {
            extractImageExifMillis(context, uri, zone, nowMs)?.let { return it }
        } else if (lowerMime.startsWith("video/")) {
            extractVideoMetaMillis(context, uri, nowMs)?.let { return it }
        }

        // 2. Provider columns (DATE_TAKEN -> Document last_modified -> DATE_MODIFIED)
        queryProviderTimestampMillis(context, uri, nowMs)?.let { return it }

        // 3. Filename date pattern (e.g., IMG-20261210-WA0014.jpg, Screenshot_2026-12-10-22-05-57.jpg)
        parseFilenameTimestampMillis(displayName, zone, nowMs)?.let { return it }

        return null
    }

    /**
     * Extracts the best available phone timestamp from an existing local [file].
     * Returns null when no trustworthy date exists so [resolveBatchMillis] can fall back to selection order.
     */
    fun extractFromFile(
        file: File,
        displayName: String = file.name,
        mimeType: String = FileUtils.getMimeType(displayName)
    ): Long? {
        val nowMs = System.currentTimeMillis()
        val zone = TimeZone.getDefault()
        val lowerMime = mimeType.lowercase()

        if (file.isFile) {
            if (lowerMime.startsWith("image/")) {
                runCatching {
                    val exif = ExifInterface(file.absolutePath)
                    readExifMillis(exif, zone, nowMs)
                }.getOrNull()?.let { return it }
            } else if (lowerMime.startsWith("video/")) {
                val retriever = MediaMetadataRetriever()
                val videoTs = try {
                    retriever.setDataSource(file.absolutePath)
                    val raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                    CaptureTimeParser.fromVideoDate(raw)?.instantMs?.takeIf { isPlausible(it, nowMs) }
                } catch (_: Exception) {
                    null
                } finally {
                    runCatching { retriever.release() }
                }
                if (videoTs != null) return videoTs
            }

            normalizeEpochToMillis(file.lastModified(), nowMs)?.let { return it }
        }

        return parseFilenameTimestampMillis(displayName, zone, nowMs)
    }

    private fun extractImageExifMillis(
        context: Context,
        uri: Uri,
        zone: TimeZone,
        nowMs: Long
    ): Long? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            readExifMillis(ExifInterface(stream), zone, nowMs)
        }
    }.getOrNull()

    private fun readExifMillis(exif: ExifInterface, zone: TimeZone, nowMs: Long): Long? {
        val rawDate = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
            ?: return null
        val subSec = exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED)
            ?: exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME)
        val offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED)
            ?: exif.getAttribute(ExifInterface.TAG_OFFSET_TIME)
        val parsed = CaptureTimeParser.fromExif(rawDate, subSec, offset) ?: return null
        return CaptureTimeParser.restoreInstantMs(parsed, null, zone)?.takeIf { isPlausible(it, nowMs) }
    }

    private fun extractVideoMetaMillis(context: Context, uri: Uri, nowMs: Long): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
            CaptureTimeParser.fromVideoDate(raw)?.instantMs?.takeIf { isPlausible(it, nowMs) }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun queryProviderTimestampMillis(context: Context, uri: Uri, nowMs: Long): Long? {
        var dateTaken: Long? = null
        var docLastModified: Long? = null
        var dateModified: Long? = null

        runCatching {
            // Query with null projection so providers return all available columns without throwing
            // IllegalArgumentException for unsupported columns.
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use
                fun readLong(columnName: String): Long? {
                    val idx = cursor.getColumnIndex(columnName)
                    if (idx < 0 || cursor.isNull(idx)) return null
                    return runCatching { cursor.getLong(idx) }.getOrNull()
                }

                dateTaken = normalizeEpochToMillis(
                    readLong(MediaStore.MediaColumns.DATE_TAKEN) ?: readLong("datetaken"),
                    nowMs
                )
                docLastModified = normalizeEpochToMillis(
                    readLong(DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                    nowMs
                )
                dateModified = normalizeEpochToMillis(
                    readLong(MediaStore.MediaColumns.DATE_MODIFIED),
                    nowMs
                )
            }
        }

        return dateTaken ?: docLastModified ?: dateModified
    }

    private fun buildLocalMillis(
        zone: TimeZone,
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
        millis: Int
    ): Long? {
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return null
        }
        val cal = GregorianCalendar(zone)
        cal.isLenient = false
        cal.clear()
        return try {
            cal.set(year, month - 1, day, hour, minute, second)
            cal.set(Calendar.MILLISECOND, millis.coerceIn(0, 999))
            cal.timeInMillis
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
