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
    fun pickBestBetaRelease_ignoresDraftsAndReleasesWithoutApk() {
        val noApk = release("v3.16.0-beta", assets = listOf(GitHubReleaseAsset("notes.txt", "https://example.com/notes.txt", 10L)))
        val draft = release("v3.17.0-beta", draft = true)
        val oldBeta = release("v3.15.1-beta")
        val bestBeta = release("v3.15.2-beta")

        val picked = UpdateVersionLogic.pickBestBetaRelease(listOf(noApk, draft, oldBeta, bestBeta))
        assertEquals("v3.15.2-beta", picked?.tag_name)
    }

    @Test
    fun parseSha256Hex_acceptsGithubDigestAndSha256sumSidecar() {
        val hex = "a".repeat(64)
        assertEquals(hex, UpdateVersionLogic.parseSha256Hex("sha256:$hex"))
        assertEquals(hex, UpdateVersionLogic.parseSha256Hex("SHA256:${hex.uppercase()}"))
        assertEquals(hex, UpdateVersionLogic.parseSha256Hex("$hex  TeleEndless-v3.15.2-beta.apk\n"))
        assertNull(UpdateVersionLogic.parseSha256Hex("sha256:not-valid-hex"))
        assertNull(UpdateVersionLogic.parseSha256Hex(""))
        assertNull(UpdateVersionLogic.parseSha256Hex(null))
    }

    @Test
    fun findSha256Asset_prefersExactMatch() {
        val apk = GitHubReleaseAsset("TeleEndless-v3.15.2-beta.apk", "https://example.com/a.apk", 100L)
        val exact = GitHubReleaseAsset("TeleEndless-v3.15.2-beta.apk.sha256", "https://example.com/a.apk.sha256", 65L)
        val other = GitHubReleaseAsset("other.sha256", "https://example.com/other.sha256", 65L)
        val rel = release("v3.15.2-beta", assets = listOf(other, apk, exact))

        assertEquals(exact, UpdateVersionLogic.findSha256Asset(rel, apk))
    }

    @Test
    fun stableUpdateFilter_blocksBetaPrereleaseAndDraft() {
        val betaMarkedPrerelease = release("v3.16.2-beta", prerelease = true)
        val betaMislabelledStable = release("v3.16.2-beta", prerelease = false)
        val draftStable = release("v3.17.0", draft = true, prerelease = false)
        val noApkStable = release(
            "v3.17.0",
            prerelease = false,
            assets = listOf(GitHubReleaseAsset("notes.txt", "https://example.com/notes.txt", 10L))
        )
        val olderStable = release("v3.15.2", prerelease = false)
        val sameStablePromotion = release("v3.16.1", prerelease = false)
        val newerStable = release("v3.17.0", prerelease = false)

        assertFalse(UpdateVersionLogic.isStableRelease(betaMarkedPrerelease))
        assertFalse(UpdateVersionLogic.isStableRelease(betaMislabelledStable))
        assertFalse(UpdateVersionLogic.isStableRelease(draftStable))
        assertFalse(UpdateVersionLogic.isStableRelease(noApkStable))
        assertTrue(UpdateVersionLogic.isStableRelease(sameStablePromotion))

        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(betaMarkedPrerelease, "3.16.1-beta"))
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(betaMislabelledStable, "3.16.1-beta"))
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(draftStable, "3.16.1-beta"))
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(olderStable, "3.16.1-beta"))
        assertEquals(sameStablePromotion, UpdateVersionLogic.pickEligibleStableUpdate(sameStablePromotion, "3.16.1-beta"))
        assertEquals(newerStable, UpdateVersionLogic.pickEligibleStableUpdate(newerStable, "3.16.1-beta"))
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(sameStablePromotion, "3.16.1"))
    }

    @Test
    fun pickEligibleUpdate_keepsStableOnStableAndAllowsBetaOnBeta() {
        val stable3170 = release("v3.17.0", prerelease = false)
        val beta3171 = release("v3.17.1-beta", prerelease = true)
        val stable3171 = release("v3.17.1", prerelease = false)
        val beta3180 = release("v3.18.0-beta", prerelease = true)

        assertFalse(UpdateVersionLogic.isBetaBuild("3.17.0"))
        assertTrue(UpdateVersionLogic.isBetaBuild("3.17.0-beta"))

        // Stable build never gets offered a beta
        assertNull(UpdateVersionLogic.pickEligibleUpdate(listOf(stable3170, beta3171, beta3180), "3.17.0"))
        assertEquals(stable3171, UpdateVersionLogic.pickEligibleUpdate(listOf(stable3170, beta3171, stable3171, beta3180), "3.17.0"))

        // Beta build gets offered newer betas and stable releases
        assertEquals(beta3171, UpdateVersionLogic.pickEligibleUpdate(listOf(stable3170, beta3171), "3.17.0-beta"))
        assertEquals(stable3171, UpdateVersionLogic.pickEligibleUpdate(listOf(beta3171, stable3171), "3.17.1-beta"))
        assertEquals(beta3180, UpdateVersionLogic.pickEligibleUpdate(listOf(stable3171, beta3180), "3.17.1-beta"))
    }
}
