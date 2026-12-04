package com.awd.teledrive.vault

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptography of the Vault. Pure JVM (no Android classes), so it is covered by unit tests.
 *
 * Layers:
 *  - The vault key: 32 random bytes made once. It is never stored in clear anywhere.
 *  - The key blob ([KeyBlob]): the vault key locked twice, once by the password and once by the
 *    recovery code. Either one opens it.
 *  - Sub keys: independent keys for files, names (metadata), the local index and thumbnails.
 *  - Files: chunked AES-256-GCM with a fresh key per file, so a huge file never reuses a nonce and
 *    a cut-off file is detected.
 */
object VaultCrypto {
    private val random = SecureRandom()

    const val KEY_LENGTH = 32
    const val NONCE_LENGTH = 12
    const val TAG_BITS = 128
    const val TAG_BYTES = 16

    /** Plain bytes per encrypted file chunk. */
    const val CHUNK_SIZE = 1 shl 20

    private const val FILE_MAGIC = "TNVF"
    private const val FILE_VERSION = 1
    private const val FILE_SALT_LENGTH = 16
    private const val FILE_HEADER_LENGTH = 4 + 1 + FILE_SALT_LENGTH + 4

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun newVaultKey(): ByteArray = randomBytes(KEY_LENGTH)

    fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** Independent key for one purpose, derived from the vault key. */
    fun subKey(vaultKey: ByteArray, label: String): ByteArray = hmac(vaultKey, ("tnv/" + label + "/v1").toByteArray(Charsets.UTF_8))

    // ---- small sealed blobs (names, index, thumbnails) -------------------------------------

    /** nonce(12) + ciphertext + tag. */
    fun seal(key: ByteArray, plain: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        val nonce = randomBytes(NONCE_LENGTH)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return nonce + cipher.doFinal(plain)
    }

    /** Opens [seal] output. Throws [GeneralSecurityException] when the key or data is wrong. */
    fun open(key: ByteArray, sealed: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        if (sealed.size < NONCE_LENGTH + TAG_BYTES) throw GeneralSecurityException("Sealed data too short")
        val nonce = sealed.copyOfRange(0, NONCE_LENGTH)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(sealed, NONCE_LENGTH, sealed.size - NONCE_LENGTH)
    }

    fun sealText(key: ByteArray, text: String, aad: String): String =
        Base64Url.encode(seal(key, text.toByteArray(Charsets.UTF_8), aad.toByteArray(Charsets.UTF_8)))

    fun openText(key: ByteArray, encoded: String, aad: String): String =
        String(open(key, Base64Url.decode(encoded), aad.toByteArray(Charsets.UTF_8)), Charsets.UTF_8)

    // ---- files -------------------------------------------------------------------------------

    /** Encrypted size of a plain file of [plainLength] bytes. */
    fun encryptedLength(plainLength: Long): Long {
        val chunks = if (plainLength == 0L) 1L else (plainLength + CHUNK_SIZE - 1) / CHUNK_SIZE
        return FILE_HEADER_LENGTH + plainLength + chunks * TAG_BYTES
    }

    private fun fileKey(fileKey: ByteArray, salt: ByteArray): ByteArray =
        hmac(fileKey, "tnv/file-instance".toByteArray(Charsets.UTF_8) + salt)

    private fun chunkNonce(index: Long): ByteArray =
        ByteBuffer.allocate(NONCE_LENGTH).putInt(0).putLong(index).array()

    private fun readFully(input: InputStream, buf: ByteArray, wanted: Int): Int {
        var off = 0
        while (off < wanted) {
            val n = input.read(buf, off, wanted - off)
            if (n < 0) break
            off += n
        }
        return off
    }

    /**
     * Encrypts [input] to [output]. Every chunk is authenticated, and the last chunk is flagged, so
     * a truncated copy fails to decrypt. [onBytes] gets the number of plain bytes done so far.
     */
    fun encryptStream(fileKey: ByteArray, input: InputStream, output: OutputStream, onBytes: (Long) -> Unit = {}) {
        val salt = randomBytes(FILE_SALT_LENGTH)
        val key = SecretKeySpec(fileKey(fileKey, salt), "AES")
        output.write(
            ByteBuffer.allocate(FILE_HEADER_LENGTH)
                .put(FILE_MAGIC.toByteArray(Charsets.US_ASCII))
                .put(FILE_VERSION.toByte())
                .put(salt)
                .putInt(CHUNK_SIZE)
                .array()
        )
        var current = ByteArray(CHUNK_SIZE)
        var next = ByteArray(CHUNK_SIZE)
        var currentLen = readFully(input, current, CHUNK_SIZE)
        var index = 0L
        var done = 0L
        while (true) {
            val nextLen = if (currentLen == CHUNK_SIZE) readFully(input, next, CHUNK_SIZE) else 0
            val last = nextLen == 0
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, chunkNonce(index)))
            cipher.updateAAD(byteArrayOf(if (last) 1 else 0))
            output.write(cipher.doFinal(current, 0, currentLen))
            done += currentLen
            onBytes(done)
            if (last) break
            val swap = current
            current = next
            next = swap
            currentLen = nextLen
            index++
        }
        output.flush()
    }

    /**
     * Decrypts what [encryptStream] wrote. Throws [GeneralSecurityException] for a wrong key or a
     * damaged / cut-off file, [IOException] for a file that is not a vault file at all.
     */
    fun decryptStream(fileKey: ByteArray, input: InputStream, output: OutputStream, onBytes: (Long) -> Unit = {}) {
        val header = ByteArray(FILE_HEADER_LENGTH)
        if (readFully(input, header, FILE_HEADER_LENGTH) != FILE_HEADER_LENGTH) throw EOFException("Vault file too short")
        val buf = ByteBuffer.wrap(header)
        val magic = ByteArray(4).also { buf.get(it) }
        if (String(magic, Charsets.US_ASCII) != FILE_MAGIC) throw IOException("Not a vault file")
        val version = buf.get().toInt()
        if (version != FILE_VERSION) throw IOException("Unsupported vault file version $version")
        val salt = ByteArray(FILE_SALT_LENGTH).also { buf.get(it) }
        val chunkSize = buf.int
        if (chunkSize < 1024 || chunkSize > (64 shl 20)) throw IOException("Bad chunk size")
        val key = SecretKeySpec(fileKey(fileKey, salt), "AES")

        val encChunk = chunkSize + TAG_BYTES
        var current = ByteArray(encChunk)
        var next = ByteArray(encChunk)
        var currentLen = readFully(input, current, encChunk)
        if (currentLen < TAG_BYTES) throw GeneralSecurityException("Vault file is cut off")
        var index = 0L
        var done = 0L
        while (true) {
            val nextLen = if (currentLen == encChunk) readFully(input, next, encChunk) else 0
            val last = nextLen == 0
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, chunkNonce(index)))
            cipher.updateAAD(byteArrayOf(if (last) 1 else 0))
            val plain = cipher.doFinal(current, 0, currentLen)
            output.write(plain)
            done += plain.size
            onBytes(done)
            if (last) break
            if (nextLen < TAG_BYTES) throw GeneralSecurityException("Vault file is cut off")
            val swap = current
            current = next
            next = swap
            currentLen = nextLen
            index++
        }
        output.flush()
    }
}

/** URL-safe Base64 without padding (java.util.Base64 needs Android 8, the app supports Android 7). */
object Base64Url {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val REVERSE = IntArray(128) { -1 }.also { table -> ALPHABET.forEachIndexed { i, c -> table[c.code] = i } }

    fun encode(data: ByteArray): String {
        val sb = StringBuilder((data.size * 4 + 2) / 3)
        var i = 0
        while (i + 2 < data.size) {
            val n = ((data[i].toInt() and 0xFF) shl 16) or ((data[i + 1].toInt() and 0xFF) shl 8) or (data[i + 2].toInt() and 0xFF)
            sb.append(ALPHABET[(n shr 18) and 63]).append(ALPHABET[(n shr 12) and 63])
                .append(ALPHABET[(n shr 6) and 63]).append(ALPHABET[n and 63])
            i += 3
        }
        when (data.size - i) {
            1 -> {
                val n = (data[i].toInt() and 0xFF) shl 16
                sb.append(ALPHABET[(n shr 18) and 63]).append(ALPHABET[(n shr 12) and 63])
            }
            2 -> {
                val n = ((data[i].toInt() and 0xFF) shl 16) or ((data[i + 1].toInt() and 0xFF) shl 8)
                sb.append(ALPHABET[(n shr 18) and 63]).append(ALPHABET[(n shr 12) and 63]).append(ALPHABET[(n shr 6) and 63])
            }
        }
        return sb.toString()
    }

    fun decode(text: String): ByteArray {
        val clean = text.trim().trimEnd('=')
        val out = java.io.ByteArrayOutputStream(clean.length * 3 / 4)
        var acc = 0
        var bits = 0
        for (c in clean) {
            val v = if (c.code < 128) REVERSE[c.code] else -1
            if (v < 0) throw IllegalArgumentException("Bad base64 character")
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}

object Hex {
    private const val DIGITS = "0123456789abcdef"
    fun encode(data: ByteArray): String {
        val sb = StringBuilder(data.size * 2)
        for (b in data) sb.append(DIGITS[(b.toInt() shr 4) and 15]).append(DIGITS[b.toInt() and 15])
        return sb.toString()
    }
}
