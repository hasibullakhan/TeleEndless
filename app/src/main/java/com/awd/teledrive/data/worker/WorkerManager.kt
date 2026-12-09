package com.awd.teledrive.data.worker

import android.content.Context
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TeleDriveWorkerManager @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        /** Work names of removed features (Folder Sync in 3.9.7-beta, dead core refresh in 3.15.2-beta). */
        private val REMOVED_WORK_NAMES = listOf(
            "media_backup_worker",
            "manual_backup_worker",
            "core_refresh_worker"
        )
    }

    /**
     * Cancels periodic jobs left behind on phones updated from older versions.
     * Nothing is deleted on the phone or in the cloud.
     */
    fun cancelRemovedFolderSyncWork() {
        val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
        REMOVED_WORK_NAMES.forEach { name -> runCatching { wm.cancelUniqueWork(name) } }
    }
}
