package com.dparadox.tgbackup.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * SettingsManager — stores all user preferences.
 *
 * Sensitive values (bot token, chat ID) go into EncryptedSharedPreferences,
 * which is backed by the Android Keystore. The encryption key is generated
 * once and stored in the Keystore — it never leaves the device.
 *
 * Non-sensitive settings (upload mode, Wi-Fi only, folders) also go in
 * the same encrypted prefs for simplicity.
 */
class SettingsManager(context: Context) {

    // Create or retrieve the master key from Android Keystore
    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    // EncryptedSharedPreferences uses AES256-SIV for keys and AES256-GCM for values
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "tg_backup_secure_prefs",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    companion object {
        private const val KEY_BOT_TOKEN          = "bot_token"
        private const val KEY_CHAT_ID            = "chat_id"
        private const val KEY_UPLOAD_AS_DOCUMENT = "upload_as_document"
        private const val KEY_WIFI_ONLY          = "wifi_only"
        private const val KEY_SYNC_INTERVAL_HOURS= "sync_interval_hours"
        private const val KEY_AUTO_SYNC_ENABLED  = "auto_sync_enabled"
        private const val KEY_FULL_DEVICE_SYNC   = "full_device_sync"
        private const val KEY_TERMS_ACCEPTED     = "terms_accepted"
        private const val KEY_DB_BACKUP_ENABLED  = "db_backup_enabled"
        private const val KEY_DB_BACKUP_INTERVAL = "db_backup_interval"
        private const val KEY_TOPIC_MAP          = "topic_map"
        private const val KEY_WATCHED_FOLDERS    = "watched_folders"   // JSON array of URI strings
        private const val KEY_WATCHED_MUSIC_FOLDERS = "watched_music_folders"
        private const val KEY_SYNC_PAUSED         = "sync_paused"
        private const val KEY_RESTORE_PAUSED      = "restore_paused"
        private const val KEY_ENCRYPTION_ENABLED  = "encryption_enabled"
        private const val KEY_ENCRYPTION_KEY      = "encryption_key_v1"
        private const val KEY_LAST_DB_HASH        = "last_db_hash"
        private const val KEY_QUIET_HOURS_ENABLED = "quiet_hours_enabled"
        private const val KEY_QUIET_HOURS_START   = "quiet_hours_start"
        private const val KEY_QUIET_HOURS_END     = "quiet_hours_end"
        private const val KEY_DARK_MODE_ENABLED   = "dark_mode_enabled"
        private const val KEY_THEME_MODE          = "theme_mode"
        private const val KEY_DYNAMIC_COLOR       = "dynamic_color_enabled"
        private const val KEY_COLOR_STYLE         = "color_style"
        private const val KEY_INCLUDE_MUSIC       = "include_music_backup"
        private const val KEY_AUTO_BACKUP_MUSIC   = "auto_backup_music_enabled"
        private const val KEY_LAST_DB_BACKUP_MSG_ID      = "last_db_backup_message_id"
        private const val KEY_LAST_DB_BACKUP_CHAT_ID     = "last_db_backup_chat_id"
        private const val KEY_LAST_DB_BACKUP_PINNED      = "last_db_backup_pinned" // legacy, cleared on reset
        private const val KEY_LAST_DB_BACKUP_INDEXED     = "last_db_backup_indexed"
        private const val KEY_LAST_DB_BACKUP_FILE_NAME   = "last_db_backup_file_name"
        private const val KEY_LAST_DB_BACKUP_TIMESTAMP   = "last_db_backup_timestamp"
        private const val KEY_GET_UPDATES_OFFSET         = "get_updates_offset"
        private const val KEY_SPLIT_UPLOAD_ENABLED       = "split_upload_enabled"
        private const val KEY_DEVICE_NAME                = "device_name"
        private const val KEY_LAST_UPDATE_CHECK_MS       = "last_update_check_ms"
        private const val KEY_UPDATE_SNOOZED_VERSION     = "update_snoozed_version"
        private const val KEY_UPDATE_SNOOZE_UNTIL_MS     = "update_snooze_until_ms"

        /** Max length of the user-set device name (topic names cap at 128 chars total). */
        const val MAX_DEVICE_NAME_LENGTH = 32

        /**
         * Normalizes a device name: trims, collapses whitespace, drops
         * control/separator characters that would break topic naming or
         * backup filenames, and caps the length. Empty result = feature off.
         */
        fun sanitizeDeviceName(raw: String): String =
            raw.replace(Regex("[\\u0000-\\u001F\\u007F]"), " ")
                .replace("·", "-")
                .replace(Regex("[/\\\\:*?\"<>|#]"), "-")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(MAX_DEVICE_NAME_LENGTH)
                .trim()

        /** Filename-safe slug of a device name, e.g. "Pixel 8" -> "pixel-8". */
        fun deviceNameSlug(deviceName: String): String {
            val slug = sanitizeDeviceName(deviceName).lowercase()
                .replace(Regex("[^a-z0-9]+"), "-").trim('-')
            return slug.ifBlank { "device" }
        }

        /**
         * A usable encryption key is at least 32 characters with no spaces
         * or control characters. The first 32 ASCII characters are used as
         * the AES key (see EncryptionUtils), which is the format every
         * version of the app has generated, so old keys keep working.
         */
        fun isValidEncryptionKey(raw: String): Boolean {
            val key = raw.trim()
            return key.length >= 32 && key.all { it.code in 33..126 }
        }

        /**
         * Fresh key in the established 32-character format: 16 bytes from
         * SecureRandom, hex-encoded. (Entropy is therefore 128-bit, the
         * same as the UUID-derived keys older versions generated; the
         * format is kept so exported keys stay interchangeable.)
         */
        fun generateEncryptionKey(): String {
            val bytes = ByteArray(16)
            java.security.SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /**
         * Effective Telegram topic name for [folderName] on this device.
         * Empty device name returns the folder name unchanged (legacy
         * behaviour); otherwise "DeviceName · FolderName", truncated to
         * Telegram's 128-char topic limit keeping the device prefix intact.
         */
        fun topicNameFor(deviceName: String, folderName: String): String {
            val device = sanitizeDeviceName(deviceName)
            if (device.isEmpty()) return folderName
            val prefix = "$device · "
            val full = prefix + folderName
            if (full.length <= 128) return full
            val keep = (128 - prefix.length - 1).coerceAtLeast(0)
            return prefix + folderName.take(keep) + "…"
        }
    }

    // ── Appearance ────────────────────────────────────────────────────────

    /** True = Premium Pitch-Black theme (default/original). False = Light mode. */
    var darkModeEnabled: Boolean
        get() = prefs.getBoolean(KEY_DARK_MODE_ENABLED, true)
        set(value) { prefs.edit().putBoolean(KEY_DARK_MODE_ENABLED, value).apply() }

    /** 0 = follow system, 1 = light, 2 = dark, 3 = AMOLED (pure black). Falls back to the old dark-mode toggle for existing users. */
    var themeMode: Int
        get() = if (prefs.contains(KEY_THEME_MODE)) prefs.getInt(KEY_THEME_MODE, 2)
                else if (prefs.getBoolean(KEY_DARK_MODE_ENABLED, true)) 2 else 1
        set(value) { prefs.edit().putInt(KEY_THEME_MODE, value.coerceIn(0, 3)).apply() }

    /** Colour style: 0 = Calm Premium, 1 = Material You Soft, 2 = Clean Pro. */
    var colorStyle: Int
        get() = prefs.getInt(KEY_COLOR_STYLE, 0)
        set(value) { prefs.edit().putInt(KEY_COLOR_STYLE, value.coerceIn(0, 2)).apply() }

    /** Material You dynamic colors (Android 12+). Off by default so the Telegram-blue theme shows. */
    var dynamicColorEnabled: Boolean
        get() = prefs.getBoolean(KEY_DYNAMIC_COLOR, false)
        set(value) { prefs.edit().putBoolean(KEY_DYNAMIC_COLOR, value).apply() }

    // ── Music backup ──────────────────────────────────────────────────────

    /** When true, audio files (mp3/m4a/wav/flac/ogg/...) are scanned & backed up like photos/videos. */
    var includeMusicBackup: Boolean
        get() = prefs.getBoolean(KEY_INCLUDE_MUSIC, false)
        set(value) { prefs.edit().putBoolean(KEY_INCLUDE_MUSIC, value).apply() }

    // ── Large-file split upload ───────────────────────────────────────────

    /**
     * When true (default): files bigger than
     * [FileSyncEngine.SPLIT_THRESHOLD_BYTES] (18 MiB) are automatically
     * chunked into pieces of at most [FileSyncEngine.SPLIT_CHUNK_BYTES]
     * and uploaded as a sequence (see SyncWorker). The threshold is 18 MiB,
     * not the Bot API's 50 MB upload ceiling, because getFile cannot
     * download anything above ~20 MB back: a single-message upload bigger
     * than that would be a backup the app itself could never restore.
     *
     * When false: files above the threshold are NOT chunked and NOT
     * uploaded as one unrestorable message either. They are recorded with
     * status = "too_large" in history — the user doesn't want big files
     * eating into upload time/data at all.
     */
    var splitUploadEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPLIT_UPLOAD_ENABLED, true)
        set(value) { prefs.edit().putBoolean(KEY_SPLIT_UPLOAD_ENABLED, value).apply() }

    /**
     * When true, every scanned audio track is backed up automatically (mirrors
     * "Full Device Backup" for folders, but scoped to music). When false, only
     * individually-selected tracks (see [KEY_AUTO_BACKUP_MUSIC] sibling
     * SelectedMedia rows, keyed by file hash) are uploaded.
     */
    var autoBackupMusicEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_BACKUP_MUSIC, true)
        set(value) { prefs.edit().putBoolean(KEY_AUTO_BACKUP_MUSIC, value).apply() }

    // ── Quiet-hours backup window ────────────────────────────────────────
    // When enabled, scheduled (periodic) sync only runs between start–end
    // hour (24h, device local time). A manual "Start Sync" tap always runs
    // immediately regardless of this window.

    var quietHoursEnabled: Boolean
        get() = prefs.getBoolean(KEY_QUIET_HOURS_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_QUIET_HOURS_ENABLED, value).apply() }

    /** Hour (0-23) the allowed backup window opens. Default 1 AM. */
    var quietHoursStart: Int
        get() = prefs.getInt(KEY_QUIET_HOURS_START, 1)
        set(value) { prefs.edit().putInt(KEY_QUIET_HOURS_START, value.coerceIn(0, 23)).apply() }

    /** Hour (0-23) the allowed backup window closes. Default 6 AM. */
    var quietHoursEnd: Int
        get() = prefs.getInt(KEY_QUIET_HOURS_END, 6)
        set(value) { prefs.edit().putInt(KEY_QUIET_HOURS_END, value.coerceIn(0, 23)).apply() }

    /** True if the current device hour falls inside the configured window (handles overnight wraparound, e.g. 23→5). */
    fun isWithinQuietHours(currentHour: Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)): Boolean {
        val start = quietHoursStart
        val end = quietHoursEnd
        return if (start == end) {
            true // 0-width window means "always allowed"
        } else if (start < end) {
            currentHour in start until end
        } else {
            currentHour >= start || currentHour < end // wraps past midnight
        }
    }

    // ── Encryption Settings ──────────────────────────────────────────────

    var encryptionEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENCRYPTION_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_ENCRYPTION_ENABLED, value).apply() }

    fun getEncryptionKey(): String {
        val stored = prefs.getString(KEY_ENCRYPTION_KEY, null)?.trim()
        if (stored != null && isValidEncryptionKey(stored)) return stored
        // Missing, or a short/garbled value an older build accepted without
        // validation (such a key could never have encrypted anything, since
        // the cipher needs 32 characters): generate a fresh valid one.
        val key = generateEncryptionKey()
        prefs.edit().putString(KEY_ENCRYPTION_KEY, key).apply()
        return key
    }

    /**
     * Used when restoring a backup (or entering the key by hand in Settings)
     * so decrypt uses the SAME key that was used to encrypt on the original
     * device, instead of silently keeping a freshly auto-generated (and
     * therefore mismatched) local key.
     *
     * The key is trimmed and validated (32+ characters, no spaces/control
     * characters). Returns true if it was accepted and stored; on false the
     * previously stored key is left untouched.
     */
    fun setEncryptionKey(key: String): Boolean {
        val trimmed = key.trim()
        if (!isValidEncryptionKey(trimmed)) return false
        prefs.edit().putString(KEY_ENCRYPTION_KEY, trimmed).apply()
        return true
    }

    var lastDatabaseHash: String
        get() = prefs.getString(KEY_LAST_DB_HASH, "") ?: ""
        set(value) { prefs.edit().putString(KEY_LAST_DB_HASH, value).apply() }

    // ── Auto-sync toggle ──────────────────────────────────────────────────

    var autoSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SYNC_ENABLED, true)
        set(value) { prefs.edit().putBoolean(KEY_AUTO_SYNC_ENABLED, value).apply() }

    var fullDeviceSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_FULL_DEVICE_SYNC, true)
        set(value) { prefs.edit().putBoolean(KEY_FULL_DEVICE_SYNC, value).apply() }

    var termsAccepted: Boolean
        get() = prefs.getBoolean(KEY_TERMS_ACCEPTED, false)
        set(value) { prefs.edit().putBoolean(KEY_TERMS_ACCEPTED, value).apply() }

    var dbBackupEnabled: Boolean
        get() = prefs.getBoolean(KEY_DB_BACKUP_ENABLED, true)
        set(value) { prefs.edit().putBoolean(KEY_DB_BACKUP_ENABLED, value).apply() }
    
    var dbBackupIntervalHours: Int
        get() = prefs.getInt(KEY_DB_BACKUP_INTERVAL, 12)
        set(value) { prefs.edit().putInt(KEY_DB_BACKUP_INTERVAL, value).apply() }

    /** message_id of the most recently pushed DB backup snapshot. Snapshots are never auto-deleted. */
    var lastDbBackupMessageId: Long
        get() = prefs.getLong(KEY_LAST_DB_BACKUP_MSG_ID, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_DB_BACKUP_MSG_ID, value).apply() }

    /**
     * Chat the tracked DB-backup message ([lastDbBackupMessageId]) lives in.
     * The tracked snapshot is only ever used to repair the pinned index in
     * the same chat; switching groups must not index a message ID that
     * belongs to a different group.
     */
    var lastDbBackupChatId: String
        get() = prefs.getString(KEY_LAST_DB_BACKUP_CHAT_ID, "") ?: ""
        set(value) { prefs.edit().putString(KEY_LAST_DB_BACKUP_CHAT_ID, value).apply() }

    /**
     * Whether the tracked DB-backup snapshot is listed in the group's
     * pinned backup index. When false, the next snapshot push repairs the
     * index instead of hash-skipping.
     */
    var lastDbBackupIndexed: Boolean
        get() = prefs.getBoolean(KEY_LAST_DB_BACKUP_INDEXED, false)
        set(value) { prefs.edit().putBoolean(KEY_LAST_DB_BACKUP_INDEXED, value).apply() }

    /** Filename of the tracked snapshot, needed to (re)write its index entry. */
    var lastDbBackupFileName: String
        get() = prefs.getString(KEY_LAST_DB_BACKUP_FILE_NAME, "") ?: ""
        set(value) { prefs.edit().putString(KEY_LAST_DB_BACKUP_FILE_NAME, value).apply() }

    /** Upload time (epoch ms) of the tracked snapshot, for its index entry. */
    var lastDbBackupTimestamp: Long
        get() = prefs.getLong(KEY_LAST_DB_BACKUP_TIMESTAMP, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_DB_BACKUP_TIMESTAMP, value).apply() }

    /** Persisted getUpdates offset for DownloadWorker's scoped discovery. */
    var getUpdatesOffset: Int
        get() = prefs.getInt(KEY_GET_UPDATES_OFFSET, 0)
        set(value) { prefs.edit().putInt(KEY_GET_UPDATES_OFFSET, value).apply() }

    /**
     * Forgets snapshot change-tracking (hash, tracked message, its chat,
     * filename, timestamp and index state) so the next push uploads a
     * fresh snapshot and never indexes a message tracked under old
     * credentials/device. The pinned index itself is always re-read from
     * Telegram (never cached), so there is no cached index ID to go stale.
     */
    fun resetSnapshotTracking() {
        prefs.edit()
            .remove(KEY_LAST_DB_HASH)
            .remove(KEY_LAST_DB_BACKUP_MSG_ID)
            .remove(KEY_LAST_DB_BACKUP_CHAT_ID)
            .remove(KEY_LAST_DB_BACKUP_PINNED)
            .remove(KEY_LAST_DB_BACKUP_INDEXED)
            .remove(KEY_LAST_DB_BACKUP_FILE_NAME)
            .remove(KEY_LAST_DB_BACKUP_TIMESTAMP)
            .apply()
    }

    /** Drops every cached folder-to-topic ID. */
    fun clearTopicCache() {
        prefs.edit().remove(KEY_TOPIC_MAP).apply()
    }

    /**
     * Call whenever the bot token, chat ID, or device identity changes:
     * cached topic IDs belong to the old chat, and snapshot tracking
     * (hash-skip + tracked message) must not carry over
     * into the new chat, where the same message ID is a different message.
     */
    fun invalidateForCredentialChange() {
        clearTopicCache()
        resetSnapshotTracking()
        prefs.edit().remove(KEY_GET_UPDATES_OFFSET).apply()
    }

    var syncPaused: Boolean
        get() = prefs.getBoolean(KEY_SYNC_PAUSED, false)
        set(value) { prefs.edit().putBoolean(KEY_SYNC_PAUSED, value).apply() }

    var restorePaused: Boolean
        get() = prefs.getBoolean(KEY_RESTORE_PAUSED, false)
        set(value) { prefs.edit().putBoolean(KEY_RESTORE_PAUSED, value).apply() }

    // Topic IDs are scoped to one chat/forum. The cache key therefore
    // includes the chat ID: reusing a thread ID cached for a previous group
    // in a new group would post into a wrong/nonexistent topic. Legacy
    // entries (keyed by name only, from before this) are honoured only for
    // the currently configured chat and migrated on the next save.
    /** Same normalization TelegramApi.formatChatId applies, so raw and formatted IDs share cache entries. */
    private fun normalizeChatId(chatId: String): String {
        val trimmed = chatId.trim()
        return if (trimmed.startsWith("-") || trimmed.length < 9) trimmed else "-100$trimmed"
    }

    private fun topicCacheKey(chatId: String, folderName: String): String =
        normalizeChatId(chatId) + "\u0001" + folderName

    fun getTopicId(folderName: String): Int? = getTopicId(folderName, chatId)

    fun getTopicId(folderName: String, chatId: String): Int? {
        val map = getTopicMap()
        map[topicCacheKey(chatId, folderName)]?.let { return it }
        if (normalizeChatId(chatId) == normalizeChatId(this.chatId)) return map[folderName]
        return null
    }

    fun saveTopicId(folderName: String, topicId: Int) = saveTopicId(folderName, chatId, topicId)

    fun saveTopicId(folderName: String, chatId: String, topicId: Int) {
        val map = getTopicMap().toMutableMap()
        map[topicCacheKey(chatId, folderName)] = topicId
        map.remove(folderName) // legacy unscoped entry, now migrated
        saveTopicMap(map)
    }

    /** Forgets one cached topic (e.g. Telegram says the thread is gone). */
    fun removeTopicId(folderName: String) = removeTopicId(folderName, chatId)

    fun removeTopicId(folderName: String, chatId: String) {
        val map = getTopicMap().toMutableMap()
        map.remove(topicCacheKey(chatId, folderName))
        if (normalizeChatId(chatId) == normalizeChatId(this.chatId)) map.remove(folderName)
        saveTopicMap(map)
    }

    private fun getTopicMap(): Map<String, Int> {
        val raw = prefs.getString(KEY_TOPIC_MAP, "") ?: ""
        if (raw.isEmpty()) return emptyList<Pair<String, Int>>().toMap()
        return try {
            val json = org.json.JSONObject(raw)
            val map = mutableMapOf<String, Int>()
            json.keys().forEach { key ->
                val value = json.optInt(key, 0)
                if (value != 0) map[key] = value
            }
            map
        } catch (e: Exception) { emptyMap() }
    }

    private fun saveTopicMap(map: Map<String, Int>) {
        val json = org.json.JSONObject()
        map.forEach { (k, v) -> json.put(k, v) }
        prefs.edit().putString(KEY_TOPIC_MAP, json.toString()).apply()
    }

    // ── Bot token ──────────────────────────────────────────────────────────

    var botToken: String
        get() = prefs.getString(KEY_BOT_TOKEN, "") ?: ""
        set(value) { prefs.edit().putString(KEY_BOT_TOKEN, value).apply() }

    // ── Chat ID ───────────────────────────────────────────────────────────

    var chatId: String
        get() = prefs.getString(KEY_CHAT_ID, "") ?: ""
        set(value) { prefs.edit().putString(KEY_CHAT_ID, value).apply() }

    // ── Upload mode ───────────────────────────────────────────────────────

    /** If true: use sendDocument (original quality). If false: sendPhoto/sendVideo (compressed). */
    var uploadAsDocument: Boolean
        get() = prefs.getBoolean(KEY_UPLOAD_AS_DOCUMENT, false)
        set(value) { prefs.edit().putBoolean(KEY_UPLOAD_AS_DOCUMENT, value).apply() }

    // ── Wi-Fi only ────────────────────────────────────────────────────────

    var wifiOnly: Boolean
        get() = prefs.getBoolean(KEY_WIFI_ONLY, true)   // default: Wi-Fi only
        set(value) { prefs.edit().putBoolean(KEY_WIFI_ONLY, value).apply() }

    // ── Sync interval ─────────────────────────────────────────────────────

    /** How many hours between auto-syncs. Default: 6. */
    var syncIntervalHours: Int
        get() = prefs.getInt(KEY_SYNC_INTERVAL_HOURS, 6)
        set(value) { prefs.edit().putInt(KEY_SYNC_INTERVAL_HOURS, value).apply() }

    // ── Watched folders ───────────────────────────────────────────────────

    /**
     * Persist a list of content-URI strings (from SAF folder picker).
     * Stored as a pipe-separated string, e.g. "content://...│content://..."
     */
    var watchedFolderUris: List<String>
        get() {
            val raw = prefs.getString(KEY_WATCHED_FOLDERS, "") ?: ""
            return if (raw.isEmpty()) emptyList() else raw.split("|")
        }
        set(value) {
            prefs.edit().putString(KEY_WATCHED_FOLDERS, value.joinToString("|")).apply()
        }

    /** Music-only counterpart to [watchedFolderUris] — folders whose audio backs up when [autoBackupMusicEnabled] is off. */
    var watchedMusicFolders: List<String>
        get() {
            val raw = prefs.getString(KEY_WATCHED_MUSIC_FOLDERS, "") ?: ""
            return if (raw.isEmpty()) emptyList() else raw.split("|")
        }
        set(value) {
            prefs.edit().putString(KEY_WATCHED_MUSIC_FOLDERS, value.joinToString("|")).apply()
        }

    // ── Multi-device support ────────────────────────────────────────────

    /**
     * Optional name for THIS phone, e.g. "Pixel 8". When set, Telegram
     * topics are named "DeviceName · FolderName" and cloud DB backups are
     * tagged per device, so several phones can back up into the same group
     * without mixing folders or history. Empty (default) = single-device
     * behaviour exactly as before.
     */
    var deviceName: String
        get() = sanitizeDeviceName(prefs.getString(KEY_DEVICE_NAME, "") ?: "")
        set(value) {
            val sanitized = sanitizeDeviceName(value)
            val changed = sanitized != deviceName
            prefs.edit().putString(KEY_DEVICE_NAME, sanitized).apply()
            // A renamed device must push a freshly tagged snapshot instead
            // of hash-skipping. Its old-name index entry stays in the
            // pinned index pointing at the old snapshot (never deleted);
            // the next push adds an entry under the new name.
            if (changed) resetSnapshotTracking()
        }

    /** True if both bot token and chat ID have been entered. */
    fun isConfigured(): Boolean = botToken.isNotBlank() && chatId.isNotBlank()

    // ── App updates (GitHub Releases) ───────────────────────────────────

    /** When the last automatic update check ran (epoch ms, 0 = never). */
    var lastUpdateCheckMs: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, value).apply() }

    /**
     * "Later" snooze for the update dialog: the version the user put off
     * and until when. The auto check stays quiet for that version until
     * the snooze expires; a newer version always shows again, and a
     * manual check in Settings always shows the dialog.
     */
    var updateSnoozedVersion: String
        get() = prefs.getString(KEY_UPDATE_SNOOZED_VERSION, "") ?: ""
        set(value) { prefs.edit().putString(KEY_UPDATE_SNOOZED_VERSION, value).apply() }

    var updateSnoozeUntilMs: Long
        get() = prefs.getLong(KEY_UPDATE_SNOOZE_UNTIL_MS, 0L)
        set(value) { prefs.edit().putLong(KEY_UPDATE_SNOOZE_UNTIL_MS, value).apply() }
}
