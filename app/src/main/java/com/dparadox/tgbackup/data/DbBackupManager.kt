package com.dparadox.tgbackup.data

import android.util.Log
import com.dparadox.tgbackup.network.TelegramApi
import com.dparadox.tgbackup.network.TelegramException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds and pushes the cloud DB backup JSON. Used by both [com.dparadox.tgbackup.worker.SyncWorker]
 * (backup-after-every-sync) and [com.dparadox.tgbackup.worker.DatabaseBackupWorker] (scheduled backup),
 * so the format and the security fix below only need to live in one place.
 *
 * PRIVACY: the backup is encrypted with the file-encryption key when file
 * encryption is enabled; otherwise it is uploaded as plain JSON (names of files
 * and folders are then visible to anyone who can read the group).
 *
 * SECURITY FIX: earlier versions of this backup uploaded the bot token, chat ID,
 * and raw encryption key in PLAINTEXT inside the JSON file — which then sat in
 * the Telegram group itself. Anyone with read access to that group could hijack
 * the bot and decrypt every encrypted file. None of those secrets are written
 * here anymore; restoring a backup on a new device still needs the user to
 * re-enter their bot token/chat ID/encryption key by hand (or via the
 * "Migrate to New Bot" flow, which never needs the OLD bot's token at all).
 *
 * PINNED INDEX (3.2.5, replaces the single-pin snapshot):
 *  - The Bot API only exposes the most recently pinned message, so pinning
 *    each phone's snapshot made phones fight over one pin ("pin war") and
 *    restore could only find whichever phone pushed last.
 *  - Instead, ONE bot-owned text message is pinned: the backup index. It
 *    lists every device's latest snapshot (device, message_id, timestamp,
 *    filename). After uploading its snapshot, a phone read-merge-edits the
 *    index, preserving other devices' entries, then verifies by re-reading.
 *  - Restore reads the pinned index, finds this device's entry, and fetches
 *    that snapshot by forwarding it within the group (forwardMessage mints
 *    a file_id readable by the acting bot — the same mechanism bot
 *    migration already used), then deletes only the temporary forwarded
 *    copy it just created.
 *  - A legacy pinned snapshot document (pre-index) still restores, and the
 *    next push migrates it into an index entry instead of unpinning or
 *    deleting it.
 *  - SNAPSHOTS ARE NEVER AUTO-DELETED. Old snapshots accumulate in the
 *    group; cleaning them up is a manual user action in Telegram. An index
 *    failure never deletes or invalidates an uploaded snapshot — the next
 *    push repairs the index.
 *  - Pushes are serialized with a mutex so a manual "Push to Cloud" cannot
 *    race a worker's snapshot push and corrupt the tracking state.
 */
object DbBackupManager {

    private const val TAG = "DbBackupManager"
    const val BACKUP_JSON_VERSION = 2

    /** Marker prepended to an encrypted backup so restore can tell it apart from plain JSON. */
    private val ENCRYPTED_MAGIC = "TGBKENC1".toByteArray()

    private val pushMutex = Mutex()

    // ── Pinned index format ───────────────────────────────────────────────
    // Line 1 is the marker; each entry is one JSON object on its own line
    // prefixed with "entry: ". Human-readable in Telegram, machine-parsed
    // here. Unknown lines are ignored on parse and dropped on rewrite only
    // if they are not entries — entries are always preserved by merge.
    private const val INDEX_MARKER = "TGxDParadox DB Backup Index v1"
    private const val INDEX_ENTRY_PREFIX = "entry: "
    private const val INDEX_MERGE_ATTEMPTS = 3

    /** One device's latest snapshot, as listed in the pinned index. */
    data class IndexEntry(
        /** Sanitized device name; empty = the unnamed/default device. */
        val device: String,
        val messageId: Long,
        val timestamp: Long,
        val fileName: String
    ) {
        /** Merge key: one entry per device identity. */
        val key: String
            get() = if (device.isEmpty()) "default" else SettingsManager.deviceNameSlug(device)
    }

    /** Result of locating this device's snapshot for restore. */
    data class DiscoveredSnapshot(
        val bytes: ByteArray,
        val messageId: Long,
        val fileName: String,
        val viaIndex: Boolean
    )

    /** Telegram text-message ceiling; an index that would overflow it is refused, never truncated. */
    private const val INDEX_TEXT_LIMIT = 4096

    private fun buildIndexText(entries: Collection<IndexEntry>): String {
        val sb = StringBuilder()
        sb.append(INDEX_MARKER).append('\n')
        sb.append("Latest history backup of each device. Do not delete or unpin this message; ")
        sb.append("the app uses it to find each phone's backup. Old backup files are kept ")
        sb.append("until you delete them yourself.\n")
        sb.append("#DbBackupIndex\n")
        entries.sortedBy { it.key }.forEach { e ->
            val obj = JSONObject()
            obj.put("device", e.device)
            obj.put("message_id", e.messageId)
            obj.put("timestamp", e.timestamp)
            obj.put("file", e.fileName)
            sb.append(INDEX_ENTRY_PREFIX).append(obj.toString()).append('\n')
        }
        return sb.toString().trimEnd()
    }

    /** Parses index text; null if [text] is not a backup index at all. */
    private fun parseIndexText(text: String?): List<IndexEntry>? {
        if (text.isNullOrBlank()) return null
        val lines = text.lines()
        if (lines.firstOrNull()?.trim() != INDEX_MARKER) return null
        val entries = mutableListOf<IndexEntry>()
        for (line in lines.drop(1)) {
            val trimmed = line.trim()
            if (!trimmed.startsWith(INDEX_ENTRY_PREFIX)) continue
            try {
                val obj = JSONObject(trimmed.removePrefix(INDEX_ENTRY_PREFIX))
                val messageId = obj.optLong("message_id", 0L)
                if (messageId <= 0L) continue
                entries.add(
                    IndexEntry(
                        device = SettingsManager.sanitizeDeviceName(obj.optString("device", "")),
                        messageId = messageId,
                        timestamp = obj.optLong("timestamp", 0L),
                        fileName = obj.optString("file", "")
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "Ignoring malformed index entry line: ${e.message}")
            }
        }
        // One entry per device; if a hand-edited index has duplicates, the
        // newest timestamp wins.
        return mergeEntries(emptyList(), entries)
    }

    /**
     * Union of two entry sets keyed by device; on conflict the newer
     * timestamp wins, so a racing phone's fresher entry is never rolled
     * back by our slightly older read.
     */
    private fun mergeEntries(
        existing: Collection<IndexEntry>,
        additions: Collection<IndexEntry>
    ): List<IndexEntry> {
        val byKey = LinkedHashMap<String, IndexEntry>()
        (existing + additions).forEach { entry ->
            val current = byKey[entry.key]
            if (current == null || entry.timestamp >= current.timestamp) {
                byKey[entry.key] = entry
            }
        }
        return byKey.values.toList()
    }

    private fun ownEntry(settings: SettingsManager, messageId: Long, timestamp: Long, fileName: String) =
        IndexEntry(settings.deviceName, messageId, timestamp, fileName)

    /** Index entry describing a legacy pinned snapshot document, if identifiable. */
    private fun legacyEntryFromPinned(pinned: JSONObject): IndexEntry? {
        val document = pinned.optJSONObject("document") ?: return null
        val fileName = document.optString("file_name", "")
        val caption = pinned.optString("caption", "")
        val isDbBackup = fileName.startsWith("TGxDParadox_DbBackup_") || caption.contains("#DbBackup")
        if (!isDbBackup) return null
        val messageId = pinned.optLong("message_id", 0L)
        if (messageId <= 0L) return null
        // Device identity: filename slug first, then the "Device: X" caption
        // line, else the unnamed/default device.
        val slug = deviceSlugFromBackupFileName(fileName)
        val captionDevice = caption.lines()
            .firstOrNull { it.startsWith("Device:") }
            ?.removePrefix("Device:")?.trim().orEmpty()
        val device = when {
            captionDevice.isNotEmpty() -> SettingsManager.sanitizeDeviceName(captionDevice)
            slug != null -> slug
            else -> ""
        }
        return IndexEntry(
            device = device,
            messageId = messageId,
            timestamp = pinned.optLong("date", 0L) * 1000L,
            fileName = fileName
        )
    }

    /**
     * Encrypts the backup with the user's file-encryption key (AES-256-GCM) when
     * file encryption is enabled in Settings; otherwise returns plain JSON bytes.
     * The backup holds file names, folder names, sizes, hashes and Telegram file IDs.
     */
    fun encodeForUpload(json: String, settings: SettingsManager): ByteArray {
        val plain = json.toByteArray()
        return if (settings.encryptionEnabled) {
            ENCRYPTED_MAGIC + EncryptionUtils.encrypt(plain, settings.getEncryptionKey())
        } else plain
    }

    /** Reverse of [encodeForUpload]. Throws a readable error if the key is missing/wrong. */
    fun decodeDownloaded(bytes: ByteArray, settings: SettingsManager): String {
        val isEncrypted = bytes.size > ENCRYPTED_MAGIC.size &&
            bytes.copyOfRange(0, ENCRYPTED_MAGIC.size).contentEquals(ENCRYPTED_MAGIC)
        if (!isEncrypted) return String(bytes)
        return try {
            String(EncryptionUtils.decrypt(bytes.copyOfRange(ENCRYPTED_MAGIC.size, bytes.size), settings.getEncryptionKey()))
        } catch (e: Exception) {
            throw Exception(
                "This backup is encrypted and the current encryption key cannot decrypt it. " +
                    "Enter the exact encryption key from your old device in Settings, then try again. " +
                    "If that key is lost, this backup cannot be decrypted."
            )
        }
    }

    /** Serializes the current upload history (including split-file chunk maps) to JSON. Contains no secrets. */
    fun buildBackupJson(
        records: List<UploadedFile>,
        partsByHash: Map<String, List<FilePart>>,
        deviceName: String = ""
    ): String {
        val array = JSONArray()
        records.forEach { r ->
            val obj = JSONObject()
            obj.put("h", r.hash); obj.put("s", r.status); obj.put("fid", r.telegramFileId)
            obj.put("mid", r.telegramMessageId); obj.put("sz", r.fileSize); obj.put("mt", r.mimeType)
            obj.put("name", r.fileName); obj.put("fold", r.folderName); obj.put("split", r.isSplit)
            if (r.isSplit) {
                val partsArr = JSONArray()
                partsByHash[r.hash]?.forEach { p ->
                    val po = JSONObject()
                    po.put("pi", p.partIndex); po.put("tp", p.totalParts)
                    po.put("mid", p.telegramMessageId); po.put("fid", p.telegramFileId); po.put("ps", p.partSize)
                    partsArr.put(po)
                }
                obj.put("parts", partsArr)
            }
            array.put(obj)
        }
        val json = JSONObject()
        json.put("version", BACKUP_JSON_VERSION)
        // Multi-device tag: which phone this snapshot belongs to. Omitted
        // when no device name is set, so single-device backups (and their
        // change-detection hash) stay byte-for-byte what they were.
        val device = SettingsManager.sanitizeDeviceName(deviceName)
        if (device.isNotEmpty()) json.put("device", device)
        json.put("history", array)
        return json.toString()
    }

    /**
     * Builds the current backup, uploads it (skipped if unchanged since the
     * last push AND this device's entry in the pinned index still points at
     * the tracked snapshot), then merges this device's entry into the
     * pinned index. Previous snapshots are NEVER deleted.
     *
     * @param force upload a fresh snapshot even if the history hash is
     * unchanged (e.g. right after bot migration).
     * @return true if a new backup was actually uploaded.
     * @throws Exception if the upload succeeded but the index could not be
     * updated (the snapshot itself is kept and tracked; the next push
     * repairs the index), or if the upload itself failed.
     */
    suspend fun pushBackup(
        telegramApi: TelegramApi,
        settings: SettingsManager,
        dao: UploadedFileDao,
        filePartDao: FilePartDao,
        captionPrefix: String = "Database Backup",
        force: Boolean = false
    ): Boolean = pushMutex.withLock {
        val records = dao.getAllRecordsSync()
        if (records.isEmpty()) return@withLock false

        val partsByHash = mutableMapOf<String, List<FilePart>>()
        records.filter { it.isSplit }.forEach { r -> partsByHash[r.hash] = filePartDao.getPartsForHash(r.hash) }

        val deviceName = settings.deviceName
        val jsonString = buildBackupJson(records, partsByHash, deviceName)
        val newHash = EncryptionUtils.sha256(jsonString.toByteArray())
        val chatId = telegramApi.formatChatId(settings.chatId)

        if (!force && newHash == settings.lastDatabaseHash) {
            // Unchanged history normally skips the upload, but only if the
            // pinned index still lists this device's tracked snapshot. A
            // missing index/entry is repaired, not hash-skipped forever.
            val repaired = repairIndexIfNeeded(telegramApi, settings, chatId)
            if (repaired != null) return@withLock repaired
            // repairIndexIfNeeded returns null when there is no tracked
            // snapshot to index: fall through and upload a fresh one.
            Log.w(TAG, "History unchanged but no tracked snapshot to index; uploading a fresh one.")
        }

        val encoded = encodeForUpload(jsonString, settings)
        if (encoded.size.toLong() > TelegramApi.MAX_BYTES) {
            throw Exception(
                "Database backup is too large for the Telegram Bot API " +
                    "(${encoded.size} bytes). Export the backup locally instead."
            )
        }
        if (encoded.size.toLong() > FileSyncEngine.SPLIT_THRESHOLD_BYTES) {
            // Still upload it (it remains recoverable from the Telegram app
            // itself), but it is above the size the app can download back.
            Log.w(TAG, "Database backup is ${encoded.size} bytes, above the in-app restore download size.")
        }

        val ext = if (settings.encryptionEnabled) "enc" else "json"
        val now = System.currentTimeMillis()
        val fileName = if (deviceName.isEmpty())
            "TGxDParadox_DbBackup_$now.$ext"
        else
            "TGxDParadox_DbBackup_${SettingsManager.deviceNameSlug(deviceName)}_$now.$ext"

        // Captions carry no emoji, whatever prefix the caller passed.
        val cleanPrefix = captionPrefix.filter { it.code < 0x2500 }.trim()
            .ifBlank { "Database Backup" }
        val result = telegramApi.uploadByteArray(
            settings.botToken,
            settings.chatId,
            encoded,
            fileName,
            if (deviceName.isEmpty()) "$cleanPrefix\n#DbBackup"
            else "$cleanPrefix\nDevice: $deviceName\n#DbBackup"
        )
        val newMessageId = result.first

        // Track the new snapshot before touching the index, so an index
        // failure leaves a repairable state instead of an orphan upload.
        settings.lastDatabaseHash = newHash
        settings.lastDbBackupMessageId = newMessageId
        settings.lastDbBackupChatId = chatId
        settings.lastDbBackupFileName = fileName
        settings.lastDbBackupTimestamp = now
        settings.lastDbBackupIndexed = false

        val indexed = updateIndex(
            telegramApi, settings,
            ownEntry(settings, newMessageId, now, fileName)
        )
        settings.lastDbBackupIndexed = indexed
        if (!indexed) {
            throw Exception(
                "Database backup was uploaded but the pinned backup index could not be " +
                    "updated, so restore may not find it yet. The backup itself is safe " +
                    "in the group and nothing was deleted. Make sure the bot has the " +
                    "'Pin Messages' permission in this group, then push the backup again " +
                    "to repair the index."
            )
        }
        true
    }

    /**
     * Hash-unchanged path: verifies the pinned index lists this device's
     * tracked snapshot, repairing the index (or migrating a legacy pinned
     * snapshot into it) when it does not.
     *
     * @return false if no upload is needed (index present or repaired),
     * null if there is no tracked snapshot to index and the caller should
     * upload a fresh one.
     */
    private suspend fun repairIndexIfNeeded(
        telegramApi: TelegramApi,
        settings: SettingsManager,
        chatId: String
    ): Boolean? {
        val trackedId = settings.lastDbBackupMessageId
        val trackedChat = settings.lastDbBackupChatId
        val trackedFile = settings.lastDbBackupFileName
        if (trackedId <= 0 || trackedChat.isBlank() || trackedFile.isBlank() ||
            telegramApi.formatChatId(trackedChat) != chatId
        ) {
            return null
        }

        val pinned = try {
            telegramApi.getChat(settings.botToken, settings.chatId)
                .optJSONObject("pinned_message")
        } catch (e: TelegramException) {
            if (e.isAuthOrChatPermanent) throw e
            // Transient check failure is not proof the index is gone; skip
            // this round instead of uploading a duplicate snapshot.
            Log.w(TAG, "Could not verify backup index (${e.message}); skipping push this round.")
            return false
        } catch (e: Exception) {
            Log.w(TAG, "Could not verify backup index (${e.message}); skipping push this round.")
            return false
        }

        val own = ownEntry(
            settings, trackedId,
            settings.lastDbBackupTimestamp.takeIf { it > 0 } ?: System.currentTimeMillis(),
            trackedFile
        )
        val indexEntries = parseIndexText(pinned?.optString("text"))
        if (indexEntries != null) {
            val mine = indexEntries.firstOrNull { it.key == own.key }
            if (mine != null && mine.messageId == trackedId) {
                if (!settings.lastDbBackupIndexed) settings.lastDbBackupIndexed = true
                Log.d(TAG, "Database unchanged and snapshot still indexed, skipping upload.")
                return false
            }
            if (mine != null && mine.timestamp > own.timestamp) {
                // A newer entry for this device name exists (e.g. the same
                // phone reinstalled and pushed). Adopt it as tracked state
                // instead of rolling the index back to our older snapshot.
                settings.lastDbBackupMessageId = mine.messageId
                settings.lastDbBackupFileName = mine.fileName
                settings.lastDbBackupTimestamp = mine.timestamp
                settings.lastDbBackupIndexed = true
                Log.w(TAG, "Index holds a newer snapshot for this device; adopting it.")
                return false
            }
        }

        // Index missing, legacy pin, or our entry missing/stale: merge the
        // tracked snapshot in. updateIndex preserves other devices and
        // migrates a legacy pinned snapshot instead of replacing it blind.
        val indexed = updateIndex(telegramApi, settings, own)
        settings.lastDbBackupIndexed = indexed
        if (!indexed) {
            throw Exception(
                "The pinned backup index is missing or incomplete and could not be " +
                    "repaired. Your backup is still in the group and nothing was " +
                    "deleted. Make sure the bot has the 'Pin Messages' permission, " +
                    "then push the backup again."
            )
        }
        Log.w(TAG, "Backup index repaired for tracked snapshot $trackedId.")
        return false
    }

    /**
     * Read-merge-edit-verify loop that puts [own] into the pinned index
     * while preserving every other device's entry.
     *
     * Cases:
     *  - pinned index exists: edit it in place. If the edit is rejected
     *    because another bot authored it, create a fresh index message
     *    carrying all merged entries and pin that (the old index message
     *    stays in the group, unpinned but never deleted).
     *  - pinned legacy snapshot: create the index referencing it (when
     *    identifiable) plus [own], and pin the index. The snapshot message
     *    itself is untouched.
     *  - pinned unrelated message: refuse to replace someone's pin;
     *    throw with manual guidance, snapshot kept.
     *  - nothing pinned: create and pin the index.
     *
     * Race handling: each attempt re-reads the pinned message, unions what
     * it finds with everything seen so far (newer timestamp wins per
     * device) and our entry, writes, then re-reads to verify every merged
     * entry survived. A lost race retries the merge, bounded.
     *
     * @return true only when verification shows our entry in the pinned
     * index. False never deletes anything.
     */
    private suspend fun updateIndex(
        telegramApi: TelegramApi,
        settings: SettingsManager,
        own: IndexEntry
    ): Boolean {
        var preserved: List<IndexEntry> = listOf(own)
        // If we already posted a fresh index message but pinning it failed,
        // retry pinning that same message instead of posting duplicates.
        var createdIndexId = 0L
        suspend fun createAndPinIndex(text: String) {
            if (createdIndexId <= 0L) {
                createdIndexId = telegramApi.sendMessage(settings.botToken, settings.chatId, text)
            } else {
                // Keep the already-posted index current with merged entries;
                // if it was authored by this bot the edit succeeds.
                try {
                    telegramApi.editMessageText(
                        settings.botToken, settings.chatId, createdIndexId, text
                    )
                } catch (e: Exception) {
                    if (e.message?.contains("message is not modified", true) != true) {
                        // Posted index vanished; post a fresh one next time
                        // instead of retrying a dead message ID forever.
                        createdIndexId = 0L
                        throw e
                    }
                }
            }
            telegramApi.pinMessage(settings.botToken, settings.chatId, createdIndexId)
        }
        for (attempt in 1..INDEX_MERGE_ATTEMPTS) {
            try {
                val pinned = telegramApi.getChat(settings.botToken, settings.chatId)
                    .optJSONObject("pinned_message")
                val indexEntries = parseIndexText(pinned?.optString("text"))
                when {
                    indexEntries != null -> {
                        val merged = mergeEntries(indexEntries, preserved)
                        preserved = merged
                        val indexMessageId = pinned!!.optLong("message_id", 0L)
                        val text = buildIndexText(merged)
                        if (text.length > INDEX_TEXT_LIMIT) {
                            Log.e(TAG, "Backup index would exceed Telegram text limit; refusing to truncate.")
                            return false
                        }
                        var edited = false
                        if (indexMessageId > 0L) {
                            try {
                                telegramApi.editMessageText(
                                    settings.botToken, settings.chatId, indexMessageId, text
                                )
                                edited = true
                            } catch (e: Exception) {
                                if (e.message?.contains("message is not modified", true) == true) {
                                    edited = true
                                } else {
                                    Log.w(TAG, "Index edit failed (${e.message}); creating a fresh index.")
                                }
                            }
                        }
                        if (!edited) {
                            // Another bot authored the index, or it vanished:
                            // post a fresh index with all merged entries and
                            // pin it. The old index message is left in place.
                            createAndPinIndex(text)
                        }
                    }
                    pinned == null -> {
                        val text = buildIndexText(preserved)
                        if (text.length > INDEX_TEXT_LIMIT) return false
                        createAndPinIndex(text)
                    }
                    else -> {
                        val legacy = legacyEntryFromPinned(pinned)
                            ?: throw IllegalStateException(
                                "The pinned message in this group is not a backup index " +
                                    "or DB backup, so the app will not replace your pin. " +
                                    "Your backup was uploaded and kept; unpin that message " +
                                    "in Telegram (or pin the backup index), then push the " +
                                    "backup again to finish indexing."
                            )
                        val merged = mergeEntries(listOf(legacy), preserved)
                        preserved = merged
                        val text = buildIndexText(merged)
                        if (text.length > INDEX_TEXT_LIMIT) return false
                        createAndPinIndex(text)
                    }
                }

                // Verify: the pinned message must now be an index holding
                // every entry we merged, at least as new as we wrote.
                val verifyPinned = telegramApi.getChat(settings.botToken, settings.chatId)
                    .optJSONObject("pinned_message")
                val verifyEntries = parseIndexText(verifyPinned?.optString("text"))
                if (verifyEntries != null) {
                    val byKey = verifyEntries.associateBy { it.key }
                    val complete = preserved.all { wanted ->
                        val found = byKey[wanted.key]
                        found != null && found.timestamp >= wanted.timestamp &&
                            (wanted.key != own.key || found.messageId == own.messageId)
                    }
                    if (complete) {
                        // Bot API has no compare-and-swap: a phone that read
                        // the index before our edit could still overwrite it
                        // a moment later. Wait briefly and re-verify so the
                        // common overlap is caught and re-merged here; any
                        // entry still lost after that is self-healed by that
                        // phone's next push (repairIndexIfNeeded re-adds it).
                        delay(1200L)
                        val recheck = parseIndexText(
                            telegramApi.getChat(settings.botToken, settings.chatId)
                                .optJSONObject("pinned_message")?.optString("text")
                        )
                        val recheckByKey = recheck?.associateBy { it.key }.orEmpty()
                        val stillComplete = preserved.all { wanted ->
                            val found = recheckByKey[wanted.key]
                            found != null && found.timestamp >= wanted.timestamp &&
                                (wanted.key != own.key || found.messageId == own.messageId)
                        }
                        if (stillComplete) return true
                        preserved = mergeEntries(recheck.orEmpty(), preserved)
                        Log.w(TAG, "Index entry lost to a racing push on attempt $attempt; re-merging.")
                        continue
                    }
                    // Someone raced us and an entry was lost/rolled back:
                    // union what is there now with what we preserved and
                    // merge again.
                    preserved = mergeEntries(verifyEntries, preserved)
                    Log.w(TAG, "Index verify incomplete on attempt $attempt; re-merging.")
                } else {
                    Log.w(TAG, "Pinned message is not the index after write on attempt $attempt.")
                }
            } catch (e: IllegalStateException) {
                throw e
            } catch (e: TelegramException) {
                if (e.isAuthOrChatPermanent) throw e
                Log.w(TAG, "Index update attempt $attempt failed: ${e.message}")
            } catch (e: Exception) {
                Log.w(TAG, "Index update attempt $attempt failed: ${e.message}")
            }
            if (attempt < INDEX_MERGE_ATTEMPTS) delay(600L * attempt)
        }
        return false
    }

    /**
     * Locates and downloads THIS device's snapshot for restore.
     *
     * Discovery order: pinned index entry for this device -> legacy pinned
     * snapshot document. Index entries are fetched by forwarding the
     * snapshot message within the group, which mints a file_id the acting
     * bot can download (Bot API has no get-message-by-id); only the
     * temporary forwarded copy created here is deleted afterwards.
     *
     * @param botToken acting bot (the new bot during migration, which is
     * why legacy snapshots are also forwarded when [forceForward] is set:
     * a document file_id from the pinned message is only valid for the bot
     * that originally received it).
     * @throws Exception with user-readable guidance when no usable snapshot
     * for this device can be found. Another device's snapshot is never
     * downloaded.
     */
    fun discoverOwnSnapshot(
        telegramApi: TelegramApi,
        botToken: String,
        chatId: String,
        settings: SettingsManager,
        forceForward: Boolean = false
    ): DiscoveredSnapshot {
        val chat = telegramApi.getChat(botToken, chatId)
        val pinned = chat.optJSONObject("pinned_message")
            ?: throw Exception(
                "No pinned message found in the group. Use 'Backup DB' on the old " +
                    "phone first so it creates the pinned backup index, then restore."
            )

        val indexEntries = parseIndexText(pinned.optString("text"))
        if (indexEntries != null) {
            val ownKey = ownEntry(settings, 0L, 0L, "").key
            val entry = indexEntries.firstOrNull { it.key == ownKey }
                ?: throw Exception(
                    if (settings.deviceName.isEmpty())
                        "The pinned backup index has no entry for an unnamed device " +
                            "(entries: ${describeEntries(indexEntries)}). Set this phone's " +
                            "Device name in Settings to match the old phone, or push a " +
                            "backup from this phone first."
                    else
                        "The pinned backup index has no entry for \"${settings.deviceName}\" " +
                            "(entries: ${describeEntries(indexEntries)}). Check the Device " +
                            "name in Settings matches the old phone exactly, or push a " +
                            "backup from this phone first."
                )
            assertBackupFileBelongsToThisDevice(entry.fileName, settings)
            val bytes = downloadSnapshotByMessageId(
                telegramApi, botToken, chatId, entry.messageId
            )
            return DiscoveredSnapshot(bytes, entry.messageId, entry.fileName, viaIndex = true)
        }

        val document = pinned.optJSONObject("document")
            ?: throw Exception(
                "The pinned message in this group is not a backup index or backup " +
                    "file. Pin the backup index message (or push a backup so the app " +
                    "creates it), then restore again."
            )
        val fileName = document.optString("file_name", "")
        assertBackupFileBelongsToThisDevice(fileName, settings)
        val messageId = pinned.optLong("message_id", 0L)
        val bytes = if (forceForward) {
            if (messageId <= 0L) throw Exception("Pinned backup message has no message ID.")
            downloadSnapshotByMessageId(telegramApi, botToken, chatId, messageId)
        } else {
            telegramApi.downloadFile(botToken, document.getString("file_id"))
        }
        return DiscoveredSnapshot(bytes, messageId, fileName, viaIndex = false)
    }

    /**
     * Cross-device media restore (3.2.6): lists the OTHER devices in the
     * pinned index (this device's own entry excluded). Read-only — the
     * index, every snapshot and this device's tracking state are untouched.
     *
     * @throws Exception with user-readable guidance when there is no index
     * to list from (nothing pinned, legacy pinned snapshot, unrelated pin).
     * An empty list means the index exists but holds no other device.
     */
    fun listOtherDeviceEntries(
        telegramApi: TelegramApi,
        botToken: String,
        chatId: String,
        settings: SettingsManager
    ): List<IndexEntry> {
        val pinned = telegramApi.getChat(botToken, chatId).optJSONObject("pinned_message")
            ?: throw Exception(
                "No pinned backup index found in the group. Push a backup " +
                    "(Backup DB) from each phone first so the index lists them, " +
                    "then try again."
            )
        val entries = parseIndexText(pinned.optString("text"))
            ?: throw Exception(
                if (legacyEntryFromPinned(pinned) != null)
                    "This group still has a legacy pinned backup instead of the " +
                        "backup index. Push a backup (Backup DB) from the other " +
                        "phone once to create the index, then try again."
                else
                    "The pinned message in this group is not a backup index. " +
                        "Pin the backup index message (or push a backup so the " +
                        "app creates it), then try again."
            )
        val ownKey = ownEntry(settings, 0L, 0L, "").key
        return entries.filter { it.key != ownKey }
            .sortedBy { it.device.lowercase() }
    }

    /**
     * Downloads the snapshot named by an index [entry] for the explicit
     * cross-device media restore. Unlike [discoverOwnSnapshot] this is
     * only called after the user deliberately picked that device, so the
     * own-device asserts do not apply; the caller verifies the snapshot's
     * device tag matches [entry] and never imports its history or any
     * legacy key it may carry. Only the temporary forwarded copy is
     * deleted; the other device's snapshot is never touched.
     */
    fun fetchSnapshotForEntry(
        telegramApi: TelegramApi,
        botToken: String,
        chatId: String,
        entry: IndexEntry
    ): DiscoveredSnapshot {
        val bytes = downloadSnapshotByMessageId(telegramApi, botToken, chatId, entry.messageId)
        return DiscoveredSnapshot(bytes, entry.messageId, entry.fileName, viaIndex = true)
    }

    /**
     * Parses and validates every history entry of a decoded snapshot.
     * Shared by the cross-device restore job (DownloadWorker) so its
     * validation matches the own-restore picker exactly. Throws on the
     * first malformed entry; nothing is applied by this function.
     */
    fun parseHistoryEntries(backupJson: JSONObject): List<Pair<UploadedFile, List<FilePart>>> {
        val array = backupJson.getJSONArray("history")
        return (0 until array.length()).map { parseHistoryEntry(array.getJSONObject(it)) }
    }

    private fun parseHistoryEntry(obj: JSONObject): Pair<UploadedFile, List<FilePart>> {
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
            isDownloaded = true,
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

    private fun describeEntries(entries: List<IndexEntry>): String =
        if (entries.isEmpty()) "none"
        else entries.joinToString(", ") { it.device.ifEmpty { "(unnamed)" } }

    /**
     * Downloads a snapshot document by message_id via a temporary forward
     * inside the same group. The forwarded copy created here is deleted in
     * all paths; the original snapshot is never touched.
     */
    private fun downloadSnapshotByMessageId(
        telegramApi: TelegramApi,
        botToken: String,
        chatId: String,
        messageId: Long
    ): ByteArray {
        var forwardedId = 0L
        try {
            val forwarded = telegramApi.forwardMessage(botToken, chatId, chatId, messageId)
            forwardedId = forwarded.optLong("message_id", 0L)
            val fileId = telegramApi.extractFileId(forwarded)
                ?: throw Exception(
                    "The indexed backup message ($messageId) has no downloadable file. " +
                        "It may have been deleted in Telegram; push a fresh backup from " +
                        "the old phone, then restore."
                )
            return telegramApi.downloadFile(botToken, fileId)
        } catch (e: TelegramException) {
            if (e.message?.contains("message to forward not found", true) == true) {
                throw Exception(
                    "The indexed backup message ($messageId) no longer exists in the " +
                        "group. Push a fresh backup from the old phone, then restore."
                )
            }
            throw e
        } finally {
            if (forwardedId > 0L) {
                val deleted = telegramApi.deleteMessage(botToken, chatId, forwardedId)
                if (!deleted) {
                    Log.w(TAG, "Could not delete temporary forwarded snapshot copy $forwardedId.")
                }
            }
        }
    }

    /**
     * Device slug embedded in a DB-backup filename, or null for a legacy
     * backup pushed before multi-device support (no device segment).
     */
    fun deviceSlugFromBackupFileName(fileName: String): String? {
        val match = Regex("^TGxDParadox_DbBackup_(.+)_\\d+\\.(json|enc)$").matchEntire(fileName.trim())
            ?: return null
        return match.groupValues[1]
    }

    /**
     * Multi-device restore guard. A snapshot may only be restored when its
     * device tag and this phone's device name agree exactly:
     *  - both named and different: another phone's history, blocked;
     *  - this phone named, snapshot untagged: cannot prove it is ours,
     *    blocked;
     *  - this phone unnamed, snapshot tagged: it belongs to a named phone,
     *    blocked;
     *  - both unnamed, or the same name: allowed.
     *
     * @throws Exception with a user-readable explanation on mismatch.
     */
    fun assertBackupBelongsToThisDevice(backupJson: JSONObject, settings: SettingsManager) {
        val mine = settings.deviceName
        val theirs = SettingsManager.sanitizeDeviceName(backupJson.optString("device", ""))
        when {
            mine.isEmpty() && theirs.isEmpty() -> return
            mine.isNotEmpty() && theirs.equals(mine, ignoreCase = true) -> return
            mine.isNotEmpty() && theirs.isEmpty() -> throw Exception(
                "This backup has no device tag, so it cannot be verified as belonging to " +
                    "\"$mine\" and will not be restored. Push a backup from \"$mine\" so " +
                    "the pinned index lists it, then try again. If this untagged backup " +
                    "is really yours from before you set a device name, clear the Device " +
                    "name in Settings, restore it, then set the name again."
            )
            mine.isEmpty() && theirs.isNotEmpty() -> throw Exception(
                "This backup belongs to device \"$theirs\", but this phone has no device " +
                    "name set, so it will not be restored. Set this phone's Device name " +
                    "to \"$theirs\" in Settings if this is the same phone."
            )
            else -> throw Exception(
                "This backup belongs to device \"$theirs\", not \"$mine\". " +
                    "Check the Device name in Settings, or clear it if you really " +
                    "want to restore this backup."
            )
        }
    }

    /**
     * Filename-level version of [assertBackupBelongsToThisDevice] for the
     * index/legacy discovery paths, so another device's snapshot is
     * rejected before it is even downloaded/forwarded. The JSON-level
     * assert remains the authoritative check after download.
     */
    fun assertBackupFileBelongsToThisDevice(fileName: String, settings: SettingsManager) {
        val mine = settings.deviceName
        val slug = deviceSlugFromBackupFileName(fileName)
        when {
            mine.isEmpty() && slug == null -> return
            mine.isNotEmpty() && slug == SettingsManager.deviceNameSlug(mine) -> return
            mine.isNotEmpty() && slug == null -> throw Exception(
                "This backup has no device tag, so it cannot be verified as belonging " +
                    "to \"$mine\". Push a backup from \"$mine\" so the pinned index " +
                    "lists it, then try again. If this untagged backup is really yours " +
                    "from before you set a device name, clear the Device name in " +
                    "Settings, restore it, then set the name again."
            )
            mine.isEmpty() && slug != null -> throw Exception(
                "This backup belongs to a named device ($slug), but this phone has " +
                    "no device name set. Set this phone's Device name in Settings " +
                    "if this is the same phone."
            )
            else -> throw Exception(
                "This backup belongs to another device ($slug), not \"$mine\". " +
                    "Check the Device name in Settings and try again."
            )
        }
    }
}
