package com.awd.teledrive.ui.screens.auth

import org.junit.Assert.assertEquals
import org.junit.Test

class LoginLinksTest {
    @Test
    fun knownLanguagesKeepTheirCode() {
        for (lang in LoginLinks.TUTORIAL_LANGUAGES) {
            assertEquals("https://tutorial.teleendless.com/?lang=$lang", LoginLinks.tutorialUrl(lang))
        }
    }

    @Test
    fun regionAndCaseAreIgnored() {
        assertEquals("https://tutorial.teleendless.com/?lang=bn", LoginLinks.tutorialUrl("BN-bd"))
        assertEquals("https://tutorial.teleendless.com/?lang=zh", LoginLinks.tutorialUrl("zh_CN"))
    }

    @Test
    fun unknownOrMissingFallsBackToEnglish() {
        assertEquals("https://tutorial.teleendless.com/?lang=en", LoginLinks.tutorialUrl("it"))
        assertEquals("https://tutorial.teleendless.com/?lang=en", LoginLinks.tutorialUrl(""))
        assertEquals("https://tutorial.teleendless.com/?lang=en", LoginLinks.tutorialUrl(null))
    }
}
