<div align="center">

<img src="docs/assets/logo.png" alt="TeleEndless Logo" width="130" height="130" />

# TeleEndless

**Your Telegram account as a private, unlimited cloud drive, photo backup and encrypted vault for Android.**

*Formerly TeleNest. Same app, new name since version 3.14.0.*

[![Latest Release](https://img.shields.io/github/v/release/hasibullakhan/TeleEndless?style=for-the-badge&logo=github&color=0088CC)](https://github.com/hasibullakhan/TeleEndless/releases/latest)
[![Download APK](https://img.shields.io/badge/Download-APK-24A1DE?style=for-the-badge&logo=android&logoColor=white)](https://github.com/hasibullakhan/TeleEndless/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose%20M3-4285F4?style=for-the-badge&logo=jetpackcompose&logoColor=white)](https://developer.android.com/jetpack/compose)
[![License: MIT](https://img.shields.io/badge/License-MIT-F59E0B?style=for-the-badge)](LICENSE)

[**Website**](https://teleendless.com) •
[**Download**](https://github.com/hasibullakhan/TeleEndless/releases/latest) •
[**Login guide**](https://tutorial.teleendless.com) •
[**Features**](#-features) •
[**Handbook**](docs/FEATURES.md) •
[**Architecture**](docs/ARCHITECTURE.md) •
[**Privacy & security**](#-privacy--security) •
[**Limitations**](#-honest-limitations) •
[**Build from source**](#-build-from-source) •
[**Changelog**](CHANGELOG.md) •
[**Report a bug**](https://github.com/hasibullakhan/TeleEndless/issues/new/choose)

</div>

---

## 📖 Overview

**TeleEndless** is an open-source Android app that turns your own Telegram account into an organised cloud workspace. It gives you three things in one app:

| | What it is | Where the files live |
|:--|:--|:--|
| 📁 **Drive** | A Google Drive-style file manager with folders, search, starred items and a trash | Your Saved Messages and private TeleEndless channels |
| 🖼️ **Gallery** | Automatic backup of your phone's photos and videos, in their original quality | Your Saved Messages (or a private "TeleEndless Gallery" channel) |
| 🔐 **Vault** | A password-protected, end-to-end encrypted space for private files | Your Saved Messages, encrypted before upload |

TeleEndless is a **native client**: it uses the official **TDLib** library to talk to Telegram directly over MTProto. There is no TeleEndless server between your phone and Telegram. Your login, your files and your keys never pass through a third party.

Storage is whatever your Telegram account gives you: Telegram does not charge for cloud storage, and files are kept as long as your account exists.

---

## 🆕 What's new in 3.14.0

- **New name:** TeleNest is now **TeleEndless**. Same app, same icon, same data. Website [teleendless.com](https://teleendless.com), login guide [tutorial.teleendless.com](https://tutorial.teleendless.com).

## What's new in 3.13.0

- **Sharp previews:** photos, videos and PDF files show a clear preview in Home, Starred, recent files and the Gallery. Videos need only a few MB, never the whole file.
- **Cache keeps itself inside your limit:** the oldest cached files go first, previews stay. No more "cache full" popup.
- **Faster folders and a calmer start-up:** opening and leaving folders is quicker, and a clean start screen replaces the login-page flash.
- **Easier login:** a login tutorial inside the app (11 languages) and clearer pages for the API ID, API Hash and Telegram password.

Full list for every version: [CHANGELOG.md](CHANGELOG.md).

## What's new in 3.11.0

- **Everything comes back after a reinstall or on a new phone:** Drive folders, which file is in which folder, the Drive trash, stars, secure folders, the Gallery trash, photos deleted for good and Gallery favourites are all kept in your Telegram cloud (Saved Messages) with the time of each change. Every phone signed in to the account shows the same state.
- **Gallery favourites:** a star button in the Gallery opens your Favourites. Star photos and videos in the viewer or select several and star them at once. Drive also stars several selected items at once.
- **Gallery never uploads the same bytes twice:** uploads wait until the cloud state and all existing backups were read; a photo that is already backed up, in the trash or deleted for good is never sent again.
- **Reliable uploads:** selecting many files in Home, Gallery backup or the Vault no longer stops after 2-3 files or skips a file. Telegram's "wait" answers are waited out instead of failing.
- **Vault recovery sheet:** when you finish the recovery-code page, TeleEndless saves a one-page PDF (`Download/TeleEndless Recovery`) and a picture (`Pictures/TeleEndless Recovery`) with your code and what it is for.

## What's new in 3.10.0

- **Reinstalling never uploads your Gallery twice:** after a new install TeleEndless first reads all your existing backups and also asks Telegram for each file's fingerprint (SHA-256) before uploading, so a photo that is already backed up is only recorded, never sent again.
- **Remove duplicate backups:** *Gallery backup settings › Remove duplicate backups* finds photos and videos that are in the cloud more than once and deletes the extra copies (the oldest copy stays; phone files are never touched).
- **Drive trash survives a reinstall:** the folder list and the trash are kept safely in your Telegram cloud, also when you have many files, so deleted items stay in the trash after reinstalling.

## What's new in 3.9.9

- **Correct Gallery thumbnails:** fixed tiles that could show an unrelated older Telegram photo after the app restarted (the photo that opened was already correct). Previews are re-created once after updating.
- **Same fix for Drive previews and transfers:** sharp previews and download progress now always follow the right file.
- **Since 3.9.7 / 3.9.8 (first stable release with these):** Gallery trash (30 days), *Backup stopped* list, the backup stays when a photo is deleted on the phone, Folder Sync removed (it could delete phone files), Android cloud backup of the Telegram session turned off.
- New, complete [Feature Handbook](docs/FEATURES.md).

---

## ⬇️ Install

1. Open [teleendless.com](https://teleendless.com) or the [latest release](https://github.com/hasibullakhan/TeleEndless/releases/latest) and download `TeleEndless-vX.Y.Z.apk`.
2. Open the file on your phone and allow "Install unknown apps" for your browser or file manager when Android asks.
3. Sign in with your phone number and the code Telegram sends you (2-step verification passwords are supported). Telegram requires every app to use its own free **API ID and API Hash**, which you create once at [my.telegram.org](https://my.telegram.org). The [login guide](https://tutorial.teleendless.com/) shows every step with pictures.

**Updates:** TeleEndless checks GitHub for a newer release when it starts and offers **Update Now**. Updates install over the existing app; your sign-in and files stay.

> Requirements: Android 7.0 (API 24) or newer, 64-bit phone (`arm64-v8a` or `x86_64`).

---

## ✨ Features

### 📁 Drive: a full file manager on Telegram

- **Folders without limits:** nested folders to any depth. *Virtual folders* are tracked in a small cloud manifest in your Saved Messages; *channel folders* are private Telegram channels. Both look the same in the app.
- **Upload anything:** every file is sent as a document, so photos and videos keep their original quality and metadata (no Telegram compression).
- **Large files:** files over Telegram's 2 GB per-file limit are split into parts on upload and joined again on download.
- **Grid and list views**, folder colours, file-type icons and thumbnails, scroll position kept when you go back.
- **Search, filter and sort:** instant search, filter chips (photos, videos, audio, documents, APKs) and a sort menu (name, date, size, both directions).
- **Move, copy, rename, share, star** files and folders (also several selected at once); a folder picker lets you create the destination on the way.
- **Trash:** deleted Drive items go to a trash first and can be restored.
- **Survives a reinstall:** folders, file places, trash and stars are kept in a small cloud manifest with the time of every change, so a reinstall or a second phone shows exactly the same Drive.
- **Available offline:** keep chosen files in the app's private storage, safe from cache cleaning.
- **Home-screen shortcuts** for folders you open often.
- **Only TeleEndless files are shown:** your normal Telegram chats, media and channels stay out of the Drive and are never deleted by TeleEndless.
- **Encrypted uploads (optional):** a file can be encrypted before upload; such files show a lock badge and open only inside TeleEndless.

### 🖼️ Gallery: automatic photo & video backup

- **Byte-for-byte originals:** photos and videos are uploaded as untouched documents, including their location data (TeleEndless asks for Android's media-location permission for this; it never reads the location itself).
- **Verified:** each file's SHA-256 is computed on the phone and stored with the backup. A file counts as backed up only when Telegram has every part; a restore is kept only when its SHA-256 and size match.
- **Your choice of folders:** every folder on the phone (new ones included) or only the folders you tick, for example just Camera; photos and/or videos; optionally only new photos from now on.
- **Network and battery rules:** Wi-Fi only, Wi-Fi + mobile data, or mobile data only; optionally only while charging. Runs in the background with a progress notification.
- **Where backups go:** Saved Messages (default) or a private "TeleEndless Gallery" channel. Changing it later only affects new uploads; both places are always read.
- **Timeline grid:** cloud backups and phone photos that are not backed up yet, in one grid sorted by the real capture date (EXIF / video date, else the file date), with "not backed up yet" badges.
- **Full-screen viewer:** swipe, pinch/double-tap zoom, inline video player, file details (date taken, camera, phone and folder it came from).
- **Select several items** to delete, star, copy to a Drive folder, or save back to the phone (`Download/TeleEndless`, with the original date).
- **Favourites:** star photos and videos (viewer or selection); the star button in the top bar shows only your favourites.
- **Gallery trash (30 days):** deleting in TeleEndless hides the item at once and keeps it in the Gallery trash; its cloud backup is deleted after 30 days, or right away with **Delete now** / **Empty trash**. **Restore** brings it back. Trash, favourites and "deleted for good" are kept in your cloud, so they survive a reinstall and are the same on every phone.
- **Phone files are never deleted.** Items you delete in TeleEndless are not backed up again; they are listed under *Gallery backup settings › Backup stopped*, where **Back up again** turns them back on.
- **Deleting on the phone keeps the backup:** when a photo is deleted on the phone (or moved to the phone's own trash), TeleEndless notices within seconds and keeps showing the cloud copy.
- **Status you can read:** current phase, speed, time left, and a "Status details" section that explains why a backup is waiting or stopped.

### 🔐 Vault: end-to-end encrypted private space

- **Real end-to-end encryption:** a random 256-bit vault key encrypts every file on the phone (AES-256-GCM in 1 MiB chunks, tampering and truncation are detected) before upload. File and folder names are encrypted too.
- **Password + recovery code:** the vault key is locked by your password (Argon2id, PBKDF2 as fallback) and by a 25-character recovery code shown once at setup. Neither is stored anywhere. Save the code: without the password *and* the code, nobody (including the developer) can open the vault.
- **Recovery sheet:** finishing the recovery-code page saves a one-page PDF and a picture of the code (with what it is for) in `Download/TeleEndless Recovery` and `Pictures/TeleEndless Recovery`. Print it or write the code on paper, then keep it away from your phone's cloud backups if you can.
- **Fingerprint shortcut** (hardware-backed Android Keystore key), **brute-force delays** after wrong passwords, **intruder photo** (front camera) after repeated wrong tries.
- **Auto-lock** after 1 minute in the background and when you leave; screenshots are blocked while the vault is open.
- File-manager interface with folders, sorting, an encrypted thumbnail cache, a full-screen viewer, 3 parallel uploads with progress, and a 30-day vault trash.
- Files up to 8 GB (split into encrypted parts).

### 🎬 Viewers and players

- One shared full-screen viewer for photos and videos (Drive, Gallery and Vault): swipe between items, pinch and double-tap zoom, inline **Media3 / ExoPlayer** video.
- **PDF viewer** (Android `PdfRenderer`), **text viewer**, audio playback, and "Open with" for anything else; APKs open in Android's installer.
- Sharp grid thumbnails: TeleEndless makes a small, sharp preview from the original when Telegram's own thumbnail is too small.

### 👥 Accounts, app lock and settings

- **Several Telegram accounts** with one-tap switching. Each account has its own TDLib session and its own local databases; nothing mixes between accounts. Removing an account also removes its local data.
- **App lock** with the phone's own screen lock (fingerprint, face, PIN or pattern); re-locks after 30 s to 10 min in the background (you choose). Off until you turn it on.
- **Cloud usage** for Drive, Gallery and Vault, a cache analyser and a cache size limit.
- **Material 3 design** with light, dark and system themes and a choice of accent colours; edge-to-edge layout that stays above the keyboard.
- **11 languages:** English, বাংলা, हिन्दी, Español, Français, العربية, Português, Русский, اردو, Deutsch, 中文, switchable inside the app.
- **In-app feedback** with optional screenshots (see privacy below).

---

## 🛡️ Privacy & security

- **No TeleEndless server.** The app talks only to Telegram's servers (through TDLib), to GitHub (to check for updates) and, only when you send feedback, to the feedback database.
- **No ads, no analytics, no tracking SDKs.**
- **Feedback:** what you type in *Send feedback* (and any screenshots you attach) is stored in the developer's Supabase project. The app can only add feedback there; it cannot read anyone's feedback back.
- **Your Telegram session stays on your phone.** Android cloud backup and device-to-device transfer are turned off for TeleEndless, so after moving to a new phone you simply sign in again.
- **Open source:** every line is in this repository.

---

## ⚠️ Honest limitations

We prefer you know these before you rely on TeleEndless:

- **Your data is as safe as your Telegram account.** Anyone who gets into your Telegram account can see Drive and Gallery files (only the Vault is end-to-end encrypted). Turn on Telegram's 2-step verification.
- **Drive's optional encryption and the old hidden "Secure Storage":** since 3.12.0 new files are encrypted with a random key of your own Telegram account (kept as a small file in your Saved Messages), so other TeleEndless users cannot open them. Anyone who gets into your Telegram account can still use that key, and files encrypted before 3.12.0 keep the old key that was the same in every install. Treat this as "hidden from the Telegram app"; use the **Vault** (password + recovery code) for anything truly private.
- The local cache databases on the phone are not encrypted.
- TeleEndless keeps small state files in your Saved Messages (Drive manifest, Gallery state). They are visible in the Telegram app; deleting them there loses the trash, stars, favourites and folder places they hold.
- The Vault recovery sheet (PDF and picture) is a normal file on the phone: Google Photos, Google Drive or other backup apps may copy it. Anyone with that code and your Telegram account can open the Vault.
- Phones still on an older TeleEndless version do not know about favourites and items deleted for good; update every phone signed in to the account.
- A first Gallery backup of a large library can take a long time (Android limits background work), and restoring many files runs while the screen is open.
- Vault uploads are in-memory: if Android closes the app during an upload, start it again. Vault downloads cannot resume.
- 32-bit-only phones are not supported yet.
- Not available yet: picture-in-picture, video gestures and speed control, background audio with lock-screen controls.

---

## 🏗️ Architecture

TeleEndless is a native client with **no server of its own**: the app embeds TDLib and everything is stored in your Telegram account.

```mermaid
flowchart TB
    user(["You"]) --> app

    subgraph phone["Android phone"]
        app["TeleEndless<br/>Compose UI, ViewModels, Hilt"]
        engines["Drive · Gallery backup · Vault · Transfers"]
        tdlib["TDLib<br/>MTProto, on device"]
        cache[("Room per account<br/>WorkManager · Keystore")]
        app --> engines --> tdlib
        engines --- cache
    end

    tdlib <-->|"encrypted MTProto"| tg["Telegram cloud<br/>Saved Messages · private channels"]
    app -->|"update check"| gh["GitHub Releases"]
```

Where things live in your Telegram account:

```mermaid
flowchart TB
    subgraph sm["Saved Messages"]
        a["Drive files and the folder manifest"]
        b["Gallery backups and the Gallery state file"]
        c["Vault: encrypted files and the key file"]
    end
    subgraph ch["Private channels"]
        d["Drive channel folders"]
        e["Optional Gallery channel"]
    end
```

- **Cloud is the source of truth.** Folders, trash, stars, favourites and the Vault are stored in Telegram with the time of each change, so a reinstall or a new phone shows the same state.
- **Never delete on a guess.** Nothing is written to or deleted from the cloud before the cloud copy was read completely.
- **Phone files are never deleted** by Gallery backup.

**[Read the full architecture guide](docs/ARCHITECTURE.md)**: layers and packages, data model, upload / Gallery / Vault / sync flows with diagrams, security model and reliability rules.

| Technology | Used for |
|:--|:--|
| Kotlin 2.1, Coroutines, Flow | App code |
| Jetpack Compose, Material 3 | User interface |
| TDLib (`tdlibx`) | Direct Telegram connection |
| Room (SQLite, WAL) | Per-account local index and queues |
| WorkManager + foreground services | Background Gallery backup and transfers |
| `javax.crypto`, Android Keystore, Argon2 (`argon2kt`) | Vault and file encryption, biometric keys |
| AndroidX Media3 (ExoPlayer) | Video and audio playback |
| CameraX | Vault intruder photo |
| Coil | Images and thumbnails |
| Hilt | Dependency injection |

---

## 🛠️ Build from source

**Requirements:** Android Studio (recent), JDK 17 or 21, Android SDK 36, Gradle 9.3.1 (the repo has no `gradlew`; use an installed Gradle or Android Studio).

```bash
git clone https://github.com/hasibullakhan/TeleEndless.git
cd TeleEndless

# one-time debug signing key (git-ignored)
keytool -genkeypair -keystore debug.keystore -storepass android -alias androiddebugkey \
  -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"

gradle assembleDebug          # APK: app/build/outputs/apk/debug/app-debug.apk
gradle :app:testDebugUnitTest # unit tests
```

Telegram API credentials are built in for normal use; developers can also get their own at [my.telegram.org](https://my.telegram.org).

---

## 🚢 Releases

- Every push and pull request runs **Build & Test Check** (compile + unit tests).
- A version change in `app/build.gradle.kts` on `main` runs **Build & Release APK**: the APK is built, signed with the project key from GitHub Actions secrets (never committed) and published as a GitHub Release.
- Versions with a suffix such as `-beta` are published as pre-releases for testers; installed apps only update to normal releases.

---

## 👤 Author

**Hasibulla Khan** · [GitHub @hasibullakhan](https://github.com/hasibullakhan) · [Facebook](https://www.facebook.com/HasibullaKhanHK)

Contact: <contact@teleendless.com>

## 🤝 Contributing and security

[CONTRIBUTING.md](CONTRIBUTING.md) · [SECURITY.md](SECURITY.md) · [CHANGELOG.md](CHANGELOG.md)

## 📄 License

[MIT License](LICENSE) · Copyright © 2026 Hasibulla Khan.
The code is open source. The **TeleEndless name, logo and domains are not** part of the license: if you fork the app, give it your own name, logo and `applicationId`. See the [name and logo policy](TRADEMARK.md). Official downloads: [teleendless.com](https://teleendless.com) and [GitHub Releases](https://github.com/hasibullakhan/TeleEndless/releases) only.
Fonts: Inter and Plus Jakarta Sans under the SIL Open Font License (see [`licenses/`](licenses)).
