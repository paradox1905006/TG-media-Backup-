# TG × Media Backup — Android (Native Kotlin) `v3.2.7`

**TG × Media Backup** is a powerful, privacy-focused media backup solution for Android. It transforms a Telegram Group into your own personal, unlimited cloud storage, organizing your photos, videos, and music into structured Topics that mirror your device's folder hierarchy.

---

## ✨ Key Features

- **📂 Folder-to-Topic Organization**: Automatically creates Telegram Forum Topics for every folder on your device. Your backup stays organized exactly like your phone.
- **🔍 Deep Folder Discovery**: Uses Android's MediaStore (standard media permissions only, no All Files Access) to list every photo/video folder on your device, and you choose which of those folders to back up. You can also add custom folders with the system folder picker (Folders tab).
- **🧩 Automatic Split-Upload for Large Files** *(toggle in Settings)*: The Telegram Bot API allows uploads up to 50 MB but downloads only up to about 20 MB, so a file uploaded whole at, say, 30 MB could never be restored by the app. Files larger than 18 MB are therefore split into pieces of at most 18 MB, uploaded as a sequence, and reassembled + SHA-256-verified automatically on restore. Turn this off in Settings → Upload Settings → "Split-Upload Large Files" if you'd rather large files were simply skipped (shown as "Too Large" in history) instead of chunked. Note: files backed up whole by older versions at 20–50 MB can still be downloaded manually from the Telegram app, but not restored in-app.
- **🛡️ SHA-256 Deduplication**: Files are identified by their SHA-256 content hash. If you move or rename a file, the app recognizes it and skips re-uploading, saving data and time.
- **🔄 Organized Restore**: When downloading media back to your device, the app re-creates the original folder structure based on the Telegram Topic names.
- **☁️ Cloud History Sync**: Uploads your upload database (file/folder names, sizes, hashes, Telegram file IDs) to your Telegram group. It is encrypted only if file encryption is enabled in Settings; otherwise it is plain JSON. One pinned **backup index** message lists every device's latest backup, so several phones can share one group and each restores only its own history. Switching phones? Set the same Device name, then "Restore History" to pick up where you left off. Old backup files are **never auto-deleted** — delete them manually in Telegram if the group fills up; do not delete or unpin the index message.
- **🔁 Migrate to a New Bot**: If your bot token ever gets revoked or lost, recover everything under a brand-new bot — without ever needing the old token. The app finds your DB backup through the pinned index (or you import it manually), re-links every file via Telegram's `forwardMessage`, and cleans up the old duplicate messages so the group stays tidy.
- **🎵 Dedicated Music Section**: Browse your device's full audio library in its own tab — play tracks inline, see backup status per song, and toggle music backup right there (not buried in Settings).
- **⚡ Background Engine**: Powered by Android WorkManager. Handles network retries, exponential backoff, and respects Wi-Fi/Battery constraints automatically.
- **🔐 Security First**: Telegram credentials are encrypted using **AES-256-GCM** via the Android Keystore System. The cloud DB backup never contains your bot token, chat ID, or encryption key. **File encryption is OFF by default**, so media is uploaded to Telegram unencrypted unless you enable it in Settings. The optional Local Backup export writes your bot token, chat ID and encryption key in plain text to the file you choose, so keep that file safe.
- **🔑 Encryption key backup (important)**: If you enable file encryption, **back up the encryption key** (view/copy it in Settings and store it somewhere safe, or keep a Local Backup export). The key is not stored in the cloud snapshot. On a new phone you must enter the same key in Settings before restoring; without it, encrypted files and an encrypted history snapshot **cannot be decrypted — there is no recovery**. Turning encryption on does not re-encrypt files that were already uploaded in plain form.
- **📱 Multi-Device Support**: Back up several phones into the same Telegram group. Set a **Device name** in Settings → Multi-Device on each phone (for example "Pixel 8") and topics are created per device — `Pixel 8 · Camera`, `Galaxy S23 · Camera` — while each phone keeps its own separate cloud history backup, so restores never mix between devices. Leave the device name empty for single-device use; everything then behaves exactly as before. **Restore from Other Device** (Dashboard → Cloud Restore) lists the other phones in the pinned backup index and restores their media files folder by folder — media only, the other phone's history is never imported into yours. To fully take over another phone's backup (history included), set the same Device name on the new phone and use the normal restore instead.
- **🖼️ Built-in Gallery**: Timeline and Albums (by folder) views with a backed-up badge, Favorites, a Recycle Bin (deleted items can be restored; after 30 days the app permanently deletes them — Android may ask for confirmation — or you can empty the Bin yourself any time), a duplicate finder that shows each copy's name and folder, and an inline photo/video viewer.
- **⬆️ In-App Updates**: Checks GitHub Releases automatically (throttled, online only) or manually in Settings → About, downloads the new APK in-app with progress, and hands it to the Android installer for your confirmation.
- **🎨 Material 3 + Material You**: Dynamic colors from your wallpaper on Android 12+ (toggle in Settings → Appearance), System / Light / Dark / **AMOLED** (pure black) theme modes, and three colour styles — Calm Premium, Material You Soft and Clean Pro.

---

## 🚀 What's New in v3.2.7

- **In-app updates from GitHub Releases:** the app checks this project's GitHub Releases when you open it (at most once every 12 hours, only while online) and from **Settings → About → Check for updates**. When a newer version exists, a dialog shows the release notes; **Update now** downloads the release APK inside the app with a progress bar and opens the Android installer for you to confirm — nothing is ever installed silently. **Later** snoozes that version for 24 hours. Android will ask once to allow installs from this app ("Install unknown apps"). Updates must be signed with the same key as the installed app, or Android refuses them — keep signing releases with your own keystore. If a release has no APK attached, Update now opens the GitHub release page instead.

## 🚀 What's New in v3.2.6

- **Restore from Other Device:** Dashboard → Cloud Restore → **Restore from Other Device** lists every other phone in the pinned backup index. Pick a device, pick its folders, and its media files download to this phone (split files reassembled and hash-verified, files already here skipped). Only media is restored — the other device's history is **not** imported or merged, so your own backup history and deduplication stay exactly as they were. Encrypted files decrypt with this phone's current encryption key, so enter the other phone's key in Settings first if it used a different one. For a full takeover including history, set the same Device name and use the normal restore.

## 🚀 What's New in v3.2.5

- **Pinned backup index (multi-device done properly):** instead of pinning each phone's DB backup (phones fought over the single pin Telegram exposes to bots), one pinned index message now lists every device's latest backup. Each phone merges only its own entry and preserves the others; restore finds your device's entry in the index. A legacy pinned backup still restores and is migrated into the index on the next push.
- **Backups are never auto-deleted:** the old "Keep Only Latest Backup" cleanup is removed. Old DB backup files stay in the group until you delete them yourself in Telegram.

## 🚀 What's New in v3.2.4

Hardening release — no new headline feature, several correctness fixes:

- **Split threshold lowered to 18 MB** so every backed-up file stays under the Bot API's ~20 MB download limit and can actually be restored in-app (previously 20–50 MB files uploaded whole and could not be downloaded back by the app).
- **Encryption key view/copy + enter field** in Settings, with a backup warning — a new phone can now decrypt an encrypted backup.
- **Recycle Bin actually works**: deleting from Timeline, Albums, Favorites or the viewer moves items to the Recycle Bin (30 days) instead of deleting permanently; restore, permanent delete and Empty Bin work from the Bin. Batch "Unfavorite" no longer favorites.
- **Album paging fixed** (albums with more than one page of items scroll fully), gallery cleanup now removes records/albums whose files were deleted outside the app, and refreshes no longer stack full rescans.
- **Honest permission states**: if media access is denied, the Gallery says so and offers a Grant button instead of claiming there are no photos.
- **Duplicate finder** shows each copy's name and folder and warns when every copy of a file is selected.
- **Contrast fixes** for muted/warning/success text in light and dark themes; viewer page and selection state survive rotation, and Back exits selection first.
- **Release signing** is configured in code from a gitignored `keystore.properties` (V1+V2+V3); see `BUILD_INSTRUCTIONS.md`.

## 🚀 What's New in v3.2.3

- **📱 Multi-device support** (requested in issue #2): Settings → Multi-Device → **Device name**. Give each phone a different name and every folder topic is prefixed with it (`DeviceName · FolderName`), so several phones can back up into the same Telegram group without mixing folders.
- **🗄️ Per-device cloud history backup**: DB backup files are tagged with the device name (`TGxDParadox_DbBackup_<device>_<timestamp>.json/.enc`, plus a `device` field inside). Restore, Cloud Restore and bot migration refuse another device's snapshot instead of silently restoring it; older backups without a device tag still restore normally.
- Changing the device name later creates new topics — the old topics and files stay in Telegram untouched.

### Using multiple devices

1. Use the same bot token and group chat ID on every phone.
2. On each phone, open Settings → Multi-Device, enter a different **Device name**, and tap **Save Device Name**.
3. Start a sync — topics appear as `DeviceName · FolderName`, separate per phone.
4. History backup/restore stays per device through the pinned backup index: each phone updates only its own index entry, and restore refuses another phone's snapshot instead of restoring the wrong history.
5. To pull another phone's media onto this one without touching your history, use Dashboard → Cloud Restore → **Restore from Other Device** and pick that phone and its folders.

## 🚀 What's New in v3.2.2

- **🎨 Pixel-style premium polish** across all screens, and Settings → About now links the Telegram channel instead of a personal ID.

## 🚀 What's New in v3.2.1

- **🎨 Calm Premium redesign**: Material 3 hero-card dashboard, cleaner cards/spacing across all screens.
- **🎨 Three colour styles**: Calm Premium, Material You Soft and Clean Pro — pick in Settings → Appearance.
- **🌑 AMOLED theme**: System / Light / Dark / AMOLED (pure black).
- **🖼️ Gallery**: clearer Timeline/Albums separation, green backed-up badge on cloud items, inline video player with play/pause + seek.
- **🎵 Music seek bar**: scrub the currently playing track.

## 🚀 What's New in v3.1.4

- **🎨 Material You**: Material 3 dynamic color (Android 12+) and a System / Light / Dark theme selector in Settings → Appearance.
- **🔓 Less access**: Removed `MANAGE_EXTERNAL_STORAGE`; folders are discovered via MediaStore with standard media permissions.
- **🪶 Smaller APK**: Removed unused SQLCipher, Biometric and DataStore dependencies and the unused biometric permissions.
- **🔒 Encrypted DB backup**: The cloud database backup is AES-256-GCM encrypted when file encryption is enabled.
- **⚠️ Export warning**: Local Backup export now warns that the file is plain text.
- **🐛 Fix**: Removed the `previousId + 1` delete that could remove an unrelated group message.

## 🚀 What's New in v3.1.2

- **🔁 Reproducible Builds**: Disabled Gradle's VCS-info and dependency-metadata embedding (`vcsInfo.include = false`, `dependenciesInfo.includeInApk = false`) so the APK built from source matches the release binary byte-for-byte — required for F-Droid's build verification.

## 🚀 What's New in v3.1.0

- **🧩 Automatic Split-Upload**: Large files (videos, big archives, etc.) that used to be marked "too large" are now automatically chunked and uploaded — fully transparent on both the upload and restore side.
- **🔁 Bot Migration Engine**: A completely new "Migrate to New Bot" flow in Settings. Recovers your full backup history onto a fresh bot token using Telegram's `forwardMessage` trick — the old (revoked) bot's token is never required. Includes a manual `.json` backup import fallback for when auto-discovery can't find a backup in the pinned index.
- **🧹 Backups are never auto-deleted**: old DB backup files stay in the group until you delete them yourself in Telegram. The pinned index always points at each device's latest backup.
- **🔒 Security Fix**: The DB backup JSON uploaded to your Telegram group no longer contains your bot token, chat ID, or encryption key in plaintext. Restoring on a new device (outside of the migration flow) now requires re-entering these by hand, exactly as it should.
- **🎨 Proper Adaptive Icon**: The launcher icon has been rebuilt as a true Android Adaptive Icon — transparent foreground layer, correctly centered within the safe zone, with a monochrome variant for Android 13+ themed icons. No more mismatched white box on some launchers/themes.
- **🎵 Music Section**: A brand-new dedicated tab for browsing and playing your device's music library, with per-track backup status and an inline "Include in Auto Backup" toggle.

---

## 📸 Screenshots

> Note: these screenshots were taken on an earlier version and may differ from the current UI (theme modes, colour styles, Multi-Device settings and Gallery details have changed since). They are kept as a general preview until fresh screenshots are taken.

| Dashboard | Folders | Gallery |
|---|---|---|
| ![Dashboard](screenshots/dashboard.png) | ![Folders](screenshots/folders.png) | ![Gallery](screenshots/gallery.png) |

| Settings | Upload Settings | History | Music |
|---|---|---|---|
| ![Settings](screenshots/settings.png) | ![Upload Settings](screenshots/upload-settings.png) | ![History](screenshots/history.png) | ![Music](screenshots/music.png) |

## 🛠️ Technical Stack

- **UI**: Jetpack Compose (Material 3) with Material You dynamic color, System / Light / Dark / AMOLED modes and three colour styles.
- **Database**: Room (SQLite) for tracking millions of file hashes efficiently, including per-chunk metadata for split-uploaded files.
- **Background**: WorkManager for robust periodic syncing, restoring, and bot migration.
- **Network**: OkHttp for multipart Telegram Bot API communication (upload, download, forward, delete).
- **Security**: Android Jetpack Security (EncryptedSharedPreferences) + AES-256-GCM.
- **Language**: 100% Kotlin with Coroutines & Flow.

---
⚠️ UI/UX Disclaimer

This project was built as a hobby solution to my own cloud storage problem. 
All core features (backup, restore, resume/pause, split-upload, bot migration, cloud DB sync) 
work reliably and are the main focus of the app.

That said, the UI/UX is not polished like a professional app. 
I’m not a designer, so please forgive the rough edges. 
Functionality comes first here — design compromises were made.

Thanks for understanding, and I hope the app still proves useful! 


---

## 🚀 Getting Started

### Install (no building)

1. Download the latest APK from this project's **GitHub Releases** page.
2. Open it on your phone and allow "Install unknown apps" for your file manager/browser when Android asks.
3. Open the app, accept the terms, allow media access, then follow **Telegram Setup** below and enter your Bot Token and Chat ID in **Settings**.

Updates install over the old version as long as they are signed with the same key — do not uninstall first, or the local history database is lost (restore it from the cloud snapshot if that happens).

### 1. Requirements (only if building from source)
- **Android Studio**: Hedgehog 2023.1.1+
- **Min Android**: 8.0 (API 26)
- **Target Android**: 15 (API 35)
- **Java**: JDK 17+

### 2. Telegram Setup
1. **Create a Bot**: Message [@BotFather](https://t.me/botfather) on Telegram, send `/newbot`, and save the **Bot Token**.
2. **Create a Group**: Create a new Telegram Group (or use an existing one).
3. **Enable Topics**: Go to Group Settings → **Edit** → Enable **Topics** (Forum mode). This is required for folder organization.
4. **Add Bot**: Add your bot as an **Administrator** with permission to "Post Messages", "Manage Topics", **"Delete Messages"** (needed for bot migration cleanup of re-linked media) and **"Pin Messages"** (needed to pin the backup index — without it, history restore on a new phone cannot find your backup).
5. **Get Chat ID**: Forward any message from your group to [@userinfobot](https://t.me/userinfobot) to get the Chat ID (starts with `-100`).

### 3. Build & Run
1. Clone this repository.
2. Open in Android Studio and let Gradle Sync finish.
3. Build and install on your device.
4. Enter your Bot Token and Chat ID in the **Settings** tab.
5. Allow **media access** when prompted so the app can list your photo/video folders.

> **Note**: Room's database migration (v7 → v8, adding split-upload support) runs automatically — no need to clear app data when upgrading from an older version.

---

## 📋 Permissions Explained

| Permission | Why? |
|---|---|
| `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO` / `READ_MEDIA_AUDIO` | Access photos, videos, and music on Android 13+. |
| `READ_EXTERNAL_STORAGE` | Same media access on Android 12 and below (capped at API 32). |
| `INTERNET` | To communicate with the Telegram Bot API. |
| `ACCESS_NETWORK_STATE` / `ACCESS_WIFI_STATE` | Detect connectivity / Wi-Fi for the Wi-Fi-only sync option. |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_DATA_SYNC` | Ensures sync, restore, and migration don't get killed by Android during long-running operations. |
| `WAKE_LOCK` | Keeps the CPU awake while a long upload/download is running. |
| `RECEIVE_BOOT_COMPLETED` | Automatically restarts the background sync schedule after you reboot your phone. |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Lets you exempt the app from battery optimization so background sync is not delayed. |
| `REQUEST_INSTALL_PACKAGES` | Lets the in-app updater hand the downloaded GitHub release APK to the Android installer. You still allow installs from this app once and confirm every install; nothing installs silently. |
| `POST_NOTIFICATIONS` | Shows real-time upload/restore/migration progress and completion status. |

No All Files Access (`MANAGE_EXTERNAL_STORAGE`), no location, contacts, camera or microphone permission is requested.

---

## 📁 Project Structure

```text
app/src/main/java/com/dparadox/tgbackup/
├── data/
│   ├── AppDatabase.kt      — Room DB for upload tracking (v8: includes split-file chunks)
│   ├── FilePart.kt         — Per-chunk metadata for split-uploaded large files
│   ├── AppUpdateManager.kt — GitHub Releases update check + APK download
│   ├── DbBackupManager.kt  — Shared cloud DB backup builder (optional encryption)
│   ├── FileSyncEngine.kt   — MediaStore folder scanning & hashing
│   └── SettingsManager.kt  — Encrypted credential storage
├── network/
│   └── TelegramApi.kt      — Topic creation, upload/download, forward & delete logic
├── worker/
│   ├── SyncWorker.kt          — The background backup engine (incl. split-upload)
│   ├── DownloadWorker.kt      — The organized restoration engine (incl. auto-reassembly)
│   ├── DatabaseBackupWorker.kt — Scheduled cloud DB backup
│   └── MigrationWorker.kt     — Recovers backup history onto a new bot token
├── gallery/                — Built-in gallery (Timeline/Albums/Favorites/Recycle Bin/Duplicates)
└── ui/
    ├── MainViewModel.kt    — Reactive state management (incl. music playback)
    └── screens/
        ├── DashboardScreen.kt — Real-time stats & controls
        ├── MusicScreen.kt     — Music library browser & inline player
        ├── FoldersScreen.kt   — Manual folder selection UI
        └── SettingsScreen.kt  — Configuration, toggles & bot migration
```

---

## ⚠️ Troubleshooting

- **Folders not showing?**: Ensure you have allowed media access for the app in Android Settings.
- **Topic creation failed?**: Make sure your Telegram Group has **Topics/Forum** mode enabled and the bot is an **Admin**.
- **Background sync delayed?**: Android may delay WorkManager tasks if Battery Optimization is on. Tap "Disable Battery Optimization" in Settings for instant background runs.
- **Bot revoked/lost?**: Use Settings → "Migrate to New Bot". Add the new bot as admin (with delete-messages permission) to the same group first.
- **Music tab empty?**: Make sure you've granted the audio permission when prompted (Android 13+ requires `READ_MEDIA_AUDIO` separately from photos/videos).
- **Gallery empty?**: Media permission is probably denied — the Gallery tab shows a banner with a Grant button, or enable Photos/Videos in Android Settings → Apps → TG × Media Backup → Permissions.
- **Restore says the snapshot belongs to another device / no index entry?**: check the Device name in Settings matches the old phone exactly (including leaving it empty if the old phone had none), and that the pinned backup index message is still pinned in the group. Pushing a backup from the old phone repairs the index.
- **Encrypted backup will not restore on a new phone?**: Enter the exact encryption key from the old phone in Settings first (view/copy it there on the old phone). Without that key the encrypted files cannot be decrypted.

---

## ⚠️ A Note on Telegram's Terms

This app uses Telegram Bot API purely as a personal file-storage backend. That's not explicitly against Telegram's ToS, but bulk/automated file storage sits in a gray area Telegram could tighten up on at any time — treat this as a convenient personal backup, not guaranteed permanent storage, and keep a real backup elsewhere for anything irreplaceable.

---

## ⚖️ License & Privacy
This project is licensed under the [MIT License](LICENSE) — see the file for details. This license applies to all versions of this project, past and present, regardless of whether an individual commit or tag included a copy of the license file. This app is provided "as-is" for personal backup purposes. We do not collect any data. All credentials and media paths stay on your device or in your private Telegram group — and as of v3.0.0, the cloud backup file itself carries no secrets either.
