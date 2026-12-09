package com.awd.teledrive.data.secure

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureSettingsPolicyTest {

    @Test
    fun isSensitiveKey_protectsPasswordsApiHashesAndDriveKeys() {
        assertTrue(SecureSettings.isSensitiveKey("master_password_raw"))
        assertTrue(SecureSettings.isSensitiveKey("api_hash"))
        assertTrue(SecureSettings.isSensitiveKey("api_hash_slot2"))
        assertTrue(SecureSettings.isSensitiveKey("drive_keys_v1_default"))
        assertTrue(SecureSettings.isSensitiveKey("drive_keys_v1_slot_99"))
    }

    @Test
    fun isSensitiveKey_allowsNonSensitiveUiPreferences() {
        assertFalse(SecureSettings.isSensitiveKey("theme_mode"))
        assertFalse(SecureSettings.isSensitiveKey("app_language"))
        assertFalse(SecureSettings.isSensitiveKey("download_uri"))
        assertFalse(SecureSettings.isSensitiveKey("app_lock_delay_ms"))
    }
}
