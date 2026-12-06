package com.awd.teledrive.ui.screens.auth

import org.junit.Assert.assertEquals
import org.junit.Test

class LoginLinksTest {
    @Test
    fun knownLanguagesKeepTheirCode() {
        for (lang in LoginLinks.TUTORIAL_LANGUAGES) {
            assertEquals("https://tutorial.hasibulla.live/?lang=$lang", LoginLinks.tutorialUrl(lang))
        }
    }

    @Test
    fun regionAndCaseAreIgnored() {
        assertEquals("https://tutorial.hasibulla.live/?lang=bn", LoginLinks.tutorialUrl("BN-bd"))
        assertEquals("https://tutorial.hasibulla.live/?lang=zh", LoginLinks.tutorialUrl("zh_CN"))
    }

    @Test
    fun unknownOrMissingFallsBackToEnglish() {
        assertEquals("https://tutorial.hasibulla.live/?lang=en", LoginLinks.tutorialUrl("it"))
        assertEquals("https://tutorial.hasibulla.live/?lang=en", LoginLinks.tutorialUrl(""))
        assertEquals("https://tutorial.hasibulla.live/?lang=en", LoginLinks.tutorialUrl(null))
    }
}
