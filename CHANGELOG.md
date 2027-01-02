# Changelog

What changed in each TeleEndless (formerly TeleNest) version. Newest first. The release page on GitHub shows the same text for each version.
Versions ending in `-beta` were test releases; their changes are included in the next normal version.

## 3.18.4-beta.3 (2027-01-02)

**OWNER-ONLY BETA (`versionCode = 111`) — Cloud Usage Total Includes Drive Trash Across All Screens + v1→v2 Cache Invalidation (Not for Stable Auto-Update)**

- **Cloud Usage Total Includes Drive Trash Everywhere:**
  - Updated `CloudUsage.totalBytes` and `CloudUsage.totalCount` to sum `Drive + Gallery backup + Vault + Drive Trash` across **Cloud Storage Analysis**, **Home drawer**, **Settings**, and **Profile** so every row in "Where it is" sums cleanly to the top total with zero overlap and zero gap (Gallery trash remains counted inside **Gallery backup** only; Vault trash remains counted inside **Vault** only).
  - Updated the **Drive Trash** row subtitle to **`Deleted Drive files · Included in total`** (`Trash-এ থাকা Drive ফাইল · মোট হিসাবে ধরা আছে`).
- **Clean `beta.2` Cache Invalidation (`v1 → v2`) & Live Exactness:**
  - Bumped `CloudUsageCacheSnapshot.CURRENT_VERSION` from `1` to `2` and deleted mismatched `v1` files on load in `CloudUsageCacheStore`, so upgrading from `3.18.4-beta.2` never displays a stale active-only total or a false `0 B` flash — it shows a brief `Calculating…` state until the live exact total arrives and saves the fresh `v2` snapshot.
  - Verified live reactivity across Drive uploads, split-file completions (counted once at full logical size), Drive trash/restore/permanent delete, folder trash/restore, Gallery backup add/trash/restore/permanent delete, and Vault mutations, with Drive category rows summing identically to the Drive row.
- **Strict Scope & Freeze Lock:** Channel logo behavior, upload/download engines, trash/restore semantics, Secure Folder, Room v8 schema/`DriveDao`/`DatabaseModule`, `DeleteHelpers`, Vault, Gallery, stable-only updater, and all website/CI files remain untouched.

## 3.18.4-beta.2 (2027-01-01)

**OWNER-ONLY BETA (`versionCode = 110`) — Active-Only Cloud Usage Total, Default TeleEndless Logo for All New Normal Channels, and Instant Cached Storage Stats (Not for Stable Auto-Update)**

- **Cloud Usage Total Restored + Clear Drive Trash Labeling:**
  - Restored `CloudUsage.totalBytes` and `CloudUsage.totalCount` to the original active formula (`Drive + Gallery backup + Vault`), excluding **Drive Trash** from total Cloud Usage across Cloud Storage Analysis, Home drawer, Settings, and Profile.
  - Kept the **Drive Trash** row below Vault with exact real logical sizes and counts (including multi-part split files and trashed folders, zero estimates), tappable to open Drive Trash, with subtitle updated to **`Deleted Drive files · Not included in total`** (`Trash-এ থাকা Drive ফাইল · মোট হিসাবে ধরা নয়`).
- **Default TeleEndless Logo on All New Normal Telegram Channels:**
  - Generalized logo rendering and photo assignment into `ChannelLogoHelper` (`512×512` TeleEndless logo on solid white JPEG, 1 bounded retry after `1.5s` on transient failure, never modifies existing channels or chats with an existing photo, never blocks creation or backup).
  - Applied automatically to newly created **Drive channel folders** (`createFolder`), **picker channel folders** (`createFolderForPicker`), and **Gallery backup channels** (`ensureChannel`), while keeping **Secure Folder** (`createSecureFolder`) untouched without a logo.
- **Instant Cloud Storage Stats (Zero `0 B / 0 items` Flash):**
  - Added atomic per-slot disk caching (`CloudUsageCacheStore` under `noBackupFilesDir/cloud_usage_cache/<slot>.json`, zero Room schema changes) and a hot singleton `CloudUsageRepository.state` `StateFlow` seeded synchronously from disk on Frame 1 while live Room/Gallery/Vault stats refresh in the background with `coalesceAfterFirst { 150L }` (0 ms first emission).
  - On a first uncached load (before any snapshot exists on disk), Cloud Storage Analysis, Home drawer, Settings, and Profile now show **`Calculating…`** (`হিসাব হচ্ছে…`) instead of falsely flashing `0 B / 0 items`, then immediately switch to exact live numbers.
  - Cleared per-slot cache cleanly on account slot removal in `AuthRepository.clearSlotData()`.
- **Strict Scope & Freeze Lock:** Vault, `createSecureFolder()`, Copy/Move, upload/cancel, delete mutation (`DeleteHelpers`), Room v8 schema/`DriveDao`/`DatabaseModule`, cloud manifest format, `[ENC]`, package `com.awd.teledrive`, Compose BOM `2025.02.00`, stable-only updater, and website/CI files remain untouched.

## 3.18.4-beta.1 (2027-01-01)

**OWNER-ONLY BETA (`versionCode = 109`) — Cloud Storage Analysis "Drive Trash" Row + Default TeleEndless Logo for New Gallery Backup Channels (Not for Stable Auto-Update)**

- **Cloud Storage Analysis — Drive Trash Row:**
  - Added a dedicated **Drive Trash** row (`Deleted Drive files in Trash`) directly below **Vault** in **Cloud Storage Analysis**, showing exact deleted Drive file count and logical storage size (always visible even at `0 items` / `0 B`).
  - Added `DriveBinStatsComputer` and `DriveRepository.getDriveBinStats()` with zero Room schema or DAO changes: resolves full logical sizes for multi-part split files (`> 2 GB`) across all parts (never Part 0 alone), includes files inside trashed virtual/channel folders and manifest-trashed containers, and prevents double-counting so moving items between Drive and Trash keeps total cloud usage invariant.
  - Added Drive Trash into `CloudUsage` totals (`Drive + Gallery backup + Vault + Drive Trash`) so the "Where it is" rows sum cleanly to total Cloud Usage across Home, Settings, Profile, and Cloud Storage Analysis.
  - Tapping **Drive Trash** navigates straight to Drive Trash via `MainActivity.pendingHomeSection`.
- **Telegram Gallery Backup Channel — Default TeleEndless Logo:**
  - When a brand-new Gallery backup channel is created (`GalleryBackupEngine.ensureChannel()` → `createGalleryChannel()`), TeleEndless now sets the `512×512` TeleEndless logo (rendered on a solid white background JPEG via `GalleryChannelLogoHelper`) as the channel profile photo via `GalleryTelegram.setChannelPhoto()`.
  - Existing Gallery channels are never modified, and any photo-setting error is logged and swallowed so Gallery backup can never be blocked.
- **Strict Scope & Freeze Lock:** Vault, Copy/Move, upload/cancel, delete mutation (`DeleteHelpers`), Room v8 schema/`DriveDao`/`DatabaseModule`, cloud manifest format, `[ENC]`, package `com.awd.teledrive`, Compose BOM `2025.02.00`, stable-only updater, and website/CI files remain untouched.

## 3.18.3 (2026-12-30)

**STABLE RELEASE (`versionCode = 108`) — False-Fail / Duplicate Upload Fix & Home Crash Fix (Owner Phone-Tested on `3.18.3-beta.1`)**

- **Upload False-Fail & Duplicate Prevention:**
  - Unblocked `pendingMessageSends` immediately on `UpdateMessageSendSucceeded` inside `slotUpdates.collect` before the serial DB/manifest queue, eliminating confirmation lag during concurrent uploads on slow mobile data.
  - Replaced premature red `"Upload failed"` on temporary-ID `404` responses with a neutral **Confirming with Telegram…** phase and bounded connected reconciliation (`3s, 8s, 15s, 30s, 60s, 90s`) scanning Room + multi-page `GetChatHistory` via `HomeUploadReconcile` (`remoteUniqueId` → exact caption + size → folder + name + size), guarded by a monotonic `preSendMaxConfirmedMsgId` floor so intentional manual re-picks still upload normally.
  - Stopped deleting temporary messages and preserved pending metadata on uncertain confirmations; late-arriving `UpdateMessageSendSucceeded` events resolve cleanly without creating duplicates or inflating `failedCount` in the Home transfer banner.
  - Added neutral **Unverified** state with **Check again** (reconciles first), unlocking explicit **Upload again** only when Telegram proves the file is absent; added hard reconcile gates before retries, stall resends, and auto-resume resends, fixed the async `UploadJobStore` overwrite race via `saveIfAbsent`/`upsert`, and added privacy-safe reconcile diagnostics (`send_404_enter`, `reconcile_*`, `send_result_lag`, `retry_blocked_dup`).
- **Home `TextStringSimpleNode.draw` (`paragraph=null`) Crash Fix:**
  - Stopped 60–120fps animated `Text` recomposition in `HomeIncomingListItem` and `HomeIncomingGridCard` (kept smooth progress animation inside graphical progress indicator lambdas only; percentage text reads discrete progress).
  - Removed the `AnimatedVisibility(fade + slide)` `GraphicsLayer` wrapper around rapidly mutating `HomeTransferBanner` (`HomeTransferBatchCard`) and its redundant `.clip(...)` on `Surface`, while keeping Compose BOM locked at `2025.02.00`.
- **Verification & Scope Lock:** Owner phone-tested and verified on `3.18.3-beta.1`. Vault, `GalleryTelegram`, Copy/Move, flood gate (`TelegramSendGate`), Delete/Trash, Room v8 schema, manifest format, `[ENC]`, package `com.awd.teledrive`, and stable-only updater remain untouched.

## 3.18.3-beta.1 (2026-12-29)

**OWNER-ONLY BETA (`versionCode = 107`) — Upload Confirmation Reconciliation (Zero False-Fail / Duplicate Retries) + Home `TextStringSimpleNode` Crash Hardening (Not for Stable Auto-Update)**

- **Upload False-Fail & Duplicate Prevention (Slice 1):**
  - Unblocked `pendingMessageSends` immediately on `UpdateMessageSendSucceeded` inside `slotUpdates.collect` before the serial `sendResults` DB/manifest queue, eliminating multi-second confirmation stalls during concurrent uploads on slow mobile data.
  - Replaced instant `404 Message send state uncertain` red failure with a neutral **Confirming with Telegram…** (`CONFIRMING`) phase and bounded connected reconciliation (`3s, 8s, 15s, 30s, 60s, 90s`) scanning Room + up to 15 pages / 60 messages of `TdApi.GetChatHistory` via `HomeUploadReconcile` (`remoteUniqueId` → exact caption+size → folder+name+size) guarded by a monotonic `preSendMaxConfirmedMsgId` floor so intentional manual re-picks never falsely match older copies.
  - Stopped calling `TdApi.DeleteMessages(temporaryMessageId)` and preserved `pendingSendMetaMap` on uncertain confirmations; resolved late-arriving `UpdateMessageSendSucceeded` events cleanly even after transitioning to neutral **Unverified** (`UNCONFIRMED`) without ever showing red `"Upload failed"` or inflating `failedCount` in the Home transfer banner.
  - Added neutral **Check again** action on `UNCONFIRMED` items that runs reconcile first, unlocking explicit **Upload again** ONLY when Telegram cleanly proves the file is absent; added hard reconcile gates before all retries, stall resends, and auto-resume `Action.Wait` resends, and fixed the async `UploadJobStore` overwrite race via `saveIfAbsent`/`upsert`.
- **Privacy-Safe Reconcile Diagnostics (Slice 2):**
  - Added structured, PII-free `UploadLifecycleLogger` breadcrumbs (`send_404_enter`, `reconcile_try`, `reconcile_hit`, `reconcile_miss`, `send_result_lag`, `retry_blocked_dup`) without modifying `core/diagnostics/`.
- **Home `TextStringSimpleNode.draw` (`paragraph=null`) Crash Hardening (Slice 3 — Compose BOM Locked at `2025.02.00`):**
  - Stopped 60–120fps `Text` recomposition driven by `animateFloatAsState` in `HomeIncomingListItem` and `HomeIncomingGridCard` (kept smooth progress animation strictly inside graphical `ProgressIndicator` draw lambdas; percentage text reads discrete `item.progress`).
  - Removed the `AnimatedVisibility(fadeIn/fadeOut + slideInVertically/slideOutVertically)` `GraphicsLayer` wrapper around rapidly mutating `HomeTransferBanner` (`HomeTransferBatchCard`) and its redundant `.clip(...)` on `Surface`.
- **Strict Scope & Freeze Lock:** Vault, `GalleryTelegram`, Copy/Move (`awaitSendOutcome` opt-in `reconcileContext = null`), flood gate (`TelegramSendGate`), delete/trash, Room v8 schema, manifest format, `[ENC]`, package `com.awd.teledrive`, Compose BOM `2025.02.00`, and stable-only updater remain untouched.

## 3.18.2 (2026-12-26)

**STABLE RELEASE (`versionCode = 106`) — Vault-Parity Home Uploads, Instant Single-Transition Cancel All, and Real Upload Lifecycle Diagnostics**

- **Queue-First Instant Home Upload Start (< 1s, Zero `Waiting 0/N · 0 B` Stall):**
  - Moved active Home uploads in `TransferRepository` to a Vault-style lock-free in-memory `StateFlow` queue completely decoupled from Room SQLite and `dbMutex`, eliminating the multi-second SQLite lock contention caused by TDLib `UpdateFile` events on large Drive databases (Downloads remain on Room untouched).
  - Removed the pre-enqueue staging barrier and predecessor `enqueueGates` chain in `DriveRepository`: all picked items appear immediately as queued in exact selection order (`selectionOrder`), and bounded upload workers (3 lanes, max 1 large/split ≥ 256 MB) pick up files immediately and perform a single-pass `URI → jobDir/f/<safeName>` copy with a plain 64 KB buffer, per-chunk cancel checks, a single stall watchdog, and live progress — eliminating double copies and per-chunk coroutine dispatch overhead.
  - Bounded preview thumbnail generation (`3s` image / `5s` video racing the cancel signal) and moved local grid thumbnail generation off the critical path so thumbnails never delay `SendMessage`.
- **Vault-Class Instant Cancel & Cancel All (Single Frame, Permanent):**
  - Individual Cancel and Cancel All now clear folder rows, the Home upload banner (`uploadBatchSummary`), `Transfers`, and `TransferService` notification in one atomic in-memory transition (< 1 ms on UI thread) instead of cancelling 20 Room rows one by one (~3.26 s/row).
  - All disk cleanup (`UploadJobStore`/`SplitUploadStore` journals, staged cache copies, persisted URI permissions) and TDLib `CancelPreliminaryUploadFile` / `DeleteMessages` cleanup run in parallel off the UI thread with zero blocking on `dbMutex` or `SendMessage` responses.
  - User cancellation stays strictly permanent across reconnects and app restarts (with before-and-after async journal guards preventing cancel-race resurrection), while uncancelled uploads interrupted by network drop or app kill recover cleanly via URI/path-backed `UploadJobStore` journals in exact selection order without duplicates.
- **Upload Lifecycle Diagnostics & Real `dur_ms` / `mbps`:**
  - Added privacy-safe upload lifecycle telemetry (`enqueue`, `worker_pickup`, `copy_start`, `first_byte`, `send_start`, `cancel_req`, `cancel_visible`, `cleanup_done`) via `CrashLog` (no raw filenames, paths, URIs, or secrets).
  - Fixed the `releaseUpload()` timing race that logged `dur_ms=0` and inflated `mbps` on upload completion/cancel so every upload operation records true wall duration and real throughput.
- **Strict Freeze & Scope Lock:** Vault (`vault/*`), `GalleryTelegram.kt`, Copy/Move (`MoveCopy*`), `TelegramSendGate.kt`, Delete/Trash (`DeleteHelpers.kt`), Diagnostics internals (`core/diagnostics/*`, `core/CrashLog.kt`), Room schema (`version = 8`), manifest format/markers, `[ENC]` hard stop, package name (`com.awd.teledrive`), folder count fix, stable-only update channel, downloads, and gallery backup remain untouched.

## 3.18.1 (2026-12-26)

**STABLE RELEASE (`versionCode = 105`) — Instant Home Uploads, Immediate & Permanent Cancel, Exact Selection Order, and Waiting Visibility in Transfers**

- **Instant Home Upload Start (Zero "Waiting 0/N" Stall):**
  - Replaced the nested `smallStagingSemaphore` → `smallStagingWindow` staging pipeline (which held staging permits across network uploads and could wedge batches at `Waiting 0/N`) with flat, staging-only bounded semaphores (`uriStagingSemaphore(3)` / `bigStagingSemaphore(1)`) released immediately after local copy completes.
  - Eliminated unbounded blocking `ContentResolver` IPC before `PREPARING` and stopped URI thumbnail decoders from contending with `ContentResolver` during batch staging (thumbnails now decode from the staged local disk copy). Added explicit provider open/read timeouts (`20s`/`25s`) with cancellable stream teardown so a hung document provider never wedges the queue.
  - Preserved exact user selection order (`selectionOrder`) end-to-end across staging, upload queue, `Transfers`, and `UploadJobStore` persistence — even when 1 or 21+ files stage in parallel — while preserving every file's exact filename, size, MIME, timestamps, target folder, and encryption/direct-media metadata.
- **Immediate & Permanent Cancel at Every Phase:**
  - Fixed the `TransferRepository.enqueueTransfer()` cancel-signal race where `cancelSignals.remove(key)` orphaned the live `CompletableDeferred` awaited by active uploads, causing cancel to stall and emit spurious `404 Message send state uncertain` failures.
  - Made individual Cancel and Cancel All take effect immediately and permanently across every phase (`Waiting`, `Preparing`, `Encrypting`, `Flood wait`, `Resuming`, `Splitting`, `Queued`, `Uploading`, and staging→enqueue handoff): real coroutine jobs are cancelled, `awaitSendOutcome` wakes instantly via `select`, `SendMessage` callbacks abort before touching manifest/DB, TDLib uploads/temp messages are stopped and deleted, and `UploadJobStore`/`SplitUploadStore` journals + staged cache files are deleted and marked permanently cancelled so cancelled files never resume on reconnect or relaunch. Only reselecting the files uploads them again.
  - Fixed premature `uploadScheduler` ejection during active cancel so lane release remains race-free and a new batch started immediately after Cancel All begins cleanly with zero wedged permits.
- **Reliable Auto-Resume & Background Continuation:**
  - Uncancelled uploads interrupted by network drop or app kill continue automatically on reconnect/relaunch in selection order without duplicating already-sent files.
  - Kept `TransferService` foreground service held during Home upload staging so backgrounding right after tapping **Upload Now** never kills staging; Copy, Move, and `TelegramSendGate` remain fully intact.
- **Transfers Visibility & Upload Diagnostics:**
  - `Transfers` now surfaces pre-enqueue Home uploads (`Waiting`, `Preparing`, `Encrypting`) deduplicated seamlessly once bound to their transfer key (including alias migration), individually cancellable, plus a one-tap **Cancel All** action in the top bar.
  - Recorded Home upload outcomes and cancels (both queued/active and pre-enqueue staging) into Diagnostics (`OpType.UPLOAD`) so exported diagnostics always capture upload behavior.
- **Strict Scope Lock:** Preserves the delete engine, Room database schema (`version = 8`), cloud manifest format & markers (`[ENC]`, `[VF:]`, `[OTIME:]`, `[TD_SPLIT|...]`), package name (`com.awd.teledrive`), `[ENC]` hard stop, Vault upload engine, and stable-only update channel untouched.

## 3.18.0 (2026-12-26)

**STABLE RELEASE (`versionCode = 104`) — Instant First-Frame Folder Counts & Sizes, Stable-Only Updates, Account-Safe Flood Pacing, and Progress Truth**

- **Instant First-Frame Folder Counts & Sizes (Zero `0 files • 0 B` Flash):**
  - Added an atomic, per-slot persisted folder-stats cache (`FolderStatsCacheStore` in `noBackupFilesDir`, zero Room schema change) storing pre-aggregated recursive counts and logical sizes for virtual folders, nested virtual hierarchies, and channel folders.
  - Wired `DriveRepository.getItems(...)` directly to reactive slot-tagged live SQL `GROUP BY` stats (`coalesceAfterFirst` with `0ms` cold-start delay) plus an inline SQL first-frame fallback on fresh installs/cleared caches — eliminating the 5+ second `0 files • 0 B` cold-start bug and keeping folder counts live on mutations without pull-to-refresh.
  - Added strict per-account slot isolation on account switching and cache cleanup on logout.
- **Strictly Stable-Only In-App Updates:**
  - Removed the in-app beta update channel completely from `UpdateRepository` and `UpdateVersionLogic`.
  - Both automatic startup update popups and manual **Settings → About → Check for Updates** now query `/releases/latest` exclusively and reject drafts, prereleases, and `-beta`/`-rc` tags (while allowing testers who manually installed `3.18.0-beta.6` from GitHub to upgrade cleanly to final stable `v3.18.0`). Betas remain GitHub-only and voluntary/manual.
- **Includes All Verified `3.18.0` Cycle Improvements:**
  - Account-global persistent flood-safe send gate (`TelegramSendGate`) with dual token buckets, adaptive burst ramp, confirm-latency brake, hourly volume step-downs/cool-downs, and unclamped persisted flood waits with auto-resume (`≤ 30 min`).
  - Unified progress truth: Copy/Move percentage strictly by file count, Upload/Download percentage strictly by byte size (MB/GB), and smooth sequential `1 → 2 → 3` counts across all directions (`Saved↔Saved`, `Saved↔Channel`, `Channel↔Channel`).
  - Crash-proof delete engine (`Trash`/`Delete`/`Restore`/`Empty Trash`), privacy-first Diagnostics Black Box, and updated in-app **About → What's New** summary.
- **Strict Scope Lock:** Preserves the delete engine, Room database schema (`version = 8`), cloud manifest format & markers (`[ENC]`, `[VF:]`, `[OTIME:]`, `[TD_SPLIT|...]`), package name (`com.awd.teledrive`), `[ENC]` hard stop, and Vault encryption untouched.

## 3.18.0-beta.6 (2026-12-26)

**BETA RELEASE — Slice 4: Account-Safe Flood Pacing + File-Count Copy/Move Progress + Smooth Sequential Counts (Owner Testing Only — Not for Stable Auto-Update)**
- **Strict Scope Lock:** Preserves the frozen delete engine (`beta.3`), diagnostics black box (`beta.4`), Saved↔Saved instant local Move, Room database schema/migrations/DAO, cloud manifest JSON format & markers, restore-after-reinstall exactness, Trash/Starred, and Vault encryption. Stable `v3.17.10` remains untouched.
- **Persistent Account-Global Flood Gate (`TelegramSendGate`) & Dual Token Buckets:**
  - Replaced volatile per-chat `AdaptivePerChatPacer` with a persistent, account-global send gate shared across Copy, Move, Drive Uploads, Gallery/Vault Uploads, Cloud Manifest writes, and Auto-Backup — surviving back-to-back jobs, app restarts, and force-kills without forgetting flood wait or burst budgets.
  - **Dual Token Buckets (Option B):** Own/private/Saved destinations (`capacity = 400`, `refill = 60/min`, adaptive burst `2.0 → 3.0/s` ramping `+0.25/s` per 30 clean seconds, batch `≤ 20`, bounded concurrency `≤ 2` burst / `≤ 1` sustained); Public or unknown/unresolvable destinations fail-safe to tighter limits (`capacity = 200`, `refill = 30/min`, burst `1.5 → 2.0/s`, batch `≤ 10`).
  - **Confirm-Latency Brake & Hourly Step-Down:** Automatically cuts burst speed when confirm-latency EMA rises (`≥ 2.5s` / `≥ 5.0s`) before Telegram triggers a flood wait, halves refill after 1,500 items/hr, steps down to 15/min after 2,500 items/hr, and inserts automatic 5-minute cool-downs every 250 items at/above 2,500/hr.
  - **Zero Retry Storms & Honest Full Flood Wait:** Eliminated `par=12` fan-out (strictly bounded `≤ 2` in-flight confirmations, releasing permits before sleeping), coalesced concurrent flood waves within 2.5s, removed the 900s flood clamp (`X + max(30s, 10%X) + jitter`), enforced zero sends/probes during wait, auto-resumes waits `≤ 30 min` (`1800s`) at half speed with a 1-item trial batch, cleanly pauses waits `> 30 min` with live countdown in Transfers, hard-stops on `PEER_FLOOD` with `@SpamBot` guidance, and isolates `FLOOD_PREMIUM_WAIT_X` from the send gate.
  - Kept **Saved↔Saved local Move** instant (`< 200ms`) with async cloud manifest sync so local folder organization never stalls.
- **Progress Truth & Smooth Sequential `1 → 2 → 3` Counts:**
  - **Copy & Move** percentage is now strictly by **file count** (`floor(done * 100 / total)`, capped at `99%`, `100%` only on clean completion including Move source deletes), with count + `%` prominent in the title and byte size (`done / total`) in the small subtitle.
  - **Upload & Download** percentage remains strictly by **size (MB/GB)**, and `TransferService` now reads unified session-scoped trackers so stale historical `COMPLETED` rows never corrupt notification counts or percentages.
  - Counts update smoothly `1 → 2 → 3` per confirmed copy (never waiting for batch barriers or batched Move source deletes) and Home UI no longer coalesces sequential count ticks or 1-second flood/cool-down countdowns (`Xm Ys`).
- **Scoped Pacing & Flood Diagnostics:**
  - Added privacy-first gate telemetry fields (`gate_tier`, `gate_ips`, `gate_peak_conc`, `flood_srv_s`, `flood_until_ms`, `resume_ips`, `items_pre_flood`, `cd_src`) to Copy/Move operation summaries, recorded observed peak concurrency in `par=`/`cm_confirm_par=`, suppressed misleading `ips=`/`mbps=` on `CANCEL`, and added `generated_local=...` alongside `generated_utc=...` in exports (filenames remain excluded by default).

## 3.18.0-beta.5 (2026-12-25)

**BETA RELEASE — Slice 3: Channel Copy/Move Speed + Unified Progress Truth (Owner Testing Only — Not for Stable Auto-Update)**
- **Strict Scope Lock:** Preserves the frozen Slice 1 delete engine (`deleteItems`, `trashItems`, `restoreItems`, `emptyTrash`), Saved↔Saved instant fast path, Room database schema/migrations/DAO, cloud manifest JSON format, package ID, markers (`[ENC]`, `[VF:]`, `[OTIME:]`, `[TD_SPLIT|...]`), `[ENC]` hard stop, account slot capture, Vault, and `noBackupFilesDir` privacy-first storage.
- **Channel Copy/Move Speed (Conservative Cap 8 + Pipelined Execution):**
  - Decoupled cross-chat batch/album `ForwardMessages` dispatch from full-unit confirmation waits via `MoveCopyPipeline`, eliminating the per-batch and 2-item-album barrier stalls that throttled channel↔channel and folder↔channel transfers.
  - Shared in-flight confirmation pool capped conservatively at **8** for channel-involved Copy/Move (with automatic `8 → 4 → 2` step-down on Telegram `429 FLOOD_WAIT` and gradual recovery back up to 8), while keeping strict batch-forward eligibility (empty/mismatched/renamed captions stay single-item, `[ENC]` hard stop intact).
  - Fixed `AdaptivePerChatPacer` false backoff on normal confirmation latency (`>= 3.5s`) by measuring RPC dispatch latency separately from message confirmation wait; only real `429 FLOOD_WAIT` or send errors trigger backoff.
  - Reused channel-scan `GetChatHistory` messages in a bounded prefetch cache and overlapped next-window `GetMessages` prefetch with current-window confirms.
  - Coalesced mid-run journal writes after Room commits and skipped redundant end-of-job cloud manifest uploads when no manifest entries changed (e.g., pure channel↔channel ops).
  - Extended interrupted-send resume deduplication up to 10 pages (1,000 messages) with early date cutoff and wired the real channel-scan truncation counter.
- **Unified Progress Truth Across Upload, Download, Copy & Move:**
  - Separated **file count** (`completed / total`) and **percentage** (`completedBytes / totalBytes`, strictly size-only, never calculated from file count) across Home banners, Transfers screen, Paused recovery cards, and foreground notifications.
  - Totals (`totalCount`, `totalBytes`) stay fixed after `PREPARING` and never shrink when items fail, cancel, or skip; failed/cancelled/skipped counts are tracked separately and never counted as done.
  - Removed unpersisted `inFlightConfirmedOffset` inflation and `COPIED_AWAITING_DELETE` premature counting, enforced monotonic byte/percent progress while running (capped at `99%`, indeterminate for all-`0 B` batches and folder-scan `PREPARING` phases), and reserved `100%` strictly for clean all-done completion.
  - Terminal result banners (`COMPLETED`, `PARTIAL`, `FAILED`, `CANCELLED`) remain visible for ~2.5 seconds and disappear automatically, while resumable `PAUSED` Copy/Move jobs and failed Upload/Download rows persist separately in Transfers.
- **Targeted Diagnostics Honesty Fixes:**
  - Throughput metrics (`ips`, `mbps`) now strictly use confirmed counts and `ok_bytes` (so cancelled `ok=0` operations log `0.00` instead of planned totals).
  - Diagnostics export filenames now include local time + explicit timezone offset tag; `upgraded_from` distinguishes `fresh_install` vs `pre_diag_upgrade`; `hn` prioritizes failed/skipped items first; and mid-window cancellations flush active window barrier wait time in `finally`.

## 3.18.0-beta.4 (2026-12-25)

**BETA RELEASE — Slice 2: Diagnostics Black Box (Owner Testing Only — Not for Stable Auto-Update)**
- **Strict Scope Lock:** Zero changes to Copy/Move/Upload/Download/Delete engine logic, Room database schema, manifest format, or the frozen Slice 1 delete path. All instrumentation is passive, non-blocking, and silent-fail.
- **Local-First Diagnostics Black Box (`<= 5 MB` Hard Cap):**
  - Tiered local retention under `noBackupFilesDir/crash_log/`: daily plain-text `.log` segments (30 days / 3.5 MB cap, halved to 1.75 MB under low storage and paused below 100 MB free), last 5 uncaught crashes with fingerprints & repeat counts (90d, `<= 48 KB` each), last 5 TDLib callback errors & 5 non-fatal errors (90d, `<= 32 KB` each), last 20 `ApplicationExitInfo` records with complete-loop sanitized trace heads (API 30+; honest unavailability note on API 24–29), 180-day daily aggregates, and last 50 session summaries.
  - Monotonic day-sequence clock-skew guard ensures wall-clock rollbacks never make retention unbounded; latest crash and latest exit are always protected from pruning.
  - One-time sanitized migration of legacy `beta.3` crash/error files so upgrade preserves prior crash evidence.
- **Passive Deep Observability (Ready for `beta.5` Copy/Move Root-Cause Diagnosis):**
  - Records structured operation summaries across Copy, Move, Upload, Download, Delete/Trash/Restore (bridged passively via `CrashLog.recordDurableDeleteStage` with zero edits to frozen Slice 1 delete methods), Gallery Backup, Cloud Backup/Restore, Manifest Sync, and Vault lock/unlock/restore.
  - Captures complete Copy/Move telemetry: batch-forward eligibility & ineligible reason counts, batch/window counts and barrier wait max/sum, execution mode & planned vs actual worker counts, TDLib channel capacities & drops/spills/emit-misses, duplicate skip counts, large/split counts, per-phase timing, retries/429s/timeouts, cancel stage & completed count, and battery start/end on large ops.
  - Tracks live app/device/memory/storage/power/thermal snapshots, network transport & metered state, TDLib connection/auth enum transitions, cold-start first-frame duration, allowlisted screen dwell times, and memory trim levels.
- **Non-Negotiable Privacy & Redaction (`schema=2.0`, `redaction=r2`):**
  - Strips passwords, OTPs, API credentials, Telegram tokens, vault keys, phone numbers, usernames, chat titles, captions, search queries, and exact file paths before storage and export — including inside JVM stack traces and `ApplicationExitInfo` traces.
  - Filenames & folder names are **Excluded** by default, with an optional **Hashed** export mode (10-hex-char per-install HMAC-SHA256; key never exported).
- **Settings Export UX & In-App Feedback Fix:**
  - Settings → **Diagnostics log** (Settings-only, no crash banners) provides **Download diagnostics** and **Share** backed by a Preview bottom sheet showing filename, date ranges, estimated size, counts, **Standard (14 days)** [default] / **Full** toggle, **Excluded** [default] / **Hashed** toggle, plain-language Privacy Manifest, and explicit **Clear** with confirmation.
  - One-click save to `Downloads/TeleEndless/<name>.txt` via `MediaStore.Downloads` (`IS_PENDING` safe lifecycle) on Android 10+, and zero-permission Storage Access Framework picker (`CreateDocument`) on Android 7–9.
  - Fixed in-app Feedback auto-clearing local crash logs: sending Feedback now keeps local diagnostics intact and marks the already-sent crash timestamp so repeat feedback never duplicates old crashes.

## 3.18.0-beta.2 (2026-12-25)

**BETA RELEASE — Update 2 of 3 (Owner Testing Only — Not for Stable Auto-Update)**
- **Note on Copy/Move Freeze:** The Copy/Move engine (`MoveCopyEngine`, `MoveCopyJobs`, pacing, journal, resume, album forwarding, split-file moves, and recovery cards) is **intentionally unchanged from `3.18.0-beta.1`**. Only UI progress coalescing was added so active transfers stop stalling folder navigation.
- **Delete Kick-Out Root Fix (Part A — A-04, A-05, A-06):**
  - Eliminated whole-table Room scans and synchronous double SharedPreferences XML rewrites on every delete: trash, restore, permanent delete, and virtual folder removal now execute targeted indexed SQL, incremental mark updates, and debounced/coalesced cloud manifest uploads.
  - Migrated local manifest storage off SharedPreferences XML onto an atomic file store (`ManifestFileStore` with `.tmp` + `.bak` fallback and lossless one-time migration from `3.17.10` / `3.18.0-beta.1`, tested at 3,000+ marks).
  - Replaced recursive virtual folder tree deletion with an iterative post-order/BFS walker with cycle protection (verified to 500-deep trees without stack overflow).
  - Surfaced typed delete outcomes (`DeleteOutcome`: verified, partial, offline, permission denied, error) in Home UI with honest counts, plain-language reasons, and one-tap **Retry**, plus bounded off-main preview cleanup, concurrency/re-entrancy guards, and PII-scrubbed `CrashLog` delete-stage breadcrumbs (counts & heap only, zero filenames).
- **Folder Navigation & Large-Drive Performance (Part B & A-09):**
  - Added Room v7 → v8 composite indexes (`idx_drive_items_virtual_browse`, `idx_drive_items_chat_root_browse`, `idx_drive_items_trash_date`, `idx_drive_items_starred_browse`), removing full-Drive scans and temporary B-tree sorts on folder open, Trash, and Starred views.
  - Decoupled folder browsing from whole-table `driveIndexFlow`, added atomic `FolderNavState` with stale-load cancellation, a bounded LRU folder listing cache for instant Back navigation + background refresh, and off-main pre-split `folders`/`files` sorting with zero-allocation case-insensitive comparison.
  - Eliminated main-thread `File.exists()` disk checks during Compose scrolling via an in-memory preview index, capped Coil decode sizes (`256px` list / `540px` grid), bounded sharp-preview prefetching, and disabled `animateItem()` over 100 items (`A-09`).
  - Throttled Home transfer progress emissions during large moves/copies without altering engine semantics, added bounded non-blocking TDLib update channels, deferred non-critical cold-start work, and removed launch-time camera/media permission prompts.
- **P1 Reliability, Security & Engineering Fixes (Part C):**
  - **Manifest & Splits (C-03, D-01, D-02, D-03):** Short-circuited unchanged cloud manifest checks before download/parse and pruned legacy `_0_<msgId>` keys; added additive backward-compatible SHA-256 verification for split files (existing splits remain readable); propagated `CancellationException` cleanly and added a 12s temp-ID 404 grace window; bound downloads to their captured account slot.
  - **Vault & App Lock Security (E-02, E-03, E-04):** Scrubbed Vault filenames from logcat and guaranteed partial plaintext cleanup on all exit paths; switched App Lock timeout to monotonic `SystemClock.elapsedRealtime()` with `FLAG_SECURE` restricted to Lock/Vault screens; raised Vault key search pagination/history ceiling to 5,000 pages, purged `DriveKeyRing` RAM cache on lock, and cleaned up TDLib key files in `finally`.
  - **Concurrency & Release Hygiene (F-02, H-01):** Made `AppLog` thread-safe with quiet release logging, fixed `TrackedSlotDatabase` close-vs-query races via atomic reference-counted leases, and added a mandatory `:app:testDebugUnitTest` CI gate in `.github/workflows/release.yml`.

## 3.18.0-beta.1 (2026-12-24)

**BETA RELEASE — Update 1 of 3 (Owner Testing Only — Not for Stable Auto-Update)**
- **Complete Google Drive-style Copy & Move redesign:**
  - Removed the hard `OpenChat` pre-start gate and all whole-job `check()` aborts so a single problematic file never kills a transfer. Every file resolves cleanly as moved/copied or skipped with a plain-language reason (and originals stay safe at their source).
  - Unified file and folder Copy/Move across all folder combinations (Saved Messages root ↔ virtual folders ↔ channel folders ↔ nested folders). Moving a channel folder now streams all pages without auto-deleting the source channel; after 100% verified completion, an explicit opt-in dialog offers to keep or delete the empty channel.
  - Added adaptive per-chat pacing (for both source and destination chats) with exact Telegram FloodWait backoff while keeping Saved Messages → Saved Messages fast; album-preserving batch forwarding; marker-preserving 1024 UTF-16 caption fitting; atomic cross-chat split-file transfers with pre-start completeness checks; immediate incremental journal persistence; safe crash-resume verification (missing copies re-copy instead of deleting source); and live progress with current file, speed, ETA, and skipped count.
  - Replaced the Home-blocking paused dialog with dismissible recovery cards in Transfers (Resume / Discard / Dismiss) plus zero-progress loop protection.
- **P0 Reliability, Data Safety, Security & Diagnostics Fixes:**
  - **Viewer & Delete crashes (A-01, A-08, A-02, A-03):** Guarded all 4 media viewers against list shrinkage during delete; fixed permanent deletion of channel folders with negative chat IDs and added creator permission checks with honest failure reporting; isolated non-Saved channel manifest keys and replaced full-table loads during Trash/Restore with targeted queries.
  - **Cloud Manifest & Gallery Verification (C-01, C-02, C-04):** Preserved confirmed merge receipts across text and file manifest paths, protected active upload temp files from deletion, and prevented older corrupt manifests or 10-page search limits from deadlocking verification while still keeping network failures safely unverified.
  - **Encrypted Preview Privacy (E-01):** Encrypted `[ENC]` thumbnails on disk with AES-256-GCM (`.eprev`), kept decoded previews in RAM only, purged encrypted caches on app lock/startup/delete, and disabled Coil disk caching for encrypted files.
  - **Account Switch / Logout Safety & Diagnostics (F-01, G-01):** Serialized TDLib close/recreate per slot awaiting `AuthorizationStateClosed`; captured full `ApplicationExitInfo` (reason, PSS/RSS, ANR/native trace), TDLib callback exceptions, PII-scrubbed breadcrumbs, and added Settings → **Export diagnostics**.
  - **v3.17.10 Regression Fixes:** Bounded Flow `retryWhen` retries with a Retry banner on Home, aligned manifest flush timeout, and cleaned up per-emission diagnostic churn.

## 3.17.10 (2026-12-24)

- Home refresh now runs without the Drive verification banner. Settings → Drive state shows verification time, retry details and a manual retry button.
- Refresh reuses recent verification. Cloud cleanup waits for confirmation from Telegram. Incomplete reads keep destructive actions blocked.
- Hardened Preview and Home against changing lists during deletion. Trashing individual files avoids loading the entire Drive. Real channel folders with negative IDs can now be trashed.
- Reduced concurrency and memory use for moves and copies from channels. Added recovery controls for paused jobs and an explanation for skipped split files.
- Added private diagnostics for investigating intermittent exits on affected phones. Device validation is still pending.

## 3.17.9 (2026-12-24)

**Fail-safe Trash & Cloud State Restore, Automatic Recovery, and Faster Fresh-Install Sync**
- **Fixed Trash emptying and deleted folders resurfacing on fresh install:** Cloud manifest loading now verifies that all primary manifest files in Saved Messages are actually downloaded and decoded before marking cloud state as loaded, before allowing any un-trash or destructive Trash action, and before scanning old `#TELEDRIVE_VFOLDER_DATA` folder messages. Failed or incomplete reads never write an empty manifest or delete older manifests; instead they retry automatically with clear backoff and a live sync/retry status banner on Home.
- **Zero destructive deletes during manifest reads + read-only backup recovery:** TeleEndless no longer deletes older manifest files unread during startup. All discovered primary manifests are merged deterministically (ignoring stale legacy text manifests once a v2 manifest file exists), and if Trash or deleted-folder records are missing on startup, the app automatically performs a read-only merge from any existing `#TELEDRIVE_MANIFEST_BACKUP_*` snapshots in Saved Messages. Automatic rotating cloud backups (keeping the newest 3 snapshots every 24 hours when state changes) now protect against future metadata loss.
- **Hardened Trash, Starred, and Gallery cloud state consistency:** Fixed default manifest timestamp ranking (`updatedAt = 0L`), normalized seconds vs. milliseconds and `0_<msgId>` Saved Messages keys, prevented Room background scans from clearing Trash flags before cloud verification, checked split-file sibling trash state, and fixed `GalleryCloudState` so timeouts or unreadable state files never mark Gallery cloud state as loaded.
- **Cloud-synced channel colors & file renames + much faster fresh-install restore:** Channel folder colors and renamed filenames now sync in the cloud manifest with integrity checksum verification (`stateChecksum`), and fresh installs initialize Saved Messages and chat lists cleanly, batch `#TELEDRIVE_VFOLDER_DATA` prefetch into a single manifest/Room update, download manifests in parallel, and eliminate redundant double history scans.

## 3.17.8 (2026-12-23)

**Reliable uploads everywhere (Gallery, Home folders & Vault) + Move/Copy crash-loop fix**
- **Unblocked TDLib update delivery across all uploads:** Separated high-volume `UpdateFile` progress traffic onto a dedicated non-blocking buffer and offloaded slow disk/DB collectors in `TransferRepository`, `DriveRepository`, `AuthRepository`, and `VaultManager`, so busy transfers can no longer stall `UpdateMessageSendSucceeded` or freeze Gallery, Home, and Vault uploads at `0%` or `99%`.
- **Fixed Gallery Backup 99% freeze & repeated `!` upload failures:** `GalleryTelegram.uploadDocument` now recognizes completed sends (`sendingState == null`) on its 5-second poll instead of hanging at `99%`, preserves real Telegram error codes and FloodWait `retryAfter` delays instead of discarding them as generic `"Send failed"`, tracks polled uploaded bytes as a fallback, and ignores transient `GetMessage` blips.
- **Fixed Vault & Home folder uploads:** `VaultCloud.savedChatId` now initializes Saved Messages via `CreatePrivateChat` before sending (fixing silent Vault upload failures on fresh sessions), `VaultManager` requests persistable read permissions when supported, and Home/Channel uploads bind TDLib file IDs synchronously before waiting with faster 10-second polling and a 3-minute stall timeout.
- **Eliminated Channel ↔ Saved Messages Move/Copy crashes and infinite crash-loops:** Added a total auto-resume cap (`MAX_TOTAL_AUTO_RESUMES = 3`) so even partial-progress crashes stop cleanly instead of looping forever; cut cross-chat batch sizes (15 channel / 20 Saved Messages, 25-item windows) and capped concurrent confirmation polls to 4; eliminated redundant SharedPreferences XML writes during large cross-chat batches; bounded in-memory send/progress caches; synchronized and throttled progress notifications; used safe zero-arg `MessageSendOptions()`; and expanded terminal Telegram error handling.

## 3.17.7 (2026-12-23)

**Fast, crash-free Move & Copy across Saved Messages and Channel folders**
- **Fixed crash when moving large batches from Saved Messages to Channel folders:** Batched Room database updates, SharedPreferences writes, and manifest/item-mark updates per chunk instead of per file, processed large selections in low-memory rolling 50-item windows, added TDLib `Client.ExceptionHandler` and atomic coroutine resume guards, and fixed a completion Toast lifecycle leak.
- **Fixed stalls at 0 or 4–5 files across all folder combinations (Saved Messages ↔ Saved Messages, Saved Messages ↔ Channel, Channel ↔ Channel):**
  - **Sorted high-speed batch forwarding:** `ForwardMessages` chunks are now sorted strictly ascending by source message ID (fixing the 400 error that stalled batches at 0) and send 25 files per request into channels or 50 files per request into Saved Messages, with live 1-by-1 progress ticks.
  - **Instant large same-chat folder moves:** Moving more than 15 files inside the same chat (e.g., between two Saved Messages virtual folders) commits atomically to Room, local storage, `ItemMarks`, and the Telegram Cloud Manifest in one step instead of stalling after 4–5 `EditMessageCaption` rate limits.
  - **Reliable single-item fallback & send confirmation:** Fixed null-safety in `UpdateMessageSendFailed`, preserved numeric `retryAfter` wait times, preferred TDLib `InputFileId` so expired file references auto-refresh, switched failed `SendMessage` items directly to `ForwardMessages` fallback, and added a self-healing connection check.

## 3.17.6 (2026-12-23)

**Large-batch Move & Copy stall fix (500–1,000+ files) & faster transfers**
- **No more stalling at 10, 50, or 80 files during large Move/Copy batches:** Added adaptive pacing (`AdaptiveRatePacer`) for both same-chat folder moves and cross-chat Move/Copy across Saved Messages and Channel folders, raised TDLib RPC wait windows to 75 seconds so internal Telegram rate-limit waits no longer time out and pile up duplicate retries, and fixed send confirmation polling so already-sent messages finish immediately instead of waiting 3 minutes.
- **Much faster large batches with fewer Telegram requests:** Prefetches source messages in 100-item chunks (`GetMessages`) instead of one request per file, uses fast 10-item `ForwardMessages` batches whenever captions stay unchanged (with automatic safe single-item fallback), keeps `ConnectionStateUpdating` treated as online, and retries flood-limited source deletions cleanly.
- **Clear live status when Telegram asks to slow down:** Both the in-app Move/Copy banner and the background notification now clearly show `"Waiting for Telegram…"` whenever Telegram briefly slows a large batch, so you know the transfer is still running safely.

## 3.17.5 (2026-12-23)

**Cross-chat Move/Copy crash hardening & crash-loop protection**
- **Safer mixed-media cross-chat Move & Copy (Channel ↔ Saved Messages):** Added null-safe TDLib message parsing across documents, photos, videos, audio, animations, voice notes, and video notes; sent animations directly as `InputMessageAnimation` with `disableContentTypeDetection = true` on documents; and isolated per-item failures so one problematic file cannot crash the whole transfer batch.
- **No more fast-send race or journal self-cancellation:** Registered `PendingSendMeta` synchronously inside TDLib's send callback before resuming coroutines, fixed debounced journal flush self-cancellation, and wrapped journal/manifest writes and Move/Copy launch paths with safe error handling.
- **Crash-loop circuit breaker on app reopen:** If an unfinished Move/Copy batch gets interrupted repeatedly without making progress, auto-resume now pauses safely and shows a clear notice instead of reopening into a crash loop. Already-moved files and remaining originals stay safe.
- **Foreground service & exception safety:** Added `CoroutineExceptionHandler` guards and safe notification/foreground startup handling in `TransferService` and `DriveRepository`.
- **Includes everything from 3.17.4:** 1-worker channel send limit, starred-file preservation on cross-chat Move, 60-second missed-send refresh throttle, and automatic crash report attachment in feedback.

## 3.17.4 (2026-12-13)

**Smoother Move & Copy into channel folders, stars kept on Move**
- **Move & Copy into a channel folder no longer floods Telegram:** files going into a channel folder (from Saved Messages or another channel) are now sent one after another instead of four at once. Telegram limits how fast a channel may receive messages; the parallel sends piled up, made the app slow and could send a file twice. Moves and copies inside Saved Messages keep their full speed.
- **Starred files stay starred after a Move to another chat:** moving a starred file between Saved Messages and a channel folder (or between two channel folders) now keeps its star.
- **No more repeated full refreshes during a big Move/Copy:** when Telegram's answer for a sent file is missed, the folder is read again at most once a minute instead of once per file.
- **Crash reports in feedback:** if the app ever closes unexpectedly, the technical crash details are kept on the phone and sent along with your next in-app feedback, so the problem can be found and fixed.
- Includes everything from 3.17.3-beta: much less lag on Home and Vault during transfers, steady upload/download counters, an instant download banner for many files, and faster Move & Copy.

## 3.17.3-beta (2026-12-12)

**Major performance, Move/Copy speed, instant Download banner, and progress accuracy fixes (test version)**
- **Eliminated Home UI lag during transfers:** Fixed a top-level `HomeContent` collector that was recomposing the entire Home screen on every transfer byte update, and added lightweight 250 ms pacing for byte-only banner ticks (while still updating file counts, percentages, and banner appear/disappear immediately) across Home and Vault.
- **Rock-solid Upload & Download progress counters (no more `+1/-1` bounce):** Retained key migration aliases for the full active transfer session in both `TransferRepository` and `TransferBatchSessionTracker` and enforced monotonic per-file progress so completed counts, total file counts, and percentages never jump up and down during handover.
- **Instant multi-file Download banner with accurate totals:** Multi-file downloads from Home, Starred, and folder downloads now enqueue all selected files in a single atomic database batch (`enqueueDownloadsBatch`) instead of waiting on dozens of sequential `GetMessage` RPCs, so the Download banner appears immediately with exact `0 / N` and total size.
- **Much faster Move & Copy with smooth 1-by-1 Move counting:** Replaced per-item synchronous 250 KB journal writes with debounced writes (while still flushing before any confirmed source deletion), replaced `N`-coroutine fan-out with fixed worker pools (Home & Vault), eliminated duplicate database/manifest work in `UpdateMessageSendSucceeded` for caller-handled Move/Copy sends, deduplicated progress emissions, and updated cross-chat Move progress to count smoothly `1, 2, 3...` as Telegram confirms each destination copy while still batch-deleting sources safely in chunks of 25.

## 3.17.2 (2026-12-12)

**Whole-batch transfer banners & in-app Cancel (`X`) buttons (Home & Vault)**
- **Accurate whole-batch progress (`done / total`, `MB/GB`, and `%`):** The Home Upload, Home Download, and Vault Upload banners now calculate progress across the entire selected batch by total bytes (e.g., `12 / 100` with `50 MB / 100 MB · 50%` or `1 GB / 100 GB · 1%`) instead of averaging only the 3 active lanes. Progress climbs smoothly as files complete and no longer jumps back to `0%` when an individual lane finishes.
- **Separate Upload & Download banners on Home:** Running uploads and downloads at the same time now shows two independent stacked banners, each with its own progress bar and `X` cancel button.
- **Always-visible `X` Cancel-All button with confirmation:** Both single-file and multi-file parallel upload/download banners on Home (My Drive, Virtual Folders, Channel Folders) and Vault now include an `X` button right on the banner—no need to pull down the notification shade. Tapping `X` on any Upload, Download, Move, or Copy banner asks for confirmation before stopping all remaining items in that group without disturbing other running operations.

## 3.17.1 (2026-12-12)

**Reliability, data-safety, multi-account, Vault, and 0-byte file fixes**
- **0-byte `[EMPTY0]` files now open, share, and save as exact `0 B`:** Opening, sharing via Android Share, using "Open with", or saving an unencrypted 0-byte file now always produces a real 0-byte file instead of Telegram's 1-byte placeholder. Forwarding a 0-byte file directly to another Telegram user is blocked with a clear explanation (suggesting Share or Save instead), and files whose names contain `[EMPTY0]` literally are never misidentified.
- **Safer resumable Move & Copy (Home & Vault):** Cross-chat crash deduplication now verifies Telegram has confirmed the destination copy before ever deleting a source message, retries failed caption edits after forwarding with cleanup on failure, caps infinite retry loops on permanently failing items, eliminates duplicate-runner races on app resume, and cleanly stops and purges Move/Copy journals on account switch or removal.
- **Vault reliability & key hygiene:** Vault index writes, refreshes, and permanent deletes now work on defensive key copies that are always wiped on exit; renaming, moving, trashing, restoring, or deleting Vault items cleanly supersedes any queued background move for those entries; bulk Vault trash/restore/rename now finishes reliably in a background scope with shared `FLOOD_WAIT` handling; Vault uploads cancel cleanly on lock or account switch and queue new picks while a batch is already preparing; and folder creation reconciles with Telegram on timeout/error.
- **Smoother mixed uploads, split cancel & safer folders:** Small files in mixed batches now upload before big files and use separate staging slots so big files can't block small ones; cancelling a split upload stops all in-flight waits immediately and removing a failed split card asks for confirmation before deleting uploaded parts; optimistic "Creating..." folders disable selection and the 3-dot menu until confirmed and report creation timeouts; marking large folders (> 1 GB) available offline asks for confirmation with total file count and size; multi-account transfer updates never collide across accounts; and stable builds stay strictly on stable releases while `-beta` builds can receive newer beta and stable updates.

## 3.17.0 (2026-12-11)

**Fast, background-capable & crash-resumable Move and Copy (Home & Vault)**
- **Move & Copy now survive app kills, background switching, and network drops:** Starting a large Move or Copy batch (100–500+ files) now saves a durable per-item journal on disk and runs in the background foreground service (`TransferService`). If TeleEndless is closed, swiped away, or loses internet mid-way, remaining items automatically resume from where they left off when you reopen the app or reconnect—with zero lost files and crash-deduplication to prevent duplicate copies.
- **Much faster Move & Copy with Telegram rate-limit protection:** Moving files between Home folders in the same chat updates your folders locally in a single batched transaction so files appear in the destination immediately, then syncs Telegram captions in parallel (5 workers). Copying files and moving across channels now run with a 4-worker parallel pipeline, chunked confirmed deletions (sources are never deleted until Telegram confirms the destination copy), and shared adaptive `FLOOD_WAIT` backoff so rate limits pause and resume cleanly instead of dropping files.
- **Fast, zero-knowledge resumable Vault Move:** Vault moves pre-seal encrypted captions while unlocked, update your Vault folders immediately, and sync Telegram captions in parallel (5 workers) with automatic post-kill and post-lock resumption—without ever storing plaintext filenames or Vault keys on disk or showing Vault names in notifications.
- **Live progress & Cancel in both notifications and banners:** Both the background notification and Home/Vault progress banners now show live `X/Y · %` progress, network/Telegram wait status, a Cancel button, and a completion notification when finished.

## 3.16.4 (2026-12-11)

**Zero-byte file uploads, real Offline Mode folders, smoother large uploads & all 3.16 improvements**
- **0-byte / empty files now upload & download cleanly:** Empty `0 B` files (such as blank PDFs, text files, or notes) no longer fail with Telegram's `"File must be non-empty"` error. Unencrypted 0-byte files are uploaded safely via a 1-byte placeholder tagged `[EMPTY0]`, displayed as `0 B` with their exact filename, and restored back to exact `0 B` on download or offline save. Encrypted 0-byte files also round-trip cleanly.
- **Hierarchical Offline Mode for folders:** Marking any Virtual Folder or Channel Folder available offline now recursively saves the folder, all nested subfolders, and all files inside it. Offline Mode now shows your offline folders as navigable folders (with offline-only item counts, sizes, `Offline › Folder › Subfolder` breadcrumbs, and proper Back navigation) alongside standalone offline files, and offline folder marks survive cloud syncs.
- **Smoother bulk uploads (100–300+ files without UI lag):** Fixed compounding performance bottlenecks during big upload batches by moving `TransferService` work off the main thread with throttled notifications, replacing per-tick SQLite writes with an in-memory live progress overlay, bounding upload staging concurrency, coalescing local manifest writes and thumbnail updates, and isolating Home upload progress recompositions to the file list pane.
- **Includes all verified improvements since 3.14.0:** Stable-only in-app updates, 3 parallel Home upload lanes with instant in-folder cards and fast multi-file Preparing dialog, chronological phone-date & selection-order upload preservation, clean immediate upload cancel, Select All for folders & mixed lists, instant Home & Vault folder creation, fast batched bulk delete/restore, auto-loading & auto-decrypting full-screen viewer, resumable >2 GB split uploads & direct video streaming, and multi-account/security hardening.

## 3.16.3-beta (2026-12-11)

**Fast multi-file upload preparation with visible Preparing progress & instant Home folder creation (test version)**
- **Visible Preparing progress & much faster large-batch upload handoff (Home & Vault):** Selecting dozens or hundreds of mixed photos, videos, and documents no longer leaves the screen blank for 30–40 seconds before the upload confirmation dialog appears. A clear Preparing progress dialog (`X of Y files prepared` + Cancel) now appears immediately, and file metadata & phone dates are read in a single parallel ContentResolver query instead of slow per-video/EXIF stream decoding, cutting 170+ file preparation down to ~1–2 seconds while preserving real phone dates and selection order.
- **Instant Home folder creation (matching Vault speed):** Creating a Virtual Folder or Channel Folder on Home now appears on screen on the very next frame (0ms wait) via an optimistic folder layer merged ahead of Room/index debouncing, while manifest persistence, database writes, and Telegram channel creation complete cleanly in the background with zero duplicates or flicker.

## 3.16.2-beta (2026-12-11)

**Clean upload cancel, Select All for folders, instant bulk delete & instant new folders (test version)**
- **Cancelled uploads vanish immediately:** Cancelling an individual upload or cancelling all active uploads now immediately removes remaining/cancelled cards from the folder (instead of leaving leftover `Cancelled` rows to remove one by one), cleans up temporary files, and clears the top transfer banner without zombie `0%` rows.
- **Select All works for folders and mixed lists:** Tapping Select All in Home (as well as Starred and Vault) now selects all visible folders and files together, shows the checked checkbox accurately when everything is selected, and allows toggling folders and files together in selection mode.
- **Fast bulk delete & restore:** Moving multiple folders or hundreds of files to Trash (and restoring them) now runs as a single batched database transaction instead of hundreds of individual writes, so deleted folders and files disappear from the screen right away. Permanent deletes also batch database cleanup and run chunked Telegram deletions in parallel (up to 4 chunks at a time). Vault bulk Move to Trash and Restore also update the list immediately and sync captions in parallel.
- **New folders appear immediately (Home & Vault):** Creating a virtual folder, channel folder, or secure folder in Home now inserts the new folder directly into the local database right away (instead of scanning all items or getting skipped by the refresh throttle). Creating a folder in Vault now shows the new folder immediately while saving it to Telegram in the background.

## 3.16.1-beta (2026-12-10)

**Stable-only updates, chronological upload order, truthful incoming cards & instant encrypted viewer (test version)**
- **Stable-only in-app updates:** Both automatic update popups and manual "Check for updates" in Settings/About now check main/stable GitHub releases only. Beta and pre-release builds will never trigger an in-app update prompt.
- **Original phone date & order preserved (Home & Vault):** Uploading photos, videos, or files now reads each item's real phone capture/modified date (EXIF, video metadata, MediaStore/Documents date, or filename date) before staging, and preserves your exact selection order for undated files. Parallel uploads in both Home and Vault now stay in proper chronological order instead of shuffling by upload finish time.
- **Clean incoming upload cards & thumbnails:** Waiting, preparing, and encrypting upload cards on Home no longer appear stuck at `Preparing... · 5%` or `10%`. Only files actively uploading in one of the 3 parallel lanes show real upload `%`; queued items cleanly show `Waiting…` with no percentage. Local thumbnail generation now handles EXIF rotation, Android 10+ `loadThumbnail` fallback, and staged-file fallback so thumbnails show reliably on waiting and active cards.
- **Auto-load & auto-decrypt full-screen previews:** Removed the manual "Load Image", "Load File", and "Decrypt" gate buttons in the viewer. Opening or swiping to any encrypted or unencrypted photo, video, or file now automatically downloads and decrypts it to full original quality (fixing swiped pages like 2/15 or 3/15 getting stuck), showing a clean loading indicator and offering Retry only when an actual error occurs.

## 3.16.0-beta (2026-12-10)

**Instant in-folder uploads & 3 parallel upload lanes on Home (test version)**
- **Instant in-folder upload placeholders:** Picked files now open the upload confirmation dialog immediately (no waiting for a "Preparing" copy screen). As soon as you confirm, cards appear right inside the target Home folder in both Grid and List views with local photo/video/PDF thumbnails, smooth percentage progress, phase badges (Waiting, Preparing, Encrypting, Uploading, Part X/Y), and inline Cancel, Retry, and Remove buttons.
- **Zero-flicker hand-over:** Once Telegram confirms an upload, the placeholder hands off cleanly to the real file card without flashing or showing duplicates.
- **3 parallel upload lanes with big-file isolation:** Home uploads now run up to 3 files at the same time. Large files (256 MB or larger, or split files over 2 GB) are limited to 1 big lane at a time so at least 2 lanes stay open for photos and smaller files to finish fast. Downloads remain sequential.
- **Parallel status updates & resume:** The Home transfer banner and foreground upload notification now show how many uploads are running concurrently, and interrupted upload jobs reappear as in-folder placeholders when the app restarts.

## 3.15.2-beta (2026-12-09)

**Audit batch 2 completion, multi-account & updater hardening, login registration & smaller APK (test version)**
- **Multi-account & upload resume reliability:** Isolated TDLib file updates strictly per account slot so background transfers/previews never cross-talk; tightened upload-resume copy matching to a 2-minute window so re-uploading an encrypted file never matches an older copy; prevented cancelling a duplicate transfer from clearing an active upload; cleaned up transfer ID migration chains; fixed `SharpPreviewManager` releasing downloads on the right slot.
- **Login & registration:** Added a proper new-account registration screen (first/last name + Terms of Service) instead of auto-registering; added code delivery info (Telegram / SMS / Call / Fragment), resend countdown + Resend button, 60-second request timeout recovery, "Start over" action, and a clean screen for unsupported Telegram login states.
- **Safety, integrity & verification:** Enforced SHA-256 verification before in-app APK installs (GitHub `digest` or `.apk.sha256` release asset) with a safe "Open release page in browser" fallback if checksum is missing; added beta release APK-asset filtering and proper pre-release ordering; retried `EncryptedSharedPreferences` once, protected `drive_keys_v1_*` from plaintext fallback, and added a dismissible Settings warning banner if Keystore fails; prevented transient empty chat pages from wiping local Drive items; removed the 200k message history cap with a cycle-safe pagination guard; prevented Gallery backup duplicates when server SHA-256 search fails/times out.
- **Database, Vault & filenames:** Exported Room schemas (`app/schemas/`) with pre-open `.bak` backup and safe Gallery index-bookkeeping reset on incompatible/corrupt DBs; fixed split-file caption parsing/renaming for filenames containing `]` or `|`; moved Vault file/key exports to a lifecycle-safe background scope with partial-file cleanup on failure; added a notice when switching accounts cancels active Vault uploads; blocked forwarding split files via "Share to phone" with a clear message; added free-space checks to Share-to-TeleEndless and Gallery "Copy to Drive".
- **Feedback, cache & APK size:** Bounded feedback screenshot reads and deduplicated retries per draft; eliminated redundant `CacheJanitor` disk walks, slowed idle background trims to 15 min, removed the 4-second `CacheDetailsScreen` polling loop, and offloaded Drive cache sizing to IO (30 s); removed unused `BackupWorker` and dead `lazysodium`, `jna`, and `sqlcipher` libraries to shrink the APK.

## 3.15.1-beta (2026-12-09)

**Backend stability, security, multi-account isolation & transfer fixes (test version)**
- **Crash & background service reliability:** Fixed Android 12+ foreground service crash on rapid transfer batches, prevented killing active transfer batches during the grace window, and stopped competing TDLib client races during logout or account switching.
- **Multi-account isolation:** Properly cleared pending manifest saves, caches, and offline storage paths per account slot; moving/copying files and saving manifests now stay strictly bound to the active account; removing an account also cleans up its biometric keys, offline files, and temporary caches.
- **Vault & security hardening:** Upgraded fallback password hashing to 100,000-round PBKDF2 with constant-time verification, prevented sensitive secrets from falling back to unencrypted preferences, fixed app-lock fail-closed behavior, switched Vault auto-lock and lockout timers to monotonic uptime, wiped cloned Vault keys after file operations, and offloaded intruder photo processing off the main thread.
- **Uploads, downloads & cancellation:** Fixed cancel actions for split/encrypted downloads and resumed uploads, tracked file updates across all live account slots, fixed SAF custom download folder cleanup and duplicate extensions, fixed video preview range alignment, and improved upload resume deduplication.
- **Gallery, Share & metadata fixes:** Kept Gallery background content triggers reliably armed, supported per-media-type presence checks on Android 13+, fixed admin list crashes and private-chat forwarding in Share, preserved original timestamps (`OTIME`) on move/copy, supported large manual cloud backups as files, and enabled beta-to-beta update checks.
- **Performance & storage cleanup:** Added joined-cache and upload-thumbnail cache trimming, batched large Telegram message deletions, offloaded storage statistics off TDLib's callback thread, and added network constraints to periodic background refresh.

## 3.15.0-beta (2026-12-09)

**Uploads that never get lost or stuck (test version)**
- Many files at once: when Telegram asks the app to slow down, the upload shows "Waiting N s" and continues by itself instead of failing.
- Cancel really stops an upload: the half-sent message is removed, nothing keeps uploading in the background.
- An upload that stops moving for 5 minutes (while online) is sent again once, then marked failed, so it never blocks the files after it.
- If Android closes the app during uploads, the files that were not finished continue when the app runs again. The app first checks what Telegram already has, so no file is sent twice.
- Big encrypted files no longer need the whole file in memory to encrypt or open (same file format, older versions still read them).
- A full phone now says "Not enough free space" instead of "unreadable file". The same file picked twice for the same folder is uploaded once.
- Telegram's updates are never dropped when the app is busy (a lost "sent" update used to make uploads look stuck).

## 3.14.3-beta (2026-12-08)

**Big files that really work (test version)**
- A big upload no longer stops after its first part when the app is in the background or the screen is off. The upload keeps its notification for the whole file, and any error only pauses it: it continues by itself (after a short wait, when Telegram is ready or when you open the app).
- Before every part the app checks what Telegram already has, so a part is never sent twice, and a part that is still being sent after an app restart is waited for.
- The upload needs much less free space: the file plus one part (before: twice the file).
- One file with its real size: no more "4.1 GB" for a 3.2 GB file. A big file where a part never arrived shows "Incomplete" in red and can only be deleted.
- Big videos and music play inside the app straight from Telegram, with seeking. Other big files (PDF, zip, APK, encrypted files) open with an "Open" button that joins the parts first.
- Save, "keep offline" and folder downloads always give one complete file, size-checked. A part download that stops moving is started again.

## 3.14.2-beta (2026-12-08)

**Big files: one file, resumable upload, play in the app (test version)**
- A big file (over about 1.9 GB) is saved in several parts in Telegram, but Drive shows exactly one file with its full size. While it is still going up it says "Uploading part 1 of 2".
- A big upload now survives the app being closed or killed: the parts are kept in the app's private storage with a journal, and the upload continues with the missing part when the app opens again. Cancelling still removes everything that was sent.
- Big videos (not encrypted) play inside the app's own player, straight from Telegram. Only the part you watch is downloaded, nothing is joined first. Big encrypted files still need to be downloaded.

## 3.14.1-beta (2026-12-08)

**Safer moving, downloading and big uploads (test version)**
- Moving a file to another folder never loses it any more: the original is only deleted after Telegram confirmed the new copy and the delete. If Telegram does not answer, the file stays where it was (at worst it is in both places).
- Moving a folder's files now moves every file, not only the newest 100, and the old folder is only deleted when all of them arrived.
- Big files (over 2 GB, saved in parts) are downloaded completely: all parts in order, joined into one file and size-checked. Before, only the first part was saved.
- Encrypted files are saved decrypted (before, the saved copy could not be opened).
- A big upload whose part fails no longer leaves a broken half file in Telegram.
- Download errors are shown (Transfers list and a message) instead of nothing happening.
- Removing an account no longer can disturb the next login on the same phone.
- Security: files shared to the app from another app are only accepted from that app (no access to TeleEndless' own private files), safer temporary file names, and two unused Android permissions were removed.

## 3.14.0 (2026-12-08)

**TeleNest is now TeleEndless**
- The app has a new name: **TeleEndless** (Telegram + endless storage). The app icon stays the same.
- New addresses: website **teleendless.com**, login guide **tutorial.teleendless.com**, source code **github.com/hasibullakhan/TeleEndless**. The old telenest.cloud addresses forward to the new ones.
- New contact address: **contact@teleendless.com** (Settings › About).
- Nothing else changes. Your files, folders, Gallery backup, Vault and settings stay exactly as they are, and you do not need to log in again.
- Channels, folders and files that TeleNest already made in Telegram or on your phone keep their old names (for example the "TeleNest Gallery" channel and Download/TeleNest). New ones use the new name.

## 3.13.1 (2026-12-07)

**New website address**
- The TeleNest website moved to **telenest.cloud** and the login guide to **tutorial.telenest.cloud**. The old hasibulla.live addresses no longer work.
- Updated links: the "Login tutorial" card on the login and "Add another account" pages, Settings › About (Official website, Login tutorial) and the license text.
- No other changes.

## 3.13.0 (2026-12-06)

Includes everything from 3.12.3-beta to 3.12.6-beta (new login pages, cache limit, settings clean-up, feedback without a screenshot count).

**Sharp previews**
- Photos, videos and PDF files show a clear preview in Home, Starred, recent files and the Gallery, not Telegram's small blurry thumbnail.
- Videos need only the few MB that hold their first picture, never the whole video. PDF files show their first page.
- Up to 6 previews are made at the same time, and the next files of an open folder are prepared in the background, so a folder turns sharp almost at once.
- A preview that failed (no network yet) is tried again automatically while it is on screen.
- New uploads get their sharp preview right away from the file on the phone, without any download.
- Phone photos taken sideways now show the right way up in previews.

**Cache**
- When the cache limit is full, big cached files (opened videos, photos, documents) are removed first and previews last, so grids stay sharp.

**Speed**
- Opening and leaving folders is much faster: the whole-drive index is shared and only rebuilt when something changes.

**Start-up**
- The login page no longer flashes for a moment when the app starts while signed in.
- A clean start-up screen with the TeleNest logo shows until Home is ready (at most a few seconds).

## 3.12.6-beta (2026-12-06)

**Cache**
- Uploading no longer fills the cache. The temporary copy made for an upload is deleted as soon as the upload ends (also when it fails or is split into parts). Copies left behind when the app was closed are removed at the next start.
- The cache keeps itself inside the limit: about every 3 minutes (and when the limit changes) the oldest cached files are deleted and the newest stay. One limit covers all signed-in accounts and the app's own previews. Files written in the last 2 minutes are never removed.
- The "cache limit reached" popup is gone.
- Storage Details shows what really counts: "X of LIMIT used", Thumbnails & Previews, Media & Files, Uploads in progress, Offline files (not counted, never deleted) and Database & System.
- Clearing the cache no longer breaks uploads that are running and now clears every signed-in account.
- A file whose cached copy was removed is no longer shown as available offline.

## 3.12.5-beta (2026-12-06)

**Login**
- The login and "Add another account" pages now fit on one phone screen without scrolling (the logo shrinks or hides on small screens).
- The password page is now "Enter your Telegram password". The password hint is no longer shown. The "Forgot your password?" help is a clearly visible card.

**Settings**
- Cache Size Limit now works like a security-camera recorder: when the limit is full, the oldest cached files go first and the newest stay. Options: 500 MB, 1, 2, 5, 10 GB, No limit. An older saved limit moves to the nearest new option.
- Files you made "available offline" never count against the cache limit and are never removed by it.
- "Media Age Limit" is removed (the size limit is enough).
- "Metadata Backup" (Backup to cloud, Restore from cloud, Export, Import) is removed from Settings. Folders and file places keep saving to the cloud automatically.

**Feedback**
- No limit on the number of screenshots any more, only 10 MB in total.

## 3.12.4-beta (2026-12-06)

**Easier login**
- New "Login tutorial" card at the top of the login and "Add another account" screens. It opens the step-by-step guide in your language.
- A clear "Need an API ID and API Hash?" card at the bottom with a button to Telegram's official site my.telegram.org.
- The Two-Step Verification screen now explains that it wants your existing Telegram password (not a new TeleNest password), shows your Telegram password hint, and says what to do if you forgot it.
- Settings › About has a "Login tutorial" link.

## 3.12.2 (2026-12-06)

Includes everything from 3.12.1-beta and 3.12.2-beta.

**Safer deleting**
- Deleting a folder or a split file (over 2 GB) from the trash removes all its parts; a file with a lost part can still be deleted.
- A delete started in one account never touches another account, even if you switch accounts meanwhile.
- Vault: deleting a folder checks the cloud again first and keeps the folder until every file inside is gone.

**Downloads and saving**
- Saving a file never overwrites an existing one (a second copy gets "(1)").
- A download that cannot be saved now shows as failed instead of "Completed".
- If the chosen download folder can no longer be used, files go to Downloads and the app says so.
- Folder download now gets every file, not only the first 100.

**Other fixes**
- Gallery shows scan problems, and no longer shows a false error when two scans run at the same time.
- App updates check the downloaded APK (size and SHA-256 checksum) before installing.
- Large text files open page by page (with the page number) instead of freezing the app.
- Tapping a folder in Starred opens it.
- All Bengali texts are translated.

## 3.12.2-beta (2026-12-06)

- Gallery no longer shows "something went wrong" when two scans of the phone run at the same time.
- A split file (over 2 GB) with a lost part can now be deleted from the trash; Telegram is searched for its other parts first.
- When the chosen download folder can no longer be used, files go to Downloads again and the app says so.
- App updates check the downloaded APK against GitHub's SHA-256 checksum.
- The text viewer shows the page number.

## 3.12.1-beta (2026-12-06)

- Keep folders and multipart files recoverable across partial deletions.
- Improve account isolation, gallery scan reporting, folder downloads and saving to device.
- Check APK download completion, limit text preview memory and open starred folders.
- Complete Bengali string translations.

## 3.12.0 (2026-12-06)

**Safety fixes**
- Sharing a file to a phone number now always sends exactly the file you picked. Before, from Starred, Recent, Offline or search, a different file with the same message number in another folder could be sent.
- Selecting items in Home, Trash and Starred no longer selects a second file from another folder by mistake (downloads, moves and deletes act only on what you ticked).
- "Delete forever" (Drive trash, Vault trash, Gallery "Remove duplicate backups") removes an item from the app only after Telegram confirmed the delete. Anything Telegram did not confirm stays in the trash, and you get a message.

**Encrypted Drive files: your own key**
- New encrypted Drive files (and the hidden Secure Storage) use a random key that belongs to your Telegram account, instead of the same built-in key in every install. The key is kept as a small file in your Saved Messages, so all your phones open the files automatically. Do not delete that file in Telegram.
- Files encrypted before 3.12.0 still open as before. Older app versions cannot open files encrypted by 3.12.0.

## 3.11.0 (2026-12-05)

**Everything comes back after a reinstall, a data clear, an update or on a new phone.**
- Drive: folders, which file is in which folder, the trash, stars and secure folders are kept in your Telegram cloud with the time of each change. Two phones' changes are merged item by item, so every phone shows the same Drive. Nothing is written or deleted before the cloud copy was read completely.
- Gallery: the trash, items deleted for good, "Back up again" and favourites are kept in your cloud too. Bytes that were deleted or are in the trash are never uploaded again.
- Gallery favourites: star button in the Gallery top bar (Favourites view), star in the viewer and in selection mode, star badge on tiles. Drive can star several selected items at once.

**Reliable uploads** (Drive, Gallery backup and Vault)
- Selecting many files no longer stops after 2-3 files or skips one. The cause was that thumbnail, Vault and manifest transfers were mixed up with the running upload.
- A send that gets no answer fails after 2 minutes instead of blocking the rest; Telegram's "retry after" waits are waited out; files are not dropped while Saved Messages is still loading.
- Vault: queued uploads finish even if the vault locks; a hanging video preview no longer blocks an upload slot.

**Vault recovery sheet**
- Finishing the recovery-code page saves a one-page PDF (`Download/TeleNest Recovery`) and a picture with the same design (`Pictures/TeleNest Recovery`): the code, where it comes from, why to keep it, and that the password and the code are the only keys.
- The Vault finds its key file faster after a reinstall.

## 3.10.0 (2026-12-05)

- Reinstalling no longer uploads the whole Gallery again: uploads wait until all existing backups were read, and Telegram is searched for each file's SHA-256 before every upload.
- New: *Gallery backup settings › Remove duplicate backups* (keeps the oldest copy; phone files are never touched).
- Drive trash survives a reinstall: fixed the manifest search and saving of large manifests.

## 3.9.9 (2026-12-05)

- Fixed Gallery tiles that could show an unrelated older photo after the app restarted. Previews are re-created once after updating.
- Same fix for Drive previews and download progress.
- Includes everything from the 3.9.x betas: Gallery trash (30 days), "Backup stopped" list, the backup stays when a photo is deleted on the phone, Folder Sync removed (it could delete phone files), Android cloud backup of the Telegram session turned off.
- New Feature Handbook (`docs/FEATURES.md`) and a rewritten README.

## 3.9.0-beta to 3.9.8-beta (2026-12-04 to 2026-12-05)

- New **Vault**: end-to-end encrypted files in Saved Messages, password + 25-character recovery code, fingerprint shortcut, intruder photo, 30-day trash, files up to 8 GB.
- One shared full-screen viewer for photos and videos (Drive, Gallery, Vault).
- Gallery: own viewer, selection mode, copy to Drive, save to phone, Gallery trash; files deleted on the phone keep their cloud backup.
- Backups can go to Saved Messages (new default) or the private channel.
- Slim bottom bar, sort menu, keyboard handling, fixes found in an audit.

## 3.8.0-beta and 3.8.1-beta (2026-12-04)

- New **Gallery backup**: byte-exact photo and video backup with SHA-256 check, Wi-Fi / mobile / charging rules, timeline grid, status details.

## 3.7.0-beta (2026-12-04)

- App lock is off by default until you turn it on.
- Feedback with screenshots, sharper grid thumbnails.
- Only files uploaded by TeleNest are shown in Drive.

## 3.6.0-beta (2026-12-04)

- App lock uses the phone's own screen lock (fingerprint, face, PIN or pattern).
- In-app feedback, new settings design.

## 3.5.1 (2026-12-03)

- Cleaner home screen; fixed an upload notification that stayed stuck.

## 3.5.0 (2026-11-28)

- Drive redesign and smoother batch uploads.

## 3.4.0 (2026-11-27)

- Biometric unlock bound to the Android Keystore, stronger vault encryption, redesigned Transfers screen, automatic releases from GitHub.

## 3.3.0 (2026-11-02) and 3.1.0 (2026-10-31)

- Faster folders (database indexes), folder auto-sync, new login screen. Folder Sync was removed again in 3.9.7-beta.
