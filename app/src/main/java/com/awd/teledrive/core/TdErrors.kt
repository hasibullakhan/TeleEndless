package com.awd.teledrive.core

/**
 * Telegram's "slow down" answers. TDLib reports them as error 429 with a message like
 * "Too Many Requests: retry after 35", and sometimes as "FLOOD_WAIT_35".
 */
object TdErrors {
    private val retryAfter = Regex("retry after (\\d+)", RegexOption.IGNORE_CASE)
    private val floodWait = Regex("FLOOD_WAIT_(\\d+)", RegexOption.IGNORE_CASE)

    /** Seconds Telegram asked to wait, or null when the error is not a flood wait. */
    fun retryAfterSec(code: Int, message: String?, retryAfterSecDouble: Double = 0.0): Int? {
        val text = message.orEmpty()
        val parsed = retryAfter.find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: floodWait.find(text)?.groupValues?.get(1)?.toIntOrNull()
        val numeric = if (retryAfterSecDouble > 0.0 && retryAfterSecDouble.isFinite()) {
            kotlin.math.ceil(retryAfterSecDouble).toInt().coerceAtLeast(1)
        } else null
        if (parsed != null || numeric != null) {
            return maxOf(parsed ?: 0, numeric ?: 0).coerceAtLeast(1)
        }
        return if (code == 429) 5 else null
    }
}
