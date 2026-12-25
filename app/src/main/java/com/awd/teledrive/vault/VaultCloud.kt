package com.awd.teledrive.vault

import com.awd.teledrive.gallery.GalleryTelegram
import org.drinkless.tdlib.TdApi
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** A key file found in Saved Messages. */
class CloudKey(val messageId: Long, val date: Int, val bytes: ByteArray)

/**
 * Telegram side of the Vault. Everything lives in the account's Saved Messages as documents:
 * the key file, the encrypted files and the folders (a folder is a tiny encrypted document whose
 * caption carries its name). No channel or group is ever created.
 *
 * Reuses the proven upload/download plumbing of [GalleryTelegram].
 */
@Singleton
class VaultCloud @Inject constructor(
    private val telegram: GalleryTelegram
) {
    suspend fun isReady(slot: String): Boolean = telegram.isAuthorized(slot)

    /** The chat id of Saved Messages is the account's own user id (ensures TDLib knows the chat). */
    suspend fun savedChatId(slot: String): Long? = telegram.savedMessagesChatId(slot)

    private fun captionOf(message: TdApi.Message): String? = (message.content as? TdApi.MessageDocument)?.caption?.text

    /** SearchChatMessages answers FoundChatMessages (older TDLib versions answered Messages). */
    private fun searchResultMessages(result: Any?): Array<TdApi.Message>? = when (result) {
        is TdApi.FoundChatMessages -> result.messages
        is TdApi.Messages -> result.messages
        else -> null
    }

    private fun documentFileId(message: TdApi.Message): Int = (message.content as? TdApi.MessageDocument)?.document?.document?.id ?: 0

    // ---- key file ------------------------------------------------------------------------------

    companion object {
        /** Max paginated SearchChatMessages calls per pass when locating Vault key documents (E-04). */
        const val KEY_SEARCH_MAX_PAGES = 20
        /** Raised ceiling for Saved Messages history scan fallback (was 400; covers ~500k messages, E-04). */
        const val KEY_HISTORY_MAX_PAGES = 5_000
    }

    private suspend fun searchKeyMessagesPaginated(
        slot: String,
        chatId: Long,
        useDocumentFilter: Boolean
    ): Pair<Boolean, List<TdApi.Message>> {
        val hits = ArrayList<TdApi.Message>()
        var anyAnswer = false
        var fromMessageId = 0L
        repeat(KEY_SEARCH_MAX_PAGES) {
            val request = TdApi.SearchChatMessages()
            request.chatId = chatId
            request.query = VaultTag.KEY_MARKER
            request.fromMessageId = fromMessageId
            request.offset = 0
            request.limit = 100
            if (useDocumentFilter) {
                request.filter = TdApi.SearchMessagesFilterDocument()
            }
            val result = telegram.send(slot, request)
            val messages = searchResultMessages(result) ?: return anyAnswer to hits
            anyAnswer = true
            for (m in messages) {
                if (captionOf(m)?.startsWith(VaultTag.KEY_MARKER) == true) {
                    hits += m
                }
            }
            val nextId = (result as? TdApi.FoundChatMessages)?.nextFromMessageId ?: 0L
            if (messages.isEmpty() || nextId == 0L || nextId == fromMessageId) {
                return anyAnswer to hits
            }
            fromMessageId = nextId
        }
        return anyAnswer to hits
    }

    /**
     * Finds the newest key file. Success(null) means there is none; failure means Telegram could not
     * be read (never treat that as "no vault": a second vault would be a trap).
     */
    suspend fun findKey(slot: String, chatId: Long): Result<CloudKey?> {
        var candidate: TdApi.Message? = null
        var anyAnswer = false

        // Pass 1: paginated document-filtered search (fast path, skips non-document noise).
        val (docAnswered, docHits) = searchKeyMessagesPaginated(slot, chatId, useDocumentFilter = true)
        if (docAnswered) anyAnswer = true
        candidate = docHits.maxByOrNull { it.id }

        // Pass 2: paginated unfiltered search fallback in case TDLib index missed the document filter.
        if (candidate == null) {
            val (rawAnswered, rawHits) = searchKeyMessagesPaginated(slot, chatId, useDocumentFilter = false)
            if (rawAnswered) anyAnswer = true
            candidate = rawHits.maxByOrNull { it.id }
        }

        // Pass 3: full Saved Messages history walk (bounded at KEY_HISTORY_MAX_PAGES instead of 400).
        if (candidate == null) {
            var pages = 0
            var hitCap = false
            val complete = telegram.readHistory(slot, chatId) { page ->
                anyAnswer = true
                val hit = page.firstOrNull { captionOf(it)?.startsWith(VaultTag.KEY_MARKER) == true }
                if (hit != null) {
                    candidate = hit
                    false
                } else {
                    pages++
                    if (pages >= KEY_HISTORY_MAX_PAGES) {
                        hitCap = true
                        false
                    } else {
                        true
                    }
                }
            }
            if (candidate == null && hitCap) {
                return Result.failure(IllegalStateException("Saved Messages history exceeded safe scan cap ($KEY_HISTORY_MAX_PAGES pages); could not verify absence of Vault key"))
            }
            if (candidate == null && !complete && !anyAnswer) return Result.failure(IllegalStateException("Telegram did not answer"))
            if (candidate == null && !complete) return Result.failure(IllegalStateException("Could not read all of Saved Messages"))
        }

        val message = candidate ?: return Result.success(null)
        val fileId = documentFileId(message)
        val path = telegram.downloadFile(slot, fileId, 32, 60_000L)
            ?: return Result.failure(IllegalStateException("Could not download the key file"))
        return try {
            Result.success(CloudKey(message.id, message.date, File(path).readBytes()))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (fileId != 0) runCatching { telegram.send(slot, TdApi.DeleteFile(fileId)) }
                runCatching { File(path).delete() }
            }
        }
    }

    /**
     * Uploads a new key file and then removes the older ones. Returns the new message id.
     * The old file is removed only after the new one is safely stored.
     */
    suspend fun putKey(slot: String, chatId: Long, keyFile: File, vaultIdHex: String, oldMessageIds: List<Long>): Result<Long> = try {
        val msg = telegram.uploadDocument(slot, chatId, keyFile.absolutePath, null, VaultTag.keyCaption(vaultIdHex), {}, { null })
        if (oldMessageIds.isNotEmpty()) telegram.deleteMessages(slot, chatId, oldMessageIds.filter { it != msg.id })
        Result.success(msg.id)
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** Message ids of every key file in Saved Messages (paginated, to clean up after a password change). */
    suspend fun listKeyMessageIds(slot: String, chatId: Long): List<Long> {
        val (_, docHits) = searchKeyMessagesPaginated(slot, chatId, useDocumentFilter = true)
        if (docHits.isNotEmpty()) return docHits.map { it.id }.distinct()
        val (_, rawHits) = searchKeyMessagesPaginated(slot, chatId, useDocumentFilter = false)
        return rawHits.map { it.id }.distinct()
    }

    // ---- the vault's files and folders ----------------------------------------------------------

    /** Reads every Vault message of Saved Messages. Null when the history could not be read completely. */
    suspend fun scan(slot: String, chatId: Long, keys: VaultKeys): List<VaultEntry>? {
        val byId = LinkedHashMap<String, VaultEntry>()
        // Split files: file id -> part index -> message id (parts 2, 3 ...).
        val parts = HashMap<String, HashMap<Int, Long>>()
        val complete = telegram.readHistory(slot, chatId) { page ->
            for (m in page) {
                val caption = captionOf(m) ?: continue
                if (caption.startsWith(VaultTag.PART_PREFIX)) {
                    val part = VaultMeta.openPart(keys.metaKey, caption) ?: continue
                    val map = parts.getOrPut(part.fileId) { HashMap() }
                    val old = map[part.index]
                    if (old == null || old < m.id) map[part.index] = m.id
                } else if (caption.startsWith(VaultTag.FILE_PREFIX)) {
                    val meta = VaultMeta.openFile(keys.metaKey, caption) ?: continue
                    val entry = VaultEntry.File(m.id, meta.id, meta.name, meta.mime, meta.size, meta.folder, meta.created, meta.trashedAt, meta.partCount.coerceAtLeast(1))
                    val old = byId[meta.id]
                    if (old == null || old.messageId < m.id) byId[meta.id] = entry
                } else if (caption.startsWith(VaultTag.FOLDER_PREFIX)) {
                    val meta = VaultMeta.openFolder(keys.metaKey, caption) ?: continue
                    val entry = VaultEntry.Folder(m.id, meta.id, meta.name, meta.parent, meta.created, meta.trashedAt)
                    val old = byId[meta.id]
                    if (old == null || old.messageId < m.id) byId[meta.id] = entry
                }
            }
            true
        }
        if (!complete) return null
        return byId.values.map { entry ->
            if (entry is VaultEntry.File && entry.partCount > 1) {
                val map = parts[entry.id].orEmpty()
                val ids = (1 until entry.partCount).mapNotNull { map[it] }
                // Missing parts are left out: opening such a file then fails instead of giving a broken file.
                entry.copy(partIds = ids)
            } else entry
        }
    }

    /** Uploads an already encrypted file with its sealed caption. Returns the final message. */
    suspend fun upload(
        slot: String,
        chatId: Long,
        encryptedFile: File,
        caption: String,
        onProgress: (Long) -> Unit,
        shouldAbort: () -> String?
    ): TdApi.Message = telegram.uploadDocument(slot, chatId, encryptedFile.absolutePath, null, caption, onProgress, shouldAbort)

    sealed interface EditCaptionResult {
        data object Ok : EditCaptionResult
        data class FloodWait(val retryAfterSec: Int) : EditCaptionResult
        data object TerminalError : EditCaptionResult
        data object TransientError : EditCaptionResult
    }

    /** Changes the sealed caption of a file or folder message with detailed flood-wait/error classification. */
    suspend fun editCaptionDetailed(slot: String, chatId: Long, messageId: Long, caption: String): EditCaptionResult {
        val res = telegram.send(
            slot,
            TdApi.EditMessageCaption(chatId, messageId, null, TdApi.FormattedText(caption, emptyArray()), false)
        )
        return when (res) {
            is TdApi.Message -> EditCaptionResult.Ok
            is TdApi.Error -> {
                if (com.awd.teledrive.data.repository.MoveCopyQueuePlanner.isMessageNotModified(res.code, res.message)) {
                    EditCaptionResult.Ok
                } else {
                    val retrySec = com.awd.teledrive.core.TdErrors.retryAfterSec(res.code, res.message)
                    when {
                        retrySec != null -> EditCaptionResult.FloodWait(retrySec)
                        com.awd.teledrive.data.repository.MoveCopyQueuePlanner.isTerminalTelegramError(res.code, res.message) ->
                            EditCaptionResult.TerminalError
                        else -> EditCaptionResult.TransientError
                    }
                }
            }
            else -> EditCaptionResult.TransientError
        }
    }

    /** Changes the sealed caption of a file or folder message (rename, move, trash, restore). */
    suspend fun editCaption(slot: String, chatId: Long, messageId: Long, caption: String): Boolean =
        editCaptionDetailed(slot, chatId, messageId, caption) is EditCaptionResult.Ok

    /** Returns the message ids Telegram confirmed as deleted. */
    suspend fun delete(slot: String, chatId: Long, messageIds: List<Long>): Set<Long> =
        telegram.deleteMessages(slot, chatId, messageIds)

    /** Downloads the encrypted bytes of a message and returns the local path, or null. */
    suspend fun download(slot: String, chatId: Long, messageId: Long, sizeHint: Long): DownloadedCipher? {
        val message = telegram.getMessage(slot, chatId, messageId) ?: return null
        val fileId = documentFileId(message)
        if (fileId == 0) return null
        // Roughly 40 KB/s as the slowest accepted speed, between 2 and 40 minutes.
        val timeout = (sizeHint / 40L).coerceIn(120_000L, 2_400_000L)
        val path = telegram.downloadFile(slot, fileId, 32, timeout) ?: return null
        return DownloadedCipher(fileId, File(path))
    }

    /** Frees the encrypted copy that Telegram's own cache kept. */
    suspend fun forget(slot: String, fileId: Int) {
        if (fileId != 0) telegram.send(slot, TdApi.DeleteFile(fileId), 15_000L)
    }

    class DownloadedCipher(val fileId: Int, val file: File)
}
