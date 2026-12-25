package com.awd.teledrive.data.secure

import android.content.Context
import android.util.Log
import com.awd.teledrive.di.AccountDatabaseManager
import com.awd.teledrive.gallery.GalleryTelegram
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.drinkless.tdlib.TdApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The account's own key for encrypted Drive files (since 3.12.0).
 *
 * Before, every install encrypted Drive files with the same built-in password. Now each Telegram
 * account gets 32 random bytes, stored as a small document in its Saved Messages (caption
 * [KEY_MARKER]) and copied into this phone's encrypted settings. Every phone signed in to the
 * account finds the same key there, so encrypted files open everywhere without a password.
 *
 * Rules that keep files readable:
 *  - A new key is used only after Telegram confirmed its key document. Keys are never deleted.
 *  - Several keys can exist (two new phones at the same moment). All are kept; new files use the
 *    oldest one, and every file names its key ([EncryptionManager.keyIdOf]), so any of them opens.
 *  - Files made before 3.12.0 still open with the old password(s) ([legacyPasswords]).
 *
 * Limit: whoever controls the Telegram account can read the key document. Deleting it in Telegram
 * makes files that use it unreadable on phones that do not have the key yet.
 */
@Singleton
class DriveKeyRing @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val telegram: GalleryTelegram,
    private val accounts: AccountDatabaseManager,
    private val secureSettings: SecureSettings,
    private val masterPasswordService: MasterPasswordService,
    private val encryptionManager: EncryptionManager
) {
    companion object {
        private const val TAG = "DriveKeyRing"
        const val KEY_MARKER = "#TNDRIVEKEY1"
        private const val PREF_PREFIX = "drive_keys_v1_"
        private const val KEY_BYTES = 32

        /** True for the key document in Saved Messages (Drive must never list it as a file). */
        fun isKeyMessage(message: TdApi.Message): Boolean =
            (message.content as? TdApi.MessageDocument)?.caption?.text?.startsWith(KEY_MARKER) == true
    }

    /** A key with the message that holds it in the cloud. */
    private data class StoredKey(val messageId: Long, val password: String)

    private val locks = ConcurrentHashMap<String, Mutex>()
    private fun lock(slot: String) = locks.getOrPut(slot) { Mutex() }

    /** RAM-only cache of decoded Drive keys per slot, purged on app lock or logout (E-04). */
    private val ramKeys = ConcurrentHashMap<String, List<StoredKey>>()

    private fun slot(): String = accounts.activeSlotId.value.ifBlank { "default" }

    class KeyUnavailableException(message: String) : Exception(message)

    // ---- public API -------------------------------------------------------------------------------

    /**
     * The password to encrypt a new Drive file with: the account's key (created and stored in the
     * cloud on first use). Throws [KeyUnavailableException] when Telegram cannot be read or the new
     * key could not be stored: the upload must then fail instead of using a key no other phone has.
     */
    suspend fun encryptionPassword(): String {
        val s = slot()
        return lock(s).withLock {
            primary(loadLocal(s))?.let { return@withLock it }
            val found = searchCloud(s) ?: throw KeyUnavailableException("Telegram did not answer")
            if (found.isNotEmpty()) {
                saveLocal(s, merge(loadLocal(s), found))
                return@withLock primary(loadLocal(s))!!
            }
            val created = createInCloud(s) ?: throw KeyUnavailableException("Could not store the new key in Saved Messages")
            saveLocal(s, merge(loadLocal(s), listOf(created)))
            primary(loadLocal(s))!!
        }
    }

    /** Encrypts with the account key (v3 file that names its key). */
    suspend fun encryptFile(input: File, output: File, onProgress: (Float) -> Unit = {}) {
        encryptionManager.encryptFileWithKey(input, output, encryptionPassword(), onProgress)
    }

    /**
     * Decrypts a Drive file made by any version: account keys known to this phone, then (for a
     * key this phone has not seen) a fresh look in Saved Messages, and the old passwords for files
     * made before 3.12.0.
     */
    suspend fun decryptFile(input: File, output: File, onProgress: (Float) -> Unit = {}) {
        val s = slot()
        try {
            encryptionManager.decryptFileWithAny(input, output, candidates(s), onProgress)
        } catch (e: EncryptionManager.KeyNotFoundException) {
            val wanted = e.keyId
            lock(s).withLock {
                val found = searchCloud(s).orEmpty().toMutableList()
                if (found.none { encryptionManager.keyIdOf(it.password).contentEquals(wanted) }) {
                    // The server search can miss: read the whole history once for this key.
                    found += readHistoryKeys(s)
                }
                if (found.isNotEmpty()) saveLocal(s, merge(loadLocal(s), found))
            }
            encryptionManager.decryptFileWithAny(input, output, candidates(s), onProgress)
        }
    }

    /** Purges in-memory cached Drive keys (called on app lock / secure session lock, E-04). */
    fun purgeRamCache() {
        ramKeys.clear()
    }

    /** Forgets this phone's copy of an account's keys (account removed). The cloud copy stays. */
    fun forget(slot: String) {
        val clean = slot.ifBlank { "default" }
        ramKeys.remove(clean)
        secureSettings.saveString(PREF_PREFIX + clean, "")
    }

    // ---- candidates -------------------------------------------------------------------------------

    private fun candidates(slot: String): List<String> = buildList {
        addAll(loadLocal(slot).map { it.password })
        addAll(legacyPasswords())
    }

    /** The passwords files made before 3.12.0 were encrypted with (custom one first, then the old default). */
    private fun legacyPasswords(): List<String> = listOfNotNull(
        masterPasswordService.getStoredPassword()?.takeIf { it.isNotEmpty() },
        masterPasswordService.legacyDefaultPassword()
    ).distinct()

    private fun primary(keys: List<StoredKey>): String? = keys.minByOrNull { it.messageId }?.password

    private fun merge(a: List<StoredKey>, b: List<StoredKey>): List<StoredKey> =
        (a + b).groupBy { it.password }.map { (_, same) -> same.minBy { it.messageId } }

    // ---- local copy (encrypted settings) ------------------------------------------------------------

    private fun loadLocal(slot: String): List<StoredKey> {
        ramKeys[slot]?.let { return it }
        val raw = secureSettings.getString(PREF_PREFIX + slot).orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val parsed = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val pw = o.optString("k")
                if (isValidKey(pw)) StoredKey(o.optLong("m"), pw) else null
            }
            if (parsed.isNotEmpty()) ramKeys[slot] = parsed
            parsed
        } catch (e: Exception) {
            Log.e(TAG, "Local key list unreadable", e)
            emptyList()
        }
    }

    private fun saveLocal(slot: String, keys: List<StoredKey>) {
        ramKeys[slot] = keys.toList()
        val arr = JSONArray()
        keys.forEach { arr.put(JSONObject().put("m", it.messageId).put("k", it.password)) }
        secureSettings.saveString(PREF_PREFIX + slot, arr.toString())
    }

    private fun isValidKey(pw: String): Boolean = pw.length == KEY_BYTES * 2 && pw.all { it in '0'..'9' || it in 'a'..'f' }

    // ---- cloud ------------------------------------------------------------------------------------

    private suspend fun savedChatId(slot: String): Long? = (telegram.send(slot, TdApi.GetMe()) as? TdApi.User)?.id

    /** Key documents found by Telegram's search. Null when Telegram did not answer. */
    private suspend fun searchCloud(slot: String): List<StoredKey>? {
        val chatId = savedChatId(slot) ?: return null
        val out = ArrayList<StoredKey>()
        var fromId = 0L
        repeat(5) {
            val req = TdApi.SearchChatMessages()
            req.chatId = chatId
            req.query = KEY_MARKER
            req.fromMessageId = fromId
            req.offset = 0
            req.limit = 100
            req.filter = TdApi.SearchMessagesFilterDocument()
            val messages = when (val res = telegram.send(slot, req)) {
                is TdApi.FoundChatMessages -> res.messages.also { fromId = res.nextFromMessageId }
                is TdApi.Messages -> res.messages.also { fromId = 0L }
                else -> return if (out.isEmpty()) null else out
            }
            for (m in messages) {
                if (!isKeyMessage(m)) continue
                try {
                    readKey(slot, m)?.let { out += it }
                } catch (_: KeyDownloadFailed) {
                    return null // a key we cannot download now: never decide "no key" from that
                }
            }
            if (messages.isEmpty() || fromId == 0L) return out
        }
        return out
    }

    /** Every key document in the whole Saved Messages history (slow; only for a missing key). */
    private suspend fun readHistoryKeys(slot: String): List<StoredKey> {
        val chatId = savedChatId(slot) ?: return emptyList()
        val hits = ArrayList<TdApi.Message>()
        telegram.readHistory(slot, chatId) { page ->
            page.filterTo(hits) { isKeyMessage(it) }
            true
        }
        return hits.mapNotNull { m -> try { readKey(slot, m) } catch (_: KeyDownloadFailed) { null } }
    }

    private class KeyDownloadFailed : Exception()

    /** The key in a key document; null when its content is not a valid key (skipped). Deletes TDLib cached file after reading (E-04). */
    private suspend fun readKey(slot: String, message: TdApi.Message): StoredKey? {
        val fileId = (message.content as? TdApi.MessageDocument)?.document?.document?.id ?: return null
        val path = telegram.downloadFile(slot, fileId, 32, 60_000L) ?: throw KeyDownloadFailed()
        return try {
            val json = JSONObject(File(path).readText())
            val pw = json.optString("key")
            if (json.optInt("v") == 1 && isValidKey(pw)) StoredKey(message.id, pw) else null
        } catch (e: Exception) {
            Log.e(TAG, "Key document unreadable", e)
            null
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (fileId != 0) runCatching { telegram.send(slot, TdApi.DeleteFile(fileId)) }
                runCatching { File(path).delete() }
            }
        }
    }

    /** Creates a key and stores it in Saved Messages. Null unless Telegram confirmed the document. */
    private suspend fun createInCloud(slot: String): StoredKey? {
        val chatId = savedChatId(slot) ?: return null
        val bytes = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val password = bytes.joinToString("") { "%02x".format(it) }
        val dir = File(context.noBackupFilesDir, "drive_key_tmp").apply { mkdirs() }
        val file = File(dir, "teleendless_drive_key_${System.currentTimeMillis()}.json")
        return try {
            file.writeText(JSONObject().put("v", 1).put("key", password).toString())
            val idHex = encryptionManager.keyIdOf(password).joinToString("") { "%02x".format(it) }
            val caption = "$KEY_MARKER id=$idHex\nTeleEndless needs this file to open your encrypted Drive files. Do not delete it."
            val msg = telegram.uploadDocument(slot, chatId, file.absolutePath, null, caption, {}, { null })
            StoredKey(msg.id, password)
        } catch (e: Exception) {
            Log.e(TAG, "Could not store the Drive key", e)
            null
        } finally {
            bytes.fill(0)
            file.delete()
        }
    }
}
