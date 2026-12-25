package com.awd.teledrive.core.diagnostics

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Result of attempting to save a diagnostics export to Downloads (Section 8).
 */
sealed interface DiagnosticsSaveResult {
    data class SavedMediaStore(
        val uriString: String,
        val displayName: String,
        val relativePath: String
    ) : DiagnosticsSaveResult

    data class RequiresSafPicker(
        val suggestedName: String
    ) : DiagnosticsSaveResult

    data class Failed(
        val reason: String
    ) : DiagnosticsSaveResult
}

/**
 * Abstraction over MediaStore writes so API 29+ (`IS_PENDING 1 -> 0` + failure cleanup)
 * and API 24-28 SAF fallback paths are deterministically unit-tested.
 */
interface MediaStoreDownloadSink {
    fun writeToDownloads(displayName: String, relativeSubDir: String, mimeType: String, contentBytes: ByteArray): Result<String>
}

/**
 * API-aware diagnostics export saver (Section 8):
 * - Android 10+ (API 29+): one-click save into `Downloads/TeleEndless/<name>.txt` via
 *   `MediaStore.Downloads` with `IS_PENDING = 1` -> write -> `0`, deleting the pending row on error.
 * - Android 7-9 (API 24-28): zero `WRITE_EXTERNAL_STORAGE`; returns `RequiresSafPicker` so UI launches
 *   `ActivityResultContracts.CreateDocument("text/plain")`.
 * - Share cache (`cacheDir/diagnostics/`): keeps at most 3 files.
 */
object DiagnosticsSaver {
    const val DOWNLOADS_SUBDIR = "TeleEndless"
    const val MIME_PLAIN_TEXT = "text/plain"
    const val SHARE_CACHE_DIR = "diagnostics"
    const val SHARE_CACHE_MAX_FILES = 3

    fun saveToDownloads(
        context: Context,
        fileName: String,
        content: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
        mediaStoreSink: MediaStoreDownloadSink? = null
    ): DiagnosticsSaveResult {
        val safeName = sanitizeExportFileName(fileName)
        if (sdkInt < Build.VERSION_CODES.Q) {
            return DiagnosticsSaveResult.RequiresSafPicker(suggestedName = safeName)
        }
        val bytes = content.toByteArray(Charsets.UTF_8)
        val sink = mediaStoreSink ?: AndroidMediaStoreDownloadSink(context.applicationContext)
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOADS_SUBDIR"
        return sink.writeToDownloads(
            displayName = safeName,
            relativeSubDir = DOWNLOADS_SUBDIR,
            mimeType = MIME_PLAIN_TEXT,
            contentBytes = bytes
        ).fold(
            onSuccess = { uriStr ->
                DiagnosticsSaveResult.SavedMediaStore(
                    uriString = uriStr,
                    displayName = safeName,
                    relativePath = "$relativePath/$safeName"
                )
            },
            onFailure = { err ->
                DiagnosticsSaveResult.Failed(err.message ?: err.javaClass.simpleName)
            }
        )
    }

    fun writeToSafUri(context: Context, uri: Uri, content: String): Result<Unit> = runCatching {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val out = context.applicationContext.contentResolver.openOutputStream(uri, "wt")
            ?: error("Unable to open destination file stream")
        out.use { stream ->
            stream.write(bytes)
            stream.flush()
        }
    }

    /**
     * Writes an export file to `cacheDir/diagnostics/` for Android Share Sheet and enforces
     * the max-3-files cache cap.
     */
    fun writeShareCacheFile(cacheRootDir: File, fileName: String, content: String): File {
        val outDir = File(cacheRootDir, SHARE_CACHE_DIR).apply { mkdirs() }
        val safeName = sanitizeExportFileName(fileName)
        val target = File(outDir, safeName)
        val tmp = File(outDir, "$safeName.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
        // Keep only the newest SHARE_CACHE_MAX_FILES files (excluding temp files)
        val all = outDir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            .orEmpty()
        all.drop(SHARE_CACHE_MAX_FILES).forEach { runCatching { it.delete() } }
        return target
    }

    fun sanitizeExportFileName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        val base = cleaned.ifBlank { "teleendless-diagnostics.txt" }
        return if (base.endsWith(".txt", ignoreCase = true)) base else "$base.txt"
    }
}

private class AndroidMediaStoreDownloadSink(
    private val appContext: Context
) : MediaStoreDownloadSink {
    override fun writeToDownloads(
        displayName: String,
        relativeSubDir: String,
        mimeType: String,
        contentBytes: ByteArray
    ): Result<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Result.failure(UnsupportedOperationException("MediaStore.Downloads requires API 29+"))
        }
        val resolver = appContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$relativeSubDir")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val insertedUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return Result.failure(IllegalStateException("MediaStore returned null URI"))

        return try {
            val os = resolver.openOutputStream(insertedUri, "w")
                ?: throw IllegalStateException("Failed to open MediaStore output stream")
            os.use { stream ->
                stream.write(contentBytes)
                stream.flush()
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(insertedUri, done, null, null)
            Result.success(insertedUri.toString())
        } catch (t: Throwable) {
            // Clean up pending entry on any failure so no half-written file remains in Downloads
            runCatching { resolver.delete(insertedUri, null, null) }
            Result.failure(t)
        }
    }
}
