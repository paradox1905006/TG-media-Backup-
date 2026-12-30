# How to Build Your APK

## Prerequisites (install once)

1. **JDK 17+** — https://adoptium.net/  
   (Android Studio bundles it — if Studio is installed you already have it)
2. **Android Studio** — https://developer.android.com/studio  
   (needed to accept Android SDK licenses the first time)

---

## Quickest path — Android Studio GUI

1. Open Android Studio → `File → Open` → select this folder
2. Wait for Gradle sync (first time ~5 min, downloads everything)
3. `Build → Build Bundle(s) / APK(s) → Build APK(s)`
4. Click **"locate"** in the popup → your APK is in `app/build/outputs/apk/debug/`

---

## Command-line (Mac/Linux)

```bash
# 1. Accept Android SDK licenses (only needed once)
$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses

# 2. Build a debug APK (no signing needed — sideload directly)
./gradlew assembleDebug

# APK output:
#   app/build/outputs/apk/debug/app-debug.apk
```

## Command-line (Windows)

```bat
gradlew.bat assembleDebug
```

---

## Install on your Android phone (no Play Store)

```bash
# Enable "Install from unknown sources" in Android Settings first, then:
adb install app/build/outputs/apk/debug/app-debug.apk
```
Or just copy the APK to your phone and open it in a file manager.

---

## Release / Signed APK

A signed release build is **not** only for the Play Store. Android only
installs an update over an existing app when the new APK is signed with the
**same key** as the installed one, so every APK you share for sideloading
must be signed with your release key — and you must keep that key forever.
Lose it, and users have to uninstall (losing local app data) to update.

### 1. Generate a keystore (once, keep it backed up and private)

```bash
keytool -genkeypair -v \
  -keystore my-release-key.jks \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -alias tg-paradox
```

`keytool` prompts for the passwords interactively. Never put passwords on a
command line (they leak into shell history and process listings), and never
commit the `.jks` file — it is covered by `.gitignore`.

### 2. Create keystore.properties

Copy `keystore.properties.example` to `keystore.properties` in the project
root and fill in your values:

```properties
storeFile=my-release-key.jks
storePassword=<your keystore password>
keyAlias=tg-paradox
keyPassword=<your key password>
```

`keystore.properties` is gitignored. `storeFile` is resolved relative to the
project root (an absolute path also works). When this file is missing — CI,
F-Droid, a fresh clone — the project still configures and builds, but
`assembleRelease` produces an **unsigned** APK that cannot be installed as
an update.

### 3. Build and verify

```bash
./gradlew assembleRelease
# Output: app/build/outputs/apk/release/app-release.apk

# Verify signature schemes (V1 + V2 + V3 must all be true) and certificate:
$ANDROID_HOME/build-tools/<version>/apksigner verify --verbose --print-certs \
  app/build/outputs/apk/release/app-release.apk
```

The release signing config enables V1, V2 and V3 signing so the APK
installs on every OEM installer. Check the `apksigner` output before
publishing — if it reports the APK as unsigned or a scheme as false, do
not publish that file.

---

## Troubleshooting

| Problem | Fix |
|---|---|
| `SDK location not found` | Set `ANDROID_HOME` env var, or create `local.properties` with `sdk.dir=/path/to/Android/sdk` |
| `License not accepted` | Run `$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses` |
| `java: command not found` | Install JDK 17+ and add to PATH |
| Gradle sync fails in Studio | `File → Invalidate Caches → Invalidate and Restart` |

## Backup index note (v3.2.5)

Restore discovery uses one pinned index message listing each device's
latest DB backup. Snapshots are never auto-deleted; old backup files
accumulate in the group until removed manually in Telegram. Do not
delete or unpin the index message.

## Cross-device restore note (v3.2.6)

Dashboard → Cloud Restore → Restore from Other Device reads the pinned
index, downloads the picked device's selected folders as media only, and
never imports that device's history. The download job is stored as
`cross_device_restore_job.json` in app-private storage until it finishes,
so it survives process death; cancelling the restore discards it.
