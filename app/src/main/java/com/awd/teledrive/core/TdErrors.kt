package com.awd.teledrive.core

/**
 * Telegram rate-limit and flood-control parser.
 *
 * Recognizes all TDLib / MTProto flood formats:
 * - `Too Many Requests: retry after 35` / HTTP 429
 * - `FLOOD_WAIT_35`
 * - `SLOWMODE_WAIT_15`
 * - `MessageSendingStateFailed.retryAfter` (double seconds)
 * - `PEER_FLOOD` (hard-stop spam/account-protection signal)
 * - `FLOOD_PREMIUM_WAIT_X` (file-transfer speed limit — isolated per file, NEVER closes send gate)
 */
object TdErrors {
    private val retryAfter = Regex("retry after (\\d+)", RegexOption.IGNORE_CASE)
    private val floodWait = Regex("FLOOD_WAIT_(\\d+)", RegexOption.IGNORE_CASE)
    private val slowmodeWait = Regex("SLOWMODE_WAIT_(\\d+)", RegexOption.IGNORE_CASE)
    private val premiumFloodWait = Regex("FLOOD_PREMIUM_WAIT_(\\d+)", RegexOption.IGNORE_CASE)

    /** True when Telegram returned `FLOOD_PREMIUM_WAIT_X` (file-transfer bandwidth wait only). */
    fun isPremiumFloodWait(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return premiumFloodWait.containsMatchIn(message) ||
            message.contains("FLOOD_PREMIUM_WAIT", ignoreCase = true)
    }

    /** True when Telegram returned `PEER_FLOOD` (account-level spam warning — must hard-stop). */
    fun isPeerFlood(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val norm = message.uppercase().replace(' ', '_')
        return norm.contains("PEER_FLOOD")
    }

    /**
     * Seconds Telegram asked to wait for `FLOOD_PREMIUM_WAIT_X` (file-transfer speed limit),
     * or null when not a premium bandwidth wait.
     */
    fun premiumFloodRetryAfterSec(message: String?, retryAfterSecDouble: Double = 0.0): Int? {
        if (!isPremiumFloodWait(message)) return null
        val text = message.orEmpty()
        val parsed = premiumFloodWait.find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: retryAfter.find(text)?.groupValues?.get(1)?.toIntOrNull()
        val numeric = if (retryAfterSecDouble > 0.0 && retryAfterSecDouble.isFinite()) {
            kotlin.math.ceil(retryAfterSecDouble).toInt().coerceAtLeast(1)
        } else null
        return maxOf(parsed ?: 0, numeric ?: 0).takeIf { it > 0 } ?: 5
    }

    /**
     * Seconds Telegram asked to wait for a send-message / API flood limit (`FLOOD_WAIT_X`,
     * `429 retry after X`, `SLOWMODE_WAIT_X`, or `MessageSendingStateFailed.retryAfter`).
     *
     * Returns `null` for `FLOOD_PREMIUM_WAIT_X` (file-transfer speed only) and `PEER_FLOOD`
     * (handled separately as a hard stop).
     */
    fun retryAfterSec(code: Int, message: String?, retryAfterSecDouble: Double = 0.0): Int? {
        if (isPremiumFloodWait(message) || isPeerFlood(message)) return null
        val text = message.orEmpty()
        val parsed = retryAfter.find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: floodWait.find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: slowmodeWait.find(text)?.groupValues?.get(1)?.toIntOrNull()
        val numeric = if (retryAfterSecDouble > 0.0 && retryAfterSecDouble.isFinite()) {
            kotlin.math.ceil(retryAfterSecDouble).toInt().coerceAtLeast(1)
        } else null
        if (parsed != null || numeric != null) {
            return maxOf(parsed ?: 0, numeric ?: 0).coerceAtLeast(1)
        }
        return if (code == 429) 5 else null
    }
}
