package com.awd.teledrive.core

/**
 * Telegram's "slow down" answers. TDLib reports them as error 429 with a message like
 * "Too Many Requests: retry after 35", and sometimes as "FLOOD_WAIT_35".
 */
object TdErrors {
    private val retryAfter = Regex("retry after (\\d+)", RegexOption.IGNORE_CASE)
    private val floodWait = Regex("FLOOD_WAIT_(\\d+)", RegexOption.IGNORE_CASE)

    /** Seconds Telegram asked to wait, or null when the error is not a flood wait. */
    fun retryAfterSec(code: Int, message: String?): Int? {
        val text = message.orEmpty()
        val seconds = retryAfter.find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: floodWait.find(text)?.groupValues?.get(1)?.toIntOrNull()
        if (seconds != null) return seconds.coerceAtLeast(1)
        return if (code == 429) 5 else null
    }
}
