package com.awd.teledrive.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.awd.teledrive.core.utils.VersionUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sends in-app feedback to the developer's private Supabase inbox.
 *
 * The key below is Supabase's public "anon" key: it is meant to ship inside apps. The database only
 * lets it ADD feedback rows and screenshot files; it cannot read, list, change or delete anything,
 * so one user can never see another user's feedback. Only the owner reads them in the dashboard.
 */
@Singleton
class FeedbackRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    sealed interface Result {
        data object Sent : Result
        data class Failed(val reason: String) : Result
    }

    /** Size of a picked image in bytes, or 0 when the phone does not report it. */
    fun sizeOf(uri: Uri): Long = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        } ?: 0L
    } catch (_: Exception) {
        0L
    }

    /**
     * Sends feedback with optional screenshots.
     * [uploadedPaths] remembers already-uploaded storage paths for this draft so retrying after a
     * transient network error reuses the same files instead of uploading orphan duplicates (#26).
     */
    suspend fun send(
        message: String,
        contact: String?,
        screenshots: List<Uri>,
        draftId: String = UUID.randomUUID().toString(),
        uploadedPaths: MutableMap<Uri, String> = mutableMapOf()
    ): Result = withContext(Dispatchers.IO) {
        try {
            val picked = screenshots
            if (picked.sumOf { sizeOf(it) } > MAX_TOTAL_BYTES) {
                return@withContext Result.Failed(TOO_LARGE)
            }
            val paths = picked.mapIndexed { idx, uri ->
                val already = uploadedPaths[uri]
                if (already != null) {
                    already
                } else {
                    val upload = prepare(uri) ?: return@withContext Result.Failed("Could not read a screenshot")
                    val path = "screenshots/${draftId}_${idx}.${upload.extension}"
                    val code = post("$BASE_URL/storage/v1/object/feedback/$path", upload.mimeType, upload.bytes)
                    // 409 means this exact draft object already landed on an earlier attempt (#26).
                    if (code !in 200..299 && code != 409) {
                        return@withContext Result.Failed("Screenshot upload failed ($code)")
                    }
                    uploadedPaths[uri] = path
                    path
                }
            }

            // The last crash of this phone (if any) goes with the feedback, after the user's own text.
            val crash = com.awd.teledrive.core.CrashLog.read(context)
            val fullMessage = if (crash == null) message.take(5000) else {
                val own = message.take(2000)
                (own + "\n\n--- Drive diagnostics ---\n" + crash).take(5000)
            }
            val body = buildJsonObject {
                put("message", fullMessage)
                contact?.trim()?.takeIf { it.isNotEmpty() }?.let { put("contact", it.take(200)) }
                put("app_version", VersionUtils.getVersionName(context).take(40))
                put("device", "${Build.MANUFACTURER} ${Build.MODEL}".take(200))
                put("android_version", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})".take(40))
                put("screenshot_paths", JsonArray(paths.map { JsonPrimitive(it) }))
            }.toString().toByteArray(Charsets.UTF_8)

            val code = post("$BASE_URL/rest/v1/feedback", "application/json", body, prefer = "return=minimal")
            if (code in 200..299) {
                if (crash != null) com.awd.teledrive.core.CrashLog.markFeedbackSent(context)
                Result.Sent
            } else Result.Failed("Server answered $code")
        } catch (e: Exception) {
            Result.Failed(e.message ?: "No internet connection")
        }
    }

    private fun post(url: String, contentType: String, body: ByteArray, prefer: String? = null): Int {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.doOutput = true
            connection.setRequestProperty("apikey", ANON_KEY)
            connection.setRequestProperty("Authorization", "Bearer $ANON_KEY")
            connection.setRequestProperty("Content-Type", contentType)
            if (prefer != null) connection.setRequestProperty("Prefer", prefer)
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private class Upload(val bytes: ByteArray, val mimeType: String, val extension: String)

    /**
     * Shrinks the image to a small JPEG. If the phone cannot decode it (rare formats), the original
     * file is read with a strict [MAX_SERVER_FILE_BYTES] cap so huge files cannot cause OOM (#26).
     */
    private fun prepare(uri: Uri): Upload? {
        compress(uri)?.let { return Upload(it, "image/jpeg", "jpg") }
        val mime = context.contentResolver.getType(uri)?.lowercase() ?: return null
        val ext = when (mime) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> return null
        }
        val raw = context.contentResolver.openInputStream(uri)?.use { readBounded(it, MAX_SERVER_FILE_BYTES) } ?: return null
        if (raw.isEmpty()) return null
        return Upload(raw, if (ext == "jpg") "image/jpeg" else mime, ext)
    }

    /** Downscales to at most 1600 px and re-encodes as JPEG, so uploads stay small (bucket limit 5 MB). */
    private fun compress(uri: Uri): ByteArray? = try {
        compressOrNull(uri)
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    private fun compressOrNull(uri: Uri): ByteArray? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // With inJustDecodeBounds the decoder always returns null; only the sizes in [bounds] matter.
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null

        val scale = MAX_SIDE.toFloat() / maxOf(decoded.width, decoded.height)
        val bitmap = if (scale < 1f) {
            Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt(), (decoded.height * scale).toInt(), true)
                .also { if (it !== decoded) decoded.recycle() }
        } else decoded

        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    companion object {
        /** Safety cap that matches the server's table rule (the real limit users hit is the 10 MB below). */
        const val MAX_SCREENSHOTS = 50
        /** All screenshots of one feedback together may be at most 10 MB (checked on the originals). */
        const val MAX_TOTAL_BYTES = 10L * 1024 * 1024
        const val TOO_LARGE = "too_large"
        const val MAX_SERVER_FILE_BYTES = 5 * 1024 * 1024
        private const val MAX_SIDE = 1600
        private const val BASE_URL = "https://tqanubznkcxaniotccmr.supabase.co"
        private const val ANON_KEY =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6InRxYW51Ynpua2N4YW5pb3RjY21yIiwicm9sZSI6ImFub24iLCJpYXQiOjE3OTYzMzYwMjAsImV4cCI6MjExMTkxMjAyMH0.rQ6yggau8BfWgAI6Ppuj2qahZd0FoEO7eBKW4LFyECI"

        /**
         * Reads at most [maxBytes] from [input]; returns null immediately if the stream exceeds
         * [maxBytes] without buffering the entire file in memory (#26).
         */
        fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
            val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
