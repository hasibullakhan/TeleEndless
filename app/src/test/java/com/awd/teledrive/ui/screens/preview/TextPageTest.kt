package com.awd.teledrive.ui.screens.preview

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextPageTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun pageBoundaryPreservesBengaliAndEmoji() {
        for (symbol in listOf("অ", "📁")) {
            for (offset in 1 until symbol.toByteArray().size) {
                val text = "x".repeat(32 * 1024 - offset) + symbol + "শেষ"
                val file = folder.newFile()
                file.writeText(text)
                val first = readTextPage(file, 0)
                val second = readTextPage(file, 1)
                assertEquals(true, first.second)
                assertEquals(false, second.second)
                assertEquals(text, first.first + second.first)
            }
        }
    }
}
