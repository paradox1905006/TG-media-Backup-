package com.dparadox.tgbackup.worker

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dparadox.tgbackup.MainActivity
import com.dparadox.tgbackup.TgBackupApplication
import com.dparadox.tgbackup.data.AppDatabase
import com.dparadox.tgbackup.data.DbBackupManager
import com.dparadox.tgbackup.data.FilePart
import com.dparadox.tgbackup.data.SettingsManager
import com.dparadox.tgbackup.data.UploadedFile
import com.dparadox.tgbackup.network.RateLimitException
import com.dparadox.tgbackup.network.TelegramApi
import com.dparadox.tgbackup.network.TelegramException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Recovers full backup history onto a NEW bot after the old bot was revoked
 * (or lost), without ever needing the old bot's token.
 *
 * The core trick: a Telegram file_id is only valid for the bot that
 * originally sent/received it — but the *message itself* survives in the
 * group forever, independent of which bot posted it. As long as the new bot
 * is currently a member/admin of the same chat, forwardMessage() re-posts
 * any old message and hands back a brand-new file_id that IS valid for the
 * new bot.
 *
 * Non-destructive ordering (3.2.4 hardening):
 *  1. Forward a message, write the DB row with the new file_id, and only
 *     then delete the old message. A crash/stop at any point leaves either
 *     the old message, the new copy, or both — never neither.
 *  2. Stopping, or migrating nothing, leaves the old snapshot pinned and
 *     the old bot/chat configured. Credentials switch only after at least
 *     one file migrated (or the history was empty) without being stopped.
 *  3. The old snapshot is deleted only after a fresh snapshot under the
 *     new bot has been pushed and pinned, and only when nothing was
 *     skipped (it is the only map to any skipped files' old messages).
 *  4. Re-running is idempotent: already-migrated success rows are kept,
 *     never overwritten with "failed" because their old message is gone.
 */
class MigrationWorker(
    private val appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "MigrationWorker"
        private const val NOTIFICATION_ID = 1003
        private const val STEP_DELAY_MS = 900L
        private const val MAX_RETRIES = 4

        const val KEY_NEW_BOT_TOKEN = "new_bot_token"
        const val KEY_CHAT_ID            = "chat_id"
        const val KEY_MANUAL_BACKUP_PATH = "manual_backup_path" // optional: local file path if auto-discovery isn't used

        const val KEY_RESULT_MIGRATED = "migrated_count"
        const val KEY_RESULT_SKIPPED  = "skipped_count"
        const val KEY_RESULT_ERROR    = "error_message"
    }

    /** Fatal migration problem: abort without switching bot or deleting the old snapshot. */
    private class MigrationAbortException(message: String) : Exception(message)

    private val settings = SettingsManager(appContext)
    private val db = AppDatabase.getInstance(appContext)
    private val dao = db.uploadedFileDao()
    private val filePartDao = db.filePartDao()
    private val telegramApi = TelegramApi(appContext.contentResolver)

    // Per-run topic cache + remembered creation failures (no API spam).
    private val topicCache = mutableMapOf<String, Int?>()
    private val topicFailures = mutableSetOf<String>()

    override suspend fun doWork(): Result {
        // Serialize with sync/download/DB-backup workers (WorkerLocks):
        // a sync running mid-migration would upload with the old bot while
        // history is being rewritten underneath it.
        if (!WorkerLocks.mutex.tryLock()) {
            Log.d(TAG, "Another backup worker is running; retrying migration later.")
            return Result.retry()
        }
        try {
            return withContext(Dispatchers.IO) { runMigration() }
        } finally {
            WorkerLocks.mutex.unlock()
        }
    }

    private suspend fun runMigration(): Result {
        val newBotToken = inputData.getString(KEY_NEW_BOT_TOKEN)?.trim().orEmpty()
        val rawChatId   = inputData.getString(KEY_CHAT_ID)?.trim().orEmpty()
        val manualPath  = inputData.getString(KEY_MANUAL_BACKUP_PATH)

        if (newBotToken.isBlank() || rawChatId.isBlank()) {
            return Result.failure(workDataOf(KEY_RESULT_ERROR to "New bot token and chat ID are required."))
        }
        val chatId = telegramApi.formatChatId(rawChatId)

        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TGxDParadox:MigrationWakeLock")

        try {
            wakeLock.acquire(6 * 60 * 60 * 1000L)
            try {
                setForeground(createForegroundInfo("Locating old backup...", 0, 0))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to set foreground at start: ${e.message}")
            }

            // 1. Verify the new bot can actually see this chat before doing anything else.
            try {
                telegramApi.getMe(newBotToken)
            } catch (e: Exception) {
                return Result.failure(workDataOf(KEY_RESULT_ERROR to "Couldn't verify the new bot token: ${e.message}"))
            }

            // 2. Get the backup JSON — manual file takes priority if the user supplied one.
            val (jsonString, oldBackupMessageId) = if (!manualPath.isNullOrBlank()) {
                val file = File(manualPath)
                if (!file.exists()) {
                    return Result.failure(workDataOf(KEY_RESULT_ERROR to "Imported backup file not found."))
                }
                val decoded = try {
                    DbBackupManager.decodeDownloaded(file.readBytes(), settings)
                } catch (e: Exception) {
                    return Result.failure(workDataOf(KEY_RESULT_ERROR to (e.message ?: "Could not read the imported backup file.")))
                }
                decoded to null
            } else {
                try {
                    discoverOldBackup(newBotToken, chatId)
                } catch (e: MigrationAbortException) {
                    return Result.failure(workDataOf(KEY_RESULT_ERROR to (e.message ?: "Backup belongs to another device.")))
                } ?: return Result.failure(workDataOf(
                    KEY_RESULT_ERROR to "No DB backup found via the pinned index in this chat. Add the new bot as admin first, " +
                        "or import the backup .json file manually below."
                ))
            }

            // Multi-device: refuse another phone's snapshot (manual import
            // included) instead of migrating/deleting its history.
            try {
                DbBackupManager.assertBackupBelongsToThisDevice(JSONObject(jsonString), settings)
            } catch (e: Exception) {
                return Result.failure(workDataOf(KEY_RESULT_ERROR to (e.message ?: "Backup belongs to another device.")))
            }

            val history = try {
                JSONObject(jsonString).getJSONArray("history")
            } catch (e: Exception) {
                return Result.failure(workDataOf(KEY_RESULT_ERROR to "Backup file is corrupted or not valid JSON."))
            }

            // 3. Re-link every file (and every split-file chunk) to the new bot.
            var migrated = 0
            var skipped = 0
            val total = history.length()

            for (i in 0 until total) {
                if (isStopped) break
                val entry = history.getJSONObject(i)
                try {
                    setForeground(createForegroundInfo("Migrating file ${i + 1}/$total", i + 1, total))
                    setProgress(workDataOf("progress_current" to i + 1, "progress_total" to total))
                } catch (ignored: Exception) {}

                when (migrateEntry(entry, i, newBotToken, chatId)) {
                    true -> migrated++
                    false -> skipped++
                }
                delay(STEP_DELAY_MS)
            }

            // Stopped mid-migration: keep the old snapshot and old bot/chat
            // configured. Already-migrated rows stay valid for a re-run.
            if (isStopped) {
                return Result.failure(workDataOf(
                    KEY_RESULT_ERROR to "Migration was stopped after $migrated of $total file(s). " +
                        "The old backup and bot settings were kept; run migration again to continue.",
                    KEY_RESULT_MIGRATED to migrated,
                    KEY_RESULT_SKIPPED to skipped
                ))
            }

            // Nothing migrated out of a non-empty history: switching bots
            // would strand the backup. Keep everything as it was.
            if (total > 0 && migrated == 0) {
                return Result.failure(workDataOf(
                    KEY_RESULT_ERROR to "No files could be migrated ($skipped skipped). " +
                        "The old backup and bot settings were kept. Make sure the new bot " +
                        "is an admin in the group and the old messages still exist.",
                    KEY_RESULT_MIGRATED to migrated,
                    KEY_RESULT_SKIPPED to skipped
                ))
            }

            // 4. Switch the app over to the new bot. Topic cache is keyed by
            // chat, so it stays valid for a same-chat migration; a different
            // chat invalidates it. Snapshot tracking always resets so the
            // fresh push is not hash-skipped.
            val previousChatId = telegramApi.formatChatId(settings.chatId)
            settings.botToken = newBotToken
            settings.chatId = chatId
            if (previousChatId != chatId) settings.clearTopicCache()
            settings.resetSnapshotTracking()

            // 5. Push a fresh snapshot under the new bot and merge it into
            // the pinned index. The old snapshot is kept, never deleted.
            try {
                setForeground(createForegroundInfo("Pushing fresh backup under new bot...", total, total))
            } catch (ignored: Exception) {}
            var freshSnapshotPushed = false
            try {
                freshSnapshotPushed = DbBackupManager.pushBackup(
                    telegramApi, settings, dao, filePartDao,
                    captionPrefix = "Post-Migration Database Backup",
                    force = true
                )
            } catch (e: Exception) {
                Log.e(TAG, "Post-migration backup push failed (migration itself still succeeded)", e)
            }

            // Snapshots are never auto-deleted: the old snapshot stays in
            // the group as a safety net even after a fully successful
            // migration. The fresh push merged this device's new entry
            // into the pinned index, preserving other devices' entries.
            if (oldBackupMessageId != null) {
                Log.i(
                    TAG,
                    "Keeping old snapshot message $oldBackupMessageId " +
                        "(fresh push=$freshSnapshotPushed, skipped=$skipped); " +
                        "snapshots are never auto-deleted."
                )
            }

            return Result.success(workDataOf(KEY_RESULT_MIGRATED to migrated, KEY_RESULT_SKIPPED to skipped))
        } catch (e: MigrationAbortException) {
            Log.e(TAG, "Migration aborted: ${e.message}")
            return Result.failure(workDataOf(KEY_RESULT_ERROR to (e.message ?: "Migration aborted.")))
        } catch (e: Exception) {
            Log.e(TAG, "Migration failed", e)
            return Result.failure(workDataOf(KEY_RESULT_ERROR to (e.message ?: "Unknown error")))
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    /**
     * Migrates one history entry. Returns true if the entry now has a
     * usable new-bot record (including "already migrated on a previous
     * run"), false if it was skipped.
     *
     * Ordering invariant: old messages are deleted only after the DB row
     * (and, for split files, the full part map) pointing at the forwarded
     * copies has been written.
     */
    private suspend fun migrateEntry(
        entry: JSONObject,
        index: Int,
        newBotToken: String,
        chatId: String
    ): Boolean {
        val hash   = entry.optString("h")
        val status = entry.optString("s")
        val oldMid = entry.optLong("mid", 0L)
        val isSplit = entry.optBoolean("split", false)
        val folderName = entry.optString("fold")
        val existing = if (hash.isNotBlank()) dao.getByHash(hash) else null
        val existingSuccess = existing?.status == "success"

        if (status != "success" || oldMid <= 0L || hash.isBlank()) {
            // Nothing was actually on Telegram for this record (e.g. a
            // locally-failed upload) — carry it over as "failed" so a
            // normal sync retries it from the device, if still present.
            // Never overwrite an existing success row on a re-run.
            if (!existingSuccess) {
                dao.insert(UploadedFile(
                    hash = hash.ifBlank { "unknown_$index" },
                    filePath = "",
                    fileName = entry.optString("name", "unknown"),
                    fileSize = entry.optLong("sz", 0L),
                    uploadDate = System.currentTimeMillis(),
                    telegramMessageId = 0,
                    status = "failed",
                    mimeType = entry.optString("mt", "application/octet-stream"),
                    folderName = folderName,
                    dateModified = 0
                ))
            }
            return existingSuccess
        }

        val threadId = getOrCreateTopic(newBotToken, chatId, folderName)

        return if (isSplit) {
            migrateSplitEntry(entry, hash, folderName, existing, newBotToken, chatId, threadId)
        } else {
            migrateSingleEntry(entry, hash, oldMid, folderName, existing, newBotToken, chatId, threadId)
        }
    }

    private suspend fun migrateSingleEntry(
        entry: JSONObject,
        hash: String,
        oldMid: Long,
        folderName: String,
        existing: UploadedFile?,
        newBotToken: String,
        chatId: String,
        threadId: Int?
    ): Boolean {
        val relinked = migrateOneMessage(newBotToken, chatId, oldMid, threadId)
        if (relinked == null) {
            // Old message gone/inaccessible. If a previous run already
            // migrated this file, its success row is the copy that counts:
            // keep it instead of overwriting with "failed".
            if (existing?.status == "success" && existing.telegramFileId.isNotBlank()) {
                Log.d(TAG, "Hash $hash was already migrated; keeping its existing record.")
                return true
            }
            Log.w(TAG, "Message $oldMid (hash=$hash) could not be forwarded; marking failed for retry.")
            dao.insert(UploadedFile(
                hash = hash, filePath = "", fileName = entry.optString("name"),
                fileSize = entry.optLong("sz", 0L), uploadDate = System.currentTimeMillis(),
                telegramMessageId = 0, status = "failed", mimeType = entry.optString("mt"),
                folderName = folderName, dateModified = 0
            ))
            return false
        }

        // DB row first, old-message deletion only after it is durable.
        dao.insert(UploadedFile(
            hash = hash,
            filePath = "",
            fileName = entry.optString("name"),
            fileSize = entry.optLong("sz", 0L),
            uploadDate = System.currentTimeMillis(),
            telegramMessageId = relinked.first,
            telegramFileId = relinked.second,
            status = "success",
            mimeType = entry.optString("mt"),
            folderName = folderName,
            dateModified = 0
        ))
        filePartDao.deletePartsForHash(hash)
        if (oldMid != relinked.first) {
            telegramApi.deleteMessage(newBotToken, chatId, oldMid)
        }
        // Clean up a forwarded copy left by an earlier interrupted run.
        val previousMigratedMid = existing?.telegramMessageId ?: 0L
        if (previousMigratedMid > 0 && previousMigratedMid != relinked.first &&
            previousMigratedMid != oldMid
        ) {
            telegramApi.deleteMessage(newBotToken, chatId, previousMigratedMid)
        }
        return true
    }

    private suspend fun migrateSplitEntry(
        entry: JSONObject,
        hash: String,
        folderName: String,
        existing: UploadedFile?,
        newBotToken: String,
        chatId: String,
        threadId: Int?
    ): Boolean {
        val oldParts = entry.optJSONArray("parts")
        if (oldParts == null || oldParts.length() == 0) {
            Log.w(TAG, "Split file '$hash' has no part list in the backup; skipping.")
            return existing?.status == "success" && isSplitComplete(hash)
        }

        // Validate the part set before forwarding anything: a partial set
        // can never restore, and forwarding some chunks only orphans copies.
        val declaredTotal = (0 until oldParts.length())
            .map { oldParts.getJSONObject(it).optInt("tp", oldParts.length()) }
            .toSet()
        val indices = (0 until oldParts.length())
            .map { oldParts.getJSONObject(it).optInt("pi", it) }
            .toSet()
        if (declaredTotal.size != 1 || declaredTotal.first() != oldParts.length() ||
            indices != (0 until oldParts.length()).toSet()
        ) {
            Log.w(TAG, "Split file '$hash' has an incomplete part list in the backup; skipping.")
            return existing?.status == "success" && isSplitComplete(hash)
        }

        val newParts = mutableListOf<FilePart>()
        val oldPartMessageIds = mutableListOf<Long>()
        for (pi in 0 until oldParts.length()) {
            if (isStopped) return false
            val part = oldParts.getJSONObject(pi)
            val partOldMid = part.optLong("mid", 0L)
            val relinked = migrateOneMessage(newBotToken, chatId, partOldMid, threadId)
            if (relinked == null) {
                // Whole-or-nothing: no DB rows written, no old part deleted.
                // A complete set from a previous run still counts.
                if (existing?.status == "success" && isSplitComplete(hash)) {
                    Log.d(TAG, "Split hash $hash was already migrated; keeping its existing parts.")
                    return true
                }
                Log.w(TAG, "Split file '$hash' part ${pi + 1} could not be forwarded; skipping whole file.")
                return false
            }
            newParts += FilePart(
                hash = hash,
                partIndex = part.optInt("pi", pi),
                totalParts = part.optInt("tp", oldParts.length()),
                telegramMessageId = relinked.first,
                telegramFileId = relinked.second,
                partSize = part.optLong("ps", 0L)
            )
            if (partOldMid > 0) oldPartMessageIds += partOldMid
            delay(STEP_DELAY_MS)
        }

        // Persist the full part map + parent row first; only then delete
        // the old chunk messages.
        val previousPartMessageIds = filePartDao.getPartsForHash(hash)
            .map { it.telegramMessageId }.toSet()
        filePartDao.deletePartsForHash(hash)
        filePartDao.insertAll(newParts)
        dao.insert(UploadedFile(
            hash = hash,
            filePath = "",
            fileName = entry.optString("name"),
            fileSize = entry.optLong("sz", 0L),
            uploadDate = System.currentTimeMillis(),
            telegramMessageId = newParts.first().telegramMessageId,
            telegramFileId = "",
            status = "success",
            mimeType = entry.optString("mt"),
            folderName = folderName,
            dateModified = 0,
            isSplit = true
        ))
        val newMessageIds = newParts.map { it.telegramMessageId }.toSet()
        (oldPartMessageIds.toSet() + previousPartMessageIds)
            .filter { it > 0 && it !in newMessageIds }
            .forEach { telegramApi.deleteMessage(newBotToken, chatId, it) }
        return true
    }

    private suspend fun isSplitComplete(hash: String): Boolean {
        val parts = filePartDao.getPartsForHash(hash)
        if (parts.isEmpty()) return false
        val total = parts.first().totalParts
        if (total <= 0 || parts.size != total) return false
        if (parts.any { it.totalParts != total || it.telegramFileId.isBlank() }) return false
        return parts.map { it.partIndex }.toSet() == (0 until total).toSet()
    }

    /**
     * Finds this device's DB snapshot with the new bot via the pinned
     * backup index (a legacy pinned snapshot document also works) and
     * downloads it by forwarding, which mints a new-bot-readable file_id.
     * Returns (jsonContent, oldMessageId), or null if nothing usable was
     * found. The original snapshot is NEVER deleted by migration; it stays
     * in the group as a safety net.
     *
     * @throws MigrationAbortException if the indexed/pinned snapshot
     * belongs to another device or cannot be decrypted, with a readable
     * reason.
     */
    private fun discoverOldBackup(newBotToken: String, chatId: String): Pair<String, Long>? {
        val discovered = try {
            DbBackupManager.discoverOwnSnapshot(
                telegramApi, newBotToken, chatId, settings, forceForward = true
            )
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            // Device-mismatch and decrypt failures are real answers the
            // user must see, not a generic "not found".
            if (msg.contains("belongs to", true) || msg.contains("device tag", true) ||
                msg.contains("encrypted", true) || msg.contains("no entry for", true)
            ) {
                throw MigrationAbortException(msg)
            }
            Log.w(TAG, "Auto-discovery of old backup failed: $msg")
            return null
        }
        val json = try {
            DbBackupManager.decodeDownloaded(discovered.bytes, settings)
        } catch (e: Exception) {
            throw MigrationAbortException(e.message ?: "Could not decrypt the indexed backup.")
        }
        return json to discovered.messageId
    }

    /**
     * Forwards [oldMessageId] with the new bot to obtain a fresh
     * (new-bot-valid) message_id + file_id. Does NOT delete the old
     * message: callers delete it only after the DB row pointing at the
     * forwarded copy has been written. Returns null if the message is
     * gone/inaccessible.
     *
     * @throws MigrationAbortException on auth/chat permanent errors, where
     * every remaining file would fail the same way.
     */
    private suspend fun migrateOneMessage(
        newBotToken: String,
        chatId: String,
        oldMessageId: Long,
        threadId: Int? = null
    ): Pair<Long, String>? {
        if (oldMessageId <= 0L) return null
        for (attempt in 0 until MAX_RETRIES) {
            if (isStopped) return null
            try {
                val forwarded = telegramApi.forwardMessage(newBotToken, chatId, chatId, oldMessageId, threadId)
                val fileId = telegramApi.extractFileId(forwarded) ?: return null
                val newMessageId = forwarded.optLong("message_id", 0L)
                if (newMessageId <= 0L) return null
                return newMessageId to fileId
            } catch (e: RateLimitException) {
                delay(e.retryAfterSeconds * 1000L + 500L)
            } catch (e: TelegramException) {
                if (e.isAuthOrChatPermanent) {
                    throw MigrationAbortException(
                        "Telegram rejected the new bot or chat (${e.message}). " +
                            "Migration stopped; the old backup and bot settings were kept."
                    )
                }
                if (e.isPermanent) {
                    Log.w(TAG, "Message $oldMessageId cannot be forwarded: ${e.message}")
                    return null
                }
                delay(backoffMs(attempt))
            } catch (e: Exception) {
                delay(backoffMs(attempt))
            }
        }
        return null
    }

    private fun backoffMs(attempt: Int): Long =
        (Math.pow(2.0, attempt.toDouble()) * 1500L).toLong().coerceAtMost(30_000L)

    /**
     * Resolves the SAME forum topic the file originally lived in — topic IDs
     * belong to the chat/forum itself, not to whichever bot posted into them,
     * so the chat-keyed folder-to-topic cache built by the old bot is still
     * valid for the new one in the same chat. Creation is attempted at most
     * once per folder per run; failure falls back to General for that folder
     * (migration's job is preserving data), except auth/chat errors, which
     * abort the migration.
     */
    private fun getOrCreateTopic(botToken: String, chatId: String, folderName: String): Int? {
        if (topicCache.containsKey(folderName)) return topicCache[folderName]
        if (folderName in topicFailures) return null

        val baseFolderName = if (folderName.isBlank() || folderName == "Root") "General Media" else folderName
        val safeFolderName = SettingsManager.topicNameFor(settings.deviceName, baseFolderName)

        settings.getTopicId(safeFolderName, chatId)?.let {
            topicCache[folderName] = it
            return it
        }

        return try {
            val id = telegramApi.createForumTopic(botToken, chatId, safeFolderName)
            settings.saveTopicId(safeFolderName, chatId, id)
            topicCache[folderName] = id
            id
        } catch (e: TelegramException) {
            if (e.isAuthOrChatPermanent) {
                throw MigrationAbortException(
                    "Telegram rejected the new bot or chat (${e.message}). " +
                        "Migration stopped; the old backup and bot settings were kept."
                )
            }
            Log.w(TAG, "Topic creation failed for '$safeFolderName' during migration: ${e.message}")
            topicFailures += folderName
            topicCache[folderName] = null
            null
        } catch (e: Exception) {
            Log.w(TAG, "Topic creation failed for '$safeFolderName' during migration: ${e.message}")
            topicFailures += folderName
            topicCache[folderName] = null
            null
        }
    }

    private fun createForegroundInfo(message: String, progress: Int, maxProgress: Int): ForegroundInfo {
        val intent = Intent(appContext, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(appContext, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val notification: Notification = NotificationCompat.Builder(appContext, TgBackupApplication.NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Migrating to New Bot")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .apply { if (maxProgress > 0) setProgress(maxProgress, progress, false) else setProgress(0, 0, true) }
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }
}
