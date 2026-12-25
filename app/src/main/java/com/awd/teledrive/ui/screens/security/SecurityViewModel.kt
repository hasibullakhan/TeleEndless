package com.awd.teledrive.ui.screens.security

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import com.awd.teledrive.data.secure.DriveKeyRing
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
    private val sharpPreviewManager: com.awd.teledrive.data.repository.SharpPreviewManager,
    private val driveKeyRing: DriveKeyRing
) : ViewModel() {

    private val _isAppLockEnabled = MutableStateFlow(secureSettings.isAppLockEnabled())
    val isAppLockEnabled = _isAppLockEnabled.asStateFlow()

    // Cold start: locked when the lock is on.
    private val _isLocked = MutableStateFlow(_isAppLockEnabled.value)
    val isLocked = _isLocked.asStateFlow()

    private val _lockDelayMs = MutableStateFlow(secureSettings.getAppLockDelayMs())
    /** Chosen time in the background before the app locks again. */
    val lockDelayMs = _lockDelayMs.asStateFlow()

    private var backgroundedAtElapsed = -1L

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
        backgroundedAtElapsed = -1L
    }

    fun unlock() {
        onAuthFinished()
        _isLocked.value = false
    }

    /** Records background timestamp using monotonic [SystemClock.elapsedRealtime] (immune to wall-clock changes, E-03). */
    fun onAppStopped(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        if (!authInProgress) backgroundedAtElapsed = nowElapsedMs
    }

    /** Evaluates background elapsed time using monotonic [SystemClock.elapsedRealtime] (E-03). */
    fun onAppStarted(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        val since = backgroundedAtElapsed
        backgroundedAtElapsed = -1L
        if (authInProgress || since < 0L) return
        val elapsed = nowElapsedMs - since
        if (_isAppLockEnabled.value && (elapsed < 0L || elapsed >= _lockDelayMs.value)) {
            _isLocked.value = true
            secureSessionManager.clearSession()
            sharpPreviewManager.purgeEncryptedPreviews()
            driveKeyRing.purgeRamCache()
        }
    }

    /** Opens the hidden vault session with the app's own encryption key (no password typing). */
    fun openSecureVault() {
        secureSessionManager.setSessionPassword(masterPasswordService.getOrCreateDefaultPassword())
    }

    fun lockSecureMode() {
        secureSessionManager.clearSession()
        sharpPreviewManager.purgeEncryptedPreviews()
        driveKeyRing.purgeRamCache()
    }
}

/** Pure monotonic lock-expiry evaluator used by unit tests and [SecurityViewModel] (E-03). */
object AppLockClockPolicy {
    fun shouldLock(
        isEnabled: Boolean,
        backgroundedAtElapsedMs: Long,
        nowElapsedMs: Long,
        lockDelayMs: Long
    ): Boolean {
        if (!isEnabled || backgroundedAtElapsedMs < 0L) return false
        val elapsed = nowElapsedMs - backgroundedAtElapsedMs
        return elapsed < 0L || elapsed >= lockDelayMs
    }
}
