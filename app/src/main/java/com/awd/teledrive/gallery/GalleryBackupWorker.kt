package com.awd.teledrive.gallery

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.awd.teledrive.R
import com.awd.teledrive.data.repository.AutosyncManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Background runs of Gallery Backup, one set of jobs per account. */
class GalleryBackupWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface GalleryWorkerEntryPoint {
        fun engine(): GalleryBackupEngine
        fun scheduler(): GalleryWorkScheduler
        fun settingsStore(): GallerySettingsStore
    }

    override suspend fun doWork(): Result {
        val slot = inputData.getString(KEY_SLOT)?.ifBlank { null } ?: return Result.success()
        val kind = inputData.getString(KEY_KIND) ?: KIND_RUN
        val ep = EntryPointAccessors.fromApplication(applicationContext, GalleryWorkerEntryPoint::class.java)
        val engine = ep.engine()
        val scheduler = ep.scheduler()
        val settings = ep.settingsStore().read(slot)
        if (!settings.setupDone || !settings.enabled) return Result.success()

        if (kind == KIND_TRIGGER) {
            // New photos or videos: start (or extend) a run, then wait for the next change.
            if (!engine.requestRerunIfRunning(slot)) scheduler.runNow(slot)
            return Result.success()
        }

        val stop = engine.run(slot) {
            runCatching { setForeground(foregroundInfo()) }
        }
        when (stop) {
            GalleryStopReason.WAITING_FOR_WIFI, GalleryStopReason.OFFLINE -> scheduler.resumeWhenNetworkAllows(slot)
            GalleryStopReason.ERROR, GalleryStopReason.CHANNEL_UNAVAILABLE -> scheduler.retryLater(slot)
            else -> Unit
        }
        scheduler.armContentTrigger(slot)
        return Result.success()
    }

    private fun foregroundInfo(): ForegroundInfo {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, applicationContext.getString(R.string.gallery_backup_channel_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle(applicationContext.getString(R.string.gallery_backup_notification_title))
            .setContentText(applicationContext.getString(R.string.gallery_backup_notification_text))
            .setSmallIcon(R.drawable.ic_stat_telenest)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(0, 0, true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val KEY_SLOT = "slot"
        const val KEY_KIND = "kind"
        const val KIND_RUN = "run"
        const val KIND_TRIGGER = "trigger"
        private const val CHANNEL_ID = "gallery_backup_channel"
        private const val NOTIFICATION_ID = 102
    }
}

/**
 * Schedules Gallery Backup work. All work names carry the account, so accounts never share jobs.
 * Never touches the Folder Sync / autosync jobs.
 */
@Singleton
class GalleryWorkScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settingsStore: GallerySettingsStore,
    private val autosyncManager: dagger.Lazy<AutosyncManager>
) {
    private val wm get() = WorkManager.getInstance(context)

    private fun clean(slot: String) = slot.ifBlank { "default" }
    private fun runName(slot: String) = "gallery_run_${clean(slot)}"
    private fun periodicName(slot: String) = "gallery_periodic_${clean(slot)}"
    private fun triggerName(slot: String) = "gallery_trigger_${clean(slot)}"
    private fun resumeName(slot: String) = "gallery_resume_${clean(slot)}"

    private fun input(slot: String, kind: String) = Data.Builder()
        .putString(GalleryBackupWorker.KEY_SLOT, clean(slot))
        .putString(GalleryBackupWorker.KEY_KIND, kind)
        .build()

    private fun networkConstraints(): Constraints = Constraints.Builder()
        // UNMETERED alone could still be mobile data; the engine also checks the actual transport.
        .setRequiredNetworkType(if (autosyncManager.get().globalSettings.value.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .build()

    /** Puts the account's jobs in line with its settings (call after any Gallery or Wi-Fi setting change). */
    fun sync(slot: String) {
        val s = settingsStore.read(slot)
        if (s.setupDone && s.enabled) {
            runCatching {
                wm.enqueueUniquePeriodicWork(
                    periodicName(slot),
                    ExistingPeriodicWorkPolicy.UPDATE,
                    PeriodicWorkRequestBuilder<GalleryBackupWorker>(2, TimeUnit.HOURS)
                        .setConstraints(networkConstraints())
                        .setInputData(input(slot, GalleryBackupWorker.KIND_RUN))
                        .build()
                )
            }
            armContentTrigger(slot)
        } else {
            cancel(slot)
        }
    }

    fun runNow(slot: String) {
        runCatching {
            wm.enqueueUniqueWork(
                runName(slot),
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<GalleryBackupWorker>()
                    .setConstraints(networkConstraints())
                    .setInputData(input(slot, GalleryBackupWorker.KIND_RUN))
                    .build()
            )
        }
    }

    /** Waits for an allowed network (Wi-Fi when "Wi-Fi only" is on), then continues. */
    fun resumeWhenNetworkAllows(slot: String) {
        runCatching {
            wm.enqueueUniqueWork(
                resumeName(slot),
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<GalleryBackupWorker>()
                    .setConstraints(networkConstraints())
                    .setInitialDelay(15, TimeUnit.SECONDS)
                    .setInputData(input(slot, GalleryBackupWorker.KIND_RUN))
                    .build()
            )
        }
    }

    fun retryLater(slot: String) {
        runCatching {
            wm.enqueueUniqueWork(
                resumeName(slot),
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<GalleryBackupWorker>()
                    .setConstraints(networkConstraints())
                    .setInitialDelay(10, TimeUnit.MINUTES)
                    .setInputData(input(slot, GalleryBackupWorker.KIND_RUN))
                    .build()
            )
        }
    }

    /** Wakes up when photos or videos are added or changed on the phone. */
    fun armContentTrigger(slot: String) {
        val s = settingsStore.read(slot)
        if (!s.setupDone || !s.enabled) return
        runCatching {
            val constraints = Constraints.Builder()
                .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
                .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
                .setTriggerContentUpdateDelay(15, TimeUnit.SECONDS)
                .setTriggerContentMaxDelay(2, TimeUnit.MINUTES)
                .build()
            wm.enqueueUniqueWork(
                triggerName(slot),
                // Keep an armed trigger; a finished one is replaced by this new one.
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<GalleryBackupWorker>()
                    .setConstraints(constraints)
                    .setInputData(input(slot, GalleryBackupWorker.KIND_TRIGGER))
                    .build()
            )
        }
    }

    fun cancel(slot: String) = cancelAll(context, slot)

    companion object {
        /** Stops every Gallery job of one account (used when the account is removed). */
        fun cancelAll(context: Context, slot: String) {
            val s = slot.ifBlank { "default" }
            runCatching {
                val wm = WorkManager.getInstance(context)
                listOf("gallery_run_$s", "gallery_periodic_$s", "gallery_trigger_$s", "gallery_resume_$s").forEach { wm.cancelUniqueWork(it) }
            }
        }
    }
}
