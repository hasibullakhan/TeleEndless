package com.awd.teledrive.gallery

import android.util.Log
import com.awd.teledrive.data.remote.TelegramClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Telegram calls used by Gallery Backup. Always addressed to one account slot, and independent of
 * the Drive upload code, so Gallery uploads never appear in the Drive lists or the Transfers screen.
 */
@Singleton
class GalleryTelegram @Inject constructor(
    private val telegramClient: TelegramClient,
    private val telegramSendGate: com.awd.teledrive.data.repository.TelegramSendGate
) {
    data class EffectiveSendError(
        val code: Int,
        val message: String,
        val retryAfterSec: Int?
    )

    enum class PollMessageDecision {
        SENT,
        FAILED,
        PENDING
    }

    companion object {
        private const val TAG = "GalleryTelegram"
        const val CHANNEL_TITLE = "TeleEndless Gallery"
        /** Title used before the app was renamed (3.13.1 and older). Existing channels keep it. */
        const val LEGACY_CHANNEL_TITLE = "TeleNest Gallery"
        /**
         * Marks the Gallery channel. Deliberately does not contain "TeleNest", "TeleEndless" or "TeleDrive": the
         * Drive treats channels whose description has those words as Drive folders, and older app
         * versions must keep ignoring the Gallery channel.
         */
        const val CHANNEL_MARKER = "#tngallery1"
        const val CHANNEL_DESCRIPTION = "Photo and video backup made by the TN app. Do not post here. $CHANNEL_MARKER"
        private const val REQUEST_TIMEOUT_MS = 60_000L
        /** No upload progress for this long means the transfer is stuck. */
        private const val STALL_TIMEOUT_MS = 180_000L

        /**
         * Combines TDLib's error code/message with `MessageSendingStateFailed.retryAfter` so
         * FloodWait backoffs are never discarded as generic "Send failed" failures.
         */
        internal fun resolveSendError(
            errorCode: Int,
            errorMessage: String?,
            retryAfterSecDouble: Double = 0.0
        ): EffectiveSendError {
            val retrySec = com.awd.teledrive.core.TdErrors.retryAfterSec(
                code = errorCode,
                message = errorMessage,
                retryAfterSecDouble = retryAfterSecDouble
            )
            val alreadyInMessage = com.awd.teledrive.core.TdErrors.retryAfterSec(errorCode, errorMessage) != null
            return if (retrySec != null && !alreadyInMessage) {
                EffectiveSendError(
                    code = 429,
                    message = "Too Many Requests: retry after $retrySec",
                    retryAfterSec = retrySec
                )
            } else {
                EffectiveSendError(
                    code = if (errorCode != 0) errorCode else 400,
                    message = errorMessage?.takeIf { it.isNotBlank() } ?: "Send failed",
                    retryAfterSec = retrySec
                )
            }
        }

        /** True only when `GetMessage` indicates the temporary message is actually gone. */
        internal fun isMessageDisappearedError(code: Int, message: String?): Boolean {
            if (code == 404) return true
            val msg = message.orEmpty()
            return msg.contains("not found", ignoreCase = true) ||
                msg.contains("MESSAGE_ID_INVALID", ignoreCase = true)
        }

        /** Classifies a polled `TdApi.Message`'s `sendingState`. */
        internal fun classifySendingState(hasSendingState: Boolean, isFailedState: Boolean): PollMessageDecision = when {
            !hasSendingState -> PollMessageDecision.SENT
            isFailedState -> PollMessageDecision.FAILED
            else -> PollMessageDecision.PENDING
        }
    }

    class UploadAborted(val reason: String) : Exception(reason)
    class TelegramError(val code: Int, message: String) : Exception(message) {
        /** Seconds Telegram asked to wait ("Too Many Requests: retry after N"), if any. */
        val retryAfterSec: Int? = com.awd.teledrive.core.TdErrors.retryAfterSec(code, message)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Send results by old (temporary) message id, recorded for every send as it arrives (a result
     * can arrive before the caller knows the temporary id). Entries older than 15 minutes are dropped.
     */
    private val sendResults = ConcurrentHashMap<Pair<String, Long>, Pair<Long, TdApi.Object>>()
    /** Last known upload bytes by file id, only while a Gallery upload watches that file. */
    private val uploadBytes = ConcurrentHashMap<Pair<String, Int>, Long>()
    private val watchedFileIds = ConcurrentHashMap<Pair<String, Int>, Boolean>()

    init {
        scope.launch {
            telegramClient.slotUpdates.collect { slotUpdate ->
                when (val u = slotUpdate.update) {
                    is TdApi.UpdateMessageSendSucceeded -> recordResult(slotUpdate.slotId, u.oldMessageId, u.message)
                    is TdApi.UpdateMessageSendFailed -> {
                        val failedState = u.message?.sendingState as? TdApi.MessageSendingStateFailed
                        val resolved = resolveSendError(
                            errorCode = u.error?.code ?: 0,
                            errorMessage = u.error?.message,
                            retryAfterSecDouble = failedState?.retryAfter ?: 0.0
                        )
                        recordResult(slotUpdate.slotId, u.oldMessageId, TdApi.Error(resolved.code, resolved.message))
                    }
                    else -> Unit
                }
            }
        }
        scope.launch {
            telegramClient.allSlotFileUpdates
                .buffer(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                .collect { (slot, fileUpdate) ->
                    val file = fileUpdate.file
                    if (watchedFileIds.containsKey(slot to file.id)) {
                        uploadBytes[slot to file.id] = file.remote.uploadedSize
                    }
                }
        }
    }

    private fun recordResult(slot: String, oldId: Long, result: TdApi.Object) {
        val now = System.currentTimeMillis()
        sendResults[slot to oldId] = now to result
        if (sendResults.size > 200) sendResults.entries.removeIf { now - it.value.first > 15 * 60_000L }
    }

    private fun takeResult(slot: String, tempId: Long): TdApi.Object? = sendResults.remove(slot to tempId)?.second

    suspend fun send(slot: String, function: TdApi.Function<out TdApi.Object>, timeoutMs: Long = REQUEST_TIMEOUT_MS): TdApi.Object? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val resumed = AtomicBoolean(false)
                telegramClient.sendToSlot(slot, function) { result ->
                    if (resumed.compareAndSet(false, true) && cont.isActive) {
                        runCatching { cont.resume(result) }
                    }
                }
            }
        }

    suspend fun isAuthorized(slot: String): Boolean =
        send(slot, TdApi.GetAuthorizationState(), 15_000L) is TdApi.AuthorizationStateReady

    /** The account's sign-in state, or null when TDLib did not answer in time. */
    suspend fun authorizationState(slot: String): TdApi.AuthorizationState? =
        send(slot, TdApi.GetAuthorizationState(), 15_000L) as? TdApi.AuthorizationState

    enum class ChannelCheck {
        /** Our channel: we created it and can post. */
        OK,
        /** Deleted, left, or not a channel we own: look for another one (or create it). */
        GONE,
        /** No answer right now (slow or no network): try again later, never create a second one. */
        UNKNOWN
    }

    /**
     * Checks the remembered Gallery channel. A channel we created is trusted even when its
     * description was edited (the marker is put back), so a changed description never leads to a
     * second Gallery channel.
     */
    suspend fun checkGalleryChannel(slot: String, chatId: Long): ChannelCheck {
        if (chatId == 0L) return ChannelCheck.GONE
        val chat = when (val res = send(slot, TdApi.GetChat(chatId))) {
            is TdApi.Chat -> res
            is TdApi.Error -> return if (res.code == 400 || res.code == 404) ChannelCheck.GONE else ChannelCheck.UNKNOWN
            else -> return ChannelCheck.UNKNOWN
        }
        val type = chat.type as? TdApi.ChatTypeSupergroup ?: return ChannelCheck.GONE
        if (!type.isChannel) return ChannelCheck.GONE
        val sg = when (val res = send(slot, TdApi.GetSupergroup(type.supergroupId))) {
            is TdApi.Supergroup -> res
            is TdApi.Error -> return if (res.code == 400 || res.code == 404) ChannelCheck.GONE else ChannelCheck.UNKNOWN
            else -> return ChannelCheck.UNKNOWN
        }
        if (sg.status !is TdApi.ChatMemberStatusCreator) return ChannelCheck.GONE
        val full = send(slot, TdApi.GetSupergroupFullInfo(type.supergroupId)) as? TdApi.SupergroupFullInfo
        if (full != null && !full.description.contains(CHANNEL_MARKER)) {
            // Best effort: lets a reinstall find this channel again.
            send(slot, TdApi.SetChatDescription(chatId, CHANNEL_DESCRIPTION))
        }
        return ChannelCheck.OK
    }

    // ---- Saved Messages -------------------------------------------------------------------------

    /** The chat id of the account's Saved Messages (its own user id), or null when Telegram did not answer. */
    suspend fun savedMessagesChatId(slot: String): Long? {
        val me = send(slot, TdApi.GetMe()) as? TdApi.User ?: return null
        // Makes sure TDLib knows the chat before anything is sent to it (cheap, local).
        send(slot, TdApi.CreatePrivateChat(me.id, true))
        return me.id
    }

    // ---- Gallery channel ------------------------------------------------------------------------

    /** True when [chatId] is a channel this account owns and that carries the Gallery marker. */
    suspend fun isGalleryChannel(slot: String, chatId: Long): Boolean {
        if (chatId == 0L) return false
        val chat = send(slot, TdApi.GetChat(chatId)) as? TdApi.Chat ?: return false
        return isGalleryChannel(slot, chat)
    }

    private suspend fun isGalleryChannel(slot: String, chat: TdApi.Chat): Boolean {
        val type = chat.type as? TdApi.ChatTypeSupergroup ?: return false
        if (!type.isChannel) return false
        val sg = send(slot, TdApi.GetSupergroup(type.supergroupId)) as? TdApi.Supergroup ?: return false
        if (sg.status !is TdApi.ChatMemberStatusCreator) return false
        val full = send(slot, TdApi.GetSupergroupFullInfo(type.supergroupId)) as? TdApi.SupergroupFullInfo ?: return false
        return full.description.contains(CHANNEL_MARKER)
    }

    /**
     * Looks for an existing Gallery channel of this account (after a reinstall or on a new phone),
     * so backups continue in the same channel instead of a second one. Returns the oldest match.
     * Null means none was found; [Result.failure] means the chat list could not be read.
     */
    suspend fun findExistingGalleryChannel(slot: String): Result<Long?> {
        val ids = LinkedHashSet<Long>()
        var anyListRead = false
        for (list in listOf(TdApi.ChatListMain(), TdApi.ChatListArchive())) {
            // Make sure TDLib has loaded the list, then read it.
            send(slot, TdApi.LoadChats(list, 1000), 30_000L)
            val chats = send(slot, TdApi.GetChats(list, 1000)) as? TdApi.Chats
            if (chats != null) {
                anyListRead = true
                chats.chatIds.forEach { ids += it }
            }
        }
        if (!anyListRead) return Result.failure(IllegalStateException("Chat list unavailable"))
        var best: Pair<Long, Int>? = null
        for (id in ids) {
            val chat = send(slot, TdApi.GetChat(id)) as? TdApi.Chat ?: continue
            if (!chat.title.startsWith(CHANNEL_TITLE) && !chat.title.startsWith(LEGACY_CHANNEL_TITLE)) continue
            if (!isGalleryChannel(slot, chat)) continue
            val type = chat.type as TdApi.ChatTypeSupergroup
            val date = (send(slot, TdApi.GetSupergroup(type.supergroupId)) as? TdApi.Supergroup)?.date ?: Int.MAX_VALUE
            if (best == null || date < best.second) best = id to date
        }
        return Result.success(best?.first)
    }

    suspend fun createGalleryChannel(slot: String): Result<Long> {
        val result = send(
            slot,
            TdApi.CreateNewSupergroupChat(CHANNEL_TITLE, false, true, CHANNEL_DESCRIPTION, null, 0, false)
        )
        return when (result) {
            is TdApi.Chat -> Result.success(result.id)
            is TdApi.Error -> {
                Log.w(TAG, "Could not create the Gallery channel: ${result.code} ${result.message}")
                Result.failure(IllegalStateException("${result.code} ${result.message}"))
            }
            else -> Result.failure(IllegalStateException("no answer"))
        }
    }

    /**
     * Best-effort: sets the profile photo on a newly created Gallery channel.
     * Never throws; returns true only when TDLib responds with [TdApi.Ok].
     */
    suspend fun setChannelPhoto(slot: String, chatId: Long, photoFile: File): Boolean {
        if (chatId == 0L || !photoFile.exists() || photoFile.length() <= 0L) return false
        return try {
            val req = TdApi.SetChatPhoto(
                chatId,
                TdApi.InputChatPhotoStatic(TdApi.InputFileLocal(photoFile.absolutePath))
            )
            when (val result = send(slot, req, 20_000L)) {
                is TdApi.Ok -> true
                is TdApi.Error -> {
                    Log.w(TAG, "Could not set Gallery channel photo: ${result.code} ${result.message}")
                    false
                }
                else -> {
                    Log.w(TAG, "Could not set Gallery channel photo: no answer")
                    false
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Could not set Gallery channel photo: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    // ---- cloud index --------------------------------------------------------------------------

    data class HistoryPage(val messages: List<TdApi.Message>, val complete: Boolean)

    /**
     * Reads the channel history newest-first, calling [onPage] for each page. Stops early when
     * [onPage] returns false. [HistoryPage.complete] is true only when the whole history was read.
     */
    suspend fun readHistory(slot: String, chatId: Long, onPage: suspend (List<TdApi.Message>) -> Boolean): Boolean {
        var fromId = 0L
        var guard = 0
        while (guard++ < 100_000) {
            // A slow or failed page is asked again a few times before the read counts as incomplete.
            var msgs: Array<TdApi.Message>? = null
            for (attempt in 0 until 4) {
                msgs = (send(slot, TdApi.GetChatHistory(chatId, fromId, 0, 100, false)) as? TdApi.Messages)?.messages
                if (msgs != null) break
                kotlinx.coroutines.delay(1_500L * (attempt + 1))
            }
            if (msgs == null) return false
            if (msgs.isEmpty()) return true
            if (!onPage(msgs.toList())) return false
            val last = msgs.last().id
            if (last == fromId) return true
            fromId = last
        }
        return false
    }

    /** Result of searching a Telegram chat by SHA-256 text (#28). */
    sealed class SearchResult {
        data class Found(val messages: List<TdApi.Message>) : SearchResult()
        data object NotFound : SearchResult()
        data class Unknown(val reason: String) : SearchResult()
    }

    /** Document messages of [chatId] whose text matches [query] (Telegram's own search, up to 300). */
    suspend fun searchByText(slot: String, chatId: Long, query: String): SearchResult {
        val out = ArrayList<TdApi.Message>()
        var fromId = 0L
        repeat(3) {
            val req = TdApi.SearchChatMessages()
            req.chatId = chatId
            req.query = query
            req.fromMessageId = fromId
            req.offset = 0
            req.limit = 100
            req.filter = TdApi.SearchMessagesFilterDocument()
            val obj = send(slot, req)
            val res = obj as? TdApi.FoundChatMessages
                ?: return if (out.isNotEmpty()) {
                    SearchResult.Found(out)
                } else {
                    val reason = (obj as? TdApi.Error)?.let { "${it.code}:${it.message}" } ?: "timeout_or_null"
                    SearchResult.Unknown(reason)
                }
            if (res.messages.isEmpty()) {
                return if (out.isEmpty()) SearchResult.NotFound else SearchResult.Found(out)
            }
            out += res.messages
            if (res.nextFromMessageId == 0L) return SearchResult.Found(out)
            fromId = res.nextFromMessageId
        }
        return if (out.isEmpty()) SearchResult.NotFound else SearchResult.Found(out)
    }

    /** Deletes messages in chunks of 100. Returns the ids Telegram confirmed (answer Ok). */
    suspend fun deleteMessages(slot: String, chatId: Long, ids: List<Long>): Set<Long> {
        if (ids.isEmpty()) return emptySet()
        val gone = HashSet<Long>()
        ids.distinct().chunked(100).forEach { chunk ->
            if (send(slot, TdApi.DeleteMessages(chatId, chunk.toLongArray(), true)) is TdApi.Ok) gone += chunk
        }
        return gone
    }

    // ---- upload --------------------------------------------------------------------------------

    /**
     * Sends one file as a document (the exact original bytes: no compression, no conversion) and
     * waits until Telegram has stored it. [shouldAbort] is checked about twice a second; when it
     * returns a reason the send is cancelled and [UploadAborted] is thrown.
     */
    suspend fun uploadDocument(
        slot: String,
        chatId: Long,
        filePath: String,
        thumbnail: TdApi.InputThumbnail?,
        caption: String,
        onProgress: (Long) -> Unit,
        shouldAbort: () -> String?
    ): TdApi.Message {
        val content = TdApi.InputMessageDocument(
            TdApi.InputFileLocal(filePath),
            thumbnail,
            true,
            TdApi.FormattedText(caption, emptyArray())
        )
        telegramSendGate.awaitGlobalFloodGateOnly(slot) { shouldAbort() != null }
        shouldAbort()?.let { reason -> throw UploadAborted(reason) }
        val sent = send(slot, TdApi.SendMessage(chatId, null, null, null, null, content))
        if (sent is TdApi.Error) {
            com.awd.teledrive.core.TdErrors.retryAfterSec(sent.code, sent.message)?.let { retrySec ->
                telegramSendGate.recordFloodWait(slot, chatId, retrySec, jobCtx = null, source = "gallery_send_429")
            }
            throw TelegramError(sent.code, sent.message)
        }
        if (sent !is TdApi.Message) throw TelegramError(0, "No answer from Telegram")
        if (sent.sendingState == null) return sent

        val tempId = sent.id
        val fileId = (sent.content as? TdApi.MessageDocument)?.document?.document?.id ?: 0
        val expectedFileSize = runCatching { File(filePath).length() }.getOrDefault(0L)
        if (fileId != 0) watchedFileIds[slot to fileId] = true
        try {
            var lastBytes = -1L
            var lastChange = System.currentTimeMillis()
            var lastPoll = System.currentTimeMillis()
            while (true) {
                takeResult(slot, tempId)?.let { result ->
                    when (result) {
                        is TdApi.Message -> return result
                        is TdApi.Error -> throw TelegramError(result.code, result.message)
                        else -> throw TelegramError(0, "Send failed")
                    }
                }
                shouldAbort()?.let { reason ->
                    cancelSend(slot, chatId, tempId, fileId)
                    throw UploadAborted(reason)
                }
                val bytes = if (fileId != 0) uploadBytes[slot to fileId] ?: 0L else 0L
                if (bytes > lastBytes) {
                    lastBytes = bytes
                    lastChange = System.currentTimeMillis()
                    onProgress(bytes)
                }
                val now = System.currentTimeMillis()
                val stallLimitMs = if (expectedFileSize > 0L && lastBytes >= expectedFileSize) {
                    STALL_TIMEOUT_MS * 2
                } else {
                    STALL_TIMEOUT_MS
                }
                if (now - lastChange > stallLimitMs) {
                    Log.w(TAG, "Upload stalled (chat=$chatId, tempId=$tempId, bytes=$lastBytes/$expectedFileSize)")
                    cancelSend(slot, chatId, tempId, fileId)
                    throw TelegramError(0, "Upload stalled")
                }
                // The update can be missed (for example while the slot was switching): check directly.
                if (now - lastPoll > 5_000L) {
                    lastPoll = now
                    when (val check = send(slot, TdApi.GetMessage(chatId, tempId), 15_000L)) {
                        is TdApi.Message -> {
                            when (classifySendingState(check.sendingState != null, check.sendingState is TdApi.MessageSendingStateFailed)) {
                                PollMessageDecision.SENT -> return check
                                PollMessageDecision.FAILED -> {
                                    takeResult(slot, tempId)?.let { if (it is TdApi.Message) return it }
                                    val failedState = check.sendingState as? TdApi.MessageSendingStateFailed
                                    val resolved = resolveSendError(
                                        errorCode = failedState?.error?.code ?: 0,
                                        errorMessage = failedState?.error?.message,
                                        retryAfterSecDouble = failedState?.retryAfter ?: 0.0
                                    )
                                    Log.w(TAG, "Upload failed on poll (chat=$chatId, tempId=$tempId): ${resolved.code} ${resolved.message}")
                                    throw TelegramError(resolved.code, resolved.message)
                                }
                                PollMessageDecision.PENDING -> {
                                    val polledBytes = (check.content as? TdApi.MessageDocument)?.document?.document?.remote?.uploadedSize ?: 0L
                                    if (polledBytes > lastBytes) {
                                        lastBytes = polledBytes
                                        lastChange = System.currentTimeMillis()
                                        onProgress(polledBytes)
                                    }
                                }
                            }
                        }
                        is TdApi.Error -> {
                            if (!isMessageDisappearedError(check.code, check.message)) {
                                Log.w(TAG, "Transient GetMessage error during upload poll (chat=$chatId, tempId=$tempId): ${check.code} ${check.message}")
                            } else {
                                // The temporary message is gone: either it was sent (update on its way) or removed.
                                repeat(20) {
                                    takeResult(slot, tempId)?.let { result ->
                                        if (result is TdApi.Message) return result
                                        if (result is TdApi.Error) throw TelegramError(result.code, result.message)
                                    }
                                    delay(500L)
                                }
                                // The success update may have been missed: look for the sent message itself.
                                findSentMessage(slot, chatId, caption)?.let { return it }
                                // Unknown outcome: the caller checks the channel before trying again.
                                throw TelegramError(0, "Message disappeared while sending")
                            }
                        }
                        else -> Unit
                    }
                }
                delay(400L)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelSend(slot, chatId, tempId, fileId)
            throw e
        } finally {
            sendResults.remove(slot to tempId)
            if (fileId != 0) {
                watchedFileIds.remove(slot to fileId)
                uploadBytes.remove(slot to fileId)
            }
        }
    }

    /** A sent (not pending) document among the channel's newest messages with exactly this caption. */
    private suspend fun findSentMessage(slot: String, chatId: Long, caption: String): TdApi.Message? {
        val res = send(slot, TdApi.GetChatHistory(chatId, 0, 0, 30, false), 15_000L) as? TdApi.Messages ?: return null
        return res.messages.firstOrNull { m ->
            m.sendingState == null && (m.content as? TdApi.MessageDocument)?.caption?.text == caption
        }
    }

    private fun cancelSend(slot: String, chatId: Long, tempId: Long, fileId: Int) {
        telegramClient.sendToSlot(slot, TdApi.DeleteMessages(chatId, longArrayOf(tempId), true)) {}
        if (fileId != 0) telegramClient.sendToSlot(slot, TdApi.CancelPreliminaryUploadFile(fileId)) {}
    }

    // ---- download ------------------------------------------------------------------------------

    /** Downloads a file completely and returns its local path, or null. */
    suspend fun downloadFile(slot: String, fileId: Int, priority: Int, timeoutMs: Long): String? {
        if (fileId == 0) return null
        // Preview making must never cancel or delete this download.
        com.awd.teledrive.data.repository.UserRequestedFiles.add(fileId)
        val res = send(slot, TdApi.DownloadFile(fileId, priority, 0, 0, true), timeoutMs) as? TdApi.File ?: return null
        return res.local.path.takeIf { res.local.isDownloadingCompleted && it.isNotEmpty() }
    }

    suspend fun getMessage(slot: String, chatId: Long, messageId: Long): TdApi.Message? =
        send(slot, TdApi.GetMessage(chatId, messageId)) as? TdApi.Message
}
