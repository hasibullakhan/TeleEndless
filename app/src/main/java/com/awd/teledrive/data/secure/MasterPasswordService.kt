package com.awd.teledrive.data.secure

import android.util.Log
import com.lambdapioneer.argon2kt.Argon2Kt
import com.lambdapioneer.argon2kt.Argon2Mode
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MasterPasswordService @Inject constructor(
    private val secureSettings: SecureSettings
) {
    private var argon2Kt: Argon2Kt? = try {
        Argon2Kt()
    } catch (e: UnsatisfiedLinkError) {
        Log.e("MasterPasswordService", "Argon2Kt native library failed to load", e)
        null
    } catch (e: Exception) {
        Log.e("MasterPasswordService", "Argon2Kt initialization failed", e)
        null
    }
    
    private val saltKey = "master_password_salt"
    private val hashKey = "master_password_hash"
    private val rawKey = "master_password_raw"

    fun isPasswordSet(): Boolean {
        return secureSettings.getString(hashKey) != null || secureSettings.getString(rawKey) != null
    }

    fun setPassword(password: String) {
        val salt = generateSalt()
        val hash = hashPassword(password, salt) ?: sha256Fallback(password, salt)
        secureSettings.saveString(saltKey, bytesToHex(salt))
        secureSettings.saveString(hashKey, hash)
        secureSettings.saveString(rawKey, password)
    }

    fun getStoredPassword(): String? {
        return secureSettings.getString(rawKey)
    }

    fun getOrCreateDefaultPassword(): String {
        val existing = secureSettings.getString(rawKey)
        if (!existing.isNullOrEmpty()) return existing
        val defaultPass = LEGACY_DEFAULT_PASSWORD
        setPassword(defaultPass)
        return defaultPass
    }

    /**
     * The built-in password every install used before 3.12.0. New Drive files use the account's own
     * key ([DriveKeyRing]); this one is only kept so older files still open.
     */
    fun legacyDefaultPassword(): String = LEGACY_DEFAULT_PASSWORD

    fun verifyPassword(password: String): Boolean {
        val saltHex = secureSettings.getString(saltKey) ?: return false
        val storedHash = secureSettings.getString(hashKey) ?: return false
        val salt = hexToBytes(saltHex) ?: return false
        val computedHash = when {
            storedHash.startsWith("pbkdf2$") -> pbkdf2Fallback(password, salt)
            storedHash.startsWith("\$argon2") -> hashPassword(password, salt) ?: pbkdf2Fallback(password, salt)
            else -> legacySha256Fallback(password, salt)
        }
        val hashMatched = constantTimeEquals(computedHash, storedHash)
        val rawStored = secureSettings.getString(rawKey)
        val rawMatched = rawStored != null && constantTimeEquals(rawStored, password)
        val matched = hashMatched || rawMatched
        if (matched) {
            secureSettings.saveString(rawKey, password)
        }
        return matched
    }

    private fun sha256Fallback(password: String, salt: ByteArray): String = pbkdf2Fallback(password, salt)

    private fun hashPassword(password: String, salt: ByteArray): String? {
        val argon = argon2Kt ?: return sha256Fallback(password, salt)
        return try {
            val result = argon.hash(
                mode = Argon2Mode.ARGON2_ID,
                password = password.toByteArray(),
                salt = salt,
                tCostInIterations = 2,
                mCostInKibibyte = 65536,
                parallelism = 1
            )
            result.encodedOutputAsString()
        } catch (e: Exception) {
            Log.e("MasterPasswordService", "Hashing failed, using SHA-256 fallback", e)
            sha256Fallback(password, salt)
        }
    }

    private fun generateSalt(): ByteArray {
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        return salt
    }

    internal companion object {
        const val LEGACY_DEFAULT_PASSWORD = "TeleDrive_Default_Master_Key_2026"

        fun constantTimeEquals(a: String, b: String): Boolean =
            java.security.MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

        fun legacySha256Fallback(password: String, salt: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digest.update(salt)
            val hashed = digest.digest(password.toByteArray(Charsets.UTF_8))
            return bytesToHex(hashed)
        }

        fun pbkdf2Fallback(password: String, salt: ByteArray): String {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            val keyBytes = password.toByteArray(Charsets.UTF_8)
            mac.init(javax.crypto.spec.SecretKeySpec(if (keyBytes.isEmpty()) ByteArray(1) else keyBytes, "HmacSHA256"))
            mac.update(salt)
            mac.update(byteArrayOf(0, 0, 0, 1))
            var u = mac.doFinal()
            val result = u.copyOf()
            for (i in 1 until 100_000) {
                u = mac.doFinal(u)
                for (j in result.indices) result[j] = (result[j].toInt() xor u[j].toInt()).toByte()
            }
            return "pbkdf2$" + bytesToHex(result)
        }

        fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }

        fun hexToBytes(hex: String): ByteArray? {
            if (hex.isEmpty()) return ByteArray(0)
            if (hex.length % 2 != 0) return null
            val bytes = ByteArray(hex.length / 2)
            for (i in 0 until hex.length step 2) {
                val parsed = hex.substring(i, i + 2).toIntOrNull(16) ?: return null
                bytes[i / 2] = parsed.toByte()
            }
            return bytes
        }
    }
}
