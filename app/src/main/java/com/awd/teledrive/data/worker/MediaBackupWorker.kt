package com.awd.teledrive.data.worker

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * Left only so that a Folder Sync job queued by 3.9.6-beta or older (removed in 3.9.7-beta) finds
 * its class, does nothing and finishes. MainActivity cancels those jobs at start; do not reuse.
 */
class MediaBackupWorker(
    context: Context,
    workerParams: WorkerParameters
) : Worker(context, workerParams) {
    override fun doWork(): Result = Result.success()
}
