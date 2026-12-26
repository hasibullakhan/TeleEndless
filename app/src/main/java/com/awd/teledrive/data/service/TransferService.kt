package com.awd.teledrive.data.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.awd.teledrive.MainActivity
import com.awd.teledrive.R
import com.awd.teledrive.data.repository.TransferRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.roundToInt

@AndroidEntryPoint
class TransferService : Service() {

    @Inject
    lateinit var transferRepository: TransferRepository

    // Confine all mutable service lifecycle/notification state to Main thread (B16) so
    // onStartCommand, collectors, and stopSelfResult(latestStartId) never race.
    private val serviceExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("TransferService", "Uncaught coroutine failure in TransferService: ${throwable.message}", throwable)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + serviceExceptionHandler)
    private val NOTIFICATION_ID = 1001
    private val COMPLETED_NOTIFICATION_ID = 1003
    private val CHANNEL_ID = "transfer_channel"

    // Latest start request; stopSelfResult(latestStartId) only stops the service when no newer
    // transfer was queued, so a new batch can never be cut off by an old "finished" event.
    private var latestStartId = 0
    // True once the service has decided to stop. After that it must never post the ongoing
    // progress notification again, otherwise an orphan "Uploading x/y (99%)" stays in the shade.
    @Volatile
    private var isStopping = false
    private var summaryShown = false
    // Whether this instance has seen a running transfer at all / since the latest start request.
    // Transfers are registered a moment after the service is started (encryption, splitting),
    // so an empty list right after a start must not stop the service immediately.
    private var sawActiveEver = false
    private var sawActiveSinceStart = false
    @Volatile
    private var lastForegroundNotification: android.app.Notification? = null
    private var lastNotifKey: String? = null
    private var lastNotifPostedAtMs: Long = 0L
    private val appLogoBitmap: android.graphics.Bitmap? by lazy {
        try {
            android.graphics.BitmapFactory.decodeResource(resources, R.drawable.ic_telenest_logo)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val ACTION_CANCEL_TRANSFER = "com.awd.teledrive.ACTION_CANCEL_TRANSFER"
        const val ACTION_CANCEL_ALL = "com.awd.teledrive.ACTION_CANCEL_ALL"
        const val ACTION_CANCEL_BACKGROUND_OP = "com.awd.teledrive.ACTION_CANCEL_BACKGROUND_OP"
        const val EXTRA_UNIQUE_ID = "extra_unique_id"
        const val EXTRA_OP_ID = "extra_op_id"
        private const val START_GRACE_MS = 15_000L
        private const val NOTIF_MIN_INTERVAL_MS = 500L
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_CANCEL_TRANSFER -> {
                val uniqueId = intent.getStringExtra(EXTRA_UNIQUE_ID)
                if (uniqueId != null) {
                    if (uniqueId.startsWith("sync_")) {
                        transferRepository.cancelAllTransfers(notifyExternal = true)
                        shutDown()
                    } else {
                        transferRepository.cancelTransfer(uniqueId)
                    }
                }
            }
            ACTION_CANCEL_BACKGROUND_OP -> {
                val opId = intent.getStringExtra(EXTRA_OP_ID)
                if (!opId.isNullOrBlank()) {
                    transferRepository.cancelBackgroundOp(opId)
                }
            }
            ACTION_CANCEL_ALL -> {
                transferRepository.cancelAllTransfers(notifyExternal = true)
                shutDown()
            }
            null -> {
                // A new transfer was queued via startForegroundService(). Always re-assert foreground
                // so Android 12+'s mandatory startForeground() contract is never violated, even if a
                // previous batch was about to stop the service.
                isStopping = false
                sawActiveSinceStart = false
                val notification = lastForegroundNotification
                    ?: createNotification(getString(R.string.preparing), 0f, true)
                try {
                    startForegroundCompat(notification)
                } catch (_: Exception) {
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // "specialUse": a user-started upload can take many hours; dataSync is limited to
            // 6 hours a day on Android 15+ (the app is not distributed through Google Play).
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        lastForegroundNotification = notification
    }

    private fun safeNotify(
        notificationManager: NotificationManager,
        id: Int,
        notification: android.app.Notification
    ) {
        try {
            notificationManager.notify(id, notification)
        } catch (t: Throwable) {
            Log.w("TransferService", "Notification update skipped ($id): ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun shutDown() {
        isStopping = true
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID) }
        val stopId = latestStartId
        if (stopId > 0) {
            stopSelfResult(stopId)
        } else {
            stopSelf()
        }
    }

    /** Android 15+ time limit reached (should not happen with specialUse): stop cleanly instead of crashing. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        shutDown()
    }

    override fun onDestroy() {
        isStopping = true
        serviceScope.cancel()
        // Make sure the ongoing progress notification never outlives the service.
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // Dismiss any previous completed summary notification when a new transfer service session starts
        notificationManager.cancel(COMPLETED_NOTIFICATION_ID)

        val notification = createNotification(getString(R.string.preparing), 0f, true)
        try {
            startForegroundCompat(notification)
        } catch (t: Throwable) {
            Log.w("TransferService", "startForeground in onCreate rejected: ${t.javaClass.simpleName}: ${t.message}")
            isStopping = true
            stopSelf()
            return
        }

        serviceScope.launch {
            transferRepository.backgroundOpCompletedEvents.collect { done ->
                try {
                    if (done.completed <= 0 && done.skipped <= 0) return@collect
                    val summaryText = when (done.kind) {
                        TransferRepository.BackgroundOpKind.MOVE ->
                            com.awd.teledrive.data.repository.MoveCopyEngine.formatCompletionSummary(
                                isCopy = false,
                                doneCount = done.completed,
                                skippedCount = done.skipped,
                                skipReasons = done.skipReasons,
                                destLabel = done.destLabel
                            )
                        TransferRepository.BackgroundOpKind.COPY ->
                            com.awd.teledrive.data.repository.MoveCopyEngine.formatCompletionSummary(
                                isCopy = true,
                                doneCount = done.completed,
                                skippedCount = done.skipped,
                                skipReasons = done.skipReasons,
                                destLabel = done.destLabel
                            )
                        TransferRepository.BackgroundOpKind.VAULT_MOVE ->
                            if (done.completed == 1) getString(R.string.bg_op_vault_move_completed_single)
                            else getString(R.string.bg_op_vault_move_completed_count, done.completed)
                    }
                    safeNotify(notificationManager, COMPLETED_NOTIFICATION_ID, createCompletedSummaryNotification(summaryText))
                    summaryShown = true
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.e("TransferService", "Failed posting background op summary: ${t.message}", t)
                }
            }
        }

        serviceScope.launch {
            delay(400)
            kotlinx.coroutines.flow.combine(
                transferRepository.transfers,
                transferRepository.keepAlive,
                transferRepository.backgroundOps,
                transferRepository.sessionUploadSummary,
                transferRepository.sessionDownloadSummary
            ) { t, k, bg, upSummary, downSummary ->
                ServiceNotificationSnapshot(t, k, bg, upSummary, downSummary)
            }
                .collectLatest { snap ->
                try {
                if (isStopping) return@collectLatest
                val transfers = snap.transfers
                val holds = snap.holds
                val bgOps = snap.bgOps
                val upSummary = snap.uploadSummary
                val downSummary = snap.downloadSummary

                val allValues = transfers.values.toList()
                val transferring = allValues.filter {
                    it.status != TransferRepository.Status.COMPLETED &&
                        it.status != TransferRepository.Status.CANCELLED &&
                        !it.status.startsWith(TransferRepository.Status.FAILED) &&
                        !it.status.startsWith("Gagal") &&
                        !it.status.startsWith("Failed")
                }

                val activeBgOps = bgOps.values.filter { !it.isTerminal }.sortedBy { it.startedAtMs }
                if (transferring.isEmpty() && activeBgOps.isNotEmpty()) {
                    sawActiveEver = true
                    sawActiveSinceStart = true
                    if (summaryShown) {
                        summaryShown = false
                        notificationManager.cancel(COMPLETED_NOTIFICATION_ID)
                    }
                    // Single source of truth: show primary active operation cleanly without blending unrelated ops.
                    val primary = activeBgOps.first()
                    val isPreparing = primary.phase == com.awd.teledrive.data.repository.OperationPhase.PREPARING
                    val doneItems = primary.completed.coerceIn(0, primary.total.coerceAtLeast(0))
                    val totalItems = primary.total.coerceAtLeast(0)
                    val progress = primary.progressFraction
                    val pct = primary.percentage
                    val isIndeterminate = isPreparing || primary.isIndeterminate || totalItems <= 0
                    val waitingNet = primary.waitingForNetwork
                    val floodSec = primary.waitingFloodSec
                    val coolDownSec = primary.waitingCoolDownSec
                    val waitingPacing = primary.waitingTelegramPacing

                    // Privacy rule: Vault notifications NEVER expose file or folder names.
                    val baseText = when {
                        isPreparing && primary.kind == TransferRepository.BackgroundOpKind.COPY ->
                            if (primary.preparingScannedCount > 0) getString(R.string.progress_preparing_copy_count, primary.preparingScannedCount)
                            else getString(R.string.progress_preparing_copy)
                        isPreparing && primary.kind == TransferRepository.BackgroundOpKind.MOVE ->
                            if (primary.preparingScannedCount > 0) getString(R.string.progress_preparing_move_count, primary.preparingScannedCount)
                            else getString(R.string.progress_preparing_move)
                        primary.kind == TransferRepository.BackgroundOpKind.MOVE ->
                            if (isIndeterminate) getString(R.string.bg_op_moving_count_only, doneItems, totalItems)
                            else getString(R.string.bg_op_moving_notif, doneItems, totalItems, pct)
                        primary.kind == TransferRepository.BackgroundOpKind.COPY ->
                            if (isIndeterminate) getString(R.string.bg_op_copying_count_only, doneItems, totalItems)
                            else getString(R.string.bg_op_copying_notif, doneItems, totalItems, pct)
                        else ->
                            getString(R.string.bg_op_vault_moving_notif, doneItems, totalItems, pct)
                    }
                    val notifContent = when {
                        waitingNet -> "$baseText · ${getString(R.string.bg_op_waiting_network)}"
                        floodSec > 0 -> {
                            val waitLabel = com.awd.teledrive.data.repository.TelegramSendGate.formatWaitCountdown(floodSec)
                            "$baseText · ${getString(R.string.bg_op_waiting_flood_formatted, waitLabel)}"
                        }
                        coolDownSec > 0 -> {
                            val waitLabel = com.awd.teledrive.data.repository.TelegramSendGate.formatWaitCountdown(coolDownSec)
                            "$baseText · ${getString(R.string.bg_op_cooling_down, waitLabel)}"
                        }
                        waitingPacing -> "$baseText · ${getString(R.string.bg_op_waiting_telegram)}"
                        else -> baseText
                    }
                    val cancelOpId = if (activeBgOps.size == 1 && !isPreparing) primary.opId else null
                    val notifKey = "bg|$notifContent|$pct|$isIndeterminate|${cancelOpId.orEmpty()}|${activeBgOps.size}"
                    if (notifKey == lastNotifKey) {
                        return@collectLatest
                    }
                    val nowMs = System.currentTimeMillis()
                    val elapsed = nowMs - lastNotifPostedAtMs
                    if (lastNotifKey != null && elapsed < NOTIF_MIN_INTERVAL_MS) {
                        delay(NOTIF_MIN_INTERVAL_MS - elapsed)
                        if (isStopping) return@collectLatest
                    }
                    val bgNotif = createNotification(
                        content = notifContent,
                        progress = progress,
                        ongoing = true,
                        uniqueId = null,
                        isMulti = cancelOpId == null,
                        indeterminate = isIndeterminate,
                        backgroundOpId = cancelOpId
                    )
                    if (!isStopping) {
                        lastForegroundNotification = bgNotif
                        lastNotifKey = notifKey
                        lastNotifPostedAtMs = System.currentTimeMillis()
                        safeNotify(notificationManager, NOTIFICATION_ID, bgNotif)
                    }
                    return@collectLatest
                }

                if (transferring.isEmpty() && holds.isNotEmpty()) {
                    // A big upload is between two parts (or waiting to continue): never stop here,
                    // Android would not let the app start the service again from the background.
                    val holdText = holds.values.first()
                    val notifKey = "hold|$holdText"
                    if (notifKey != lastNotifKey) {
                        val held = createNotification(holdText, 0f, true, null, true, indeterminate = true)
                        lastForegroundNotification = held
                        lastNotifKey = notifKey
                        lastNotifPostedAtMs = System.currentTimeMillis()
                        safeNotify(notificationManager, NOTIFICATION_ID, held)
                    }
                    return@collectLatest
                }
                if (transferring.isEmpty()) {
                    lastNotifKey = null
                    val completedUpCount = upSummary?.takeIf { it.isTerminal }?.completedCount ?: 0
                    val completedDownCount = downSummary?.takeIf { it.isTerminal }?.completedCount ?: 0
                    if (!summaryShown && sawActiveEver && (completedUpCount > 0 || completedDownCount > 0)) {
                        val summaryText = when {
                            completedUpCount > 0 -> {
                                if (completedUpCount == 1) {
                                    getString(R.string.upload_completed_single)
                                } else {
                                    getString(R.string.uploads_completed_count, completedUpCount)
                                }
                            }
                            completedDownCount > 0 -> {
                                if (completedDownCount == 1) {
                                    getString(R.string.download_completed_single)
                                } else {
                                    getString(R.string.downloads_completed_count, completedDownCount)
                                }
                            }
                            else -> getString(R.string.all_transfers_completed)
                        }

                        // Post the summary with a separate ID so removing the progress notification never removes it
                        val completedNotification = createCompletedSummaryNotification(summaryText)
                        safeNotify(notificationManager, COMPLETED_NOTIFICATION_ID, completedNotification)
                        summaryShown = true
                    }
                    val capturedStartId = latestStartId
                    if (!sawActiveSinceStart) {
                        // A transfer was just requested but is not registered yet (still preparing).
                        // Wait; a new emission cancels this wait through collectLatest.
                        delay(START_GRACE_MS)
                    }
                    finishIfIdle(notificationManager, capturedStartId)
                } else {
                    sawActiveEver = true
                    sawActiveSinceStart = true
                    if (summaryShown) {
                        // A new batch started on the same service instance: hide the old summary.
                        summaryShown = false
                        notificationManager.cancel(COMPLETED_NOTIFICATION_ID)
                    }
                    val activeUploads = transferring.filter { !it.isDownload }
                    val activeDownloads = transferring.filter { it.isDownload }

                    // Prioritize uploads if any uploads are active so stale downloads never hijack upload notifications
                    val isUploadingSession = activeUploads.isNotEmpty()
                    val activeSessionItems = if (isUploadingSession) activeUploads else activeDownloads
                    val sessionSummary = if (isUploadingSession) {
                        upSummary?.takeIf { !it.isTerminal }
                    } else {
                        downSummary?.takeIf { !it.isTerminal }
                    }

                    // Unified session truth (F9): totalCount, completedCount, and byte-size percentage come from
                    // TransferBatchSessionTracker so stale historical DB rows never pollute counts or %.
                    val totalBatchCount = sessionSummary?.totalCount?.coerceAtLeast(activeSessionItems.size)
                        ?: activeSessionItems.size
                    val completedCount = (sessionSummary?.completedCount ?: 0).coerceIn(0, totalBatchCount)
                    val isIndeterminate = sessionSummary?.isIndeterminate ?: (activeSessionItems.sumOf { it.totalSize.coerceAtLeast(0L) } <= 0L)
                    val percentage = if (isIndeterminate) {
                        0
                    } else {
                        (sessionSummary?.percentage ?: run {
                            val totalBytes = activeSessionItems.sumOf { it.totalSize.coerceAtLeast(0L) }
                            val doneBytes = activeSessionItems.sumOf {
                                val itemSize = it.totalSize.coerceAtLeast(0L)
                                maxOf(it.downloadedSize.coerceAtLeast(0L), (it.progress.coerceIn(0f, 1f) * itemSize).toLong())
                                    .coerceAtMost(itemSize)
                            }
                            com.awd.teledrive.data.repository.OperationProgressStore
                                .floorSizePercent(doneBytes, totalBytes)
                                .coerceIn(0, 99)
                        }).coerceIn(0, 99)
                    }
                    val progress = if (isIndeterminate) {
                        0f
                    } else {
                        (sessionSummary?.progressFraction ?: (percentage / 100f)).coerceIn(0f, 0.99f)
                    }

                    val notifContent: String
                    val notifUniqueId: String?
                    val notifIsMulti: Boolean
                    if (totalBatchCount == 1 && activeSessionItems.size == 1) {
                        val transfer = activeSessionItems.first()
                        val text = when {
                            holds.isNotEmpty() && !transfer.isDownload -> holds.values.first()
                            transfer.status.startsWith("Memecah") || transfer.status.startsWith("Splitting") ->
                                getString(R.string.splitting_file, transfer.fileName)
                            transfer.status.startsWith("Menggabungkan") || transfer.status.startsWith("Merging") ->
                                getString(R.string.merging_file, transfer.fileName)
                            transfer.isDownload -> getString(R.string.downloading_file, transfer.fileName)
                            else -> getString(R.string.uploading_file, transfer.fileName)
                        }
                        notifContent = if (isIndeterminate) text else "$text ($percentage%)"
                        notifUniqueId = transfer.remoteUniqueId
                        notifIsMulti = false
                    } else {
                        // Exact sequential completed/total count matching Home & Transfers (no +1 off-by-one, no stale rows).
                        val runningCount = sessionSummary?.runningCount
                            ?: activeSessionItems.count { it.status != TransferRepository.Status.QUEUED }
                        val text = if (isUploadingSession) {
                            if (runningCount > 1) {
                                getString(R.string.uploading_parallel_notif, completedCount, totalBatchCount, runningCount)
                            } else {
                                getString(R.string.uploading_batch_progress, completedCount, totalBatchCount)
                            }
                        } else {
                            getString(R.string.downloading_batch_progress, completedCount, totalBatchCount)
                        }
                        notifContent = if (isIndeterminate) text else "$text ($percentage%)"
                        notifUniqueId = null
                        notifIsMulti = true
                    }

                    val notifKey = "$notifContent|$percentage|$isIndeterminate|$notifIsMulti|${notifUniqueId.orEmpty()}"
                    if (notifKey == lastNotifKey) {
                        return@collectLatest
                    }
                    val nowMs = System.currentTimeMillis()
                    val elapsed = nowMs - lastNotifPostedAtMs
                    if (lastNotifKey != null && elapsed < NOTIF_MIN_INTERVAL_MS) {
                        delay(NOTIF_MIN_INTERVAL_MS - elapsed)
                        if (isStopping) return@collectLatest
                    }
                    val notification = createNotification(
                        content = notifContent,
                        progress = progress,
                        ongoing = true,
                        uniqueId = notifUniqueId,
                        isMulti = notifIsMulti,
                        indeterminate = isIndeterminate
                    )
                    if (!isStopping) {
                        lastForegroundNotification = notification
                        lastNotifKey = notifKey
                        lastNotifPostedAtMs = System.currentTimeMillis()
                        safeNotify(notificationManager, NOTIFICATION_ID, notification)
                    }
                }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.e("TransferService", "Transfer notification loop error: ${t.message}", t)
                }
            }
        }
    }

    private suspend fun finishIfIdle(notificationManager: NotificationManager, initialStartId: Int) {
        var stopTargetId = initialStartId
        while (!isStopping) {
            // Only stop when no newer start request arrived since we became idle; otherwise keep
            // running for the new batch.
            if (stopSelfResult(stopTargetId)) {
                isStopping = true
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                runCatching { notificationManager.cancel(NOTIFICATION_ID) }
                return
            }
            stopTargetId = latestStartId
            val waiting = createNotification(getString(R.string.preparing), 0f, true)
            lastForegroundNotification = waiting
            safeNotify(notificationManager, NOTIFICATION_ID, waiting)
            delay(START_GRACE_MS)
        }
    }

    private fun createCompletedSummaryNotification(content: String): android.app.Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_stat_telenest)
            .setLargeIcon(appLogoBitmap)
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
    }

    private fun createNotification(
        content: String,
        progress: Float,
        ongoing: Boolean,
        uniqueId: String? = null,
        isMulti: Boolean = false,
        indeterminate: Boolean = false,
        backgroundOpId: String? = null
    ): android.app.Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_stat_telenest)
            .setLargeIcon(appLogoBitmap)
            .setProgress(100, (progress * 100f).roundToInt().coerceIn(0, 100), indeterminate)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )

        if (ongoing) {
            if (backgroundOpId != null) {
                val cancelOpIntent = Intent(this, TransferService::class.java).apply {
                    action = ACTION_CANCEL_BACKGROUND_OP
                    putExtra(EXTRA_OP_ID, backgroundOpId)
                }
                val pendingCancelOp = PendingIntent.getService(
                    this,
                    backgroundOpId.hashCode(),
                    cancelOpIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.cancel), pendingCancelOp)
            } else if (uniqueId != null) {
                val cancelIntent = Intent(this, TransferService::class.java).apply {
                    action = ACTION_CANCEL_TRANSFER
                    putExtra(EXTRA_UNIQUE_ID, uniqueId)
                }
                val pendingCancel = PendingIntent.getService(
                    this,
                    uniqueId.hashCode(),
                    cancelIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.cancel), pendingCancel)
            } else if (isMulti) {
                val cancelAllIntent = Intent(this, TransferService::class.java).apply {
                    action = ACTION_CANCEL_ALL
                }
                val pendingCancelAll = PendingIntent.getService(
                    this,
                    1002,
                    cancelAllIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.cancel_all), pendingCancelAll)
            }
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "${getString(R.string.app_name)} ${getString(R.string.transfers)}",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private data class ServiceNotificationSnapshot(
        val transfers: Map<String, com.awd.teledrive.data.model.TransferInfo>,
        val holds: Map<String, String>,
        val bgOps: Map<String, TransferRepository.BackgroundOpProgress>,
        val uploadSummary: com.awd.teledrive.data.repository.TransferBatchSummary?,
        val downloadSummary: com.awd.teledrive.data.repository.TransferBatchSummary?
    )
}
