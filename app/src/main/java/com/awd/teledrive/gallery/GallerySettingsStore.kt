package com.awd.teledrive.gallery

import android.content.Context
import android.content.SharedPreferences
import com.awd.teledrive.di.AccountDatabaseManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** Where new Gallery uploads go. Items already backed up stay where they are. */
enum class GalleryLocation { SAVED_MESSAGES, CHANNEL }

/** Gallery Backup settings of one account. */
data class GallerySlotSettings(
    val slot: String,
    /** The account went through setup once. Separate from [enabled], so a paused account still browses its backups. */
    val setupDone: Boolean = false,
    val enabled: Boolean = false,
    val mode: GalleryPolicy.FolderMode = GalleryPolicy.FolderMode.SELECTED,
    val selectedBuckets: Set<String> = emptySet(),
    val galleryChatId: Long = 0L,
    /** The Gallery tab already sent the user to setup once (never redirect again). */
    val firstVisitHandled: Boolean = false,
    /** Changes whenever the folder choice changes, so the next scan reads every folder again. */
    val selectionVersion: Int = 0,
    /**
     * Networks Gallery Backup may use (its own choice, independent of Folder Sync). Null until the
     * user picks one: then the old shared "Backup over Wi-Fi only" setting decides.
     */
    val networkMode: GalleryPolicy.NetworkMode? = null,
    /** Upload only while the phone is charging. */
    val chargingOnly: Boolean = false,
    val mediaTypes: GalleryPolicy.MediaTypes = GalleryPolicy.MediaTypes.PHOTOS_AND_VIDEOS,
    /** 0: back up everything. Otherwise only media added to the phone at or after this time (epoch seconds). */
    val onlyNewSinceSec: Long = 0L,
    /** Where new uploads go: the account's Saved Messages (default) or the private Gallery channel. */
    val location: GalleryLocation = GalleryLocation.SAVED_MESSAGES
) {
    val selection: GalleryPolicy.FolderSelection get() = GalleryPolicy.FolderSelection(mode, selectedBuckets)

    fun effectiveNetworkMode(sharedWifiOnly: Boolean): GalleryPolicy.NetworkMode =
        networkMode ?: if (sharedWifiOnly) GalleryPolicy.NetworkMode.WIFI_ONLY else GalleryPolicy.NetworkMode.WIFI_AND_MOBILE
}

/**
 * Per-account Gallery settings in their own preferences file. The account of each value is part of
 * the file name, so switching accounts never mixes folders, channels or queues.
 */
@Singleton
class GallerySettingsStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val accountDatabaseManager: AccountDatabaseManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _active = MutableStateFlow(read(accountDatabaseManager.activeSlotId.value))
    /** Settings of the account that is open in the app right now. */
    val active: StateFlow<GallerySlotSettings> = _active.asStateFlow()

    init {
        scope.launch {
            accountDatabaseManager.activeSlotId.collect { slot ->
                if (_active.value.slot != slot.ifBlank { "default" }) _active.value = read(slot)
            }
        }
    }

    val activeSlot: String get() = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }

    private fun prefs(slot: String): SharedPreferences {
        val clean = slot.ifBlank { "default" }
        val name = if (clean == "default") PREFS else "${PREFS}_$clean"
        return context.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    fun read(slot: String): GallerySlotSettings {
        val clean = slot.ifBlank { "default" }
        val p = prefs(clean)
        return GallerySlotSettings(
            slot = clean,
            setupDone = p.getBoolean(K_SETUP_DONE, false),
            enabled = p.getBoolean(K_ENABLED, false),
            mode = if (p.getString(K_MODE, null) == GalleryPolicy.FolderMode.ALL.name) GalleryPolicy.FolderMode.ALL else GalleryPolicy.FolderMode.SELECTED,
            selectedBuckets = p.getStringSet(K_BUCKETS, emptySet())?.toSet() ?: emptySet(),
            galleryChatId = p.getLong(K_CHAT_ID, 0L),
            firstVisitHandled = p.getBoolean(K_FIRST_VISIT, false),
            selectionVersion = p.getInt(K_SELECTION_VERSION, 0),
            networkMode = p.getString(K_NETWORK_MODE, null)?.let { v -> GalleryPolicy.NetworkMode.entries.firstOrNull { it.name == v } },
            chargingOnly = p.getBoolean(K_CHARGING_ONLY, false),
            mediaTypes = p.getString(K_MEDIA_TYPES, null)?.let { v -> GalleryPolicy.MediaTypes.entries.firstOrNull { it.name == v } }
                ?: GalleryPolicy.MediaTypes.PHOTOS_AND_VIDEOS,
            onlyNewSinceSec = p.getLong(K_ONLY_NEW_SINCE, 0L),
            // Accounts that already back up to a channel keep it until the user picks another place.
            location = p.getString(K_LOCATION, null)?.let { v -> GalleryLocation.entries.firstOrNull { it.name == v } }
                ?: if (p.getLong(K_CHAT_ID, 0L) != 0L) GalleryLocation.CHANNEL else GalleryLocation.SAVED_MESSAGES
        )
    }

    @Synchronized
    fun update(slot: String, change: (GallerySlotSettings) -> GallerySlotSettings): GallerySlotSettings {
        val clean = slot.ifBlank { "default" }
        val old = read(clean)
        var new = change(old).copy(slot = clean)
        if (new.mode != old.mode || new.selectedBuckets != old.selectedBuckets) {
            new = new.copy(selectionVersion = old.selectionVersion + 1)
        }
        prefs(clean).edit()
            .putBoolean(K_SETUP_DONE, new.setupDone)
            .putBoolean(K_ENABLED, new.enabled)
            .putString(K_MODE, new.mode.name)
            .putStringSet(K_BUCKETS, HashSet(new.selectedBuckets))
            .putLong(K_CHAT_ID, new.galleryChatId)
            .putBoolean(K_FIRST_VISIT, new.firstVisitHandled)
            .putInt(K_SELECTION_VERSION, new.selectionVersion)
            .putString(K_NETWORK_MODE, new.networkMode?.name)
            .putBoolean(K_CHARGING_ONLY, new.chargingOnly)
            .putString(K_MEDIA_TYPES, new.mediaTypes.name)
            .putLong(K_ONLY_NEW_SINCE, new.onlyNewSinceSec)
            .putString(K_LOCATION, new.location.name)
            .apply()
        if (clean == activeSlot) _active.value = new
        return new
    }

    // ---- scan bookkeeping (not part of the visible settings) ----------------------------------

    fun getLong(slot: String, key: String): Long = prefs(slot).getLong(key, 0L)
    fun putLong(slot: String, key: String, value: Long) { prefs(slot).edit().putLong(key, value).apply() }
    fun getInt(slot: String, key: String): Int = prefs(slot).getInt(key, 0)
    fun putInt(slot: String, key: String, value: Int) { prefs(slot).edit().putInt(key, value).apply() }
    fun getString(slot: String, key: String): String? = prefs(slot).getString(key, null)
    fun putString(slot: String, key: String, value: String?) { prefs(slot).edit().putString(key, value).apply() }
    fun getStringSet(slot: String, key: String): Set<String> = prefs(slot).getStringSet(key, emptySet())?.toSet() ?: emptySet()
    fun putStringSet(slot: String, key: String, value: Set<String>) { prefs(slot).edit().putStringSet(key, HashSet(value)).apply() }
    fun getBoolean(slot: String, key: String): Boolean = prefs(slot).getBoolean(key, false)
    fun putBoolean(slot: String, key: String, value: Boolean) { prefs(slot).edit().putBoolean(key, value).apply() }

    /** Removes every Gallery setting of an account that was signed out and removed from the app. */
    fun clear(slot: String) {
        prefs(slot).edit().clear().apply()
        if (slot.ifBlank { "default" } == activeSlot) _active.value = read(slot)
    }

    /**
     * Clears only cloud-index bookkeeping after a Gallery DB reset so the next backup pass
     * rebuilds the cloud index from Telegram before uploading (preventing duplicate uploads)
     * while keeping the user's folder/network/schedule choices intact.
     */
    fun resetIndexBookkeeping(slot: String) {
        resetIndexBookkeeping(context, slot)
    }

    companion object {
        private const val PREFS = "teledrive_gallery_backup"
        private const val K_SETUP_DONE = "setup_done"
        private const val K_ENABLED = "enabled"
        private const val K_MODE = "folder_mode"
        private const val K_BUCKETS = "selected_buckets"
        private const val K_CHAT_ID = "gallery_chat_id"
        private const val K_FIRST_VISIT = "first_visit_handled"
        private const val K_SELECTION_VERSION = "selection_version"
        private const val K_NETWORK_MODE = "network_mode"
        private const val K_CHARGING_ONLY = "charging_only"
        private const val K_MEDIA_TYPES = "media_types"
        private const val K_ONLY_NEW_SINCE = "only_new_since_sec"
        private const val K_LOCATION = "upload_location"

        fun resetIndexBookkeeping(context: Context, slot: String) {
            val clean = slot.ifBlank { "default" }
            val name = if (clean == "default") PREFS else "${PREFS}_$clean"
            val p = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val editor = p.edit()
            p.all.keys.forEach { key ->
                if (key.startsWith("index_ok_") ||
                    key.startsWith("index_top_") ||
                    key.startsWith("last_full_refresh_") ||
                    key == "index_last_full" ||
                    key == "index_last" ||
                    key == "channel_last_lookup" ||
                    key == "last_channel_lookup"
                ) {
                    editor.remove(key)
                }
            }
            editor.apply()
        }
    }
}
