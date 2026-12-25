package com.awd.teledrive.data.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.awd.teledrive.domain.model.TeleDriveManifest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Atomic file-backed persistence for [TeleDriveManifest] (A-04 / C-03).
 *
 * Replaces storing multi-megabyte manifest JSON inside Android `SharedPreferences` XML
 * (which forced full XML re-serialization and main-thread `QueuedWork.waitToFinish()` stalls/OOMs
 * on every delete/mark mutation).
 *
 * Durability guarantees:
 * 1. Streams JSON directly into a unique `<slot>.json.<id>.tmp` via `encodeToStream` (never
 *    holding a full UTF-16 String + UTF-8 ByteArray copy simultaneously on the 256 MB heap),
 *    calls `fd.sync()`, verifies non-zero length, rotates previous valid file to `.bak`,
 *    and atomically renames `.tmp` -> `.json`.
 * 2. Monotonic per-slot sequence guard ([saveIfLatest]) prevents stale or overlapping snapshots
 *    from overwriting a newer manifest on disk.
 * 3. One-time lossless migration from legacy `SharedPreferences("teledrive_manifest_<slot>")`
 *    key `manifest_json`: only clears `manifest_json` from `SharedPreferences` AFTER the atomic
 *    file write is verified readable on disk.
 * 4. Automatic fallback read: tries `.json` -> `.bak` -> legacy `SharedPreferences` `manifest_json`.
 */
@OptIn(ExperimentalSerializationApi::class)
class ManifestFileStore(
    private val baseDir: File,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
) {
    constructor(context: Context, json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }) : this(
        File(context.noBackupFilesDir, "drive_manifests"),
        json
    )

    private val lastWrittenSeqBySlot = ConcurrentHashMap<String, Long>()
    private val tempCounter = AtomicLong(0L)
    private val encodeCounter = AtomicLong(0L)
    private val lastBytesWritten = AtomicLong(0L)

    /** Diagnostic counter of actual streaming disk encodes performed by this store. */
    val totalDiskEncodes: Long
        get() = encodeCounter.get()

    /** Byte size of the most recent successful manifest write. */
    val lastWrittenByteCount: Long
        get() = lastBytesWritten.get()

    data class LoadResult(
        val manifest: TeleDriveManifest?,
        val source: Source,
        val migratedFromPrefs: Boolean = false
    ) {
        enum class Source { FILE, BACKUP, LEGACY_PREFS, NONE }
    }

    private fun slotLock(slot: String): Any =
        slotLocks.computeIfAbsent(safeSlotName(slot)) { Any() }

    fun manifestFile(slot: String): File {
        baseDir.mkdirs()
        return File(baseDir, "manifest_${safeSlotName(slot)}.json")
    }

    fun backupFile(slot: String): File {
        baseDir.mkdirs()
        return File(baseDir, "manifest_${safeSlotName(slot)}.json.bak")
    }

    /**
     * Loads the manifest for [slot]. If no atomic file exists yet (upgrade from 3.17.10 or
     * 3.18.0-beta.1), performs a one-time lossless migration from [legacyPrefs] `manifest_json`.
     */
    fun loadOrMigrate(slot: String, legacyPrefs: SharedPreferences?): LoadResult {
        synchronized(slotLock(slot)) {
            val primary = manifestFile(slot)
            val backup = backupFile(slot)

            readAndDecode(primary)?.let { decoded ->
                // Clean up leftover legacy key if a previous run migrated the file before clearing prefs.
                if (legacyPrefs?.contains(LEGACY_MANIFEST_KEY) == true) {
                    runCatching { legacyPrefs.edit().remove(LEGACY_MANIFEST_KEY).apply() }
                }
                return LoadResult(decoded, LoadResult.Source.FILE)
            }

            readAndDecode(backup)?.let { decoded ->
                // Restore primary from backup atomically.
                runCatching { writeAtomicLocked(slot, decoded) }
                return LoadResult(decoded, LoadResult.Source.BACKUP)
            }

            val legacyRaw = legacyPrefs?.getString(LEGACY_MANIFEST_KEY, null)
            if (!legacyRaw.isNullOrBlank()) {
                val decoded = decode(legacyRaw)
                if (decoded != null) {
                    val persisted = writeAtomicLocked(slot, decoded)
                    val verified = persisted && readAndDecode(primary) != null
                    if (verified) {
                        runCatching { legacyPrefs.edit().remove(LEGACY_MANIFEST_KEY).apply() }
                    }
                    return LoadResult(decoded, LoadResult.Source.LEGACY_PREFS, migratedFromPrefs = verified)
                }
            }
            return LoadResult(null, LoadResult.Source.NONE)
        }
    }

    /** Atomically writes [manifest] to disk with streaming encode, `fd.sync()`, and `.bak` rotation. */
    fun save(slot: String, manifest: TeleDriveManifest): Boolean {
        synchronized(slotLock(slot)) {
            return writeAtomicLocked(slot, manifest)
        }
    }

    /**
     * Monotonically-guarded atomic save: skips the write if a snapshot with sequence >= [seq]
     * has already been persisted for [slot], preventing out-of-order stale snapshots from
     * overwriting newer delete state.
     */
    fun saveIfLatest(slot: String, seq: Long, manifest: TeleDriveManifest): Boolean {
        val key = safeSlotName(slot)
        synchronized(slotLock(slot)) {
            val prevSeq = lastWrittenSeqBySlot[key] ?: 0L
            if (seq <= prevSeq) return false
            val ok = writeAtomicLocked(slot, manifest)
            if (ok) {
                lastWrittenSeqBySlot[key] = seq
            }
            return ok
        }
    }

    /** Deletes persisted manifest files for [slot] (e.g., on account reset/logout). */
    fun delete(slot: String) {
        val safe = safeSlotName(slot)
        synchronized(slotLock(slot)) {
            lastWrittenSeqBySlot.remove(safe)
            runCatching { manifestFile(slot).delete() }
            runCatching { backupFile(slot).delete() }
            runCatching {
                val prefix = "manifest_${safe}.json"
                baseDir.listFiles()?.forEach { f ->
                    if (f.name.startsWith(prefix) && f.name.endsWith(".tmp")) {
                        runCatching { f.delete() }
                    }
                }
            }
        }
    }

    private fun writeAtomicLocked(slot: String, manifest: TeleDriveManifest): Boolean {
        var tmp: File? = null
        return try {
            baseDir.mkdirs()
            val target = manifestFile(slot)
            val bak = backupFile(slot)
            val writeId = tempCounter.incrementAndGet()
            tmp = File(baseDir, "${target.name}.$writeId.tmp")

            FileOutputStream(tmp).use { out ->
                val bos = BufferedOutputStream(out, STREAM_BUFFER_BYTES)
                json.encodeToStream(manifest, bos)
                bos.flush()
                out.flush()
                runCatching { out.fd.sync() }
            }
            encodeCounter.incrementAndGet()

            val expectedLength = tmp.length()
            if (!tmp.isFile || expectedLength <= 0L) {
                runCatching { tmp.delete() }
                return false
            }

            // Preserve previous valid primary as single .bak before replacing.
            if (target.isFile && target.length() > 0L) {
                runCatching {
                    val bakTmp = File(baseDir, "${bak.name}.$writeId.tmp")
                    target.copyTo(bakTmp, overwrite = true)
                    if (!bakTmp.renameTo(bak)) {
                        bak.delete()
                        if (!bakTmp.renameTo(bak)) {
                            bakTmp.copyTo(bak, overwrite = true)
                            bakTmp.delete()
                        }
                    }
                }
            }

            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }
            val verified = target.isFile && target.length() == expectedLength
            if (verified) {
                lastBytesWritten.set(expectedLength)
            }
            verified
        } catch (e: Exception) {
            runCatching { tmp?.delete() }
            runCatching { Log.e(TAG, "Atomic manifest save failed for slot=$slot: ${e.message}") }
            false
        }
    }

    private fun readAndDecode(file: File): TeleDriveManifest? {
        if (!file.isFile || file.length() <= 0L) return null
        return try {
            BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { bis ->
                json.decodeFromStream<TeleDriveManifest>(bis)
            }
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Failed to read manifest file ${file.name}: ${e.message}") }
            null
        }
    }

    private fun decode(raw: String): TeleDriveManifest? {
        return try {
            json.decodeFromString<TeleDriveManifest>(raw)
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Failed to decode manifest JSON: ${e.message}") }
            null
        }
    }

    companion object {
        private const val TAG = "ManifestFileStore"
        private const val STREAM_BUFFER_BYTES = 16 * 1024
        const val LEGACY_MANIFEST_KEY = "manifest_json"
        private const val LEGACY_ZERO_PRUNED_KEY = "legacy_zero_keys_pruned_v1"
        private val slotLocks = ConcurrentHashMap<String, Any>()

        fun safeSlotName(slot: String): String {
            val cleaned = slot.ifBlank { "default" }.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            return cleaned.ifBlank { "default" }
        }

        /**
         * Safely prunes legacy `_0_<msgId>` keys from `manifestPrefs` (C-03) when a real
         * [savedMessagesChatId] is known: migrates any unique `_0_<msgId>` entry to the canonical
         * `<savedMessagesChatId>_<msgId>` key before removing the legacy `_0_` duplicate so no
         * rename / virtual-folder / original-time override is ever lost.
         *
         * Returns the number of legacy `_0_` keys pruned.
         */
        fun pruneLegacyZeroKeys(prefs: SharedPreferences, savedMessagesChatId: Long): Int {
            if (savedMessagesChatId == 0L) return 0
            val all = runCatching { prefs.all }.getOrNull() ?: return 0
            if (all.isEmpty()) return 0

            val prefixes = listOf("file_rename_", "file_vf_", "file_otime_")
            val editor = prefs.edit()
            var pruned = 0
            for ((key, value) in all) {
                val prefix = prefixes.firstOrNull { key.startsWith("${it}0_") } ?: continue
                val msgPart = key.removePrefix("${prefix}0_")
                if (msgPart.isBlank()) continue
                val canonicalKey = "${prefix}${savedMessagesChatId}_$msgPart"
                if (!all.containsKey(canonicalKey)) {
                    when (value) {
                        is String -> editor.putString(canonicalKey, value)
                        is Long -> editor.putLong(canonicalKey, value)
                    }
                }
                editor.remove(key)
                pruned++
            }
            if (pruned > 0 || !prefs.getBoolean(LEGACY_ZERO_PRUNED_KEY, false)) {
                editor.putBoolean(LEGACY_ZERO_PRUNED_KEY, true)
                editor.apply()
            }
            return pruned
        }
    }
}
