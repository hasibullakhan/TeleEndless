package com.awd.teledrive.gallery

import com.awd.teledrive.data.secure.SecureSettings

/**
 * The old shared "Backup over Wi-Fi only" switch of the removed Folder Sync feature. Gallery Backup
 * only reads it while an account has not chosen its own network mode yet
 * ([GallerySlotSettings.networkMode] == null); it is never written any more.
 */
internal fun SecureSettings.legacySharedWifiOnly(): Boolean =
    runCatching { getBoolean("backup_wifi_only", true) }.getOrDefault(true)
