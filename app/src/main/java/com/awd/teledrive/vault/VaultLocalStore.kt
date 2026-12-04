package com.awd.teledrive.vault

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Vault's files on this phone, per Telegram account. Everything is in the app's private
 * "no backup" folder, so Android's cloud backup never copies it.
 *  - key.blob: copy of the key file (safe: it needs the password or recovery code)
 *  - index.enc: the file list, encrypted with the vault key
 *  - thumbs/: small previews, each encrypted with the vault key
 */
@Singleton
class VaultLocalStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private fun clean(slot: String) = slot.ifBlank { "default" }

    fun dir(slot: String): File {
        val name = if (clean(slot) == "default") "vault" else "vault_${clean(slot)}"
        return File(context.noBackupFilesDir, name).also { it.mkdirs() }
    }

    fun prefs(slot: String): SharedPreferences {
        val name = if (clean(slot) == "default") "teledrive_vault" else "teledrive_vault_${clean(slot)}"
        return context.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw java.io.IOException("Could not save ${target.name}")
            }
        }
    }

    // ---- key blob ----------------------------------------------------------------------------

    fun readBlob(slot: String): ByteArray? = File(dir(slot), "key.blob").takeIf { it.isFile }?.readBytes()

    fun writeBlob(slot: String, bytes: ByteArray) = atomicWrite(File(dir(slot), "key.blob"), bytes)

    fun deleteAll(slot: String) {
        dir(slot).deleteRecursively()
        prefs(slot).edit().clear().apply()
    }

    // ---- index -------------------------------------------------------------------------------

    fun readIndex(slot: String, keys: VaultKeys): List<VaultEntry>? {
        val file = File(dir(slot), "index.enc")
        if (!file.isFile) return null
        return try {
            val plain = VaultCrypto.open(keys.indexKey, file.readBytes(), VaultTag.INDEX_AAD.toByteArray())
            VaultJson.decodeFromString(VaultIndexSnapshot.serializer(), String(plain, Charsets.UTF_8)).entries
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun writeIndex(slot: String, keys: VaultKeys, entries: List<VaultEntry>) {
        try {
            val json = VaultJson.encodeToString(VaultIndexSnapshot.serializer(), VaultIndexSnapshot(entries, System.currentTimeMillis()))
            atomicWrite(File(dir(slot), "index.enc"), VaultCrypto.seal(keys.indexKey, json.toByteArray(Charsets.UTF_8), VaultTag.INDEX_AAD.toByteArray()))
        } catch (_: Exception) {
        }
    }

    // ---- thumbnails --------------------------------------------------------------------------

    private fun thumbFile(slot: String, id: String) = File(File(dir(slot), "thumbs").also { it.mkdirs() }, "$id.t")

    fun hasThumb(slot: String, id: String) = thumbFile(slot, id).isFile

    fun writeThumb(slot: String, keys: VaultKeys, id: String, jpeg: ByteArray) {
        try {
            atomicWrite(thumbFile(slot, id), VaultCrypto.seal(keys.thumbKey, jpeg, id.toByteArray()))
        } catch (_: Exception) {
        }
    }

    fun readThumb(slot: String, keys: VaultKeys, id: String): ByteArray? {
        val f = thumbFile(slot, id)
        if (!f.isFile) return null
        return try {
            VaultCrypto.open(keys.thumbKey, f.readBytes(), id.toByteArray())
        } catch (_: Exception) {
            null
        }
    }

    fun deleteThumb(slot: String, id: String) {
        thumbFile(slot, id).delete()
    }

    // ---- unlock attempts ---------------------------------------------------------------------

    fun failedAttempts(slot: String): Int = prefs(slot).getInt("failed_attempts", 0)

    fun lockedUntil(slot: String): Long = prefs(slot).getLong("locked_until", 0L)

    fun recordFailure(slot: String, now: Long = System.currentTimeMillis()): Int {
        val n = failedAttempts(slot) + 1
        prefs(slot).edit()
            .putInt("failed_attempts", n)
            .putLong("locked_until", now + VaultPolicy.lockoutMs(n))
            .apply()
        return n
    }

    fun resetFailures(slot: String) {
        prefs(slot).edit().remove("failed_attempts").remove("locked_until").apply()
    }
}

/** When the wrong-password delay starts and how long it is. Pure, so it is tested. */
object VaultPolicy {
    /** Wrong attempts in a row before a delay starts. */
    const val FREE_ATTEMPTS = 4
    /** Every this many wrong attempts, the intruder camera takes a picture. */
    const val INTRUDER_EVERY = 3
    const val TRASH_DAYS = 30

    fun lockoutMs(failedInARow: Int): Long {
        if (failedInARow <= FREE_ATTEMPTS) return 0L
        val steps = failedInARow - FREE_ATTEMPTS
        val seconds = 30L shl minOf(steps - 1, 10)
        return minOf(seconds, 3600L) * 1000L
    }

    fun shouldCaptureIntruder(failedInARow: Int): Boolean = failedInARow > 0 && failedInARow % INTRUDER_EVERY == 0
}
