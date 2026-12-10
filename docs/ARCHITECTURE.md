# TeleEndless architecture

How TeleEndless is built and how its parts work together. For what the app does, read the [Feature Handbook](FEATURES.md); for the history of changes, the [Changelog](../CHANGELOG.md).

**Contents**
1. [Design principles](#1-design-principles)
2. [System context](#2-system-context)
3. [Layers and packages](#3-layers-and-packages)
4. [App start and navigation](#4-app-start-and-navigation)
5. [Where data lives](#5-where-data-lives)
6. [Drive](#6-drive)
7. [Gallery backup](#7-gallery-backup)
8. [Vault](#8-vault)
9. [One state on every phone: item marks](#9-one-state-on-every-phone-item-marks)
10. [Transfers](#10-transfers)
11. [Accounts and sessions](#11-accounts-and-sessions)
12. [Background work, permissions and network](#12-background-work-permissions-and-network)
13. [Security model](#13-security-model)
14. [Reliability rules](#14-reliability-rules)
15. [Build, test and release](#15-build-test-and-release)

---

## 1. Design principles

| Principle | What it means in the code |
|:--|:--|
| **No TeleEndless server** | The app talks to Telegram through TDLib (MTProto). The only other network calls are GitHub (update check) and, when the user sends feedback, a Supabase insert. |
| **The cloud is the source of truth** | Everything that must survive a reinstall (folders, trash, stars, Gallery state, Vault) is stored in the user's Telegram account. The phone keeps a rebuildable cache. |
| **Never delete on a guess** | Nothing is written to, or deleted from, the cloud before the cloud copy was read completely in this run. A failed or partial read is "not known", never "empty". |
| **Never touch the phone's files** | Gallery backup is one-way. TeleEndless never deletes a photo or video on the phone. |
| **Changes carry their time** | Trash, restore, star and folder place are stored as per-item marks with the time of each change and merged field by field, so every phone ends with the same result. |
| **Identify by content or message, never by TDLib file id** | TDLib file ids are valid for one app run only. Files are identified by (chat, message), Telegram's unique id or the SHA-256 of their bytes. |
| **Pure logic is tested** | Rules that need no Android or Telegram code live in plain Kotlin and are covered by unit tests. |

## 2. System context

```mermaid
flowchart TB
    user(["User"]) --> app

    subgraph phone["Android phone"]
        app["TeleEndless app"]
        tdlib["TDLib engine<br/>MTProto, on device"]
        store[("Local cache<br/>Room, files, Keystore")]
        app --- tdlib
        app --- store
    end

    tdlib <-->|"encrypted MTProto"| tg["Telegram cloud<br/>Saved Messages and private channels"]
    app -->|"HTTPS: latest release"| gh["GitHub Releases"]
    app -.->|"HTTPS: only when the user sends feedback"| sb["Supabase<br/>insert-only feedback table"]
```

TeleEndless is a native client. Login, files and keys never pass through a third party.

## 3. Layers and packages

```mermaid
flowchart TB
    subgraph ui["UI  -  Jetpack Compose, Material 3"]
        screens["Screens: Home, Gallery, Starred, Vault, Transfers,<br/>Settings, Profile, Preview, Login, App lock"]
        vms["ViewModels, StateFlow"]
        screens --> vms
    end

    subgraph features["Feature engines"]
        drive["Drive<br/>DriveRepository"]
        gallery["Gallery backup<br/>GalleryBackupEngine, GalleryRepository,<br/>GalleryCloudState"]
        vault["Vault<br/>VaultManager, VaultCloud, VaultCrypto"]
        xfer["Transfers<br/>TransferRepository, TransferService"]
    end

    subgraph core["Shared"]
        domain["Domain rules<br/>ItemMarksLogic, GalleryPolicy, GalleryTag, VaultTree"]
        secure["Security<br/>SecureSettings, EncryptionManager, DeviceLock"]
        accounts["Accounts<br/>AuthRepository, AccountDatabaseManager"]
    end

    subgraph infra["Infrastructure"]
        tdlib["TelegramClient / GalleryTelegram<br/>TDLib"]
        room[("Room databases")]
        wm["WorkManager and foreground services"]
        ks["Android Keystore"]
    end

    vms --> drive & gallery & vault & xfer
    drive & gallery & vault & xfer --> domain
    drive & gallery & vault --> tdlib
    drive & gallery & xfer --> room
    gallery --> wm
    xfer --> wm
    vault & secure --> ks
    accounts --> tdlib & room
```

| Package (`com.awd.teledrive`) | Responsibility |
|:--|:--|
| `ui/navigation`, `ui/screens/*`, `ui/theme` | Compose screens, navigation graph, slim bottom bar, theme |
| `ui/screens/common` | Shared full-screen media viewer (`MediaViewer`), sharp thumbnails |
| `data/repository` | `DriveRepository`, `TransferRepository`, `AuthRepository`, `UpdateRepository`, `SharpPreviewManager`, `CloudUsageRepository`, `FeedbackRepository`, `ShareRepository` |
| `data/local`, `di` | Drive/transfer Room database; per-account database manager (Hilt) |
| `data/remote` | `TelegramClient`: the single TDLib wrapper for Drive |
| `data/secure` | `SecureSettings`, `EncryptionManager` (Drive encryption), `SecureSessionManager` |
| `data/service`, `data/worker` | `TransferService` (foreground), `WorkerManager`, legacy no-op workers |
| `gallery`, `gallery/data` | Backup engine, worker, MediaStore access, cloud state, own Room database |
| `vault` | Crypto, key blob, cloud scan, local store, biometric, intruder camera, recovery sheet |
| `domain/model` | `DriveItem`, `ManifestModels`, `ItemMarksLogic` |
| `core` | `DeviceLock` (app lock), connectivity, file helpers, config |

## 4. App start and navigation

### 4.1 Start

```mermaid
sequenceDiagram
    participant OS as Android
    participant App as TeleDriveApplication
    participant Main as MainActivity
    participant Auth as AuthRepository
    participant TD as TDLib

    OS->>App: process start
    Note over App: Hilt graph, Coil image loader
    OS->>Main: onCreate
    Main->>Main: cancel work queued by old versions, start CacheJanitor
    Main->>Auth: start the active account slot
    Auth->>TD: send TDLib parameters
    TD-->>Auth: authorization state
    alt signed in
        Main->>Main: open Home, check for updates in the background
    else not signed in
        Main->>Main: open the login screen
    end
    Note over Main: app lock cover shows first when it is on
```

### 4.2 Screens

```mermaid
flowchart TB
    login["Login<br/>phone, code, 2-step password"]
    subgraph tabs["Bottom bar"]
        home["Home<br/>Drive file manager"]
        gal["Gallery"]
        star["Starred"]
    end
    login --> home

    home --> prev["Preview<br/>photo, video, PDF, text, audio"]
    home --> xf["Transfers"]
    home --> vault["Vault"]
    home --> sec["Secure Storage<br/>long press on Home tab"]
    home --> set["Settings"]
    set --> prof["Profile"]
    set --> about["About, updates"]
    set --> cache["Cache details"]
    set --> cloud["Cloud analysis"]
    set --> fb["Feedback"]
    set --> gset["Gallery backup settings"]

    gal --> gview["Gallery viewer"]
    gal --> gtrash["Gallery trash"]
    gset --> gstop["Backup stopped"]
    vault --> vsub["Setup, unlock, browser,<br/>viewer, settings, trash"]
```

Every route is defined in `ui/navigation/NavGraph.kt`. The slim bottom bar (`SlimBottomBar`) hides while the keyboard is open. The Vault locks and clears `FLAG_SECURE` whenever its route is not in the back stack.

## 5. Where data lives

### 5.1 In the Telegram cloud

```mermaid
flowchart TB
    subgraph sm["Saved Messages"]
        f1["Drive files<br/>document, caption = file name"]
        m1["Drive manifest<br/>text, or file over 4000 chars<br/>caption #TELEDRIVE_MANIFEST"]
        fm["Folder data messages"]
        g1["Gallery backups<br/>document, caption tag GB"]
        gs["Gallery state<br/>tn_gallery_state_*.json<br/>caption #TNGALLERY_STATE"]
        dk["Drive key file<br/>caption #TNDRIVEKEY1"]
        v1["Vault files and folders<br/>TNVF1 and TNVD1 captions"]
        vk["Vault key file<br/>TNVKEY1"]
    end
    subgraph ch["Private channels"]
        c1["Drive channel folders<br/>description contains TeleEndless,<br/>TeleNest or TeleDrive"]
        c2["Optional Gallery channel<br/>description marker tngallery1"]
    end
```

| What | Message | How it is recognised |
|:--|:--|:--|
| Drive file | Document in Saved Messages or a TeleEndless channel | Caption is the file name or a TeleEndless tag, or the file is recorded in the manifest |
| Drive manifest | Text (up to 4096 chars) or a JSON file | Prefix `#TELEDRIVE_MANIFEST`; newest wins; older manifest files are deleted on load |
| Gallery backup | Document with caption tag `[GB:v=1;sha=..;len=..;mt=..;ds=..;...]` | `GalleryTag`; the cloud index is rebuilt from these captions |
| Gallery state | JSON file `tn_gallery_state_<ms>.json` | Caption `#TNGALLERY_STATE` |
| Drive key (3.12.0+) | JSON file with the account's random key for encrypted Drive files | Caption `#TNDRIVEKEY1 id=<key id>`; never deleted by the app |
| Vault | Documents with sealed (encrypted) captions | `TNVF1:` file, `TNVD1:` folder, `TNVP1:` extra part, `TNVKEY1` key file |

Each feature ignores the others' messages (`isManifestFileMessage`, `isGalleryBackupMessage`, `isStateMessage`, `DriveKeyRing.isKeyMessage`, `VaultTag.isVaultText`), so Drive never shows Gallery or Vault files. Other Telegram chats and files are never listed and never deleted.

### 5.2 On the phone (per account slot)

| Store | Content | Rebuildable from the cloud? |
|:--|:--|:--|
| `teledrive[_slot].db` (Room v7) | `drive_items`, `transfers` | Yes |
| `teledrive_gallery[_slot].db` (Room v3, in `noBackupFilesDir`) | `gallery_queue`, `gallery_remote` (cloud index), `gallery_trash` | Yes (queue progress is re-derived by SHA-256) |
| `noBackupFilesDir/vault[_slot]` | Encrypted index snapshot, key blob copy, encrypted thumbnails | Yes |
| `noBackupFilesDir/gallery_state_<slot>.json` | Local copy of the Gallery state | Yes |
| `EncryptedSharedPreferences` (`SecureSettings`) | Settings, per-account flags | Settings only |
| Android Keystore | Vault fingerprint key, intruder-photo key | No (per phone) |
| `cacheDir` | Sharp previews, staging files | Yes |

`allowBackup=false` and empty backup rules: the Telegram session never moves to another phone by Android backup. A new phone signs in again and rebuilds everything from the cloud.

### 5.3 Data model

```mermaid
erDiagram
    DRIVE_ITEMS {
        long id PK
        long parentChatId PK
        string name
        long size
        string mimeType
        bool isFolder
        bool isVirtual
        string virtualId
        string virtualParentId
        bool isStarred
        bool isTrashed
        long trashedAt
        bool isOffline
        bool isSecure
        bool isEncrypted
        string remoteUniqueId
        string splitGroupId
        int partIndex
        int totalParts
    }
    TRANSFERS {
        string remoteUniqueId PK
        string fileName
        float progress
        bool isDownload
        string status
        long totalSize
    }
    GALLERY_QUEUE {
        string sourceKey PK
        string volumeName
        long mediaId
        string bucketName
        string displayName
        long sizeBytes
        long dateTakenMs
        string status
        int attempts
        long nextAttemptAt
        string sha256
        long remoteChatId
        string remoteMessageIds
        bool onPhone
    }
    GALLERY_REMOTE {
        long chatId PK
        long messageId PK
        string remoteUniqueId
        string displayName
        long partSize
        long byteLength
    }
    GALLERY_TRASH {
        long chatId PK
        long messageId PK
        string sha256
        long byteLength
        long trashedAt
    }
    GALLERY_QUEUE }o--o{ GALLERY_REMOTE : "same sha256"
    GALLERY_TRASH }o--|| GALLERY_REMOTE : "hides"
```

- The Drive database holds `drive_items` and `transfers`. A folder is a row too (`isFolder`, `isVirtual`, `virtualId`). Split files are several rows with the same `splitGroupId`.
- The Gallery database is separate (own migrations, kept in `noBackupFilesDir`). `gallery_remote` is the index of what is in the cloud, rebuilt from caption tags; `gallery_queue` is this phone's work list; rows are linked by `sha256` plus length, never by TDLib file id.
- Gallery queue status: `PENDING`, `UPLOADING`, `DONE`, `FAILED`, `BLOCKED_ORIGINAL`, `GONE`, `SKIPPED`, `REMOVED`, `REMOVED_GONE`.

## 6. Drive

The Drive combines Telegram messages into a folder tree.

- **Channel folders** are private Telegram channels marked as TeleEndless folders.
- **Virtual folders** are entries in the manifest (`VirtualFolder`), nested to any depth; each file has a *place* (its virtual folder).
- **Secure folders** are listed in `secureFolderChatIds` in the manifest.
- Files over 2 GB are split into parts and joined on download (`SplitFileMaster`).

### 6.1 Upload

```mermaid
sequenceDiagram
    actor U as User
    participant H as HomeViewModel
    participant D as DriveRepository
    participant T as TransferRepository
    participant TD as TDLib
    participant R as Room
    participant M as Cloud manifest

    U->>H: select files, tap upload
    H->>D: submitHomeUploadBatch (instant in-folder placeholders, background staging)
    Note over D: duplicate guard (chat, folder, name, size), free space check, small/big staging isolation
    D->>D: UploadJobStore: move the staged copy into upload_jobs/key, write job.json
    D->>T: enqueueTransfer
    Note over T: UploadLaneScheduler: up to 3 parallel uploads (max 1 big >= 256 MB or split)
    T->>TD: SendMessage document
    alt sent
        TD-->>D: UpdateMessageSendSucceeded
        D->>R: store item with its virtual folder (hands over placeholder cleanly)
        D->>M: place mark with time, saved after 800 ms
        D->>D: delete the job
    else FLOOD_WAIT or 429
        TD-->>D: UpdateMessageSendFailed
        D->>TD: delete the failed copy, wait N s (max 15 min, 10 times), send again
    else no byte progress for 5 min while connected
        D->>TD: delete the temp message, send once more, then FAILED
    else user cancel
        D->>TD: DeleteMessages temp message (stops TDLib)
    end
    T-->>U: progress, in-folder placeholder updates and notification
```

- After an app kill, `resumeUploadJobs` (same triggers as split uploads) reads the local history for a copy with the same caption: sent = done, still sending = wait, failed or none = send again (max 5 attempts). Pending upload and split journals also seed `HomeIncomingUploadStore` placeholders on startup.
- Encryption streams through `StreamingGcm` (AES-CTR + GHASH, byte-identical to `AES/GCM/NoPadding`), so a big file never sits in memory.

### 6.1b Big files (over 1.95 GB) since 3.14.3-beta

```mermaid
flowchart TD
    A["uploadFile: file over 1950 MiB"] --> B["Move the staged copy into split_jobs/group/source<br/>write job.json"]
    B --> C["runSplitJob: hold TransferService for the whole job"]
    C --> D["findPartCopies: local history, known ids, search by group id"]
    D -->|"Telegram did not answer"| P["Pause: retry 30 s, then 1 to 10 min"]
    D --> E["SplitResumePlan"]
    E -->|"part still sending"| W["Wait for that message"]
    E -->|"part missing or failed"| S["Cut part i from source, send it<br/>delete failed copies first"]
    E -->|"every part sent"| M["Send master record with total size<br/>delete job folder"]
    W --> D
    S -->|"confirmed"| J["Write job.json, delete part file"] --> D
    S -->|"failed"| P
    S -->|"user cancel or source gone"| X["Delete every part in Telegram and the job"]
    P -->|"Telegram ready, app opened, account switch, timer"| D
```

- The folder shows one item per big file. Its size comes from `SplitGroupIndex`: master record, else the running job, else the sum of all parts. A file with a missing part and no job is shown as incomplete (red), cannot be opened and can only be deleted.
- Open: unencrypted video/audio streams from Telegram (`TdSplitPartReader`: `DownloadFile(offset, 0)` + `GetFileDownloadedPrefixSize`). Anything else (and encrypted files) is joined into `cache/joined/<group>/<name>` first. Save, offline and folder downloads always write one joined, size-checked file.

### 6.2 Reading the cloud (start, refresh, reinstall)

```mermaid
flowchart TD
    A["fetchCloudManifest"] --> B["Search every page for the manifest tag"]
    B -->|"a page did not answer"| X["Not read: nothing is written or deleted, try again later"]
    B -->|"all pages answered"| C["Merge manifests, set cloudManifestLoaded"]
    C --> D["Read folder data messages first"]
    D --> E["Read chat history, map messages to items"]
    E --> F["Apply item marks: trash, stars, places"]
    F --> G["Second pass: place files whose folder is now known"]
    G --> H["Auto-delete trash older than 30 days<br/>only entries made by 3.11.0 or later"]
```

A file whose folder is not read yet is hidden for the moment, never trashed.

## 7. Gallery backup

One-way backup of the phone's photos and videos, byte for byte.

```mermaid
flowchart TD
    S["Trigger: Back up now, setting change, WorkManager job, Gallery open"] --> P["PREPARING: auth ready, read the cloud state"]
    P --> I["Read every Gallery place completely<br/>Saved Messages and optional channel"]
    I --> K{"State and index read?"}
    K -->|"no"| W["Stop: INDEX_NOT_READY, retried later<br/>nothing is uploaded"]
    K -->|"yes"| A["Apply cloud marks: trash, deleted for good, restores"]
    A --> PU["Purge trash older than 30 days"]
    PU --> PR["Check which files are still on the phone"]
    PR --> SC["Scan MediaStore, filter by folders, types, date"]
    SC --> L["For each pending file"]
    L --> H["SHA-256 of the original bytes"]
    H --> R1{"Trashed, removed, or deleted for good?"}
    R1 -->|"yes"| SK["Mark REMOVED, never upload"]
    R1 -->|"no"| R2{"Same bytes already in the cloud?<br/>index or Telegram search by SHA-256"}
    R2 -->|"yes"| DN["Record as DONE, no upload"]
    R2 -->|"no"| UP["Upload as document with GB caption tag<br/>over 2 GB: in parts"]
    UP --> V["Verify: every part present"]
    V --> DN
```

Key rules:

- **Same bytes are never uploaded twice.** The check is by SHA-256 and length, on the index and (before every upload) on a Telegram search, so a reinstall only records existing backups.
- **Original bytes:** `setRequireOriginal` plus `ACCESS_MEDIA_LOCATION`; GPS is never read by TeleEndless.
- **Network and power rules** (Wi-Fi, mobile, both, charging) are checked on the real transport and abort a running send when they break.
- **Telegram "retry after"** up to 5 minutes is waited out inside the pass; longer waits postpone that file.
- **Delete in the Gallery** = 30-day Gallery trash (hidden at once, cloud copies deleted after 30 days). Phone files are never deleted. The trash, items deleted for good, "Back up again" and **favourites** are kept in the cloud state file (section 8).
- **Deleted in the Telegram app:** after the next complete read the item is uploaded again if the phone still has it.
- **Status** (`GalleryEngineState`, saved last result) is shown in the Gallery card and in *Status details*.

### 7.1 Queue item states

```mermaid
stateDiagram-v2
    [*] --> PENDING: found by the phone scan
    PENDING --> UPLOADING: send starts
    UPLOADING --> DONE: all parts verified
    UPLOADING --> PENDING: network rule broke, flood wait
    UPLOADING --> FAILED: error, retried later with growing delay
    FAILED --> PENDING: retry time reached
    PENDING --> DONE: same bytes already in the cloud
    PENDING --> SKIPPED: filtered out by settings
    PENDING --> BLOCKED_ORIGINAL: original bytes not readable
    PENDING --> REMOVED: trashed, deleted for good or stopped by the user
    DONE --> REMOVED: deleted for good
    DONE --> PENDING: cloud copy gone, phone file still there
    REMOVED --> PENDING: restored or Back up again
    PENDING --> GONE: phone file deleted before backup
    REMOVED --> REMOVED_GONE: phone file deleted
    REMOVED_GONE --> REMOVED: phone file is back
```

### 7.2 Stop reasons

The engine reports why a pass ended: `NONE`, `WAITING_FOR_WIFI`, `WAITING_FOR_MOBILE`, `WAITING_FOR_CHARGING`, `OFFLINE`, `SIGNED_OUT`, `NO_PERMISSION`, `PAUSED`, `ACCOUNT_NOT_ACTIVE`, `CHANNEL_UNAVAILABLE`, `INDEX_NOT_READY`, `ERROR`. The phase is one of `IDLE`, `CONNECTING`, `PREPARING`, `SCANNING`, `UPLOADING`. Both are shown in the Gallery card and in *Status details*.

## 8. Vault

End-to-end encrypted storage in Saved Messages.

### 8.1 Key hierarchy

```mermaid
flowchart TD
    pw["Password<br/>8+ chars, letter, digit, symbol"] -->|"Argon2id, PBKDF2 fallback"| kp["Password key"]
    rc["Recovery code<br/>25 characters"] -->|"Argon2id, PBKDF2 fallback"| kr["Recovery key"]
    vk["Vault key<br/>random 32 bytes"]
    kp -->|"wraps"| blob["Key blob TNVK<br/>vault key wrapped twice"]
    kr -->|"wraps"| blob
    vk --> blob
    blob --> cloud["Saved Messages<br/>key file TNVKEY1"]
    blob --> local["Local copy"]
    blob --> export["Exportable key file"]
    vk -->|"HMAC labels"| sub["Sub-keys<br/>files, metadata, thumbnails"]
    sub --> files["Files: AES-256-GCM, 1 MiB chunks<br/>header TNVF, truncation detected"]
    sub --> meta["Names and metadata<br/>sealed in captions"]
    bio["Fingerprint<br/>Keystore key, BIOMETRIC_STRONG"] -.->|"shortcut, per phone"| vk
```

The password and the recovery code are never stored. Without both, nobody can open the Vault, including the developer. Finishing the recovery-code page saves a one-page PDF and a picture of the code on the phone.

### 8.2 Unlock

```mermaid
flowchart TB
    U["Unlock screen"] --> P{"Method"}
    P -->|"password"| A["Derive key, open blob"]
    P -->|"fingerprint"| B["Keystore key with CryptoObject"]
    P -->|"recovery code"| C["Derive key, open blob, choose new password"]
    A & B & C --> OK{"Correct?"}
    OK -->|"yes"| S["Vault session: keys in memory"]
    OK -->|"no"| F["Wrong try counted<br/>4 free, then 30 s doubling up to 1 h<br/>intruder photo every 3rd"]
    S --> L["Auto-lock: 1 min in background, or when leaving<br/>FLAG_SECURE while unlocked"]
```

### 8.3 Files

Cloud is the source of truth (`VaultCloud.scan`). The Vault keeps an encrypted index snapshot and encrypted thumbnails locally. Uploads run 3 in parallel; each queued upload keeps its own key copy so it finishes even if the Vault locks. Files up to 8 GB are split into encrypted parts (`TNVP1:`). The trash keeps items 30 days.

## 9. One state on every phone: item marks

Per item, TeleEndless stores *what the user did and when* instead of only the current state.

```text
ItemMarks:  tr  trashed at        un  restored at      st  starred at       us  unstarred at
            vf  folder (place)    vfAt  place set at   pg  deleted for good at   lg  taken from an older version
```

- **Merge rule:** field by field, the later time wins (`ItemMarksLogic.merge`). It gives the same result in any order, so phones and reinstalls cannot disagree.
- **A new action always gets a time later than the opposite action it replaces**, so a phone with a slow clock still wins over its own past.
- **Keys:** Drive `f:<chat>_<message>`, `v:<virtualId>`, `c:<chatId>`; Gallery `<sha256>:<length>`.
- **Where:** Drive marks live in the manifest (`items`, `stateVersion = 2`, the old trash lists are still written for older versions). Gallery marks live in the Gallery state file.

```mermaid
sequenceDiagram
    participant A as Phone A
    participant C as Telegram cloud
    participant B as Phone B (new or reinstalled)

    A->>C: trash photo X: mark tr = t1
    Note over C: state file, merged with older copies
    B->>C: sign in, read every state file
    C-->>B: marks, including X trashed
    B->>B: hide X, put it in the Gallery trash
    Note over B: uploads wait until the state and all backups were read
    A->>C: restore X: un = t2 later than t1
    B->>C: next refresh
    C-->>B: X restored
```

Writes are debounced, re-read the cloud first, write a new state file and then delete the files they replaced. A failed write retries with growing delays.

## 10. Transfers

```mermaid
stateDiagram-v2
    [*] --> Queued
    Queued --> Active: previous transfer ended
    Active --> Completed: send or download finished
    Active --> Failed: error, or no answer from Telegram in 2 minutes
    Active --> Cancelled: user cancels
    Failed --> Queued: retry
    Completed --> [*]
    Cancelled --> [*]
```

- Drive uploads run up to **3 in parallel** via `UploadLaneScheduler` (max **1 big** file `>= 256 MB` or split `> 2 GB` at a time, keeping at least 2 lanes open for smaller files). Downloads stay sequential (1 at a time in an independent queue). Each lane always releases in `finally` when a transfer ends (success, failure, or exception).
- `HomeIncomingUploadStore` tracks active, failed, and cancelled uploads per account slot so Home Grid and List views render instant in-folder cards with local thumbnails and zero-flicker hand-over once confirmed.
- A file update from TDLib only matches a transfer by local path, unique id or a real file id (scoped to the owning account slot). Thumbnail, Vault and manifest transfers are never attached to a running upload.
- Transfer ids can change while a file is sent (temporary message id, then the real one); a migration chain keeps late updates attached to the right row.
- `TransferService` is a foreground service with a notification (showing concurrent upload count when multiple uploads run); Gallery has its own foreground job.
- The Vault has its own upload queue (3 workers, in memory).

## 11. Accounts and sessions

- Several Telegram accounts, one active at a time. Each account **slot** has its own TDLib session directory, Drive database, Gallery database, settings and Vault data. Nothing mixes between accounts.
- Removing an account deletes its local data and the shared preview caches.
- Login: phone number, code, optional 2-step password (TDLib authorization states).

```mermaid
stateDiagram-v2
    [*] --> WaitParameters
    WaitParameters --> WaitPhone: parameters sent
    WaitPhone --> WaitCode: number accepted
    WaitCode --> WaitPassword: account has 2-step verification
    WaitCode --> WaitRegistration: new phone number (user enters name)
    WaitCode --> Ready: code accepted
    WaitRegistration --> Ready: account created
    WaitPassword --> Ready: password accepted
    Ready --> LoggingOut: user logs out or removes the account
    LoggingOut --> [*]
```
- App lock: the phone's own screen lock (`DeviceLock`, BiometricPrompt with device credential). It is a UI gate, off by default.

## 12. Background work, permissions and network

### 12.1 Background work

| Work | Mechanism | When | What it does |
|:--|:--|:--|:--|
| Drive transfers | `TransferService` (foreground, `specialUse` on Android 14+, `dataSync` before) | While files are queued or a big upload runs | Uploads and downloads with a progress notification; a big upload holds it between parts |
| Gallery backup | WorkManager expedited job + in-process run | Back up now, settings change, scheduled retry | One backup pass with a foreground notification |
| Gallery media observer | `ContentObserver` on `content://media` | While the app process lives | Notices files deleted on the phone within seconds |
| Cache trim | `CacheJanitor` coroutine loop | 3 min foreground/active, 15 min idle background | Enforces cache size limit; oldest cached files removed first |
| Legacy workers | `MediaBackupWorker` no-op stub | Jobs queued by old versions | Does nothing; old unique works (`media_backup_worker`, `manual_backup_worker`, `core_refresh_worker`) cancelled at start |

### 12.2 Permissions

| Permission | Why |
|:--|:--|
| `INTERNET`, `ACCESS_NETWORK_STATE` | Telegram, update check, feedback; network rules for backups |
| `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO`, `READ_MEDIA_VISUAL_USER_SELECTED` | Gallery backup and picking files (Android 13+; a partial "selected photos" grant is respected) |
| `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE` (up to Android 12) | Same on older Android, and saving downloads |
| `ACCESS_MEDIA_LOCATION` | Read original files including their embedded location, so the backup is byte-exact. TeleEndless never reads GPS itself |
| `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` | Transfer and backup notifications |
| `CAMERA` | Drive camera button, Vault intruder photo |
| `REQUEST_INSTALL_PACKAGES` | Install an update downloaded from GitHub |
| `INSTALL_SHORTCUT` | Pin a folder to the home screen |
| `MANAGE_EXTERNAL_STORAGE`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Declared in the manifest but not requested by the code today |

### 12.3 Network endpoints

| Host | Purpose | Data sent |
|:--|:--|:--|
| Telegram (through TDLib) | Everything: sign-in, files, state | Encrypted MTProto |
| `api.github.com`, `github.com` | Latest release and APK download | A plain request, no user data |
| Supabase `telenest-feedback` | Feedback | Only what the user types and attaches, and only after pressing Send |

There are no ads, no analytics and no tracking SDKs.

### 12.4 Threading and dependency injection

- Hilt provides singletons (repositories, `GalleryCloudState`, `VaultManager`, database manager). Cycles are broken with `dagger.Lazy`.
- Work runs on coroutines: `Dispatchers.IO` for disk and network, `Dispatchers.Default` for crypto. Each long-lived engine has its own `SupervisorJob` scope, so one failure does not stop the others.
- UI state is exposed as `StateFlow`; Room queries are `Flow`s that update the screens by themselves.
- Per account slot there is one Gallery run lock, one trash lock and one index lock, so passes and cleanups never overlap.

## 13. Security model

| Asset | Protection | Limit |
|:--|:--|:--|
| Vault files and names | End-to-end: AES-256-GCM, key locked by password and recovery code (Argon2id) | A Telegram account takeover plus a weak password allows offline guessing (slowed by Argon2id). Recovery sheet files on the phone can be copied by backup apps. |
| Drive and Gallery files | Telegram's own encryption and account security | Not end-to-end: anyone in the Telegram account can see them |
| Drive optional encryption, old Secure Storage | AES-256-GCM, file names its key | Since 3.12.0 a random key per account (`DriveKeyRing`, key file `#TNDRIVEKEY1` in Saved Messages). Anyone in the Telegram account can use it; files from before 3.12.0 keep the old shared key |
| Telegram session | Stays on the phone; Android backup and device transfer are off | |
| Local databases | Private app storage; Room schemas exported (`app/schemas/`); corrupt/incompatible DBs backed up once to `.bak` | Room cache is not encrypted |
| Feedback | Anon key can only insert (row-level security); bounded screenshot reads and draft-deduplicated retries | Content is read by the developer |
| Releases | APK signed with the project key, built by GitHub Actions with `.apk.sha256` sidecar; in-app installer enforces SHA-256 verification | The signing key lives only in GitHub Actions Secrets |

Report problems privately, see [SECURITY.md](../SECURITY.md).

## 14. Reliability rules

These rules exist because each one prevented a real bug. Keep them when changing the code.

1. **Do not write to or delete from the cloud until the cloud copy was read completely** in this run (`cloudManifestLoaded`, `GalleryCloudState.isLoaded`, `index_ok`). A read that did not answer is "unknown".
2. **`SearchChatMessages` answers `FoundChatMessages`.** Handle it (and the older `Messages`); a miss must fall back, not be read as "nothing there".
3. **Never store or compare TDLib file ids across app runs.** Use (chat, message), unique id or SHA-256.
4. **Message ids repeat across chats.** Always qualify by chat id.
5. **Never trash because something is not read yet** (for example a folder that is still loading).
6. **Trash is time-ordered.** A newer trash wins over an older "deleted for good"; a restore is newer than the trash it undoes.
7. **A queue must always move on.** Release the active slot in `finally`, bound every wait with a timeout, and re-check lost results.
8. **Do not guess ownership of a file update.** Attach it to a transfer only by a real identifier.
9. **Flood waits are not failures.** Wait them out (bounded) and do not count an attempt.
10. **Phone files are never deleted** by Gallery backup.

## 15. Build, test and release

```mermaid
flowchart TB
    dev["Branch and pull request"] --> ci["Build & Test Check<br/>compile and unit tests"]
    ci -->|"green"| merge["Merge to main"]
    merge --> chg{"app/build.gradle.kts changed?"}
    chg -->|"no"| done["No release"]
    chg -->|"yes"| rel["Build & Release APK<br/>signed with secrets from GitHub Actions"]
    rel --> gr["GitHub Release vX.Y.Z<br/>notes from CHANGELOG.md, TeleEndless-vX.Y.Z.apk"]
    gr --> app["Installed apps read releases/latest<br/>and offer Update Now"]
```

- Android only accepts an update with a higher `versionCode` signed by the same key. A `versionName` with a `-` is published as a pre-release that installed apps do not see.
- Unit tests (`app/src/test`) cover the pure logic: item marks, Gallery tag, capture time, policy and timeline, the Gallery database migration, Vault crypto, key blob, recovery code, password policy and tree, and Drive encryption.
- The app itself is compiled only in CI. Features that touch the UI or the phone are checked by hand on a device.

### Technology stack

| Technology | Used for |
|:--|:--|
| Kotlin 2.1, Coroutines, Flow, kotlinx.serialization | App code, JSON state files |
| Jetpack Compose, Material 3, Navigation Compose | User interface |
| Hilt | Dependency injection |
| TDLib (`tdlibx` 1.8.56) | Direct Telegram connection |
| Room (SQLite, WAL) | Per-account local databases |
| WorkManager, foreground services | Background Gallery backup and transfers |
| `javax.crypto`, Android Keystore, Argon2 (`argon2kt`), BiometricPrompt | Vault and file encryption, key wrapping, biometrics |
| AndroidX Media3 (ExoPlayer) | Video and audio playback |
| CameraX | Vault intruder photo |
| Coil | Images and thumbnails |
| ExifInterface | Capture date of photos |
| `PdfRenderer`, `PdfDocument` | PDF viewer, recovery sheet |
