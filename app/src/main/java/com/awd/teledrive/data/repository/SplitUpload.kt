package com.awd.teledrive.data.repository

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * One big file that is being uploaded in parts. The journal is written to disk, so an upload that was
 * interrupted (app killed, phone restarted) continues with the missing part instead of stopping half way.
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
    val createdAt: Long = 0L
) {
    val isComplete: Boolean get() = doneIds.size >= partCount
    val nextPart: Int get() = doneIds.size

    fun withDone(messageId: Long): SplitUploadJob = copy(doneIds = doneIds + messageId)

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

    fun loadAll(): List<SplitUploadJob> {
        val folders = dir.listFiles { f -> f.isDirectory } ?: return emptyList()
        return folders.mapNotNull { f ->
            val file = File(f, "job.json")
            if (!file.exists()) return@mapNotNull null
            runCatching { json.decodeFromString<SplitUploadJob>(file.readText()) }.getOrNull()
        }.sortedBy { it.createdAt }
    }

    fun delete(groupId: String) {
        jobDir(groupId).deleteRecursively()
    }
}
