package com.awd.teledrive.vault

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.SequenceInputStream
import java.util.Collections
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Files over 2 GB are sent to Telegram in parts and read back as one stream. */
class VaultSplitTest {

    @Test fun partCaptionRoundTrip() {
        val metaKey = VaultCrypto.subKey(VaultCrypto.newVaultKey(), "meta")
        val caption = VaultMeta.sealPart(metaKey, VaultPartMeta("abc", 2, 3))
        assertTrue(caption.startsWith(VaultTag.PART_PREFIX))
        assertTrue(caption.length <= VaultTag.MAX_CAPTION)
        assertTrue(VaultTag.isVaultText(caption))
        val opened = VaultMeta.openPart(metaKey, caption)
        assertNotNull(opened)
        assertEquals("abc", opened!!.fileId)
        assertEquals(2, opened.index)
        assertEquals(3, opened.count)
        // Another vault's key cannot read it, and a file caption is not a part.
        assertNull(VaultMeta.openPart(VaultCrypto.subKey(VaultCrypto.newVaultKey(), "meta"), caption))
        val fileCaption = VaultMeta.sealFile(metaKey, VaultFileMeta("abc", "big.mp4", partCount = 3))
        assertNull(VaultMeta.openPart(metaKey, fileCaption))
        assertEquals(3, VaultMeta.openFile(metaKey, fileCaption)!!.partCount)
    }

    @Test fun oldFileCaptionHasOnePart() {
        val metaKey = VaultCrypto.subKey(VaultCrypto.newVaultKey(), "meta")
        val caption = VaultMeta.sealFile(metaKey, VaultFileMeta("x", "a.jpg"))
        assertEquals(1, VaultMeta.openFile(metaKey, caption)!!.partCount)
    }

    @Test fun completeParts() {
        assertTrue(VaultEntry.File(1, "a", "a").partsComplete)
        assertFalse(VaultEntry.File(1, "a", "a", partCount = 3, partIds = listOf(2L)).partsComplete)
        val whole = VaultEntry.File(1, "a", "a", partCount = 3, partIds = listOf(2L, 3L))
        assertTrue(whole.partsComplete)
        assertEquals(listOf(1L, 2L, 3L), whole.allMessageIds)
    }

    private fun splitAndJoin(plainSize: Int, partSize: Int): ByteArray {
        val key = VaultCrypto.newVaultKey()
        val plain = ByteArray(plainSize) { (it * 7 + 3).toByte() }
        val enc = ByteArrayOutputStream()
        VaultCrypto.encryptStream(key, ByteArrayInputStream(plain), enc)
        val bytes = enc.toByteArray()
        val parts = bytes.toList().chunked(partSize).map { ByteArrayInputStream(it.toByteArray()) }
        val dec = ByteArrayOutputStream()
        VaultCrypto.decryptStream(key, SequenceInputStream(Collections.enumeration(parts)), dec)
        assertArrayEquals(plain, dec.toByteArray())
        return bytes
    }

    @Test fun partsJoinBackToTheOriginal() {
        splitAndJoin(3 * (1 shl 20) + 77, 1_000_003)
        splitAndJoin(2 * (1 shl 20), 1 shl 20)
    }

    @Test fun missingLastPartIsDetected() {
        val key = VaultCrypto.newVaultKey()
        val enc = ByteArrayOutputStream()
        VaultCrypto.encryptStream(key, ByteArrayInputStream(ByteArray(3 * (1 shl 20) + 5)), enc)
        val bytes = enc.toByteArray()
        val firstTwoParts = bytes.copyOfRange(0, 2 * 1_100_000)
        try {
            VaultCrypto.decryptStream(key, ByteArrayInputStream(firstTwoParts), ByteArrayOutputStream())
            fail("a file with a missing part must not decrypt")
        } catch (_: Exception) {
        }
    }
}
