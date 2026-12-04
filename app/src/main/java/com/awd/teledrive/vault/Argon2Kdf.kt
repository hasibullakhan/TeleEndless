package com.awd.teledrive.vault

import com.lambdapioneer.argon2kt.Argon2Kt
import com.lambdapioneer.argon2kt.Argon2Mode

/**
 * The key derivation used on the phone: Argon2id when the native library loads, otherwise
 * PBKDF2 (same blob format). The KDF id stored in each lock decides which one opens it. Every
 * supported phone ships the Argon2 library, so the PBKDF2 path is only a safety net.
 */
object VaultKdf : SecretKdf {
    private val argon: Argon2Kt? = try {
        Argon2Kt()
    } catch (_: Throwable) {
        null
    }

    /** True when new locks can use Argon2id. */
    val argon2Available: Boolean get() = argon != null

    /** KDF settings for new locks on this phone. */
    fun passwordParams(): KdfParams =
        if (argon != null) KdfParams.PASSWORD_DEFAULT else KdfParams(KdfParams.PBKDF2_SHA256, 600_000, 0, 1)

    fun recoveryParams(): KdfParams =
        if (argon != null) KdfParams.RECOVERY_DEFAULT else KdfParams(KdfParams.PBKDF2_SHA256, 200_000, 0, 1)

    override fun derive(secret: ByteArray, salt: ByteArray, params: KdfParams): ByteArray = when (params.kdfId) {
        KdfParams.PBKDF2_SHA256 -> Pbkdf2Kdf.derive(secret, salt, params)
        KdfParams.ARGON2ID -> {
            val a = argon ?: throw IllegalStateException("Argon2 is not available on this phone")
            a.hash(
                mode = Argon2Mode.ARGON2_ID,
                password = secret,
                salt = salt,
                tCostInIterations = params.iterations,
                mCostInKibibyte = params.memoryKb,
                parallelism = params.parallelism
            ).rawHashAsByteArray()
        }
        else -> throw IllegalStateException("Unknown key derivation ${params.kdfId}")
    }
}
