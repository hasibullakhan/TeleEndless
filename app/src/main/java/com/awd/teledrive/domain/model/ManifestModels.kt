package com.awd.teledrive.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class VirtualFolder(
    val id: String,
    val name: String,
    val parentId: String = "0",
    val createdAt: Long = System.currentTimeMillis() / 1000,
    val type: String = "virtual_folder",
    val isSecure: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis() / 1000,
    val colorHex: String? = null
)

@Serializable
data class FileMetadata(
    val messageId: Long,
    val fileName: String,
    val virtualFolderId: String? = "0",
    val isEncrypted: Boolean = false,
    val originalTimestamp: Long = 0L
)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class SplitFileMaster(
    val groupId: String,
    val originalName: String,
    val totalSize: Long,
    val mimeType: String,
    val totalParts: Int,
    val virtualFolderId: String? = "0",
    val isEncrypted: Boolean = false,
    val partMessageIds: List<Long> = emptyList(),
    val metadataMessageId: Long = 0L,
    val originalTimestamp: Long = 0L,
    /** Chat that holds the parts (0 = not recorded, files from before 3.14.3). */
    val chatId: Long = 0L,
    /** Optional lowercase hex SHA-256 of the full plaintext file (additive; empty for legacy splits). */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val sha256: String = ""
)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class TeleDriveManifest(
    val version: Int = 1,
    /** 0L means empty/uninitialized (never outranks a real cloud manifest). */
    val updatedAt: Long = 0L,
    val virtualFolders: Map<String, VirtualFolder> = emptyMap(),
    val fileMappings: Map<String, String> = emptyMap(),
    val secureFolderChatIds: Set<Long> = emptySet(),
    val splitFileMasters: Map<String, SplitFileMaster> = emptyMap(),
    val folderMetadataIds: Map<String, Long> = emptyMap(),
    val fileMetadataIds: Map<String, Long> = emptyMap(),
    val deletedFolderIds: Map<String, Long> = emptyMap(),
    val trashedFileIds: Map<String, Long> = emptyMap(),
    val trashedFolderIds: Map<String, Long> = emptyMap(),
    /** 2 = written by a version that keeps [items] (trash, stars, file places with times). */
    val stateVersion: Int = 0,
    val items: Map<String, ItemMarks> = emptyMap(),
    /** Channel folder colors keyed by channel chatId string (migrated from local-only prefs). */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val channelFolderColors: Map<String, String> = emptyMap(),
    /** Cloud-backed file renames keyed by "<chatId>_<messageId>" (survives reinstall even if caption edit fails). */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val fileRenames: Map<String, String> = emptyMap(),
    /** Deterministic SHA-256 integrity checksum of canonical state for restore verification. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val stateChecksum: String = ""
)

data class ManifestVerificationSummary(
    val folderCount: Int,
    val trashedFolderCount: Int,
    val trashedFileCount: Int,
    val starredCount: Int,
    val fileMappingCount: Int,
    val checksum: String,
    val checksumVerified: Boolean,
    val recoveredFromBackups: Boolean = false
) {
    val totalTrashedCount: Int get() = trashedFolderCount + trashedFileCount
}

sealed interface DriveRestoreStatus {
    data object Idle : DriveRestoreStatus
    data object Syncing : DriveRestoreStatus
    data class Retrying(val attempt: Int, val nextRetrySec: Int) : DriveRestoreStatus
    data class Verified(val summary: ManifestVerificationSummary, val restoredOnFreshInstall: Boolean) : DriveRestoreStatus
}

@Serializable
data class CloudBackup(
    val messageId: Long,
    val date: Long,
    val folderCount: Int
)

@Serializable
data class MoveCopyDestination(
    val label: String,
    val isRoot: Boolean = false,
    val isVirtual: Boolean = false,
    val targetChatId: Long = 0L,
    val targetVirtualId: String = "0"
)

/**
 * What the user did to one item, with the time of each change (milliseconds). Two copies are merged
 * field by field (the later change wins), so the result is the same on every phone, whatever the
 * order in which phones and reinstalls read and write it.
 *
 * Drive keys: "f:<chatId>_<messageId>" file, "v:<virtualId>" virtual folder, "c:<chatId>" channel folder.
 * Gallery keys: "<sha256>:<length>".
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class ItemMarks(
    /** Put in the trash at. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val tr: Long = 0L,
    /** Taken out of the trash (restored, or "back up again") at. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val un: Long = 0L,
    /** Starred (Drive) / added to favourites (Gallery) at. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val st: Long = 0L,
    /** Star / favourite removed at. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val us: Long = 0L,
    /** Drive file: its virtual folder ("0" = top level of its chat). */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val vf: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val vfAt: Long = 0L,
    /** Trash entry taken over from an older app version: shown in the trash, never deleted automatically. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val lg: Boolean = false,
    /** Gallery: deleted for good (all cloud copies) at. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val pg: Long = 0L
)
