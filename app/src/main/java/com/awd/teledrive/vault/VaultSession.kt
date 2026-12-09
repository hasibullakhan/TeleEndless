package com.awd.teledrive.vault

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** The keys of an open vault. Only alive while the vault is unlocked. */
class VaultKeys(val vaultKey: ByteArray) {
    val fileKey: ByteArray = VaultCrypto.subKey(vaultKey, "file")
    val metaKey: ByteArray = VaultCrypto.subKey(vaultKey, "meta")
    val indexKey: ByteArray = VaultCrypto.subKey(vaultKey, "index")
    val thumbKey: ByteArray = VaultCrypto.subKey(vaultKey, "thumb")

    fun wipe() {
        vaultKey.fill(0)
        fileKey.fill(0)
        metaKey.fill(0)
        indexKey.fill(0)
        thumbKey.fill(0)
    }
}

/**
 * Whether the vault is open, and for how long it stays open. Keys live only in memory.
 *
 * The vault locks when the user leaves it, and when the app has been in the background for
 * [LOCK_AFTER_MS]. Decrypted temporary files are deleted at every lock and at every app start.
 */
@Singleton
class VaultSession @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        const val LOCK_AFTER_MS = 60_000L
        private const val TEMP_DIR = "vault_tmp"
    }

    @Volatile
    private var keys: VaultKeys? = null

    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    private var backgroundedAt = 0L

    /** While a picker or the system sheet is open the app is stopped, but the vault must stay open. */
    @Volatile
    var holdAutoLock = false

    @Volatile
    private var screenOpen = false

    @Volatile
    private var allowScreenshots = false

    private val _windowSecure = MutableStateFlow(false)
    /** True when screenshots and the recent-apps preview must be blocked right now. */
    val windowSecure: StateFlow<Boolean> = _windowSecure.asStateFlow()

    fun currentKeys(): VaultKeys? = keys

    fun unlock(vaultKey: ByteArray) {
        keys?.wipe()
        keys = VaultKeys(vaultKey)
        _unlocked.value = true
        recomputeSecure()
    }

    fun lock() {
        keys?.wipe()
        keys = null
        _unlocked.value = false
        deleteTempFiles()
        recomputeSecure()
    }

    /** True while the Vault screen is on display (also while a Vault file is open in a viewer). */
    fun isScreenOpen(): Boolean = screenOpen

    fun setScreenOpen(open: Boolean) {
        screenOpen = open
        recomputeSecure()
    }

    /** Lets a screen inside the open Vault allow screenshots (the new recovery code dialog). */
    fun setAllowScreenshots(allow: Boolean) {
        allowScreenshots = allow
        recomputeSecure()
    }

    private fun recomputeSecure() {
        // Screenshots are blocked only while the Vault is open (files visible). Setup, password and
        // recovery-code screens allow them: the owner wants people to be able to keep the password.
        // Only while the Vault screen is open: after leaving it the rest of the app always allows them.
        _windowSecure.value = keys != null && screenOpen && !allowScreenshots
    }

    fun onAppStopped(now: Long = android.os.SystemClock.elapsedRealtime()) {
        if (!holdAutoLock) backgroundedAt = now
    }

    fun onAppStarted(now: Long = android.os.SystemClock.elapsedRealtime()) {
        val since = backgroundedAt
        backgroundedAt = 0L
        if (holdAutoLock || since == 0L) return
        if (keys != null && (now < since || now - since >= LOCK_AFTER_MS)) lock()
    }

    fun tempDir(): File = File(context.cacheDir, TEMP_DIR).also { it.mkdirs() }

    fun deleteTempFiles() {
        try {
            File(context.cacheDir, TEMP_DIR).deleteRecursively()
        } catch (_: Exception) {
        }
    }
}
