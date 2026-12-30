package com.dparadox.tgbackup.worker

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.dparadox.tgbackup.data.AppDatabase
import com.dparadox.tgbackup.data.DbBackupManager
import com.dparadox.tgbackup.data.SettingsManager
import com.dparadox.tgbackup.network.TelegramApi
import com.dparadox.tgbackup.network.TelegramException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DatabaseBackupWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    private val settings = SettingsManager(appContext)
    private val db = AppDatabase.getInstance(appContext)
    private val dao = db.uploadedFileDao()
    private val filePartDao = db.filePartDao()
    private val telegramApi = TelegramApi(appContext.contentResolver)
    private val appContextRef = appContext

    override suspend fun doWork(): Result {
        // Serialize with sync/download/migration (see WorkerLocks).
        if (!WorkerLocks.mutex.tryLock()) {
            Log.d(TAG, "Another backup worker is running; retrying later.")
            return Result.retry()
        }
        try {
            return withContext(Dispatchers.IO) { runBackup() }
        } finally {
            WorkerLocks.mutex.unlock()
        }
    }

    private suspend fun runBackup(): Result {
        if (!settings.isConfigured() || !settings.dbBackupEnabled) return Result.success()

        // The periodic request may have been scheduled without network
        // constraints (or the Wi-Fi-only setting changed since), so the
        // decision is enforced here as well: never spend mobile data on a
        // scheduled snapshot when the user asked for Wi-Fi only.
        if (settings.wifiOnly && !isOnWifi()) {
            Log.d(TAG, "Wi-Fi only is on and Wi-Fi is not connected; deferring DB backup.")
            return if (runAttemptCount < 3) Result.retry() else Result.success()
        }
        if (settings.quietHoursEnabled && !settings.isWithinQuietHours()) {
            Log.d(TAG, "Outside the quiet-hours backup window; deferring DB backup.")
            return if (runAttemptCount < 3) Result.retry() else Result.success()
        }

        return try {
            // Delegates to the shared, security-fixed builder — no plaintext
            // bot token / chat ID / encryption key in the JSON that gets
            // uploaded to the group itself.
            DbBackupManager.pushBackup(
                telegramApi, settings, dao, filePartDao,
                captionPrefix = "Scheduled Database Backup"
            )
            Result.success()
        } catch (e: TelegramException) {
            Log.e(TAG, "Backup failed", e)
            // Revoked token / wrong chat / bot kicked will not fix itself.
            if (e.isPermanent) Result.failure()
            else if (runAttemptCount < 3) Result.retry() else Result.failure()
        } catch (e: Exception) {
            Log.e(TAG, "Backup failed", e)
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = appContextRef.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    companion object {
        private const val TAG = "DBBackupWorker"
    }
}
