package com.awd.teledrive.vault

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Markers of Vault messages in Saved Messages. They are the only readable part of a Vault
 * message; names, folders and sizes are inside the encrypted text after the marker.
 */
object VaultTag {
    /** Caption of an encrypted file: FILE_PREFIX + sealed file info. */
    const val FILE_PREFIX = "TNVF1:"
    /** Text of a folder message: FOLDER_PREFIX + sealed folder info. */
    const val FOLDER_PREFIX = "TNVD1:"
    /** Caption of the 2nd, 3rd ... part of a file too big for one Telegram message: PART_PREFIX + sealed part info. */
    const val PART_PREFIX = "TNVP1:"
    /** Caption of the key file. Search for this word to find the key on a new phone. */
    const val KEY_MARKER = "TNVKEY1"

    const val KEY_FILE_NAME = "TeleEndless-Vault-Key.tnvkey"

    /** Telegram caption limit for normal accounts. */
    const val MAX_CAPTION = 1024

    fun isVaultText(text: String?): Boolean =
        text != null && (text.startsWith(FILE_PREFIX) || text.startsWith(FOLDER_PREFIX) || text.startsWith(PART_PREFIX) || text.startsWith(KEY_MARKER))

    fun keyCaption(vaultIdHex: String): String =
        "$KEY_MARKER TeleEndless Vault key. Do not delete this message. id:$vaultIdHex"

    const val FILE_AAD = "tnv-file-meta"
    const val FOLDER_AAD = "tnv-folder-meta"
    const val PART_AAD = "tnv-part-meta"
    const val INDEX_AAD = "tnv-index"
}

@Serializable
data class VaultFileMeta(
    @SerialName("i") val id: String,
    @SerialName("n") val name: String,
    @SerialName("m") val mime: String = "",
    @SerialName("s") val size: Long = 0,
    @SerialName("f") val folder: String = "0",
    @SerialName("c") val created: Long = 0,
    @SerialName("t") val trashedAt: Long = 0,
    /** Number of Telegram messages the encrypted file is split into (files over 2 GB). */
    @SerialName("pc") val partCount: Int = 1
)

/** The 2nd, 3rd ... part of a split file: which file, which part, how many parts. */
@Serializable
data class VaultPartMeta(
    @SerialName("i") val fileId: String,
    @SerialName("x") val index: Int,
    @SerialName("n") val count: Int
)

@Serializable
data class VaultFolderMeta(
    @SerialName("i") val id: String,
    @SerialName("n") val name: String,
    @SerialName("p") val parent: String = "0",
    @SerialName("c") val created: Long = 0,
    @SerialName("t") val trashedAt: Long = 0
)

/** One thing in the Vault: a folder or a file, with the Telegram message that holds it. */
@Serializable
sealed class VaultEntry {
    abstract val messageId: Long
    abstract val id: String
    abstract val name: String
    abstract val parentId: String
    abstract val created: Long
    abstract val trashedAt: Long
    val isTrashed: Boolean get() = trashedAt > 0L

    @Serializable
    @SerialName("folder")
    data class Folder(
        override val messageId: Long,
        override val id: String,
        override val name: String,
        override val parentId: String = "0",
        override val created: Long = 0,
        override val trashedAt: Long = 0
    ) : VaultEntry()

    @Serializable
    @SerialName("file")
    data class File(
        override val messageId: Long,
        override val id: String,
        override val name: String,
        val mime: String = "",
        val size: Long = 0,
        val folder: String = "0",
        override val created: Long = 0,
        override val trashedAt: Long = 0,
        /** Split file (over 2 GB): number of parts; [messageId] is part 1. */
        val partCount: Int = 1,
        /** Message ids of parts 2, 3 ... in order (empty for a normal file). */
        val partIds: List<Long> = emptyList()
    ) : VaultEntry() {
        override val parentId: String get() = folder

        /** Every Telegram message of this file, in part order. */
        val allMessageIds: List<Long> get() = listOf(messageId) + partIds
        val partsComplete: Boolean get() = partCount <= 1 || partIds.size == partCount - 1

        val isImage: Boolean get() = mime.startsWith("image/")
        val isVideo: Boolean get() = mime.startsWith("video/")
        val isAudio: Boolean get() = mime.startsWith("audio/")
        val isPdf: Boolean get() = mime == "application/pdf"
        val isText: Boolean get() = mime.startsWith("text/")
        fun isApk(): Boolean = mime.equals("application/vnd.android.package-archive", ignoreCase = true) || name.endsWith(".apk", ignoreCase = true)
    }
}

internal val VaultJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
    classDiscriminator = "k"
}

/** Everything the Vault knows locally, saved encrypted so the Vault opens instantly and offline. */
@Serializable
data class VaultIndexSnapshot(
    @SerialName("e") val entries: List<VaultEntry> = emptyList(),
    @SerialName("t") val savedAt: Long = 0
)

object VaultMeta {
    /** UTF-8 bytes allowed for a name, so one sealed caption always fits in 1024 characters. */
    const val MAX_NAME_BYTES = 150

    fun cleanName(raw: String): String {
        val trimmed = raw.replace(Regex("[\\u0000-\\u001F/\\\\]"), "_").trim().ifEmpty { "file" }
        if (trimmed.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) return trimmed
        val dot = trimmed.lastIndexOf('.')
        val ext = if (dot > 0 && trimmed.length - dot <= 10) trimmed.substring(dot) else ""
        val base = if (ext.isEmpty()) trimmed else trimmed.substring(0, dot)
        val keep = StringBuilder()
        var bytes = ext.toByteArray(Charsets.UTF_8).size
        for (ch in base) {
            val b = ch.toString().toByteArray(Charsets.UTF_8).size
            if (bytes + b > MAX_NAME_BYTES) break
            keep.append(ch)
            bytes += b
        }
        return keep.toString() + ext
    }

    fun sealFile(metaKey: ByteArray, meta: VaultFileMeta): String =
        VaultTag.FILE_PREFIX + VaultCrypto.sealText(metaKey, VaultJson.encodeToString(VaultFileMeta.serializer(), meta), VaultTag.FILE_AAD)

    fun openFile(metaKey: ByteArray, caption: String): VaultFileMeta? = try {
        if (!caption.startsWith(VaultTag.FILE_PREFIX)) null
        else VaultJson.decodeFromString(
            VaultFileMeta.serializer(),
            VaultCrypto.openText(metaKey, caption.removePrefix(VaultTag.FILE_PREFIX).trim(), VaultTag.FILE_AAD)
        )
    } catch (_: Exception) {
        null
    }

    fun sealPart(metaKey: ByteArray, meta: VaultPartMeta): String =
        VaultTag.PART_PREFIX + VaultCrypto.sealText(metaKey, VaultJson.encodeToString(VaultPartMeta.serializer(), meta), VaultTag.PART_AAD)

    fun openPart(metaKey: ByteArray, caption: String): VaultPartMeta? = try {
        if (!caption.startsWith(VaultTag.PART_PREFIX)) null
        else VaultJson.decodeFromString(
            VaultPartMeta.serializer(),
            VaultCrypto.openText(metaKey, caption.removePrefix(VaultTag.PART_PREFIX).trim(), VaultTag.PART_AAD)
        )
    } catch (_: Exception) {
        null
    }

    fun sealFolder(metaKey: ByteArray, meta: VaultFolderMeta): String =
        VaultTag.FOLDER_PREFIX + VaultCrypto.sealText(metaKey, VaultJson.encodeToString(VaultFolderMeta.serializer(), meta), VaultTag.FOLDER_AAD)

    fun openFolder(metaKey: ByteArray, text: String): VaultFolderMeta? = try {
        if (!text.startsWith(VaultTag.FOLDER_PREFIX)) null
        else VaultJson.decodeFromString(
            VaultFolderMeta.serializer(),
            VaultCrypto.openText(metaKey, text.removePrefix(VaultTag.FOLDER_PREFIX).trim(), VaultTag.FOLDER_AAD)
        )
    } catch (_: Exception) {
        null
    }

    fun newId(): String = Hex.encode(VaultCrypto.randomBytes(8))
}
