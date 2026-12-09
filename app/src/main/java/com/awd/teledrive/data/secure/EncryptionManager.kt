package com.awd.teledrive.data.secure

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * AES-256-GCM file encryption with a password-derived key.
 *
 * File formats:
 *  - v3 (Drive since 3.12.0): MAGIC(8) | 3 | iterations(4) | keyId(8) | salt(16) | iv(12) | ciphertext+tag
 *    Encrypted with the account's own random Drive key. keyId tells which key opens the file, so the
 *    reader never has to guess. Older app versions cannot open v3 files.
 *  - v2: MAGIC(8) | version(1) | iterations(4, big endian) | salt(16) | iv(12) | ciphertext+tag
 *    The header is authenticated as GCM associated data, so the iteration count cannot be tampered with.
 *  - legacy (v1, still readable): salt(16) | iv(12) | ciphertext+tag, derived with 10,000 PBKDF2 iterations.
 *
 * Old encrypted files keep working: the reader detects the format from the magic bytes.
 */
@Singleton
class EncryptionManager @Inject constructor() {
    private val TAG_LENGTH_BYTE = 16
    private val BUFFER_SIZE = 256 * 1024
    private val IV_LENGTH_BYTE = 12
    private val SALT_LENGTH_BYTE = 16
    private val KEY_LENGTH_BIT = 256

    private val LEGACY_ITERATION_COUNT = 10_000
    private val CURRENT_ITERATION_COUNT = 250_000
    private val MAX_ACCEPTED_ITERATIONS = 2_000_000

    private val MAGIC = byteArrayOf('T'.code.toByte(), 'N'.code.toByte(), 'E'.code.toByte(), 'S'.code.toByte(),
        'T'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'C'.code.toByte())
    private val FORMAT_VERSION: Byte = 2
    private val KEYED_FORMAT_VERSION: Byte = 3
    private val HEADER_FIXED_LENGTH = 8 + 1 + 4
    private val KEY_ID_LENGTH = 8
    /** The Drive key is 32 random bytes, so slow key stretching adds nothing. */
    private val KEYED_ITERATION_COUNT = 1_000

    /** Raised when a v3 file names a key that none of the given passwords has. */
    class KeyNotFoundException(val keyId: ByteArray) : Exception("The key for this encrypted file is not on this phone")

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_LENGTH_BIT)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    suspend fun encryptFile(inputFile: File, outputFile: File, password: String, onProgress: (Float) -> Unit = {}) {
        val header = ByteBuffer.allocate(HEADER_FIXED_LENGTH)
            .put(MAGIC)
            .put(FORMAT_VERSION)
            .putInt(CURRENT_ITERATION_COUNT)
            .array()
        writeEncrypted(inputFile, outputFile, password, header, CURRENT_ITERATION_COUNT, onProgress)
    }

    /** Writes a v3 file for the Drive key [keyPassword]; the header carries [keyIdOf] it. */
    suspend fun encryptFileWithKey(inputFile: File, outputFile: File, keyPassword: String, onProgress: (Float) -> Unit = {}) {
        val header = ByteBuffer.allocate(HEADER_FIXED_LENGTH + KEY_ID_LENGTH)
            .put(MAGIC)
            .put(KEYED_FORMAT_VERSION)
            .putInt(KEYED_ITERATION_COUNT)
            .put(keyIdOf(keyPassword))
            .array()
        writeEncrypted(inputFile, outputFile, keyPassword, header, KEYED_ITERATION_COUNT, onProgress)
    }

    /** 8 bytes that name a key without revealing it. */
    fun keyIdOf(keyPassword: String): ByteArray {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update("TeleNest drive key id".toByteArray(Charsets.UTF_8))
        digest.update(0)
        return digest.digest(keyPassword.toByteArray(Charsets.UTF_8)).copyOf(KEY_ID_LENGTH)
    }

    /** The key id of a v3 file, or null for older formats (or unreadable files). */
    fun readKeyId(file: File): ByteArray? = try {
        FileInputStream(file).use { fis ->
            val head = readFully(fis, HEADER_FIXED_LENGTH + KEY_ID_LENGTH) ?: return null
            if (!head.copyOf(8).contentEquals(MAGIC) || head[8] != KEYED_FORMAT_VERSION) return null
            head.copyOfRange(HEADER_FIXED_LENGTH, HEADER_FIXED_LENGTH + KEY_ID_LENGTH)
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Decrypts with whichever of [passwords] opens the file. A v3 file names its key, so only that
     * password is used ([KeyNotFoundException] when it is not in the list). Older files are tried
     * with each password in order (a wrong one fails the GCM tag check and leaves no output).
     */
    suspend fun decryptFileWithAny(encryptedFile: File, outputFile: File, passwords: List<String>, onProgress: (Float) -> Unit = {}) {
        val candidates = passwords.filter { it.isNotEmpty() }.distinct()
        val keyId = readKeyId(encryptedFile)
        if (keyId != null) {
            val match = candidates.firstOrNull { keyIdOf(it).contentEquals(keyId) } ?: throw KeyNotFoundException(keyId)
            decryptFile(encryptedFile, outputFile, match, onProgress)
            return
        }
        var last: Exception? = null
        for (password in candidates) {
            try {
                decryptFile(encryptedFile, outputFile, password, onProgress)
                return
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: Exception("No password to open this file")
    }

    private suspend fun writeEncrypted(
        inputFile: File,
        outputFile: File,
        password: String,
        header: ByteArray,
        iterations: Int,
        onProgress: (Float) -> Unit
    ) {
        val random = SecureRandom()
        val salt = ByteArray(SALT_LENGTH_BYTE).also { random.nextBytes(it) }
        val iv = ByteArray(IV_LENGTH_BYTE).also { random.nextBytes(it) }

        val key = deriveKey(password, salt, iterations)
        // Streaming GCM: the same bytes as AES/GCM/NoPadding without keeping the file in memory.
        val gcm = StreamingGcm(key, iv, header, encrypt = true)

        val totalSize = inputFile.length()
        var processedBytes = 0L
        var lastReportedProgress = -1f

        FileOutputStream(outputFile).use { fos ->
            fos.write(header)
            fos.write(salt)
            fos.write(iv)

            inputFile.inputStream().use { fis ->
                val buffer = ByteArray(BUFFER_SIZE)
                var bytesRead = fis.read(buffer)
                while (bytesRead != -1) {
                    fos.write(gcm.update(buffer, 0, bytesRead))
                    processedBytes += bytesRead

                    if (totalSize > 0) {
                        val currentProgress = processedBytes.toFloat() / totalSize.toFloat()
                        // Only callback every 2% to reduce overhead during fast processing
                        if (currentProgress - lastReportedProgress >= 0.02f || currentProgress >= 1f) {
                            onProgress(currentProgress)
                            lastReportedProgress = currentProgress
                            kotlinx.coroutines.yield()
                        }
                    }
                    bytesRead = fis.read(buffer)
                }
            }
            fos.write(gcm.finalOutput())
            fos.write(gcm.tag())
        }
    }

    suspend fun decryptFile(encryptedFile: File, outputFile: File, password: String, onProgress: (Float) -> Unit = {}) {
        var processedBytes = 0L
        var lastReportedProgress = -1f

        FileInputStream(encryptedFile).use { fis ->
            val firstBlock = readFully(fis, 8) ?: throw Exception("Invalid encrypted file")

            val salt: ByteArray
            val iterations: Int
            var header: ByteArray? = null
            var headerBytes = 0

            if (firstBlock.contentEquals(MAGIC)) {
                val rest = readFully(fis, 1 + 4) ?: throw Exception("Invalid encrypted file header")
                val buf = ByteBuffer.wrap(rest)
                val version = buf.get()
                if (version != FORMAT_VERSION && version != KEYED_FORMAT_VERSION) throw Exception("Unsupported encrypted file version: $version")
                iterations = buf.int
                if (iterations < 1 || iterations > MAX_ACCEPTED_ITERATIONS) {
                    throw Exception("Invalid key derivation settings in encrypted file")
                }
                if (version == KEYED_FORMAT_VERSION) {
                    val keyId = readFully(fis, KEY_ID_LENGTH) ?: throw Exception("Invalid encrypted file header")
                    header = firstBlock + rest + keyId
                    headerBytes = HEADER_FIXED_LENGTH + KEY_ID_LENGTH
                } else {
                    header = firstBlock + rest
                    headerBytes = HEADER_FIXED_LENGTH
                }
                salt = readFully(fis, SALT_LENGTH_BYTE) ?: throw Exception("Invalid salt in encrypted file")
            } else {
                // Legacy format: the 8 bytes we read are the first half of the salt.
                val secondHalf = readFully(fis, SALT_LENGTH_BYTE - 8) ?: throw Exception("Invalid salt in encrypted file")
                salt = firstBlock + secondHalf
                iterations = LEGACY_ITERATION_COUNT
            }

            val iv = readFully(fis, IV_LENGTH_BYTE) ?: throw Exception("Invalid IV in encrypted file")

            val cipherTextLength = encryptedFile.length() - headerBytes - SALT_LENGTH_BYTE - IV_LENGTH_BYTE - TAG_LENGTH_BYTE
            if (cipherTextLength < 0) throw Exception("Invalid encrypted file")
            val totalSize = cipherTextLength

            val key = deriveKey(password, salt, iterations)
            // Streaming GCM: plaintext goes to a temporary file and is kept only when the tag matches.
            val gcm = StreamingGcm(key, iv, header ?: ByteArray(0), encrypt = false)

            val temporary = File.createTempFile("decrypt_", ".tmp", outputFile.absoluteFile.parentFile)
            try {
                FileOutputStream(temporary).use { fos ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var remaining = cipherTextLength
                    while (remaining > 0) {
                        val want = minOf(buffer.size.toLong(), remaining).toInt()
                        val bytesRead = fis.read(buffer, 0, want)
                        if (bytesRead < 0) throw Exception("Encrypted file is cut short")
                        fos.write(gcm.update(buffer, 0, bytesRead))
                        remaining -= bytesRead
                        processedBytes += bytesRead

                        if (totalSize > 0) {
                            val currentProgress = processedBytes.toFloat() / totalSize.toFloat()
                            if (currentProgress - lastReportedProgress >= 0.02f || currentProgress >= 1f) {
                                onProgress(currentProgress)
                                lastReportedProgress = currentProgress
                                kotlinx.coroutines.yield()
                            }
                        }
                    }
                    fos.write(gcm.finalOutput())
                    val tag = readFully(fis, TAG_LENGTH_BYTE) ?: throw Exception("Encrypted file is cut short")
                    gcm.verify(tag)
                }
                // Same-directory rename replaces the destination only after tag verification succeeds.
                if (!temporary.renameTo(outputFile)) throw java.io.IOException("Could not save decrypted file")
                onProgress(1f)
            } finally {
                temporary.delete()
            }
        }
    }

    /** Reads exactly [length] bytes, or returns null if the stream ends first. */
    private fun readFully(input: InputStream, length: Int): ByteArray? {
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(out, offset, length - offset)
            if (n < 0) return null
            offset += n
        }
        return out
    }
}
