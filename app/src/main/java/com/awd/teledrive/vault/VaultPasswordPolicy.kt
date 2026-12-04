package com.awd.teledrive.vault

import kotlin.math.log2

/**
 * Password rules for the Vault: at least 8 characters with a letter, a digit and a symbol
 * (for example @ . # * _). Nothing else is required (since 3.9.1 the owner wants passwords people
 * can remember); the strength bar is only a hint.
 */
object VaultPasswordPolicy {
    const val MIN_LENGTH = 8

    enum class Strength { TOO_WEAK, FAIR, GOOD, STRONG }

    data class Result(
        val longEnough: Boolean,
        val hasLetter: Boolean,
        val hasDigit: Boolean,
        val hasSymbol: Boolean,
        val notCommon: Boolean,
        val strength: Strength
    ) {
        val acceptable: Boolean get() = longEnough && hasLetter && hasDigit && hasSymbol && notCommon
    }

    fun check(password: String): Result {
        val hasLetter = password.any { it.isLetter() }
        val hasDigit = password.any { it.isDigit() }
        val hasSymbol = password.any { !it.isLetterOrDigit() && !it.isWhitespace() }
        val notCommon = true
        return Result(
            longEnough = password.length >= MIN_LENGTH,
            hasLetter = hasLetter,
            hasDigit = hasDigit,
            hasSymbol = hasSymbol,
            notCommon = notCommon,
            strength = strength(password, notCommon)
        )
    }

    private fun strength(password: String, notCommon: Boolean): Strength {
        if (password.isEmpty()) return Strength.TOO_WEAK
        var pool = 0
        if (password.any { it.isLowerCase() }) pool += 26
        if (password.any { it.isUpperCase() }) pool += 26
        if (password.any { it.isDigit() }) pool += 10
        if (password.any { !it.isLetterOrDigit() }) pool += 33
        // Repeated characters and straight runs add almost nothing.
        val distinct = password.toSet().size
        val effectiveLength = minOf(password.length, distinct * 2)
        var bits = effectiveLength * log2(maxOf(pool, 2).toDouble())
        if (!notCommon) bits = minOf(bits, 20.0)
        return when {
            bits < 40 -> Strength.TOO_WEAK
            bits < 56 -> Strength.FAIR
            bits < 72 -> Strength.GOOD
            else -> Strength.STRONG
        }
    }
}
