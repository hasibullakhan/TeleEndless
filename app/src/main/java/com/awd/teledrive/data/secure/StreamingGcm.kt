package com.awd.teledrive.data.secure

import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-GCM (96-bit IV, 128-bit tag) that streams: the same bytes as `AES/GCM/NoPadding`, but no
 * buffering of the whole message. Android's GCM cipher keeps the entire input in memory until
 * doFinal, so a 1-2 GB Drive file could not be encrypted or decrypted without running out of memory.
 *
 * Built from AES-CTR (a streaming cipher on every provider) plus GHASH computed here. Decryption
 * output is NOT authenticated until [finish] / [verify] succeeds: callers write it to a temporary
 * file and only keep it after the tag matched.
 *
 * Limit: the 32-bit GCM block counter must not wrap (about 64 GB per message); [MAX_MESSAGE_BYTES].
 */
class StreamingGcm(key: SecretKeySpec, iv: ByteArray, aad: ByteArray, private val encrypt: Boolean) {
    private val ghash: Ghash
    private val tagMask: ByteArray
    private val ctr: Cipher
    private val aadLength = aad.size.toLong()
    private var dataLength = 0L

    init {
        require(iv.size == 12) { "GCM IV must be 12 bytes" }
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, key)
        val h = ecb.doFinal(ByteArray(16))
        val j0 = ByteArray(16).also { iv.copyInto(it); it[15] = 1 }
        tagMask = ecb.doFinal(j0)
        val firstCounter = j0.copyOf().also { it[15] = 2 }
        ctr = Cipher.getInstance("AES/CTR/NoPadding")
        ctr.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(firstCounter))
        ghash = Ghash(h)
        ghash.update(aad, 0, aad.size)
        ghash.padToBlock()
    }

    /** Encrypts or decrypts [len] bytes of [input]; returns the output (may be shorter if the provider holds bytes back). */
    fun update(input: ByteArray, off: Int, len: Int): ByteArray {
        if (len <= 0) return EMPTY
        dataLength += len
        if (dataLength > MAX_MESSAGE_BYTES) throw IllegalStateException("Message too long for GCM")
        if (!encrypt) ghash.update(input, off, len)
        val out = ctr.update(input, off, len) ?: EMPTY
        if (encrypt) ghash.update(out, 0, out.size)
        return out
    }

    /** Remaining output of the stream cipher (normally empty) and, when encrypting, it is part of the ciphertext. */
    fun finalOutput(): ByteArray {
        val out = ctr.doFinal() ?: EMPTY
        if (encrypt) ghash.update(out, 0, out.size)
        return out
    }

    /** The 16-byte tag over everything passed so far. Call after [finalOutput]. */
    fun tag(): ByteArray {
        ghash.padToBlock()
        val lengths = ByteArray(16)
        putLong(lengths, 0, aadLength * 8)
        putLong(lengths, 8, dataLength * 8)
        ghash.update(lengths, 0, 16)
        val s = ghash.digest()
        for (i in 0 until 16) s[i] = (s[i].toInt() xor tagMask[i].toInt()).toByte()
        return s
    }

    /** Decryption: throws [AEADBadTagException] when [expected] is not the tag. */
    fun verify(expected: ByteArray) {
        val actual = tag()
        if (expected.size != 16 || !MessageDigest.isEqual(actual, expected)) {
            throw AEADBadTagException("Tag mismatch")
        }
    }

    /** GHASH with 8-bit tables (16 x 256 entries, 64 KB per key). */
    private class Ghash(h: ByteArray) {
        private val tableHi = LongArray(16 * 256)
        private val tableLo = LongArray(16 * 256)
        private var zHi = 0L
        private var zLo = 0L
        private val partial = ByteArray(16)
        private var partialLength = 0

        init {
            // p[k] = H * x^k for k = 0..127 (bit k counted from the most significant bit of byte 0).
            val pHi = LongArray(128)
            val pLo = LongArray(128)
            var vHi = getLong(h, 0)
            var vLo = getLong(h, 8)
            for (k in 0 until 128) {
                pHi[k] = vHi; pLo[k] = vLo
                val lsb = vLo and 1L
                vLo = (vLo ushr 1) or (vHi shl 63)
                vHi = vHi ushr 1
                if (lsb != 0L) vHi = vHi xor R
            }
            for (pos in 0 until 16) {
                val base = pos * 256
                for (b in 1 until 256) {
                    // Lowest set bit of b (0x01) is bit 7 of the byte, counted from the MSB.
                    val low = Integer.numberOfTrailingZeros(b)
                    val rest = b and (b - 1)
                    val k = pos * 8 + (7 - low)
                    tableHi[base + b] = tableHi[base + rest] xor pHi[k]
                    tableLo[base + b] = tableLo[base + rest] xor pLo[k]
                }
            }
        }

        fun update(data: ByteArray, off: Int, len: Int) {
            var i = off
            val end = off + len
            if (partialLength > 0) {
                while (partialLength < 16 && i < end) partial[partialLength++] = data[i++]
                if (partialLength == 16) { block(partial, 0); partialLength = 0 }
            }
            while (end - i >= 16) { block(data, i); i += 16 }
            while (i < end) partial[partialLength++] = data[i++]
        }

        /** Zero-pads a half-filled block (GCM pads AAD and ciphertext separately). */
        fun padToBlock() {
            if (partialLength == 0) return
            partial.fill(0, partialLength, 16)
            block(partial, 0)
            partialLength = 0
        }

        fun digest(): ByteArray {
            val out = ByteArray(16)
            putLong(out, 0, zHi)
            putLong(out, 8, zLo)
            return out
        }

        private fun block(data: ByteArray, off: Int) {
            val xHi = zHi xor getLong(data, off)
            val xLo = zLo xor getLong(data, off + 8)
            var hi = 0L
            var lo = 0L
            for (pos in 0 until 8) {
                val idx = pos * 256 + ((xHi ushr (56 - pos * 8)).toInt() and 0xff)
                hi = hi xor tableHi[idx]; lo = lo xor tableLo[idx]
            }
            for (pos in 0 until 8) {
                val idx = (pos + 8) * 256 + ((xLo ushr (56 - pos * 8)).toInt() and 0xff)
                hi = hi xor tableHi[idx]; lo = lo xor tableLo[idx]
            }
            zHi = hi
            zLo = lo
        }
    }

    companion object {
        /** (2^32 - 2) blocks of 16 bytes: the GCM counter limit for one message. */
        const val MAX_MESSAGE_BYTES = (0xFFFFFFFFL - 1L) * 16L
        private const val R = -0x1f00000000000000L // 0xE1 followed by zeros
        private val EMPTY = ByteArray(0)

        private fun getLong(b: ByteArray, off: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xff)
            return v
        }

        private fun putLong(b: ByteArray, off: Int, v: Long) {
            for (i in 0 until 8) b[off + i] = (v ushr (56 - i * 8)).toByte()
        }
    }
}
