package com.awd.teledrive.data.secure

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class StreamingGcmTest {
    private val random = Random(42)

    private fun bytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

    private fun jce(key: SecretKeySpec, iv: ByteArray, aad: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        c.updateAAD(aad)
        return c.doFinal(data)
    }

    /** Ciphertext followed by the tag, fed in uneven pieces. */
    private fun streamEncrypt(key: SecretKeySpec, iv: ByteArray, aad: ByteArray, data: ByteArray, chunk: Int): ByteArray {
        val gcm = StreamingGcm(key, iv, aad, encrypt = true)
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < data.size) {
            val n = minOf(chunk, data.size - i)
            out.write(gcm.update(data, i, n))
            i += n
        }
        out.write(gcm.finalOutput())
        out.write(gcm.tag())
        return out.toByteArray()
    }

    private fun streamDecrypt(key: SecretKeySpec, iv: ByteArray, aad: ByteArray, sealed: ByteArray, chunk: Int): ByteArray {
        val ctLen = sealed.size - 16
        val gcm = StreamingGcm(key, iv, aad, encrypt = false)
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < ctLen) {
            val n = minOf(chunk, ctLen - i)
            out.write(gcm.update(sealed, i, n))
            i += n
        }
        out.write(gcm.finalOutput())
        gcm.verify(sealed.copyOfRange(ctLen, sealed.size))
        return out.toByteArray()
    }

    @Test
    fun sameBytesAsJce_manySizes() {
        val sizes = listOf(0, 1, 15, 16, 17, 31, 32, 33, 255, 1000, 65535, 65536, 65537, 3 * 1024 * 1024 + 5)
        val aads = listOf(0, 13, 21, 16, 40)
        for (size in sizes) for (aadSize in aads) {
            val key = SecretKeySpec(bytes(32), "AES")
            val iv = bytes(12)
            val aad = bytes(aadSize)
            val data = bytes(size)
            val expected = jce(key, iv, aad, data)
            for (chunk in listOf(7, 4096, 65536)) {
                val actual = streamEncrypt(key, iv, aad, data, chunk)
                assertArrayEquals("size=$size aad=$aadSize chunk=$chunk", expected, actual)
                assertArrayEquals(data, streamDecrypt(key, iv, aad, expected, chunk))
            }
        }
    }

    @Test
    fun counterStartsRightWithHighIvBytes() {
        val key = SecretKeySpec(bytes(32), "AES")
        val iv = ByteArray(12) { 0xFF.toByte() }
        val data = bytes(5000)
        assertArrayEquals(jce(key, iv, ByteArray(0), data), streamEncrypt(key, iv, ByteArray(0), data, 333))
    }

    @Test
    fun tamperedCipherTextFails() {
        val key = SecretKeySpec(bytes(32), "AES")
        val iv = bytes(12)
        val sealed = jce(key, iv, byteArrayOf(1, 2, 3), bytes(1000))
        sealed[500] = (sealed[500].toInt() xor 1).toByte()
        expectBadTag { streamDecrypt(key, iv, byteArrayOf(1, 2, 3), sealed, 100) }
    }

    @Test
    fun tamperedTagOrAadOrTruncationFails() {
        val key = SecretKeySpec(bytes(32), "AES")
        val iv = bytes(12)
        val aad = bytes(13)
        val sealed = jce(key, iv, aad, bytes(1000))
        val badTag = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x80).toByte() }
        expectBadTag { streamDecrypt(key, iv, aad, badTag, 64) }
        expectBadTag { streamDecrypt(key, iv, bytes(13), sealed, 64) }
        expectBadTag { streamDecrypt(key, iv, aad, sealed.copyOfRange(16, sealed.size), 64) }
    }

    private fun expectBadTag(block: () -> Unit) {
        try {
            block()
            fail("expected a tag failure")
        } catch (_: AEADBadTagException) {
        }
    }
}
