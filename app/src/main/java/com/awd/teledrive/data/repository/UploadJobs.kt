package com.awd.teledrive.data.repository

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Journal of one small upload (one message, up to [com.awd.teledrive.core.utils.FileUtils.MAX_FILE_SIZE]).
 * It lives in `noBackupFilesDir/upload_jobs/<key>/` together with the file being sent, so an upload
 * that was cut off when Android closed the app continues when the app runs again (3.15.0).
 */
@Serializable
data class UploadJob(
    val key: String,
    val slot: String,
    val fileName: String,
    val chatId: Long,
    val virtualFolderId: String? = null,
    val encrypt: Boolean = false,
    val sendAsDirectMedia: Boolean = false,
    val originalTimestampMillis: Long = 0L,
    val size: Long,
    /** The file to send (inside the job folder when it was a staged copy). */
    val sourcePath: String,
    /** Caption without the " [ENC]" mark (that is added when the file is encrypted). */
    val caption: String,
    val createdAt: Long,
    /** The exact caption of the last message sent for this job (with " [ENC]"), null before the first send. */
    val sentCaption: String? = null,
    /** When the last send started (messages older than this minute are not this job's). */
    val sentAt: Long = 0L,
    val attempts: Int = 0,
    /** Monotonic user selection sequence so resumed batches preserve exact selection order (T-UPLOAD-01). */
    val selectionOrder: Long = 0L,
    /** Optional content URI for queue-first uploads not yet copied into the job dir before app kill (T-UPLOAD-02). */
    val sourceUri: String? = null,
    /** Telegram remote.uniqueId (e.g. AgAD...) observed during upload for exact confirmation reconcile (T-UPLOAD-03). */
    val remoteUniqueId: String? = null,
    /** Highest confirmed message ID in target chat before SendMessage to prevent false-positive matches (T-UPLOAD-03). */
    val preSendMaxConfirmedMsgId: Long = 0L,
    /** Actual payload byte size sent to Telegram (encrypted size when [encrypt], 1L for [EMPTY0]) (T-UPLOAD-03). */
    val sentByteSize: Long = 0L
)

class UploadJobStore(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun jobDir(key: String): File = File(dir, key)

    @Synchronized
    fun save(job: UploadJob) {
        val d = jobDir(job.key).apply { mkdirs() }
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

    /**
     * Writes [job] ONLY if no journal currently exists for [job.key]. Prevents an async initial
     * persist from overwriting `sourcePath` / `sentCaption` already written by the upload worker.
     */
    @Synchronized
    fun saveIfAbsent(job: UploadJob): Boolean {
        val target = File(jobDir(job.key), "job.json")
        if (target.exists()) return false
        save(job)
        return true
    }

    @Synchronized
    fun load(key: String): UploadJob? {
        val file = File(jobDir(key), "job.json")
        if (!file.exists()) return null
        return runCatching { json.decodeFromString<UploadJob>(file.readText()) }.getOrNull()
    }

    @Synchronized
    fun update(key: String, change: (UploadJob) -> UploadJob): UploadJob? {
        val job = load(key) ?: return null
        val changed = change(job)
        save(changed)
        return changed
    }

    /**
     * Atomically updates an existing journal or creates it from [fallback] when not yet flushed.
     */
    @Synchronized
    fun upsert(key: String, fallback: () -> UploadJob, change: (UploadJob) -> UploadJob): UploadJob {
        val base = load(key) ?: fallback()
        val changed = change(base)
        save(changed)
        return changed
    }

    fun loadAll(): List<UploadJob> {
        val folders = dir.listFiles { f -> f.isDirectory } ?: return emptyList()
        return folders.mapNotNull { f -> load(f.name) }
            .sortedWith(
                compareBy<UploadJob> { if (it.selectionOrder > 0L) it.selectionOrder else Long.MAX_VALUE }
                    .thenBy { it.createdAt }
            )
    }

    @Synchronized
    fun delete(key: String) {
        jobDir(key).deleteRecursively()
    }

    /** Folders with no readable journal (a crash while the job was created). */
    fun orphanDirs(): List<File> =
        dir.listFiles { f -> f.isDirectory && !File(f, "job.json").isFile }?.toList() ?: emptyList()
}

/** A copy of an upload's message that Telegram has right now. */
sealed class SentCopy {
    abstract val messageId: Long
    data class Sent(override val messageId: Long) : SentCopy()
    data class Pending(override val messageId: Long) : SentCopy()
    data class Failed(override val messageId: Long) : SentCopy()
}

/**
 * What to do with an interrupted upload, from the copies of its message that Telegram has
 * (pure, unit-tested). Never sends a file twice: a sent copy means done, a copy still being
 * sent is waited for (TDLib continues it by itself after a restart).
 */
object UploadResumePlan {
    sealed class Action {
        data class Done(val messageId: Long) : Action()
        data class Wait(val messageId: Long) : Action()
        object Send : Action()
    }

    data class Plan(val action: Action, val deleteIds: List<Long>)

    fun plan(copies: List<SentCopy>): Plan {
        val sent = copies.filterIsInstance<SentCopy.Sent>().sortedBy { it.messageId }
        val pending = copies.filterIsInstance<SentCopy.Pending>().sortedBy { it.messageId }
        val failed = copies.filterIsInstance<SentCopy.Failed>().map { it.messageId }
        return when {
            sent.isNotEmpty() -> Plan(
                Action.Done(sent.first().messageId),
                failed + pending.map { it.messageId } + sent.drop(1).map { it.messageId }
            )
            pending.isNotEmpty() -> Plan(
                Action.Wait(pending.first().messageId),
                failed + pending.drop(1).map { it.messageId }
            )
            else -> Plan(Action.Send, failed)
        }
    }

    /**
     * Small clock-skew slack (seconds) before a job's send start. Tight enough that re-uploading
     * a same-named encrypted file a few minutes later cannot match an earlier upload (3.15.2).
     */
    const val COPY_WINDOW_SLACK_SEC: Long = 120L

    /** Earliest Telegram message date (epoch seconds) that can belong to [job]. */
    fun searchCutoffSec(job: UploadJob): Long {
        val anchorMs = if (job.sentAt > 0L) job.sentAt else job.createdAt
        val fromAnchor = (anchorMs / 1000L) - COPY_WINDOW_SLACK_SEC
        val fromCreated = (job.createdAt / 1000L) - COPY_WINDOW_SLACK_SEC
        return maxOf(fromAnchor, fromCreated)
    }

    /** True if a Telegram message in the target chat matches [job] as a previous send attempt. */
    fun matchesCopy(
        job: UploadJob,
        messageDateSec: Long,
        messageCaption: String,
        messageSize: Long?
    ): Boolean = matchesCopy(
        job = job,
        messageId = 0L,
        messageDateSec = messageDateSec,
        messageCaption = messageCaption,
        messageSize = messageSize,
        messageUniqueId = null
    )

    /** Extended matcher also honoring [UploadJob.preSendMaxConfirmedMsgId] and [UploadJob.remoteUniqueId]. */
    fun matchesCopy(
        job: UploadJob,
        messageId: Long,
        messageDateSec: Long,
        messageCaption: String,
        messageSize: Long?,
        messageUniqueId: String?
    ): Boolean {
        val expectedCaption = job.sentCaption ?: return false
        if (job.preSendMaxConfirmedMsgId > 0L && messageId > 0L && messageId <= job.preSendMaxConfirmedMsgId) {
            return false
        }
        if (messageDateSec < searchCutoffSec(job)) return false
        if (!job.remoteUniqueId.isNullOrBlank() &&
            !messageUniqueId.isNullOrBlank() &&
            messageUniqueId == job.remoteUniqueId &&
            (messageCaption.isBlank() || messageCaption == expectedCaption)
        ) {
            return true
        }
        if (messageCaption != expectedCaption) return false
        val expectedTelegramSize = when {
            job.sentByteSize > 0L -> job.sentByteSize
            !job.encrypt && job.size == 0L && SplitCaption.isEmptyZeroCaption(expectedCaption) -> 1L
            else -> job.size
        }
        if (!job.encrypt && messageSize != null && messageSize > 0L && expectedTelegramSize > 0L && messageSize != expectedTelegramSize) {
            return false
        }
        return true
    }
}
