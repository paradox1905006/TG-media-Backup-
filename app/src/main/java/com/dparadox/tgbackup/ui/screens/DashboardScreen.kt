package com.dparadox.tgbackup.ui.screens

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dparadox.tgbackup.R
import com.dparadox.tgbackup.ui.MainViewModel
import com.dparadox.tgbackup.ui.components.*
import com.dparadox.tgbackup.ui.theme.*

@Composable
fun DashboardScreen(viewModel: MainViewModel) {
    val stats          by viewModel.stats.collectAsStateWithLifecycle()
    val settings        = viewModel.settings
    val syncPaused     by viewModel.syncPaused.collectAsStateWithLifecycle()
    val restorePaused  by viewModel.restorePaused.collectAsStateWithLifecycle()
    val isCloudSyncing by viewModel.isCloudSyncing.collectAsStateWithLifecycle()
    val cloudFolders   by viewModel.cloudFolders.collectAsStateWithLifecycle()
    val otherDevices   by viewModel.otherDevices.collectAsStateWithLifecycle()
    val otherDeviceFolders by viewModel.otherDeviceFolders.collectAsStateWithLifecycle()

    val syncWorkInfos     by viewModel.syncWorkInfo.collectAsStateWithLifecycle()
    // Periodic work sits ENQUEUED between runs, so "syncing" means RUNNING
    // (periodic) or unfinished manual work — never merely scheduled (H24).
    val isSyncing          = syncWorkInfos.any {
        it.state == androidx.work.WorkInfo.State.RUNNING ||
            ("periodic" !in it.tags && !it.state.isFinished)
    }
    val encryptionEnabled  by viewModel.encryptionEnabled.collectAsStateWithLifecycle()
    val fullDeviceSync     by viewModel.fullDeviceSyncEnabled.collectAsStateWithLifecycle()
    // Re-read plain settings values whenever credentials/import change them.
    val settingsVersion    by viewModel.settingsVersion.collectAsStateWithLifecycle()
    val periodicSyncInfos  by viewModel.periodicSyncWorkInfo.collectAsStateWithLifecycle()
    val periodicRunning    = periodicSyncInfos.any { it.state == androidx.work.WorkInfo.State.RUNNING }
    val syncProgress      by viewModel.syncProgressPercent.collectAsStateWithLifecycle()
    val syncQueueSnapshot by viewModel.syncQueueSnapshot.collectAsStateWithLifecycle()
    val downloadWorkInfos by viewModel.downloadWorkInfo.collectAsStateWithLifecycle()
    val downloadProgress  by viewModel.downloadProgressPercent.collectAsStateWithLifecycle()
    val restorePreviewCount by viewModel.restorePreviewCount.collectAsStateWithLifecycle()

    if (restorePreviewCount != null) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissRestorePreview() },
            containerColor = SurfaceElevated,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            title = { Text("Restore from Telegram?", fontWeight = FontWeight.Bold) },
            text = { Text("$restorePreviewCount file(s) will be downloaded from your Telegram chat back to this device.") },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmRestoreFromPreview() },
                    colors = ButtonDefaults.buttonColors(containerColor = Primary, contentColor = MaterialTheme.colorScheme.onPrimary)
                ) { Text("Restore ${restorePreviewCount}", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                OutlinedButton(onClick = { viewModel.dismissRestorePreview() }) { Text("Cancel") }
            }
        )
    }
    val isRestoring        = downloadWorkInfos.any { !it.state.isFinished }
    val restoreQueued      = isRestoring &&
        downloadWorkInfos.none { it.state == androidx.work.WorkInfo.State.RUNNING }

    // ── Cloud folder picker dialog ─────────────────────────────────────
    cloudFolders?.let { folders ->
        CloudFolderPickerDialog(
            folderCounts = folders,
            onConfirm    = { viewModel.confirmCloudRestore(it) },
            onDismiss    = { viewModel.cancelCloudRestore() }
        )
    }

    // ── Cross-device restore dialogs ──────────────────────────────────
    otherDeviceFolders?.let { picker ->
        CloudFolderPickerDialog(
            folderCounts = picker.folderCounts,
            title        = "Restore from ${picker.device.ifEmpty { "Unnamed device" }}",
            subtitle     = "Media files only — your history will not change",
            onConfirm    = { viewModel.confirmOtherDeviceRestore(it) },
            onDismiss    = { viewModel.backToOtherDevices() }
        )
    } ?: otherDevices?.let { devices ->
        OtherDevicePickerDialog(
            devices   = devices,
            onSelect  = { viewModel.selectOtherDevice(it) },
            onDismiss = { viewModel.cancelOtherDeviceRestore() }
        )
    }

    // ── Cloud scan loading dialog ─────────────────────────────────────
    if (isCloudSyncing) {
        Dialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)
        ) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(32.dp))
                    .background(SurfaceElevated)
            ) {
                Column(
                    Modifier.padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    CircularProgressIndicator(
                        color       = Primary,
                        strokeWidth = 2.5.dp,
                        modifier    = Modifier.size(40.dp)
                    )
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Scanning Cloud", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = TextPrimary)
                        Text("Discovering your backup folders…", fontSize = 12.sp, color = TextMuted, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }

    // ── Main scroll content ───────────────────────────────────────────
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        // Header
        Header(settings.isConfigured())

        // Cloud stats
        CloudStatsCard(stats, syncQueueSnapshot)

        // Sync controls
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel("SYNC ENGINE")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PremiumActionButton(
                    label   = if (isSyncing) (if (syncPaused) "Resume Sync" else "Pause Sync") else "Start Sync",
                    icon    = if (isSyncing && syncPaused) Icons.Default.PlayArrow else if (isSyncing) Icons.Default.Pause else Icons.Default.Sync,
                    color   = if (isSyncing && syncPaused) Warning else Primary,
                    enabled = settings.isConfigured(),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (isSyncing) viewModel.toggleSyncPause() else {
                            viewModel.schedulePeriodicSync(); viewModel.syncNow()
                        }
                    }
                )
                PremiumActionButton(
                    label   = "Backup DB",
                    icon    = Icons.Default.CloudUpload,
                    color   = SurfaceElevated,
                    contentColor = Primary,
                    enabled = settings.isConfigured() && !isCloudSyncing,
                    modifier = Modifier.weight(1f),
                    onClick = { viewModel.backupToCloud {} }
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PremiumActionButton(
                    label   = "Restore DB",
                    icon    = Icons.Default.CloudDownload,
                    color   = SurfaceElevated,
                    contentColor = Primary,
                    enabled = settings.isConfigured() && !isCloudSyncing,
                    modifier = Modifier.weight(1f),
                    onClick = { viewModel.restoreDbFromLastPin {} }
                )
            }
            if (isSyncing) {
                UploadProgressBar(
                    percent = syncProgress,
                    label = if (syncPaused) "Paused" else "Backing up"
                )
                // H11: Stop actually cancels the sync work; Pause (above)
                // only makes the worker wait between files.
                OutlinedButton(
                    onClick = { viewModel.stopSync() },
                    shape = RoundedCornerShape(20.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Destructive.copy(alpha = 0.5f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Destructive),
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Icon(Icons.Default.Stop, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Stop Sync", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }
        }

        // Cloud restore
        CloudRestoreCard(
            isConfigured    = settings.isConfigured(),
            isRestoring     = isRestoring,
            restoreQueued   = restoreQueued,
            restorePaused   = restorePaused,
            isCloudSyncing  = isCloudSyncing,
            downloadProgress = downloadProgress,
            onBrowseCloud   = { viewModel.restoreFromCloud {} },
            onOtherDevices  = { viewModel.browseOtherDevices() },
            onRestoreAll    = { viewModel.requestRestorePreview() },
            onPause         = { viewModel.setRestorePaused(true) },
            onResume        = { viewModel.setRestorePaused(false) },
            onCancel        = { viewModel.cancelDownload() }
        )

        // Lifetime stats
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionLabel("LIFETIME STATS")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile(
                    label  = "BACKED UP",
                    value  = stats.uploaded.toString(),
                    accentColor = Success,
                    icon   = Icons.Default.CloudDone,
                    modifier = Modifier.weight(1f)
                )
                StatTile(
                    label  = "ERRORS",
                    value  = stats.failed.toString(),
                    accentColor = Destructive,
                    icon   = Icons.Default.ErrorOutline,
                    modifier = Modifier.weight(1f)
                )
                StatTile(
                    label  = "SKIPPED",
                    value  = stats.tooLarge.toString(),
                    accentColor = Warning,
                    icon   = Icons.Default.Block,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Engine info — real current settings, never hardcoded (H24).
        // settingsVersion is read so this recomposes after import/save.
        if (settingsVersion >= 0) {
            EngineInfoCard(
                fullDeviceSync = fullDeviceSync,
                encryptionEnabled = encryptionEnabled,
                autoSyncEnabled = settings.autoSyncEnabled,
                syncIntervalHours = settings.syncIntervalHours,
                periodicRunning = periodicRunning,
                wifiOnly = settings.wifiOnly,
                isConfigured = settings.isConfigured()
            )
        }

        Spacer(Modifier.height(8.dp))
    }
}

// ── Header ─────────────────────────────────────────────────────────────────

@Composable
private fun Header(isConfigured: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(PrimaryDim),
            contentAlignment = Alignment.Center
        ) {
            // Real app logo (transparent PNG), fitted inside the tile —
            // the old Send glyph looked like a cropped paper plane.
            androidx.compose.foundation.Image(
                painter = painterResource(com.dparadox.tgbackup.R.drawable.logo),
                contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 7.dp)
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                "TG \u00d7 Media Backup",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    Modifier.size(8.dp).clip(CircleShape)
                        .background(if (isConfigured) Success else Warning)
                )
                Text(
                    if (isConfigured) "Engine Active" else "Setup needed",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (isConfigured) Success else Warning
                )
            }
        }
    }
}

// ── Backup status card ─────────────────────────────────────────────────────

/**
 * Calm Premium hero card: Telegram Cloud totals with backed-up percentage.
 * The fraction math is unchanged from the previous ring card: resolved files
 * (uploaded + failed + too large) are always in the total, and while a sync
 * run is active the still-queued files are added so the percentage does not
 * sit at 100% for the whole backup.
 */
@Composable
private fun CloudStatsCard(stats: MainViewModel.Stats, queueSnapshot: MainViewModel.SyncQueueSnapshot?) {
    val resolved = stats.uploaded + stats.failed + stats.tooLarge
    val displayUploaded: Int
    val total: Int
    if (queueSnapshot != null) {
        val alreadyUploadedBeforeThisRun = resolved - queueSnapshot.current
        displayUploaded = resolved
        total = alreadyUploadedBeforeThisRun + queueSnapshot.total
    } else {
        displayUploaded = stats.uploaded
        total = resolved
    }
    val fraction = if (total > 0) displayUploaded.toFloat() / total else 0f
    val animated by animateFloatAsState(fraction, tween(700), label = "heroProgress")

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(32.dp))
            .background(HeroContainer)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(Icons.Default.Cloud, null, tint = OnHeroMuted, modifier = Modifier.size(18.dp))
            Text(
                "TELEGRAM CLOUD",
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.6.sp,
                color = OnHeroMuted,
                modifier = Modifier.weight(1f)
            )
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(HeroIconContainer)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    "${(animated * 100).toInt()}%",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = OnHeroContainer
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LinearProgressIndicator(
                progress = { animated.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)),
                color = OnHeroContainer,
                trackColor = HeroIconContainer,
                // No M3 stop dot: at 0% it sat at the far right and read
                // as if the bar were already full.
                drawStopIndicator = {}
            )
            Text(
                if (total > 0) "$displayUploaded of $total files backed up"
                else "No files backed up yet",
                fontSize = 13.sp,
                color = OnHeroMuted
            )
        }
        Row(Modifier.fillMaxWidth()) {
            CloudStat(Icons.Default.Photo, "Photos", stats.photos.toString(), Modifier.weight(1f))
            CloudStat(Icons.Default.Videocam, "Videos", stats.videos.toString(), Modifier.weight(1f))
            CloudStat(Icons.Default.MusicNote, "Music", stats.music.toString(), Modifier.weight(1f))
            CloudStat(Icons.Default.Storage, "Storage", formatSize(stats.totalSize), Modifier.weight(1f))
        }
    }
}

@Composable
private fun CloudStat(icon: ImageVector, label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            Modifier.size(40.dp).clip(CircleShape).background(HeroIconContainer),
            contentAlignment = Alignment.Center
        ) { Icon(icon, null, tint = OnHeroContainer, modifier = Modifier.size(19.dp)) }
        Text(
            value,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            color = OnHeroContainer,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            label, fontSize = 11.sp, color = OnHeroMuted, maxLines = 1,
            softWrap = false, overflow = TextOverflow.Ellipsis
        )
    }
}

// ── Upload / download progress bar ──────────────────────────────────────────

@Composable
private fun UploadProgressBar(percent: Int?, label: String) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("$label…", fontSize = 12.sp, color = TextSecondary, fontWeight = FontWeight.Medium)
            Text(
                if (percent != null) "$percent%" else "…",
                fontSize = 12.sp,
                color = Primary,
                fontWeight = FontWeight.Bold
            )
        }
        if (percent != null) {
            LinearProgressIndicator(
                progress = { (percent / 100f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = Primary,
                trackColor = SurfaceAlt,
                drawStopIndicator = {}
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = Primary,
                trackColor = SurfaceAlt,
            )
        }
    }
}

// ── Cloud restore card ───────────────────────────────────────────────────────

@Composable
private fun CloudRestoreCard(
    isConfigured: Boolean,
    isRestoring: Boolean,
    restoreQueued: Boolean = false,
    restorePaused: Boolean,
    isCloudSyncing: Boolean,
    downloadProgress: Int? = null,
    onBrowseCloud: () -> Unit,
    onOtherDevices: () -> Unit,
    onRestoreAll: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel("CLOUD RESTORE")

        PremiumCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {

                // Status row
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        when {
                            isRestoring && !restorePaused -> PulsingDot(Success)
                            isRestoring && restorePaused  -> PulsingDot(Warning)
                            else -> Box(Modifier.size(8.dp).clip(CircleShape).background(TextMuted))
                        }
                        Text(
                            when {
                                isCloudSyncing                -> "Scanning folders…"
                                isRestoring && restoreQueued  -> "Queued"
                                isRestoring && !restorePaused -> "Downloading"
                                isRestoring && restorePaused  -> "Paused"
                                else                          -> "Ready"
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize   = 15.sp,
                            color      = TextPrimary
                        )
                    }

                    if (isRestoring) {
                        StatusBadge(
                            label = if (restorePaused) "PAUSED" else "ACTIVE",
                            color = if (restorePaused) Warning else Success
                        )
                    }
                }

                Text(
                    if (isRestoring && restoreQueued)
                        "Restore is queued and will start after the current backup task finishes."
                    else if (isRestoring)
                        "Your media is being restored from Telegram Cloud to your device gallery."
                    else
                        "Browse your Telegram Cloud backup and selectively restore specific folders, download everything at once, or restore media from another device sharing this group.",
                    fontSize   = 13.sp,
                    color      = TextSecondary,
                    lineHeight = 19.sp
                )

                if (isRestoring && !restorePaused) {
                    UploadProgressBar(percent = downloadProgress, label = "Restoring")
                }

                // Buttons
                AnimatedContent(
                    targetState = isRestoring,
                    transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(150)) },
                    label = "restore_buttons"
                ) { restoring ->
                    if (!restoring) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            // Browse cloud folders
                            Button(
                                onClick  = onBrowseCloud,
                                enabled  = isConfigured && !isCloudSyncing,
                                shape    = RoundedCornerShape(20.dp),
                                colors   = ButtonDefaults.buttonColors(
                                    containerColor        = Primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                    disabledContainerColor = SurfaceElevated,
                                    disabledContentColor  = TextMuted
                                ),
                                modifier = Modifier.weight(1f).height(50.dp)
                            ) {
                                Icon(Icons.Default.FolderOpen, null, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(7.dp))
                                Text("Browse", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            }

                            // Restore all
                            OutlinedButton(
                                onClick  = onRestoreAll,
                                enabled  = isConfigured && !isCloudSyncing,
                                shape    = RoundedCornerShape(20.dp),
                                border   = androidx.compose.foundation.BorderStroke(
                                    1.dp, if (isConfigured) Success.copy(alpha = 0.5f) else Border
                                ),
                                colors   = ButtonDefaults.outlinedButtonColors(contentColor = Success, disabledContentColor = TextMuted),
                                modifier = Modifier.weight(1f).height(50.dp)
                            ) {
                                Icon(Icons.Default.CloudDownload, null, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(7.dp))
                                Text("Restore All", fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        // Cross-device media restore (history never imported)
                        OutlinedButton(
                            onClick  = onOtherDevices,
                            enabled  = isConfigured && !isCloudSyncing,
                            shape    = RoundedCornerShape(20.dp),
                            border   = androidx.compose.foundation.BorderStroke(
                                1.dp, if (isConfigured) Primary.copy(alpha = 0.5f) else Border
                            ),
                            colors   = ButtonDefaults.outlinedButtonColors(contentColor = Primary, disabledContentColor = TextMuted),
                            modifier = Modifier.fillMaxWidth().height(50.dp)
                        ) {
                            Icon(Icons.Default.Devices, null, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(7.dp))
                            Text("Restore from Other Device", fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            // Pause / Resume
                            Button(
                                onClick  = if (restorePaused) onResume else onPause,
                                shape    = RoundedCornerShape(20.dp),
                                colors   = ButtonDefaults.buttonColors(
                                    containerColor = if (restorePaused) Success else Warning,
                                    contentColor   = Color.Black
                                ),
                                modifier = Modifier.weight(1f).height(50.dp)
                            ) {
                                Icon(
                                    if (restorePaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                    null, modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    if (restorePaused) "Resume" else "Pause",
                                    fontWeight = FontWeight.SemiBold, fontSize = 14.sp
                                )
                            }

                            // Cancel
                            OutlinedButton(
                                onClick  = onCancel,
                                shape    = RoundedCornerShape(20.dp),
                                border   = androidx.compose.foundation.BorderStroke(1.dp, Destructive.copy(alpha = 0.5f)),
                                colors   = ButtonDefaults.outlinedButtonColors(contentColor = Destructive),
                                modifier = Modifier.weight(1f).height(50.dp)
                            ) {
                                Icon(Icons.Default.Stop, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Cancel", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ── Engine info card ────────────────────────────────────────────────────────

@Composable
private fun EngineInfoCard(
    fullDeviceSync: Boolean,
    encryptionEnabled: Boolean,
    autoSyncEnabled: Boolean,
    syncIntervalHours: Int,
    periodicRunning: Boolean,
    wifiOnly: Boolean,
    isConfigured: Boolean
) {
    PremiumCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(4.dp)) {
            EngineInfoRow(
                Icons.Default.Security, "Backup Mode",
                if (fullDeviceSync) "Full Device Scan" else "Selected Folders"
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            EngineInfoRow(
                Icons.Default.Lock, "Encryption",
                if (encryptionEnabled) "On (AES-GCM)" else "Off"
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            EngineInfoRow(
                Icons.Default.Bolt, "Auto Backup",
                when {
                    !isConfigured -> "Not Set Up"
                    periodicRunning -> "Running Now"
                    autoSyncEnabled -> "Every ${syncIntervalHours}h"
                    else -> "Manual Only"
                }
            )
            GradientDivider(Modifier.padding(horizontal = 16.dp))
            EngineInfoRow(
                Icons.Default.Wifi, "Wi-Fi Only",
                if (wifiOnly) "On" else "Off"
            )
        }
    }
}

@Composable
private fun EngineInfoRow(icon: ImageVector, label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(icon, null, tint = TextMuted, modifier = Modifier.size(18.dp))
        Text(
            label, color = TextSecondary, fontSize = 14.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            value, color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis
        )
    }
}

// ── Premium action button ──────────────────────────────────────────────────

@Composable
private fun PremiumActionButton(
    label: String,
    icon: ImageVector,
    color: Color,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    contentColor: Color = MaterialTheme.colorScheme.onPrimary,
    onClick: () -> Unit
) {
    // FIX (double-click + competing animations):
    //   Original code had BOTH `Button(onClick = onClick)` AND
    //   `.bounceClick(enabled, onClick)` on the same composable, which meant:
    //     1. Every tap fired onClick TWICE (Button's handler + bounceClick's clickable)
    //     2. Two scale animations fought each other — graphicsLayer(scale=0.97f when
    //        disabled) vs bounceClick(scale=0.96f on press) — causing a visible
    //        stutter on the first press after re-enabling.
    //   Solution: use the Button's own InteractionSource to drive the scale animation.
    //   collectIsPressedAsState() couples the animation to the Button's internal
    //   press state so there is exactly ONE click handler and ONE scale driver.
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue   = when {
            !enabled     -> 1f          // no animation when disabled
            isPressed    -> 0.95f
            else         -> 1f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioLowBouncy,
            stiffness    = Spring.StiffnessMediumLow
        ),
        label = "action_btn_scale"
    )

    Button(
        onClick           = onClick,
        enabled           = enabled,
        interactionSource = interactionSource,
        modifier          = modifier
            .height(56.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale },
        shape  = RoundedCornerShape(22.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor        = if (color == SurfaceElevated) MaterialTheme.colorScheme.secondaryContainer else color,
            contentColor          = if (color == SurfaceElevated) MaterialTheme.colorScheme.onSecondaryContainer else contentColor,
            disabledContainerColor = SurfaceAlt,
            disabledContentColor  = TextMuted
        ),
        elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp)
    ) {
        Icon(icon, null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

// ── Cloud folder picker dialog ─────────────────────────────────────────────

@Composable
internal fun CloudFolderPickerDialog(
    folderCounts: Map<String, Int>,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
    title: String = "Cloud Restore",
    subtitle: String = "Select folders to download"
) {
    val folders         = remember(folderCounts) { folderCounts.keys.sorted() }
    // Saveable so rotation does not reset the user's folder selection.
    val selectedList    = rememberSaveable(folderCounts) { mutableStateOf(folders) }
    val selectedFolders = remember(selectedList.value) { selectedList.value.toSet() }
    val allSelected     = selectedFolders.size == folders.size
    val totalFiles      = selectedFolders.sumOf { folderCounts[it] ?: 0 }

    Dialog(
        onDismissRequest = onDismiss,
        properties       = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.85f)
                .clip(RoundedCornerShape(32.dp))
                .background(SurfaceElevated)
        ) {
            Column(Modifier.fillMaxSize()) {

                // Header
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(listOf(PrimaryDim, Color.Transparent))
                        )
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(
                            Modifier.size(40.dp).clip(RoundedCornerShape(18.dp)).background(PrimaryDim),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.CloudDownload, null, tint = Primary, modifier = Modifier.size(22.dp))
                        }
                        Column {
                            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, color = TextPrimary, letterSpacing = (-0.2).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(subtitle, fontSize = 12.sp, color = TextSecondary)
                        }
                    }
                    StatusBadge("${folders.size} folder${if (folders.size == 1) "" else "s"} found", Primary)
                }

                GradientDivider()

                // Select all
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedList.value = if (allSelected) emptyList() else folders }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment     = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(
                            if (allSelected) Icons.Default.CheckBox else Icons.Default.CheckBoxOutlineBlank,
                            null, tint = if (allSelected) Primary else TextMuted, modifier = Modifier.size(22.dp)
                        )
                        Text("Select All", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }
                    Text("${selectedFolders.size} / ${folders.size}", color = TextMuted, fontSize = 12.sp)
                }

                GradientDivider()

                // Folder list
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 6.dp)
                ) {
                    items(folders, key = { it }) { folder ->
                        val isSelected  = folder in selectedFolders
                        val fileCount   = folderCounts[folder] ?: 0
                        val displayName = folder.ifBlank { "Uncategorised" }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedList.value = if (isSelected)
                                        selectedList.value - folder
                                    else
                                        selectedList.value + folder
                                }
                                .background(if (isSelected) PrimaryDim else Color.Transparent)
                                .padding(horizontal = 20.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                if (isSelected) Icons.Default.CheckBox else Icons.Default.CheckBoxOutlineBlank,
                                null, tint = if (isSelected) Primary else TextMuted,
                                modifier = Modifier.size(20.dp)
                            )
                            Box(
                                Modifier.size(36.dp).clip(RoundedCornerShape(14.dp))
                                    .background(if (isSelected) PrimaryDim else SurfaceAlt),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Folder, null,
                                    tint = if (isSelected) Primary else TextMuted,
                                    modifier = Modifier.size(19.dp))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    displayName,
                                    color = if (isSelected) TextPrimary else TextSecondary,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                Text("$fileCount file${if (fileCount != 1) "s" else ""}", color = TextMuted, fontSize = 11.sp)
                            }
                            if (isSelected) {
                                Icon(Icons.Default.Check, null, tint = Primary, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }

                GradientDivider()

                // Action bar
                Row(
                    modifier = Modifier.fillMaxWidth().padding(18.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        shape   = RoundedCornerShape(20.dp),
                        border  = androidx.compose.foundation.BorderStroke(1.dp, Border),
                        colors  = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary),
                        modifier = Modifier.weight(1f).height(50.dp)
                    ) { Text("Cancel", fontWeight = FontWeight.SemiBold) }

                    Button(
                        onClick  = { onConfirm(selectedFolders) },
                        enabled  = selectedFolders.isNotEmpty(),
                        shape    = RoundedCornerShape(20.dp),
                        colors   = ButtonDefaults.buttonColors(
                            containerColor        = Primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            disabledContainerColor = SurfaceAlt,
                            disabledContentColor  = TextMuted
                        ),
                        modifier = Modifier.weight(2f).height(50.dp)
                    ) {
                        Icon(Icons.Default.CloudDownload, null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Download  ·  $totalFiles files", fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

// ── Other-device picker dialog ─────────────────────────────────────────────

@Composable
internal fun OtherDevicePickerDialog(
    devices: List<com.dparadox.tgbackup.data.DbBackupManager.IndexEntry>,
    onSelect: (com.dparadox.tgbackup.data.DbBackupManager.IndexEntry) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties       = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.85f)
                .clip(RoundedCornerShape(32.dp))
                .background(SurfaceElevated)
        ) {
            Column(Modifier.fillMaxSize()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(PrimaryDim, Color.Transparent)))
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(
                            Modifier.size(40.dp).clip(RoundedCornerShape(18.dp)).background(PrimaryDim),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.Devices, null, tint = Primary, modifier = Modifier.size(22.dp))
                        }
                        Column {
                            Text("Restore from Other Device", fontWeight = FontWeight.SemiBold, fontSize = 18.sp, color = TextPrimary, letterSpacing = (-0.2).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("Pick a device to restore its media files. Your history will not change.", fontSize = 12.sp, color = TextSecondary, lineHeight = 17.sp)
                        }
                    }
                    StatusBadge("${devices.size} other device${if (devices.size != 1) "s" else ""} found", Primary)
                }

                GradientDivider()

                if (devices.isEmpty()) {
                    Column(
                        Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(Icons.Default.Devices, null, tint = TextMuted, modifier = Modifier.size(40.dp))
                        Spacer(Modifier.height(14.dp))
                        Text(
                            "No other devices in the backup index yet. Push a backup (Backup DB) from the other phone with its own Device name, then try again.",
                            color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(vertical = 6.dp)
                    ) {
                        items(devices, key = { it.key }) { entry ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelect(entry) }
                                    .padding(horizontal = 20.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    Modifier.size(40.dp).clip(RoundedCornerShape(16.dp)).background(PrimaryDim),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.PhoneAndroid, null, tint = Primary, modifier = Modifier.size(20.dp))
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        entry.device.ifEmpty { "Unnamed device" },
                                        color = TextPrimary, fontWeight = FontWeight.SemiBold,
                                        fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        if (entry.timestamp > 0)
                                            "Last backup " + java.text.SimpleDateFormat(
                                                "d MMM yyyy, h:mm a", java.util.Locale.getDefault()
                                            ).format(java.util.Date(entry.timestamp))
                                        else "Last backup time unknown",
                                        color = TextMuted, fontSize = 12.sp, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Icon(Icons.Default.ChevronRight, null, tint = TextMuted, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }

                GradientDivider()
                Row(modifier = Modifier.fillMaxWidth().padding(18.dp)) {
                    OutlinedButton(
                        onClick = onDismiss,
                        shape   = RoundedCornerShape(20.dp),
                        border  = androidx.compose.foundation.BorderStroke(1.dp, Border),
                        colors  = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary),
                        modifier = Modifier.fillMaxWidth().height(50.dp)
                    ) { Text("Cancel", fontWeight = FontWeight.SemiBold) }
                }
            }
        }
    }
}

// ── Helpers ────────────────────────────────────────────────────────────────

private fun formatSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> "%.2f GB".format(gb)
        mb >= 1.0 -> "%.1f MB".format(mb)
        else -> "${bytes / 1024} KB"
    }
}
