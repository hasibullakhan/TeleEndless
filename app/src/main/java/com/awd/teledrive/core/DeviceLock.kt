package com.awd.teledrive.core

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * App lock that reuses the phone's own screen lock: fingerprint, face, PIN, pattern or password,
 * whatever the owner already set up. TeleNest stores no PIN or password of its own for this.
 *
 * This is an entry gate for the UI. File encryption keys are not derived from it.
 */
object DeviceLock {

    private const val AUTHENTICATORS = BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    /** True when the phone has a screen lock that can be used to unlock TeleNest. */
    fun isAvailable(context: Context): Boolean {
        val result = try {
            BiometricManager.from(context).canAuthenticate(AUTHENTICATORS)
        } catch (_: Exception) {
            BiometricManager.BIOMETRIC_STATUS_UNKNOWN
        }
        if (result == BiometricManager.BIOMETRIC_SUCCESS) return true
        // Some Android 9/10 builds report an error for DEVICE_CREDENTIAL even with a PIN set.
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return keyguard?.isDeviceSecure == true
    }

    /** True when a fingerprint or face is enrolled, so a "Use fingerprint" option makes sense. */
    fun hasBiometric(context: Context): Boolean = try {
        val manager = BiometricManager.from(context)
        manager.canAuthenticate(BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS ||
            manager.canAuthenticate(BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
    } catch (_: Exception) {
        false
    }

    /**
     * Opens the phone's own PIN / pattern / password screen directly, without the fingerprint sheet.
     * Android 10 and older cannot show that screen on its own through BiometricPrompt, so there the
     * normal sheet is used; it always offers "Use PIN" as well.
     */
    fun authenticateWithCredential(
        activity: FragmentActivity,
        title: String,
        subtitle: String? = null,
        onSuccess: () -> Unit,
        onFailure: (errorCode: Int, message: String) -> Unit
    ) {
        val allowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) DEVICE_CREDENTIAL else AUTHENTICATORS
        show(activity, title, subtitle, allowed, onSuccess, onFailure)
    }

    /**
     * Shows the system unlock sheet. [onSuccess] runs only after the phone confirmed the user.
     * [onFailure] gets the BiometricPrompt error code; cancel codes mean the user closed the sheet.
     */
    fun authenticate(
        activity: FragmentActivity,
        title: String,
        subtitle: String? = null,
        onSuccess: () -> Unit,
        onFailure: (errorCode: Int, message: String) -> Unit
    ) = show(activity, title, subtitle, AUTHENTICATORS, onSuccess, onFailure)

    private fun show(
        activity: FragmentActivity,
        title: String,
        subtitle: String?,
        allowed: Int,
        onSuccess: () -> Unit,
        onFailure: (errorCode: Int, message: String) -> Unit
    ) {
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onFailure(errorCode, errString.toString())
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .apply { if (!subtitle.isNullOrBlank()) setSubtitle(subtitle) }
            .setAllowedAuthenticators(allowed)
            .setConfirmationRequired(false)
            .build()
        try {
            prompt.authenticate(info)
        } catch (e: Exception) {
            onFailure(BiometricPrompt.ERROR_HW_UNAVAILABLE, e.message ?: "Unlock unavailable")
        }
    }

    fun isUserCancel(errorCode: Int): Boolean =
        errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
            errorCode == BiometricPrompt.ERROR_CANCELED ||
            errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
}
