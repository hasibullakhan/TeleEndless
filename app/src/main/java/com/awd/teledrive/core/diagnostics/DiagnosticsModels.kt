package com.awd.teledrive.core.diagnostics

import kotlinx.serialization.Serializable

/**
 * Schema & redaction versions embedded in every diagnostics export and privacy manifest.
 */
object DiagnosticsSchema {
    const val SCHEMA_VERSION = "2.0"
    const val REDACTION_VERSION = "r2"
}

enum class OpType(val wire: String) {
    COPY("copy"),
    MOVE("move"),
    UPLOAD("upload"),
    DOWNLOAD("download"),
    DELETE("delete"),
    TRASH("trash"),
    RESTORE("restore"),
    BACKUP("backup"),
    MANIFEST_SYNC("manifest_sync"),
    VAULT_LOCK("vault_lock"),
    VAULT_UNLOCK("vault_unlock"),
    VAULT_MOVE("vault_move"),
    VAULT_UPLOAD("vault_upload"),
    VAULT_RESTORE("vault_restore")
}

enum class LocationKind(val wire: String) {
    SAVED("saved"),
    FOLDER("folder"),
    CHANNEL("channel"),
    TRASH("trash"),
    VAULT("vault"),
    PHONE("phone"),
    GALLERY("gallery"),
    UNKNOWN("unknown")
}

enum class OpOutcome(val wire: String) {
    OK("ok"),
    PARTIAL("partial"),
    FAIL("fail"),
    CANCEL("cancel"),
    SKIP("skip")
}

enum class ExportScope(val wire: String) {
    STANDARD_14D("standard_14d"),
    FULL("full")
}

enum class FilenameMode(val wire: String) {
    EXCLUDED("excluded"),
    HASHED("hashed")
}

enum class StoragePressure(val wire: String) {
    NORMAL("normal"),
    LOW_HALF("low_half"),
    CRITICAL_PAUSE_DETAILED("critical_pause_detailed")
}

enum class TdConnectionEnum(val wire: String) {
    WAITING_FOR_NETWORK("waiting_for_network"),
    CONNECTING_TO_PROXY("connecting_to_proxy"),
    CONNECTING("connecting"),
    UPDATING("updating"),
    READY("ready"),
    CLOSED("closed"),
    UNKNOWN("unknown")
}

enum class TdAuthEnum(val wire: String) {
    READY("ready"),
    WAITING("waiting"),
    LOGGING_OUT("logging_out"),
    CLOSING("closing"),
    CLOSED("closed"),
    UNKNOWN("unknown")
}

enum class NetworkTransportEnum(val wire: String) {
    WIFI("wifi"),
    MOBILE("mobile"),
    ETHERNET("ethernet"),
    OTHER("other"),
    OFFLINE("offline"),
    UNKNOWN("unknown")
}

data class StageRecord(
    val index: Int,
    val total: Int,
    val name: String,
    val ok: Int = 0,
    val fail: Int = 0,
    val durationMs: Long = 0L
)

/**
 * Copy/Move-specific observability payload (Section 6.2 — required for beta.5 root-cause diagnosis).
 * All fields are structural counts, enums, and durations — zero filenames or chat titles.
 */
data class CopyMoveTelemetry(
    val eligibleCount: Int = 0,
    val ineligibleCount: Int = 0,
    val ineligibleReasons: Map<String, Int> = emptyMap(),
    val batchSize: Int = 0,
    val windowCount: Int = 0,
    val barrierWaitMaxMs: Long = 0L,
    val barrierWaitSumMs: Long = 0L,
    val execMode: String = "unknown", // batch_seq, single_parallel, mixed, same_chat_local
    val plannedWorkers: Int = 0,
    val actualWorkers: Int = 0,
    val confirmConcurrency: Int = 0,
    val channelCapacity: Int = 0,
    val channelTruncatedCount: Int = 0,
    val channelDropCount: Int = 0,
    val criticalSpillCount: Int = 0,
    val captionTruncatedCount: Int = 0,
    val duplicateSkipCount: Int = 0,
    val duplicateBehaviour: String = "none",
    val largeFileCount: Int = 0,
    val splitFileCount: Int = 0,
    val resumed: Boolean = false,
    val phaseMs: Map<String, Long> = emptyMap(),
    val gateTier: String = "",
    val gateRateIps: Double = 0.0,
    val gatePeakConc: Int = 0,
    val floodServerSec: Int = 0,
    val floodUntilMs: Long = 0L,
    val resumeRateIps: Double = 0.0,
    val itemsBeforeFlood: Int = 0,
    val countdownSource: String = ""
)

data class OperationSummary(
    val opId: String,
    val type: OpType,
    val slotLabel: String,
    val startWallMs: Long,
    val endWallMs: Long,
    val durationMs: Long,
    val outcome: OpOutcome,
    val sourceKind: LocationKind = LocationKind.UNKNOWN,
    val destKind: LocationKind = LocationKind.UNKNOWN,
    val itemCount: Int = 0,
    val totalBytes: Long = 0L,
    /** Confirmed completed bytes (-1L when omitted by legacy callers). */
    val confirmedBytes: Long = -1L,
    val successCount: Int = 0,
    val failCount: Int = 0,
    val skipCount: Int = 0,
    val conflictCount: Int = 0,
    val retryCount: Int = 0,
    val retryBackoffTotalMs: Long = 0L,
    val rateLimit429Count: Int = 0,
    val rateLimitWaitTotalSec: Int = 0,
    val timeoutCount: Int = 0,
    val errorClass: String = "",
    val errorCode: Int = 0,
    val failStage: String = "",
    val cancelStage: String = "",
    val cancelDoneCount: Int = 0,
    val netAtStart: String = "unknown",
    val meteredAtStart: Boolean = false,
    val tdConnAtStart: String = "unknown",
    val tdAuthAtStart: String = "unknown",
    val batteryStartPct: Int = -1,
    val batteryEndPct: Int = -1,
    val chargingAtStart: Boolean = false,
    val queueWaitingAtStart: Int = 0,
    val parallelism: Int = 1,
    val heapUsedMb: Long = 0L,
    val heapMaxMb: Long = 0L,
    val stages: List<StageRecord> = emptyList(),
    val copyMove: CopyMoveTelemetry? = null,
    /** Optional per-install HMAC tokens (only emitted when user selects FilenameMode.HASHED). */
    val hashedNameTokens: List<String> = emptyList()
)

@Serializable
data class ExitRecord(
    val timestampMs: Long,
    val pid: Int = 0,
    val reasonCode: Int,
    val reasonName: String,
    val status: Int = 0,
    val pssKb: Long = 0L,
    val rssKb: Long = 0L,
    val description: String = "none",
    val traceFile: String = "",
    val traceBytes: Int = 0,
    val recordedSeqDay: Long = 0L
)

@Serializable
data class DailyAggregate(
    val dayKey: String,
    val seqDay: Long = 0L,
    val opCounts: MutableMap<String, Int> = LinkedHashMap(),
    val okCount: Int = 0,
    val failCount: Int = 0,
    val cancelCount: Int = 0,
    val itemCountTotal: Int = 0,
    val bytesTotal: Long = 0L,
    val copyMoveDurBuckets: MutableMap<String, Int> = LinkedHashMap(),
    val errorClasses: MutableMap<String, Int> = LinkedHashMap(),
    val crashCount: Int = 0,
    val exitCount: Int = 0,
    val anrExitCount: Int = 0,
    val lowMemExitCount: Int = 0,
    val nativeCrashExitCount: Int = 0,
    val netOpCounts: MutableMap<String, Int> = LinkedHashMap(),
    val tdReconnectCount: Int = 0,
    val offlineTotalSec: Long = 0L,
    val minFreeStorageBytes: Long = -1L,
    val heapPressureCount: Int = 0,
    val diagWriteFailCount: Int = 0,
    val versionsSeen: MutableSet<String> = LinkedHashSet(),
    val sessionCount: Int = 0,
    val foregroundTotalSec: Long = 0L
)

@Serializable
data class SessionSummary(
    val sessionId: String,
    val startWallMs: Long,
    val endWallMs: Long,
    val durationSec: Long,
    val foregroundSec: Long,
    val appVersion: String,
    val versionCode: Int,
    val slotLabel: String,
    val screenDwellSec: Map<String, Long> = emptyMap(),
    val lastAction: String = "none",
    val opCount: Int = 0,
    val errorCount: Int = 0,
    val coldStartFirstFrameMs: Long = -1L,
    val recordedSeqDay: Long = 0L
)

@Serializable
data class DiagnosticsMeta(
    val schemaVersion: String = DiagnosticsSchema.SCHEMA_VERSION,
    val redactionVersion: String = DiagnosticsSchema.REDACTION_VERSION,
    val lastWallMs: Long = 0L,
    val lastElapsedMs: Long = 0L,
    val monotonicSeqDay: Long = 1L,
    val lastDayKey: String = "",
    val lastKnownVersionName: String = "",
    val lastKnownVersionCode: Int = 0,
    val upgradedFromVersion: String = "",
    val slotMap: MutableMap<String, String> = LinkedHashMap(),
    val crashRepeatCounts: MutableMap<String, Int> = LinkedHashMap(),
    val lastFeedbackSentCrashTs: Long = 0L,
    val lastFeedbackSentAtMs: Long = 0L,
    val sequenceCounter: Long = 0L,
    val exitApiUnavailableNote: String = ""
)

data class DiagnosticsPreviewInfo(
    val fileName: String,
    val scope: ExportScope,
    val filenameMode: FilenameMode,
    val detailedDateFrom: String,
    val detailedDateTo: String,
    val crashExitDateRange: String,
    val estimatedSizeBytes: Long,
    val operationCount: Int,
    val timelineEventCount: Int,
    val crashCount: Int,
    val exitCount: Int,
    val tdErrorCount: Int,
    val nonFatalErrorCount: Int,
    val aggregateDayCount: Int,
    val sessionCount: Int,
    val storageDirBytes: Long,
    val corruptSegmentsNoted: Int,
    val privacySummaryPlain: String
)

data class DeviceLiveSnapshot(
    val versionName: String,
    val versionCode: Int,
    val buildType: String,
    val firstInstallTimeMs: Long,
    val lastUpdateTimeMs: Long,
    val upgradedFromVersion: String,
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val apiLevel: Int,
    val locale: String,
    val timezone: String,
    val heapUsedMb: Long,
    val heapTotalMb: Long,
    val heapMaxMb: Long,
    val ramTotalMb: Long,
    val ramAvailableMb: Long,
    val ramLowMemory: Boolean,
    val freeStorageBytes: Long,
    val totalStorageBytes: Long,
    val cacheBytes: Long,
    val databaseBytes: Long,
    val tdlibFilesBytes: Long,
    val diagnosticsDirBytes: Long,
    val batteryPct: Int,
    val batteryCharging: Boolean,
    val powerSaveMode: Boolean,
    val thermalStatus: String,
    val networkTransport: String,
    val networkMetered: Boolean,
    val tdConnectionState: String,
    val tdAuthState: String,
    val activeSlotLabel: String,
    val storagePressure: StoragePressure
)

object DiagnosticsBuckets {
    fun bytesBucket(bytes: Long): String = when {
        bytes <= 0L -> "0B"
        bytes < 100L * 1024 -> "<100KB"
        bytes < 1024L * 1024 -> "100KB-1MB"
        bytes < 10L * 1024 * 1024 -> "1-10MB"
        bytes < 50L * 1024 * 1024 -> "10-50MB"
        bytes < 250L * 1024 * 1024 -> "50-250MB"
        bytes < 1024L * 1024 * 1024 -> "250MB-1GB"
        bytes < 5L * 1024 * 1024 * 1024 -> "1-5GB"
        else -> ">5GB"
    }

    fun storageFreeBucket(bytes: Long): String = when {
        bytes < 0L -> "unknown"
        bytes < 100L * 1024 * 1024 -> "<100MB"
        bytes < 500L * 1024 * 1024 -> "100-500MB"
        bytes < 2L * 1024 * 1024 * 1024 -> "500MB-2GB"
        bytes < 10L * 1024 * 1024 * 1024 -> "2-10GB"
        else -> ">10GB"
    }

    fun durationBucketMs(ms: Long): String = when {
        ms < 1_000L -> "<1s"
        ms < 5_000L -> "1-5s"
        ms < 30_000L -> "5-30s"
        ms < 120_000L -> "30s-2m"
        ms < 600_000L -> "2-10m"
        else -> ">10m"
    }

    fun foregroundBucketSec(sec: Long): String = when {
        sec < 60L -> "<1m"
        sec < 600L -> "1-10m"
        sec < 1800L -> "10-30m"
        sec < 3600L -> "30-60m"
        else -> ">1h"
    }

    fun itemsPerSecString(items: Int, durationMs: Long): String {
        if (items <= 0 || durationMs <= 0L) return "0.0"
        val rate = items * 1000.0 / durationMs.toDouble()
        return String.format(java.util.Locale.US, "%.2f", rate)
    }

    fun mbPerSecString(bytes: Long, durationMs: Long): String {
        if (bytes <= 0L || durationMs <= 0L) return "0.0"
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        val rate = mb * 1000.0 / durationMs.toDouble()
        return String.format(java.util.Locale.US, "%.2f", rate)
    }
}
