package com.awd.teledrive.vault

import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException

/** Key derivation settings, stored next to every lock so old blobs stay readable. */
data class KdfParams(val kdfId: Int, val iterations: Int, val memoryKb: Int, val parallelism: Int) {
    companion object {
        const val PBKDF2_SHA256 = 1
        const val ARGON2ID = 2

        /** Password lock: Argon2id, 64 MiB, 3 passes. */
        val PASSWORD_DEFAULT = KdfParams(ARGON2ID, 3, 65536, 1)
        /** Recovery lock: the code already has 125 bits, so a lighter setting is enough. */
        val RECOVERY_DEFAULT = KdfParams(ARGON2ID, 2, 32768, 1)
    }
}

fun interface SecretKdf {
    /** 32 key bytes from a secret and a salt. */
    fun derive(secret: ByteArray, salt: ByteArray, params: KdfParams): ByteArray
}

/** PBKDF2-HMAC-SHA256 (own loop: works on every Android version and in plain JVM tests). */
object Pbkdf2Kdf : SecretKdf {
    override fun derive(secret: ByteArray, salt: ByteArray, params: KdfParams): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(if (secret.isEmpty()) ByteArray(1) else secret, "HmacSHA256"))
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        var u = mac.doFinal()
        val result = u.copyOf()
        for (i in 1 until params.iterations) {
            u = mac.doFinal(u)
            for (j in result.indices) result[j] = (result[j].toInt() xor u[j].toInt()).toByte()
        }
        return result
    }
}

/**
 * The key blob. It holds the vault key locked twice: by the password and by the recovery code.
 * It is safe to store in the cloud (Saved Messages): nobody can open it without the password or the
 * recovery code. How fast a password can be guessed depends on the KDF settings and the password.
 *
 * Layout: "TNVK" | version(1) | vaultId(16) | password slot | recovery slot
 * Slot:   kdfId(1) | iterations(4) | memoryKb(4) | parallelism(4) | salt(16) | nonce(12) | wrapped(48)
 */
class KeyBlob private constructor(
    val vaultId: ByteArray,
    private val passwordSlot: Slot,
    private val recoverySlot: Slot
) {
    private class Slot(
        val params: KdfParams,
        val salt: ByteArray,
        val nonce: ByteArray,
        val wrapped: ByteArray
    )

    fun toBytes(): ByteArray {
        val buf = ByteBuffer.allocate(HEADER + 2 * SLOT_LENGTH)
        buf.put(MAGIC).put(VERSION.toByte()).put(vaultId)
        writeSlot(buf, passwordSlot)
        writeSlot(buf, recoverySlot)
        return buf.array()
    }

    /** The vault key, or null when [password] is wrong. */
    fun unlockWithPassword(password: String, kdf: SecretKdf): ByteArray? =
        unwrap(passwordSlot, SLOT_PASSWORD, password.toByteArray(Charsets.UTF_8), kdf)

    /** The vault key, or null when the recovery code is wrong. [code] must be normalized. */
    fun unlockWithRecovery(code: String, kdf: SecretKdf): ByteArray? =
        unwrap(recoverySlot, SLOT_RECOVERY, code.toByteArray(Charsets.UTF_8), kdf)

    /** Same vault key and recovery lock, new password lock. */
    fun withNewPassword(vaultKey: ByteArray, newPassword: String, kdf: SecretKdf, params: KdfParams = KdfParams.PASSWORD_DEFAULT): KeyBlob =
        KeyBlob(vaultId, wrap(vaultKey, newPassword.toByteArray(Charsets.UTF_8), SLOT_PASSWORD, params, kdf, vaultId), recoverySlot)

    /** Same vault key and password lock, new recovery lock. */
    fun withNewRecoveryCode(vaultKey: ByteArray, newCode: String, kdf: SecretKdf, params: KdfParams = KdfParams.RECOVERY_DEFAULT): KeyBlob =
        KeyBlob(vaultId, passwordSlot, wrap(vaultKey, newCode.toByteArray(Charsets.UTF_8), SLOT_RECOVERY, params, kdf, vaultId))

    private fun unwrap(slot: Slot, slotType: Int, secret: ByteArray, kdf: SecretKdf): ByteArray? {
        return try {
            val kek = kdf.derive(secret, slot.salt, slot.params)
            VaultCrypto.open(kek, slot.nonce + slot.wrapped, aad(vaultId, slotType, slot.params, slot.salt))
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    companion object {
        private val MAGIC = "TNVK".toByteArray(Charsets.US_ASCII)
        private const val VERSION = 1
        private const val VAULT_ID_LENGTH = 16
        private const val HEADER = 4 + 1 + VAULT_ID_LENGTH
        private const val SALT_LENGTH = 16
        private const val WRAPPED_LENGTH = VaultCrypto.KEY_LENGTH + VaultCrypto.TAG_BYTES
        private const val SLOT_LENGTH = 1 + 4 + 4 + 4 + SALT_LENGTH + VaultCrypto.NONCE_LENGTH + WRAPPED_LENGTH
        private const val SLOT_PASSWORD = 0
        private const val SLOT_RECOVERY = 1

        /** A new vault: random vault key plus the blob that locks it. */
        fun create(
            password: String,
            recoveryCode: String,
            kdf: SecretKdf,
            passwordParams: KdfParams = KdfParams.PASSWORD_DEFAULT,
            recoveryParams: KdfParams = KdfParams.RECOVERY_DEFAULT
        ): Pair<KeyBlob, ByteArray> {
            val vaultKey = VaultCrypto.newVaultKey()
            val vaultId = VaultCrypto.randomBytes(VAULT_ID_LENGTH)
            val blob = KeyBlob(
                vaultId,
                wrap(vaultKey, password.toByteArray(Charsets.UTF_8), SLOT_PASSWORD, passwordParams, kdf, vaultId),
                wrap(vaultKey, recoveryCode.toByteArray(Charsets.UTF_8), SLOT_RECOVERY, recoveryParams, kdf, vaultId)
            )
            return blob to vaultKey
        }

        fun parse(bytes: ByteArray): KeyBlob {
            if (bytes.size != HEADER + 2 * SLOT_LENGTH) throw IOException("Not a vault key file")
            val buf = ByteBuffer.wrap(bytes)
            val magic = ByteArray(4).also { buf.get(it) }
            if (!magic.contentEquals(MAGIC)) throw IOException("Not a vault key file")
            val version = buf.get().toInt()
            if (version != VERSION) throw IOException("Unsupported key file version $version")
            val vaultId = ByteArray(VAULT_ID_LENGTH).also { buf.get(it) }
            return KeyBlob(vaultId, readSlot(buf), readSlot(buf))
        }

        private fun wrap(vaultKey: ByteArray, secret: ByteArray, slotType: Int, params: KdfParams, kdf: SecretKdf, vaultId: ByteArray): Slot {
            val salt = VaultCrypto.randomBytes(SALT_LENGTH)
            val kek = kdf.derive(secret, salt, params)
            val sealed = VaultCrypto.seal(kek, vaultKey, aad(vaultId, slotType, params, salt))
            return Slot(
                params,
                salt,
                sealed.copyOfRange(0, VaultCrypto.NONCE_LENGTH),
                sealed.copyOfRange(VaultCrypto.NONCE_LENGTH, sealed.size)
            )
        }

        private fun aad(vaultId: ByteArray, slotType: Int, p: KdfParams, salt: ByteArray): ByteArray =
            ByteBuffer.allocate(4 + 1 + VAULT_ID_LENGTH + 1 + 13 + salt.size)
                .put(MAGIC).put(VERSION.toByte()).put(vaultId).put(slotType.toByte())
                .put(p.kdfId.toByte()).putInt(p.iterations).putInt(p.memoryKb).putInt(p.parallelism)
                .put(salt).array()

        private fun writeSlot(buf: ByteBuffer, s: Slot) {
            buf.put(s.params.kdfId.toByte()).putInt(s.params.iterations).putInt(s.params.memoryKb).putInt(s.params.parallelism)
            buf.put(s.salt).put(s.nonce).put(s.wrapped)
        }

        private fun readSlot(buf: ByteBuffer): Slot {
            val params = KdfParams(buf.get().toInt(), buf.int, buf.int, buf.int)
            if (params.iterations < 1 || params.iterations > 5_000_000 || params.memoryKb < 0 || params.memoryKb > 1_048_576 ||
                params.parallelism < 1 || params.parallelism > 16
            ) throw IOException("Bad key derivation settings")
            val salt = ByteArray(SALT_LENGTH).also { buf.get(it) }
            val nonce = ByteArray(VaultCrypto.NONCE_LENGTH).also { buf.get(it) }
            val wrapped = ByteArray(WRAPPED_LENGTH).also { buf.get(it) }
            return Slot(params, salt, nonce, wrapped)
        }
    }
}
