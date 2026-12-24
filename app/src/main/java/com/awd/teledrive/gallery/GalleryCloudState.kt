package com.awd.teledrive.gallery

import android.content.Context
import android.util.Log
import com.awd.teledrive.domain.model.ItemMarks
import com.awd.teledrive.domain.model.ItemMarksLogic
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** The Gallery's own state in the cloud: what is in the Gallery trash, deleted for good, or a favourite. */
@Serializable
data class GalleryStateDoc(
    val v: Int = 1,
    val updatedAt: Long = 0L,
    /** Key: "<sha256>:<length>" ([ItemMarksLogic.galleryKey]). */
    val marks: Map<String, ItemMarks> = emptyMap()
)

/**
 * Keeps the Gallery trash, "deleted for good" and favourites of each account in a small JSON file
 * in Saved Messages (caption [CAPTION_TAG]), so they survive a reinstall and are the same on every
 * phone of the account. Entries carry change times and are merged field by field
 * ([ItemMarksLogic.merge]), so phones writing in any order end with the same result.
 *
 * Before the cloud copy was read in this app run ([isLoaded]) nothing is written to the cloud, and
 * the Gallery deletes nothing and uploads nothing: a fresh install must first learn what was deleted.
 */
@Singleton
class GalleryCloudState @Inject constructor(
    @ApplicationContext private val context: Context,
    private val telegram: GalleryTelegram
) {
    companion object {
        private const val TAG = "GalleryCloudState"
        const val CAPTION_TAG = "#TNGALLERY_STATE"
        const val FILE_PREFIX = "tn_gallery_state_"
        private const val WRITE_DELAY_MS = 1_500L

        fun isStateCaption(caption: String?): Boolean = caption?.trimStart()?.startsWith(CAPTION_TAG) == true

        fun isStateMessage(message: TdApi.Message): Boolean {
            val doc = message.content as? TdApi.MessageDocument ?: return false
            return isStateCaption(doc.caption?.text) && doc.document.fileName.startsWith(FILE_PREFIX)
        }
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class SlotState(initial: Map<String, ItemMarks>, var dirty: Boolean) {
        val mutex = Mutex()
        val flow = MutableStateFlow(initial)
        @Volatile var loaded = false
        /** State messages that were read and merged; removed once our own newer copy is stored. */
        var readMessageIds: Set<Long> = emptySet()
        var writeJob: Job? = null
        var retryDelayMs = 30_000L
    }

    private val slots = ConcurrentHashMap<String, SlotState>()

    private fun clean(slot: String) = slot.ifBlank { "default" }

    private fun localFile(slot: String) = File(context.noBackupFilesDir, "gallery_state_${clean(slot).replace(Regex("[^A-Za-z0-9_-]"), "_")}.json")

    @Serializable
    private data class LocalCopy(val dirty: Boolean = false, val marks: Map<String, ItemMarks> = emptyMap())

    private fun state(slot: String): SlotState = slots.getOrPut(clean(slot)) {
        val local = runCatching { json.decodeFromString<LocalCopy>(localFile(slot).readText()) }.getOrNull()
        SlotState(local?.marks ?: emptyMap(), local?.dirty ?: false)
    }

    private fun persistLocal(slot: String, st: SlotState) {
        runCatching {
            val f = localFile(slot)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(json.encodeToString(LocalCopy.serializer(), LocalCopy(st.dirty, st.flow.value)))
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }.onFailure { Log.w(TAG, "local copy not written: ${it.message}") }
    }

    fun marksFlow(slot: String): StateFlow<Map<String, ItemMarks>> = state(slot).flow.asStateFlow()

    fun marks(slot: String): Map<String, ItemMarks> = state(slot).flow.value

    /** True once the cloud copy was read in this app run. */
    fun isLoaded(slot: String): Boolean = state(slot).loaded

    /** Changes marks on this phone at once and stores them in the cloud shortly after. */
    fun change(slot: String, block: (MutableMap<String, ItemMarks>) -> Unit) {
        val st = state(slot)
        synchronized(st) {
            val m = st.flow.value.toMutableMap()
            block(m)
            st.flow.value = ItemMarksLogic.compact(m)
            st.dirty = true
        }
        persistLocal(slot, st)
        scheduleWrite(slot, WRITE_DELAY_MS)
    }

    /** One write at a time; a change made while a write runs is stored by the next one. */
    private fun scheduleWrite(slot: String, delayMs: Long) {
        val st = state(slot)
        synchronized(st) {
            if (st.writeJob?.isActive == true) return
            st.writeJob = scope.launch {
                delay(delayMs)
                val ok = try {
                    writeNow(slot)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "write failed: ${e.message}")
                    false
                }
                val next: Long? = when {
                    ok && st.dirty -> WRITE_DELAY_MS
                    ok -> null
                    st.dirty -> st.retryDelayMs.also { st.retryDelayMs = (it * 2).coerceAtMost(30 * 60_000L) }
                    else -> null
                }
                if (ok) st.retryDelayMs = 30_000L
                synchronized(st) { st.writeJob = null }
                if (next != null) scheduleWrite(slot, next)
            }
        }
    }

    /**
     * Reads every Gallery state file in Saved Messages and merges it into this phone's copy.
     * Returns false when Telegram did not answer (nothing is assumed then).
     */
    suspend fun load(slot: String): Boolean {
        val st = state(slot)
        val ok = st.mutex.withLock { loadLocked(slot, st) }
        if (ok && st.dirty) scheduleWrite(slot, WRITE_DELAY_MS)
        return ok
    }

    private suspend fun loadLocked(slot: String, st: SlotState): Boolean {
        val chatId = telegram.savedMessagesChatId(slot) ?: return false
        val found = LinkedHashMap<Long, TdApi.Message>()
        var fromId = 0L
        var searchExhausted = false
        for (page in 0 until 10) {
            val req = TdApi.SearchChatMessages()
            req.chatId = chatId
            req.query = CAPTION_TAG
            req.fromMessageId = fromId
            req.offset = 0
            req.limit = 100
            req.filter = TdApi.SearchMessagesFilterDocument()
            // Network/RPC failure: stay unverified.
            val res = telegram.send(slot, req) as? TdApi.FoundChatMessages ?: return false
            // Never inspect or fail on messages that are still sending (C-04).
            res.messages.filter { it.sendingState == null && isStateMessage(it) }.forEach { found[it.id] = it }
            if (res.messages.isEmpty() || res.nextFromMessageId == 0L || res.nextFromMessageId == fromId) {
                searchExhausted = true
                break
            }
            fromId = res.nextFromMessageId
        }
        // The newest messages too: the search index can lag behind a file that was just sent.
        val recent = telegram.send(slot, TdApi.GetChatHistory(chatId, 0, 0, 100, false)) as? TdApi.Messages ?: return false
        recent.messages.filter { it.sendingState == null && isStateMessage(it) }.forEach { found[it.id] = it }

        if (found.isEmpty()) {
            if (!searchExhausted) {
                Log.w(TAG, "state search truncated after 10 pages with 0 valid files; leaving loaded=false")
                return false
            }
            synchronized(st) {
                st.readMessageIds = emptySet()
                st.loaded = true
            }
            persistLocal(slot, st)
            return true
        }

        // Decode newest-first so a valid newest state file always verifies even when an older
        // orphan file is corrupt/unreadable (C-04).
        val orderedNewestFirst = found.values.sortedByDescending { it.id }
        val decodedDocs = ArrayList<Pair<Long, GalleryStateDoc>>(orderedNewestFirst.size)
        val corruptOrphanIds = HashSet<Long>()
        var newestValidDecoded = false

        for (msg in orderedNewestFirst) {
            val doc = (msg.content as? TdApi.MessageDocument)?.document?.document ?: continue
            val path = telegram.downloadFile(slot, doc.id, 16, 90_000L)
            if (path == null) {
                if (!newestValidDecoded) {
                    // Network failure downloading the newest state file: stay unverified.
                    return false
                }
                Log.w(TAG, "older state file ${msg.id} failed download; keeping it untouched and continuing with verified newest state")
                continue
            }
            val parsed = runCatching { json.decodeFromString<GalleryStateDoc>(File(path).readText()) }.getOrNull()
            if (parsed == null) {
                if (!newestValidDecoded) {
                    Log.w(TAG, "newest state file ${msg.id} unreadable; trying older state files")
                    corruptOrphanIds += msg.id
                } else {
                    Log.w(TAG, "corrupt older state orphan ${msg.id} skipped; queued for cleanup after next confirmed write")
                    corruptOrphanIds += msg.id
                }
                continue
            }
            newestValidDecoded = true
            decodedDocs.add(msg.id to parsed)
        }

        if (!newestValidDecoded) {
            Log.w(TAG, "no valid gallery state file could be decoded (corrupt=${corruptOrphanIds.size}); leaving loaded=false")
            return false
        }
        if (!searchExhausted) {
            Log.w(TAG, "state search reached 10-page cap, but newest valid state file decoded cleanly; proceeding verified")
        }

        var merged = st.flow.value
        val read = HashSet<Long>()
        // Apply oldest-to-newest among decoded valid docs so ItemMarksLogic merge preserves recency.
        for ((id, doc) in decodedDocs.asReversed()) {
            merged = ItemMarksLogic.mergeMaps(merged, doc.marks)
            read += id
        }
        // Only delete confirmed corrupt orphans AFTER a new state file is confirmed written.
        read.addAll(corruptOrphanIds)

        synchronized(st) {
            st.flow.value = ItemMarksLogic.compact(ItemMarksLogic.mergeMaps(st.flow.value, merged))
            st.readMessageIds = read
            st.loaded = true
        }
        persistLocal(slot, st)
        return true
    }

    /** Stores the merged state as a new file, then removes the files it replaces. */
    private suspend fun writeNow(slot: String): Boolean {
        val st = state(slot)
        return st.mutex.withLock {
            // Read again first: another phone may have written since.
            if (!loadLocked(slot, st)) return@withLock false
            if (!st.dirty) return@withLock true
            val chatId = telegram.savedMessagesChatId(slot) ?: return@withLock false
            val snapshot = st.flow.value
            val now = System.currentTimeMillis()
            val dir = File(context.cacheDir, "gallery_state_upload").apply { mkdirs() }
            val file = File(dir, "$FILE_PREFIX$now.json")
            try {
                file.writeText(json.encodeToString(GalleryStateDoc.serializer(), GalleryStateDoc(1, now, snapshot)))
                val sent = telegram.uploadDocument(slot, chatId, file.absolutePath, null, CAPTION_TAG, onProgress = {}, shouldAbort = { null })
                val replaced = st.readMessageIds - sent.id
                if (replaced.isNotEmpty()) telegram.deleteMessages(slot, chatId, replaced.toList())
                synchronized(st) {
                    st.readMessageIds = setOf(sent.id)
                    // Only clean when nothing changed while uploading.
                    if (st.flow.value == snapshot) st.dirty = false
                }
                persistLocal(slot, st)
                true
            } finally {
                file.delete()
            }
        }
    }

    /** Forgets this phone's copy of an account (account removed). */
    fun forget(slot: String) {
        slots.remove(clean(slot))?.writeJob?.cancel()
        localFile(slot).delete()
    }
}
