package com.dparadox.tgbackup.ui

import android.app.Application
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.dparadox.tgbackup.data.AppUpdateManager
import com.dparadox.tgbackup.data.DbBackupManager
import com.dparadox.tgbackup.data.AppDatabase
import com.dparadox.tgbackup.data.SelectedMedia
import com.dparadox.tgbackup.data.FilePart
import com.dparadox.tgbackup.data.FileSyncEngine
import com.dparadox.tgbackup.data.SettingsManager
import com.dparadox.tgbackup.data.UploadedFile
import com.dparadox.tgbackup.network.TelegramApi
import com.dparadox.tgbackup.worker.DatabaseBackupWorker
import com.dparadox.tgbackup.worker.DownloadWorker
import com.dparadox.tgbackup.worker.SyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import android.net.Uri
import android.os.Environment
import android.content.ContentUris
import android.provider.MediaStore
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log

class MainViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        /**
         * C6: every one-time mutating job (manual sync, restore download,
         * bot migration) shares this single unique-work name, so WorkManager
         * itself serializes them — they can never run at the same time.
         * The kind of work is carried in a tag (below) so the UI can still
         * tell sync apart from download inside the shared chain.
         * Periodic work keeps its own names: WorkManager cannot append
         * one-time work to a periodic request, and reusing the name would
         * cancel/replace the periodic schedule. Periodic overlap is instead
         * prevented by the busy-checks before enqueueing and by the
         * dashboard observing periodic work as "syncing" (H24).
         */
        const val MUTATING_WORK = "tg_mutating_work"
        const val PERIODIC_SYNC_WORK = "tg_periodic_sync"
        const val PERIODIC_DB_WORK = "tg_db_backup"
        const val TAG_SYNC = "tg_kind_sync"
        const val TAG_DOWNLOAD = "tg_kind_download"
        const val TAG_MIGRATION = "tg_kind_migration"
        /** Input-data key carrying the exact hashes a restore should download. */
        const val KEY_DOWNLOAD_HASHES = "download_hashes"
        /** Bot API getFile ceiling: non-split records above this cannot be restored in-app. */
        const val RESTORE_DOWNLOAD_LIMIT_BYTES = 20L * 1024L * 1024L
    }

    val settings = SettingsManager(application)

    /**
     * Bumped whenever credentials / device name / encryption key change
     * underneath the UI (save, import, migration), so Settings can refresh
     * its local field state instead of showing stale values.
     */
    private val _settingsVersion = MutableStateFlow(0)
    val settingsVersion: StateFlow<Int> = _settingsVersion

    /** Re-read every settings-backed flow; optionally notify field-state holders. */
    fun refreshSettingsState(notifyFields: Boolean = false) {
        _fullDeviceSyncEnabled.value = settings.fullDeviceSyncEnabled
        _encryptionEnabled.value = settings.encryptionEnabled
        _watchedFolderUris.value = settings.watchedFolderUris
        _watchedMusicFolders.value = settings.watchedMusicFolders.toSet()
        _includeMusicBackup.value = settings.includeMusicBackup
        _autoBackupMusicEnabled.value = settings.autoBackupMusicEnabled
        _syncPaused.value = settings.syncPaused
        _restorePaused.value = settings.restorePaused
        if (notifyFields) _settingsVersion.value += 1
    }

    // ── Encryption key (C2) ───────────────────────────────────────────────
    // The key is the ONLY way to decrypt encrypted backups on a new phone.
    // It must be viewable/copyable here and enterable from the old device.

    fun currentEncryptionKey(): String = settings.getEncryptionKey()

    /** Returns an error message, or null on success. */
    fun importEncryptionKey(raw: String): String? {
        val key = raw.trim()
        if (key.length < 32) return "Key is too short. Paste the full key from your old device (at least 32 characters)."
        if (key.any { it.isWhitespace() }) return "Key must not contain spaces. Paste it exactly as shown on your old device."
        if (key.length > 256) return "Key is too long to be valid."
        if (key == settings.getEncryptionKey()) return "That is already the current key."
        // setEncryptionKey may report rejection with a Boolean; accept either shape.
        val result: Any = settings.setEncryptionKey(key)
        if (result == false) return "That key was rejected as invalid."
        if (settings.getEncryptionKey() != key) return "Key could not be saved."
        refreshSettingsState(notifyFields = true)
        return null
    }

    /**
     * Save the multi-device name. A change invalidates cached topic IDs and
     * snapshot tracking (C5): topics/snapshots are named per device, so the
     * old cache must not be reused under the new name.
     */
    fun saveDeviceName(raw: String) {
        val before = settings.deviceName
        settings.deviceName = raw
        if (settings.deviceName != before) {
            settings.invalidateForCredentialChange()
            refreshSettingsState(notifyFields = true)
            Toast.makeText(
                getApplication(),
                "Device name saved. New topics will be created for this device.",
                Toast.LENGTH_LONG
            ).show()
        }
    }
    private val db = AppDatabase.getInstance(application)
    private val dao = db.uploadedFileDao()
    private val selectedDao = db.selectedMediaDao()
    private val workManager = WorkManager.getInstance(application)
    private val telegramApi = TelegramApi(application.contentResolver)
    private val fileSyncEngine = FileSyncEngine(application)

    // debounce + distinctUntilChanged: during an active sync, uploaded_files gets
    // written to once per file, which re-triggers this query every time. Without
    // coalescing, that meant a full list recomposition (and 6 extra DB queries)
    // firing many times a second — the main cause of scroll jank on the history
    // screen while a backup is running.
    val uploadHistory: StateFlow<List<UploadedFile>> = dao.getAllRecords()
        .distinctUntilChanged()
        .debounce(200L)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // Selection state for manual backup mode
    val selectedMediaHashes: StateFlow<Set<String>> = selectedDao.getAllSelected()
        .map { list -> list.map { it.hash }.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    data class Stats(
        val uploaded: Int = 0,
        val failed: Int = 0,
        val tooLarge: Int = 0,
        val photos: Int = 0,
        val videos: Int = 0,
        val music: Int = 0,
        val totalSize: Long = 0
    )

    private val _stats = MutableStateFlow(Stats())
    val stats: StateFlow<Stats> = _stats

    private val _discoveredFolders = MutableStateFlow<List<String>>(emptyList())
    val discoveredFolders: StateFlow<List<String>> = _discoveredFolders

    private val _folderThumbnails = MutableStateFlow<Map<String, Uri?>>(emptyMap())
    val folderThumbnails: StateFlow<Map<String, Uri?>> = _folderThumbnails

    private val _watchedFolderUris = MutableStateFlow(settings.watchedFolderUris)
    val watchedFolderUris: StateFlow<List<String>> = _watchedFolderUris

    private val _fullDeviceSyncEnabled = MutableStateFlow(settings.fullDeviceSyncEnabled)
    val fullDeviceSyncEnabled: StateFlow<Boolean> = _fullDeviceSyncEnabled

    private val _encryptionEnabled = MutableStateFlow(settings.encryptionEnabled)
    val encryptionEnabled: StateFlow<Boolean> = _encryptionEnabled

    // ── Appearance (light / dark) ─────────────────────────────────────────
    private val _darkModeEnabled = MutableStateFlow(settings.darkModeEnabled)
    val darkModeEnabled: StateFlow<Boolean> = _darkModeEnabled

    fun setDarkModeEnabled(enabled: Boolean) {
        settings.darkModeEnabled = enabled
        _darkModeEnabled.value = enabled
    }

    // 0 = follow system, 1 = light, 2 = dark, 3 = AMOLED
    private val _themeMode = MutableStateFlow(settings.themeMode)
    val themeMode: StateFlow<Int> = _themeMode

    fun setThemeMode(mode: Int) {
        settings.themeMode = mode
        _themeMode.value = mode
    }

    private val _dynamicColorEnabled = MutableStateFlow(settings.dynamicColorEnabled)
    val dynamicColorEnabled: StateFlow<Boolean> = _dynamicColorEnabled

    fun setDynamicColorEnabled(enabled: Boolean) {
        settings.dynamicColorEnabled = enabled
        _dynamicColorEnabled.value = enabled
    }

    // 0 = Calm Premium, 1 = Material You Soft, 2 = Clean Pro
    private val _colorStyle = MutableStateFlow(settings.colorStyle)
    val colorStyle: StateFlow<Int> = _colorStyle

    fun setColorStyle(style: Int) {
        settings.colorStyle = style
        _colorStyle.value = style.coerceIn(0, 2)
    }

    // ── Music backup ───────────────────────────────────────────────────────
    private val _includeMusicBackup = MutableStateFlow(settings.includeMusicBackup)
    val includeMusicBackup: StateFlow<Boolean> = _includeMusicBackup

    fun setIncludeMusicBackup(enabled: Boolean) {
        settings.includeMusicBackup = enabled
        _includeMusicBackup.value = enabled
    }

    // When true, all music is backed up automatically (like Folders' "Full
    // Device Backup"). When false, only tracks the user has checked below are.
    private val _autoBackupMusicEnabled = MutableStateFlow(settings.autoBackupMusicEnabled)
    val autoBackupMusicEnabled: StateFlow<Boolean> = _autoBackupMusicEnabled

    fun setAutoBackupMusicEnabled(enabled: Boolean) {
        settings.autoBackupMusicEnabled = enabled
        _autoBackupMusicEnabled.value = enabled
    }

    // Folder-level music selection — mirrors watchedFolderUris/toggleFolder,
    // scoped to folders discovered from the device's audio library.
    private val _discoveredMusicFolders = MutableStateFlow<List<String>>(emptyList())
    val discoveredMusicFolders: StateFlow<List<String>> = _discoveredMusicFolders

    private val _watchedMusicFolders = MutableStateFlow(settings.watchedMusicFolders.toSet())
    val watchedMusicFolders: StateFlow<Set<String>> = _watchedMusicFolders

    fun discoverMusicFolders() {
        viewModelScope.launch(Dispatchers.IO) {
            _discoveredMusicFolders.value = fileSyncEngine.getAllAudioFoldersOnDevice()
        }
    }

    fun toggleMusicFolder(folder: String) {
        val current = settings.watchedMusicFolders.toMutableList()
        if (current.contains(folder)) current.remove(folder) else current.add(folder)
        settings.watchedMusicFolders = current
        _watchedMusicFolders.value = current.toSet()
    }

    private val _storageStats = MutableStateFlow<StorageStats>(StorageStats())
    val storageStats: StateFlow<StorageStats> = _storageStats

    data class StorageStats(
        val internalEncrypted: Int = 0,
        val internalPlain: Int = 0,
        val externalEncrypted: Int = 0,
        val externalPlain: Int = 0,
        val hasExternalStorage: Boolean = false
    )

    init {
        // H3: (re)schedule periodic sync + DB backup on every app start, so a
        // fresh install with auto-sync default-on actually syncs, and a
        // schedule lost to an app-data clear / OEM kill is recreated.
        ensureSchedules()
        // Dispatchers.Default: viewModelScope.launch defaults to Main.immediate, which
        // meant the forEach loop in updateStorageStats() ran on the UI thread on every
        // single history emission (once per uploaded file during a sync). For a large
        // history that's real main-thread work competing with scroll/frame rendering.
        // Only the final StateFlow assignment needs to happen at all, and StateFlow
        // updates are thread-safe, so this is safe to run off the main thread.
        viewModelScope.launch(Dispatchers.Default) {
            uploadHistory.collect { history ->
                val summary = dao.getStatsSummary()
                _stats.value = Stats(
                    uploaded  = summary.uploaded,
                    failed    = summary.failed,
                    tooLarge  = summary.tooLarge,
                    photos    = summary.photos,
                    videos    = summary.videos,
                    music     = summary.music,
                    totalSize = summary.totalSize
                )
                updateStorageStats(history)
            }
        }
        refreshFolders()
    }

    private fun updateStorageStats(history: List<UploadedFile>) {
        val hasExternal = Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED && 
                         !Environment.isExternalStorageEmulated()
        
        var iEnc = 0; var iPlain = 0; var eEnc = 0; var ePlain = 0
        
        history.forEach { file ->
            val isEncrypted = file.fileName.endsWith(".enc")
            // Very basic heuristic for internal vs external
            val isExternal = file.filePath.contains("/storage/emulated/0/") == false && 
                            file.filePath.contains("/storage/")
            
            if (isExternal) {
                if (isEncrypted) eEnc++ else ePlain++
            } else {
                if (isEncrypted) iEnc++ else iPlain++
            }
        }
        
        _storageStats.value = StorageStats(iEnc, iPlain, eEnc, ePlain, hasExternal)
    }

    fun refreshFolders() {
        discoverFolders()
    }

    private fun discoverFolders() {
        viewModelScope.launch(Dispatchers.IO) {
            val folders = fileSyncEngine.getAllFoldersOnDevice()
            _discoveredFolders.value = folders
            
            // Pre-fetch thumbnails for the discovered folders
            val thumbs = mutableMapOf<String, Uri?>()
            folders.forEach { folder ->
                thumbs[folder] = fileSyncEngine.getThumbnailForFolder(folder)
            }
            _folderThumbnails.value = thumbs
        }
    }

    fun toggleFolder(folder: String) {
        val current = settings.watchedFolderUris.toMutableList()
        if (current.contains(folder)) {
            current.remove(folder)
        } else {
            current.add(folder)
        }
        settings.watchedFolderUris = current
        _watchedFolderUris.value = current
    }

    fun setFullDeviceSync(enabled: Boolean) {
        settings.fullDeviceSyncEnabled = enabled
        _fullDeviceSyncEnabled.value = enabled
    }

    fun setEncryptionEnabled(enabled: Boolean) {
        settings.encryptionEnabled = enabled
        _encryptionEnabled.value = enabled
    }

    fun toggleMediaSelected(hash: String) {
        viewModelScope.launch(Dispatchers.IO) {
            if (selectedDao.isSelected(hash)) {
                selectedDao.delete(SelectedMedia(hash))
            } else {
                selectedDao.insert(SelectedMedia(hash))
            }
        }
    }

    fun retryFailedUploads() {
        viewModelScope.launch(Dispatchers.IO) {
            dao.retryFailedUploads()
            // FIX: syncNow() calls Toast.makeText(), which requires the main/UI
            //      thread (it needs a Looper). This whole block was running on
            //      Dispatchers.IO, so calling syncNow() straight from here threw
            //      "Can't toast on a thread that has not called Looper.prepare()"
            //      and crashed mid-sync — silently aborting every upload in that
            //      run (which is why retried files, and unrelated files queued
            //      in the same run, kept coming back "Failed").
            withContext(Dispatchers.Main) {
                syncNow()
            }
        }
    }

    suspend fun getThumbnailForFolder(folderName: String): Uri? {
        return fileSyncEngine.getThumbnailForFolder(folderName)
    }

    /**
     * C14: folder contents WITHOUT hashing. The grid renders immediately;
     * hashes (needed only for the selected/backup checkmarks) are filled in
     * afterwards by [hashFolderMedia]. Previously scanAllMedia hashed every
     * photo/video before the screen could show anything.
     * MediaFile.hash is "" until hashed.
     */
    suspend fun getMediaForFolderFast(folderName: String?): List<FileSyncEngine.MediaFile> =
        withContext(Dispatchers.IO) {
            val collections = listOf(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Images.Media.INTERNAL_CONTENT_URI,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Video.Media.INTERNAL_CONTENT_URI
            )
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q)
                    MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
            )
            val results = mutableListOf<FileSyncEngine.MediaFile>()
            val seen = mutableSetOf<Uri>()
            for (collection in collections) {
                try {
                    getApplication<Application>().contentResolver.query(
                        collection, projection, null, null,
                        "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                    )?.use { cursor ->
                        val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                        val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                        val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                        val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                        val modCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                        val folderCol = cursor.getColumnIndexOrThrow(
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q)
                                MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
                        )
                        while (cursor.moveToNext()) {
                            val uri = ContentUris.withAppendedId(collection, cursor.getLong(idCol))
                            if (!seen.add(uri)) continue
                            val rawFolder = cursor.getString(folderCol) ?: ""
                            var folder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                                rawFolder.trim('/')
                            } else {
                                rawFolder.substringBeforeLast('/').substringAfterLast('/')
                            }
                            if (folder.isBlank()) folder = "Root"
                            if (folderName != null && folder != folderName) continue
                            results += FileSyncEngine.MediaFile(
                                uri = uri,
                                displayName = cursor.getString(nameCol) ?: "unknown",
                                mimeType = cursor.getString(mimeCol) ?: "application/octet-stream",
                                sizeBytes = cursor.getLong(sizeCol),
                                dateModified = cursor.getLong(modCol),
                                hash = "",
                                folderName = folder
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.e("MainViewModel", "Folder scan failed for $collection", e)
                }
            }
            results.sortedByDescending { it.dateModified }
        }

    /**
     * Fill in hashes for a list from [getMediaForFolderFast] in the
     * background, reporting progress in batches. Cancellable: leaving the
     * screen cancels the caller's coroutine and stops the hashing.
     */
    suspend fun hashFolderMedia(
        media: List<FileSyncEngine.MediaFile>,
        onUpdate: (List<FileSyncEngine.MediaFile>) -> Unit
    ) {
        if (media.isEmpty()) return
        val working = media.toMutableList()
        withContext(Dispatchers.IO) {
            working.indices.forEach { i ->
                currentCoroutineContext().ensureActive()
                val item = working[i]
                if (item.hash.isEmpty()) {
                    val hash = try {
                        fileSyncEngine.getFileHash(item.uri, item.sizeBytes, item.dateModified)
                    } catch (e: Exception) { null }
                    if (!hash.isNullOrEmpty()) working[i] = item.copy(hash = hash)
                }
                if (i % 30 == 29 || i == working.lastIndex) {
                    val snapshot = working.toList()
                    withContext(Dispatchers.Main) { onUpdate(snapshot) }
                }
            }
        }
    }

    /** Toggle selection for a grid item, hashing it on demand if needed. */
    fun toggleMediaSelectedFor(media: FileSyncEngine.MediaFile) {
        if (media.hash.isNotEmpty()) {
            toggleMediaSelected(media.hash)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val hash = try {
                fileSyncEngine.getFileHash(media.uri, media.sizeBytes, media.dateModified)
            } catch (e: Exception) { null }
            if (hash.isNullOrEmpty()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(getApplication(), "Could not read that file to select it.", Toast.LENGTH_SHORT).show()
                }
            } else {
                toggleMediaSelected(hash)
            }
        }
    }

    /** H10: SAF custom folder, wired from the Folders screen picker. */
    fun addCustomFolder(uri: android.net.Uri) {
        val context = getApplication<android.app.Application>()
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            val current = settings.watchedFolderUris.toMutableList()
            val uriStr = uri.toString()
            if (current.contains(uriStr)) {
                Toast.makeText(context, "That folder is already added.", Toast.LENGTH_SHORT).show()
            } else {
                current.add(uriStr)
                settings.watchedFolderUris = current
                _watchedFolderUris.value = current
                Toast.makeText(
                    context,
                    "Custom folder added. It will be included in the next backup.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } catch (e: Exception) {
            Toast.makeText(context, "Failed to add folder: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    fun removeCustomFolder(uriStr: String) {
        val current = settings.watchedFolderUris.toMutableList()
        if (current.remove(uriStr)) {
            settings.watchedFolderUris = current
            _watchedFolderUris.value = current
            try {
                getApplication<Application>().contentResolver.releasePersistableUriPermission(
                    Uri.parse(uriStr),
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) { /* permission may already be gone */ }
        }
    }

    private val _validationResult = MutableStateFlow<ValidationResult?>(null)
    val validationResult: StateFlow<ValidationResult?> = _validationResult

    private val _isValidating = MutableStateFlow(false)
    val isValidating: StateFlow<Boolean> = _isValidating

    private val _isCloudSyncing = MutableStateFlow(false)
    val isCloudSyncing: StateFlow<Boolean> = _isCloudSyncing

    private val _syncPaused = MutableStateFlow(settings.syncPaused)
    val syncPaused: StateFlow<Boolean> = _syncPaused

    private val _restorePaused = MutableStateFlow(settings.restorePaused)
    val restorePaused: StateFlow<Boolean> = _restorePaused

    data class ValidationResult(val ok: Boolean, val message: String)

    fun clearValidationResult() {
        _validationResult.value = null
    }

    fun validateAndSaveCredentials(botToken: String, chatId: String) {
        viewModelScope.launch {
            _isValidating.value = true
            _validationResult.value = null
            val formattedChatId = telegramApi.formatChatId(chatId)
            val result = withContext(Dispatchers.IO) {
                try {
                    val username = telegramApi.getMe(botToken)
                    val chat = telegramApi.getChat(botToken, chatId)
                    val type = chat.optString("type", "")
                    val isForum = chat.optBoolean("is_forum", false)

                    // H13: a channel (or a private chat) cannot hold forum
                    // topics and is not a supported backup target. Fail here
                    // instead of silently "succeeding" into a broken setup.
                    // Note: the Bot API exposes no call in this app to read
                    // the bot's own admin rights, so Manage Topics / Pin /
                    // Delete rights are spelled out for manual checking;
                    // the test message below at least proves Post rights.
                    if (type == "channel" || type == "private") {
                        ValidationResult(
                            ok = false,
                            message = "This chat is a $type. Use a Telegram group with Topics enabled, " +
                                "and add the bot as admin with Post Messages, Manage Topics, " +
                                "Pin Messages and Delete Messages permissions."
                        )
                    } else {
                        telegramApi.sendTestMessage(botToken, chatId)
                        if (!isForum) {
                            ValidationResult(
                                ok = true,
                                message = "Connected as @$username, but Topics (Forum mode) is NOT enabled " +
                                    "in this group, so folders will not be organized and history backup " +
                                    "index pinning may fail. Enable Topics in group settings and make the bot " +
                                    "admin with Post Messages, Manage Topics, Pin Messages and Delete Messages."
                            )
                        } else {
                            ValidationResult(
                                ok = true,
                                message = "Connected as @$username. Topics enabled. Please also confirm the bot " +
                                    "is admin with Manage Topics, Pin Messages and Delete Messages " +
                                    "permissions — without Pin Messages the backup index cannot be pinned for restore."
                            )
                        }
                    }
                } catch (e: Exception) {
                    ValidationResult(ok = false, message = e.message ?: "Unknown error")
                }
            }
            if (result.ok) {
                val changed = settings.botToken != botToken || settings.chatId != formattedChatId
                settings.botToken = botToken
                settings.chatId = formattedChatId
                // C5: cached topic IDs / snapshot tracking belong to the old
                // bot+chat. Reusing them can upload into wrong topics or
                // index a message that belongs to the old group. The pinned
                // index itself is always re-read from Telegram, never cached.
                if (changed) settings.invalidateForCredentialChange()
                refreshSettingsState(notifyFields = true)
                // H3: first save (or a change) must arm the periodic jobs.
                ensureSchedules()
            }
            _validationResult.value = result
            _isValidating.value = false
        }
    }

    /** H3: arm both periodic jobs from current settings. Safe to call often. */
    fun ensureSchedules() {
        schedulePeriodicSync()
        scheduleDbBackup()
    }

    fun schedulePeriodicSync() {
        if (!settings.autoSyncEnabled || !settings.isConfigured()) {
            workManager.cancelUniqueWork(PERIODIC_SYNC_WORK)
            return
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()
        val request = PeriodicWorkRequestBuilder<SyncWorker>(
            settings.syncIntervalHours.coerceIn(1, 168).toLong(), TimeUnit.HOURS, 15L, TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .addTag("periodic")
            .addTag(TAG_SYNC)
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                androidx.work.WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()
        workManager.enqueueUniquePeriodicWork(PERIODIC_SYNC_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun scheduleDbBackup() {
        if (!settings.dbBackupEnabled || !settings.isConfigured()) {
            workManager.cancelUniqueWork(PERIODIC_DB_WORK)
            return
        }
        // H3: DB-backup periodic previously had NO constraints and uploaded
        // over mobile data even with Wi-Fi Only on.
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()
        val request = PeriodicWorkRequestBuilder<DatabaseBackupWorker>(
            settings.dbBackupIntervalHours.coerceIn(1, 168).toLong(), TimeUnit.HOURS, 15L, TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .addTag("periodic")
            .build()
        workManager.enqueueUniquePeriodicWork(PERIODIC_DB_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    // ── Shared mutating-work chain (C6) ───────────────────────────────────

    /** Blocking WorkManager query — call only off the main thread. */
    private fun unfinishedWork(name: String): List<WorkInfo> = try {
        workManager.getWorkInfosForUniqueWork(name).get().filter { !it.state.isFinished }
    } catch (e: Exception) {
        Log.w("MainViewModel", "Work query failed for $name", e)
        emptyList()
    }

    private fun mutatingBusy(): List<WorkInfo> = unfinishedWork(MUTATING_WORK)
    private fun periodicSyncRunning(): Boolean =
        unfinishedWork(PERIODIC_SYNC_WORK).any { it.state == WorkInfo.State.RUNNING }
    private fun anyPeriodicRunning(): Boolean =
        periodicSyncRunning() ||
            unfinishedWork(PERIODIC_DB_WORK).any { it.state == WorkInfo.State.RUNNING }

    private fun toast(message: String, long: Boolean = true) {
        Toast.makeText(getApplication(), message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    // ── App updates (GitHub Releases) ───────────────────────────────────
    // Auto check on app open (throttled to once per 12 hours, silent on
    // failure) + manual check in Settings > About. "Later" snoozes that
    // version for 24 hours; a newer version or a manual check always
    // shows the dialog again. The APK downloads in-app with progress and
    // is handed to the system installer — never installed silently.

    enum class UpdatePhase { AVAILABLE, DOWNLOADING, NEED_INSTALL_PERMISSION, ERROR }

    data class UpdateUiState(
        val info: AppUpdateManager.UpdateInfo,
        val phase: UpdatePhase = UpdatePhase.AVAILABLE,
        /** 0f..1f while downloading, -1f when size is unknown. */
        val progress: Float = -1f,
        val message: String? = null
    )

    private val updateManager = AppUpdateManager()
    private val _updateState = MutableStateFlow<UpdateUiState?>(null)
    val updateState: StateFlow<UpdateUiState?> = _updateState
    private val _isCheckingUpdate = MutableStateFlow(false)
    val isCheckingUpdate: StateFlow<Boolean> = _isCheckingUpdate
    private var updateDownloadJob: Job? = null

    /** Installed versionName from PackageManager (never hardcoded). */
    fun currentAppVersion(): String = try {
        getApplication<Application>().packageManager
            .getPackageInfo(getApplication<Application>().packageName, 0).versionName ?: ""
    } catch (e: Exception) { "" }

    private fun isOnline(): Boolean {
        val cm = getApplication<Application>()
            .getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Automatic check, called when the app comes to the foreground.
     * Runs at most once per 12 hours and only while online; failures
     * are silent (the user did not ask), and a snoozed version stays
     * quiet until its 24-hour snooze expires.
     */
    fun maybeAutoCheckForUpdate() {
        if (_updateState.value != null || _isCheckingUpdate.value) return
        if (!settings.termsAccepted) return
        val now = System.currentTimeMillis()
        if (now - settings.lastUpdateCheckMs < 12L * 60L * 60L * 1000L) return
        if (!isOnline()) return
        settings.lastUpdateCheckMs = now
        checkForUpdate(manual = false)
    }

    /** Manual check from Settings > About: always reports the result. */
    fun checkForUpdateManually() {
        if (_isCheckingUpdate.value) return
        if (_updateState.value?.phase == UpdatePhase.DOWNLOADING) return
        settings.lastUpdateCheckMs = System.currentTimeMillis()
        checkForUpdate(manual = true)
    }

    private fun checkForUpdate(manual: Boolean) {
        _isCheckingUpdate.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val latest = updateManager.fetchLatestRelease()
                val current = currentAppVersion()
                val isNewer = AppUpdateManager.compareVersions(latest.version, current) > 0
                withContext(Dispatchers.Main) {
                    when {
                        isNewer && (manual || !isUpdateSnoozed(latest.version)) ->
                            _updateState.value = UpdateUiState(latest)
                        isNewer -> Unit // snoozed: stay quiet on auto check
                        manual -> toast("You're on the latest version (v$current).", long = false)
                        else -> Unit
                    }
                }
            } catch (e: AppUpdateManager.UpdateException) {
                if (manual) withContext(Dispatchers.Main) { toast(e.message ?: "Update check failed.") }
            } catch (e: Exception) {
                Log.w("MainViewModel", "Update check failed", e)
                if (manual) withContext(Dispatchers.Main) {
                    toast("Update check failed. Check your internet connection.")
                }
            } finally {
                _isCheckingUpdate.value = false
            }
        }
    }

    private fun isUpdateSnoozed(version: String): Boolean =
        settings.updateSnoozedVersion == version &&
            System.currentTimeMillis() < settings.updateSnoozeUntilMs

    /** "Later": hide the dialog and snooze this version for 24 hours. */
    fun snoozeUpdate() {
        val state = _updateState.value ?: return
        if (state.phase == UpdatePhase.DOWNLOADING) return
        settings.updateSnoozedVersion = state.info.version
        settings.updateSnoozeUntilMs = System.currentTimeMillis() + 24L * 60L * 60L * 1000L
        _updateState.value = null
    }

    /** Close the dialog without snoozing (error / permission states). */
    fun dismissUpdate() {
        if (_updateState.value?.phase == UpdatePhase.DOWNLOADING) return
        _updateState.value = null
    }

    /**
     * "Update now": download the release APK in-app, then open the
     * system installer. If the release has no APK asset, open the
     * GitHub release page instead. If Android has not allowed this app
     * to install packages yet, switch to the permission phase so the
     * dialog can guide the user to the right settings screen.
     */
    fun startUpdateDownload() {
        val state = _updateState.value ?: return
        if (state.phase == UpdatePhase.DOWNLOADING) return
        val info = state.info
        if (info.apkUrl == null) {
            openUrl(info.htmlUrl)
            _updateState.value = null
            return
        }
        val app = getApplication<Application>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
            !app.packageManager.canRequestPackageInstalls()
        ) {
            _updateState.value = state.copy(phase = UpdatePhase.NEED_INSTALL_PERMISSION)
            return
        }
        _updateState.value = state.copy(phase = UpdatePhase.DOWNLOADING, progress = -1f, message = null)
        updateDownloadJob = viewModelScope.launch(Dispatchers.IO) {
            val dir = java.io.File(app.cacheDir, "updates")
            val safeName = (info.apkName ?: "TG-Media-Backup-${info.version}.apk")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
            val target = java.io.File(dir, safeName)
            try {
                // Drop stale downloads from older versions first.
                dir.listFiles()?.forEach { if (it != target) it.delete() }
                updateManager.downloadApk(info, target) { fraction ->
                    _updateState.value = _updateState.value?.copy(progress = fraction)
                }
                withContext(Dispatchers.Main) {
                    _updateState.value = null
                    launchInstaller(target)
                }
            } catch (e: AppUpdateManager.UpdateException) {
                withContext(Dispatchers.Main) {
                    val message = e.message ?: "Download failed."
                    if (message == "Download cancelled.") {
                        _updateState.value = UpdateUiState(info)
                    } else {
                        _updateState.value = UpdateUiState(info, UpdatePhase.ERROR, message = message)
                    }
                }
            } catch (e: Exception) {
                Log.w("MainViewModel", "Update download failed", e)
                target.delete()
                withContext(Dispatchers.Main) {
                    _updateState.value = UpdateUiState(
                        info, UpdatePhase.ERROR,
                        message = "Download failed. Check your internet connection and try again."
                    )
                }
            }
        }
    }

    fun cancelUpdateDownload() {
        updateManager.cancelDownload()
    }

    /** Opens Android's "Install unknown apps" screen for this app. */
    fun openInstallPermissionSettings() {
        val app = getApplication<Application>()
        try {
            val intent = android.content.Intent(
                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + app.packageName)
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
        } catch (e: Exception) {
            Log.w("MainViewModel", "Install permission settings unavailable", e)
            toast("Open Android Settings > Apps > TG × Media Backup > Install unknown apps, allow it, then tap Update now again.")
        }
    }

    /** After returning from the permission screen, retry if now allowed. */
    fun retryUpdateAfterPermission() {
        val state = _updateState.value ?: return
        if (state.phase != UpdatePhase.NEED_INSTALL_PERMISSION) return
        val app = getApplication<Application>()
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O ||
            app.packageManager.canRequestPackageInstalls()
        ) {
            _updateState.value = state.copy(phase = UpdatePhase.AVAILABLE)
            startUpdateDownload()
        }
    }

    fun openUpdateReleasePage() {
        val info = _updateState.value?.info ?: return
        openUrl(info.htmlUrl)
    }

    private fun openUrl(url: String) {
        try {
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            getApplication<Application>().startActivity(intent)
        } catch (e: Exception) {
            Log.w("MainViewModel", "No app can open $url", e)
            toast("No browser found to open the release page.")
        }
    }

    private fun launchInstaller(apk: java.io.File) {
        val app = getApplication<Application>()
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                app, app.packageName + ".fileprovider", apk
            )
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(intent)
        } catch (e: Exception) {
            Log.w("MainViewModel", "Could not launch installer", e)
            toast("Download finished, but the installer could not be opened. Download the APK from the GitHub release page instead.")
        }
    }

    private fun isOnUnmeteredNetwork(): Boolean {
        val cm = getApplication<Application>()
            .getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    fun syncNow() {
        if (!settings.isConfigured()) {
            toast("Add your bot token and chat ID in Settings first.")
            return
        }
        // H3: never fake a "Sync started" toast when Wi-Fi Only blocks it.
        if (settings.wifiOnly && !isOnUnmeteredNetwork()) {
            toast("Wi-Fi Only is on and no Wi-Fi (unmetered) connection is available. Sync was not started.")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val busy = mutatingBusy()
            when {
                busy.any { TAG_SYNC in it.tags } -> withContext(Dispatchers.Main) {
                    toast("A sync is already running or queued.")
                }
                busy.isNotEmpty() -> withContext(Dispatchers.Main) {
                    toast("Another backup task (restore or migration) is running. Start sync again when it finishes.")
                }
                periodicSyncRunning() -> withContext(Dispatchers.Main) {
                    toast("The scheduled auto-sync is already running.")
                }
                else -> {
                    settings.syncPaused = false
                    _syncPaused.value = false
                    val constraints = Constraints.Builder()
                        .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                        .build()
                    val request = OneTimeWorkRequestBuilder<SyncWorker>()
                        .setConstraints(constraints)
                        .addTag(TAG_SYNC)
                        .build()
                    // KEEP: a second sync request while one is in the chain is pointless.
                    workManager.enqueueUniqueWork(MUTATING_WORK, ExistingWorkPolicy.KEEP, request)
                    withContext(Dispatchers.Main) { toast("Sync started...", long = false) }
                }
            }
        }
    }

    // Holds the pending-restore file count while the confirmation dialog is
    // showing; null means no preview dialog is active. Set by
    // requestRestorePreview(), cleared by confirmRestoreFromPreview()/dismissRestorePreview().
    private val _restorePreviewCount = MutableStateFlow<Int?>(null)
    val restorePreviewCount: StateFlow<Int?> = _restorePreviewCount

    /** Counts files that would be downloaded and shows a confirmation dialog, without starting anything yet. */
    fun requestRestorePreview() {
        viewModelScope.launch(Dispatchers.IO) {
            val count = dao.getAllRecordsSync().count { it.telegramFileId.isNotEmpty() || it.isSplit }
            withContext(Dispatchers.Main) {
                if (count == 0) {
                    toast("No files found in database to download. Sync or Restore first.")
                } else {
                    _restorePreviewCount.value = count
                }
            }
        }
    }

    fun dismissRestorePreview() {
        _restorePreviewCount.value = null
    }

    /** Actually starts the restore after the user confirms the preview dialog. */
    fun confirmRestoreFromPreview() {
        _restorePreviewCount.value = null
        downloadAll()
    }

    /**
     * C7: download exactly [selectedHashes] (or every downloadable record
     * when null). Only those rows are marked pending — there is no global
     * reset, so unselected folders and unrelated records are untouched.
     * The hash list is also passed as input data so the worker can scope
     * itself to the same set.
     */
    fun downloadAll(selectedHashes: Set<String>? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            val all = dao.getAllRecordsSync().filter { it.telegramFileId.isNotEmpty() || it.isSplit }
            val records = if (selectedHashes == null) all else all.filter { it.hash in selectedHashes }
            if (records.isEmpty()) {
                withContext(Dispatchers.Main) {
                    toast("No files found in database to download. Sync or Restore first.")
                }
                return@launch
            }
            val busy = mutatingBusy()
            if (busy.any { TAG_DOWNLOAD in it.tags }) {
                withContext(Dispatchers.Main) { toast("A restore is already running or queued.") }
                return@launch
            }
            records.forEach { record ->
                if (record.isDownloaded) dao.insert(record.copy(isDownloaded = false))
            }
            settings.restorePaused = false
            _restorePaused.value = false
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val requestBuilder = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setConstraints(constraints)
                .addTag(TAG_DOWNLOAD)
            // WorkManager Data is capped at 10 KB, so only pass the hash
            // list when it fits (~100 hashes). The pending-row marking
            // above is the primary scoping mechanism either way.
            if (records.size <= 100) {
                requestBuilder.setInputData(
                    workDataOf(KEY_DOWNLOAD_HASHES to records.map { it.hash }.toTypedArray())
                )
            }
            val request = requestBuilder.build()
            // APPEND_OR_REPLACE: queue behind a running sync/migration
            // instead of overlapping it or cancelling it.
            workManager.enqueueUniqueWork(MUTATING_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            withContext(Dispatchers.Main) {
                if (busy.isNotEmpty() || anyPeriodicRunning()) {
                    toast("Restore queued — it will start after the current backup task finishes.")
                } else {
                    toast("Starting download of ${records.size} items...", long = false)
                }
            }
        }
    }

    /** Honest pause: the running worker waits between files; nothing is cancelled. */
    fun setSyncPaused(paused: Boolean) {
        settings.syncPaused = paused
        _syncPaused.value = paused
    }

    fun toggleSyncPause() = setSyncPaused(!settings.syncPaused)

    fun setRestorePaused(paused: Boolean) {
        settings.restorePaused = paused
        _restorePaused.value = paused
    }

    fun toggleRestorePause() = setRestorePaused(!settings.restorePaused)

    /**
     * H11: Stop really cancels the sync work (previously "Stop Sync" only
     * toggled pause). Only sync-tagged work is cancelled — a queued restore
     * or migration in the shared chain is left alone. A running periodic
     * sync is cancelled and immediately rescheduled for its next interval.
     */
    fun stopSync() {
        viewModelScope.launch(Dispatchers.IO) {
            var cancelled = false
            mutatingBusy().filter { TAG_SYNC in it.tags }.forEach {
                workManager.cancelWorkById(it.id)
                cancelled = true
            }
            if (periodicSyncRunning()) {
                workManager.cancelUniqueWork(PERIODIC_SYNC_WORK)
                schedulePeriodicSync()
                cancelled = true
            }
            settings.syncPaused = false
            _syncPaused.value = false
            withContext(Dispatchers.Main) {
                toast(if (cancelled) "Sync stopped." else "No sync was running.", long = false)
            }
        }
    }

    /** Cancel only the restore download in the shared chain. */
    fun cancelDownload() {
        viewModelScope.launch(Dispatchers.IO) {
            var cancelled = false
            mutatingBusy().filter { TAG_DOWNLOAD in it.tags }.forEach {
                workManager.cancelWorkById(it.id)
                cancelled = true
            }
            settings.restorePaused = false
            _restorePaused.value = false
            withContext(Dispatchers.Main) {
                toast(if (cancelled) "Restore cancelled." else "No restore was running.", long = false)
            }
        }
    }

    /** Legacy name kept for callers; now honestly cancels (see [cancelDownload]). */
    fun pauseDownload() = cancelDownload()

    private val mutatingWorkInfo = workManager.getWorkInfosForUniqueWorkFlow(MUTATING_WORK)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val periodicSyncWorkInfo = workManager.getWorkInfosForUniqueWorkFlow(PERIODIC_SYNC_WORK)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val periodicDbWorkInfo = workManager.getWorkInfosForUniqueWorkFlow(PERIODIC_DB_WORK)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Manual + periodic sync together, so the dashboard never offers
     *  "Start Sync" while the scheduled sync is already running (H24). */
    val syncWorkInfo: StateFlow<List<WorkInfo>> =
        combine(mutatingWorkInfo, periodicSyncWorkInfo) { mutating, periodic ->
            mutating.filter { TAG_SYNC in it.tags } + periodic
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val downloadWorkInfo: StateFlow<List<WorkInfo>> = mutatingWorkInfo
        .map { infos -> infos.filter { TAG_DOWNLOAD in it.tags } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** True while any mutating/periodic backup task is unfinished. */
    val isBackupBusy: StateFlow<Boolean> =
        combine(mutatingWorkInfo, periodicSyncWorkInfo, periodicDbWorkInfo) { m, p, d ->
            (m + p + d).any { !it.state.isFinished && it.state != WorkInfo.State.ENQUEUED } ||
                m.any { !it.state.isFinished }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** 0-100, or null while indeterminate/idle. Read from SyncWorker.setProgress(). */
    val syncProgressPercent: StateFlow<Int?> = syncWorkInfo
        .map { infos ->
            val active = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                ?: infos.firstOrNull { !it.state.isFinished && "periodic" !in it.tags }
                ?: return@map null
            val current = active.progress.getInt(SyncWorker.KEY_PROGRESS_CURRENT, 0)
            val total = active.progress.getInt(SyncWorker.KEY_PROGRESS_TOTAL, 0)
            if (total <= 0) null else ((current * 100) / total).coerceIn(0, 100)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Snapshot of the current sync pass, read straight from SyncWorker's live
     * WorkManager progress: how many files are queued to upload this run
     * ("total" the worker discovered after scanning) and how many of those it
     * has gotten through so far. Both are null while idle — the "uploading"
     * phase is when these numbers are meaningful, since during "scanning" the
     * worker hasn't finished counting pending files yet.
     *
     * This exists so the dashboard's headline stat (CloudStatsCard) can show
     * a total that includes files still queued, not just what's already in
     * the database — otherwise "uploaded" and "total" both only count
     * already-finished uploads and the ring reads 100% the entire time a
     * sync is running.
     */
    data class SyncQueueSnapshot(val current: Int, val total: Int)

    val syncQueueSnapshot: StateFlow<SyncQueueSnapshot?> = syncWorkInfo
        .map { infos ->
            val active = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                ?: infos.firstOrNull { !it.state.isFinished && "periodic" !in it.tags }
                ?: return@map null
            val phase = active.progress.getString(SyncWorker.KEY_PROGRESS_PHASE)
            if (phase != "uploading") return@map null
            val current = active.progress.getInt(SyncWorker.KEY_PROGRESS_CURRENT, 0)
            val total = active.progress.getInt(SyncWorker.KEY_PROGRESS_TOTAL, 0)
            if (total <= 0) null else SyncQueueSnapshot(current, total)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 0-100, or null while indeterminate/idle. Read from DownloadWorker.setProgress(). */
    val downloadProgressPercent: StateFlow<Int?> = downloadWorkInfo
        .map { infos ->
            val active = infos.firstOrNull { !it.state.isFinished } ?: return@map null
            val current = active.progress.getInt(DownloadWorker.KEY_PROGRESS_CURRENT, 0)
            val total = active.progress.getInt(DownloadWorker.KEY_PROGRESS_TOTAL, 0)
            if (total <= 0) null else ((current * 100) / total).coerceIn(0, 100)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun resetDatabase() {
        viewModelScope.launch(Dispatchers.IO) {
            if (mutatingBusy().isNotEmpty() || anyPeriodicRunning()) {
                withContext(Dispatchers.Main) {
                    toast("Stop the running backup task before resetting the database.")
                }
                return@launch
            }
            // Clear split-part rows too, or orphaned chunks outlive history.
            dao.getAllRecordsSync().forEach { filePartDao.deletePartsForHash(it.hash) }
            dao.deleteAll()
            settings.resetSnapshotTracking()
            withContext(Dispatchers.Main) { toast("Upload database reset.", long = false) }
        }
    }

    /**
     * History action for legacy 20-50 MB non-split records: those uploads
     * exceed the Bot API download ceiling, so the app cannot restore them.
     * Marking the record pending makes the next sync re-upload the local
     * file (in split parts, when split-upload is on), after which it is
     * restorable. The old Telegram message is left in the group.
     */
    fun markForReupload(record: UploadedFile) {
        viewModelScope.launch(Dispatchers.IO) {
            val localExists = when {
                record.filePath.isBlank() -> false
                record.filePath.startsWith("content://") -> try {
                    getApplication<Application>().contentResolver
                        .openInputStream(Uri.parse(record.filePath))?.use { true } ?: false
                } catch (e: Exception) { false }
                else -> java.io.File(record.filePath).exists()
            }
            if (!localExists) {
                withContext(Dispatchers.Main) {
                    toast("The original file is no longer on this device, so it cannot be re-uploaded. " +
                        "It can still be downloaded manually from the Telegram group.")
                }
                return@launch
            }
            filePartDao.deletePartsForHash(record.hash)
            dao.insert(
                record.copy(
                    status = "pending",
                    telegramMessageId = 0,
                    telegramFileId = "",
                    isSplit = false,
                    isDownloaded = true
                )
            )
            withContext(Dispatchers.Main) {
                toast(
                    if (settings.splitUploadEnabled)
                        "Marked for re-backup. The next sync will re-upload it in restorable parts."
                    else
                        "Marked for re-backup, but Split-Upload is OFF in Settings — turn it on " +
                            "or the re-upload will again be unrestorable in the app."
                )
            }
        }
    }

    // ── Backup & Restore ───────────────────────────────────────────────────

    /**
     * H6: local export now includes split flags + part maps (same keys as
     * the cloud snapshot), so split files survive an export/import round
     * trip. NOTE: this file contains the bot token, chat ID and encryption
     * key in plain text by design — the UI warns about that.
     */
    fun exportBackup(onResult: (String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = try {
                val records = dao.getAllRecordsSync()
                val json = JSONObject()
                val array = JSONArray()
                records.forEach { record ->
                    val obj = JSONObject()
                    obj.put("h", record.hash); obj.put("s", record.status); obj.put("fid", record.telegramFileId)
                    obj.put("mid", record.telegramMessageId); obj.put("sz", record.fileSize); obj.put("mt", record.mimeType)
                    obj.put("name", record.fileName); obj.put("fold", record.folderName)
                    obj.put("split", record.isSplit)
                    if (record.isSplit) {
                        val partsArr = JSONArray()
                        filePartDao.getPartsForHash(record.hash).forEach { part ->
                            val po = JSONObject()
                            po.put("pi", part.partIndex); po.put("tp", part.totalParts)
                            po.put("mid", part.telegramMessageId); po.put("fid", part.telegramFileId)
                            po.put("ps", part.partSize)
                            partsArr.put(po)
                        }
                        obj.put("parts", partsArr)
                    }
                    array.put(obj)
                }
                json.put("version", 2)
                json.put("history", array)
                json.put("bot", settings.botToken)
                json.put("chat", settings.chatId)
                json.put("key", settings.getEncryptionKey())
                if (settings.deviceName.isNotEmpty()) json.put("device", settings.deviceName)
                json.toString()
            } catch (e: Exception) {
                Log.e("MainViewModel", "Export failed", e)
                null
            }
            withContext(Dispatchers.Main) { onResult(result) }
        }
    }

    /** H18: write the export off the main thread. */
    fun exportBackupToUri(uri: Uri, onResult: (Boolean) -> Unit) {
        exportBackup { data ->
            if (data == null) {
                onResult(false)
                return@exportBackup
            }
            viewModelScope.launch(Dispatchers.IO) {
                val ok = try {
                    getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(data.toByteArray(Charsets.UTF_8))
                    } != null
                } catch (e: Exception) {
                    Log.e("MainViewModel", "Export write failed", e)
                    false
                }
                withContext(Dispatchers.Main) { onResult(ok) }
            }
        }
    }

    /** What a parsed local-backup import would change — shown before applying (H7). */
    data class ImportPreview(
        val recordCount: Int,
        val splitCount: Int,
        val splitWithoutParts: Int,
        val changesBot: Boolean,
        val changesChat: Boolean,
        val changesKey: Boolean,
        val deviceName: String?
    ) {
        val changesCredentials: Boolean get() = changesBot || changesChat || changesKey
    }

    private class PendingImport(
        val records: List<Pair<UploadedFile, List<FilePart>>>,
        val botToken: String?,
        val chatId: String?,
        val encryptionKey: String?,
        val deviceName: String?
    )

    private var pendingImport: PendingImport? = null

    /**
     * H6/H7/H18: read + FULLY validate an import file off the main thread
     * before anything is overwritten. Nothing is applied until
     * [confirmImport]; a crafted file can no longer silently redirect the
     * app to another bot/chat. No temp copy is kept (H8).
     */
    fun previewImportFromUri(uri: Uri, onResult: (ImportPreview?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val preview = try {
                val text = getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                    input.bufferedReader(Charsets.UTF_8).readText()
                } ?: throw Exception("Could not open that file.")
                parseImport(text)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Import preview failed", e)
                pendingImport = null
                withContext(Dispatchers.Main) {
                    toast("Import failed: ${e.message ?: "invalid backup file"}")
                }
                null
            }
            withContext(Dispatchers.Main) { onResult(preview) }
        }
    }

    /** Parse + validate; throws with a readable message on any problem. */
    private fun parseImport(jsonStr: String): ImportPreview {
        val json = JSONObject(jsonStr)
        val array = json.optJSONArray("history")
            ?: throw Exception("This file has no backup history in it.")

        // Validate every record (and its parts) before touching settings/DB.
        val records = mutableListOf<Pair<UploadedFile, List<FilePart>>>()
        var splitWithoutParts = 0
        for (i in 0 until array.length()) {
            val (record, parts) = parseBackupEntry(array.getJSONObject(i))
            if (record.isSplit && parts.isEmpty()) splitWithoutParts++
            records += record to parts
        }

        val bot = json.optString("bot", "").trim().ifBlank { null }
        if (bot != null && !bot.contains(':')) throw Exception("The bot token in this file looks invalid.")
        val chat = json.optString("chat", "").trim().ifBlank { null }
        if (chat != null && chat.removePrefix("-").any { !it.isDigit() }) {
            throw Exception("The chat ID in this file looks invalid.")
        }
        val key = json.optString("key", "").trim().ifBlank { null }
        if (key != null && (key.length < 32 || key.any { it.isWhitespace() })) {
            throw Exception("The encryption key in this file looks invalid.")
        }
        val device = json.optString("device", "").trim().ifBlank { null }

        pendingImport = PendingImport(records, bot, chat, key, device)
        return ImportPreview(
            recordCount = records.size,
            splitCount = records.count { it.first.isSplit },
            splitWithoutParts = splitWithoutParts,
            changesBot = bot != null && bot != settings.botToken,
            changesChat = chat != null && telegramApi.formatChatId(chat) != settings.chatId,
            changesKey = key != null && key != settings.getEncryptionKey(),
            deviceName = device
        )
    }

    fun cancelImport() {
        pendingImport = null
    }

    /** Apply a previewed import. Existing local records are never overwritten. */
    fun confirmImport(onResult: (Boolean) -> Unit) {
        val pending = pendingImport
        pendingImport = null
        if (pending == null) {
            onResult(false)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val ok = try {
                val existing = dao.getAllRecordsSync().map { it.hash }.toSet()
                var added = 0
                pending.records.forEach { (record, parts) ->
                    if (record.hash !in existing) {
                        dao.insert(record.copy(isDownloaded = true))
                        added++
                    }
                    if (parts.isNotEmpty() && filePartDao.countPartsForHash(record.hash) == 0) {
                        filePartDao.insertAll(parts)
                    }
                }

                var credentialsChanged = false
                pending.botToken?.let {
                    if (it != settings.botToken) { settings.botToken = it; credentialsChanged = true }
                }
                pending.chatId?.let {
                    val formatted = telegramApi.formatChatId(it)
                    if (formatted != settings.chatId) { settings.chatId = formatted; credentialsChanged = true }
                }
                pending.encryptionKey?.let {
                    if (it != settings.getEncryptionKey()) settings.setEncryptionKey(it)
                }
                pending.deviceName?.let {
                    if (SettingsManager.sanitizeDeviceName(it) != settings.deviceName) {
                        settings.deviceName = it
                        credentialsChanged = true
                    }
                }
                // C5: topic/snapshot caches belong to the previous identity.
                if (credentialsChanged) settings.invalidateForCredentialChange()
                refreshSettingsState(notifyFields = true)
                ensureSchedules()
                withContext(Dispatchers.Main) {
                    toast("Import complete: $added new record(s) added, " +
                        "${pending.records.size - added} already present.")
                }
                true
            } catch (e: Exception) {
                Log.e("MainViewModel", "Import failed", e)
                withContext(Dispatchers.Main) { toast("Import failed: ${e.message}") }
                false
            }
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    // ── Cloud Sync ────────────────────────────────────────────────────────

    private val _cloudFolders = MutableStateFlow<Map<String, Int>?>(null)
    val cloudFolders: StateFlow<Map<String, Int>?> = _cloudFolders
    
    private var pendingCloudRecords: List<UploadedFile> = emptyList()
    // hash -> chunk list, for any pending record where "split" was true in the
    // backup JSON. Populated alongside pendingCloudRecords in restoreFromCloud()
    // and written to file_parts only for the folders the user actually selects.
    private var pendingCloudParts: Map<String, List<FilePart>> = emptyMap()

    // ── Cross-device media restore (3.2.6) ────────────────────────────────
    // Explicit "Restore from Other Device": the pinned index lists the
    // other phones, the user picks one and its folders, and ONLY the media
    // files download. The other device's history is never inserted or
    // merged, no legacy key is imported from its snapshot, and this
    // device's own index entry/history stay untouched. Full takeover of
    // another phone's backup is done by setting the same Device name and
    // using the normal own-restore paths instead.

    /** Other devices from the pinned index; null = picker hidden. */
    private val _otherDevices =
        MutableStateFlow<List<DbBackupManager.IndexEntry>?>(null)
    val otherDevices: StateFlow<List<DbBackupManager.IndexEntry>?> = _otherDevices

    data class OtherDeviceFolders(
        val device: String,
        val folderCounts: Map<String, Int>
    )

    /** Folder picker for the chosen other device; null = hidden. */
    private val _otherDeviceFolders = MutableStateFlow<OtherDeviceFolders?>(null)
    val otherDeviceFolders: StateFlow<OtherDeviceFolders?> = _otherDeviceFolders

    @Volatile private var otherRestoreBusy = false
    private var pendingOtherDevice: String = ""
    private var pendingOtherRecords: List<UploadedFile> = emptyList()
    private var pendingOtherParts: Map<String, List<FilePart>> = emptyMap()

    /** Parses a single history entry from the DB-backup JSON into an UploadedFile
     *  plus (if it was a split upload) its list of FilePart chunks. The "split"
     *  and "parts" fields are written by [DbBackupManager.buildBackupJson] —
     *  see that function for the exact key names used below.
     */
    private fun parseBackupEntry(obj: JSONObject): Pair<UploadedFile, List<FilePart>> {
        val hash = obj.getString("h")
        require(hash.isNotBlank()) { "A backup record has an empty file hash." }
        val status = obj.getString("s")
        require(status in setOf("success", "failed", "too_large", "pending")) {
            "A backup record has an unknown status: $status"
        }
        require(obj.optLong("sz", 0) >= 0) { "A backup record has a negative file size." }
        val isSplit = obj.optBoolean("split", false)
        val record = UploadedFile(
            hash = hash,
            filePath = "",
            fileName = obj.optString("name", "Imported"),
            fileSize = obj.optLong("sz", 0),
            uploadDate = System.currentTimeMillis(),
            telegramMessageId = obj.optLong("mid", 0),
            telegramFileId = obj.optString("fid", ""),
            status = status,
            mimeType = obj.optString("mt", ""),
            folderName = obj.optString("fold", "Root"),
            dateModified = 0,
            isDownloaded = true, // caller overrides per-selection
            isSplit = isSplit
        )
        val parts = if (isSplit) {
            val partsArr = obj.optJSONArray("parts") ?: JSONArray()
            (0 until partsArr.length()).map { i ->
                val po = partsArr.getJSONObject(i)
                FilePart(
                    hash = hash,
                    partIndex = po.getInt("pi"),
                    totalParts = po.getInt("tp"),
                    telegramMessageId = po.getLong("mid"),
                    telegramFileId = po.getString("fid"),
                    partSize = po.optLong("ps", 0)
                )
            }
        } else emptyList()
        if (parts.isNotEmpty()) {
            val total = parts.first().totalParts
            require(total > 0 && parts.all { it.totalParts == total }) {
                "Split parts for ${record.fileName} disagree on the part count."
            }
            require(parts.map { it.partIndex }.toSet() == (0 until total).toSet()) {
                "Split parts for ${record.fileName} are incomplete or duplicated."
            }
            require(parts.all { it.telegramFileId.isNotBlank() }) {
                "A split part for ${record.fileName} has no Telegram file ID."
            }
        }
        return record to parts
    }

    fun restoreFromCloud(onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            if (mutatingBusy().isNotEmpty() || anyPeriodicRunning()) {
                withContext(Dispatchers.Main) {
                    toast("A backup task is running. Try restore again when it finishes.")
                    onResult(false)
                }
                return@launch
            }
            _isCloudSyncing.value = true
            try {
                // Discovery via the pinned backup index (legacy pinned
                // snapshot still works). Multi-device: never pull another
                // phone's snapshot.
                val discovered = DbBackupManager.discoverOwnSnapshot(
                    telegramApi, settings.botToken, settings.chatId, settings
                )
                val bytes = discovered.bytes
                val json = JSONObject(DbBackupManager.decodeDownloaded(bytes, settings))
                DbBackupManager.assertBackupBelongsToThisDevice(json, settings)
                val array = json.getJSONArray("history")

                val records = mutableListOf<UploadedFile>()
                val partsMap = mutableMapOf<String, List<FilePart>>()
                val folderCounts = mutableMapOf<String, Int>()

                // Parse/validate everything before applying anything.
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val (record, parts) = parseBackupEntry(obj)
                    records.add(record)
                    if (parts.isNotEmpty()) partsMap[record.hash] = parts
                    folderCounts[record.folderName] = (folderCounts[record.folderName] ?: 0) + 1
                }

                // Legacy snapshots could carry a key; only accept a
                // plausible one, and only after the parse succeeded.
                json.optString("key", "").trim().let { key ->
                    if (key.length >= 32 && key.none { it.isWhitespace() }) {
                        settings.setEncryptionKey(key)
                    }
                }

                pendingCloudRecords = records
                pendingCloudParts = partsMap
                _cloudFolders.value = folderCounts
                _isCloudSyncing.value = false
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    _isCloudSyncing.value = false
                    toast("Restore failed: ${e.message}")
                    onResult(false)
                }
            }
        }
    }

    // One-tap DB-only restore: pulls this device's snapshot (via the pinned
    // backup index, or a legacy pinned snapshot) from Telegram and
    // repopulates the local Room DB directly — no folder-select dialog, and no
    // media is downloaded. Existing records are skipped by hash so this is safe
    // to run repeatedly, and it will not overwrite locally newer entries.
    fun restoreDbFromLastPin(onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            if (mutatingBusy().isNotEmpty() || anyPeriodicRunning()) {
                withContext(Dispatchers.Main) {
                    toast("A backup task is running. Try restore again when it finishes.")
                    onResult(false)
                }
                return@launch
            }
            _isCloudSyncing.value = true
            try {
                val discovered = DbBackupManager.discoverOwnSnapshot(
                    telegramApi, settings.botToken, settings.chatId, settings
                )
                val bytes = discovered.bytes
                val json = JSONObject(DbBackupManager.decodeDownloaded(bytes, settings))
                DbBackupManager.assertBackupBelongsToThisDevice(json, settings)
                val array = json.getJSONArray("history")

                // H14: parse/validate the whole snapshot first — a malformed
                // entry must not leave a half-applied restore behind.
                val parsed = (0 until array.length()).map { parseBackupEntry(array.getJSONObject(it)) }

                json.optString("key", "").trim().let { key ->
                    if (key.length >= 32 && key.none { it.isWhitespace() }) {
                        settings.setEncryptionKey(key)
                    }
                }

                val existing = dao.getAllRecordsSync().map { it.hash }.toSet()
                var restoredCount = 0
                parsed.forEach { (record, parts) ->
                    // Skip anything already present locally so we never clobber
                    // newer local state with an older cloud snapshot.
                    if (record.hash in existing) return@forEach
                    dao.insert(record) // isDownloaded = true — DB-only restore; media downloads on request
                    if (parts.isNotEmpty()) filePartDao.insertAll(parts)
                    restoredCount++
                }

                withContext(Dispatchers.Main) {
                    _isCloudSyncing.value = false
                    toast("DB restored: $restoredCount record(s) added from cloud backup.")
                    onResult(true)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    _isCloudSyncing.value = false
                    toast("DB restore failed: ${e.message}")
                    onResult(false)
                }
            }
        }
    }

    /**
     * C7/H14: only the selected folders are marked for download; there is
     * no global download reset. Split parts are persisted for EVERY record
     * (selected or not) so unselected split files stay restorable later,
     * and existing local rows are never overwritten by the snapshot.
     */
    fun confirmCloudRestore(selectedFolders: Set<String>) {
        val records = pendingCloudRecords
        val partsMap = pendingCloudParts
        _cloudFolders.value = null
        pendingCloudRecords = emptyList()
        pendingCloudParts = emptyMap()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val existingByHash = dao.getAllRecordsSync().associateBy { it.hash }
                val toDownload = mutableSetOf<String>()
                records.forEach { record ->
                    val shouldDownload = record.folderName in selectedFolders
                    val existing = existingByHash[record.hash]
                    when {
                        existing == null ->
                            dao.insert(record.copy(isDownloaded = !shouldDownload))
                        shouldDownload && existing.isDownloaded ->
                            // Preserve the newer local row; only flip its
                            // download flag so the worker picks it up.
                            dao.insert(existing.copy(isDownloaded = false))
                        else -> Unit // leave local state exactly as it is
                    }
                    // Parts always persist, selected or not.
                    val parts = partsMap[record.hash].orEmpty()
                    if (parts.isNotEmpty() && filePartDao.countPartsForHash(record.hash) == 0) {
                        filePartDao.insertAll(parts)
                    }
                    if (shouldDownload) toDownload += record.hash
                }
                if (toDownload.isNotEmpty()) {
                    withContext(Dispatchers.Main) { downloadAll(toDownload) }
                } else {
                    withContext(Dispatchers.Main) {
                        toast("History saved. No folders were selected for download.", long = false)
                    }
                }
            } catch (e: Exception) {
                Log.e("MainViewModel", "Cloud restore failed", e)
                withContext(Dispatchers.Main) {
                    toast("Restore failed: ${e.message}")
                }
            }
        }
    }

    fun cancelCloudRestore() {
        _cloudFolders.value = null
        pendingCloudRecords = emptyList()
        pendingCloudParts = emptyMap()
    }

    /** Step 1: read the pinned index and list the other devices. */
    fun browseOtherDevices() {
        if (_isCloudSyncing.value || otherRestoreBusy) return
        if (!settings.isConfigured()) {
            toast("Add your bot token and chat ID in Settings first.")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            if (mutatingBusy().isNotEmpty() || anyPeriodicRunning()) {
                withContext(Dispatchers.Main) {
                    toast("A backup task is running. Try again when it finishes.")
                }
                return@launch
            }
            _isCloudSyncing.value = true
            try {
                val others = DbBackupManager.listOtherDeviceEntries(
                    telegramApi, settings.botToken, settings.chatId, settings
                )
                _otherDevices.value = others
                _isCloudSyncing.value = false
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    _isCloudSyncing.value = false
                    toast("Could not list other devices: ${e.message}")
                }
            }
        }
    }

    /**
     * Step 2: fetch the picked device's snapshot (only now, not for every
     * device upfront) and show its folders with restorable-file counts.
     * The snapshot is decoded with THIS phone's current key; a wrong or
     * missing key fails here with a clear message and nothing is applied.
     */
    fun selectOtherDevice(entry: DbBackupManager.IndexEntry) {
        if (_isCloudSyncing.value || otherRestoreBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            if (mutatingBusy().isNotEmpty() || anyPeriodicRunning()) {
                withContext(Dispatchers.Main) {
                    toast("A backup task is running. Try again when it finishes.")
                }
                return@launch
            }
            _isCloudSyncing.value = true
            try {
                val discovered = DbBackupManager.fetchSnapshotForEntry(
                    telegramApi, settings.botToken, settings.chatId, entry
                )
                val json = JSONObject(DbBackupManager.decodeDownloaded(discovered.bytes, settings))
                // The snapshot must really belong to the picked device; a
                // hand-edited index must not mislabel another phone's files.
                val snapshotDevice = SettingsManager.sanitizeDeviceName(
                    json.optString("device", "")
                )
                require(snapshotDevice.equals(entry.device, ignoreCase = true)) {
                    "The backup index entry for \"${entry.device.ifEmpty { "Unnamed device" }}\" " +
                        "points at a snapshot tagged \"${snapshotDevice.ifEmpty { "unnamed" }}\", " +
                        "so it will not be used. Push a fresh backup from that phone " +
                        "to repair the index."
                }
                // Deliberately NO legacy "key" import and NO history merge
                // on this path — media files only.
                val parsed = DbBackupManager.parseHistoryEntries(json)
                val seen = mutableSetOf<String>()
                val records = mutableListOf<UploadedFile>()
                val partsMap = mutableMapOf<String, List<FilePart>>()
                val folderCounts = mutableMapOf<String, Int>()
                parsed.forEach { (record, parts) ->
                    // Only files that can actually be downloaded count.
                    val restorable = record.status == "success" &&
                        if (record.isSplit) parts.isNotEmpty()
                        else record.telegramFileId.isNotBlank()
                    if (!restorable || !seen.add(record.hash)) return@forEach
                    records.add(record)
                    if (parts.isNotEmpty()) partsMap[record.hash] = parts
                    folderCounts[record.folderName] =
                        (folderCounts[record.folderName] ?: 0) + 1
                }
                if (records.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        _isCloudSyncing.value = false
                        toast(
                            "No restorable files in the backup of " +
                                "\"${entry.device.ifEmpty { "Unnamed device" }}\"."
                        )
                    }
                    return@launch
                }
                pendingOtherDevice = entry.device
                pendingOtherRecords = records
                pendingOtherParts = partsMap
                _otherDeviceFolders.value = OtherDeviceFolders(entry.device, folderCounts)
                _isCloudSyncing.value = false
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    _isCloudSyncing.value = false
                    toast("Could not read that device's backup: ${e.message}")
                }
            }
        }
    }

    /**
     * Step 3: queue the selected folders' media for download. The job is
     * handed to DownloadWorker as an app-private file (never as Room
     * history rows), so process death mid-download resumes from the job
     * file and already-restored files are skipped by hash.
     */
    fun confirmOtherDeviceRestore(selectedFolders: Set<String>) {
        if (otherRestoreBusy) return
        val device = pendingOtherDevice
        val selected = pendingOtherRecords.filter { it.folderName in selectedFolders }
        if (selected.isEmpty()) {
            toast("No folders were selected for download.", long = false)
            return
        }
        val partsSubset = pendingOtherParts.filterKeys { hash ->
            selected.any { it.hash == hash }
        }
        otherRestoreBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (mutatingBusy().isNotEmpty() || anyPeriodicRunning()) {
                    withContext(Dispatchers.Main) {
                        toast("A backup task is running. Try again when it finishes.")
                    }
                    return@launch
                }
                val jobJson = DbBackupManager.buildBackupJson(selected, partsSubset, device)
                val dir = getApplication<Application>().filesDir
                val tmp = java.io.File(dir, DownloadWorker.JOB_FILE_NAME + ".tmp")
                val job = java.io.File(dir, DownloadWorker.JOB_FILE_NAME)
                tmp.writeText(jobJson, Charsets.UTF_8)
                if (job.exists()) job.delete()
                check(tmp.renameTo(job)) { "Could not save the restore job." }

                settings.restorePaused = false
                _restorePaused.value = false
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(
                        if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
                    )
                    .build()
                val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                    .setConstraints(constraints)
                    .addTag(TAG_DOWNLOAD)
                    .setInputData(
                        workDataOf(DownloadWorker.KEY_CROSS_DEVICE_JOB to true)
                    )
                    .build()
                workManager.enqueueUniqueWork(
                    MUTATING_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request
                )
                clearOtherDevicePending()
                val encryptedCount = selected.count { it.fileName.endsWith(".enc") }
                withContext(Dispatchers.Main) {
                    toast(
                        "Restoring ${selected.size} file(s) from " +
                            "\"${device.ifEmpty { "Unnamed device" }}\" — media only, " +
                            "your history is unchanged." +
                            if (encryptedCount > 0)
                                " $encryptedCount encrypted file(s) will use this " +
                                    "phone's current encryption key."
                            else ""
                    )
                }
            } catch (e: Exception) {
                Log.e("MainViewModel", "Cross-device restore failed to start", e)
                withContext(Dispatchers.Main) {
                    toast("Restore failed to start: ${e.message}")
                }
            } finally {
                otherRestoreBusy = false
            }
        }
    }

    /** Back from the folder picker to the device list. */
    fun backToOtherDevices() {
        _otherDeviceFolders.value = null
        pendingOtherDevice = ""
        pendingOtherRecords = emptyList()
        pendingOtherParts = emptyMap()
    }

    fun cancelOtherDeviceRestore() {
        clearOtherDevicePending()
    }

    private fun clearOtherDevicePending() {
        _otherDevices.value = null
        _otherDeviceFolders.value = null
        pendingOtherDevice = ""
        pendingOtherRecords = emptyList()
        pendingOtherParts = emptyMap()
    }

    fun backupToCloud(onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            // Manual DB push mutates the same snapshot state as sync /
            // migration; never run it alongside them (C6).
            if (mutatingBusy().isNotEmpty() || anyPeriodicRunning()) {
                withContext(Dispatchers.Main) {
                    toast("A backup task is running. Try again when it finishes.")
                    onResult(false)
                }
                return@launch
            }
            _isCloudSyncing.value = true
            try {
                val pushed = com.dparadox.tgbackup.data.DbBackupManager.pushBackup(
                    telegramApi, settings, dao, filePartDao,
                    captionPrefix = "Cloud Backup"
                )
                withContext(Dispatchers.Main) {
                    _isCloudSyncing.value = false
                    toast(
                        if (pushed) "Backup pushed and indexed in Cloud!"
                        else "Database unchanged since last backup — nothing to push.",
                        long = false
                    )
                    onResult(true)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    _isCloudSyncing.value = false
                    toast("Cloud backup failed: ${e.message}")
                    onResult(false)
                }
            }
        }
    }

    // ── Migrate to New Bot ──────────────────────────────────────────────
    // Used when the old bot token was revoked/lost. Recovers the DB backup
    // (auto-discovered from the group's pinned backup index, or manually
    // imported) and re-links every file to the new bot via forwardMessage,
    // without ever needing the old bot's token. See MigrationWorker.

    private val filePartDao = db.filePartDao()

    private val _migrationState = MutableStateFlow<MigrationState?>(null)
    val migrationState: StateFlow<MigrationState?> = _migrationState

    data class MigrationState(val running: Boolean, val error: String? = null, val migrated: Int = 0, val skipped: Int = 0)

    /**
     * Copies a user-picked backup .json file into app-private storage and
     * returns its path — used when auto-discovery can't find the old
     * backup (e.g. it wasn't pinned, or the group history is unavailable).
     * H18: copy + validation happen off the main thread. The temp copy is
     * deleted when migration finishes (see [startMigration]).
     */
    fun importManualBackupFileAsync(uri: Uri, onResult: (String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val path = try {
                val text = getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                    input.bufferedReader(Charsets.UTF_8).readText()
                } ?: throw Exception("Could not open that file.")
                // Validate before keeping a copy around.
                val json = JSONObject(text)
                require(json.optJSONArray("history") != null) {
                    "This file has no backup history in it."
                }
                val target = java.io.File(
                    getApplication<Application>().filesDir, "manual_migration_import.json"
                )
                target.writeText(text, Charsets.UTF_8)
                target.absolutePath
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    toast("Couldn't use that file: ${e.message}")
                }
                null
            }
            withContext(Dispatchers.Main) { onResult(path) }
        }
    }

    fun startMigration(newBotToken: String, chatId: String, manualBackupPath: String?) {
        if (newBotToken.isBlank() || chatId.isBlank()) {
            toast("Enter the new bot token and the group's chat ID first.")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            // C6: migration must never overlap sync/download, and must never
            // be silently dropped or replace a running job either.
            if (mutatingBusy().isNotEmpty() || anyPeriodicRunning()) {
                withContext(Dispatchers.Main) {
                    toast("Another backup task is running. Start migration when it finishes.")
                }
                return@launch
            }
            withContext(Dispatchers.Main) { startMigrationWork(newBotToken, chatId, manualBackupPath) }
        }
    }

    private fun startMigrationWork(newBotToken: String, chatId: String, manualBackupPath: String?) {
        _migrationState.value = MigrationState(running = true)

        // KNOWN WEAKNESS (H8): the new bot token travels in WorkManager
        // inputData, which WorkManager persists unencrypted. Moving it to
        // encrypted prefs needs a SettingsManager property + MigrationWorker
        // change (outside this file set); the key name is kept so the
        // worker contract is unchanged.
        val inputData = androidx.work.Data.Builder()
            .putString(com.dparadox.tgbackup.worker.MigrationWorker.KEY_NEW_BOT_TOKEN, newBotToken)
            .putString(com.dparadox.tgbackup.worker.MigrationWorker.KEY_CHAT_ID, chatId)
            .apply { if (!manualBackupPath.isNullOrBlank()) putString(com.dparadox.tgbackup.worker.MigrationWorker.KEY_MANUAL_BACKUP_PATH, manualBackupPath) }
            .build()

        val request = OneTimeWorkRequestBuilder<com.dparadox.tgbackup.worker.MigrationWorker>()
            .setInputData(inputData)
            .addTag(TAG_MIGRATION)
            .build()

        // KEEP (not REPLACE): never cancel a running job to start migration.
        workManager.enqueueUniqueWork(MUTATING_WORK, ExistingWorkPolicy.KEEP, request)
        toast("Migration started — you'll see progress in the notification.", long = false)

        workManager.getWorkInfoByIdLiveData(request.id).observeForever(object : androidx.lifecycle.Observer<androidx.work.WorkInfo> {
            override fun onChanged(info: androidx.work.WorkInfo) {
                if (info.state.isFinished) {
                    workManager.getWorkInfoByIdLiveData(request.id).removeObserver(this)
                    // H8: the imported temp copy must not linger in filesDir.
                    if (!manualBackupPath.isNullOrBlank()) {
                        try { java.io.File(manualBackupPath).delete() } catch (_: Exception) {}
                    }
                    when (info.state) {
                        androidx.work.WorkInfo.State.SUCCEEDED -> {
                            val migrated = info.outputData.getInt(com.dparadox.tgbackup.worker.MigrationWorker.KEY_RESULT_MIGRATED, 0)
                            val skipped  = info.outputData.getInt(com.dparadox.tgbackup.worker.MigrationWorker.KEY_RESULT_SKIPPED, 0)
                            _migrationState.value = MigrationState(running = false, migrated = migrated, skipped = skipped)
                            // Bot identity changed: drop old topic/snapshot caches (C5).
                            settings.invalidateForCredentialChange()
                            refreshSettingsState(notifyFields = true)
                            toast("Migration complete — $migrated migrated, $skipped skipped.")
                            ensureSchedules()
                        }
                        androidx.work.WorkInfo.State.FAILED -> {
                            val error = info.outputData.getString(com.dparadox.tgbackup.worker.MigrationWorker.KEY_RESULT_ERROR) ?: "Unknown error"
                            _migrationState.value = MigrationState(running = false, error = error)
                            toast("Migration failed: $error")
                        }
                        else -> {
                            _migrationState.value = MigrationState(running = false, error = "Migration was cancelled.")
                        }
                    }
                }
            }
        })
    }

    // ── Music section ────────────────────────────────────────────────────
    // A real dedicated section (not just the Settings toggle) for browsing
    // and playing back the device's music library, with a per-track backup
    // status badge (matched against UploadedFile by content URI).

    data class MusicTrack(
        val mediaStoreId: Long,
        val uri: Uri,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val sizeBytes: Long,
        val mimeType: String,
        val isBackedUp: Boolean,
        val hash: String?,
        val folderName: String
    )

    private val _musicTracks = MutableStateFlow<List<MusicTrack>>(emptyList())
    val musicTracks: StateFlow<List<MusicTrack>> = _musicTracks

    private val _isLoadingMusic = MutableStateFlow(false)
    val isLoadingMusic: StateFlow<Boolean> = _isLoadingMusic

    private val _nowPlayingId = MutableStateFlow<Long?>(null)
    val nowPlayingId: StateFlow<Long?> = _nowPlayingId

    private val _isMusicPlaying = MutableStateFlow(false)
    val isMusicPlaying: StateFlow<Boolean> = _isMusicPlaying

    private var mediaPlayer: MediaPlayer? = null

    /** True while track hashes are still being filled in behind the list. */
    private val _musicHashesLoading = MutableStateFlow(false)
    val musicHashesLoading: StateFlow<Boolean> = _musicHashesLoading

    private var musicLoadJob: Job? = null

    /**
     * C14: publish the track list first (no hashing), then fill hashes in
     * the background in batches. Previously every track was hashed before
     * the list appeared — minutes of spinner on a large library, every visit,
     * even with music backup off.
     */
    fun loadMusicTracks() {
        discoverMusicFolders()
        musicLoadJob?.cancel()
        musicLoadJob = viewModelScope.launch(Dispatchers.IO) {
            _isLoadingMusic.value = true
            try {
                val successRecords = dao.getAllRecordsSync().filter { it.status == "success" }
                val backedUpPaths = successRecords.map { it.filePath }.toSet()
                val backedUpHashes = successRecords.map { it.hash }.toSet()

                // (track, dateModifiedSeconds) — modified time is only
                // needed for hashing, so it rides along outside the UI model.
                val pending = mutableListOf<Pair<MusicTrack, Long>>()
                val projection = arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.ALBUM,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.Audio.Media.SIZE,
                    MediaStore.Audio.Media.MIME_TYPE,
                    MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.DATE_MODIFIED,
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
                )
                val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
                val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

                getApplication<Application>().contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, selection, null, sortOrder
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                    val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                    val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                    val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                    val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                    val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                    val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                    val folderCol = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                    } else {
                        cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                    }

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                        val title = cursor.getString(titleCol)?.takeIf { it.isNotBlank() }
                            ?: cursor.getString(nameCol) ?: "Unknown"
                        val artist = cursor.getString(artistCol)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: "Unknown Artist"
                        val album = cursor.getString(albumCol) ?: ""
                        val duration = cursor.getLong(durationCol)
                        val size = cursor.getLong(sizeCol)
                        val mime = cursor.getString(mimeCol) ?: "audio/*"
                        val modified = cursor.getLong(modifiedCol)
                        val rawFolder = cursor.getString(folderCol) ?: ""
                        val folderName = (if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                            rawFolder.trim('/')
                        } else {
                            rawFolder.substringBeforeLast('/').substringAfterLast('/')
                        }).ifBlank { "Root" }

                        pending += MusicTrack(
                            mediaStoreId = id,
                            uri = uri,
                            title = title,
                            artist = artist,
                            album = album,
                            durationMs = duration,
                            sizeBytes = size,
                            mimeType = mime,
                            isBackedUp = backedUpPaths.contains(uri.toString()),
                            hash = null,
                            folderName = folderName
                        ) to modified
                    }
                }

                // List first…
                _musicTracks.value = pending.map { it.first }
                _isLoadingMusic.value = false

                // …hashes behind it, in batches so checkmarks fill in live.
                _musicHashesLoading.value = true
                val working = pending.map { it.first }.toMutableList()
                pending.indices.forEach { i ->
                    currentCoroutineContext().ensureActive()
                    val (track, modified) = pending[i]
                    val hash = try {
                        fileSyncEngine.getFileHash(track.uri, track.sizeBytes, modified)
                    } catch (e: Exception) {
                        null
                    }
                    if (hash != null) {
                        working[i] = track.copy(
                            hash = hash,
                            isBackedUp = track.isBackedUp || hash in backedUpHashes
                        )
                    }
                    if (i % 25 == 24 || i == pending.lastIndex) {
                        _musicTracks.value = working.toList()
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("MainViewModel", "Failed to load music tracks", e)
            } finally {
                _isLoadingMusic.value = false
                _musicHashesLoading.value = false
            }
        }
    }

    /** Toggle a track's backup selection, hashing it on demand if needed. */
    fun toggleMusicTrackSelected(track: MusicTrack) {
        val known = track.hash
        if (known != null) {
            toggleMediaSelected(known)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            // dateModified is not kept in the UI model; it is only part of the
            // in-memory cache key, so 0 is safe: the content is hashed directly.
            val hash = try {
                fileSyncEngine.getFileHash(track.uri, track.sizeBytes, 0L)
            } catch (e: Exception) { null }
            if (hash.isNullOrEmpty()) {
                withContext(Dispatchers.Main) {
                    toast("Could not read that track to select it.", long = false)
                }
            } else {
                _musicTracks.value = _musicTracks.value.map {
                    if (it.mediaStoreId == track.mediaStoreId) it.copy(hash = hash) else it
                }
                toggleMediaSelected(hash)
            }
        }
    }

    /** Play/pause a track. Tapping the currently-playing track toggles pause/resume; tapping another switches to it. */
    fun toggleMusicPlayback(track: MusicTrack) {
        if (_nowPlayingId.value == track.mediaStoreId && mediaPlayer != null) {
            if (_isMusicPlaying.value) {
                mediaPlayer?.pause()
                _isMusicPlaying.value = false
            } else {
                mediaPlayer?.start()
                _isMusicPlaying.value = true
            }
            return
        }

        mediaPlayer?.release()
        _nowPlayingId.value = track.mediaStoreId
        _isMusicPlaying.value = false
        // H18: prepareAsync instead of prepare() on the main thread.
        mediaPlayer = MediaPlayer().apply {
            try {
                setDataSource(getApplication(), track.uri)
                setOnCompletionListener {
                    _isMusicPlaying.value = false
                    _nowPlayingId.value = null
                }
                setOnErrorListener { _, _, _ ->
                    Toast.makeText(getApplication(), "Couldn't play ${track.title}", Toast.LENGTH_SHORT).show()
                    _isMusicPlaying.value = false
                    _nowPlayingId.value = null
                    true
                }
                setOnPreparedListener { player ->
                    // Only start if this track is still the selected one.
                    if (_nowPlayingId.value == track.mediaStoreId) {
                        player.start()
                        _isMusicPlaying.value = true
                    }
                }
                prepareAsync()
            } catch (e: Exception) {
                Log.e("MainViewModel", "Playback failed for ${track.title}", e)
                Toast.makeText(getApplication(), "Couldn't play ${track.title}", Toast.LENGTH_SHORT).show()
                _nowPlayingId.value = null
                _isMusicPlaying.value = false
            }
        }
    }

    /** Current playback position in ms (0 when nothing is loaded). */
    fun musicPositionMs(): Long =
        try { mediaPlayer?.currentPosition?.toLong() ?: 0L } catch (_: Exception) { 0L }

    /** Duration of the loaded track in ms (0 when nothing is loaded). */
    fun musicDurationMs(): Long =
        try { mediaPlayer?.duration?.toLong()?.coerceAtLeast(0L) ?: 0L } catch (_: Exception) { 0L }

    /** Seek the loaded track; no-op when nothing is loaded. */
    fun seekMusicTo(positionMs: Long) {
        try { mediaPlayer?.seekTo(positionMs.coerceAtLeast(0L).toInt()) } catch (_: Exception) { }
    }

    fun stopMusicPlayback() {
        mediaPlayer?.release()
        mediaPlayer = null
        _nowPlayingId.value = null
        _isMusicPlaying.value = false
    }

    override fun onCleared() {
        super.onCleared()
        mediaPlayer?.release()
        mediaPlayer = null
    }
}
