package com.awd.teledrive.data.repository

import com.awd.teledrive.core.utils.SafeFileName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * One big file that is being uploaded in parts. The journal is written to disk, so an upload that was
 * interrupted (app killed, phone restarted) continues with the missing part instead of stopping half way.
 *
 * Since 3.14.3 the whole source file sits in the job folder (`source`) and a part is cut from it only
 * just before it is sent ([SplitParts.cut]), so the upload needs the file size plus one part of space.
 * Jobs written by 3.14.2-beta have every part already cut and no [sourcePath].
 */
@Serializable
data class SplitUploadJob(
    val groupId: String,
    val slot: String,
    val fileName: String,
    val chatId: Long,
    val virtualFolderId: String? = null,
    val encrypt: Boolean = false,
    val originalTimestampMillis: Long = 0L,
    val totalSize: Long,
    val partCount: Int,
    /** Final message ids of the parts Telegram already confirmed, in part order. */
    val doneIds: List<Long> = emptyList(),
    val createdAt: Long = 0L,
    /** The whole file, kept in the job folder until the last part is cut. Null for 3.14.2-beta jobs. */
    val sourcePath: String? = null,
    /** Bytes per part (the last part is smaller). 0 for 3.14.2-beta jobs. */
    val partSize: Long = 0L,
    /** Lowercase hex SHA-256 of the full plaintext source file (empty for pre-3.18.0-beta.2 jobs). */
    val sha256: String = ""
) {
    val isComplete: Boolean get() = doneIds.size >= partCount
    val nextPart: Int get() = doneIds.size

    fun withDone(messageId: Long): SplitUploadJob = copy(doneIds = doneIds + messageId)

    /** The name of part [index] on disk (Telegram shows this name for the part message). */
    fun partFileName(index: Int): String = SafeFileName.of(fileName) + ".part$index"

    /** Name used by 3.14.2-beta, kept to find parts of older jobs. */
    fun partName(index: Int): String = "$fileName.part$index"

    fun caption(index: Int, extraTags: String): String =
        "[TD_SPLIT|ID:$groupId|PART:$index/$partCount|NAME:$fileName]$extraTags"
}

/** What the screen shows for a split upload that is not finished. */
data class SplitUploadStatus(val done: Int, val total: Int, val totalSize: Long, val running: Boolean)

/** Journal files in `<dir>/<groupId>/job.json`, the parts next to it. */
class SplitUploadStore(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun jobDir(groupId: String): File = File(dir, groupId)

    fun save(job: SplitUploadJob) {
        val d = jobDir(job.groupId).apply { mkdirs() }
        val tmp = File(d, "job.json.tmp")
        tmp.writeText(json.encodeToString(job))
        val target = File(d, "job.json")
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    fun load(groupId: String): SplitUploadJob? {
        val file = File(jobDir(groupId), "job.json")
        if (!file.exists()) return null
        return runCatching { json.decodeFromString<SplitUploadJob>(file.readText()) }.getOrNull()
    }

    fun loadAll(): List<SplitUploadJob> {
        val folders = dir.listFiles { f -> f.isDirectory } ?: return emptyList()
        return folders.mapNotNull { f -> load(f.name) }.sortedBy { it.createdAt }
    }

    fun delete(groupId: String) {
        jobDir(groupId).deleteRecursively()
    }

    /**
     * The file of part [index] if it is on disk: the 3.14.3 name, the 3.14.2-beta name, or any
     * file in the job folder that ends with `.part<index>`.
     */
    fun existingPart(job: SplitUploadJob, index: Int): File? {
        val d = jobDir(job.groupId)
        listOf(job.partFileName(index), job.partName(index)).forEach { n ->
            val f = File(d, n)
            if (f.isFile) return f
        }
        return d.listFiles { f -> f.isFile && f.name.endsWith(".part$index") }?.firstOrNull()
    }
}

/** Pure helpers for cutting parts out of one source file (unit-tested). */
object SplitParts {
    fun partCount(size: Long, partSize: Long): Int {
        require(partSize > 0L)
        if (size <= 0L) return 0
        return ((size + partSize - 1) / partSize).toInt()
    }

    fun partLength(size: Long, partSize: Long, index: Int): Long {
        val start = index.toLong() * partSize
        if (index < 0 || start >= size) return 0L
        return minOf(partSize, size - start)
    }

    /**
     * Writes part [index] of [source] to [dest]. Writes to a temporary file first and renames it,
     * so a half written part is never taken for a whole one. A [dest] that already has the right
     * length is kept as it is.
     */
    fun cut(source: File, index: Int, partSize: Long, dest: File): File {
        val size = source.length()
        val length = partLength(size, partSize, index)
        if (length <= 0L) throw java.io.IOException("Part $index is outside the file")
        if (dest.isFile && dest.length() == length) return dest
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        val buffer = ByteArray(1024 * 1024)
        RandomAccessFile(source, "r").use { input ->
            input.seek(index.toLong() * partSize)
            FileOutputStream(tmp).use { out ->
                var left = length
                while (left > 0L) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (read <= 0) throw java.io.EOFException("Source file is shorter than expected")
                    out.write(buffer, 0, read)
                    left -= read
                }
                out.fd.sync()
            }
        }
        dest.delete()
        if (!tmp.renameTo(dest)) {
            FileInputStream(tmp).use { i -> FileOutputStream(dest).use { o -> i.copyTo(o) } }
            tmp.delete()
        }
        return dest
    }

    /** Computes lowercase hex SHA-256 of [file] using a bounded 256 KB buffer. */
    fun computeSha256(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return toHex(md.digest())
    }

    fun toHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }
}

/** What Telegram has for one part of a split upload. */
sealed class PartCopy {
    abstract val messageId: Long
    data class Sent(override val messageId: Long) : PartCopy()
    data class Pending(override val messageId: Long) : PartCopy()
    data class Failed(override val messageId: Long) : PartCopy()
}

/**
 * Decides the next step of a split upload from the journal and what Telegram has right now (unit-tested).
 * A part that is still being sent is waited for, never sent twice; failed copies are deleted before a new send;
 * extra sent copies of a part are deleted so the folder shows one file.
 */
object SplitResumePlan {
    sealed class Action {
        object Complete : Action()
        data class Wait(val index: Int, val messageId: Long) : Action()
        data class Send(val index: Int) : Action()
    }

    data class Plan(val doneIds: List<Long>, val action: Action, val deleteIds: List<Long>)

    fun next(partCount: Int, journalIds: List<Long>, copies: Map<Int, List<PartCopy>>): Plan {
        val done = ArrayList<Long>()
        val delete = ArrayList<Long>()
        for (i in 0 until partCount) {
            val list = copies[i].orEmpty()
            val sent = list.filterIsInstance<PartCopy.Sent>()
            val journal = journalIds.getOrNull(i)
            val keep: Long? = when {
                journal != null && sent.any { it.messageId == journal } -> journal
                sent.isNotEmpty() -> sent.minOf { it.messageId }
                // Confirmed earlier; Telegram's search may just not show it yet.
                journal != null && list.none { it.messageId == journal } -> journal
                else -> null
            }
            delete += list.filterIsInstance<PartCopy.Failed>().map { it.messageId }
            if (keep != null) {
                delete += sent.map { it.messageId }.filter { it != keep }
                // A pending copy of a part that already arrived would become a duplicate.
                delete += list.filterIsInstance<PartCopy.Pending>().map { it.messageId }
                done += keep
                continue
            }
            val pending = list.filterIsInstance<PartCopy.Pending>().minByOrNull { it.messageId }
            if (pending != null) {
                delete += list.filterIsInstance<PartCopy.Pending>().map { it.messageId }.filter { it != pending.messageId }
                return Plan(done, Action.Wait(i, pending.messageId), delete.distinct())
            }
            return Plan(done, Action.Send(i), delete.distinct())
        }
        return Plan(done, Action.Complete, delete.distinct())
    }
}
