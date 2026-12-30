package com.dparadox.tgbackup.worker

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import com.dparadox.tgbackup.data.EncryptionUtils
import com.dparadox.tgbackup.data.FilePart
import com.dparadox.tgbackup.data.FileSyncEngine
import com.dparadox.tgbackup.data.SettingsManager
import com.dparadox.tgbackup.data.UploadedFile
import com.dparadox.tgbackup.network.RateLimitException
import com.dparadox.tgbackup.network.TelegramApi
import com.dparadox.tgbackup.network.TelegramException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.security.MessageDigest

class SyncWorker(
    private val appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "SyncWorker"
        private const val NOTIFICATION_ID = 1001
        private const val UPLOAD_DELAY_MS = 1_200L
        private const val MAX_RETRIES = 5

        // WorkManager progress keys (read from Settings/Dashboard to show a
        // live upload % instead of just an indeterminate spinner).
        const val KEY_PROGRESS_CURRENT = "progress_current"
        const val KEY_PROGRESS_TOTAL   = "progress_total"
        const val KEY_PROGRESS_PHASE   = "progress_phase" // "scanning" | "uploading"
    }

    /** Fatal run-level problem (bad token/chat, topic creation denied): abort, do not scatter files. */
    private class SyncAbortException(message: String) : Exception(message)

    /** The file changed between scanning and uploading; its record must not claim the scanned hash. */
    private class FileChangedException(message: String) : Exception(message)

    private val settings = SettingsManager(appContext)
    private val db = AppDatabase.getInstance(appContext)
    private val dao = db.uploadedFileDao()
    private val filePartDao = db.filePartDao()
    private val telegramApi = TelegramApi(appContext.contentResolver)
    private val fileSyncEngine = FileSyncEngine(appContext)

    // Per-run topic resolution cache. A folder whose topic creation failed
    // is remembered for the whole run instead of retrying creation (API
    // spam) for every file in it.
    private val topicCache = mutableMapOf<String, Int?>()
    private var topicsNotEnabledForRun = false

    override suspend fun doWork(): Result {
        if (!settings.isConfigured()) return Result.success()
        if (settings.wifiOnly && !isOnWifi()) return Result.success()
        // Quiet-hours window only applies to the periodic (scheduled) worker,
        // never to a manually-triggered "Start Sync" (unique work name "tg_sync_now"
        // is a OneTimeWorkRequest the user tapped, so let it through immediately).
        if (settings.quietHoursEnabled && tags.contains("periodic") && !settings.isWithinQuietHours()) {
            Log.d(TAG, "Outside quiet-hours backup window, skipping this scheduled run.")
            return Result.success()
        }

        // Serialize with download/migration/DB-backup workers (WorkerLocks):
        // overlapping mutating runs duplicate uploads and race snapshots.
        if (!WorkerLocks.mutex.tryLock()) {
            Log.d(TAG, "Another backup worker is running; retrying sync later.")
            return Result.retry()
        }

        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TGxDParadox:SyncWakeLock")

        try {
            wakeLock.acquire(6 * 60 * 60 * 1000L)
            try {
                setForeground(createForegroundInfo("Initializing full sync...", 0, 0))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to set foreground at start: ${e.message}")
            }
            runSync()
            if (!isStopped) backupDatabaseToCloud()
            return Result.success()
        } catch (e: SyncAbortException) {
            Log.e(TAG, "Sync aborted: ${e.message}")
            return Result.failure()
        } catch (e: TelegramException) {
            Log.e(TAG, "Sync failed", e)
            return if (e.isPermanent) Result.failure()
            else if (runAttemptCount < 3) Result.retry() else Result.failure()
        } catch (e: Exception) {
            Log.e(TAG, "Sync error", e)
            return if (runAttemptCount < 3) Result.retry() else Result.failure()
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
            WorkerLocks.mutex.unlock()
        }
    }

    /** Identity-checked hash shortcut: reuse a stored hash only on a unique verified match. */
    private suspend fun verifiedHash(
        size: Long,
        modified: Long,
        name: String,
        folder: String,
        uriString: String
    ): String? {
        val hashes = dao.findVerifiedHashes(size, modified, name, folder, uriString)
        return if (hashes.size == 1) hashes[0] else null
    }

    private suspend fun runSync() {
        val botToken = settings.botToken
        val chatId   = settings.chatId
        val asDoc    = settings.uploadAsDocument
        val fullSync = settings.fullDeviceSyncEnabled
        val watched  = settings.watchedFolderUris
        val watchedMusicFolders = settings.watchedMusicFolders.toSet()
        val encryptionEnabled = settings.encryptionEnabled
        val encryptionKey = settings.getEncryptionKey()

        val selectedHashes = db.selectedMediaDao().getAllSelectedSync().map { it.hash }.toSet()

        val allFiles = mutableListOf<FileSyncEngine.MediaFile>()
        val hashesFromWatchedFolders = mutableSetOf<String>()

        // 1. Scan System MediaStore
        val mediaStoreFiles = fileSyncEngine.scanAllMedia(
            onProgress = { scanned, total ->
                try {
                    setForeground(createForegroundInfo("Scanning storage: $scanned / $total", scanned, total))
                    setProgress(workDataOf(
                        KEY_PROGRESS_PHASE to "scanning",
                        KEY_PROGRESS_CURRENT to scanned,
                        KEY_PROGRESS_TOTAL to total
                    ))
                } catch (ignored: Exception) {}
            },
            verifiedDbLookup = { size, mod, name, folder, uri -> verifiedHash(size, mod, name, folder, uri) },
            includeAudio = settings.includeMusicBackup
        )
        allFiles.addAll(mediaStoreFiles)

        // Mark files from watched MediaStore folders
        val watchedSet = watched.toSet()
        mediaStoreFiles.forEach {
            if (it.folderName in watchedSet) {
                hashesFromWatchedFolders.add(it.hash)
            }
        }

        // 2. Scan Custom SAF Folders (if any)
        val customUris = watched.filter { it.startsWith("content://") }
        customUris.forEach { uriStr ->
            try {
                val safFiles = fileSyncEngine.scanSafFolder(
                    android.net.Uri.parse(uriStr),
                    verifiedDbLookup = { size, mod, name, folder, uri -> verifiedHash(size, mod, name, folder, uri) },
                    includeAudio = settings.includeMusicBackup
                )
                allFiles.addAll(safFiles)
                // All files in a watched SAF folder are included
                safFiles.forEach { hashesFromWatchedFolders.add(it.hash) }
            } catch (e: Exception) {
                Log.e(TAG, "SAF scan failed: $uriStr", e)
            }
        }

        // Music has its own auto/selective switch, independent of the photo &
        // video "Full Device Backup" toggle — mirrors the Folders screen's
        // auto-vs-manual model, just scoped to audio files. Selection can be
        // by whole folder (watchedMusicFolders) or by individual track hash.
        val autoBackupMusic = settings.autoBackupMusicEnabled
        val filteredFiles = allFiles.filter { file ->
            if (file.mimeType.startsWith("audio/")) {
                autoBackupMusic || watchedMusicFolders.contains(file.folderName) || selectedHashes.contains(file.hash)
            } else if (fullSync) {
                true
            } else {
                // Manual selection mode: include both watched folders AND specific hashes
                hashesFromWatchedFolders.contains(file.hash) || selectedHashes.contains(file.hash)
            }
        }

        // Hashes are real content hashes now (size+mtime borrowing was
        // removed), so distinctBy(hash) only merges truly identical files.
        val uniqueFiles = filteredFiles.distinctBy { it.hash }
            .sortedWith(compareBy({ it.folderName }, { it.dateModified }))

        // Upload new files, previously failed ones, and records whose cloud
        // copy is not actually restorable: legacy single-message uploads
        // above the split threshold (20-50 MB files from older versions)
        // and split records with an incomplete chunk map.
        val toUpload = mutableListOf<Pair<FileSyncEngine.MediaFile, UploadedFile?>>()
        for (file in uniqueFiles) {
            if (isStopped) return
            val existing = dao.getByHash(file.hash)
            if (existing == null || existing.status != "success") {
                toUpload += file to existing
                continue
            }
            val needsSplitReupload = !existing.isSplit &&
                file.sizeBytes > FileSyncEngine.SPLIT_THRESHOLD_BYTES
            val splitIncomplete = existing.isSplit && !isSplitComplete(file.hash)
            if (needsSplitReupload || splitIncomplete) {
                if (!settings.splitUploadEnabled) {
                    // Never downgrade a successful record to too_large just
                    // because split is currently off; keep the old copy.
                    Log.w(TAG, "${file.displayName} needs a split re-upload but split upload is off; keeping existing record.")
                    continue
                }
                Log.w(TAG, "${file.displayName} will be re-uploaded split so it is restorable through the app.")
                toUpload += file to existing
            }
        }

        toUpload.forEachIndexed { index, (file, existing) ->
            if (isStopped) return@runSync

            // PAUSE LOGIC
            while (settings.syncPaused && !isStopped) {
                delay(2000L)
            }
            if (isStopped) return@runSync

            try {
                setForeground(createForegroundInfo("Uploading ${index + 1} / ${toUpload.size}", index + 1, toUpload.size))
                setProgress(workDataOf(
                    KEY_PROGRESS_PHASE to "uploading",
                    KEY_PROGRESS_CURRENT to index + 1,
                    KEY_PROGRESS_TOTAL to toUpload.size
                ))
            } catch (ignored: Exception) {}

            uploadOneFile(botToken, chatId, file, existing, asDoc, encryptionEnabled, encryptionKey)
            delay(UPLOAD_DELAY_MS)
        }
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
     * Uploads one file (split above the 18 MiB threshold on every path,
     * encrypted included) and records the result. A stale cached topic ID
     * (deleted/closed topic) is invalidated and the file retried once into
     * a freshly created topic. Auth/chat permanent errors abort the run;
     * per-file permanent errors mark just this file failed. An existing
     * successful record is never overwritten by a failed re-upload.
     */
    private suspend fun uploadOneFile(
        botToken: String,
        chatId: String,
        file: FileSyncEngine.MediaFile,
        existing: UploadedFile?,
        asDoc: Boolean,
        encryptionEnabled: Boolean,
        encryptionKey: String
    ) {
        val existingSuccess = existing?.status == "success"
        var threadId = resolveTopic(botToken, chatId, file.folderName)
        var retriedAfterTopicInvalidation = false

        while (true) {
            try {
                uploadOneFileAttempt(botToken, chatId, file, existingSuccess, asDoc, encryptionEnabled, encryptionKey, threadId)
                return
            } catch (e: TelegramException) {
                when {
                    e.isThreadNotFound && threadId != null && !retriedAfterTopicInvalidation -> {
                        retriedAfterTopicInvalidation = true
                        val topicName = topicNameForFolder(file.folderName)
                        Log.w(TAG, "Cached topic for '$topicName' is gone; recreating it and retrying ${file.displayName}.")
                        settings.removeTopicId(topicName, chatId)
                        topicCache.remove(file.folderName)
                        threadId = createTopicOrAbort(botToken, chatId, file.folderName)
                    }
                    e.isAuthOrChatPermanent -> throw SyncAbortException(
                        "Telegram rejected the bot token or chat (${e.message}). " +
                            "Check the bot token, chat ID, and that the bot is an admin in the group."
                    )
                    e.isPermanent -> {
                        Log.e(TAG, "Permanent upload failure for ${file.displayName}: ${e.message}")
                        if (!existingSuccess) insertRecord(file, status = "failed")
                        return
                    }
                    else -> {
                        Log.e(TAG, "Upload failure for ${file.displayName}: ${e.message}")
                        if (!existingSuccess) insertRecord(file, status = "failed")
                        return
                    }
                }
            } catch (e: FileChangedException) {
                Log.w(TAG, "${file.displayName} changed during sync (${e.message}); it will be rescanned next sync.")
                if (!existingSuccess) insertRecord(file, status = "failed")
                return
            }
        }
    }

    private suspend fun uploadOneFileAttempt(
        botToken: String,
        chatId: String,
        file: FileSyncEngine.MediaFile,
        existingSuccess: Boolean,
        asDoc: Boolean,
        encryptionEnabled: Boolean,
        encryptionKey: String,
        threadId: Int?
    ) {
        // Everything above 18 MiB is split, encrypted or not: a larger
        // single message could never be downloaded back through getFile.
        if (file.sizeBytes > FileSyncEngine.SPLIT_THRESHOLD_BYTES) {
            if (!settings.splitUploadEnabled) {
                if (!existingSuccess) insertRecord(file, status = "too_large")
                return
            }
            val parts = uploadSplitWithRetry(botToken, chatId, file, encryptionEnabled, encryptionKey, threadId)
            if (parts != null && parts.isNotEmpty()) {
                val total = parts.first().totalParts
                check(parts.size == total && parts.map { it.partIndex }.toSet() == (0 until total).toSet()) {
                    "Split upload produced an incomplete part set for ${file.displayName}"
                }
                filePartDao.deletePartsForHash(file.hash)
                filePartDao.insertAll(parts)
                dao.insert(UploadedFile(
                    hash = file.hash,
                    filePath = file.uri.toString(),
                    fileName = if (encryptionEnabled) file.displayName + ".enc" else file.displayName,
                    fileSize = file.sizeBytes,
                    uploadDate = System.currentTimeMillis(),
                    telegramMessageId = parts.first().telegramMessageId,
                    telegramFileId = "",
                    status = "success",
                    mimeType = file.mimeType,
                    folderName = file.folderName,
                    dateModified = file.dateModified,
                    isSplit = true
                ))
            } else if (!existingSuccess) {
                insertRecord(file, status = "failed")
            }
            return
        }

        val result = if (encryptionEnabled) {
            uploadEncryptedWithRetry(botToken, chatId, file, encryptionKey, threadId)
        } else {
            uploadWithRetry(botToken, chatId, file, asDoc, threadId)
        }

        if (result != null) {
            // A previously split record re-uploaded as one message must not
            // keep stale chunk rows.
            filePartDao.deletePartsForHash(file.hash)
            dao.insert(UploadedFile(
                hash = file.hash,
                filePath = file.uri.toString(),
                fileName = if (encryptionEnabled) file.displayName + ".enc" else file.displayName,
                fileSize = file.sizeBytes,
                uploadDate = System.currentTimeMillis(),
                telegramMessageId = result.first,
                telegramFileId = result.second,
                status = "success",
                mimeType = file.mimeType,
                folderName = file.folderName,
                dateModified = file.dateModified
            ))
        } else if (!existingSuccess) {
            insertRecord(file, status = "failed")
        }
    }

    private suspend fun insertRecord(file: FileSyncEngine.MediaFile, status: String) {
        dao.insert(UploadedFile(
            hash = file.hash,
            filePath = file.uri.toString(),
            fileName = file.displayName,
            fileSize = file.sizeBytes,
            uploadDate = System.currentTimeMillis(),
            telegramMessageId = 0,
            status = status,
            mimeType = file.mimeType,
            folderName = file.folderName,
            dateModified = file.dateModified
        ))
    }

    private suspend fun uploadEncryptedWithRetry(
        botToken: String,
        chatId: String,
        file: FileSyncEngine.MediaFile,
        key: String,
        threadId: Int?
    ): Pair<Long, String>? = withContext(Dispatchers.IO) {
        // Single-message encrypted path is capped at the split threshold,
        // so holding it in memory is bounded (~18 MiB).
        val bytes = appContext.contentResolver.openInputStream(file.uri)?.use { it.readBytes() }
            ?: return@withContext null
        verifyUnchanged(file, bytes.size.toLong(), EncryptionUtils.sha256(bytes))
        val encryptedBytes = EncryptionUtils.encrypt(bytes, key)

        for (attempt in 0 until MAX_RETRIES) {
            if (isStopped) return@withContext null
            try {
                return@withContext telegramApi.uploadByteArray(
                    botToken,
                    chatId,
                    encryptedBytes,
                    file.displayName + ".enc",
                    "Encrypted Media: ${file.displayName}",
                    threadId
                )
            } catch (e: RateLimitException) {
                delay(e.retryAfterSeconds * 1000L + 500L)
            } catch (e: TelegramException) {
                if (e.isPermanent || e.isThreadNotFound) throw e
                delay(backoffMs(attempt))
            } catch (e: Exception) {
                delay(backoffMs(attempt))
            }
        }
        null
    }

    private suspend fun uploadWithRetry(
        botToken: String,
        chatId: String,
        file: FileSyncEngine.MediaFile,
        asDoc: Boolean,
        threadId: Int?
    ): Pair<Long, String>? = withContext(Dispatchers.IO) {
        for (attempt in 0 until MAX_RETRIES) {
            if (isStopped) return@withContext null
            try {
                val result = telegramApi.uploadMediaVerified(
                    botToken, chatId, file.uri, file.displayName, file.mimeType,
                    asDoc, threadId, file.sizeBytes
                )
                // The bytes actually streamed must be the scanned file;
                // otherwise the record would claim a hash the cloud copy
                // does not have.
                val streamed = result.sha256
                if (streamed != null && streamed != file.hash) {
                    throw FileChangedException("content hash changed while uploading")
                }
                return@withContext result.messageId to result.fileId
            } catch (e: RateLimitException) {
                delay(e.retryAfterSeconds * 1000L + 500L)
            } catch (e: TelegramException) {
                if (e.isPermanent || e.isThreadNotFound) throw e
                delay(backoffMs(attempt))
            } catch (e: FileChangedException) {
                throw e
            } catch (e: Exception) {
                delay(backoffMs(attempt))
            }
        }
        null
    }

    private fun backoffMs(attempt: Int): Long =
        (Math.pow(2.0, attempt.toDouble()) * 2000L).toLong().coerceAtMost(30_000L)

    private fun verifyUnchanged(file: FileSyncEngine.MediaFile, actualSize: Long, actualHash: String) {
        if (actualSize != file.sizeBytes) {
            throw FileChangedException("size changed from ${file.sizeBytes} to $actualSize")
        }
        if (actualHash != file.hash) {
            throw FileChangedException("content hash changed since scanning")
        }
    }

    // ── Split upload (files above the 18 MiB single-message threshold) ──

    /**
     * Uploads [file] as a sequence of chunks and returns the ordered
     * [FilePart] rows to persist, or null if the upload could not complete
     * (no partial part rows are written by the caller in that case).
     *
     * Plain files stream from disk chunk by chunk. Encrypted files are
     * encrypted chunk by chunk too (each part is an independently
     * decryptable AES-GCM blob), so a multi-GB encrypted video is never
     * loaded into RAM. The plaintext SHA-256 and total size are verified
     * against the scanned file before the parts are returned.
     */
    private suspend fun uploadSplitWithRetry(
        botToken: String,
        chatId: String,
        file: FileSyncEngine.MediaFile,
        encryptionEnabled: Boolean,
        encryptionKey: String,
        threadId: Int?
    ): List<FilePart>? = withContext(Dispatchers.IO) {
        val stream = appContext.contentResolver.openInputStream(file.uri)
            ?: return@withContext null
        stream.use {
            uploadChunksFromStream(botToken, chatId, it, file, threadId, encryptionEnabled, encryptionKey)
        }
    }

    private suspend fun uploadChunksFromStream(
        botToken: String,
        chatId: String,
        stream: InputStream,
        file: FileSyncEngine.MediaFile,
        threadId: Int?,
        encryptionEnabled: Boolean,
        encryptionKey: String
    ): List<FilePart>? {
        // Encrypted parts carry IV+tag overhead; shrink the plaintext chunk
        // so the uploaded part itself stays within the chunk budget.
        val plainChunkSize = if (encryptionEnabled) {
            (FileSyncEngine.SPLIT_CHUNK_BYTES - EncryptionUtils.ENCRYPTION_OVERHEAD_BYTES).toInt()
        } else {
            FileSyncEngine.SPLIT_CHUNK_BYTES.toInt()
        }
        val totalParts = ((file.sizeBytes + plainChunkSize - 1) / plainChunkSize)
            .toInt().coerceAtLeast(1)
        val nameSuffix = if (encryptionEnabled) ".enc" else ""
        val digest = MessageDigest.getInstance("SHA-256")
        val parts = mutableListOf<FilePart>()
        var totalRead = 0L
        var partIndex = 0

        while (true) {
            if (isStopped) return null
            val buffer = ByteArray(plainChunkSize)
            var offset = 0
            while (offset < buffer.size) {
                val read = stream.read(buffer, offset, buffer.size - offset)
                if (read == -1) break
                if (read > 0) offset += read
            }
            if (offset == 0) break
            if (partIndex >= totalParts) {
                throw FileChangedException("file grew beyond its scanned size while uploading")
            }
            val plainChunk = if (offset == buffer.size) buffer else buffer.copyOf(offset)
            digest.update(plainChunk)
            totalRead += offset
            val uploadChunk = if (encryptionEnabled) {
                EncryptionUtils.encrypt(plainChunk, encryptionKey)
            } else plainChunk

            val uploaded = uploadOneChunkWithRetry(
                botToken, chatId, uploadChunk, file, partIndex, totalParts, threadId, nameSuffix
            ) ?: return null
            parts += FilePart(
                file.hash, partIndex, totalParts,
                uploaded.first, uploaded.second, uploadChunk.size.toLong()
            )
            partIndex++
            delay(UPLOAD_DELAY_MS)
        }

        if (parts.size != totalParts) {
            throw FileChangedException(
                "file shrank while uploading (${parts.size} of $totalParts parts read)"
            )
        }
        val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
        verifyUnchanged(file, totalRead, actualHash)
        return parts
    }

    private suspend fun uploadOneChunkWithRetry(
        botToken: String,
        chatId: String,
        chunk: ByteArray,
        file: FileSyncEngine.MediaFile,
        partIndex: Int,
        totalParts: Int,
        threadId: Int?,
        nameSuffix: String
    ): Pair<Long, String>? {
        try {
            setForeground(createForegroundInfo(
                "Uploading ${file.displayName} - part ${partIndex + 1}/$totalParts",
                partIndex + 1, totalParts
            ))
            setProgress(workDataOf(
                KEY_PROGRESS_PHASE to "uploading_part",
                KEY_PROGRESS_CURRENT to partIndex + 1,
                KEY_PROGRESS_TOTAL to totalParts
            ))
        } catch (ignored: Exception) {}

        for (attempt in 0 until MAX_RETRIES) {
            if (isStopped) return null
            try {
                return telegramApi.uploadByteArray(
                    botToken, chatId, chunk,
                    "${file.displayName}$nameSuffix.part${partIndex + 1}of$totalParts",
                    "${file.displayName} - part ${partIndex + 1}/$totalParts",
                    threadId
                )
            } catch (e: RateLimitException) {
                delay(e.retryAfterSeconds * 1000L + 500L)
            } catch (e: TelegramException) {
                if (e.isPermanent || e.isThreadNotFound) throw e
                delay(backoffMs(attempt))
            } catch (e: Exception) {
                delay(backoffMs(attempt))
            }
        }
        return null
    }

    // ── Topics ────────────────────────────────────────────────────────────

    private fun topicNameForFolder(folderName: String): String {
        val baseFolderName =
            if (folderName.isBlank() || folderName == "Root") "General Media" else folderName
        // Multi-device: prefix the topic with this phone's device name
        // (no-op when unset). The cache key is chat ID + full effective
        // name, so neither a group change nor a device rename reuses a
        // wrong topic.
        return SettingsManager.topicNameFor(settings.deviceName, baseFolderName)
    }

    /**
     * Resolves the forum topic for a folder, creating it if needed.
     *
     * If the group has Topics/forum mode off, uploads legitimately go to
     * the General chat (the user was warned at setup) and creation is not
     * retried for every file. Any other creation failure aborts the sync
     * with a clear error instead of silently scattering every file into
     * General and recording it as organized success.
     */
    private fun resolveTopic(botToken: String, chatId: String, folderName: String): Int? {
        if (topicsNotEnabledForRun) return null
        if (topicCache.containsKey(folderName)) return topicCache[folderName]

        val topicName = topicNameForFolder(folderName)
        settings.getTopicId(topicName, chatId)?.let {
            topicCache[folderName] = it
            return it
        }
        return createTopicOrAbort(botToken, chatId, folderName)
    }

    private fun createTopicOrAbort(botToken: String, chatId: String, folderName: String): Int? {
        val topicName = topicNameForFolder(folderName)
        return try {
            Log.d(TAG, "Creating topic for: $topicName")
            val id = telegramApi.createForumTopic(botToken, chatId, topicName)
            settings.saveTopicId(topicName, chatId, id)
            topicCache[folderName] = id
            id
        } catch (e: TelegramException) {
            if (e.isTopicsNotEnabled) {
                Log.w(TAG, "Topics are not enabled in this group; uploading to the General chat.")
                topicsNotEnabledForRun = true
                topicCache[folderName] = null
                null
            } else {
                throw SyncAbortException(
                    "Could not create the Telegram topic \"$topicName\" (${e.message}). " +
                        "Make sure Topics are enabled in the group and the bot has the " +
                        "'Manage Topics' permission, then sync again. No files were " +
                        "uploaded to the wrong place."
                )
            }
        } catch (e: RateLimitException) {
            throw SyncAbortException(
                "Telegram rate-limited topic creation for \"$topicName\". " +
                    "Wait a minute and sync again."
            )
        }
    }

    private suspend fun backupDatabaseToCloud() = withContext(Dispatchers.IO) {
        if (!settings.dbBackupEnabled) return@withContext
        try {
            DbBackupManager.pushBackup(
                telegramApi, settings, dao, filePartDao,
                captionPrefix = "Automatic Database Backup"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Auto backup failed", e)
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun createForegroundInfo(message: String, progress: Int, maxProgress: Int): ForegroundInfo {
        val intent = Intent(appContext, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(appContext, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val notification: Notification = NotificationCompat.Builder(appContext, TgBackupApplication.NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Sync Active")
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
