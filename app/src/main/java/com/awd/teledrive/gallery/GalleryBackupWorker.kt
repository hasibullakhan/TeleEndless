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
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.awd.teledrive.R
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
            // New photos or videos: start (or extend) a run, then always re-arm for the next change
            // (using APPEND_OR_REPLACE so WorkManager queues the next trigger right after this one).
            if (!engine.requestRerunIfRunning(slot)) scheduler.runNow(slot)
            scheduler.armContentTrigger(slot, appendAfterCurrent = true)
            return Result.success()
        }

        val stop = coroutineScope {
            // Keeps the notification's progress up to date while files are uploaded.
            val progressJob = launch {
                var lastShown = ""
                engine.state.collect { st ->
                    if (!foregroundShown || st.slot != slot) return@collect
                    val text = progressText(st)
                    if (text != lastShown) {
                        lastShown = text
                        runCatching {
                            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(NOTIFICATION_ID, buildNotification(text, st.currentProgress.takeIf { st.currentName != null }))
                        }
                    }
                    delay(1_000L)
                }
            }
            try {
                engine.run(slot, waitIfBusy = true) {
                    runCatching {
                        setForeground(foregroundInfo())
                        foregroundShown = true
                    }
                }
            } finally {
                progressJob.cancel()
            }
        }
        when (stop) {
            GalleryStopReason.WAITING_FOR_WIFI, GalleryStopReason.WAITING_FOR_MOBILE, GalleryStopReason.OFFLINE -> scheduler.resumeWhenNetworkAllows(slot)
            GalleryStopReason.WAITING_FOR_CHARGING -> scheduler.resumeWhenCharging(slot)
            GalleryStopReason.ERROR, GalleryStopReason.CHANNEL_UNAVAILABLE, GalleryStopReason.INDEX_NOT_READY, GalleryStopReason.SIGNED_OUT -> scheduler.retryLater(slot)
            else -> Unit
        }
        scheduler.armContentTrigger(slot)
        return Result.success()
    }

    @Volatile private var foregroundShown = false

    /** Needed for expedited work on Android 11 and older (shown while the job runs). */
    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()

    private fun progressText(st: GalleryEngineState): String {
        val name = st.currentName ?: return applicationContext.getString(R.string.gallery_backup_notification_text)
        val pct = (st.currentProgress * 100).toInt().coerceIn(0, 100)
        return "$name · $pct%"
    }

    private fun buildNotification(text: String, progress: Float?): android.app.Notification =
        NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle(applicationContext.getString(R.string.gallery_backup_notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_telenest)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, ((progress ?: 0f) * 100).toInt().coerceIn(0, 100), progress == null)
            .build()

    private fun foregroundInfo(): ForegroundInfo {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, applicationContext.getString(R.string.gallery_backup_channel_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = buildNotification(applicationContext.getString(R.string.gallery_backup_notification_text), null)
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
 * Only Gallery jobs: other WorkManager jobs are never touched.
 */
@Singleton
class GalleryWorkScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settingsStore: GallerySettingsStore,
    private val secureSettings: com.awd.teledrive.data.secure.SecureSettings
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

    private fun networkConstraints(slot: String): Constraints {
        val s = settingsStore.read(slot)
        val sharedWifiOnly = secureSettings.legacySharedWifiOnly()
        val type = when (s.effectiveNetworkMode(sharedWifiOnly)) {
            // UNMETERED alone could still be mobile data; the engine also checks the actual transport.
            GalleryPolicy.NetworkMode.WIFI_ONLY -> NetworkType.UNMETERED
            // "Mobile data only" is checked by the engine (no exact constraint exists for it).
            GalleryPolicy.NetworkMode.MOBILE_ONLY, GalleryPolicy.NetworkMode.WIFI_AND_MOBILE -> NetworkType.CONNECTED
        }
        return Constraints.Builder()
            .setRequiredNetworkType(type)
            .setRequiresCharging(s.chargingOnly)
            .build()
    }

    /** Puts the account's jobs in line with its settings (call after any Gallery or Wi-Fi setting change). */
    fun sync(slot: String) {
        val s = settingsStore.read(slot)
        if (s.setupDone && s.enabled) {
            runCatching {
                wm.enqueueUniquePeriodicWork(
                    periodicName(slot),
                    ExistingPeriodicWorkPolicy.UPDATE,
                    PeriodicWorkRequestBuilder<GalleryBackupWorker>(2, TimeUnit.HOURS)
                        .setConstraints(networkConstraints(slot))
                        .setInputData(input(slot, GalleryBackupWorker.KIND_RUN))
                        .build()
                )
            }
            armContentTrigger(slot)
        } else {
            cancel(slot)
        }
    }

    /**
     * Starts a run as soon as possible (expedited, so Android does not hold it back). A run that is
     * already waiting or running is kept; a running pass picks up new items by itself.
     */
    fun runNow(slot: String) {
        runCatching {
            wm.enqueueUniqueWork(
                runName(slot),
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<GalleryBackupWorker>()
                    .setConstraints(networkConstraints(slot))
                    .expeditedUnlessCharging(slot)
                    .setInputData(input(slot, GalleryBackupWorker.KIND_RUN))
                    .build()
            )
        }
    }

    /** "Back up now": replaces a run that is stuck waiting (for example for an old network rule). */
    fun runNowReplacing(slot: String) {
        runCatching {
            wm.enqueueUniqueWork(
                runName(slot),
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<GalleryBackupWorker>()
                    .setConstraints(networkConstraints(slot))
                    .expeditedUnlessCharging(slot)
                    .setInputData(input(slot, GalleryBackupWorker.KIND_RUN))
                    .build()
            )
        }
    }

    /** Expedited work allows only network and storage constraints, so not with "Only while charging". */
    private fun OneTimeWorkRequest.Builder.expeditedUnlessCharging(slot: String): OneTimeWorkRequest.Builder =
        if (settingsStore.read(slot).chargingOnly) this else setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)

    /** Waits until the phone is charging (only with "Only while charging"), then continues. */
    fun resumeWhenCharging(slot: String) = resumeWhenNetworkAllows(slot)

    /** Waits for an allowed network (Wi-Fi when "Wi-Fi only" is on), then continues. */
    fun resumeWhenNetworkAllows(slot: String) {
        runCatching {
            wm.enqueueUniqueWork(
                resumeName(slot),
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<GalleryBackupWorker>()
                    .setConstraints(networkConstraints(slot))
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
                    .setConstraints(networkConstraints(slot))
                    .setInitialDelay(10, TimeUnit.MINUTES)
                    .setInputData(input(slot, GalleryBackupWorker.KIND_RUN))
                    .build()
            )
        }
    }

    /** Wakes up when photos or videos are added or changed on the phone. */
    fun armContentTrigger(slot: String, appendAfterCurrent: Boolean = false) {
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
                // Keep an already-armed trigger when called from outside; append after the current
                // trigger worker when re-arming from inside KIND_TRIGGER so the next change isn't missed.
                if (appendAfterCurrent) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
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
