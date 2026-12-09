package com.awd.teledrive.data.repository

/**
 * Prevents infinite pagination loops when reading a chat's full Telegram history without imposing
 * an arbitrary message-count cap (#29).
 *
 * TDLib returns chat history in strictly decreasing message-ID order (`fromMessageId` moves older
 * on every page). If a server/cache glitch ever returns an equal, higher, zero, or previously seen
 * `nextFromId`, pagination stops cleanly instead of looping forever.
 */
class HistoryPaginationGuard {
    private val seenFromIds = HashSet<Long>()
    private var lastFromId: Long = 0L

    sealed class Step {
        data class Continue(val nextFromId: Long) : Step()
        data object Stop : Step()
    }

    /** Records the current page's [oldestMessageId] and decides whether to request the next page. */
    fun nextStep(oldestMessageId: Long?): Step {
        if (oldestMessageId == null || oldestMessageId <= 0L) return Step.Stop
        if (lastFromId != 0L && oldestMessageId >= lastFromId) return Step.Stop
        if (!seenFromIds.add(oldestMessageId)) return Step.Stop
        lastFromId = oldestMessageId
        return Step.Continue(oldestMessageId)
    }
}
