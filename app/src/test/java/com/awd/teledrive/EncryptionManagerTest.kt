package com.awd.teledrive

import com.awd.teledrive.data.secure.EncryptionManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class EncryptionManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val manager = EncryptionManager()

    private fun sampleBytes(size: Int): ByteArray = ByteArray(size).also { java.util.Random(42).nextBytes(it) }

    @Test
    fun roundTrip_restoresOriginalContent() = runBlocking {
        val plain = tmp.newFile("plain.bin").apply { writeBytes(sampleBytes(200_000)) }
        val enc = tmp.newFile("enc.bin")
        val dec = tmp.newFile("dec.bin")

        manager.encryptFile(plain, enc, "correct horse battery staple")
        manager.decryptFile(enc, dec, "correct horse battery staple")

        assertArrayEquals(plain.readBytes(), dec.readBytes())
    }

    @Test
    fun newFiles_startWithMagicHeader() = runBlocking {
        val plain = tmp.newFile("p.bin").apply { writeBytes(sampleBytes(100)) }
        val enc = tmp.newFile("e.bin")
        manager.encryptFile(plain, enc, "pw")
        assertEquals("TNESTENC", String(enc.readBytes().copyOfRange(0, 8), Charsets.US_ASCII))
    }

    @Test
    fun wrongPassword_isRejected() = runBlocking {
        val plain = tmp.newFile("p.bin").apply { writeBytes(sampleBytes(5000)) }
        val enc = tmp.newFile("e.bin")
        val dec = tmp.newFile("d.bin").apply { writeText("existing download") }
        manager.encryptFile(plain, enc, "right-password")
        try {
            manager.decryptFile(enc, dec, "wrong-password")
            fail("Expected decryption with a wrong password to fail")
        } catch (e: Exception) {
            // expected: GCM authentication failure
        }
        assertEquals("existing download", dec.readText())
    }

    @Test
    fun tamperedHeader_isRejected() = runBlocking {
        val plain = tmp.newFile("p.bin").apply { writeBytes(sampleBytes(5000)) }
        val enc = tmp.newFile("e.bin")
        val dec = tmp.newFile("d.bin")
        manager.encryptFile(plain, enc, "pw")
        val bytes = enc.readBytes()
        // Change the stored iteration count (bytes 9..12); the header is authenticated.
        bytes[12] = (bytes[12].toInt() xor 0x01).toByte()
        enc.writeBytes(bytes)
        try {
            manager.decryptFile(enc, dec, "pw")
            fail("Expected tampered header to be rejected")
        } catch (e: Exception) {
            // expected
        }
    }

    @Test
    fun legacyFormat_stillDecrypts() = runBlocking {
        // Re-create a file in the OLD format: salt(16) | iv(12) | AES-GCM ciphertext, PBKDF2 x 10,000.
        val password = "legacy-password"
        val plainBytes = sampleBytes(70_000)
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val key = SecretKeySpec(
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(password.toCharArray(), salt, 10_000, 256)).encoded,
            "AES"
        )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val legacy: File = tmp.newFile("legacy.bin")
        legacy.writeBytes(salt + iv + cipher.doFinal(plainBytes))

        val dec = tmp.newFile("legacy-dec.bin")
        manager.decryptFile(legacy, dec, password)

        assertTrue(plainBytes.contentEquals(dec.readBytes()))
    }

    @Test
    fun keyedFormat_roundTripAndCarriesKeyId() = runBlocking {
        val plainBytes = sampleBytes(150_000)
        val plain = tmp.newFile("k.bin").apply { writeBytes(plainBytes) }
        val enc = tmp.newFile("k.enc")
        val dec = tmp.newFile("k.dec")
        val key = "a".repeat(64)
        manager.encryptFileWithKey(plain, enc, key)
        assertTrue(manager.keyIdOf(key).contentEquals(manager.readKeyId(enc)))
        // The right key is picked from the list, wherever it stands.
        manager.decryptFileWithAny(enc, dec, listOf("old-default", "b".repeat(64), key))
        assertTrue(plainBytes.contentEquals(dec.readBytes()))
        // Plain decryptFile with the key works too.
        val dec2 = tmp.newFile("k2.dec")
        manager.decryptFile(enc, dec2, key)
        assertTrue(plainBytes.contentEquals(dec2.readBytes()))
    }

    @Test
    fun keyedFormat_missingKeyIsReported() = runBlocking {
        val plain = tmp.newFile("m.bin").apply { writeBytes(sampleBytes(4000)) }
        val enc = tmp.newFile("m.enc")
        val dec = tmp.newFile("m.dec").apply { writeText("keep") }
        manager.encryptFileWithKey(plain, enc, "c".repeat(64))
        try {
            manager.decryptFileWithAny(enc, dec, listOf("x", "y"))
            fail("Expected KeyNotFoundException")
        } catch (e: EncryptionManager.KeyNotFoundException) {
            // expected
        }
        assertEquals("keep", dec.readText())
    }

    @Test
    fun keyedFormat_tamperedKeyIdIsRejected() = runBlocking {
        val plain = tmp.newFile("t.bin").apply { writeBytes(sampleBytes(4000)) }
        val enc = tmp.newFile("t.enc")
        val dec = tmp.newFile("t.dec")
        val key = "d".repeat(64)
        manager.encryptFileWithKey(plain, enc, key)
        val bytes = enc.readBytes()
        bytes[13] = (bytes[13].toInt() xor 0x01).toByte() // first key id byte (authenticated)
        enc.writeBytes(bytes)
        try {
            manager.decryptFile(enc, dec, key)
            fail("Expected tampered key id to be rejected")
        } catch (e: Exception) {
            // expected
        }
    }

    @Test
    fun olderFormats_triedWithEachPassword() = runBlocking {
        val plainBytes = sampleBytes(20_000)
        val plain = tmp.newFile("o.bin").apply { writeBytes(plainBytes) }
        val enc = tmp.newFile("o.enc")
        val dec = tmp.newFile("o.dec")
        manager.encryptFile(plain, enc, "the-old-default")
        manager.decryptFileWithAny(enc, dec, listOf("e".repeat(64), "custom", "the-old-default"))
        assertTrue(plainBytes.contentEquals(dec.readBytes()))
    }

    @Test
    fun zeroByteFile_roundTrip_passwordAndKeyed() = runBlocking {
        val empty = tmp.newFile("empty.pdf")
        assertEquals(0L, empty.length())

        val encPassword = tmp.newFile("empty-pw.enc")
        val decPassword = tmp.newFile("empty-pw.dec")
        manager.encryptFile(empty, encPassword, "pw-zero")
        assertTrue("Encrypted 0-byte file must be non-empty for Telegram", encPassword.length() > 0L)
        manager.decryptFile(encPassword, decPassword, "pw-zero")
        assertEquals(0L, decPassword.length())

        val key = "f".repeat(64)
        val encKeyed = tmp.newFile("empty-key.enc")
        val decKeyed = tmp.newFile("empty-key.dec")
        manager.encryptFileWithKey(empty, encKeyed, key)
        assertTrue("Keyed encrypted 0-byte file must be non-empty for Telegram", encKeyed.length() > 0L)
        manager.decryptFileWithAny(encKeyed, decKeyed, listOf(key))
        assertEquals(0L, decKeyed.length())
    }
}
