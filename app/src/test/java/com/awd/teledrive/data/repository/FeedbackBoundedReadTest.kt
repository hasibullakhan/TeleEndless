package com.awd.teledrive.data.repository

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class FeedbackBoundedReadTest {

    @Test
    fun readBounded_returnsBytesWhenWithinLimit() {
        val data = ByteArray(1024) { (it % 251).toByte() }
        val result = FeedbackRepository.readBounded(ByteArrayInputStream(data), 1024)
        assertArrayEquals(data, result)
    }

    @Test
    fun readBounded_returnsNullWhenExceedingLimit() {
        val data = ByteArray(1025) { 7 }
        val result = FeedbackRepository.readBounded(ByteArrayInputStream(data), 1024)
        assertNull(result)
    }

    @Test
    fun readBounded_handlesEmptyStream() {
        val result = FeedbackRepository.readBounded(ByteArrayInputStream(ByteArray(0)), 1024)
        assertArrayEquals(ByteArray(0), result)
    }
}
