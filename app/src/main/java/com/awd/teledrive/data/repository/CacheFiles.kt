package com.awd.teledrive.data.repository

import android.content.Context
import android.util.Log
import com.awd.teledrive.core.utils.CachePlan
import java.io.File

/**
 * Where the app's cache lives and what counts against the cache size limit.
 *
 * Counts (and is trimmed oldest first):
 * - each account's Telegram file cache (thumbnails, photos, videos, documents ... in `files/tdlib*`)
 * - sharp grid previews (`cache/sharp_previews`)
 *
 * Counts but is not trimmed here (has its own small cap): Coil's image cache, generated upload thumbnails.
 *
 * Never counts and is never touched by the limit:
 * - offline files (`files/offline_files`)
 * - temporary copies made for an upload in progress (`cache/stage_*`, `exact_*`, `enc_*`, `split_*` ...):
 *   they are deleted as soon as the upload ends, and leftovers when the app starts again
 * - databases and settings
 */
object CacheFiles {
    private const val TAG = "CacheFiles"

    const val OFFLINE_DIR = "offline_files"
    const val SHARP_DIR = "sharp_previews"
    const val COIL_DIR = "telenest_image_cache"
    const val UPLOAD_THUMBS_DIR = "thumbs"
    const val JOINED_DIR = "joined"

    /** Telegram's folders inside an account's TDLib directory that hold cached files. */
    val TDLIB_CACHE_DIRS = listOf(
        "thumbnails", "photos", "videos", "documents", "music", "voice", "animations",
        "video_notes", "stickers", "profile_photos", "wallpapers", "secret_thumbnails", "secret"
    )

    /** Telegram's folders with small preview pictures (kept longer than big cached files). */
    val TDLIB_PREVIEW_DIRS = setOf("thumbnails", "profile_photos", "stickers", "secret_thumbnails")

    /** Temporary working copies in cacheDir (uploads, encryption, splitting, previews of encrypted files). */
    private val TEMP_PREFIXES = listOf("stage_", "exact_", "enc_", "split_", "export-", "prev_dec_")
    private val TEMP_DIRS = setOf("manifest_upload", "gallery_to_drive", "gallery_state_upload", "enc_preview_tmp", JOINED_DIR)

    fun isTemp(name: String): Boolean = name in TEMP_DIRS || TEMP_PREFIXES.any { name.startsWith(it) }

    fun clearJoinedCache(context: Context) {
        runCatching { File(context.cacheDir, JOINED_DIR).deleteRecursively() }
    }

    /** True for a file staged only for one upload (safe to delete once that upload has ended). */
    fun isStagedUploadCopy(context: Context, file: File): Boolean {
        val parent = file.parentFile ?: return false
        val cache = context.cacheDir.canonicalFile
        val p = runCatching { parent.canonicalFile }.getOrNull() ?: return false
        if (p.parentFile == cache && p.name.startsWith("stage_")) return true
        // GalleryRepository.stagePhoneFile: cache/gallery_to_drive/<n>/<name>
        return p.parentFile?.name == "gallery_to_drive" && p.parentFile?.parentFile == cache
    }

    /** Deletes a staged upload copy and its own folder. Anything else is left alone. */
    fun deleteStagedUploadCopy(context: Context, file: File) {
        if (!isStagedUploadCopy(context, file)) return
        runCatching {
            file.delete()
            file.parentFile?.let { dir -> if (dir.listFiles().isNullOrEmpty()) dir.delete() }
        }
    }

    /**
     * Removes working copies left behind by an earlier run (the app was closed during an upload).
     * Only entries older than [olderThanMs] (the start of this process) are touched.
     */
    fun sweepLeftoverTemps(context: Context, olderThanMs: Long): Long {
        var freed = 0L
        context.cacheDir.listFiles()?.forEach { f ->
            if (isTemp(f.name) && f.lastModified() < olderThanMs) {
                val size = sizeOf(f)
                if (f.deleteRecursively()) freed += size
            }
        }
        if (freed > 0) Log.i(TAG, "Removed ${freed / 1024} KB of leftover upload copies")
        return freed
    }

    fun tdlibDirs(context: Context): Map<String, File> =
        context.filesDir.listFiles()
            ?.filter { it.isDirectory && (it.name == "tdlib" || it.name.startsWith("tdlib_")) }
            ?.associate { (if (it.name == "tdlib") "default" else it.name.removePrefix("tdlib_")) to it }
            ?: emptyMap()

    /** Every trimmable cached file, owner = account slot or "app". */
    fun trimmableEntries(context: Context): List<CachePlan.Entry> {
        val out = ArrayList<CachePlan.Entry>()
        tdlibDirs(context).forEach { (slot, dir) ->
            TDLIB_CACHE_DIRS.forEach { sub -> collect(File(dir, sub), slot, sub in TDLIB_PREVIEW_DIRS, out) }
        }
        collect(File(context.cacheDir, SHARP_DIR), "app", true, out)
        collect(File(context.cacheDir, UPLOAD_THUMBS_DIR), "app", true, out)
        collect(File(context.cacheDir, JOINED_DIR), "app", false, out)
        return out
    }

    private fun collect(dir: File, owner: String, preview: Boolean, out: MutableList<CachePlan.Entry>) {
        dir.listFiles()?.forEach { f ->
            if (f.isDirectory) collect(f, owner, preview, out)
            else if (!f.name.endsWith(".tmp")) out += CachePlan.Entry(owner, f.length(), f.lastModified(), f.absolutePath, preview)
        }
    }

    /** Cache that counts against the limit but is capped elsewhere (Coil, other non-trimmable cache files). */
    fun fixedCacheBytes(context: Context): Long {
        var total = 0L
        context.cacheDir.listFiles()?.forEach { f ->
            if (!isTemp(f.name) && f.name != SHARP_DIR && f.name != UPLOAD_THUMBS_DIR) total += sizeOf(f)
        }
        context.externalCacheDir?.let { total += sizeOf(it) }
        return total
    }

    fun tempBytes(context: Context): Long =
        context.cacheDir.listFiles()?.filter { isTemp(it.name) }?.sumOf { sizeOf(it) } ?: 0L

    fun offlineBytes(context: Context): Long = sizeOf(File(context.filesDir, OFFLINE_DIR))

    /**
     * Empties the app's own preview caches. Upload copies in progress are never deleted
     * (the old "clear everything in cacheDir" broke running uploads).
     */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    fun clearAppPreviewCaches(context: Context) {
        context.cacheDir.listFiles()?.forEach { f ->
            if (!isTemp(f.name) && f.name != COIL_DIR && f.name != "updates") f.deleteRecursively()
        }
        context.externalCacheDir?.listFiles()?.forEach { it.deleteRecursively() }
        runCatching {
            val loader = coil.Coil.imageLoader(context)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        }
    }

    fun sizeOf(f: File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) return f.length()
        var total = 0L
        f.listFiles()?.forEach { total += sizeOf(it) }
        return total
    }
}
