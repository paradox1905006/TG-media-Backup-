package com.dparadox.tgbackup.worker

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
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
import com.dparadox.tgbackup.data.EncryptionUtils
import com.dparadox.tgbackup.data.FileSyncEngine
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
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Restores backed-up media from Telegram.
 *
 * Hardening rules enforced here:
 *  - Only records with isDownloaded = 0 are touched. The flag is the
 *    restore selection; this worker never resets it globally.
 *  - Legacy single-message uploads above the Bot API download ceiling are
 *    reported clearly and marked needs_reupload, never "downloaded".
 *  - Split files are whole-or-nothing: part count/indices/sizes are
 *    validated, every part is fetched to disk, the reassembled plaintext
 *    SHA-256 must match the record hash, and only then is anything saved.
 *  - Non-split files get the same hash verification; a decrypt failure or
 *    hash mismatch is a failure, never a saved ciphertext/garbage file.
 *  - A record is marked downloaded only after the save actually succeeds.
 *  - Files already present locally with the same hash are skipped.
 *  - Discovery (getUpdates) is scoped to the configured chat only, skips
 *    DB snapshots and split parts, and persists its offset.
 */
class DownloadWorker(
    private val appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    private val settings = SettingsManager(appContext)
    private val db = AppDatabase.getInstance(appContext)
    private val dao = db.uploadedFileDao()
    private val filePartDao = db.filePartDao()
    private val telegramApi = TelegramApi(appContext.contentResolver)

    companion object {
        private const val TAG = "DownloadWorker"

        // Same idea as SyncWorker: exposed via WorkManager's own progress data
        // so the Dashboard can render a real "42%" instead of a spinner.
        const val KEY_PROGRESS_CURRENT = "progress_current"
        const val KEY_PROGRESS_TOTAL   = "progress_total"

        /**
         * Cross-device media restore (3.2.6): when true, the records to
         * download come from [JOB_FILE_NAME] in app-private storage —
         * another device's selected folders — and NO history rows are
         * inserted, merged or marked in this device's database.
         */
        const val KEY_CROSS_DEVICE_JOB = "cross_device_job"
        const val JOB_FILE_NAME = "cross_device_restore_job.json"
    }

    private var crossDeviceMode = false
    private var crossDeviceName = ""
    private var crossParts: Map<String, List<FilePart>> = emptyMap()

    private enum class Outcome { RESTORED, SKIPPED_EXISTING, NEEDS_REUPLOAD, FAILED_PERMANENT, FAILED_TRANSIENT }

    private data class Stats(
        var restored: Int = 0,
        var skippedExisting: Int = 0,
        var needsReupload: Int = 0,
        var failedPermanent: Int = 0,
        var failedTransient: Int = 0
    ) {
        val total: Int get() = restored + skippedExisting + needsReupload + failedPermanent + failedTransient
    }

    override suspend fun doWork(): Result {
        if (!settings.isConfigured()) return Result.success()

        // Serialize with sync/migration/DB-backup workers (WorkerLocks).
        if (!WorkerLocks.mutex.tryLock()) {
            Log.d(TAG, "Another backup worker is running; retrying restore later.")
            return Result.retry()
        }

        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TGxDParadox:DownloadWakeLock")

        try {
            wakeLock.acquire(6 * 60 * 60 * 1000L)

            crossDeviceMode = inputData.getBoolean(KEY_CROSS_DEVICE_JOB, false)
            val crossRecords = if (crossDeviceMode) loadCrossDeviceJob() else null
            if (crossDeviceMode && crossRecords == null) {
                // Job file already consumed (or cancelled): nothing to do,
                // and never fall back to downloading this device's rows.
                return Result.success()
            }

            if (!crossDeviceMode) {
                // 1. Scoped discovery phase (current chat only). Skipped for
                // cross-device jobs: discovery records media into history,
                // which this mode must never do.
                try {
                    setForeground(createForegroundInfo("Searching for cloud media...", 0, 0))
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to set foreground at start: ${e.message}")
                }
                fetchRecentMessages()
            }

            // 2. Download loop (honours isDownloaded selection, or the
            // cross-device job's explicit record list)
            val stats = runDownload(crossRecords)

            if (isStopped) {
                if (crossDeviceMode) deleteCrossDeviceJob()
                return Result.failure()
            }

            // Transient failures get a bounded WorkManager retry; already
            // restored records are skipped next run via isDownloaded (own
            // restore) or the local hash check (cross-device job, whose
            // file is kept until the job finishes for good).
            if (stats.failedTransient > 0 && runAttemptCount < 3) {
                Log.w(TAG, "Restore has ${stats.failedTransient} transient failure(s); retrying later.")
                return Result.retry()
            }

            if (crossDeviceMode) deleteCrossDeviceJob()

            // 3. Honest completion notification (counts, not blanket success)
            sendCompletionNotification(stats)
            return Result.success()
        } catch (e: TelegramException) {
            Log.e(TAG, "Restore aborted", e)
            sendErrorNotification(e.message ?: "Telegram error")
            val retry = !e.isPermanent && runAttemptCount < 3
            if (crossDeviceMode && !retry) deleteCrossDeviceJob()
            return if (retry) Result.retry() else Result.failure()
        } catch (e: Exception) {
            Log.e(TAG, "Fatal error", e)
            val retry = runAttemptCount < 3
            if (crossDeviceMode && !retry) deleteCrossDeviceJob()
            return if (retry) Result.retry() else Result.failure()
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
            WorkerLocks.mutex.unlock()
        }
    }

    // ── Cross-device job ──────────────────────────────────────────────────

    /**
     * Reads the cross-device restore job written by MainViewModel. Returns
     * null when the job file is gone or unreadable (already finished or
     * cancelled); a malformed job is deleted so it cannot loop forever.
     */
    private fun loadCrossDeviceJob(): List<UploadedFile>? {
        val job = File(appContext.filesDir, JOB_FILE_NAME)
        if (!job.exists()) return null
        return try {
            val json = JSONObject(job.readText(Charsets.UTF_8))
            crossDeviceName = json.optString("device", "")
            val parsed = DbBackupManager.parseHistoryEntries(json)
            crossParts = parsed
                .filter { it.second.isNotEmpty() }
                .associate { it.first.hash to it.second }
            parsed.map { it.first }
        } catch (e: Exception) {
            Log.e(TAG, "Cross-device restore job is unreadable; discarding it.", e)
            job.delete()
            sendErrorNotification("The other-device restore job was damaged and has been discarded. Start it again from Cloud Restore.")
            null
        }
    }

    private fun deleteCrossDeviceJob() {
        try {
            File(appContext.filesDir, JOB_FILE_NAME).delete()
        } catch (ignored: Exception) {}
    }

    // ── Scoped discovery ──────────────────────────────────────────────────

    /**
     * Discovers media messages in the CONFIGURED chat only (e.g. files the
     * user sent to the group by hand) and records them for restore. DB
     * snapshots, split parts, other chats'/devices' media, and files above
     * the download ceiling are skipped. The getUpdates offset is persisted
     * so the same updates are not rescanned on every restore.
     */
    private suspend fun fetchRecentMessages() = withContext(Dispatchers.IO) {
        val expectedChatId = telegramApi.formatChatId(settings.chatId)
        try {
            var offset = settings.getUpdatesOffset
            for (batch in 0 until 5) {
                if (isStopped) break
                val updates = telegramApi.getUpdates(settings.botToken, offset)
                if (updates.length() == 0) break

                for (i in 0 until updates.length()) {
                    val upd = updates.getJSONObject(i)
                    offset = upd.getInt("update_id") + 1
                    val msg = upd.optJSONObject("message") ?: continue
                    val chatId = msg.optJSONObject("chat")?.optLong("id", 0L)?.toString()
                    if (chatId != expectedChatId) continue
                    processMessage(msg)
                }
                settings.getUpdatesOffset = offset
            }
        } catch (e: TelegramException) {
            if (e.isAuthOrChatPermanent) throw e
            Log.w(TAG, "Discovery failed: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Discovery failed: ${e.message}")
        }
    }

    private suspend fun processMessage(msg: JSONObject) {
        val msgId = msg.optLong("message_id")
        val document = msg.optJSONObject("document")
        val audio = msg.optJSONObject("audio")
        val caption = msg.optString("caption", "")

        val fileId: String
        val fileSize: Long
        when {
            msg.has("photo") -> {
                val pa = msg.getJSONArray("photo")
                val largest = pa.getJSONObject(pa.length() - 1)
                fileId = largest.getString("file_id")
                fileSize = largest.optLong("file_size", 0L)
            }
            msg.has("video") -> {
                val video = msg.getJSONObject("video")
                fileId = video.getString("file_id")
                fileSize = video.optLong("file_size", 0L)
            }
            audio != null -> {
                fileId = audio.getString("file_id")
                fileSize = audio.optLong("file_size", 0L)
            }
            document != null -> {
                fileId = document.getString("file_id")
                fileSize = document.optLong("file_size", 0L)
            }
            else -> return
        }

        val docFileName = document?.optString("file_name", "") ?: audio?.optString("file_name", "")
        val resolvedFileName = if (!docFileName.isNullOrBlank()) docFileName else "Restored_$msgId"

        // Never treat our own DB snapshot or a split chunk as restorable
        // media; both are handled through their records, not discovery.
        if (resolvedFileName.startsWith("TGxDParadox_DbBackup_") ||
            caption.contains("#DbBackup") ||
            Regex(""".*\.part\d+of\d+$""").matches(resolvedFileName)
        ) {
            return
        }
        if (fileSize > FileSyncEngine.DOWNLOAD_LIMIT_BYTES) {
            Log.w(TAG, "Skipping discovered file $resolvedFileName: above the Bot API download limit.")
            return
        }

        val resolvedMimeType = when {
            resolvedFileName.endsWith(".enc") -> guessMimeFromName(resolvedFileName.removeSuffix(".enc"))
            document != null && document.has("mime_type") -> document.getString("mime_type")
            audio != null && audio.has("mime_type") -> audio.getString("mime_type")
            audio != null -> "audio/mpeg"
            msg.has("video") -> "video/mp4"
            else -> "image/jpeg"
        }

        if (dao.isHashUploaded(fileId) == 0) {
            dao.insert(UploadedFile(
                hash = "cloud_$fileId",
                filePath = "",
                fileName = resolvedFileName,
                fileSize = fileSize,
                uploadDate = msg.optLong("date") * 1000L,
                telegramMessageId = msgId,
                telegramFileId = fileId,
                status = "success",
                mimeType = resolvedMimeType,
                isDownloaded = false
            ))
        }
    }

    // ── Download loop ─────────────────────────────────────────────────────

    private suspend fun runDownload(
        crossRecords: List<UploadedFile>? = null
    ): Stats = withContext(Dispatchers.IO) {
        val stats = Stats()
        // isDownloaded = 0 IS the selection (cloud restore marks unselected
        // folders downloaded). Never reset it here. A cross-device job
        // carries its own explicit record list instead of DB rows.
        val files = if (crossRecords != null) {
            crossRecords
        } else {
            val onlyHashes = inputData.getStringArray("download_hashes")?.toSet()
            dao.getFilesToDownload().let { all ->
                if (onlyHashes.isNullOrEmpty()) all else all.filter { it.hash in onlyHashes }
            }
        }
        if (files.isEmpty()) return@withContext stats

        files.forEachIndexed { index, record ->
            if (isStopped) return@withContext stats

            while (settings.restorePaused && !isStopped) {
                delay(2000L)
            }
            if (isStopped) return@withContext stats

            try {
                setForeground(createForegroundInfo(
                    "Restoring ${index + 1} of ${files.size}: ${record.fileName}",
                    index + 1, files.size
                ))
                setProgress(workDataOf(KEY_PROGRESS_CURRENT to index + 1, KEY_PROGRESS_TOTAL to files.size))
            } catch (ignored: Exception) {}

            when (restoreRecord(record, index, files.size)) {
                Outcome.RESTORED -> stats.restored++
                Outcome.SKIPPED_EXISTING -> stats.skippedExisting++
                Outcome.NEEDS_REUPLOAD -> stats.needsReupload++
                Outcome.FAILED_PERMANENT -> stats.failedPermanent++
                Outcome.FAILED_TRANSIENT -> stats.failedTransient++
            }
            delay(1000L)
        }
        stats
    }

    private suspend fun restoreRecord(record: UploadedFile, index: Int, total: Int): Outcome {
        val encrypted = record.fileName.endsWith(".enc")

        // Legacy 20-50 MB single-message upload: getFile cannot download
        // it. Say so clearly and flag it for split re-upload on next sync
        // instead of failing obscurely on every restore forever.
        if (FileSyncEngine.isLegacyUnrestorable(record.fileSize, record.isSplit, encrypted)) {
            Log.e(
                TAG,
                "${record.fileName} (${record.fileSize} bytes) was uploaded as one message " +
                    "above the Telegram Bot API download limit, so the app cannot restore it. " +
                    "It is marked for split re-upload on the next sync; the Telegram app " +
                    "itself can still download the original message."
            )
            // Cross-device mode never writes this device's history.
            if (!crossDeviceMode) dao.markNeedsReupload(record.hash)
            return Outcome.NEEDS_REUPLOAD
        }

        // Already on this device with identical content? Skip the download.
        if (isSha256(record.hash) && localCopyExists(record)) {
            Log.d(TAG, "${record.fileName} already exists locally with the same hash; skipping.")
            if (!crossDeviceMode) dao.markAsDownloaded(record.hash)
            return Outcome.SKIPPED_EXISTING
        }

        return try {
            val plainFile = if (record.isSplit) {
                restoreSplitToTempFile(record, index, total)
            } else {
                restoreSingleToTempFile(record)
            } ?: return Outcome.FAILED_PERMANENT

            try {
                // Integrity: the restored plaintext must hash to the record
                // hash (when the record carries a real SHA-256).
                if (isSha256(record.hash)) {
                    val actual = FileInputStream(plainFile).use { EncryptionUtils.sha256(it) }
                    if (actual != record.hash) {
                        Log.e(
                            TAG,
                            "Integrity check FAILED for ${record.fileName}: expected " +
                                "${record.hash}, got $actual. Not saving."
                        )
                        return Outcome.FAILED_PERMANENT
                    }
                } else if (record.fileSize > 0 && !encrypted && plainFile.length() != record.fileSize) {
                    Log.e(TAG, "Size mismatch for ${record.fileName}: expected ${record.fileSize}, got ${plainFile.length()}. Not saving.")
                    return Outcome.FAILED_PERMANENT
                }

                saveFileToGallery(
                    plainFile,
                    record.fileName.removeSuffix(".enc"),
                    record.mimeType,
                    record.folderName
                )
                // Only a successful save counts as downloaded. Cross-device
                // mode records nothing in this device's history.
                if (!crossDeviceMode) dao.markAsDownloaded(record.hash)
                Outcome.RESTORED
            } finally {
                plainFile.delete()
            }
        } catch (e: RateLimitException) {
            Log.w(TAG, "Rate limited restoring ${record.fileName}; will retry.")
            Outcome.FAILED_TRANSIENT
        } catch (e: TelegramException) {
            when {
                e.isAuthOrChatPermanent -> throw e
                e.isFileTooBig || e.message.orEmpty().contains("wrong file identifier", ignoreCase = true) -> {
                    Log.e(TAG, "${record.fileName} cannot be downloaded (${e.message}); marking for re-upload.")
                    if (!crossDeviceMode) dao.markNeedsReupload(record.hash)
                    Outcome.NEEDS_REUPLOAD
                }
                e.isPermanent -> {
                    Log.e(TAG, "Permanent restore failure for ${record.fileName}: ${e.message}")
                    Outcome.FAILED_PERMANENT
                }
                else -> {
                    Log.w(TAG, "Transient restore failure for ${record.fileName}: ${e.message}")
                    Outcome.FAILED_TRANSIENT
                }
            }
        } catch (e: DecryptFailedException) {
            Log.e(TAG, "Decryption failed for ${record.fileName}: ${e.message}. Not saving ciphertext.")
            Outcome.FAILED_PERMANENT
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore ${record.fileName}: ${e.message}")
            Outcome.FAILED_TRANSIENT
        }
    }

    private class DecryptFailedException(message: String) : Exception(message)

    private fun isSha256(hash: String): Boolean =
        hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }

    /** Downloads one non-split file to a temp file and decrypts if needed. */
    private fun restoreSingleToTempFile(record: UploadedFile): File? {
        if (record.telegramFileId.isBlank()) {
            Log.e(TAG, "No file_id stored for ${record.fileName}; cannot restore.")
            return null
        }
        val downloaded = tempFile("dl")
        try {
            telegramApi.downloadFileTo(settings.botToken, record.telegramFileId, downloaded)
            if (!record.fileName.endsWith(".enc")) return downloaded
            val plain = tempFile("plain")
            try {
                FileInputStream(downloaded).use { input ->
                    FileOutputStream(plain).use { output ->
                        EncryptionUtils.decryptStream(input, output, settings.getEncryptionKey())
                    }
                }
            } catch (e: Exception) {
                plain.delete()
                throw DecryptFailedException(e.message ?: "wrong key or corrupted data")
            } finally {
                downloaded.delete()
            }
            return plain
        } catch (e: Exception) {
            downloaded.delete()
            throw e
        }
    }

    /**
     * Downloads every chunk of a split file to disk, validates the part
     * set (count, indices, sizes), and reassembles the plaintext into one
     * temp file. Whole-or-nothing: any missing/corrupt part returns null
     * and nothing is saved or marked downloaded.
     *
     * Encrypted split files uploaded by current versions encrypt each part
     * independently (streaming, bounded memory); older versions encrypted
     * the whole file and then split the ciphertext. Per-part decryption is
     * tried first, with the legacy whole-file path as fallback.
     */
    private suspend fun restoreSplitToTempFile(record: UploadedFile, index: Int, total: Int): File? {
        val parts = if (crossDeviceMode) {
            crossParts[record.hash].orEmpty()
        } else {
            filePartDao.getPartsForHash(record.hash)
        }
        if (parts.isEmpty()) {
            Log.e(TAG, "No parts stored for split file ${record.fileName}; cannot restore. " +
                "Re-run cloud restore so the part list is saved, or re-upload the file.")
            return null
        }
        val totalParts = parts.first().totalParts
        val indicesOk = parts.map { it.partIndex }.toSet() == (0 until totalParts).toSet()
        if (totalParts <= 0 || parts.size != totalParts || !indicesOk ||
            parts.any { it.totalParts != totalParts || it.telegramFileId.isBlank() }
        ) {
            Log.e(
                TAG,
                "Split part set for ${record.fileName} is incomplete " +
                    "(${parts.size} of $totalParts parts); not restoring a partial file."
            )
            return null
        }

        val partFiles = mutableListOf<File>()
        try {
            parts.sortedBy { it.partIndex }.forEachIndexed { partIdx, part ->
                if (isStopped) return null
                try {
                    setForeground(createForegroundInfo(
                        "Restoring ${index + 1} of $total: ${record.fileName} - part ${partIdx + 1}/$totalParts",
                        index + 1, total
                    ))
                } catch (ignored: Exception) {}
                val partFile = tempFile("part")
                val written = telegramApi.downloadFileTo(settings.botToken, part.telegramFileId, partFile)
                partFiles += partFile
                if (part.partSize > 0 && written != part.partSize) {
                    Log.e(TAG, "Part ${partIdx + 1} of ${record.fileName} has wrong size: $written vs ${part.partSize}.")
                    return null
                }
            }

            val encrypted = record.fileName.endsWith(".enc")
            if (!encrypted) {
                val plain = tempFile("plain")
                FileOutputStream(plain).use { output ->
                    partFiles.forEach { part -> FileInputStream(part).use { it.copyTo(output) } }
                }
                return plain
            }

            // Current format: each part decrypts independently.
            decryptPartsIndividually(partFiles)?.let { return it }
            // Legacy format: whole-file ciphertext was split into raw chunks.
            return decryptPartsAsLegacyWhole(partFiles, record)
        } finally {
            partFiles.forEach { it.delete() }
        }
    }

    private fun decryptPartsIndividually(partFiles: List<File>): File? {
        val plain = tempFile("plain")
        return try {
            FileOutputStream(plain).use { output ->
                partFiles.forEach { part ->
                    FileInputStream(part).use { input ->
                        EncryptionUtils.decryptStream(input, output, settings.getEncryptionKey())
                    }
                }
            }
            plain
        } catch (e: Exception) {
            plain.delete()
            null
        }
    }

    private fun decryptPartsAsLegacyWhole(partFiles: List<File>, record: UploadedFile): File {
        val cipherFile = tempFile("cipher")
        val plain = tempFile("plain")
        try {
            FileOutputStream(cipherFile).use { output ->
                partFiles.forEach { part -> FileInputStream(part).use { it.copyTo(output) } }
            }
            FileInputStream(cipherFile).use { input ->
                FileOutputStream(plain).use { output ->
                    EncryptionUtils.decryptStream(input, output, settings.getEncryptionKey())
                }
            }
            return plain
        } catch (e: Exception) {
            plain.delete()
            throw DecryptFailedException(
                "could not decrypt ${record.fileName} with the current key (${e.message})"
            )
        } finally {
            cipherFile.delete()
        }
    }

    private fun tempFile(prefix: String): File =
        File.createTempFile("tgx_${prefix}_", ".tmp", appContext.cacheDir)

    // ── Local existence check + saving ────────────────────────────────────

    /**
     * True if a local media file with the same name, size and SHA-256 as
     * the record already exists, so restoring would only duplicate it.
     */
    private fun localCopyExists(record: UploadedFile): Boolean {
        val plainName = sanitizeFileName(record.fileName.removeSuffix(".enc"))
        val collection = collectionFor(record.mimeType)
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE)
        return try {
            appContext.contentResolver.query(
                collection, projection,
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(plainName), null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                while (cursor.moveToNext()) {
                    if (record.fileSize > 0 && cursor.getLong(sizeCol) != record.fileSize) continue
                    val uri = android.content.ContentUris.withAppendedId(collection, cursor.getLong(idCol))
                    val hash = try {
                        appContext.contentResolver.openInputStream(uri)?.use { EncryptionUtils.sha256(it) }
                    } catch (e: Exception) {
                        null
                    }
                    if (hash == record.hash) return true
                }
                false
            } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "Local existence check failed for ${record.fileName}: ${e.message}")
            false
        }
    }

    private fun collectionFor(mimeType: String): Uri = when {
        mimeType.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        mimeType.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    }

    /** Strips path separators/traversal from a restored file name. */
    private fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]"), "_")
            .trim().trim('.')
        return cleaned.ifBlank { "Restored_${System.currentTimeMillis()}" }
    }

    /** Sanitizes each folder segment; ".." and empty segments are dropped. */
    private fun sanitizeFolder(folderName: String): String =
        folderName.split('/')
            .map { sanitizeFileName(it) }
            .filter { it.isNotBlank() && it != ".." && it != "Root" }
            .joinToString("/")

    /**
     * Saves [source] into the gallery/restore folder and returns where it
     * landed. Throws on any failure so the caller never marks a record
     * downloaded for a file that was not actually saved.
     *
     * API 29+ uses MediaStore with RELATIVE_PATH + IS_PENDING. Older
     * versions (minSdk 26) write to the public Pictures/Music directory
     * (needs WRITE_EXTERNAL_STORAGE on API <= 28) and fall back to the
     * app-specific external directory if that is not writable, then ask
     * the media scanner to index the file.
     */
    private fun saveFileToGallery(source: File, fileName: String, mimeType: String, folderName: String): String {
        val safeName = sanitizeFileName(
            if (fileName.contains("Restored")) "${fileName}_${System.currentTimeMillis()}" else fileName
        )
        val safeFolder = sanitizeFolder(folderName)
        val restoreRoot = if (mimeType.startsWith("audio/")) "Music/TGxDParadox_Restored" else "Pictures/TGxDParadox_Restored"
        val relativePath = if (safeFolder.isEmpty()) "$restoreRoot/" else "$restoreRoot/$safeFolder/"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = appContext.contentResolver
            val uri = resolver.insert(collectionFor(mimeType), values)
                ?: throw Exception("MediaStore refused to create $safeName")
            try {
                val output = resolver.openOutputStream(uri)
                    ?: throw Exception("Could not open output stream for $safeName")
                output.use { out -> FileInputStream(source).use { it.copyTo(out) } }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                try { resolver.delete(uri, null, null) } catch (ignored: Exception) {}
                throw e
            }
            return uri.toString()
        }

        // API 26-28 fallback: RELATIVE_PATH does not exist yet.
        @Suppress("DEPRECATION")
        val publicRoot = Environment.getExternalStoragePublicDirectory(
            if (mimeType.startsWith("audio/")) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_PICTURES
        )
        val publicDir = File(publicRoot, "TGxDParadox_Restored" +
            if (safeFolder.isEmpty()) "" else "/$safeFolder")
        val target = try {
            writeToDirectory(source, publicDir, safeName)
        } catch (e: Exception) {
            Log.w(TAG, "Public restore directory not writable (${e.message}); using app-specific storage.")
            val appRoot = appContext.getExternalFilesDir(
                if (mimeType.startsWith("audio/")) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_PICTURES
            ) ?: throw Exception("No writable storage available for restore")
            val appDir = File(appRoot, "TGxDParadox_Restored" +
                if (safeFolder.isEmpty()) "" else "/$safeFolder")
            writeToDirectory(source, appDir, safeName)
        }
        MediaScannerConnection.scanFile(appContext, arrayOf(target.absolutePath), arrayOf(mimeType), null)
        return target.absolutePath
    }

    private fun writeToDirectory(source: File, dir: File, fileName: String): File {
        if (!dir.exists() && !dir.mkdirs()) {
            throw Exception("Could not create restore directory ${dir.absolutePath}")
        }
        var target = File(dir, fileName)
        if (target.exists()) {
            if (target.length() == source.length()) {
                val existingHash = FileInputStream(target).use { EncryptionUtils.sha256(it) }
                val sourceHash = FileInputStream(source).use { EncryptionUtils.sha256(it) }
                if (existingHash == sourceHash) return target
            }
            val base = fileName.substringBeforeLast('.', fileName)
            val ext = fileName.substringAfterLast('.', "")
            var counter = 1
            while (target.exists()) {
                target = File(dir, if (ext.isEmpty()) "$base ($counter)" else "$base ($counter).$ext")
                counter++
            }
        }
        FileInputStream(source).use { input ->
            FileOutputStream(target).use { output -> input.copyTo(output) }
        }
        if (target.length() != source.length()) {
            target.delete()
            throw Exception("Saved file size mismatch for $fileName")
        }
        return target
    }

    private fun guessMimeFromName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "mp4", "m4v" -> "video/mp4"
            "3gp" -> "video/3gpp"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "ogg", "opus" -> "audio/ogg"
            "aac" -> "audio/aac"
            "wma" -> "audio/x-ms-wma"
            else -> "image/jpeg"
        }
    }

    private fun sendCompletionNotification(stats: Stats) {
        val failed = stats.failedPermanent + stats.failedTransient
        val title = when {
            stats.total == 0 -> "Restoration Complete"
            failed == 0 && stats.needsReupload == 0 -> "Restoration Complete"
            else -> "Restoration Finished With Issues"
        }
        val text = if (stats.total == 0) {
            "No files were waiting to be restored."
        } else {
            buildString {
                if (crossDeviceMode) {
                    append("From \"${crossDeviceName.ifEmpty { "Unnamed device" }}\": ")
                }
                append("${stats.restored} restored")
                if (stats.skippedExisting > 0) append(", ${stats.skippedExisting} already on device")
                if (stats.needsReupload > 0) append(", ${stats.needsReupload} need re-upload (too large for in-app restore)")
                if (failed > 0) append(", $failed failed")
                append(".")
            }
        }
        val notification = NotificationCompat.Builder(appContext, TgBackupApplication.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .build()

        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(2002, notification)
    }

    private fun sendErrorNotification(message: String) {
        val notification = NotificationCompat.Builder(appContext, TgBackupApplication.NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Restoration Failed")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setAutoCancel(true)
            .build()
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(2002, notification)
    }

    private fun createForegroundInfo(message: String, progress: Int, maxProgress: Int): ForegroundInfo {
        val intent = Intent(appContext, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            appContext, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(appContext, TgBackupApplication.NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Restoration Engine")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .apply {
                if (maxProgress > 0) {
                    setProgress(maxProgress, progress, false)
                } else {
                    setProgress(0, 0, true)
                }
            }
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(1002, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(1002, notification)
        }
    }
}
