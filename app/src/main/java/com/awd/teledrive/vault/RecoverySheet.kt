package com.awd.teledrive.vault

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.annotation.RequiresApi
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * The recovery sheet: one A4 page with the recovery code, where it comes from and what it is for.
 * It is saved twice with the same design: as a PDF in Download/TeleEndless Recovery and as a picture in
 * Pictures/TeleEndless Recovery. Gallery Backup skips that picture folder; other backup apps (for
 * example Google Photos) are not under our control, which is why the screen warns about it.
 *
 * During setup a sheet is saved before the Vault exists. If that setup is then abandoned (back to
 * the password step, screen closed, Telegram refused), the code never works, so its files are
 * deleted again ([discard]); [confirm] keeps them once the Vault was created.
 */
object RecoverySheet {
    const val FOLDER = "TeleEndless Recovery"

    // A4 in PDF points; the picture is drawn at twice that size.
    private const val PAGE_W = 595f
    private const val PAGE_H = 842f
    private const val PICTURE_SCALE = 2f
    private const val MARGIN = 44f

    private const val NAVY = 0xFF1E2A4A.toInt()
    private const val INK = 0xFF111827.toInt()
    private const val GREY = 0xFF5B6475.toInt()

    /** Texts in the user's language, read from resources by the screen. */
    data class Texts(
        val subtitle: String,
        val codeLabel: String,
        val created: String,
        val keepTitle: String,
        val keepBody: String,
        val keysTitle: String,
        val keysBody: String,
        val shareBody: String,
        val footer: String
    )

    data class Result(val pdf: Boolean, val picture: Boolean) {
        val any get() = pdf || picture
    }

    private class SavedFile(val context: Context, val uri: Uri?, val file: File?)

    private val lock = Any()
    /** Codes (as SHA-256) saved in this app run. */
    private val saved = HashSet<String>()
    /** Files of codes that are not in use yet (setup not finished). */
    private val pending = HashMap<String, MutableList<SavedFile>>()
    /** Codes whose setup was abandoned: a save that finishes later is deleted at once. */
    private val discarded = HashSet<String>()

    private fun fingerprint(code: String): String =
        MessageDigest.getInstance("SHA-256").digest(code.toByteArray()).joinToString("") { "%02x".format(it) }

    /** True when a sheet for this code was saved in this app run. */
    fun isSaved(code: String): Boolean = synchronized(lock) { fingerprint(code) in saved }

    /**
     * Saves the PDF and the picture. [inUse] is false during setup (the code does not work yet):
     * the files are then deleted again if the setup is abandoned. Runs on a background thread.
     */
    fun saveAll(context: Context, code: String, texts: Texts, inUse: Boolean): Result {
        val app = context.applicationContext
        val key = fingerprint(code)
        val base = "TeleEndless-Vault-Recovery-" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val files = ArrayList<SavedFile>()

        val pdf = try {
            saveFile(app, "$base.pdf", "application/pdf", pictures = false) { out -> writePdf(code, texts, out) }
                ?.also { files += it } != null
        } catch (_: Throwable) {
            false
        }
        val picture = try {
            val bitmap = renderPicture(code, texts)
            try {
                saveFile(app, "$base.png", "image/png", pictures = true) { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw java.io.IOException("PNG not written")
                }?.also { files += it } != null
            } finally {
                bitmap.recycle()
            }
        } catch (_: Throwable) {
            false
        }

        val deleteNow = synchronized(lock) {
            when {
                files.isEmpty() -> false
                !inUse && key in discarded -> true
                else -> {
                    saved += key
                    if (!inUse) pending.getOrPut(key) { ArrayList() } += files
                    false
                }
            }
        }
        if (deleteNow) {
            files.forEach { delete(it) }
            return Result(pdf = false, picture = false)
        }
        return Result(pdf, picture)
    }

    /** The code is in use now (Vault created): its files stay. */
    fun confirm(code: String) {
        synchronized(lock) { pending.remove(fingerprint(code)) }
    }

    /** The setup with this code was abandoned: the files saved for it are deleted. */
    fun discard(code: String) {
        val key = fingerprint(code)
        val files = synchronized(lock) {
            discarded += key
            saved -= key
            pending.remove(key).orEmpty()
        }
        if (files.isNotEmpty()) thread(name = "recovery-sheet-discard") { files.forEach { delete(it) } }
    }

    private fun delete(f: SavedFile) {
        runCatching {
            if (f.uri != null) f.context.contentResolver.delete(f.uri, null, null)
            if (f.file != null && f.file.delete()) {
                MediaScannerConnection.scanFile(f.context, arrayOf(f.file.absolutePath), null, null)
            }
        }
    }

    // ---- files ------------------------------------------------------------------------------------

    private fun saveFile(context: Context, name: String, mime: String, pictures: Boolean, write: (OutputStream) -> Unit): SavedFile? {
        if (Build.VERSION.SDK_INT >= 29) return saveFileQ(context, name, mime, pictures, write)
        val root = Environment.getExternalStoragePublicDirectory(if (pictures) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS)
        val dir = File(root, FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val file = File(dir, name)
        try {
            file.outputStream().use(write)
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mime), null)
        return SavedFile(context, null, file)
    }

    @RequiresApi(29)
    private fun saveFileQ(context: Context, name: String, mime: String, pictures: Boolean, write: (OutputStream) -> Unit): SavedFile? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                (if (pictures) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS) + "/" + FOLDER
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = if (pictures) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = resolver.insert(collection, values) ?: return null
        try {
            val out = resolver.openOutputStream(uri) ?: throw java.io.IOException("no output stream")
            out.use(write)
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return SavedFile(context, uri, null)
    }

    // ---- drawing ----------------------------------------------------------------------------------

    private fun renderPicture(code: String, texts: Texts): Bitmap {
        val bitmap = Bitmap.createBitmap((PAGE_W * PICTURE_SCALE).toInt(), (PAGE_H * PICTURE_SCALE).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(PICTURE_SCALE, PICTURE_SCALE)
        drawPage(canvas, code, texts)
        return bitmap
    }

    private fun writePdf(code: String, texts: Texts, out: OutputStream) {
        val doc = PdfDocument()
        try {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(PAGE_W.toInt(), PAGE_H.toInt(), 1).create())
            drawPage(page.canvas, code, texts)
            doc.finishPage(page)
            doc.writeTo(out)
        } finally {
            doc.close()
        }
    }

    private fun textPaint(color: Int, size: Float, bold: Boolean = false) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = size
        typeface = Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun layout(text: String, paint: TextPaint, width: Float, align: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width.toInt())
            .setAlignment(align)
            .setLineSpacing(0f, 1.12f)
            .setIncludePad(true)
            .build()

    private fun Canvas.drawLayout(layout: StaticLayout, x: Float, y: Float) {
        save()
        translate(x, y)
        layout.draw(this)
        restore()
    }

    /** A coloured box with a bold title and a text; returns its bottom. */
    private fun Canvas.drawNote(top: Float, fill: Int, stroke: Int, title: String?, body: String, titleColor: Int): Float {
        val pad = 14f
        val inner = PAGE_W - 2 * MARGIN - 2 * pad
        val titleLayout = title?.let { layout(it, textPaint(titleColor, 14.5f, bold = true), inner) }
        val bodyLayout = layout(body, textPaint(INK, 12.5f), inner)
        val gap = if (titleLayout != null) 4f else 0f
        val height = pad + (titleLayout?.height ?: 0) + gap + bodyLayout.height + pad
        val rect = RectF(MARGIN, top, PAGE_W - MARGIN, top + height)
        drawRoundRect(rect, 10f, 10f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill })
        drawRoundRect(rect, 10f, 10f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = stroke; style = Paint.Style.STROKE; strokeWidth = 1.2f })
        var y = top + pad
        if (titleLayout != null) {
            drawLayout(titleLayout, MARGIN + pad, y)
            y += titleLayout.height + gap
        }
        drawLayout(bodyLayout, MARGIN + pad, y)
        return rect.bottom
    }

    private fun drawPage(canvas: Canvas, code: String, t: Texts) {
        val width = PAGE_W - 2 * MARGIN
        canvas.drawColor(Color.WHITE)

        // Header: where the code comes from.
        canvas.drawRect(0f, 0f, PAGE_W, 112f, Paint().apply { color = NAVY })
        canvas.drawText("TeleEndless Vault", MARGIN, 56f, textPaint(Color.WHITE, 30f, bold = true))
        canvas.drawLayout(layout(t.subtitle, textPaint(0xFFC9D3F0.toInt(), 15f), width), MARGIN, 68f)

        // The code, in 5 groups of 5 on two lines.
        var y = 138f
        val label = layout(t.codeLabel, textPaint(GREY, 13f, bold = true), width)
        canvas.drawLayout(label, MARGIN, y)
        y += label.height + 8f

        val codePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK
            textSize = 32f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.08f
        }
        val groups = RecoveryCode.format(code).split("-")
        val rows = listOf(groups.take(3), groups.drop(3)).filter { it.isNotEmpty() }
        val rowHeight = 46f
        val boxTop = y
        val boxBottom = boxTop + 20f + rowHeight * rows.size + 12f
        val box = RectF(MARGIN, boxTop, PAGE_W - MARGIN, boxBottom)
        canvas.drawRoundRect(box, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF3F5F9.toInt() })
        canvas.drawRoundRect(box, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF9AA6C2.toInt(); style = Paint.Style.STROKE; strokeWidth = 1.5f })
        var baseline = boxTop + 20f + 31f
        for (row in rows) {
            canvas.drawText(row.joinToString("  "), PAGE_W / 2f, baseline, codePaint)
            baseline += rowHeight
        }
        y = boxBottom + 10f
        val created = layout(t.created, textPaint(GREY, 11.5f), width, Layout.Alignment.ALIGN_CENTER)
        canvas.drawLayout(created, MARGIN, y)
        y += created.height + 18f

        // What the code is for.
        y = canvas.drawNote(y, 0xFFFFF6DC.toInt(), 0xFFE8B43A.toInt(), t.keepTitle, t.keepBody, 0xFF7A5200.toInt()) + 12f
        y = canvas.drawNote(y, 0xFFFDECEC.toInt(), 0xFFE07070.toInt(), t.keysTitle, t.keysBody, 0xFF9B1C1C.toInt()) + 12f
        canvas.drawNote(y, 0xFFF1F3F6.toInt(), 0xFFC4CAD4.toInt(), null, t.shareBody, INK)

        val footer = layout(t.footer, textPaint(GREY, 10.5f), width, Layout.Alignment.ALIGN_CENTER)
        canvas.drawLayout(footer, MARGIN, PAGE_H - 30f - footer.height / 2f)
    }
}
