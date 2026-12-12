package com.awd.teledrive.data.repository

import com.awd.teledrive.data.model.GitHubRelease
import com.awd.teledrive.data.model.GitHubReleaseAsset

/**
 * Pure version comparison, beta release selection (A6.3), and SHA-256 parsing helpers (#30)
 * extracted from [UpdateRepository] for direct unit testing.
 */
object UpdateVersionLogic {

    private data class ParsedVersion(
        val core: List<Int>,
        val preRelease: String?
    )

    private fun parse(version: String): ParsedVersion {
        val clean = version.trim().removePrefix("v").removePrefix("V")
        val coreStr = clean.substringBefore('-')
        val pre = if (clean.contains('-')) clean.substringAfter('-').lowercase() else null
        val nums = coreStr.split('.').map { it.toIntOrNull() ?: 0 }
        return ParsedVersion(nums, pre)
    }

    /** Ranks pre-release labels cleanly: alpha < beta < rc < other, with numeric suffix tie-breaking. */
    private fun comparePreRelease(a: String, b: String): Int {
        fun splitParts(s: String): List<String> = s.split('.', '-', '_').filter { it.isNotEmpty() }
        fun rank(token: String): Int = when (token) {
            "alpha", "a" -> 1
            "beta", "b" -> 2
            "rc" -> 3
            else -> 4
        }
        val pa = splitParts(a)
        val pb = splitParts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val ta = pa.getOrNull(i) ?: return -1
            val tb = pb.getOrNull(i) ?: return 1
            if (ta == tb) continue
            val na = ta.toIntOrNull()
            val nb = tb.toIntOrNull()
            if (na != null && nb != null) return na.compareTo(nb)
            val ra = rank(ta)
            val rb = rank(tb)
            if (ra != rb) return ra.compareTo(rb)
            val cmp = ta.compareTo(tb)
            if (cmp != 0) return cmp
        }
        return 0
    }

    /** True when [latestTag] is strictly newer than [currentVersion]. Final beats its pre-release. */
    fun isNewerVersion(latestTag: String, currentVersion: String): Boolean {
        val latest = parse(latestTag)
        val current = parse(currentVersion)
        for (i in 0 until maxOf(latest.core.size, current.core.size)) {
            val l = latest.core.getOrElse(i) { 0 }
            val c = current.core.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        val lPre = latest.preRelease
        val cPre = current.preRelease
        return when {
            lPre == null && cPre != null -> true   // stable beats beta of same version
            lPre != null && cPre == null -> false  // beta never beats stable of same version
            lPre == null && cPre == null -> false  // identical stable version
            else -> comparePreRelease(lPre!!, cPre!!) > 0
        }
    }

    /** Picks the highest non-draft release that actually ships an `.apk` asset (beta channel). */
    fun pickBestBetaRelease(releases: List<GitHubRelease>): GitHubRelease? {
        return releases
            .filter { r ->
                !r.draft &&
                    r.tag_name.isNotBlank() &&
                    r.assets.any { it.name.endsWith(".apk", ignoreCase = true) && it.browser_download_url.isNotBlank() }
            }
            .fold<GitHubRelease, GitHubRelease?>(null) { best, candidate ->
                if (best == null || isNewerVersion(candidate.tag_name, best.tag_name)) candidate else best
            }
    }

    /**
     * True only for published main/stable releases (never drafts, pre-releases, or `-beta`/`-rc`
     * tags) that include a downloadable `.apk` asset.
     */
    fun isStableRelease(release: GitHubRelease): Boolean {
        if (release.draft || release.prerelease) return false
        val tag = release.tag_name.trim()
        if (tag.isEmpty() || tag.contains('-')) return false
        return release.assets.any { it.name.endsWith(".apk", ignoreCase = true) && it.browser_download_url.isNotBlank() }
    }

    /** True when [versionName] is a pre-release build (e.g. `3.17.1-beta`). */
    fun isBetaBuild(versionName: String): Boolean = versionName.trim().contains('-')

    /** Returns [release] only when it is a stable/main release strictly newer than [currentVersion]. */
    fun pickEligibleStableUpdate(release: GitHubRelease?, currentVersion: String): GitHubRelease? {
        if (release == null || !isStableRelease(release)) return null
        return release.takeIf { isNewerVersion(it.tag_name, currentVersion) }
    }

    /**
     * Picks the newest eligible update from [releases] for [currentVersion]:
     * - Stable builds strictly receive published stable releases only.
     * - Pre-release builds (`versionName` contains `-`) also consider newer pre-releases and stable releases.
     */
    fun pickEligibleUpdate(releases: List<GitHubRelease>, currentVersion: String): GitHubRelease? {
        val candidate = if (isBetaBuild(currentVersion)) {
            pickBestBetaRelease(releases)
        } else {
            releases
                .filter { isStableRelease(it) }
                .fold<GitHubRelease, GitHubRelease?>(null) { best, r ->
                    if (best == null || isNewerVersion(r.tag_name, best.tag_name)) r else best
                }
        }
        return candidate?.takeIf { isNewerVersion(it.tag_name, currentVersion) }
    }

    /** Extracts a lowercase 64-char SHA-256 hex digest from GitHub `digest` (`sha256:...`) or `.sha256` file content. */
    fun parseSha256Hex(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val candidate = if (trimmed.startsWith("sha256:", ignoreCase = true)) {
            trimmed.substringAfter(':').trim()
        } else {
            // Supports standard `sha256sum` output: "<64-hex>  TeleEndless-v3.15.2-beta.apk"
            trimmed.split(Regex("\\s+")).firstOrNull().orEmpty()
        }
        val lower = candidate.lowercase()
        return lower.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
    }

    /** Finds the matching `.sha256` asset for [apkAsset] in [release]. */
    fun findSha256Asset(release: GitHubRelease, apkAsset: GitHubReleaseAsset): GitHubReleaseAsset? {
        val exactName = "${apkAsset.name}.sha256"
        return release.assets.firstOrNull { it.name.equals(exactName, ignoreCase = true) && it.browser_download_url.isNotBlank() }
            ?: release.assets.firstOrNull { it.name.endsWith(".sha256", ignoreCase = true) && it.browser_download_url.isNotBlank() }
    }
}
