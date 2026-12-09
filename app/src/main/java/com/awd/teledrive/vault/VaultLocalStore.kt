package com.awd.teledrive.vault

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    private val _usageVersion = MutableStateFlow(0L)
    /** Changes whenever the stored cloud usage of a vault changed. */
    val usageVersion: StateFlow<Long> = _usageVersion.asStateFlow()

    /** Bytes and number of Vault files in the cloud (trash included), from the last saved list. */
    fun usage(slot: String): Pair<Long, Int> {
        val p = prefs(slot)
        return p.getLong("usage_bytes", 0L) to p.getInt("usage_count", 0)
    }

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
        _usageVersion.value = _usageVersion.value + 1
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
        // Only totals (for Cloud usage); names and folders stay encrypted.
        val files = entries.filterIsInstance<VaultEntry.File>()
        prefs(slot).edit()
            .putLong("usage_bytes", files.sumOf { it.size.coerceAtLeast(0L) })
            .putInt("usage_count", files.size)
            .apply()
        _usageVersion.value = _usageVersion.value + 1
    }

    // ---- thumbnails --------------------------------------------------------------------------

    /** ".t2": sharp preview (since 3.9.4). ".t": the older, small preview, replaced when the file is next shown. */
    private fun thumbFile(slot: String, id: String, sharp: Boolean = true) =
        File(File(dir(slot), "thumbs").also { it.mkdirs() }, if (sharp) "$id.t2" else "$id.t")

    fun hasThumb(slot: String, id: String) = thumbFile(slot, id).isFile || thumbFile(slot, id, sharp = false).isFile

    fun writeThumb(slot: String, keys: VaultKeys, id: String, jpeg: ByteArray) {
        try {
            atomicWrite(thumbFile(slot, id), VaultCrypto.seal(keys.thumbKey, jpeg, id.toByteArray()))
            thumbFile(slot, id, sharp = false).delete()
        } catch (_: Exception) {
        }
    }

    /** The stored preview and whether it is the sharp kind, or null when there is none. */
    fun readThumbWithKind(slot: String, keys: VaultKeys, id: String): Pair<ByteArray, Boolean>? {
        for (sharp in listOf(true, false)) {
            val f = thumbFile(slot, id, sharp)
            if (!f.isFile) continue
            val bytes = try {
                VaultCrypto.open(keys.thumbKey, f.readBytes(), id.toByteArray())
            } catch (_: Exception) {
                null
            }
            if (bytes != null) return bytes to sharp
        }
        return null
    }

    fun readThumb(slot: String, keys: VaultKeys, id: String): ByteArray? = readThumbWithKind(slot, keys, id)?.first

    fun deleteThumb(slot: String, id: String) {
        thumbFile(slot, id).delete()
        thumbFile(slot, id, sharp = false).delete()
    }

    // ---- unlock attempts ---------------------------------------------------------------------

    fun failedAttempts(slot: String): Int = prefs(slot).getInt("failed_attempts", 0)

    fun remainingLockoutMs(
        slot: String,
        nowWall: Long = System.currentTimeMillis(),
        nowElapsed: Long = android.os.SystemClock.elapsedRealtime()
    ): Long {
        val p = prefs(slot)
        val monoAt = p.getLong("locked_at_elapsed", -1L)
        val monoUntil = p.getLong("locked_until_elapsed", 0L)
        if (monoAt >= 0L && monoUntil > monoAt && nowElapsed >= monoAt) {
            return (monoUntil - nowElapsed).coerceAtLeast(0L)
        }
        val wallUntil = p.getLong("locked_until", 0L)
        return (wallUntil - nowWall).coerceIn(0L, 3600_000L)
    }

    fun lockedUntil(slot: String): Long {
        val rem = remainingLockoutMs(slot)
        return if (rem > 0L) System.currentTimeMillis() + rem else 0L
    }

    fun recordFailure(
        slot: String,
        now: Long = System.currentTimeMillis(),
        nowElapsed: Long = android.os.SystemClock.elapsedRealtime()
    ): Int {
        val n = failedAttempts(slot) + 1
        val lockMs = VaultPolicy.lockoutMs(n)
        prefs(slot).edit()
            .putInt("failed_attempts", n)
            .putLong("locked_until", now + lockMs)
            .putLong("locked_at_elapsed", nowElapsed)
            .putLong("locked_until_elapsed", nowElapsed + lockMs)
            .apply()
        return n
    }

    fun resetFailures(slot: String) {
        prefs(slot).edit()
            .remove("failed_attempts")
            .remove("locked_until")
            .remove("locked_at_elapsed")
            .remove("locked_until_elapsed")
            .apply()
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
