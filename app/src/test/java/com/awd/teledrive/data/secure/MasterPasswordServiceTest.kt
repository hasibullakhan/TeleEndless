package com.awd.teledrive.data.secure

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MasterPasswordServiceTest {

    @Test
    fun pbkdf2Fallback_producesPrefixedDeterministicHashAndVerifies() {
        val salt = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        val hash1 = MasterPasswordService.pbkdf2Fallback("MySecret#2026", salt)
        val hash2 = MasterPasswordService.pbkdf2Fallback("MySecret#2026", salt)
        val wrong = MasterPasswordService.pbkdf2Fallback("WrongSecret#2026", salt)

        assertTrue(hash1.startsWith("pbkdf2$"))
        assertEquals(hash1, hash2)
        assertTrue(MasterPasswordService.constantTimeEquals(hash1, hash2))
        assertFalse(MasterPasswordService.constantTimeEquals(hash1, wrong))
        assertNotEquals(hash1, wrong)
    }

    @Test
    fun legacySha256Fallback_stillMatchesOldFormat() {
        val salt = byteArrayOf(0x0a, 0x0b, 0x0c, 0x0d)
        val legacy1 = MasterPasswordService.legacySha256Fallback("oldpass", salt)
        val legacy2 = MasterPasswordService.legacySha256Fallback("oldpass", salt)
        assertFalse(legacy1.startsWith("pbkdf2$"))
        assertEquals(64, legacy1.length)
        assertTrue(MasterPasswordService.constantTimeEquals(legacy1, legacy2))
    }

    @Test
    fun hexToBytes_rejectsMalformedSaltWithoutCrashing() {
        val salt = byteArrayOf(0x00, 0x7f, 0x80.toByte(), 0xff.toByte())
        val hex = MasterPasswordService.bytesToHex(salt)
        assertArrayEquals(salt, MasterPasswordService.hexToBytes(hex))
        assertNull(MasterPasswordService.hexToBytes("abc")) // odd length
        assertNull(MasterPasswordService.hexToBytes("zzzz")) // non-hex
    }
}
