package com.awd.teledrive.data.repository

import com.awd.teledrive.data.model.GitHubReleaseAsset
import com.awd.teledrive.data.model.GitHubRelease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateVersionLogicTest {

    private fun release(
        tag: String,
        draft: Boolean = false,
        prerelease: Boolean = true,
        assets: List<GitHubReleaseAsset> = listOf(GitHubReleaseAsset("TeleEndless-$tag.apk", "https://example.com/$tag.apk", 1024L))
    ) = GitHubRelease(
        tag_name = tag,
        name = "TeleEndless $tag",
        body = "",
        html_url = "https://github.com/hasibullakhan/TeleEndless/releases/tag/$tag",
        prerelease = prerelease,
        draft = draft,
        assets = assets
    )

    @Test
    fun versionComparison_handlesPrereleaseOrderingAndStablePromotion() {
        assertTrue(UpdateVersionLogic.isNewerVersion("v3.15.2-beta", "3.15.1-beta"))
        assertTrue(UpdateVersionLogic.isNewerVersion("v3.15.2", "3.15.2-beta"))
        assertFalse(UpdateVersionLogic.isNewerVersion("v3.15.2-beta", "3.15.2"))
        assertTrue(UpdateVersionLogic.isNewerVersion("v3.15.2-beta", "3.15.2-alpha"))
        assertTrue(UpdateVersionLogic.isNewerVersion("v3.15.2-rc1", "3.15.2-beta"))
        assertTrue(UpdateVersionLogic.isNewerVersion("v3.15.2-beta.10", "3.15.2-beta.2"))
        assertFalse(UpdateVersionLogic.isNewerVersion("v3.15.2-beta", "3.15.2-beta"))
    }

    @Test
    fun parseSha256Hex_acceptsGithubDigestAndSha256sumSidecar() {
        val hex = "a".repeat(64)
        assertEquals(hex, UpdateVersionLogic.parseSha256Hex("sha256:$hex"))
        assertEquals(hex, UpdateVersionLogic.parseSha256Hex("SHA256:${hex.uppercase()}"))
        assertEquals(hex, UpdateVersionLogic.parseSha256Hex("$hex  TeleEndless-v3.18.0.apk\n"))
        assertNull(UpdateVersionLogic.parseSha256Hex("sha256:not-valid-hex"))
        assertNull(UpdateVersionLogic.parseSha256Hex(""))
        assertNull(UpdateVersionLogic.parseSha256Hex(null))
    }

    @Test
    fun findSha256Asset_prefersExactMatch() {
        val apk = GitHubReleaseAsset("TeleEndless-v3.18.0.apk", "https://example.com/a.apk", 100L)
        val exact = GitHubReleaseAsset("TeleEndless-v3.18.0.apk.sha256", "https://example.com/a.apk.sha256", 65L)
        val other = GitHubReleaseAsset("other.sha256", "https://example.com/other.sha256", 65L)
        val rel = release("v3.18.0", prerelease = false, assets = listOf(other, apk, exact))

        assertEquals(exact, UpdateVersionLogic.findSha256Asset(rel, apk))
    }

    @Test
    fun stableUpdateFilter_blocksBetaPrereleaseAndDraft() {
        val betaMarkedPrerelease = release("v3.18.1-beta.1", prerelease = true)
        val betaMislabelledStable = release("v3.18.1-beta.1", prerelease = false)
        val rcTagRelease = release("v3.18.1-rc1", prerelease = false)
        val draftStable = release("v3.18.1", draft = true, prerelease = false)
        val noApkStable = release(
            "v3.18.1",
            prerelease = false,
            assets = listOf(GitHubReleaseAsset("notes.txt", "https://example.com/notes.txt", 10L))
        )
        val olderStable = release("v3.17.10", prerelease = false)
        val finalStable3180 = release("v3.18.0", prerelease = false)
        val newerStable3181 = release("v3.18.1", prerelease = false)

        assertFalse(UpdateVersionLogic.isStableRelease(betaMarkedPrerelease))
        assertFalse(UpdateVersionLogic.isStableRelease(betaMislabelledStable))
        assertFalse(UpdateVersionLogic.isStableRelease(rcTagRelease))
        assertFalse(UpdateVersionLogic.isStableRelease(draftStable))
        assertFalse(UpdateVersionLogic.isStableRelease(noApkStable))
        assertTrue(UpdateVersionLogic.isStableRelease(finalStable3180))

        // Neither stable builds nor manual GitHub beta builds ever receive prereleases/drafts.
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(betaMarkedPrerelease, "3.18.0-beta.6"))
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(betaMislabelledStable, "3.18.0-beta.6"))
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(rcTagRelease, "3.18.0-beta.6"))
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(draftStable, "3.18.0-beta.6"))
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(olderStable, "3.18.0-beta.6"))

        // Manual GitHub beta.6 tester upgrades cleanly to final stable 3.18.0 and newer stable 3.18.1.
        assertEquals(finalStable3180, UpdateVersionLogic.pickEligibleStableUpdate(finalStable3180, "3.18.0-beta.6"))
        assertEquals(newerStable3181, UpdateVersionLogic.pickEligibleStableUpdate(newerStable3181, "3.18.0-beta.6"))
        // Stable 3.18.0 is up to date against 3.18.0 and upgrades only to strictly newer stable.
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(finalStable3180, "3.18.0"))
        assertEquals(newerStable3181, UpdateVersionLogic.pickEligibleStableUpdate(newerStable3181, "3.18.0"))
    }

    @Test
    fun pickEligibleUpdate_isStrictlyStableOnlyForAllBuilds() {
        val stable31710 = release("v3.17.10", prerelease = false)
        val beta3180b6 = release("v3.18.0-beta.6", prerelease = true)
        val beta3180b7 = release("v3.18.0-beta.7", prerelease = true)
        val stable3180 = release("v3.18.0", prerelease = false)
        val beta3181 = release("v3.18.1-beta.1", prerelease = true)
        val stable3181 = release("v3.18.1", prerelease = false)

        // Stable build never gets offered any beta.
        assertNull(UpdateVersionLogic.pickEligibleUpdate(listOf(stable31710, beta3180b6, beta3180b7), "3.17.10"))
        assertEquals(stable3180, UpdateVersionLogic.pickEligibleUpdate(listOf(stable31710, beta3180b7, stable3180, beta3181), "3.17.10"))
        assertNull(UpdateVersionLogic.pickEligibleUpdate(listOf(stable3180, beta3181), "3.18.0"))
        assertEquals(stable3181, UpdateVersionLogic.pickEligibleUpdate(listOf(stable3180, beta3181, stable3181), "3.18.0"))

        // Manual GitHub beta build ALSO never gets offered newer betas — only final/newer stable.
        assertNull(UpdateVersionLogic.pickEligibleUpdate(listOf(stable31710, beta3180b7, beta3181), "3.18.0-beta.6"))
        assertEquals(stable3180, UpdateVersionLogic.pickEligibleUpdate(listOf(beta3180b7, stable3180, beta3181), "3.18.0-beta.6"))
        assertEquals(stable3181, UpdateVersionLogic.pickEligibleUpdate(listOf(stable3180, beta3181, stable3181), "3.18.0-beta.6"))
    }
}
