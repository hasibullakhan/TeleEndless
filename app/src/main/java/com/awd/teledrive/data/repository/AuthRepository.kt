package com.awd.teledrive.data.repository

import android.content.Context
import android.util.Log
import com.awd.teledrive.core.Config
import com.awd.teledrive.core.utils.VersionUtils
import com.awd.teledrive.data.remote.TelegramClient
import com.awd.teledrive.data.secure.SecureSettings
import com.awd.teledrive.di.AccountDatabaseManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class TelegramUserProfile(
    val id: Long = 0L,
    val firstName: String = "",
    val lastName: String = "",
    val username: String = "",
    val phoneNumber: String = "",
    val bio: String = "",
    val isPremium: Boolean = false,
    val avatarPath: String? = null,
    val slotId: String = "default",
    val lastActiveAt: Long = 0L
) {
    val fullName: String
        get() = listOf(firstName.trim(), lastName.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifEmpty { if (phoneNumber.isNotBlank()) formattedPhone else "Telegram User" }

    val formattedPhone: String
        get() = if (phoneNumber.isNotBlank()) {
            if (phoneNumber.startsWith("+")) phoneNumber else "+$phoneNumber"
        } else ""
}

@Singleton
class AuthRepository @Inject constructor(
    private val telegramClient: TelegramClient,
    private val secureSettings: SecureSettings,
    private val settingsRepository: SettingsRepository,
    private val accountDatabaseManager: AccountDatabaseManager,
    private val gallerySettingsStore: com.awd.teledrive.gallery.GallerySettingsStore,
    private val vaultLocalStore: com.awd.teledrive.vault.VaultLocalStore,
    private val galleryCloudState: dagger.Lazy<com.awd.teledrive.gallery.GalleryCloudState>,
    private val driveKeyRing: dagger.Lazy<com.awd.teledrive.data.secure.DriveKeyRing>,
    private val driveRepository: dagger.Lazy<DriveRepository>,
    private val vaultManager: dagger.Lazy<com.awd.teledrive.vault.VaultManager>,
    @param:ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val accountsPrefs = context.getSharedPreferences("teledrive_accounts_store", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _authState = MutableStateFlow<TdApi.AuthorizationState?>(null)
    val authState = _authState.asStateFlow()

    private val _authError = MutableStateFlow<String?>(null)
    val authError = _authError.asStateFlow()

    private val _userProfile = MutableStateFlow<TelegramUserProfile?>(null)
    val userProfile = _userProfile.asStateFlow()

    private val _savedAccounts = MutableStateFlow<List<TelegramUserProfile>>(emptyList())
    val savedAccounts: StateFlow<List<TelegramUserProfile>> = _savedAccounts.asStateFlow()

    private val _activeSlotId = MutableStateFlow("default")
    val activeSlotId: StateFlow<String> = _activeSlotId.asStateFlow()

    private val _isAddingNewAccount = MutableStateFlow(false)
    val isAddingNewAccount: StateFlow<Boolean> = _isAddingNewAccount.asStateFlow()

    private var previousSlotBeforeAdd: String? = null
    private val trackedAvatarBySlot = ConcurrentHashMap<String, Int>()
    private val tdlibParamsSentBySlot = ConcurrentHashMap<String, Pair<Int, String>>()
    private val pendingPhoneBySlot = ConcurrentHashMap<String, String>()
    private val phoneBeingSentBySlot = ConcurrentHashMap<String, String>()
    private val codeSubmissionInFlightBySlot = ConcurrentHashMap.newKeySet<String>()
    private val passwordSubmissionInFlightBySlot = ConcurrentHashMap.newKeySet<String>()

    companion object {
        private const val KEY_SAVED_ACCOUNTS = "saved_accounts_json"
        private const val KEY_ACTIVE_SLOT = "active_account_slot"
        /** Longest wait for Telegram to confirm a logout before the account's local data is removed anyway. */
        private const val LOGOUT_WAIT_MS = 15_000L
    }

    fun getApiId(slotId: String = _activeSlotId.value): Int {
        val cleanSlot = slotId.ifBlank { "default" }
        val slotStored = secureSettings.getInt("api_id_$cleanSlot", 0)
        if (slotStored != 0) return slotStored
        if (cleanSlot == "default") {
            val legacyStored = secureSettings.getInt("api_id", 0)
            if (legacyStored != 0) return legacyStored
            if (secureSettings.getBoolean("api_explicitly_cleared", false)) return 0
            return Config.API_ID
        }
        return 0
    }

    fun getApiHash(slotId: String = _activeSlotId.value): String {
        val cleanSlot = slotId.ifBlank { "default" }
        val slotStored = secureSettings.getString("api_hash_$cleanSlot", "")
        if (!slotStored.isNullOrEmpty()) return slotStored
        if (cleanSlot == "default") {
            val legacyStored = secureSettings.getString("api_hash", "")
            if (!legacyStored.isNullOrEmpty()) return legacyStored
            if (secureSettings.getBoolean("api_explicitly_cleared", false)) return ""
            return Config.API_HASH
        }
        return ""
    }

    init {
        loadSavedAccountsFromPrefs()
        val initialSlot = accountsPrefs.getString(KEY_ACTIVE_SLOT, "default")?.takeIf { it.isNotBlank() } ?: "default"
        _activeSlotId.value = initialSlot
        accountDatabaseManager.switchAccountSlot(initialSlot)
        telegramClient.switchSlot(initialSlot)
        _userProfile.value = _savedAccounts.value.find { it.slotId == initialSlot }

        scope.launch {
            telegramClient.slotUpdates.collect { slotUpdate ->
                val slot = slotUpdate.slotId
                val update = slotUpdate.update
                when (update) {
                    is TdApi.UpdateAuthorizationState -> {
                        if (slot in removingSlots) return@collect
                        if (slot == _activeSlotId.value) {
                            _authState.value = update.authorizationState
                        }
                        handleAuthorizationStateForSlot(slot, update.authorizationState)
                    }
                    is TdApi.UpdateFile -> {
                        val file = update.file
                        val trackedId = trackedAvatarBySlot[slot] ?: 0
                        val avatarPath = file.local.path
                        if (trackedId != 0 && file.id == trackedId && !avatarPath.isNullOrEmpty()) {
                            scope.launch {
                                if (File(avatarPath).exists()) {
                                    val persistedPath = persistAvatarFile(slot, avatarPath)
                                    updateSavedAccountAvatar(slot, persistedPath)
                                    if (slot == _activeSlotId.value) {
                                        _userProfile.value = _userProfile.value?.copy(avatarPath = persistedPath)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        telegramClient.sendToSlot(initialSlot, TdApi.GetAuthorizationState()) { result ->
            if (result is TdApi.AuthorizationState && _activeSlotId.value == initialSlot) {
                _authState.value = result
                handleAuthorizationStateForSlot(initialSlot, result)
            }
        }
    }

    private fun loadSavedAccountsFromPrefs() {
        try {
            val raw = accountsPrefs.getString(KEY_SAVED_ACCOUNTS, null)
            if (!raw.isNullOrBlank()) {
                val decoded = json.decodeFromString<List<TelegramUserProfile>>(raw)
                _savedAccounts.value = decoded.distinctBy { if (it.id != 0L) "id_${it.id}" else "slot_${it.slotId}" }
            }
        } catch (e: Exception) {
            Log.e("AuthRepository", "Failed to load saved accounts: ${e.message}")
        }
    }

    private fun saveAccountsToPrefs(accounts: List<TelegramUserProfile>) {
        try {
            val clean = accounts
                .filter { it.id != 0L || it.phoneNumber.isNotBlank() || it.firstName.isNotBlank() }
                .distinctBy { if (it.id != 0L) "id_${it.id}" else "slot_${it.slotId}" }
            _savedAccounts.value = clean
            accountsPrefs.edit()
                .putString(KEY_SAVED_ACCOUNTS, json.encodeToString(clean))
                .apply()
        } catch (e: Exception) {
            Log.e("AuthRepository", "Failed to save accounts: ${e.message}")
        }
    }

    private fun persistAvatarFile(slotId: String, sourcePath: String): String {
        return try {
            val src = File(sourcePath)
            if (!src.exists()) return sourcePath
            val avatarsDir = File(context.filesDir, "account_avatars").apply { mkdirs() }
            val dest = File(avatarsDir, "avatar_${slotId}.jpg")
            src.copyTo(dest, overwrite = true)
            dest.absolutePath
        } catch (_: Exception) {
            sourcePath
        }
    }

    private fun updateSavedAccountAvatar(slotId: String, avatarPath: String) {
        val current = _savedAccounts.value.toMutableList()
        val idx = current.indexOfFirst { it.slotId == slotId }
        if (idx >= 0) {
            current[idx] = current[idx].copy(avatarPath = avatarPath)
            saveAccountsToPrefs(current)
        }
    }

    private fun upsertSavedAccount(profile: TelegramUserProfile) {
        val current = _savedAccounts.value.toMutableList()
        // Remove any existing entry with the same slotId or same non-zero Telegram user ID
        val existingForUser = current.find { it.slotId == profile.slotId || (profile.id != 0L && it.id == profile.id) }
        val mergedAvatar = profile.avatarPath ?: existingForUser?.avatarPath
        val mergedBio = profile.bio.ifBlank { existingForUser?.bio.orEmpty() }
        val finalProfile = profile.copy(
            avatarPath = mergedAvatar,
            bio = mergedBio,
            lastActiveAt = System.currentTimeMillis()
        )
        val existingIdx = current.indexOfFirst { it.slotId == profile.slotId }
        if (existingIdx >= 0) {
            current[existingIdx] = finalProfile
        } else {
            current.add(finalProfile)
        }
        // Deduplicate by Telegram user ID while keeping the current slotId if user logged into same account
        val deduplicated = current
            .sortedByDescending { if (it.slotId == profile.slotId) Long.MAX_VALUE else it.lastActiveAt }
            .distinctBy { if (it.id != 0L) "id_${it.id}" else "slot_${it.slotId}" }
        saveAccountsToPrefs(deduplicated)
    }

    fun fetchUserProfile(slotId: String = _activeSlotId.value) {
        telegramClient.sendToSlot(slotId, TdApi.GetMe()) { result ->
            if (result is TdApi.User) {
                val activeUsername = result.usernames?.activeUsernames?.firstOrNull().orEmpty()
                val photoFile = result.profilePhoto?.big ?: result.profilePhoto?.small
                var localAvatarPath = photoFile?.local?.path?.takeIf { it.isNotEmpty() && File(it).exists() }
                    ?.let { persistAvatarFile(slotId, it) }
                    ?: _savedAccounts.value.find { it.slotId == slotId }?.avatarPath?.takeIf { File(it).exists() }

                if (photoFile != null && photoFile.id != 0 && (localAvatarPath == null || !File(localAvatarPath).exists())) {
                    trackedAvatarBySlot[slotId] = photoFile.id
                    telegramClient.sendToSlot(slotId, TdApi.DownloadFile(photoFile.id, 1, 0, 0, true)) { dlResult ->
                        if (dlResult is TdApi.File && !dlResult.local.path.isNullOrEmpty() && File(dlResult.local.path).exists()) {
                            val persisted = persistAvatarFile(slotId, dlResult.local.path)
                            updateSavedAccountAvatar(slotId, persisted)
                            if (_activeSlotId.value == slotId) {
                                _userProfile.value = _userProfile.value?.copy(avatarPath = persisted)
                            }
                        }
                    }
                }

                val existingBio = _savedAccounts.value.find { it.slotId == slotId }?.bio
                    ?: (_userProfile.value?.takeIf { it.slotId == slotId }?.bio).orEmpty()

                val profile = TelegramUserProfile(
                    id = result.id,
                    firstName = result.firstName.orEmpty(),
                    lastName = result.lastName.orEmpty(),
                    username = activeUsername,
                    phoneNumber = result.phoneNumber.orEmpty(),
                    bio = existingBio,
                    isPremium = result.isPremium,
                    avatarPath = localAvatarPath,
                    slotId = slotId,
                    lastActiveAt = System.currentTimeMillis()
                )

                // Check if user logged into an account that is already saved in another slot!
                val duplicateSlotAccount = _savedAccounts.value.find {
                    it.id == result.id && it.slotId != slotId && result.id != 0L
                }
                if (duplicateSlotAccount != null && _isAddingNewAccount.value) {
                    // Automatically switch to the existing slot, log out the duplicate Telegram session, and clean up storage
                    val existingSlot = duplicateSlotAccount.slotId
                    switchToAccount(existingSlot)
                    if (removingSlots.add(slotId)) {
                        scope.launch {
                            val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
                            val watcher = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                telegramClient.slotUpdates.collect { u ->
                                    if (u.slotId == slotId && (u.update as? TdApi.UpdateAuthorizationState)?.authorizationState is TdApi.AuthorizationStateClosed) {
                                        closed.complete(Unit)
                                    }
                                }
                            }
                            val loggedOut = kotlinx.coroutines.CompletableDeferred<Unit>()
                            telegramClient.sendToSlot(slotId, TdApi.LogOut()) { loggedOut.complete(Unit) }
                            kotlinx.coroutines.withTimeoutOrNull(LOGOUT_WAIT_MS) {
                                loggedOut.await()
                                closed.await()
                            }
                            watcher.cancel()
                            telegramClient.blockSlot(slotId)
                            try {
                                cleanupSlotStorage(slotId)
                            } finally {
                                telegramClient.unblockSlot(slotId)
                                removingSlots.remove(slotId)
                            }
                        }
                    }
                    return@sendToSlot
                }

                upsertSavedAccount(profile)
                if (_activeSlotId.value == slotId) {
                    _userProfile.value = profile
                    _isAddingNewAccount.value = false
                    previousSlotBeforeAdd = null
                }

                telegramClient.sendToSlot(slotId, TdApi.GetUserFullInfo(result.id)) { fullResult ->
                    if (fullResult is TdApi.UserFullInfo) {
                        val bioText = fullResult.bio?.text.orEmpty()
                        val updated = (_userProfile.value?.takeIf { it.slotId == slotId } ?: profile).copy(bio = bioText)
                        upsertSavedAccount(updated)
                        if (_activeSlotId.value == slotId) {
                            _userProfile.value = updated
                        }
                    }
                }
            }
        }
    }

    /**
     * Accounts being removed: their TDLib client is logging out and their files are deleted next.
     * Their state updates are ignored (they must not move the login screen or restart the client).
     */
    private val removingSlots = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun getTdlibDirectoryForSlot(slotId: String): String {
        val clean = slotId.ifBlank { "default" }
        val dirName = if (clean == "default") "tdlib" else "tdlib_$clean"
        return File(context.filesDir, dirName).absolutePath
    }

    private fun handleAuthorizationStateForSlot(slotId: String, state: TdApi.AuthorizationState) {
        when (state) {
            is TdApi.AuthorizationStateReady -> {
                pendingPhoneBySlot.remove(slotId)
                phoneBeingSentBySlot.remove(slotId)
                codeSubmissionInFlightBySlot.remove(slotId)
                passwordSubmissionInFlightBySlot.remove(slotId)
                if (slotId == _activeSlotId.value) {
                    _authError.value = null
                    _isAddingNewAccount.value = false
                    previousSlotBeforeAdd = null
                }
                fetchUserProfile(slotId)
            }
            is TdApi.AuthorizationStateWaitCode -> {
                pendingPhoneBySlot.remove(slotId)
                phoneBeingSentBySlot.remove(slotId)
                codeSubmissionInFlightBySlot.remove(slotId)
                if (slotId == _activeSlotId.value) {
                    _authError.value = null
                }
            }
            is TdApi.AuthorizationStateWaitPassword -> {
                pendingPhoneBySlot.remove(slotId)
                phoneBeingSentBySlot.remove(slotId)
                codeSubmissionInFlightBySlot.remove(slotId)
                passwordSubmissionInFlightBySlot.remove(slotId)
                if (slotId == _activeSlotId.value) {
                    _authError.value = null
                }
            }
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                phoneBeingSentBySlot.remove(slotId)
                val slotHasSavedAccount = _savedAccounts.value.any { it.slotId == slotId }
                val hasPendingPhone = pendingPhoneBySlot.containsKey(slotId)
                val shouldAutoSendParams = isApiConfigured(slotId) &&
                    !secureSettings.getBoolean("api_explicitly_cleared_$slotId", false) &&
                    (slotHasSavedAccount || hasPendingPhone)
                if (shouldAutoSendParams) {
                    sendTdlibParametersForSlot(slotId, getApiId(slotId), getApiHash(slotId))
                }
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                val pendingPhone = pendingPhoneBySlot.remove(slotId)
                if (!pendingPhone.isNullOrBlank()) {
                    setPhoneNumberForSlot(slotId, pendingPhone)
                }
            }
            is TdApi.AuthorizationStateWaitRegistration -> {
                // #32: Never register silently. Let LoginScreen ask for name and show Telegram's Terms.
                pendingPhoneBySlot.remove(slotId)
                phoneBeingSentBySlot.remove(slotId)
                codeSubmissionInFlightBySlot.remove(slotId)
                if (slotId == _activeSlotId.value) {
                    _authError.value = null
                }
            }
            is TdApi.AuthorizationStateClosed -> {
                tdlibParamsSentBySlot.remove(slotId)
                phoneBeingSentBySlot.remove(slotId)
                codeSubmissionInFlightBySlot.remove(slotId)
                passwordSubmissionInFlightBySlot.remove(slotId)
                if (slotId == _activeSlotId.value && !telegramClient.isRecreating(slotId)) {
                    telegramClient.recreateSlotClient(slotId) {
                        telegramClient.sendToSlot(slotId, TdApi.GetAuthorizationState()) { res ->
                            if (res is TdApi.AuthorizationState && _activeSlotId.value == slotId) {
                                _authState.value = res
                                handleAuthorizationStateForSlot(slotId, res)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun isBenignTdlibError(msg: String): Boolean {
        return msg.contains("Unexpected setTdlibParameters", ignoreCase = true) ||
            msg.contains("Another authorization query has started", ignoreCase = true)
    }

    private fun sendTdlibParametersForSlot(
        slotId: String,
        apiId: Int,
        apiHash: String,
        onSuccess: (() -> Unit)? = null
    ) {
        val cleanSlot = slotId.ifBlank { "default" }
        val targetCreds = apiId to apiHash
        if (tdlibParamsSentBySlot[cleanSlot] == targetCreds) {
            onSuccess?.invoke()
            return
        }
        tdlibParamsSentBySlot[cleanSlot] = targetCreds

        val parameters = TdApi.SetTdlibParameters(
            false,
            getTdlibDirectoryForSlot(cleanSlot),
            "",
            null,
            true,
            true,
            true,
            false,
            apiId,
            apiHash,
            "en",
            android.os.Build.MODEL,
            android.os.Build.VERSION.RELEASE,
            VersionUtils.getVersionName(context)
        )

        telegramClient.sendToSlot(cleanSlot, parameters) { result ->
            if (result is TdApi.Error) {
                val msg = result.message.orEmpty()
                if (isBenignTdlibError(msg)) {
                    // TDLib already accepted parameters or is processing authorization; treat as benign success
                    if (cleanSlot == _activeSlotId.value) {
                        _authError.value = null
                    }
                    onSuccess?.invoke()
                } else if (msg.contains("Can't lock file", ignoreCase = true) || msg.contains("already in use", ignoreCase = true)) {
                    Log.w("AuthRepository", "Transient file lock on slot $cleanSlot, auto-retrying in 350ms...")
                    scope.launch {
                        kotlinx.coroutines.delay(350)
                        telegramClient.recreateSlotClient(cleanSlot) {
                            telegramClient.sendToSlot(cleanSlot, parameters) { retryResult ->
                                if (retryResult is TdApi.Error) {
                                    val retryMsg = retryResult.message.orEmpty()
                                    if (isBenignTdlibError(retryMsg)) {
                                        if (cleanSlot == _activeSlotId.value) _authError.value = null
                                        onSuccess?.invoke()
                                    } else {
                                        tdlibParamsSentBySlot.remove(cleanSlot)
                                        pendingPhoneBySlot.remove(cleanSlot)
                                        if (cleanSlot == _activeSlotId.value) {
                                            _authError.value = retryMsg
                                        }
                                    }
                                } else {
                                    if (cleanSlot == _activeSlotId.value) {
                                        _authError.value = null
                                        settingsRepository.applyCacheSettings()
                                    }
                                    onSuccess?.invoke()
                                }
                            }
                        }
                    }
                } else {
                    tdlibParamsSentBySlot.remove(cleanSlot)
                    pendingPhoneBySlot.remove(cleanSlot)
                    if (cleanSlot == _activeSlotId.value) {
                        _authError.value = msg
                    }
                }
            } else {
                if (cleanSlot == _activeSlotId.value) {
                    _authError.value = null
                    settingsRepository.applyCacheSettings()
                }
                onSuccess?.invoke()
            }
        }
    }

    fun switchToAccount(targetSlotId: String, onSwitched: (() -> Unit)? = null) {
        val cleanSlot = targetSlotId.ifBlank { "default" }
        _authError.value = null
        _isAddingNewAccount.value = false
        previousSlotBeforeAdd = null

        accountsPrefs.edit().putString(KEY_ACTIVE_SLOT, cleanSlot).apply()
        _activeSlotId.value = cleanSlot

        // Immediately update userProfile from savedAccounts so UI reflects the switched account in 0ms
        val cachedProfile = _savedAccounts.value.find { it.slotId == cleanSlot }
        if (cachedProfile != null) {
            _userProfile.value = cachedProfile
            upsertSavedAccount(cachedProfile)
        } else {
            _userProfile.value = null
        }

        // Switch underlying Room Database & TDLib Client
        accountDatabaseManager.switchAccountSlot(cleanSlot)
        telegramClient.switchSlot(cleanSlot)

        // Check TDLib authorization state for targetSlot
        telegramClient.sendToSlot(cleanSlot, TdApi.GetAuthorizationState()) { result ->
            if (result is TdApi.AuthorizationState && _activeSlotId.value == cleanSlot) {
                _authState.value = result
                handleAuthorizationStateForSlot(cleanSlot, result)
            }
        }
        onSwitched?.invoke()
    }

    fun startAddNewAccount() {
        val currentSlot = _activeSlotId.value
        if (!_isAddingNewAccount.value) {
            previousSlotBeforeAdd = currentSlot
        }
        val newSlotId = "acc_${System.currentTimeMillis()}"
        _authError.value = null
        _isAddingNewAccount.value = true
        _userProfile.value = null
        _activeSlotId.value = newSlotId
        accountsPrefs.edit().putString(KEY_ACTIVE_SLOT, newSlotId).apply()

        // Switch Database and TDLib client to the fresh slot without pre-filling old credentials
        accountDatabaseManager.switchAccountSlot(newSlotId)
        telegramClient.switchSlot(newSlotId)
        _authState.value = TdApi.AuthorizationStateWaitTdlibParameters()
    }

    fun cancelAddNewAccount(): Boolean {
        val fallbackSlot = previousSlotBeforeAdd
            ?.takeIf { slot -> _savedAccounts.value.any { it.slotId == slot } }
            ?: _savedAccounts.value.firstOrNull()?.slotId
            ?: return false

        val cancelledSlot = _activeSlotId.value
        _authError.value = null
        _isAddingNewAccount.value = false
        previousSlotBeforeAdd = null
        pendingPhoneBySlot.remove(cancelledSlot)
        phoneBeingSentBySlot.remove(cancelledSlot)
        tdlibParamsSentBySlot.remove(cancelledSlot)
        if (cancelledSlot != fallbackSlot && _savedAccounts.value.none { it.slotId == cancelledSlot }) {
            scope.launch { cleanupSlotStorage(cancelledSlot) }
        }
        switchToAccount(fallbackSlot)
        return true
    }

    private suspend fun cleanupSlotStorage(slotId: String) {
        val clean = slotId.ifBlank { "default" }
        // Stop and join any active Drive Move/Copy or Vault Move runners for this slot BEFORE
        // deleting databases or journals so no background coroutine recreates deleted files.
        try { driveRepository.get().stopAndDeleteMoveCopyJobsForSlot(clean) } catch (_: Exception) {}
        try { vaultManager.get().stopAndCancelVaultMovesForSlot(clean) } catch (_: Exception) {}
        tdlibParamsSentBySlot.remove(clean)
        pendingPhoneBySlot.remove(clean)
        phoneBeingSentBySlot.remove(clean)
        codeSubmissionInFlightBySlot.remove(clean)
        passwordSubmissionInFlightBySlot.remove(clean)
        telegramClient.removeSlotClient(clean)
        // Gallery Backup of the removed account: stop its jobs and forget its local settings.
        // Its backups stay in its Telegram channel and come back if the account signs in again.
        try {
            com.awd.teledrive.gallery.GalleryWorkScheduler.cancelAll(context, clean)
            gallerySettingsStore.clear(clean)
        } catch (_: Exception) {}
        accountDatabaseManager.deleteAccountDatabase(clean)
        try {
            secureSettings.saveInt("api_id_$clean", 0)
            secureSettings.saveString("api_hash_$clean", "")
        } catch (_: Exception) {}
        try {
            val prefName = if (clean == "default") "teledrive_manifest_store" else "teledrive_manifest_store_$clean"
            context.getSharedPreferences(prefName, Context.MODE_PRIVATE).edit().clear().apply()
        } catch (_: Exception) {}
        try {
            File(getTdlibDirectoryForSlot(clean)).deleteRecursively()
        } catch (_: Exception) {}
        try {
            File(context.filesDir, "account_avatars/avatar_${clean}.jpg").delete()
        } catch (_: Exception) {}
        // Vault data of this account on this phone: key blob copy, encrypted index and thumbnails,
        // intruder photos, attempt counters, and hardware biometric key alias.
        try { vaultLocalStore.deleteAll(clean) } catch (_: Exception) {}
        try { com.awd.teledrive.vault.VaultBiometric.deleteKey("teledrive_vault_bio_$clean") } catch (_: Exception) {}
        // Staged Drive upload jobs and split jobs belonging to this account slot.
        try {
            val uploadStore = UploadJobStore(File(context.noBackupFilesDir, "upload_jobs"))
            uploadStore.loadAll().filter { it.slot.ifBlank { "default" } == clean }.forEach { uploadStore.delete(it.key) }
        } catch (_: Exception) {}
        try {
            val splitStore = SplitUploadStore(File(context.noBackupFilesDir, "split_jobs"))
            splitStore.loadAll().filter { it.slot.ifBlank { "default" } == clean }.forEach { splitStore.delete(it.groupId) }
        } catch (_: Exception) {}
        try {
            MoveCopyJobStore(File(context.noBackupFilesDir, "move_copy_jobs")).deleteForSlot(clean)
        } catch (_: Exception) {}
        try { File(context.noBackupFilesDir, "drive_key_tmp").deleteRecursively() } catch (_: Exception) {}
        try { File(context.filesDir, "offline_files/$clean").deleteRecursively() } catch (_: Exception) {}
        if (_savedAccounts.value.none { it.slotId != clean }) {
            // Last account removed: also wipe legacy shared offline_files directory.
            try { File(context.filesDir, "offline_files").deleteRecursively() } catch (_: Exception) {}
        }
        // This phone's copy of the account's Gallery trash/favourites (the cloud copy stays).
        try { galleryCloudState.get().forget(clean) } catch (_: Exception) {}
        // This phone's copy of the account's Drive key (the key document in Saved Messages stays).
        try { driveKeyRing.get().forget(clean) } catch (_: Exception) {}
        clearSharedPreviewCaches()
    }

    /**
     * Picture and decrypted-split caches shared across accounts. Emptied whenever an account is
     * removed so no previews or plaintext decrypted files outlive logout.
     */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun clearSharedPreviewCaches() {
        for (name in listOf("sharp_previews", "enc_preview_tmp", "empty_preview_tmp", "gallery_to_drive", "joined", "thumbs")) {
            try {
                File(context.cacheDir, name).listFiles()?.forEach { it.deleteRecursively() }
            } catch (_: Exception) {}
        }
        try {
            val loader = coil.Coil.imageLoader(context)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        } catch (_: Exception) {}
    }

    fun removeAccount(slotId: String) {
        val clean = slotId.ifBlank { "default" }
        if (!removingSlots.add(clean)) return // already being removed
        val remaining = _savedAccounts.value.filter { it.slotId != clean }
        saveAccountsToPrefs(remaining)

        val wasActive = _activeSlotId.value == clean
        val nextAccount = if (wasActive) remaining.firstOrNull() else null
        // Removing the last account on "default" reuses that same slot for the next sign-in. Its new
        // client may only start once the old one has logged out and its files are gone (before, the
        // late logout answer deleted the new sign-in's session and settings).
        val reuseSameSlot = wasActive && nextAccount == null && clean == "default"

        if (wasActive) {
            if (nextAccount != null) {
                switchToAccount(nextAccount.slotId)
            } else {
                resetToEmptyDefaultSlot(startClient = !reuseSameSlot)
            }
        }

        scope.launch {
            // 1. Log out on Telegram's side (ends the session there). Never wait for ever: offline,
            //    the local data is removed all the same.
            val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
            val watcher = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                telegramClient.slotUpdates.collect { u ->
                    if (u.slotId == clean && (u.update as? TdApi.UpdateAuthorizationState)?.authorizationState is TdApi.AuthorizationStateClosed) {
                        closed.complete(Unit)
                    }
                }
            }
            val loggedOut = kotlinx.coroutines.CompletableDeferred<Unit>()
            telegramClient.sendToSlot(clean, TdApi.LogOut()) { loggedOut.complete(Unit) }
            kotlinx.coroutines.withTimeoutOrNull(LOGOUT_WAIT_MS) {
                loggedOut.await()
                closed.await()
            }
            watcher.cancel()

            // 2. Delete this account's data exactly once, with no client allowed on the slot meanwhile.
            telegramClient.blockSlot(clean)
            try {
                cleanupSlotStorage(clean)
            } finally {
                telegramClient.unblockSlot(clean)
                removingSlots.remove(clean)
            }

            // 3. Only now may the next sign-in start on the same slot.
            if (reuseSameSlot && _activeSlotId.value == "default" && _savedAccounts.value.none { it.slotId == "default" }) {
                kotlinx.coroutines.withContext(Dispatchers.Main) { startEmptyDefaultClient() }
            }
        }
    }

    /** No account left: the app goes back to the sign-in screen on the "default" slot. */
    private fun resetToEmptyDefaultSlot(startClient: Boolean) {
        _userProfile.value = null
        _isAddingNewAccount.value = false
        _authError.value = null
        accountsPrefs.edit().putString(KEY_ACTIVE_SLOT, "default").apply()
        _activeSlotId.value = "default"
        tdlibParamsSentBySlot.remove("default")
        pendingPhoneBySlot.remove("default")
        phoneBeingSentBySlot.remove("default")
        secureSettings.saveInt("api_id_default", 0)
        secureSettings.saveString("api_hash_default", "")
        secureSettings.saveInt("api_id", 0)
        secureSettings.saveString("api_hash", "")
        secureSettings.saveBoolean("api_explicitly_cleared", true)
        accountDatabaseManager.switchAccountSlot("default")
        if (startClient) {
            startEmptyDefaultClient()
        } else {
            // The old session is still logging out on this slot: show "loading" until it is gone.
            _authState.value = TdApi.AuthorizationStateLoggingOut()
        }
    }

    private fun startEmptyDefaultClient() {
        tdlibParamsSentBySlot.remove("default")
        _authState.value = TdApi.AuthorizationStateWaitTdlibParameters()
        telegramClient.recreateSlotClient("default") {
            telegramClient.switchSlot("default")
        }
    }

    private fun saveCredentialsForSlot(slotId: String, apiId: Int, apiHash: String) {
        val cleanSlot = slotId.ifBlank { "default" }
        secureSettings.saveInt("api_id_$cleanSlot", apiId)
        secureSettings.saveString("api_hash_$cleanSlot", apiHash)
        secureSettings.saveBoolean("api_explicitly_cleared_$cleanSlot", false)
        if (cleanSlot == "default" || secureSettings.getInt("api_id", 0) == 0) {
            secureSettings.saveInt("api_id", apiId)
            secureSettings.saveString("api_hash", apiHash)
            secureSettings.saveBoolean("api_explicitly_cleared", false)
        }
    }

    fun saveApiCredentials(apiId: Int, apiHash: String) {
        _authError.value = null
        val currentSlot = _activeSlotId.value
        saveCredentialsForSlot(currentSlot, apiId, apiHash)

        telegramClient.sendToSlot(currentSlot, TdApi.GetAuthorizationState()) { state ->
            if (state is TdApi.AuthorizationStateWaitTdlibParameters) {
                sendTdlibParametersForSlot(currentSlot, apiId, apiHash)
            }
        }
    }

    fun submitCredentialsAndPhone(apiId: Int, apiHash: String, phoneNumber: String) {
        _authError.value = null
        val currentSlot = _activeSlotId.value
        val cleanHash = apiHash.trim()
        val cleanPhone = phoneNumber.trim()
        saveCredentialsForSlot(currentSlot, apiId, cleanHash)

        val previousSentCreds = tdlibParamsSentBySlot[currentSlot]
        val credsChanged = previousSentCreds != null && previousSentCreds != (apiId to cleanHash)

        telegramClient.sendToSlot(currentSlot, TdApi.GetAuthorizationState()) { state ->
            val isWaitParams = state is TdApi.AuthorizationStateWaitTdlibParameters
            val isWaitPhone = state is TdApi.AuthorizationStateWaitPhoneNumber

            if (credsChanged || (!isWaitParams && !isWaitPhone)) {
                // If credentials changed or client is not in a ready-for-parameters state, recreate client cleanly first.
                // Store cleanPhone in pendingPhoneBySlot so handleAuthorizationStateForSlot sends it ONCE when WaitPhoneNumber arrives.
                tdlibParamsSentBySlot.remove(currentSlot)
                phoneBeingSentBySlot.remove(currentSlot)
                pendingPhoneBySlot[currentSlot] = cleanPhone
                telegramClient.recreateSlotClient(currentSlot) {
                    sendTdlibParametersForSlot(currentSlot, apiId, cleanHash)
                }
                return@sendToSlot
            }

            if (isWaitPhone) {
                // TDLib already accepted parameters matching these credentials and is waiting for phone number right now
                pendingPhoneBySlot.remove(currentSlot)
                phoneBeingSentBySlot.remove(currentSlot)
                setPhoneNumberForSlot(currentSlot, cleanPhone)
            } else {
                // Currently in WaitTdlibParameters: store phone in pendingPhoneBySlot and send parameters.
                // Once TDLib transitions to AuthorizationStateWaitPhoneNumber, handleAuthorizationStateForSlot will send cleanPhone strictly once!
                phoneBeingSentBySlot.remove(currentSlot)
                pendingPhoneBySlot[currentSlot] = cleanPhone
                sendTdlibParametersForSlot(currentSlot, apiId, cleanHash)
            }
        }
    }

    fun clearApiCredentials() {
        _authError.value = null
        val currentSlot = _activeSlotId.value
        tdlibParamsSentBySlot.remove(currentSlot)
        pendingPhoneBySlot.remove(currentSlot)
        phoneBeingSentBySlot.remove(currentSlot)
        secureSettings.saveInt("api_id_$currentSlot", 0)
        secureSettings.saveString("api_hash_$currentSlot", "")
        secureSettings.saveBoolean("api_explicitly_cleared_$currentSlot", true)
        if (currentSlot == "default") {
            secureSettings.saveInt("api_id", 0)
            secureSettings.saveString("api_hash", "")
            secureSettings.saveBoolean("api_explicitly_cleared", true)
        }
        _authState.value = TdApi.AuthorizationStateWaitTdlibParameters()
        telegramClient.sendToSlot(currentSlot, TdApi.LogOut())
    }

    fun isApiConfigured(slotId: String = _activeSlotId.value): Boolean {
        return getApiId(slotId) != 0 && getApiHash(slotId).isNotEmpty()
    }

    private fun setPhoneNumberForSlot(slotId: String, phoneNumber: String) {
        val cleanSlot = slotId.ifBlank { "default" }
        val cleanPhone = phoneNumber.trim()
        if (cleanPhone.isEmpty()) return

        // Prevent duplicate concurrent SetAuthenticationPhoneNumber requests for the same phone number
        if (phoneBeingSentBySlot[cleanSlot] == cleanPhone) {
            return
        }
        phoneBeingSentBySlot[cleanSlot] = cleanPhone

        if (cleanSlot == _activeSlotId.value) {
            _authError.value = null
        }

        val settings = TdApi.PhoneNumberAuthenticationSettings(
            false,
            false,
            false,
            false,
            false,
            null,
            emptyArray()
        )

        telegramClient.sendToSlot(cleanSlot, TdApi.SetAuthenticationPhoneNumber(cleanPhone, settings)) { result ->
            phoneBeingSentBySlot.remove(cleanSlot)
            if (result is TdApi.Error && cleanSlot == _activeSlotId.value) {
                val msg = result.message.orEmpty()
                if (!isBenignTdlibError(msg)) {
                    _authError.value = msg
                }
            }
        }
    }

    fun setPhoneNumber(phoneNumber: String) {
        setPhoneNumberForSlot(_activeSlotId.value, phoneNumber)
    }

    fun checkAuthenticationCode(code: String) {
        val slot = _activeSlotId.value.ifBlank { "default" }
        val cleanCode = code.trim()
        if (cleanCode.isEmpty()) return
        if (!codeSubmissionInFlightBySlot.add(slot)) {
            return
        }
        _authError.value = null
        telegramClient.sendToSlot(slot, TdApi.CheckAuthenticationCode(cleanCode)) { result ->
            codeSubmissionInFlightBySlot.remove(slot)
            if (result is TdApi.Error && slot == _activeSlotId.value) {
                val msg = result.message.orEmpty()
                val currentState = _authState.value
                // Do not show an error if TDLib has already advanced to Password or Ready state
                val alreadyAdvanced = currentState is TdApi.AuthorizationStateWaitPassword ||
                    currentState is TdApi.AuthorizationStateReady
                if (!isBenignTdlibError(msg) && !alreadyAdvanced) {
                    _authError.value = msg
                }
            }
        }
    }

    fun checkPassword(password: String) {
        val slot = _activeSlotId.value.ifBlank { "default" }
        if (password.isEmpty()) return
        if (!passwordSubmissionInFlightBySlot.add(slot)) {
            return
        }
        _authError.value = null
        telegramClient.sendToSlot(slot, TdApi.CheckAuthenticationPassword(password)) { result ->
            passwordSubmissionInFlightBySlot.remove(slot)
            if (result is TdApi.Error && slot == _activeSlotId.value) {
                val msg = result.message.orEmpty()
                val currentState = _authState.value
                val alreadyReady = currentState is TdApi.AuthorizationStateReady
                if (!isBenignTdlibError(msg) && !alreadyReady) {
                    _authError.value = msg
                }
            }
        }
    }

    fun resendAuthenticationCode() {
        val slot = _activeSlotId.value.ifBlank { "default" }
        _authError.value = null
        telegramClient.sendToSlot(slot, TdApi.ResendAuthenticationCode(null)) { result ->
            if (result is TdApi.Error && slot == _activeSlotId.value) {
                val msg = result.message.orEmpty()
                if (!isBenignTdlibError(msg)) {
                    _authError.value = msg
                }
            }
        }
    }

    fun registerUser(firstName: String, lastName: String) {
        val slot = _activeSlotId.value.ifBlank { "default" }
        val cleanFirst = firstName.trim()
        val cleanLast = lastName.trim()
        if (cleanFirst.isEmpty()) return
        if (!codeSubmissionInFlightBySlot.add(slot)) return
        _authError.value = null
        telegramClient.sendToSlot(slot, TdApi.RegisterUser(cleanFirst, cleanLast, false)) { result ->
            codeSubmissionInFlightBySlot.remove(slot)
            if (result is TdApi.Error && slot == _activeSlotId.value) {
                val msg = result.message.orEmpty()
                if (!isBenignTdlibError(msg) && _authState.value !is TdApi.AuthorizationStateReady) {
                    _authError.value = msg
                }
            }
        }
    }

    /** Clears stuck in-flight markers after a UI timeout so the user can retry cleanly (#18). */
    fun clearInFlightSubmissions() {
        val slot = _activeSlotId.value.ifBlank { "default" }
        phoneBeingSentBySlot.remove(slot)
        codeSubmissionInFlightBySlot.remove(slot)
        passwordSubmissionInFlightBySlot.remove(slot)
    }

    /** Resets an in-progress login step (code, registration, unsupported state) back to phone entry. */
    fun restartLoginFlow() {
        val slot = _activeSlotId.value.ifBlank { "default" }
        _authError.value = null
        pendingPhoneBySlot.remove(slot)
        phoneBeingSentBySlot.remove(slot)
        codeSubmissionInFlightBySlot.remove(slot)
        passwordSubmissionInFlightBySlot.remove(slot)
        tdlibParamsSentBySlot.remove(slot)
        _authState.value = TdApi.AuthorizationStateWaitPhoneNumber()
        telegramClient.sendToSlot(slot, TdApi.LogOut()) {}
    }

    fun setLocalError(message: String?) {
        _authError.value = if (message.isNullOrEmpty()) null else message
    }

    fun logout() {
        _authError.value = null
        removeAccount(_activeSlotId.value)
    }
}
