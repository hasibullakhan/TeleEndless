package com.awd.teledrive.data.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.awd.teledrive.domain.model.TeleDriveManifest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * Atomic file-backed persistence for [TeleDriveManifest] (A-04 / C-03).
 *
 * Replaces storing multi-megabyte manifest JSON inside Android `SharedPreferences` XML
 * (which forced full XML re-serialization and main-thread `QueuedWork.waitToFinish()` stalls/OOMs
 * on every delete/mark mutation).
 *
 * Durability guarantees:
 * 1. Writes to `<slot>.json.tmp`, calls `fd.sync()`, backs up previous valid file to `.bak`,
 *    and atomically renames `.tmp` -> `.json`.
 * 2. One-time lossless migration from legacy `SharedPreferences("teledrive_manifest_<slot>")`
 *    key `manifest_json`: only clears `manifest_json` from `SharedPreferences` AFTER the atomic
 *    file write is verified readable on disk.
 * 3. Automatic fallback read: tries `.json` -> `.bak` -> legacy `SharedPreferences` `manifest_json`.
 */
class ManifestFileStore(
    private val baseDir: File,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
) {
    constructor(context: Context, json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }) : this(
        File(context.noBackupFilesDir, "drive_manifests"),
        json
    )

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

    /** Atomically writes [manifest] to disk with `fd.sync()` and `.bak` rotation. */
    fun save(slot: String, manifest: TeleDriveManifest): Boolean {
        synchronized(slotLock(slot)) {
            return writeAtomicLocked(slot, manifest)
        }
    }

    /** Deletes persisted manifest files for [slot] (e.g., on account reset/logout). */
    fun delete(slot: String) {
        synchronized(slotLock(slot)) {
            runCatching { manifestFile(slot).delete() }
            runCatching { backupFile(slot).delete() }
            runCatching { File(baseDir, "manifest_${safeSlotName(slot)}.json.tmp").delete() }
        }
    }

    private fun writeAtomicLocked(slot: String, manifest: TeleDriveManifest): Boolean {
        return try {
            baseDir.mkdirs()
            val encoded = json.encodeToString(manifest)
            val bytes = encoded.toByteArray(Charsets.UTF_8)
            val target = manifestFile(slot)
            val bak = backupFile(slot)
            val tmp = File(baseDir, "${target.name}.tmp")

            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }

            // Preserve previous valid primary as single .bak before replacing.
            if (target.isFile && target.length() > 0L) {
                runCatching {
                    val bakTmp = File(baseDir, "${bak.name}.tmp")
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
            target.isFile && target.length() == bytes.size.toLong()
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "Atomic manifest save failed for slot=$slot: ${e.message}") }
            false
        }
    }

    private fun readAndDecode(file: File): TeleDriveManifest? {
        if (!file.isFile || file.length() <= 0L) return null
        return try {
            decode(file.readText(Charsets.UTF_8))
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
        const val LEGACY_MANIFEST_KEY = "manifest_json"
        private const val LEGACY_ZERO_PRUNED_KEY = "legacy_zero_keys_pruned_v1"
        private val slotLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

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
