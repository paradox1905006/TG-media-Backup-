package com.dparadox.tgbackup

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import com.dparadox.tgbackup.data.SettingsManager
import com.dparadox.tgbackup.ui.MainViewModel
import com.dparadox.tgbackup.worker.DatabaseBackupWorker
import com.dparadox.tgbackup.worker.SyncWorker
import dagger.hilt.android.HiltAndroidApp
import java.util.concurrent.TimeUnit

/**
 * Application class — runs once when the app process starts.
 * Creates the notification channel needed for WorkManager foreground
 * service notifications (required on Android 8+).
 */
@HiltAndroidApp
class TgBackupApplication : Application(), ImageLoaderFactory {

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "tg_backup_progress"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        schedulePeriodicWork()
    }

    /**
     * H3: arm periodic sync + DB backup on every process start, so a fresh
     * install with auto-sync default-on actually syncs once credentials are
     * saved, and schedules lost to OEM task-killers are recreated. Mirrors
     * MainViewModel.ensureSchedules() — same unique names, tags and
     * constraints (including Wi-Fi Only for the DB backup). UPDATE policy
     * makes re-arming on each start idempotent.
     */
    private fun schedulePeriodicWork() {
        try {
            val settings = SettingsManager(this)
            val workManager = WorkManager.getInstance(this)
            val network = if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(network)
                .setRequiresBatteryNotLow(true)
                .build()

            if (settings.autoSyncEnabled && settings.isConfigured()) {
                val sync = PeriodicWorkRequestBuilder<SyncWorker>(
                    settings.syncIntervalHours.coerceIn(1, 168).toLong(),
                    TimeUnit.HOURS, 15L, TimeUnit.MINUTES
                )
                    .setConstraints(constraints)
                    .addTag("periodic")
                    .addTag(MainViewModel.TAG_SYNC)
                    .build()
                workManager.enqueueUniquePeriodicWork(
                    MainViewModel.PERIODIC_SYNC_WORK, ExistingPeriodicWorkPolicy.UPDATE, sync
                )
            } else {
                workManager.cancelUniqueWork(MainViewModel.PERIODIC_SYNC_WORK)
            }

            if (settings.dbBackupEnabled && settings.isConfigured()) {
                val dbBackup = PeriodicWorkRequestBuilder<DatabaseBackupWorker>(
                    settings.dbBackupIntervalHours.coerceIn(1, 168).toLong(),
                    TimeUnit.HOURS, 15L, TimeUnit.MINUTES
                )
                    .setConstraints(constraints)
                    .addTag("periodic")
                    .build()
                workManager.enqueueUniquePeriodicWork(
                    MainViewModel.PERIODIC_DB_WORK, ExistingPeriodicWorkPolicy.UPDATE, dbBackup
                )
            } else {
                workManager.cancelUniqueWork(MainViewModel.PERIODIC_DB_WORK)
            }
        } catch (e: Exception) {
            // Scheduling must never crash app start; MainViewModel re-arms
            // the same jobs when the UI opens.
            android.util.Log.w("TgBackupApplication", "Periodic scheduling failed", e)
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .crossfade(true)
            .build()
    }

    /**
     * Android 8+ requires a notification channel to be declared before
     * showing any notification. We create one channel for backup progress.
     */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW   // Low = no sound, no heads-up
            ).apply {
                description = "Shows upload progress during Telegram backup"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }
}
