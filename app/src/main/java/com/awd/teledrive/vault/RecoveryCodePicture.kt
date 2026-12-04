package com.awd.teledrive.vault

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Saves the recovery code as a picture in Pictures/TeleNest Recovery. The owner chose to allow this.
 * Gallery Backup skips that folder, but other backup apps (for example Google Photos) are not
 * under our control, which is why the screen warns about it.
 */
object RecoveryCodePicture {
    const val FOLDER = "TeleNest Recovery"

    fun render(code: String, lines: List<String>): Bitmap {
        val width = 1080
        val height = 1200
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)

        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1A1A1A"); textSize = 56f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
        }
        val codePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; textSize = 84f; typeface = Typeface.MONOSPACE; isFakeBoldText = true; textAlign = Paint.Align.CENTER
        }
        val body = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#444444"); textSize = 38f; textAlign = Paint.Align.CENTER
        }

        canvas.drawText(lines.firstOrNull() ?: "TeleNest Vault", width / 2f, 150f, title)
        var y = 360f
        for (group in RecoveryCode.format(code).split("-").chunked(2)) {
            canvas.drawText(group.joinToString("   "), width / 2f, y, codePaint)
            y += 130f
        }
        y += 40f
        for (line in lines.drop(1)) {
            canvas.drawText(line, width / 2f, y, body)
            y += 56f
        }
        return bitmap
    }

    /** True when the picture was saved. */
    fun save(context: Context, bitmap: Bitmap): Boolean = try {
        val name = "TeleNest-Recovery-Code-" + System.currentTimeMillis() + ".png"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + FOLDER)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                false
            } else {
                context.contentResolver.openOutputStream(uri)?.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } ?: false
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), FOLDER)
            dir.mkdirs()
            val file = File(dir, name)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/png"), null)
            true
        }
    } catch (_: Exception) {
        false
    }
}
