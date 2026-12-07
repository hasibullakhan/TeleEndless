# TeleEndless: Feature Handbook

This handbook describes what TeleEndless does today (version 3.10.0) and how it works under the hood. It is written to be accurate: where something has a limit, the limit is stated. For a short overview see the [README](../README.md).

## Table of contents

> New here? [Architecture](ARCHITECTURE.md) explains with diagrams how everything works together.

1. [Connection and storage](#1-connection-and-storage)
2. [Drive (file manager)](#2-drive-file-manager)
3. [Gallery backup](#3-gallery-backup)
4. [Vault](#4-vault)
5. [Viewers and players](#5-viewers-and-players)
6. [Transfers](#6-transfers)
7. [Accounts](#7-accounts)
8. [App lock](#8-app-lock)
9. [Storage, cache and offline files](#9-storage-cache-and-offline-files)
10. [Appearance and languages](#10-appearance-and-languages)
11. [Updates](#11-updates)
12. [Feedback](#12-feedback)
13. [Not available (yet)](#13-not-available-yet)

---

## 1. Connection and storage

- **TDLib:** TeleEndless uses Telegram's official TDLib (`tdlibx` 1.8.56) and connects straight to Telegram over MTProto. There is no TeleEndless server in between.
- **Storage:** files live in your own Telegram account: Saved Messages and private channels that TeleEndless creates. Telegram does not charge for cloud storage.
- **Large files:** Telegram allows 2 GB per file. Bigger Drive, Gallery and Vault files are split into parts on upload and joined in order on download. Splitting works for every account (no Premium needed).
- **Session:** each account's TDLib session is kept in the app's private storage. Android backup and device transfer are switched off for it, so a new phone needs a new sign-in.
- **File identity:** TDLib's numeric file ids are only valid for one app run. TeleEndless identifies files by their message (chat + message id) or Telegram's permanent unique id and asks TDLib for the current file each time (since 3.9.9).

## 2. Drive (file manager)

| Feature | Details |
|:--|:--|
| Folders | Unlimited nesting. *Virtual folders* are kept in a small cloud manifest in Saved Messages; *channel folders* are private channels marked as TeleEndless folders. Both behave the same in the app. |
| Upload | Every file is sent as a document, so photos and videos keep their original bytes and metadata. Camera button takes a full-size photo. |
| Views | Grid and list, folder colours, type icons, thumbnails, path chips, section headers. The scroll position is kept per folder. |
| Search, filter, sort | Live search; filters All, Photos, Videos, Audio, Documents, APKs; sort by name, date or size in both directions. |
| Actions | Move, copy (also between folders and channels), rename, share, star (also several selected items at once), download to `Download/`, delete. |
| Sections | Home, Recent, Starred, Offline, Trash. |
| Trash | Deleted Drive items go to the trash first (30 days) and can be restored to where they were. Only items put in the trash with 3.11.0 or later are deleted automatically after 30 days; older trash entries stay until you delete them. |
| Reinstall / new phone | Folders, which folder each file is in, trash, stars and secure folders are kept in the cloud manifest in Saved Messages (a small file when large) with the time of each change. Two phones' changes are merged item by item (the later change wins), so every phone and every reinstall shows the same Drive. Nothing is moved to the trash or deleted before the manifest was read. |
| Shortcuts | Pin a folder to the phone's home screen. |
| Sharing | *Share to Telegram number* sends a file to a contact by phone number. A channel folder can create a private invite link and lists the people who have access. |
| Receive from other apps | TeleEndless appears in Android's *Share* menu: pictures, videos and files shared from any app (one or many) are uploaded to your Drive. |
| Metadata backups | The folder structure can be exported or imported as JSON, saved as a manual revision to Telegram, and restored from *Cloud backups* (earlier versions of your folder structure). |
| Secure Storage (hidden) | A long press on the Home tab opens the older Secure Storage, kept for existing users. For anything truly private use the Vault. |
| Only TeleEndless files | Drive shows only files uploaded by TeleEndless (caption is the file name or a TeleEndless tag, or recorded in the manifest) and only TeleEndless channels. Other Telegram chats and files are hidden from the app and never deleted. Gallery and Vault messages never appear in Drive. |
| Optional encryption | A file can be encrypted (AES-256-GCM) before upload; such files show a lock badge and open, with a preview, only inside TeleEndless. See the security note in §4. |
| Sharp thumbnails | For pictures whose Telegram thumbnail is small, TeleEndless downloads the picture once (≤ 15 MB), keeps a ~540 px copy in its cache (80 MB cap) and removes the original unless you asked for it. |

## 3. Gallery backup

**Where:** bottom navigation › Gallery. Settings: Gallery › settings icon.

### 3.1 What is backed up
- Photos and videos from the phone's media library: all folders (new folders included) or only the folders you tick (for example just Camera).
- Filters: photos and videos / photos only / videos only; optionally only items added after you turned the option on. Filtered items are skipped, never deleted.
- The folder with Vault recovery-code pictures is always skipped.

### 3.2 How
- **Original bytes:** the app reads the unmodified file (Android's "require original" access, including location data in the file); GPS is never read by TeleEndless itself.
- **Integrity:** SHA-256 and size are computed on the phone and written into the caption tag `[GB:v=1;sha=…;len=…;…]`. The cloud index is rebuilt from these tags, so only TeleEndless Gallery uploads ever appear in the Gallery; other photos in Saved Messages are ignored.
- **Destination:** Saved Messages (default) or a private "TeleEndless Gallery" channel (made before 3.14.0: "TeleNest Gallery"). Changing it moves nothing; both places are always read and duplicates are matched by SHA-256.
- **Large videos:** files over 2 GB are uploaded in parts; a restore joins them and checks the SHA-256.
- **When:** in the background with WorkManager and a progress notification, plus right away when you tap *Back up now*. Rules: Wi-Fi + mobile, Wi-Fi only or mobile only (the real network type is checked, and an upload stops when the rule breaks); optionally only while charging. Failed items retry automatically (1 min up to 12 h).
- **Status:** phase, speed, time left, last result and a *Status details* section that explains waits and errors.

### 3.3 The Gallery screen
- One timeline sorted by capture date (EXIF / video date, else the file date) mixing cloud backups and phone items that are not backed up yet (badge).
- Phone items use the phone's own thumbnails; cloud-only items use Telegram's thumbnail or a sharp preview.
- Full-screen viewer with swipe, zoom, inline video and an Info panel (date taken, camera, source phone, folder).
- Selection mode: delete, star, copy to a Drive folder, save to phone (`Download/TeleEndless`, original date restored).
- **Favourites:** the star button in the top bar shows only starred items; star or unstar in the viewer or for several selected items. A star belongs to the file's bytes (SHA-256), so every copy and every phone shows it.

### 3.4 Deleting, trash and "Backup stopped"
- **Delete in TeleEndless** = Gallery trash. The item is hidden at once. After **30 days** every cloud copy (all parts) is deleted from Telegram; *Delete now* and *Empty trash* do it immediately; *Restore* brings it back.
- **Kept in the cloud:** the Gallery trash, items deleted for good, *Back up again* and favourites are stored in a small state file in Saved Messages (`tn_gallery_state_….json`, caption `#TNGALLERY_STATE`) with the time of each change. A reinstall or another phone shows the same trash and favourites, and bytes that were deleted for good are never uploaded again.
- Phone files are **never** deleted by TeleEndless.
- Items deleted in TeleEndless are not uploaded again. They are listed under *Gallery backup settings › Backup stopped*, where *Back up again* turns them back on.
- **Deleted on the phone:** the cloud backup stays and keeps showing. TeleEndless notices within seconds while the app is running (media observer), otherwise at the next Gallery open or backup pass.
- **Reinstall / new phone:** uploads wait until the Gallery state file and all existing backups were read; before each upload Telegram is also searched for the file's SHA-256, so nothing already backed up is uploaded again.
- **Remove duplicate backups** (Gallery backup settings) deletes extra cloud copies of the same file and keeps the oldest one.
- **Deleted in the Telegram app:** after the next complete read TeleEndless uploads that item again if the phone still has it.

## 4. Vault

**Where:** side drawer › Vault.

| Topic | Details |
|:--|:--|
| Encryption | Random 256-bit vault key. Files: AES-256-GCM in 1 MiB chunks (tampering and truncation detected). Names, folders and metadata are sealed in encrypted captions. |
| Keys | The vault key is wrapped by your password and by a 25-character recovery code (Argon2id, PBKDF2 fallback) in a key blob kept in Saved Messages, on the phone and in an exportable key file. Neither password nor code is stored. |
| Recovery sheet | Finishing the recovery-code page (setup or *New recovery code*) saves a one-page A4 PDF in `Download/TeleEndless Recovery` and a picture with the same design in `Pictures/TeleEndless Recovery`: the code, where it comes from, that it is the only way back in when the password is forgotten, and that the password and the code are the only keys. *Save PDF and picture* saves it again. Gallery backup skips that picture folder; other backup apps may not. A sheet saved during a setup that was left before finishing is deleted again. |
| Password | At least 8 characters with a letter, a digit and a symbol. |
| Unlock | Password, fingerprint (Keystore key, per phone) or recovery code. Wrong tries: 4 free, then a 30 s delay that doubles up to 1 h. |
| Intruder alert | Front-camera photo after every 3 wrong tries, stored encrypted. |
| Locking | 1 minute in the background, and whenever you leave the Vault. Screenshots are blocked while it is open. |
| Files | Folders, sort and filter, encrypted thumbnails, full-screen viewer, 3 parallel uploads with progress, 30-day vault trash, files up to 8 GB. |

**Security note:** the Vault is the only truly end-to-end protected part. Drive's optional encryption and the older hidden "Secure Storage" use, since 3.12.0, a random key of the user's own Telegram account (a small key file in Saved Messages, found by every phone of that account). Other TeleEndless users cannot open these files, but anyone in the Telegram account can, and files encrypted before 3.12.0 keep the old key that was the same in every install. Treat them as "hidden from the Telegram app", not as strong protection.

## 5. Viewers and players

- One full-screen viewer for photos and videos in Drive, Gallery and Vault: swipe, pinch and double-tap zoom, inline Media3/ExoPlayer video, hidden system bars.
- PDF viewer (Android `PdfRenderer`), text viewer, audio playback, *Open with* for other types, APKs open in Android's installer.

## 6. Transfers

- Foreground service with notification for uploads and downloads.
- Transfers screen: progress and cancel.
- Uploads run one after another; a file whose send gets no answer from Telegram fails after 2 minutes instead of holding up the rest, and a lost send result is checked every 30 seconds. Telegram's "retry after" answers are waited out (Gallery up to 5 minutes inside a pass, Vault up to 15 minutes per wait).
- Vault upload queue lives in memory (lost if Android closes the app); Vault downloads do not resume.

## 7. Accounts

- Several Telegram accounts, switch with one tap. Each has its own TDLib session, Drive database, Gallery database, settings and Vault data.
- Removing an account deletes its local data and the shared preview caches.

## 8. App lock

- Uses the phone's own screen lock (fingerprint, face, PIN, pattern, password). There is no separate TeleEndless PIN.
- Re-locks after 30 s, 1, 2, 5 or 10 minutes in the background. Off by default.

## 9. Storage, cache and offline files

- Cloud usage for Drive, Gallery and Vault (Home, Settings, Profile, Cloud Analysis).
- Cache details, a cache size limit and a *Media age limit* (how long cached media is kept).
- *Download location*: downloads are saved to the public `Downloads` folder; *Auto-download thumbnails* loads previews while you browse.
- A background refresh runs every 6 hours so the Drive list is up to date when you open the app.
- *Available offline* keeps chosen files in the app's private storage, untouched by cache cleaning.

## 10. Appearance and languages

- Material 3, light / dark / system theme, accent colour picker, folder colours, Inter and Plus Jakarta Sans fonts.
- Edge-to-edge layout; every screen stays above the keyboard.
- 11 languages: English, Bengali, Hindi, Spanish, French, Arabic, Portuguese, Russian, Urdu, German, Chinese.

## 11. Updates

- At start TeleEndless reads the latest GitHub release and offers *Update Now* when it is newer. The APK installs over the existing app (same signing key, higher version code).
- Versions ending in `-beta` are pre-releases for testers and are not offered in the app.

## 12. Feedback

- *Send feedback* stores your message and up to 3 screenshots (10 MB total) in the developer's Supabase project. The app can only add feedback; it cannot read any back. Nothing is sent unless you press Send.

## 13. Not available (yet)

- Encrypted local database (the Room cache is plain SQLite).
- 32-bit-only phones (`armeabi-v7a`).
- Picture-in-picture, video gestures and speed control, background audio with lock-screen controls.
- Syntax highlighting, EXIF viewer, APK inspector.
- Resumable Vault downloads, a persistent Vault upload queue, background bulk restore.
- Two-way folder sync (removed in 3.9.7 because it could delete phone files).

## 14. Everything at a glance

| Area | Highlights |
|:--|:--|
| Drive | Nested folders, secure folders, search / filter / sort, move / copy / rename / share / star, trash, offline files, split large files, share intake from other apps, metadata backups |
| Gallery | Byte-exact photo and video backup, SHA-256 verification, no duplicate uploads, timeline grid, viewer, favourites, trash, save to phone, copy to Drive, duplicate cleanup |
| Vault | End-to-end encryption, password + recovery code, recovery sheet PDF/picture, fingerprint shortcut, intruder photo, auto-lock, files up to 8 GB |
| State | Folders, places, trash, stars, favourites and deleted-for-good survive reinstall and are the same on every phone |
| Transfers | One-at-a-time Drive queue, foreground notification, 3 parallel Vault uploads, flood-wait handling |
| Accounts | Several Telegram accounts with separate data |
| Security | App lock with the phone's screen lock, FLAG_SECURE in the Vault, no TeleEndless server, no ads, no analytics |
| Look | Material 3, light/dark/system, accent colours, 11 languages |
| Updates | In-app update from GitHub Releases |
