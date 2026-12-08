package com.awd.teledrive.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeFileNameTest {
    @Test
    fun plainNameStays() {
        assertEquals("photo 1.jpg", SafeFileName.of("photo 1.jpg"))
        assertEquals("ছবি.png", SafeFileName.of("ছবি.png"))
    }

    @Test
    fun folderPartsAreDropped() {
        assertEquals("evil.so", SafeFileName.of("../../lib/evil.so"))
        assertEquals("x.txt", SafeFileName.of("a\\b\\x.txt"))
        assertEquals("shared_prefs.xml", SafeFileName.of("/data/data/app/shared_prefs.xml"))
    }

    @Test
    fun emptyAndDotNamesGetAFallback() {
        assertEquals("file", SafeFileName.of(null))
        assertEquals("file", SafeFileName.of(""))
        assertEquals("file", SafeFileName.of(".."))
        assertEquals("file", SafeFileName.of("."))
        assertEquals("file", SafeFileName.of("dir/"))
        assertEquals("file", SafeFileName.of("   "))
        assertEquals("hidden", SafeFileName.of(".hidden"))
    }

    @Test
    fun controlAndReservedCharactersAreRemoved() {
        assertEquals("ab.txt", SafeFileName.of("a\u0000b\n.txt"))
        assertEquals("a_b_.txt", SafeFileName.of("a:b?.txt"))
    }

    @Test
    fun longNamesKeepTheirExtension() {
        val out = SafeFileName.of("x".repeat(500) + ".mp4")
        assertEquals(SafeFileName.MAX_LENGTH, out.length)
        assertTrue(out.endsWith(".mp4"))
        assertFalse(out.contains('/'))
    }
}
