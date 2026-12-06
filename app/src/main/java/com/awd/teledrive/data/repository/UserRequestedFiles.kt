package com.awd.teledrive.data.repository

import java.util.concurrent.ConcurrentHashMap

/**
 * Telegram file ids (this app run) the user asked for outside Drive, e.g. a cloud photo or video
 * opened in the Gallery viewer. Preview making never cancels or deletes these downloads.
 */
object UserRequestedFiles {
    private val ids = ConcurrentHashMap.newKeySet<Int>()

    fun add(fileId: Int) {
        if (fileId != 0) ids.add(fileId)
    }

    fun contains(fileId: Int): Boolean = fileId in ids
}
