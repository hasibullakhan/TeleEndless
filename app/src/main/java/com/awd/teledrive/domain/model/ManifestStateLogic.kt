package com.awd.teledrive.domain.model

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/**
 * Pure, unit-testable state merge, recovery, checksum verification, and auto-backup rotation rules
 * for [TeleDriveManifest]. Contains zero Android or TDLib dependencies.
 *
 * Key invariants enforced here:
 * 1. An empty/uninitialized manifest (updatedAt <= 0L) NEVER triggers legacy restores or overwrites
 *    real cloud state.
 * 2. When one or more valid v2 file manifests exist, stale legacy (stateVersion < 2) text manifests
 *    are ignored so an obsolete text message left in Saved Messages can never un-trash v2 items.
 * 3. Merging multiple manifests (v2 files, v2 text, backups, local) is deterministic, commutative,
 *    and idempotent — order of arrival cannot resurrect trashed items or drop marks.
 * 4. Backup manifests are merged read-only without ever running destructive legacyRestores.
 */
object ManifestStateLogic {

    const val AUTO_BACKUP_PREFIX = "#TELEDRIVE_MANIFEST_BACKUP_auto_"
    const val AUTO_BACKUP_INTERVAL_MS = 24L * 60 * 60 * 1000L
    const val AUTO_BACKUP_KEEP_COUNT = 3

    data class MergeCandidatesResult(
        val merged: TeleDriveManifest,
        val summary: ManifestVerificationSummary,
        val ignoredStaleLegacyTexts: Int,
        val recoveredFromBackups: Boolean
    )

    /** True when the manifest carries no real user state and no proven write timestamp. */
    fun isEmptyOrUnproven(m: TeleDriveManifest): Boolean =
        m.updatedAt <= 0L &&
            m.stateVersion < 2 &&
            m.virtualFolders.isEmpty() &&
            m.deletedFolderIds.isEmpty() &&
            m.trashedFileIds.isEmpty() &&
            m.trashedFolderIds.isEmpty() &&
            m.items.isEmpty() &&
            m.fileMappings.isEmpty() &&
            m.secureFolderChatIds.isEmpty() &&
            m.splitFileMasters.isEmpty() &&
            m.channelFolderColors.isEmpty() &&
            m.fileRenames.isEmpty()

    /** True when the manifest contains any meaningful cloud state worth backing up. */
    fun hasSubstantiveState(m: TeleDriveManifest): Boolean =
        m.virtualFolders.isNotEmpty() ||
            m.deletedFolderIds.isNotEmpty() ||
            m.trashedFileIds.isNotEmpty() ||
            m.trashedFolderIds.isNotEmpty() ||
            m.items.isNotEmpty() ||
            m.fileMappings.isNotEmpty() ||
            m.secureFolderChatIds.isNotEmpty() ||
            m.splitFileMasters.isNotEmpty() ||
            m.channelFolderColors.isNotEmpty() ||
            m.fileRenames.isNotEmpty()

    /**
     * Deterministic SHA-256 hex digest over all canonical Drive state fields (order-independent).
     * Streams directly through reusable UTF-8 buffers without copying `manifest.items` via
     * `compact()` or allocating per-entry `String`/`ByteArray` instances.
     */
    fun computeChecksum(manifest: TeleDriveManifest): String {
        val md = MessageDigest.getInstance("SHA-256")
        val encoder = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val outBuf = ByteBuffer.allocate(4096)
        val sb = StringBuilder(256)

        fun feedBuilder() {
            encoder.reset()
            val inBuf = CharBuffer.wrap(sb)
            while (true) {
                outBuf.clear()
                val res = encoder.encode(inBuf, outBuf, true)
                outBuf.flip()
                if (outBuf.hasRemaining()) {
                    md.update(outBuf.array(), 0, outBuf.limit())
                }
                if (!res.isOverflow) break
            }
            while (true) {
                outBuf.clear()
                val res = encoder.flush(outBuf)
                outBuf.flip()
                if (outBuf.hasRemaining()) {
                    md.update(outBuf.array(), 0, outBuf.limit())
                }
                if (!res.isOverflow) break
            }
            md.update(0.toByte())
            sb.setLength(0)
        }

        val itemsSource = if (manifest.stateVersion >= 2) {
            manifest.items
        } else {
            ItemMarksLogic.fromLegacyTrash(manifest.trashedFileIds, manifest.trashedFolderIds)
        }

        sb.append("v2")
        feedBuilder()

        if (manifest.virtualFolders.isNotEmpty()) {
            val sortedVfKeys = ArrayList(manifest.virtualFolders.keys).apply { sort() }
            for (id in sortedVfKeys) {
                val vf = manifest.virtualFolders.getValue(id)
                sb.append("vf:").append(id)
                    .append('|').append(vf.name)
                    .append('|').append(vf.parentId)
                    .append('|').append(vf.createdAt)
                    .append('|').append(vf.updatedAt)
                    .append('|').append(vf.isSecure)
                    .append('|').append(vf.colorHex.orEmpty())
                feedBuilder()
            }
        }
        if (manifest.deletedFolderIds.isNotEmpty()) {
            val sortedDelKeys = ArrayList(manifest.deletedFolderIds.keys).apply { sort() }
            for (id in sortedDelKeys) {
                sb.append("del:").append(id)
                    .append('|').append(manifest.deletedFolderIds.getValue(id))
                feedBuilder()
            }
        }
        if (itemsSource.isNotEmpty()) {
            val nonEmptyKeys = ArrayList<String>(itemsSource.size)
            itemsSource.forEach { (k, m) ->
                if (ItemMarksLogic.isNonEmpty(m)) nonEmptyKeys.add(k)
            }
            nonEmptyKeys.sort()
            for (k in nonEmptyKeys) {
                val m = itemsSource.getValue(k)
                sb.append("it:").append(k)
                    .append('|').append(m.tr)
                    .append('|').append(m.un)
                    .append('|').append(m.st)
                    .append('|').append(m.us)
                    .append('|').append(m.vf.orEmpty())
                    .append('|').append(m.vfAt)
                    .append('|').append(m.lg)
                    .append('|').append(m.pg)
                feedBuilder()
            }
        }
        if (manifest.fileMappings.isNotEmpty()) {
            val sortedFmKeys = ArrayList(manifest.fileMappings.keys).apply { sort() }
            for (k in sortedFmKeys) {
                sb.append("fm:").append(k)
                    .append('|').append(manifest.fileMappings.getValue(k))
                feedBuilder()
            }
        }
        if (manifest.secureFolderChatIds.isNotEmpty()) {
            val sortedSecIds = ArrayList(manifest.secureFolderChatIds).apply { sort() }
            for (id in sortedSecIds) {
                sb.append("sec:").append(id)
                feedBuilder()
            }
        }
        if (manifest.splitFileMasters.isNotEmpty()) {
            val sortedSpKeys = ArrayList(manifest.splitFileMasters.keys).apply { sort() }
            for (gid in sortedSpKeys) {
                val sp = manifest.splitFileMasters.getValue(gid)
                sb.append("sp:").append(gid)
                    .append('|').append(sp.originalName)
                    .append('|').append(sp.totalSize)
                    .append('|').append(sp.totalParts)
                    .append('|').append(sp.chatId)
                    .append('|').append(sp.virtualFolderId.orEmpty())
                feedBuilder()
            }
        }
        if (manifest.channelFolderColors.isNotEmpty()) {
            val sortedCcKeys = ArrayList(manifest.channelFolderColors.keys).apply { sort() }
            for (k in sortedCcKeys) {
                sb.append("cc:").append(k)
                    .append('|').append(manifest.channelFolderColors.getValue(k))
                feedBuilder()
            }
        }
        if (manifest.fileRenames.isNotEmpty()) {
            val sortedRnKeys = ArrayList(manifest.fileRenames.keys).apply { sort() }
            for (k in sortedRnKeys) {
                sb.append("rn:").append(k)
                    .append('|').append(manifest.fileRenames.getValue(k))
                feedBuilder()
            }
        }
        val digest = md.digest()
        val hexChars = "0123456789abcdef"
        val out = CharArray(16)
        for (i in 0 until 8) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    /** Returns true if manifest either has no stored checksum (older version) or matches its computed checksum. */
    fun verifyChecksum(manifest: TeleDriveManifest): Boolean {
        if (manifest.stateChecksum.isBlank()) return true
        return manifest.stateChecksum == computeChecksum(manifest)
    }

    /** Stamps the current canonical checksum onto the manifest before persisting to cloud/local. */
    fun withChecksum(manifest: TeleDriveManifest): TeleDriveManifest =
        manifest.copy(stateChecksum = computeChecksum(manifest))

    /** Builds a human-verifiable state summary for restore verification & diagnostics. */
    fun summarize(
        manifest: TeleDriveManifest,
        checksumVerified: Boolean = verifyChecksum(manifest),
        recoveredFromBackups: Boolean = false
    ): ManifestVerificationSummary {
        val items = if (manifest.stateVersion >= 2) {
            manifest.items
        } else {
            ItemMarksLogic.fromLegacyTrash(manifest.trashedFileIds, manifest.trashedFolderIds)
        }
        val activeFolders = manifest.virtualFolders.count { (id, vf) ->
            !vf.name.startsWith("Recovered_") &&
                manifest.deletedFolderIds[id]?.let { vf.createdAt <= it } != true
        }
        val trashedFolders = ItemMarksLogic.trashedFolders(items).size
        val trashedFiles = ItemMarksLogic.trashedFiles(items).size
        val starred = items.values.count { ItemMarksLogic.isStarred(it) }
        return ManifestVerificationSummary(
            folderCount = activeFolders,
            trashedFolderCount = trashedFolders,
            trashedFileCount = trashedFiles,
            starredCount = starred,
            fileMappingCount = manifest.fileMappings.size,
            checksum = manifest.stateChecksum.ifBlank { computeChecksum(manifest) },
            checksumVerified = checksumVerified,
            recoveredFromBackups = recoveredFromBackups
        )
    }

    /**
     * Pure CRDT merge of two manifests.
     *
     * When [allowLegacyRestore] is false (the default for recovery, backups, and unproven sources),
     * legacy manifests can only CONTRIBUTE trash marks and never un-trash items from a v2 manifest.
     */
    fun mergeTwo(
        base: TeleDriveManifest,
        other: TeleDriveManifest,
        savedMessagesChatId: Long = 0L,
        allowLegacyRestore: Boolean = false,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): TeleDriveManifest {
        val mergedDeletedIds = HashMap<String, Long>(base.deletedFolderIds.size + other.deletedFolderIds.size)
        mergedDeletedIds.putAll(base.deletedFolderIds)
        other.deletedFolderIds.forEach { (id, delTime) ->
            val existingDel = mergedDeletedIds[id] ?: 0L
            if (delTime > existingDel) mergedDeletedIds[id] = delTime
        }

        val mergedFolders = HashMap<String, VirtualFolder>(base.virtualFolders.size + other.virtualFolders.size)
        fun considerFolder(id: String, vf: VirtualFolder) {
            if (vf.name.startsWith("Recovered_")) {
                mergedDeletedIds[id] = maxOf(mergedDeletedIds[id] ?: 0L, nowSec)
                return
            }
            val deletedAt = mergedDeletedIds[id]
            if (deletedAt != null && vf.createdAt <= deletedAt) return
            val existing = mergedFolders[id]
            if (existing == null) {
                mergedFolders[id] = vf
            } else {
                val vfTime = maxOf(vf.updatedAt, vf.createdAt)
                val existingTime = maxOf(existing.updatedAt, existing.createdAt)
                when {
                    vfTime > existingTime -> mergedFolders[id] = vf
                    vfTime == existingTime -> {
                        // Deterministic tie-breaker so mergeTwo(a, b) == mergeTwo(b, a).
                        val pick = listOf(existing, vf).maxWith(
                            compareBy<VirtualFolder> { it.colorHex != null }
                                .thenBy { it.name }
                                .thenBy { it.parentId }
                        )
                        mergedFolders[id] = pick
                    }
                }
            }
        }
        base.virtualFolders.forEach(::considerFolder)
        other.virtualFolders.forEach(::considerFolder)
        mergedFolders.entries.removeIf { (id, folder) ->
            val deletedAt = mergedDeletedIds[id]
            folder.name.startsWith("Recovered_") || (deletedAt != null && folder.createdAt <= deletedAt)
        }

        val baseUpdatedMs = ItemMarksLogic.updatedAtToMs(base.updatedAt)
        val otherUpdatedMs = ItemMarksLogic.updatedAtToMs(other.updatedAt)
        val mergedMappings = mergeStringMapDeterministic(base.fileMappings, baseUpdatedMs, other.fileMappings, otherUpdatedMs)
        val mergedFolderMetaIds = mergeLongMapDeterministic(base.folderMetadataIds, baseUpdatedMs, other.folderMetadataIds, otherUpdatedMs)
        val mergedFileMetaIds = mergeLongMapDeterministic(base.fileMetadataIds, baseUpdatedMs, other.fileMetadataIds, otherUpdatedMs)
        val mergedChannelColors = mergeStringMapDeterministic(base.channelFolderColors, baseUpdatedMs, other.channelFolderColors, otherUpdatedMs)
        val mergedFileRenames = mergeStringMapDeterministic(
            normalizeZeroChatStringMap(base.fileRenames, savedMessagesChatId),
            baseUpdatedMs,
            normalizeZeroChatStringMap(other.fileRenames, savedMessagesChatId),
            otherUpdatedMs
        )

        val mergedSecureIds = HashSet<Long>(base.secureFolderChatIds.size + other.secureFolderChatIds.size).apply {
            addAll(base.secureFolderChatIds)
            addAll(other.secureFolderChatIds)
        }

        val mergedSplitMasters = HashMap<String, SplitFileMaster>(base.splitFileMasters.size + other.splitFileMasters.size)
        base.splitFileMasters.forEach { (k, v) -> mergedSplitMasters[k] = v }
        other.splitFileMasters.forEach { (k, v) ->
            val existing = mergedSplitMasters[k]
            if (existing == null || v.partMessageIds.size > existing.partMessageIds.size ||
                (v.partMessageIds.size == existing.partMessageIds.size && v.originalName > existing.originalName)
            ) {
                mergedSplitMasters[k] = v
            }
        }

        val baseIsLegacy = base.stateVersion < 2
        val otherIsLegacy = other.stateVersion < 2
        val baseUnproven = isEmptyOrUnproven(base)
        val otherUnproven = isEmptyOrUnproven(other)

        val mergedItems = ItemMarksLogic.compact(
            ItemMarksLogic.mergeManifestItems(
                baseItems = base.items,
                baseLegacy = baseIsLegacy,
                baseLegacyFiles = base.trashedFileIds,
                baseLegacyFolders = base.trashedFolderIds,
                baseUpdatedAtSec = base.updatedAt,
                otherItems = other.items,
                otherLegacy = otherIsLegacy,
                otherLegacyFiles = other.trashedFileIds,
                otherLegacyFolders = other.trashedFolderIds,
                otherUpdatedAtSec = other.updatedAt,
                savedMessagesChatId = savedMessagesChatId,
                allowBaseLegacyRestore = allowLegacyRestore && !baseUnproven,
                allowOtherLegacyRestore = allowLegacyRestore && !otherUnproven
            )
        )

        val mergedTrashedFiles = ItemMarksLogic.trashedFiles(mergedItems)
        val mergedTrashedFolders = ItemMarksLogic.trashedFolders(mergedItems)
        val resultStateVersion = if (base.stateVersion >= 2 || other.stateVersion >= 2 || mergedItems.isNotEmpty()) 2 else maxOf(base.stateVersion, other.stateVersion)

        val rawResult = TeleDriveManifest(
            version = maxOf(base.version, other.version),
            updatedAt = maxOf(base.updatedAt, other.updatedAt),
            virtualFolders = mergedFolders,
            fileMappings = mergedMappings,
            secureFolderChatIds = mergedSecureIds,
            splitFileMasters = mergedSplitMasters,
            folderMetadataIds = mergedFolderMetaIds,
            fileMetadataIds = mergedFileMetaIds,
            deletedFolderIds = mergedDeletedIds,
            trashedFileIds = mergedTrashedFiles,
            trashedFolderIds = mergedTrashedFolders,
            stateVersion = resultStateVersion,
            items = mergedItems,
            channelFolderColors = mergedChannelColors,
            fileRenames = mergedFileRenames,
            stateChecksum = ""
        )
        return withChecksum(rawResult)
    }

    /**
     * Merges all discovered cloud manifests (files, text messages, and read-only recovery backups)
     * with the local manifest.
     *
     * Rules:
     * - ALL decoded [fileManifests] are merged (never only the newest!).
     * - If any decoded v2 (`stateVersion >= 2`) file manifest is present, stale legacy
     *   (`stateVersion < 2`) text manifests are ignored so they can never un-trash items or inject
     *   stale deleted folders.
     * - [backupManifests] are merged read-only with `allowLegacyRestore = false` so they can
     *   restore lost trash/star/folder marks without ever un-trashing newer state.
     */
    fun mergeCloudCandidates(
        local: TeleDriveManifest,
        fileManifests: List<TeleDriveManifest>,
        textManifests: List<TeleDriveManifest>,
        backupManifests: List<TeleDriveManifest> = emptyList(),
        savedMessagesChatId: Long = 0L,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): MergeCandidatesResult {
        val hasV2File = fileManifests.any { it.stateVersion >= 2 }
        var ignoredStaleLegacyTexts = 0
        val effectiveTexts = textManifests.filter { tm ->
            if (hasV2File && tm.stateVersion < 2) {
                ignoredStaleLegacyTexts++
                false
            } else {
                true
            }
        }

        // Verify checksums of any incoming cloud manifests that carried one.
        val allIncoming = fileManifests + effectiveTexts + backupManifests
        val allChecksumsOk = allIncoming.all { verifyChecksum(it) }

        // Start from local (without letting an unproven/empty local manifest ever override cloud).
        var acc = if (isEmptyOrUnproven(local)) {
            TeleDriveManifest(updatedAt = 0L, stateVersion = 2)
        } else {
            local
        }

        // Merge all v2 primary manifests first (files + v2 texts) in deterministic order.
        val primaryCandidates = (fileManifests + effectiveTexts).sortedWith(
            compareByDescending<TeleDriveManifest> { it.stateVersion }
                .thenBy { it.updatedAt }
        )
        for (candidate in primaryCandidates) {
            acc = mergeTwo(
                base = acc,
                other = candidate,
                savedMessagesChatId = savedMessagesChatId,
                allowLegacyRestore = false,
                nowSec = nowSec
            )
        }

        // Merge recovery backups read-only (never un-trashing anything).
        val trashBeforeBackups = acc.trashedFileIds.size + acc.trashedFolderIds.size
        val foldersBeforeBackups = acc.virtualFolders.size + acc.deletedFolderIds.size
        for (backup in backupManifests.sortedBy { it.updatedAt }) {
            acc = mergeTwo(
                base = acc,
                other = backup,
                savedMessagesChatId = savedMessagesChatId,
                allowLegacyRestore = false,
                nowSec = nowSec
            )
        }
        val recoveredFromBackups = backupManifests.isNotEmpty() && (
            (acc.trashedFileIds.size + acc.trashedFolderIds.size) > trashBeforeBackups ||
                (acc.virtualFolders.size + acc.deletedFolderIds.size) > foldersBeforeBackups
            )

        val finalManifest = withChecksum(acc)
        val summary = summarize(
            manifest = finalManifest,
            checksumVerified = allChecksumsOk && verifyChecksum(finalManifest),
            recoveredFromBackups = recoveredFromBackups
        )
        return MergeCandidatesResult(
            merged = finalManifest,
            summary = summary,
            ignoredStaleLegacyTexts = ignoredStaleLegacyTexts,
            recoveredFromBackups = recoveredFromBackups
        )
    }

    /** True when enough time has passed and state changed since the last automatic rotating backup. */
    fun shouldRunAutoBackup(
        manifest: TeleDriveManifest,
        lastAutoBackupAtMs: Long,
        lastAutoBackupChecksum: String,
        nowMs: Long
    ): Boolean {
        if (!hasSubstantiveState(manifest)) return false
        val checksum = manifest.stateChecksum.ifBlank { computeChecksum(manifest) }
        if (lastAutoBackupChecksum == checksum && lastAutoBackupAtMs > 0L) return false
        return lastAutoBackupAtMs <= 0L || (nowMs - lastAutoBackupAtMs) >= AUTO_BACKUP_INTERVAL_MS
    }

    /** Returns older automatic backup message IDs to prune while always retaining the newest [keepCount]. */
    fun selectAutoBackupsToPrune(autoBackupMessageIds: List<Long>, keepCount: Int = AUTO_BACKUP_KEEP_COUNT): List<Long> {
        val distinctDesc = autoBackupMessageIds.distinct().sortedDescending()
        if (distinctDesc.size <= keepCount) return emptyList()
        return distinctDesc.drop(keepCount)
    }

    private fun normalizeZeroChatStringMap(map: Map<String, String>, savedMessagesChatId: Long): Map<String, String> {
        if (savedMessagesChatId == 0L || map.isEmpty()) return map
        if (map.keys.none { it.startsWith("0_") }) return map
        val out = HashMap<String, String>(map.size)
        map.forEach { (k, v) ->
            val targetKey = if (k.startsWith("0_")) "${savedMessagesChatId}_${k.removePrefix("0_")}" else k
            out[targetKey] = v
        }
        return out
    }

    private fun mergeStringMapDeterministic(
        a: Map<String, String>,
        aTimeMs: Long,
        b: Map<String, String>,
        bTimeMs: Long
    ): Map<String, String> {
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val out = HashMap<String, String>(a.size + b.size)
        out.putAll(a)
        b.forEach { (k, bv) ->
            val av = out[k]
            out[k] = when {
                av == null -> bv
                av == bv -> av
                bTimeMs > aTimeMs -> bv
                aTimeMs > bTimeMs -> av
                else -> maxOf(av, bv) // deterministic tie-break for commutativity
            }
        }
        return out
    }

    private fun mergeLongMapDeterministic(
        a: Map<String, Long>,
        aTimeMs: Long,
        b: Map<String, Long>,
        bTimeMs: Long
    ): Map<String, Long> {
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val out = HashMap<String, Long>(a.size + b.size)
        out.putAll(a)
        b.forEach { (k, bv) ->
            val av = out[k]
            out[k] = when {
                av == null -> bv
                av == bv -> av
                bTimeMs > aTimeMs -> bv
                aTimeMs > bTimeMs -> av
                else -> maxOf(av, bv)
            }
        }
        return out
    }
}
