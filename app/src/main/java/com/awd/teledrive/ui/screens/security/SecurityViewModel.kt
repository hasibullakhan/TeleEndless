package com.awd.teledrive.ui.screens.security

import androidx.lifecycle.ViewModel
import com.awd.teledrive.data.secure.MasterPasswordService
import com.awd.teledrive.data.secure.SecureSessionManager
import com.awd.teledrive.data.secure.SecureSettings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * App lock state. The lock itself is the phone's screen lock (see DeviceLock); this class only
 * decides when TeleNest is locked. It is off until the owner switches it on in Settings.
 */
@HiltViewModel
class SecurityViewModel @Inject constructor(
    private val masterPasswordService: MasterPasswordService,
    private val secureSettings: SecureSettings,
    private val secureSessionManager: SecureSessionManager,
    private val sharpPreviewManager: com.awd.teledrive.data.repository.SharpPreviewManager
) : ViewModel() {

    private val _isAppLockEnabled = MutableStateFlow(secureSettings.isAppLockEnabled())
    val isAppLockEnabled = _isAppLockEnabled.asStateFlow()

    // Cold start: locked when the lock is on.
    private val _isLocked = MutableStateFlow(_isAppLockEnabled.value)
    val isLocked = _isLocked.asStateFlow()

    private val _lockDelayMs = MutableStateFlow(secureSettings.getAppLockDelayMs())
    /** Chosen time in the background before the app locks again. */
    val lockDelayMs = _lockDelayMs.asStateFlow()

    private var backgroundedAt = 0L

    // While the system unlock sheet (or PIN screen) is open the app counts as stopped;
    // that must never re-lock the app right after a successful unlock.
    @Volatile
    private var authInProgress = false

    val isSecureModeActive = secureSessionManager.decryptedPassword.map { it != null }

    fun setAppLockEnabled(enabled: Boolean) {
        secureSettings.setAppLockEnabled(enabled)
        _isAppLockEnabled.value = enabled
        if (!enabled) _isLocked.value = false
    }

    fun setLockDelayMs(ms: Long) {
        secureSettings.setAppLockDelayMs(ms)
        _lockDelayMs.value = secureSettings.getAppLockDelayMs()
    }

    fun onAuthStarted() {
        authInProgress = true
    }

    fun onAuthFinished() {
        authInProgress = false
        backgroundedAt = 0L
    }

    fun unlock() {
        onAuthFinished()
        _isLocked.value = false
    }

    fun onAppStopped(now: Long = System.currentTimeMillis()) {
        if (!authInProgress) backgroundedAt = now
    }

    fun onAppStarted(now: Long = System.currentTimeMillis()) {
        val since = backgroundedAt
        backgroundedAt = 0L
        if (authInProgress || since == 0L) return
        if (_isAppLockEnabled.value && now - since >= _lockDelayMs.value) {
            _isLocked.value = true
            secureSessionManager.clearSession()
            sharpPreviewManager.purgeEncryptedPreviews()
        }
    }

    /** Opens the hidden vault session with the app's own encryption key (no password typing). */
    fun openSecureVault() {
        secureSessionManager.setSessionPassword(masterPasswordService.getOrCreateDefaultPassword())
    }

    fun lockSecureMode() {
        secureSessionManager.clearSession()
        sharpPreviewManager.purgeEncryptedPreviews()
    }

}
