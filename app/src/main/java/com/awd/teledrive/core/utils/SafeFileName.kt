package com.awd.teledrive.core.utils

/**
 * Turns a name that came from a Telegram caption (anyone can write it) into a plain file
 * name that is safe to put inside one of our own folders: no folder parts ("../", "a/b"),
 * no control characters, never empty, "." or "..", and not longer than [MAX_LENGTH]
 * (the extension is kept, so viewers still know the type).
 */
object SafeFileName {
    const val MAX_LENGTH = 120
    private const val FALLBACK = "file"

    fun of(name: String?): String {
        val lastPart = (name ?: "").substringAfterLast('/').substringAfterLast('\\')
        val cleaned = buildString {
            for (c in lastPart) {
                when {
                    c.code < 0x20 || c.code == 0x7F -> Unit
                    c in "<>:\"|?*" -> append('_')
                    else -> append(c)
                }
            }
        }.trim()
        val noDots = cleaned.trimStart('.')
        if (noDots.isBlank()) return FALLBACK
        if (noDots.length <= MAX_LENGTH) return noDots
        val dot = noDots.lastIndexOf('.')
        val ext = if (dot > 0 && noDots.length - dot <= 16) noDots.substring(dot) else ""
        return noDots.take(MAX_LENGTH - ext.length) + ext
    }
}
