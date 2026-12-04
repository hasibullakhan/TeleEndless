package com.awd.teledrive.vault

import java.security.SecureRandom

/**
 * The recovery code: 25 random characters from a 32-letter alphabet without look-alikes
 * (no 0/O, 1/I), so 125 bits of randomness. Shown as five groups of five.
 */
object RecoveryCode {
    const val LENGTH = 25
    const val GROUP = 5
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val random = SecureRandom()

    fun generate(): String {
        val sb = StringBuilder()
        repeat(LENGTH) { sb.append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        return sb.toString()
    }

    /** Upper case, without dashes or spaces. Null when it is not a valid code. */
    fun normalize(input: String): String? {
        val clean = input.uppercase().filter { it.isLetterOrDigit() }
        if (clean.length != LENGTH) return null
        if (clean.any { it !in ALPHABET }) return null
        return clean
    }

    /** "ABCDE-FGHJK-LMNPQ-RSTUV-WXYZ2". */
    fun format(code: String): String = code.chunked(GROUP).joinToString("-")

    /** Group number [index] (0-based) of a normalized code. */
    fun group(code: String, index: Int): String = code.chunked(GROUP).getOrElse(index) { "" }
}
