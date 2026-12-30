package com.dparadox.tgbackup.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface UploadedFileDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(file: UploadedFile)

    @Query("SELECT COUNT(*) FROM uploaded_files WHERE (hash = :hash OR telegramFileId = :hash) AND status = 'success'")
    suspend fun isHashUploaded(hash: String): Int

    /**
     * Legacy size+mtime hint. NOT proof of identity: two different files
     * saved in the same second with the same size match this query, and
     * borrowing the hash silently drops one of them from backup. Kept only
     * for source compatibility; FileSyncEngine no longer trusts it. Use
     * [findVerifiedHashes] (name/folder/URI must also match) instead.
     */
    @Query("SELECT hash FROM uploaded_files WHERE fileSize = :size AND dateModified = :modified AND status = 'success' LIMIT 1")
    suspend fun findHashBySizeAndDate(size: Long, modified: Long): String?

    /**
     * Identity-checked hash shortcut: size + mtime must match AND either
     * the stored local URI is this exact file, or name + folder both match.
     * Callers must only reuse the hash when exactly one distinct hash comes
     * back; zero or several means "hash the file for real".
     */
    @Query(
        """
        SELECT DISTINCT hash FROM uploaded_files
        WHERE fileSize = :size AND dateModified = :modified AND status = 'success'
          AND (filePath = :filePath OR (fileName = :fileName AND folderName = :folderName))
        """
    )
    suspend fun findVerifiedHashes(
        size: Long,
        modified: Long,
        fileName: String,
        folderName: String,
        filePath: String
    ): List<String>

    @Query("SELECT * FROM uploaded_files WHERE hash = :hash LIMIT 1")
    suspend fun getByHash(hash: String): UploadedFile?

    /**
     * Marks a record whose cloud copy cannot be restored through the app
     * (e.g. a legacy single-message upload above the ~20 MB Bot API
     * download ceiling, or a dead file_id). It stops counting as a
     * successful backup, so the next sync re-uploads it (split, if large)
     * when the local file is still present. The cloud message itself is
     * not deleted.
     */
    @Query("UPDATE uploaded_files SET status = 'needs_reupload', isDownloaded = 0 WHERE hash = :hash")
    suspend fun markNeedsReupload(hash: String)

    @Query("UPDATE uploaded_files SET isDownloaded = 0 WHERE hash = :hash")
    suspend fun markNotDownloaded(hash: String)

    @Query("SELECT COUNT(*) FROM uploaded_files WHERE status = 'needs_reupload'")
    suspend fun countNeedsReupload(): Int

    /**
     * Legacy single-message records above the Bot API download ceiling:
     * backed up, but not restorable through the app until re-uploaded
     * split. Useful for a History warning.
     */
    @Query(
        "SELECT * FROM uploaded_files WHERE status = 'success' AND isSplit = 0 AND fileSize > 20971520"
    )
    suspend fun getLegacyUnrestorable(): List<UploadedFile>

    @Query("SELECT * FROM uploaded_files ORDER BY uploadDate DESC")
    fun getAllRecords(): Flow<List<UploadedFile>>

    @Query("SELECT * FROM uploaded_files")
    suspend fun getAllRecordsSync(): List<UploadedFile>

    @Query("SELECT COUNT(*) FROM uploaded_files WHERE status = 'success'")
    suspend fun countSuccess(): Int

    @Query("SELECT COUNT(*) FROM uploaded_files WHERE status = 'failed'")
    suspend fun countFailed(): Int

    @Query("SELECT COUNT(*) FROM uploaded_files WHERE status = 'too_large'")
    suspend fun countTooLarge(): Int

    // Single aggregate query replacing 6 separate round-trips — cuts DB load
    // dramatically when called on every history update (e.g. during active sync).
    @Query(
        """
        SELECT
          SUM(CASE WHEN status = 'success' THEN 1 ELSE 0 END) AS uploaded,
          SUM(CASE WHEN status = 'failed' THEN 1 ELSE 0 END) AS failed,
          SUM(CASE WHEN status = 'too_large' THEN 1 ELSE 0 END) AS tooLarge,
          SUM(CASE WHEN status = 'success' AND (mimeType LIKE 'image/%' OR telegramFileId LIKE 'cloud_photo%') THEN 1 ELSE 0 END) AS photos,
          SUM(CASE WHEN status = 'success' AND (mimeType LIKE 'video/%' OR telegramFileId LIKE 'cloud_video%') THEN 1 ELSE 0 END) AS videos,
          SUM(CASE WHEN status = 'success' AND mimeType LIKE 'audio/%' THEN 1 ELSE 0 END) AS music,
          SUM(CASE WHEN status = 'success' THEN fileSize ELSE 0 END) AS totalSize
        FROM uploaded_files
        """
    )
    suspend fun getStatsSummary(): UploadStatsSummary

    // ── Download & Global Stats ───────────────────────────────────────────

    // Split files have no telegramFileId of their own (bytes live in
    // file_parts instead), so they must be included via isSplit = 1
    // even though telegramFileId is blank for them.
    // Only successful records are downloadable, and only ones not already
    // restored: the isDownloaded flag is the selection mechanism (cloud
    // restore marks unselected folders downloaded), so it must be honoured
    // here and never reset globally by the download worker.
    @Query("SELECT * FROM uploaded_files WHERE status = 'success' AND (telegramFileId != '' OR isSplit = 1) AND isDownloaded = 0")
    suspend fun getFilesToDownload(): List<UploadedFile>

    @Query("UPDATE uploaded_files SET isDownloaded = 1 WHERE hash = :hash")
    suspend fun markAsDownloaded(hash: String)

    @Query("SELECT SUM(fileSize) FROM uploaded_files WHERE status = 'success'")
    suspend fun getTotalSizeUploaded(): Long

    @Query("SELECT COUNT(*) FROM uploaded_files WHERE (mimeType LIKE 'image/%' OR telegramFileId LIKE 'cloud_photo%') AND status = 'success'")
    suspend fun countPhotos(): Int

    @Query("SELECT COUNT(*) FROM uploaded_files WHERE (mimeType LIKE 'video/%' OR telegramFileId LIKE 'cloud_video%') AND status = 'success'")
    suspend fun countVideos(): Int

    /**
     * Resets EVERY record to not-downloaded. Kept for compatibility, but
     * callers must not use it to start a selective restore: it makes
     * unselected folders download too and re-downloads the whole library.
     * Reset only the hashes the user actually selected.
     */
    @Query("UPDATE uploaded_files SET isDownloaded = 0")
    suspend fun resetAllDownloadStatus()

    @Query("UPDATE uploaded_files SET isDownloaded = 0 WHERE hash IN (:hashes)")
    suspend fun resetDownloadStatusForHashes(hashes: List<String>)

    @Query("UPDATE uploaded_files SET status = 'pending' WHERE status = 'failed'")
    suspend fun retryFailedUploads()

    @Query("DELETE FROM uploaded_files")
    suspend fun deleteAll()
}
