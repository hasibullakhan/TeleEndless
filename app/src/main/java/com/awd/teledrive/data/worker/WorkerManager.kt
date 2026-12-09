package com.awd.teledrive.data.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TeleDriveWorkerManager @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        /** Work names of the removed Folder Sync feature (3.9.6-beta and older). */
        private val REMOVED_FOLDER_SYNC_WORK = listOf("media_backup_worker", "manual_backup_worker")
    }

    /**
     * Folder Sync was removed in 3.9.7-beta. Phones updated from an older version may still have its
     * periodic job queued: cancel it. Nothing is deleted on the phone or in the cloud.
     */
    fun cancelRemovedFolderSyncWork() {
        val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
        REMOVED_FOLDER_SYNC_WORK.forEach { name -> runCatching { wm.cancelUniqueWork(name) } }
    }

    fun scheduleCoreRefresh() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val refreshRequest = PeriodicWorkRequestBuilder<BackupWorker>(6, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "core_refresh_worker",
            ExistingPeriodicWorkPolicy.UPDATE,
            refreshRequest
        )
    }
}
