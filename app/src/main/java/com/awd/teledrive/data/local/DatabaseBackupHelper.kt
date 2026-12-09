package com.awd.teledrive.data.local

import java.io.File
import java.io.RandomAccessFile

/**
 * Pure pre-open SQLite guard (#15):
 * Inspects an existing database file before Room opens it. If the file header is corrupted or its
 * SQLite `user_version` is outside the versions with real migrations (e.g. a downgrade or a
 * pre-migration legacy file), it backs up the file once to `<name>.bak` (overwriting any older
 * backup so backups never pile up) and deletes the incompatible database + WAL/SHM/journal files
 * so Room creates a clean database without silently wiping unbacked-up data.
 */
object DatabaseBackupHelper {
    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    private const val HEADER_MIN_BYTES = 100
    private const val USER_VERSION_OFFSET = 60L

    enum class InspectionResult {
        MISSING_OR_EMPTY,
        SUPPORTED,
        CORRUPT_HEADER,
        UNSUPPORTED_VERSION
    }

    fun inspect(dbFile: File, supportedVersions: IntRange): InspectionResult {
        if (!dbFile.exists() || dbFile.length() == 0L) return InspectionResult.MISSING_OR_EMPTY
        if (dbFile.length() < HEADER_MIN_BYTES) return InspectionResult.CORRUPT_HEADER
        return try {
            RandomAccessFile(dbFile, "r").use { raf ->
                val header = ByteArray(SQLITE_MAGIC.size)
                raf.readFully(header)
                if (!header.contentEquals(SQLITE_MAGIC)) {
                    return InspectionResult.CORRUPT_HEADER
                }
                raf.seek(USER_VERSION_OFFSET)
                val userVersion = raf.readInt() // big-endian 4-byte signed int per SQLite spec
                if (userVersion in supportedVersions) {
                    InspectionResult.SUPPORTED
                } else {
                    InspectionResult.UNSUPPORTED_VERSION
                }
            }
        } catch (_: Exception) {
            InspectionResult.CORRUPT_HEADER
        }
    }

    /**
     * Checks [dbFile] before Room opens it.
     * Returns `true` if the file was incompatible/corrupt and was backed up to `<name>.bak` and reset.
     */
    fun prepareBeforeOpen(dbFile: File, supportedVersions: IntRange): Boolean {
        val result = inspect(dbFile, supportedVersions)
        if (result == InspectionResult.MISSING_OR_EMPTY || result == InspectionResult.SUPPORTED) {
            return false
        }
        val backupFile = File(dbFile.parentFile, "${dbFile.name}.bak")
        runCatching {
            dbFile.copyTo(backupFile, overwrite = true)
        }
        runCatching { dbFile.delete() }
        runCatching { File("${dbFile.absolutePath}-wal").delete() }
        runCatching { File("${dbFile.absolutePath}-shm").delete() }
        runCatching { File("${dbFile.absolutePath}-journal").delete() }
        return true
    }
}
