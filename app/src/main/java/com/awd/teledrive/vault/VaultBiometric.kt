package com.awd.teledrive.vault

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Fingerprint shortcut. The vault key is locked by a hardware key that only a fingerprint can use
 * (tied to this phone). The password and the recovery code still work everywhere.
 * A new fingerprint on the phone invalidates the key, and the vault then asks for the password.
 */
object VaultBiometric {
    private const val AUTH = BiometricManager.Authenticators.BIOMETRIC_STRONG

    fun isAvailable(context: Context): Boolean = try {
        BiometricManager.from(context).canAuthenticate(AUTH) == BiometricManager.BIOMETRIC_SUCCESS
    } catch (_: Exception) {
        false
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun getOrCreateKey(alias: String): SecretKey {
        (keyStore().getKey(alias, null) as? SecretKey)?.let { return it }
        val builder = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(builder.build())
        return gen.generateKey()
    }

    fun deleteKey(alias: String) {
        try { keyStore().deleteEntry(alias) } catch (_: Exception) {}
    }

    /** A cipher that locks the vault key once the fingerprint is shown. */
    fun encryptCipher(alias: String): Cipher? = try {
        deleteKey(alias)
        Cipher.getInstance("AES/GCM/NoPadding").also { it.init(Cipher.ENCRYPT_MODE, getOrCreateKey(alias)) }
    } catch (_: Exception) {
        null
    }

    /** A cipher that opens the locked vault key, or null when the fingerprint key is gone or invalid. */
    fun decryptCipher(alias: String, iv: ByteArray): Cipher? = try {
        Cipher.getInstance("AES/GCM/NoPadding").also { it.init(Cipher.DECRYPT_MODE, getOrCreateExisting(alias), GCMParameterSpec(128, iv)) }
    } catch (_: KeyPermanentlyInvalidatedException) {
        null
    } catch (_: Exception) {
        null
    }

    private fun getOrCreateExisting(alias: String): SecretKey =
        keyStore().getKey(alias, null) as? SecretKey ?: throw IllegalStateException("No fingerprint key")

    /** Shows the fingerprint sheet for [cipher]. [onSuccess] gets the cipher, ready for one doFinal. */
    fun authenticate(
        activity: FragmentActivity,
        cipher: Cipher,
        title: String,
        subtitle: String?,
        negativeText: String,
        onSuccess: (Cipher) -> Unit,
        onError: (code: Int, message: String) -> Unit
    ) {
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val c = result.cryptoObject?.cipher
                    if (c != null) onSuccess(c) else onError(BiometricPrompt.ERROR_VENDOR, "No cipher")
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onError(errorCode, errString.toString())
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .apply { if (!subtitle.isNullOrBlank()) setSubtitle(subtitle) }
            .setAllowedAuthenticators(AUTH)
            .setNegativeButtonText(negativeText)
            .setConfirmationRequired(false)
            .build()
        try {
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
        } catch (e: Exception) {
            onError(BiometricPrompt.ERROR_HW_UNAVAILABLE, e.message ?: "Fingerprint unavailable")
        }
    }
}
