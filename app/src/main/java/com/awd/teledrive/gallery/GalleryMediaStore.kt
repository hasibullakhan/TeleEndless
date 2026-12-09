package com.awd.teledrive.gallery

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/** One photo or video row from the phone's media library. */
data class PhoneMedia(
    val volumeName: String,
    val mediaId: Long,
    val isVideo: Boolean,
    val bucketId: Long,
    val bucketName: String,
    val relativePath: String?,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val dateTakenMs: Long,
    val dateModifiedSec: Long,
    val dateAddedSec: Long,
    val generationModified: Long
) {
    val sourceKey: String get() = GalleryPolicy.sourceKey(volumeName, mediaId)
    val bucketKey: String get() = GalleryPolicy.bucketKey(volumeName, bucketId)
}

/** A phone folder (MediaStore bucket) as shown in the folder picker. */
data class PhoneFolder(
    val bucketKey: String,
    val name: String,
    val relativePath: String?,
    val volumeName: String,
    val isPrimaryVolume: Boolean,
    val photoCount: Int,
    val videoCount: Int
)

/** What the app may read from the phone's media library right now. */
enum class MediaAccess {
    /** All photos and videos. */
    FULL,
    /** Android 14+: only the photos and videos the user picked. */
    PARTIAL,
    NONE
}

/**
 * Reads photos and videos through MediaStore (all storage volumes, content URIs only). Never writes,
 * moves or deletes anything on the phone.
 */
@Singleton
class GalleryMediaStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val resolver get() = context.contentResolver

    // ---- permissions ---------------------------------------------------------------------------

    fun mediaAccess(): MediaAccess {
        fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        return when {
            Build.VERSION.SDK_INT >= 33 -> when {
                granted(Manifest.permission.READ_MEDIA_IMAGES) && granted(Manifest.permission.READ_MEDIA_VIDEO) -> MediaAccess.FULL
                Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> MediaAccess.PARTIAL
                granted(Manifest.permission.READ_MEDIA_IMAGES) || granted(Manifest.permission.READ_MEDIA_VIDEO) -> MediaAccess.PARTIAL
                else -> MediaAccess.NONE
            }
            else -> if (granted(Manifest.permission.READ_EXTERNAL_STORAGE)) MediaAccess.FULL else MediaAccess.NONE
        }
    }

    /** True when the app has unrestricted read access for the given media kind (not "selected photos only"). */
    fun hasFullAccessFor(video: Boolean): Boolean {
        fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        return if (Build.VERSION.SDK_INT >= 33) {
            if (video) granted(Manifest.permission.READ_MEDIA_VIDEO) else granted(Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    /**
     * Android 10+ removes the location from photos and videos unless the app holds
     * ACCESS_MEDIA_LOCATION. Without it the original file cannot be read, so nothing is uploaded.
     */
    fun hasOriginalAccess(): Boolean =
        Build.VERSION.SDK_INT < 29 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** The permissions to ask for, in context, when the user turns Gallery Backup on. */
    fun permissionsToRequest(): Array<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            list += Manifest.permission.READ_MEDIA_IMAGES
            list += Manifest.permission.READ_MEDIA_VIDEO
            if (Build.VERSION.SDK_INT >= 34) list += Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        } else {
            list += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (Build.VERSION.SDK_INT >= 29) list += Manifest.permission.ACCESS_MEDIA_LOCATION
        return list.toTypedArray()
    }

    // ---- volumes ---------------------------------------------------------------------------------

    fun volumes(): List<String> =
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching { MediaStore.getExternalVolumeNames(context).toList() }.getOrDefault(listOf(MediaStore.VOLUME_EXTERNAL_PRIMARY))
                .ifEmpty { listOf(MediaStore.VOLUME_EXTERNAL_PRIMARY) }
        } else {
            listOf("external")
        }

    private fun isPrimary(volume: String): Boolean =
        volume == "external" || (Build.VERSION.SDK_INT >= 29 && volume == MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /** MediaStore's generation counter for a volume (Android 11+), 0 elsewhere. */
    fun generation(volume: String): Long =
        if (Build.VERSION.SDK_INT >= 30) runCatching { MediaStore.getGeneration(context, volume) }.getOrDefault(0L) else 0L

    /** Changes when a volume's media database was rebuilt; then generations restart. */
    fun version(volume: String): String =
        if (Build.VERSION.SDK_INT >= 30) runCatching { MediaStore.getVersion(context, volume) }.getOrDefault("")
        else if (Build.VERSION.SDK_INT >= 29) runCatching { MediaStore.getVersion(context) }.getOrDefault("")
        else ""

    private fun collectionUri(volume: String, video: Boolean): Uri =
        if (Build.VERSION.SDK_INT >= 29) {
            if (video) MediaStore.Video.Media.getContentUri(volume) else MediaStore.Images.Media.getContentUri(volume)
        } else {
            if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

    fun contentUri(volume: String, mediaId: Long, video: Boolean): Uri =
        ContentUris.withAppendedId(collectionUri(volume, video), mediaId)

    // ---- queries ---------------------------------------------------------------------------------

    /**
     * Calls [onItem] for every photo and video on [volume] (finished files only, never files that are
     * still being written). With [sinceGeneration] / [sinceModifiedSec] > 0 only changed rows are read.
     */
    fun scan(volume: String, sinceGeneration: Long, sinceModifiedSec: Long, onItem: (PhoneMedia) -> Unit): Boolean {
        var ok = true
        for (video in listOf(false, true)) {
            val projection = buildList {
                add(MediaStore.MediaColumns._ID)
                add(MediaStore.MediaColumns.BUCKET_ID)
                add(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                add(MediaStore.MediaColumns.DISPLAY_NAME)
                add(MediaStore.MediaColumns.MIME_TYPE)
                add(MediaStore.MediaColumns.SIZE)
                add(MediaStore.MediaColumns.DATE_TAKEN)
                add(MediaStore.MediaColumns.DATE_MODIFIED)
                add(MediaStore.MediaColumns.DATE_ADDED)
                if (Build.VERSION.SDK_INT >= 29) add(MediaStore.MediaColumns.RELATIVE_PATH) else add(MediaStore.MediaColumns.DATA)
                if (Build.VERSION.SDK_INT >= 30) add(MediaStore.MediaColumns.GENERATION_MODIFIED)
            }.toTypedArray()
            val where = StringBuilder("${MediaStore.MediaColumns.SIZE} > 0")
            val args = ArrayList<String>()
            if (Build.VERSION.SDK_INT >= 29) where.append(" AND ${MediaStore.MediaColumns.IS_PENDING} = 0")
            if (Build.VERSION.SDK_INT >= 30) where.append(" AND ${MediaStore.MediaColumns.IS_TRASHED} = 0")
            // The Vault's recovery-code picture must never be backed up (it is the key to the Vault).
            // Both folder names: "TeleEndless Recovery" (now) and "TeleNest Recovery" (3.13.1 and older).
            if (Build.VERSION.SDK_INT >= 29) {
                where.append(" AND (${MediaStore.MediaColumns.RELATIVE_PATH} IS NULL OR (${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE '%TeleNest Recovery%' AND ${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE '%TeleEndless Recovery%'))")
            } else {
                where.append(" AND (${MediaStore.MediaColumns.DATA} IS NULL OR (${MediaStore.MediaColumns.DATA} NOT LIKE '%/TeleNest Recovery/%' AND ${MediaStore.MediaColumns.DATA} NOT LIKE '%/TeleEndless Recovery/%'))")
            }
            if (Build.VERSION.SDK_INT >= 30 && sinceGeneration > 0L) {
                where.append(" AND ${MediaStore.MediaColumns.GENERATION_MODIFIED} > ?")
                args += sinceGeneration.toString()
            } else if (sinceModifiedSec > 0L) {
                where.append(" AND (${MediaStore.MediaColumns.DATE_MODIFIED} >= ? OR ${MediaStore.MediaColumns.DATE_ADDED} >= ?)")
                args += sinceModifiedSec.toString()
                args += sinceModifiedSec.toString()
            }
            val cursor = runCatching {
                resolver.query(collectionUri(volume, video), projection, where.toString(), args.toTypedArray(), null)
            }.getOrNull()
            if (cursor == null) {
                ok = false
                continue
            }
            cursor.use { c -> readRows(c, volume, video, onItem) }
        }
        return ok
    }

    /**
     * Ids of every finished photo ([video] false) or video on [volume] that is not in the phone's
     * trash, read in one light query. Null when it cannot be trusted: no full media access (with
     * "selected photos only" the answer would miss files that are still there) or the query failed.
     */
    fun presentIds(volume: String, video: Boolean): Set<Long>? {
        if (!hasFullAccessFor(video)) return null
        val where = StringBuilder("${MediaStore.MediaColumns.SIZE} > 0")
        if (Build.VERSION.SDK_INT >= 29) where.append(" AND ${MediaStore.MediaColumns.IS_PENDING} = 0")
        if (Build.VERSION.SDK_INT >= 30) where.append(" AND ${MediaStore.MediaColumns.IS_TRASHED} = 0")
        val cursor = runCatching {
            resolver.query(collectionUri(volume, video), arrayOf(MediaStore.MediaColumns._ID), where.toString(), null, null)
        }.getOrNull() ?: return null
        return cursor.use { c ->
            val out = HashSet<Long>(c.count.coerceAtLeast(16))
            val i = c.getColumnIndex(MediaStore.MediaColumns._ID)
            if (i < 0) return null
            while (c.moveToNext()) out += c.getLong(i)
            out
        }
    }

    /** Current row of one item, or null when it is no longer on the phone. */
    fun lookup(volume: String, mediaId: Long, video: Boolean): PhoneMedia? {
        var found: PhoneMedia? = null
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.BUCKET_ID)
            add(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.MIME_TYPE)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.DATE_TAKEN)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            add(MediaStore.MediaColumns.DATE_ADDED)
            if (Build.VERSION.SDK_INT >= 29) add(MediaStore.MediaColumns.RELATIVE_PATH) else add(MediaStore.MediaColumns.DATA)
            if (Build.VERSION.SDK_INT >= 30) add(MediaStore.MediaColumns.GENERATION_MODIFIED)
        }.toTypedArray()
        val where = if (Build.VERSION.SDK_INT >= 29) "${MediaStore.MediaColumns._ID} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0" else "${MediaStore.MediaColumns._ID} = ?"
        runCatching {
            resolver.query(collectionUri(volume, video), projection, where, arrayOf(mediaId.toString()), null)
        }.getOrNull()?.use { c -> readRows(c, volume, video) { found = it } }
        return found
    }

    private inline fun readRows(c: Cursor, volume: String, video: Boolean, onItem: (PhoneMedia) -> Unit) {
        val iId = c.getColumnIndex(MediaStore.MediaColumns._ID)
        val iBucket = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_ID)
        val iBucketName = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
        val iName = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
        val iMime = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
        val iSize = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
        val iTaken = c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
        val iModified = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
        val iAdded = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
        val iRel = if (Build.VERSION.SDK_INT >= 29) c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) else -1
        val iData = if (Build.VERSION.SDK_INT < 29) c.getColumnIndex(MediaStore.MediaColumns.DATA) else -1
        val iGen = if (Build.VERSION.SDK_INT >= 30) c.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED) else -1
        while (c.moveToNext()) {
            val id = c.getLong(iId)
            val name = c.getStringOrNull(iName) ?: continue
            val relative = when {
                iRel >= 0 -> c.getStringOrNull(iRel)
                iData >= 0 -> c.getStringOrNull(iData)?.let { path -> File(path).parent?.let { relativeFromAbsolute(it) } }
                else -> null
            }
            onItem(
                PhoneMedia(
                    volumeName = volume,
                    mediaId = id,
                    isVideo = video,
                    bucketId = if (iBucket >= 0 && !c.isNull(iBucket)) c.getLong(iBucket) else 0L,
                    bucketName = c.getStringOrNull(iBucketName)?.takeIf { it.isNotBlank() } ?: (relative?.trimEnd('/')?.substringAfterLast('/') ?: ""),
                    relativePath = relative,
                    displayName = name,
                    mimeType = c.getStringOrNull(iMime),
                    sizeBytes = if (iSize >= 0) c.getLong(iSize) else 0L,
                    dateTakenMs = if (iTaken >= 0 && !c.isNull(iTaken)) c.getLong(iTaken) else 0L,
                    dateModifiedSec = if (iModified >= 0) c.getLong(iModified) else 0L,
                    dateAddedSec = if (iAdded >= 0) c.getLong(iAdded) else 0L,
                    generationModified = if (iGen >= 0) c.getLong(iGen) else 0L
                )
            )
        }
    }

    private fun relativeFromAbsolute(dir: String): String {
        // "/storage/emulated/0/DCIM/Camera" -> "DCIM/Camera/"
        val m = Regex("^/storage/(?:emulated/\\d+|[^/]+)/(.*)$").find(dir)
        val rest = m?.groupValues?.get(1) ?: dir.trimStart('/')
        return if (rest.isEmpty()) "" else "${rest.trimEnd('/')}/"
    }

    private fun Cursor.getStringOrNull(index: Int): String? = if (index < 0 || isNull(index)) null else getString(index)

    /** Every folder that holds photos or videos the app can see, with counts. */
    fun listFolders(): List<PhoneFolder> {
        data class Acc(var name: String, var rel: String?, val volume: String, var photos: Int = 0, var videos: Int = 0)
        val map = LinkedHashMap<String, Acc>()
        for (volume in volumes()) {
            scan(volume, 0L, 0L) { item ->
                val acc = map.getOrPut(item.bucketKey) { Acc(item.bucketName, item.relativePath, volume) }
                if (item.isVideo) acc.videos++ else acc.photos++
            }
        }
        return map.map { (key, a) ->
            PhoneFolder(key, a.name.ifBlank { a.rel?.trimEnd('/')?.substringAfterLast('/') ?: "" }, a.rel, a.volume, isPrimary(a.volume), a.photos, a.videos)
        }.sortedWith(compareBy<PhoneFolder>({ folderRank(it) }, { it.name.lowercase() }, { it.relativePath ?: "" }, { it.volumeName }))
    }

    private fun folderRank(f: PhoneFolder): Int {
        val rel = f.relativePath?.lowercase() ?: ""
        return when {
            rel.startsWith("dcim/camera") -> 0
            rel.startsWith("dcim/") -> 1
            rel.startsWith("pictures/screenshots") || rel.startsWith("dcim/screenshots") -> 2
            else -> 3
        }
    }

    /** Folder keys that are the phone's camera folders (pre-selected the first time). */
    fun defaultCameraBuckets(folders: List<PhoneFolder>): Set<String> =
        folders.filter { (it.relativePath ?: "").lowercase().startsWith("dcim/camera") }.map { it.bucketKey }.toSet()

    // ---- reading originals -------------------------------------------------------------------

    /** Content URI that gives the unredacted original, or null when the app may not have it. */
    fun originalUri(item: PhoneMedia): Uri? {
        val uri = contentUri(item.volumeName, item.mediaId, item.isVideo)
        if (Build.VERSION.SDK_INT < 29) return uri
        if (!hasOriginalAccess()) return null
        return runCatching { MediaStore.setRequireOriginal(uri) }.getOrNull()
    }

    /**
     * Opens the exact original bytes (with location data, never converted). Returns null when the
     * system refuses to give the original.
     */
    fun openOriginal(item: PhoneMedia): InputStream? {
        val uri = originalUri(item) ?: return null
        return try {
            if (Build.VERSION.SDK_INT >= 31) {
                // Ask for the stored format, never a converted (transcoded) copy.
                val opts = Bundle().apply { putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true) }
                resolver.openTypedAssetFileDescriptor(uri, "*/*", opts)?.createInputStream()
            } else {
                resolver.openInputStream(uri)
            }
        } catch (_: UnsupportedOperationException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
}
