# TeleNest: working notes for Claude

TeleNest is an Android app (Kotlin, Jetpack Compose, Hilt, Room, TDLib) that turns a Telegram account into a cloud drive.
Package/applicationId: `com.awd.teledrive` (never change it, it would become a different app).

## How the owner wants to work
- The owner is not technical and writes Bengali. **Reply in Bengali**, short and step by step.
- The owner wants Claude to do everything: write code, push, open and merge the PR, and get the release out.
- When the owner must do something in GitHub, give the **direct link** to the exact page and say what to type there.
- Never ask the owner to paste passwords, tokens or keystores in chat.

## Release flow (fully automatic)
1. Work on a branch, push. `Build & Test Check` (`.github/workflows/build-check.yml`) compiles and runs unit tests. Wait for green.
2. Open a PR to `main` and merge it (the owner authorised Claude to do this).
3. To publish an update, bump `versionName` AND `versionCode` in `app/build.gradle.kts` in that PR. A change to that file on `main` triggers `Build & Release APK` (`release.yml`), which builds the signed APK and creates the GitHub Release `vX.Y.Z` with `TeleNest-vX.Y.Z.apk`.
4. Installed apps read `releases/latest` and offer "Update Now" when the tag is newer. Android only accepts the update if `versionCode` is higher and the APK is signed with the same key.
- Current version: 3.9.3-beta (versionCode 56), a pre-release. A stable 3.8.x needs the owner's explicit approval first. Next release must use a higher versionCode.
- A versionName with a `-` (e.g. `3.6.0-beta`) is published as a GitHub **pre-release**: installed apps read `releases/latest`, which skips pre-releases, so only testers who download it get it. The final version (e.g. `3.6.0`, higher versionCode) then reaches everyone; `UpdateRepository.isNewerVersion` treats a final release as newer than its beta.
- Signing secrets live in GitHub Actions Secrets: `KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_PASSWORD` (alias `upload`). Claude cannot read or set Secrets (the proxy blocks that API).
- **Never commit a keystore, password or token.** `*.jks`, `debug.keystore*` are git-ignored.

## Environment limits (Claude's cloud sandbox)
- No Android SDK and `dl.google.com` is blocked, so the app cannot be compiled locally. Use the GitHub Actions run as the compiler: push, then read the result with the actions tools and fix errors from the job logs.
- Pure-JVM code (e.g. `EncryptionManager`) can be tested locally in a scratch Gradle project.
- Claude cannot run the app on a device. After UI or biometric changes, tell the owner what to check on the phone, or publish a `-beta` first.

## Security notes
- The old release keystore was briefly committed to this public repo on 2026-11-03 (commits still fetchable by SHA) and its password is the default `android`. The owner knowingly chose to keep using this key. Treat it as exposed; do not make it worse, and re-offer rotating to a new key when convenient (existing users would have to reinstall once).
- Vault files: AES-256-GCM, PBKDF2-HMAC-SHA256 250k iterations, authenticated header `TNESTENC`. Legacy files (10k iterations, no header) must stay readable. Covered by `EncryptionManagerTest`.
- App lock (since 3.6.0) = the phone's own screen lock via `core/DeviceLock` (BiometricPrompt BIOMETRIC_WEAK | DEVICE_CREDENTIAL). No TeleNest PIN/password. It is a UI gate (no CryptoObject); `SecurityViewModel` re-locks after 1 min in the background (`LOCK_AFTER_MS`), the lock cover (`AppLockScreen`) is a full-screen Dialog over everything. Pref key `app_lock_enabled` (since 3.7.0), default OFF; the old `security_enabled` key is ignored on purpose (owner wants the lock off until a user turns it on). Lock screen offers both "Use fingerprint" and "Use phone PIN / password" (`DeviceLock.authenticateWithCredential`).
- The master password UI is gone. The encryption key is the stored `master_password_raw` (old custom password, so old files still open) or, for new users, the hard-coded default from `MasterPasswordService.getOrCreateDefaultPassword()`. That default is the same in every install: anyone with TeleNest can decrypt such files. Owner chose "encrypted files open automatically only in our app"; re-offer a per-account key when convenient.
- In-app feedback goes to Supabase project `telenest-feedback` (ref `tqanubznkcxaniotccmr`, owner's org): table `public.feedback` + private bucket `feedback`. The app ships the public anon key; RLS/grants allow anon INSERT only (no read/list/update/delete). Owner reads it in the Supabase dashboard. Code: `FeedbackRepository`, `ui/screens/feedback`.
- Only TeleNest uploads are shown (since 3.7.0): `DriveRepository.isAppManagedFile` (caption = file name or app tags, or recorded in the manifest) and `isAppFolderChat` (channel description contains "TeleNest"/"TeleDrive", secure folder, or parent of a virtual folder). Other Telegram files/channels are only hidden from the app's database, never deleted from Telegram.
- Sharp grid thumbnails: `SharpPreviewManager` downloads a visible picture (<= 15 MB), keeps a ~540 px copy in `cacheDir/sharp_previews` (80 MB cap) and deletes the original unless the user requested that file. Photos use Telegram's ~800 px size. Videos are limited to Telegram's own thumbnail (max 320 px).
- Feedback screenshots: max 3, 10 MB total (checked on the originals).
- Fonts: Inter (body) + Plus Jakarta Sans (headings) in `res/font`, SIL OFL (see `/licenses`).

## Gallery backup (since 3.8.0)
- Bottom nav: Home | Gallery | Starred (Media tab removed). Code: `gallery/` (engine, worker, MediaStore, Telegram, settings) and `ui/screens/gallery/`.
- Uploads go to a private channel "TeleNest Gallery" whose description has the marker `#tngallery1` and must NOT contain "TeleNest"/"TeleDrive" (so Drive and older versions hide it). Each file is a document with caption tag `[GB:v=1;sha=..;len=..;mt=..;ds=..;...]` (`GalleryTag`); the cloud index is rebuilt from these captions. `DriveRepository.mapMessageToEntity` ignores Gallery messages.
- Own per-account Room DB `teledrive_gallery[_slot].db` in `noBackupFilesDir` (queue + cloud index, destructive migration is OK). Settings per account in prefs `teledrive_gallery_backup[_slot]`. Drive DB is unchanged.
- Originals byte-exact: `setRequireOriginal` + `ACCESS_MEDIA_LOCATION` + `res/xml/media_capabilities.xml`. Files > 2 GB split into parts; restore joins and checks SHA-256. GPS is never read.
- Own network choice since 3.8.1 (`GallerySlotSettings.networkMode`: Wi-Fi + mobile / Wi-Fi only / mobile only); null means "follow the old shared Folder Sync `wifiOnly`" and `GalleryRepository.pinNetworkMode` copies it once. Real transport check, send aborted when the network rule breaks. Also `chargingOnly`, `mediaTypes`, `onlyNewSinceSec` (filtered items get status `SKIPPED`, never deleted). One-way: never deletes phone files or cloud copies, never touches Folder Sync jobs. Only the active account's backup runs.
- First Gallery visit opens `settings_gallery` once (row highlighted); `firstVisitHandled` / `setupDone` are separate from `enabled`.
- Runs (3.8.1): "Back up now"/settings changes start `engine.run` in-process at once plus an expedited `gallery_run_` job; the worker waits for a running pass (`waitIfBusy`) and keeps a foreground notification with progress. A pass first makes sure `AuthRepository` exists (cold background start sends TDLib parameters) and waits up to 45 s for `AuthorizationStateReady`. The stored channel is trusted when we are its creator (marker re-added); a slow answer never creates a second channel.
- Visible status: `GalleryEngineState.phase/lastError/speedBps`, last result persisted in the Gallery prefs (`status_last_*`), shown in the Gallery card and in "Status details" in Gallery backup settings. When a user reports "stuck", ask for a screenshot of that section.
- Gallery grid (3.8.1) mixes cloud items and phone items that are not backed up yet (badge), sorted by capture date. Previews of files on this phone use the system thumbnail (`PhoneThumbnails`, Android 10+); cloud-only items use Telegram's 320 px thumbnail. Long-press shows details (taken, camera `cam=`, backup phone `dev=`, folder `fd=` from the caption tag; DB v2 migration adds these columns).
- Pure logic tested in `app/src/test/.../gallery` (GalleryTag, CaptureTimeParser, GalleryPolicy, GalleryTimeline).

## Vault (since 3.9.0-beta)
- Drawer item "Vault" (always visible) -> own screen `ui/screens/vault/`, code in `vault/`. Separate from the old hidden Secure Storage (long-press Home tab), which is untouched.
- Everything lives in the account's **Saved Messages** as documents (no channels). Folders are tiny encrypted documents; names/metadata are sealed in captions (`TNVF1:` file, `TNVD1:` folder, `TNVKEY1` key file). `DriveRepository.mapMessageToEntity` ignores them (`VaultTag.isVaultText`). Cloud is the source of truth (`VaultCloud.scan`), local encrypted index snapshot + encrypted thumbnails in `noBackupFilesDir/vault[_slot]`.
- Crypto: random 32-byte vault key; files = chunked AES-256-GCM (1 MiB, truncation detected, header `TNVF`); sub-keys by HMAC labels. The vault key is wrapped twice in a **Key Blob** (`KeyBlob`, "TNVK"): by the password and by a 25-char recovery code. KDF Argon2id (Argon2Kt) with PBKDF2 fallback; params stored per slot. Password and recovery code are never stored. Blob is in Saved Messages + local copy + exportable key file.
- Password: >= 8 chars with letter+digit+symbol, nothing else (since 3.9.1 the owner asked to drop the common-password list; strength bar is only a hint) (`VaultPasswordPolicy`). Wrong attempts: 4 free, then 30 s doubling up to 1 h. Fingerprint = shortcut only (Keystore key with BIOMETRIC_STRONG CryptoObject, per phone). Intruder alert: front camera photo (CameraX) after every 3 wrong tries, stored with a Keystore key. Auto-lock 1 min in background, lock when leaving. FLAG_SECURE via `VaultSession.windowSecure` (MainActivity) only while the vault is unlocked; setup, password, unlock and recovery-code screens allow screenshots (owner's choice, 3.9.1). "Save as picture" is a filled button right under the code. Setup finishes after typing the word "confirm" (any case), owner's choice in 3.9.2 (no longer group 3 of the code). Trash 30 days.
- Browser UI (3.9.3) mirrors the Drive/Home file manager: same top bar, path chips, `FilterSortRow` (Home `FilterType`/`SortOrder`), section headers, folder/file cards (copied styles, NOT `DriveGridItem`: thumbnails are decoded in memory only, never Coil's disk cache), "New" FAB sheet, ⋮ item sheet. Uploads: 3 parallel workers (`UPLOAD_WORKERS`), `VaultTransfer.progress` (encrypt 10 % + upload 90 %), Home-like banner (name, +N more, %), uploads sheet with cancel/retry/clear, in-folder placeholders with %.
- Recovery-code picture saves to Pictures/TeleNest Recovery; Gallery backup scan skips that folder (`GalleryMediaStore.scan`).
- Limits (do not claim otherwise): upload queue is in-process (lost if the app is killed), files > 2 GB are refused, no resumable download. A Telegram account takeover plus a weak password exposes the vault (offline guessing is slowed by Argon2id). The old "same default key in every install" weakness of Secure Storage/Drive encryption is NOT fixed by the Vault.
- Tests: `app/src/test/.../vault` (crypto, key blob, recovery code, password policy, policy, tree). Needs a phone test of: setup, recovery code screen, unlock (password, fingerprint, recovery), upload/open of photo/video/audio/pdf/other, move/rename/trash, intruder alert, auto-lock.

## Keyboard (since 3.9.2)
- The app is edge-to-edge, so `adjustResize` alone does nothing on Android 11+. MainActivity wraps `NavGraph` in a Box with `imePadding()`: every screen sits above the keyboard (any height) and follows its animation. Screens with text fields must scroll (`verticalScroll`/Lazy) so the focused field is brought into view. The bottom nav hides while the keyboard is open (`WindowInsets.isImeVisible` in NavGraph). Inner `imePadding()` calls (Login, Feedback) become 0 because the root consumes the insets. Dialogs handle the keyboard themselves.

## Known gaps (do not claim these exist)
- Room cache is not encrypted (SQLCipher is a dependency but unused); Lazysodium is unused.
- `SecureSettings` silently falls back to plain SharedPreferences if EncryptedSharedPreferences fails.
- A default master password string is hard-coded in `MasterPasswordService` and is now the encryption key for every new user (see Security notes).
- Not implemented: FLAG_SECURE, PiP, video gestures/speed, background audio, syntax highlighting, EXIF/APK inspectors. See README Roadmap.
- No `gradlew` in the repo (CI uses Gradle 9.3.1 via setup-gradle).
