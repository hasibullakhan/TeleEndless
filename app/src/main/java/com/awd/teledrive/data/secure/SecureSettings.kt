package com.awd.teledrive.data.secure

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SecureSettings @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val TAG = "SecureSettings"
    private var sharedPreferences: SharedPreferences

    init {
        sharedPreferences = try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            EncryptedSharedPreferences.create(
                context,
                "secure_settings_v2",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize EncryptedSharedPreferences, falling back to plain SharedPreferences", e)
            context.getSharedPreferences("fallback_settings", Context.MODE_PRIVATE)
        }
    }

    private val _themeModeFlow = MutableStateFlow<Boolean?>(readSavedThemeMode())
    val themeModeFlow: StateFlow<Boolean?> = _themeModeFlow.asStateFlow()

    private val _themeColorFlow = MutableStateFlow(
        Color(getInt("theme_color", Color(0xFF000000).toArgb()))
    )
    val themeColorFlow: StateFlow<Color> = _themeColorFlow.asStateFlow()

    private fun readSavedThemeMode(): Boolean? {
        val modeVal = sharedPreferences.getString("theme_mode", null)
        if (modeVal == "dark") return true
        if (modeVal == "light") return false
        if (modeVal == "system") return null
        val legacyKey = sharedPreferences.getString("theme_mode_key", null)
        return when (legacyKey) {
            "set" -> sharedPreferences.getBoolean("theme_mode_bool", false)
            else -> null
        }
    }

    fun setThemeMode(isDark: Boolean?) {
        val modeStr = when (isDark) {
            true -> "dark"
            false -> "light"
            null -> "system"
        }
        saveString("theme_mode", modeStr)
        if (isDark == null) {
            saveString("theme_mode_key", "system")
        } else {
            saveString("theme_mode_key", "set")
            saveBoolean("theme_mode_bool", isDark)
            saveBoolean("dark_mode", isDark)
        }
        _themeModeFlow.value = isDark
    }

    fun setThemeColor(color: Color) {
        saveInt("theme_color", color.toArgb())
        _themeColorFlow.value = color
    }

    fun saveString(key: String, value: String) {
        sharedPreferences.edit().putString(key, value).apply()
    }

    fun getString(key: String, defaultValue: String? = null): String? {
        return sharedPreferences.getString(key, defaultValue)
    }

    fun saveBoolean(key: String, value: Boolean) {
        sharedPreferences.edit().putBoolean(key, value).apply()
    }

    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean {
        return sharedPreferences.getBoolean(key, defaultValue)
    }

    fun saveInt(key: String, value: Int) {
        sharedPreferences.edit().putInt(key, value).apply()
    }

    fun getInt(key: String, defaultValue: Int = 0): Int {
        return sharedPreferences.getInt(key, defaultValue)
    }

    fun saveLong(key: String, value: Long) {
        sharedPreferences.edit().putLong(key, value).apply()
    }

    fun getLong(key: String, defaultValue: Long = 0L): Long {
        return sharedPreferences.getLong(key, defaultValue)
    }

    fun saveStringList(key: String, list: List<String>) {
        val data = list.joinToString(";")
        saveString(key, data)
    }

    fun getStringList(key: String): List<String> {
        val data = getString(key, "") ?: ""
        return if (data.isEmpty()) emptyList() else data.split(";")
    }

    fun isApiConfigured(): Boolean {
        return getInt("api_id", 0) != 0 && !getString("api_hash", "").isNullOrEmpty()
    }

    /**
     * App lock (phone screen lock). Uses its own key so the old master-password switch
     * ("security_enabled") never turns the new lock on by itself: it starts off for everyone
     * and only the owner can switch it on in Settings.
     */
    fun isAppLockEnabled(): Boolean {
        return getBoolean("app_lock_enabled", false)
    }

    fun setAppLockEnabled(enabled: Boolean) {
        saveBoolean("app_lock_enabled", enabled)
    }

    /** How long TeleNest may stay in the background before App lock asks again (default 1 minute). */
    fun getAppLockDelayMs(): Long {
        val v = getLong("app_lock_delay_ms", DEFAULT_APP_LOCK_DELAY_MS)
        return if (v in APP_LOCK_DELAY_OPTIONS) v else DEFAULT_APP_LOCK_DELAY_MS
    }

    fun setAppLockDelayMs(ms: Long) {
        if (ms in APP_LOCK_DELAY_OPTIONS) saveLong("app_lock_delay_ms", ms)
    }

    fun saveDownloadUri(uri: String) {
        saveString("download_uri", uri)
    }

    fun getDownloadUri(): String? {
        return getString("download_uri")
    }
}

/** App lock: time in the background before the lock comes back (30 s, 1, 2, 5, 10 minutes). */
const val DEFAULT_APP_LOCK_DELAY_MS = 60_000L
val APP_LOCK_DELAY_OPTIONS = listOf(30_000L, 60_000L, 120_000L, 300_000L, 600_000L)
