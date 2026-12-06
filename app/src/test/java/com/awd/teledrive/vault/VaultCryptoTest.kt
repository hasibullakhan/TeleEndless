package com.awd.teledrive.vault

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VaultCryptoTest {
    private fun roundTrip(size: Int) {
        val key = VaultCrypto.newVaultKey()
        val plain = ByteArray(size) { (it * 31).toByte() }
        val enc = ByteArrayOutputStream()
        VaultCrypto.encryptStream(key, ByteArrayInputStream(plain), enc)
        assertEquals(VaultCrypto.encryptedLength(size.toLong()), enc.size().toLong())
        val dec = ByteArrayOutputStream()
        VaultCrypto.decryptStream(key, ByteArrayInputStream(enc.toByteArray()), dec)
        assertArrayEquals(plain, dec.toByteArray())
    }

    @Test fun emptyFile() = roundTrip(0)
    @Test fun smallFile() = roundTrip(5)
    @Test fun exactChunk() = roundTrip(1 shl 20)
    @Test fun chunkPlusOne() = roundTrip((1 shl 20) + 1)
    @Test fun threeChunks() = roundTrip(3 * (1 shl 20) + 123)

    @Test fun wrongKeyFails() {
        val enc = ByteArrayOutputStream()
        VaultCrypto.encryptStream(VaultCrypto.newVaultKey(), ByteArrayInputStream(ByteArray(100)), enc)
        try {
            VaultCrypto.decryptStream(VaultCrypto.newVaultKey(), ByteArrayInputStream(enc.toByteArray()), ByteArrayOutputStream())
            fail("should fail")
        } catch (_: GeneralSecurityException) {
        }
    }

    @Test fun truncationIsDetected() {
        val key = VaultCrypto.newVaultKey()
        val enc = ByteArrayOutputStream()
        VaultCrypto.encryptStream(key, ByteArrayInputStream(ByteArray(2 * (1 shl 20) + 10)), enc)
        val bytes = enc.toByteArray()
        // cut exactly after the first chunk
        val cut = bytes.copyOf(VaultCrypto.encryptedLength((1 shl 20).toLong()).toInt() - VaultCrypto.TAG_BYTES + 0)
        var failed = false
        try {
            VaultCrypto.decryptStream(key, ByteArrayInputStream(cut), ByteArrayOutputStream())
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test fun flippedByteIsDetected() {
        val key = VaultCrypto.newVaultKey()
        val enc = ByteArrayOutputStream()
        VaultCrypto.encryptStream(key, ByteArrayInputStream(ByteArray(5000) { 7 }), enc)
        val bytes = enc.toByteArray()
        bytes[bytes.size - 20] = (bytes[bytes.size - 20].toInt() xor 1).toByte()
        var failed = false
        try {
            VaultCrypto.decryptStream(key, ByteArrayInputStream(bytes), ByteArrayOutputStream())
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test fun sealedTextRoundTripAndAad() {
        val key = VaultCrypto.newVaultKey()
        val sealed = VaultCrypto.sealText(key, "হ্যালো ফাইল.pdf", "aad1")
        assertEquals("হ্যালো ফাইল.pdf", VaultCrypto.openText(key, sealed, "aad1"))
        try {
            VaultCrypto.openText(key, sealed, "aad2")
            fail("aad must matter")
        } catch (_: Exception) {
        }
    }

    @Test fun subKeysDiffer() {
        val k = VaultCrypto.newVaultKey()
        assertFalse(VaultCrypto.subKey(k, "file").contentEquals(VaultCrypto.subKey(k, "meta")))
    }

    @Test fun base64UrlRoundTrip() {
        for (n in 0..40) {
            val data = ByteArray(n) { (it * 7 + 3).toByte() }
            assertArrayEquals(data, Base64Url.decode(Base64Url.encode(data)))
        }
        assertFalse(Base64Url.encode(ByteArray(10) { -1 }).contains("="))
    }

    @Test fun hexEncode() {
        assertEquals("00ff10", Hex.encode(byteArrayOf(0, -1, 16)))
    }
}

class KeyBlobTest {
    private val fast = KdfParams(KdfParams.PBKDF2_SHA256, 50, 0, 1)

    @Test fun passwordAndRecoveryBothOpen() {
        val code = RecoveryCode.generate()
        val (blob, key) = KeyBlob.create("Secret@123", code, Pbkdf2Kdf, fast, fast)
        val parsed = KeyBlob.parse(blob.toBytes())
        assertArrayEquals(key, parsed.unlockWithPassword("Secret@123", Pbkdf2Kdf))
        assertArrayEquals(key, parsed.unlockWithRecovery(code, Pbkdf2Kdf))
        assertNull(parsed.unlockWithPassword("secret@123", Pbkdf2Kdf))
        assertNull(parsed.unlockWithRecovery(RecoveryCode.generate(), Pbkdf2Kdf))
    }

    @Test fun newPasswordKeepsKeyAndKillsOld() {
        val code = RecoveryCode.generate()
        val (blob, key) = KeyBlob.create("Old@12345", code, Pbkdf2Kdf, fast, fast)
        val changed = blob.withNewPassword(key, "New@12345", Pbkdf2Kdf, fast)
        assertNull(changed.unlockWithPassword("Old@12345", Pbkdf2Kdf))
        assertArrayEquals(key, changed.unlockWithPassword("New@12345", Pbkdf2Kdf))
        assertArrayEquals(key, changed.unlockWithRecovery(code, Pbkdf2Kdf))
    }

    @Test fun newRecoveryCodeKillsOldCode() {
        val oldCode = RecoveryCode.generate()
        val (blob, key) = KeyBlob.create("Pass@1234", oldCode, Pbkdf2Kdf, fast, fast)
        val newCode = RecoveryCode.generate()
        val changed = blob.withNewRecoveryCode(key, newCode, Pbkdf2Kdf, fast)
        assertNull(changed.unlockWithRecovery(oldCode, Pbkdf2Kdf))
        assertArrayEquals(key, changed.unlockWithRecovery(newCode, Pbkdf2Kdf))
        assertArrayEquals(key, changed.unlockWithPassword("Pass@1234", Pbkdf2Kdf))
    }

    @Test fun tamperedBlobDoesNotOpen() {
        val (blob, _) = KeyBlob.create("Pass@1234", RecoveryCode.generate(), Pbkdf2Kdf, fast, fast)
        val bytes = blob.toBytes()
        bytes[bytes.size / 4] = (bytes[bytes.size / 4].toInt() xor 1).toByte()
        val parsed = try { KeyBlob.parse(bytes) } catch (_: Exception) { return }
        assertNull(parsed.unlockWithPassword("Pass@1234", Pbkdf2Kdf))
    }

    @Test fun garbageIsRejected() {
        try {
            KeyBlob.parse(ByteArray(10))
            fail()
        } catch (_: Exception) {
        }
    }
}

class RecoveryCodeTest {
    @Test fun shapeAndAlphabet() {
        val code = RecoveryCode.generate()
        assertEquals(25, code.length)
        assertTrue(code.all { it in "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" })
        assertEquals(5, RecoveryCode.format(code).split("-").size)
    }

    @Test fun normalizeAcceptsSloppyInput() {
        val code = RecoveryCode.generate()
        val sloppy = RecoveryCode.format(code).lowercase().replace("-", " - ")
        assertEquals(code, RecoveryCode.normalize(sloppy))
        assertNull(RecoveryCode.normalize("ABC"))
    }

    @Test fun groupThree() {
        assertEquals("KKKKK", RecoveryCode.group("AAAAABBBBBKKKKKDDDDDEEEEE", 2))
    }

    @Test fun codesAreDifferent() {
        assertNotNull(RecoveryCode.generate())
        assertFalse(RecoveryCode.generate() == RecoveryCode.generate())
    }
}

class VaultPasswordPolicyTest {
    @Test fun rules() {
        assertTrue(VaultPasswordPolicy.check("Ab1@xyzq").acceptable)
        assertFalse(VaultPasswordPolicy.check("Ab1@xy").acceptable)
        assertFalse(VaultPasswordPolicy.check("abcdefgh1").acceptable)
        assertFalse(VaultPasswordPolicy.check("abcdefg@").acceptable)
        assertFalse(VaultPasswordPolicy.check("12345678@").acceptable)
    }

    @Test fun easyToRememberPasswordsAreAccepted() {
        assertTrue(VaultPasswordPolicy.check("Hasib@80154179").acceptable)
        assertTrue(VaultPasswordPolicy.check("Hasib.80154179.Khan").acceptable)
        assertTrue(VaultPasswordPolicy.check("Abcd#123").acceptable)
        assertFalse(VaultPasswordPolicy.check("Abcd#12").acceptable)
    }
}

class VaultPolicyTest {
    @Test fun delays() {
        assertEquals(0L, VaultPolicy.lockoutMs(4))
        assertEquals(30_000L, VaultPolicy.lockoutMs(5))
        assertEquals(60_000L, VaultPolicy.lockoutMs(6))
        assertEquals(3_600_000L, VaultPolicy.lockoutMs(100))
    }

    @Test fun intruderEveryThird() {
        assertFalse(VaultPolicy.shouldCaptureIntruder(0))
        assertFalse(VaultPolicy.shouldCaptureIntruder(2))
        assertTrue(VaultPolicy.shouldCaptureIntruder(3))
        assertTrue(VaultPolicy.shouldCaptureIntruder(6))
    }
}

class VaultTreeTest {
    @Test fun failedChildKeepsFolderInTrash() {
        val parent = folder("p", t = 10)
        val entries = listOf(parent, file("a", "p"), file("b", "p"))
        assertTrue(VaultTree.deletableFolders(listOf(parent), entries, setOf("a")).isEmpty())
        assertEquals(listOf(parent), VaultTree.deletableFolders(listOf(parent), entries, setOf("a", "b")))
    }

    private fun folder(id: String, parent: String = "0", t: Long = 0) = VaultEntry.Folder(1, id, id, parent, 1, t)
    private fun file(id: String, parent: String = "0", t: Long = 0) = VaultEntry.File(2, id, id, "text/plain", 1, parent, 1, t)

    @Test fun childrenAndPath() {
        val all = listOf(folder("a"), folder("b", "a"), file("f", "b"))
        assertEquals(listOf("a"), VaultTree.children(all, "0").map { it.id })
        assertEquals(listOf("a", "b"), VaultTree.path(all, "b").map { it.id })
        assertEquals(setOf("b", "f"), VaultTree.descendants(all, "a").map { it.id }.toSet())
    }

    @Test fun trashRootsOnlyTopmost() {
        val all = listOf(folder("a", t = 5), file("f", "a", t = 5), file("g", "0", t = 6))
        assertEquals(setOf("a", "g"), VaultTree.trashRoots(all).map { it.id }.toSet())
    }

    @Test fun loopDetected() {
        val a = folder("a")
        val all = listOf(a, folder("b", "a"))
        assertTrue(VaultTree.wouldLoop(all, a, "b"))
        assertTrue(VaultTree.wouldLoop(all, a, "a"))
        assertFalse(VaultTree.wouldLoop(all, a, "0"))
    }

    @Test fun expiredTrash() {
        val all = listOf(file("old", t = 1000), file("new", t = 1_000_000))
        val gone = VaultTree.expiredTrash(all, 1_000_000L + 10, 1).map { it.id }
        assertEquals(listOf("old"), gone)
    }
}
