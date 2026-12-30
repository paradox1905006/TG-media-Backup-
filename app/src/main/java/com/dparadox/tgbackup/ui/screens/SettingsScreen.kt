@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.dparadox.tgbackup.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dparadox.tgbackup.R
import com.dparadox.tgbackup.data.SettingsManager
import com.dparadox.tgbackup.ui.MainViewModel
import com.dparadox.tgbackup.ui.components.*
import com.dparadox.tgbackup.ui.theme.*

@Composable
fun SettingsScreen(viewModel: MainViewModel) {
    val context           = LocalContext.current
    val validationResult  by viewModel.validationResult.collectAsStateWithLifecycle()
    val isValidating      by viewModel.isValidating.collectAsStateWithLifecycle()
    val cloudFolders      by viewModel.cloudFolders.collectAsStateWithLifecycle()
    val otherDevices      by viewModel.otherDevices.collectAsStateWithLifecycle()
    val otherDeviceFolders by viewModel.otherDeviceFolders.collectAsStateWithLifecycle()
    val isCloudSyncing    by viewModel.isCloudSyncing.collectAsStateWithLifecycle()
    val isCheckingUpdate  by viewModel.isCheckingUpdate.collectAsStateWithLifecycle()
    val storageStats      by viewModel.storageStats.collectAsStateWithLifecycle()
    val settings           = viewModel.settings

    // Cloud folder dialog (also accessible from Settings for full-feature restore flow)
    cloudFolders?.let { folders ->
        CloudRestoreDialog(
            folderCounts = folders,
            onConfirm    = { viewModel.confirmCloudRestore(it) },
            onDismiss    = { viewModel.cancelCloudRestore() }
        )
    }

    // Cross-device restore dialogs (entry point is the Dashboard card;
    // mirrored here so the flow survives tab switches like cloud restore)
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

    // Local-backup import awaiting user confirmation (H7): a backup file
    // must never silently change bot/chat/key.
    var importPreview by remember { mutableStateOf<MainViewModel.ImportPreview?>(null) }
    importPreview?.let { preview ->
        AlertDialog(
            onDismissRequest = { viewModel.cancelImport(); importPreview = null },
            title = { Text("Import this backup?", fontWeight = FontWeight.Bold, color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "${preview.recordCount} history record(s) will be merged. " +
                            "Records already on this device are kept as they are.",
                        color = TextSecondary, lineHeight = 19.sp, fontSize = 13.sp
                    )
                    if (preview.splitCount > 0) {
                        Text(
                            "Includes ${preview.splitCount} split file(s) with their part maps.",
                            color = TextSecondary, lineHeight = 19.sp, fontSize = 13.sp
                        )
                    }
                    if (preview.splitWithoutParts > 0) {
                        Text(
                            "Warning: ${preview.splitWithoutParts} split file(s) have no part map in " +
                                "this file (old export format) and cannot be restored in the app.",
                            color = Destructive, lineHeight = 19.sp, fontSize = 13.sp
                        )
                    }
                    if (preview.changesCredentials) {
                        Text(
                            "Warning: this file will CHANGE your " +
                                listOfNotNull(
                                    if (preview.changesBot) "bot token" else null,
                                    if (preview.changesChat) "chat ID" else null,
                                    if (preview.changesKey) "encryption key" else null
                                ).joinToString(", ") +
                                ". Only continue if you created this file yourself — " +
                                "a file from someone else could redirect your backups to their group.",
                            color = Destructive, lineHeight = 19.sp, fontSize = 13.sp
                        )
                    }
                    preview.deviceName?.let { device ->
                        Text(
                            "Device name in file: $device",
                            color = TextSecondary, lineHeight = 19.sp, fontSize = 13.sp
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        importPreview = null
                        viewModel.confirmImport { }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (preview.changesCredentials) Destructive else Primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    shape = RoundedCornerShape(16.dp)
                ) { Text("Import", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.cancelImport(); importPreview = null }) {
                    Text("Cancel", color = TextSecondary)
                }
            },
            containerColor = SurfaceElevated,
            shape = RoundedCornerShape(28.dp)
        )
    }

    var botToken      by remember { mutableStateOf(settings.botToken) }
    var chatId        by remember { mutableStateOf(settings.chatId) }
    var showToken     by remember { mutableStateOf(false) }
    var uploadAsDoc   by remember { mutableStateOf(settings.uploadAsDocument) }
    var splitUploadEnabled by remember { mutableStateOf(settings.splitUploadEnabled) }
    var wifiOnly      by remember { mutableStateOf(settings.wifiOnly) }
    var quietHoursEnabled by remember { mutableStateOf(settings.quietHoursEnabled) }
    var quietStart    by remember { mutableIntStateOf(settings.quietHoursStart) }
    var quietEnd      by remember { mutableIntStateOf(settings.quietHoursEnd) }
    var autoSync      by remember { mutableStateOf(settings.autoSyncEnabled) }
    var intervalHours by remember { mutableIntStateOf(settings.syncIntervalHours) }
    var dbBackup      by remember { mutableStateOf(settings.dbBackupEnabled) }
    var dbInterval    by remember { mutableIntStateOf(settings.dbBackupIntervalHours) }
    var encryptionEnabled by remember { mutableStateOf(settings.encryptionEnabled) }
    var includeMusicBackup by remember { mutableStateOf(settings.includeMusicBackup) }
    var deviceNameInput by remember { mutableStateOf(settings.deviceName) }
    var savedDeviceName by remember { mutableStateOf(settings.deviceName) }
    val intervalOptions = listOf(1, 3, 6, 12, 24)

    // Refresh every local field when settings change underneath us
    // (import, credential save, migration) instead of showing stale values.
    val settingsVersion by viewModel.settingsVersion.collectAsStateWithLifecycle()
    var lastSeenSettingsVersion by remember { mutableIntStateOf(settingsVersion) }
    LaunchedEffect(settingsVersion) {
        if (settingsVersion != lastSeenSettingsVersion) {
            lastSeenSettingsVersion = settingsVersion
            botToken = settings.botToken
            chatId = settings.chatId
            uploadAsDoc = settings.uploadAsDocument
            splitUploadEnabled = settings.splitUploadEnabled
            wifiOnly = settings.wifiOnly
            quietHoursEnabled = settings.quietHoursEnabled
            quietStart = settings.quietHoursStart
            quietEnd = settings.quietHoursEnd
            autoSync = settings.autoSyncEnabled
            intervalHours = settings.syncIntervalHours
            dbBackup = settings.dbBackupEnabled
            dbInterval = settings.dbBackupIntervalHours
            encryptionEnabled = settings.encryptionEnabled
            includeMusicBackup = settings.includeMusicBackup
            deviceNameInput = settings.deviceName
            savedDeviceName = settings.deviceName
        }
    }

    val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    var isOptimized by remember {
        mutableStateOf(!powerManager.isIgnoringBatteryOptimizations(context.packageName))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp)
    ) {
        Spacer(Modifier.height(8.dp))

        // ── Page title ─────────────────────────────────────────
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Settings", style = MaterialTheme.typography.headlineMedium, color = TextPrimary)
            Text("Configure your backup engine", style = MaterialTheme.typography.bodySmall, color = TextMuted)
        }

        // ── Telegram credentials ───────────────────────────────
        SettingsSection(
            label = "TELEGRAM CREDENTIALS",
            icon  = Icons.Default.Key
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {

                // Bot token
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FieldLabel("Bot Token")
                    OutlinedTextField(
                        value              = botToken,
                        onValueChange      = { botToken = it; viewModel.clearValidationResult() },
                        modifier           = Modifier.fillMaxWidth(),
                        placeholder        = { Text("1234567890:ABCDef…", color = TextMuted, fontSize = 13.sp) },
                        visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon       = {
                            TextButton(onClick = { showToken = !showToken }) {
                                Text(if (showToken) "Hide" else "Show", color = Primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        },
                        keyboardOptions    = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine         = true,
                        colors             = credentialFieldColors(),
                        shape              = RoundedCornerShape(16.dp)
                    )
                }

                // Chat ID
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FieldLabel("Group / Channel Chat ID")
                    OutlinedTextField(
                        value           = chatId,
                        onValueChange   = { chatId = it; viewModel.clearValidationResult() },
                        modifier        = Modifier.fillMaxWidth(),
                        placeholder     = { Text("-1001234567890", color = TextMuted, fontSize = 13.sp) },
                        // Text keyboard: number pads on some phones have no '-' key.
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                        singleLine      = true,
                        colors          = credentialFieldColors(),
                        shape           = RoundedCornerShape(16.dp)
                    )
                }

                // Validation result
                AnimatedVisibility(visible = validationResult != null) {
                    validationResult?.let { result ->
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (result.ok) SuccessDim else DestructiveDim)
                        ) {
                            Row(
                                Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                Icon(
                                    if (result.ok) Icons.Default.CheckCircle else Icons.Default.Error,
                                    null,
                                    tint     = if (result.ok) Success else Destructive,
                                    modifier = Modifier.size(18.dp).padding(top = 1.dp)
                                )
                                Text(
                                    result.message,
                                    color    = if (result.ok) Success else Destructive,
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp
                                )
                            }
                        }
                    }
                }

                // Save button
                Button(
                    onClick  = { viewModel.validateAndSaveCredentials(botToken.trim(), chatId.trim()) },
                    enabled  = !isValidating && botToken.isNotBlank() && chatId.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape    = RoundedCornerShape(18.dp),
                    colors   = ButtonDefaults.buttonColors(
                        containerColor        = Primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        disabledContainerColor = SurfaceElevated,
                        disabledContentColor  = TextMuted
                    ),
                    elevation = ButtonDefaults.buttonElevation(0.dp)
                ) {
                    if (isValidating) {
                        CircularProgressIndicator(Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Validating…", fontWeight = FontWeight.Bold)
                    } else {
                        Icon(Icons.Default.Verified, null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Test & Save Credentials", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }

                Text(
                    "The bot must be an admin of a Topics-enabled group with Post Messages, " +
                        "Manage Topics, Pin Messages and Delete Messages permissions. " +
                        "Without Pin Messages, the backup index cannot be pinned for restore.",
                    color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
                )
            }
        }

        // ── Multi-device ───────────────────────────────────────
        SettingsSection(label = "MULTI-DEVICE", icon = Icons.Default.Devices) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FieldLabel("Device name")
                OutlinedTextField(
                    value           = deviceNameInput,
                    onValueChange   = { deviceNameInput = it.take(SettingsManager.MAX_DEVICE_NAME_LENGTH) },
                    modifier        = Modifier.fillMaxWidth(),
                    placeholder     = { Text("e.g. Pixel 8", color = TextMuted, fontSize = 13.sp) },
                    singleLine      = true,
                    colors          = credentialFieldColors(),
                    shape           = RoundedCornerShape(16.dp)
                )
                Text(
                    "Backing up from more than one phone to the same group? Give each phone a different " +
                        "device name. Topics are then created per device (for example \"Pixel 8 · Camera\") " +
                        "and each phone keeps its own history backup. Leave empty for single-device use. " +
                        "Changing the name later creates new topics; the old ones stay in Telegram.",
                    color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
                )
                val previewDevice = SettingsManager.sanitizeDeviceName(deviceNameInput)
                if (previewDevice.isNotEmpty()) {
                    Text(
                        "Topics will look like: " + SettingsManager.topicNameFor(previewDevice, "Camera"),
                        color = TextMuted, fontSize = 12.sp, lineHeight = 17.sp,
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
                Button(
                    onClick  = {
                        viewModel.saveDeviceName(deviceNameInput)
                        deviceNameInput = settings.deviceName
                        savedDeviceName = settings.deviceName
                    },
                    enabled  = SettingsManager.sanitizeDeviceName(deviceNameInput) != savedDeviceName,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape    = RoundedCornerShape(18.dp),
                    colors   = ButtonDefaults.buttonColors(
                        containerColor        = Primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        disabledContainerColor = SurfaceElevated,
                        disabledContentColor  = TextMuted
                    ),
                    elevation = ButtonDefaults.buttonElevation(0.dp)
                ) {
                    Icon(Icons.Default.Devices, null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Save Device Name", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
            }
        }

        // ── Appearance ──────────────────────────────────────────
        SettingsSection(label = "APPEARANCE", icon = Icons.Default.DarkMode) {
            Column(Modifier.padding(horizontal = 4.dp)) {
                val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
                val dynamicColor by viewModel.dynamicColorEnabled.collectAsStateWithLifecycle()
                val colorStyle by viewModel.colorStyle.collectAsStateWithLifecycle()

                Text("Theme", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    modifier = Modifier.padding(start = 10.dp, top = 8.dp, bottom = 6.dp))
                val themeOptions = listOf("System" to 0, "Light" to 1, "Dark" to 2, "AMOLED" to 3)
                // Custom equal-width segmented row: the stock segmented button
                // adds a check icon + default padding, which made "AMOLED"
                // wrap ("AMOLE/D") and the segments unequal height at 360dp.
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                        .height(44.dp)
                        .clip(RoundedCornerShape(50))
                        .border(1.dp, Border, RoundedCornerShape(50))
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    themeOptions.forEach { (label, mode) ->
                        val selected = themeMode == mode
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(if (selected) PrimaryDim else Color.Transparent)
                                .clickable { viewModel.setThemeMode(mode) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                label,
                                fontSize = 12.sp,
                                lineHeight = 14.sp,
                                letterSpacing = 0.sp,
                                maxLines = 1,
                                softWrap = false,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) Primary else TextSecondary,
                                modifier = Modifier.padding(horizontal = 2.dp)
                            )
                        }
                    }
                }
                Text("Colour Style", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    modifier = Modifier.padding(start = 10.dp, top = 14.dp, bottom = 6.dp))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ColorStyleOption(
                        label = "Calm Premium",
                        swatch = Color(0xFF12486B),
                        accent = Color(0xFF1479B8),
                        selected = colorStyle == 0,
                        modifier = Modifier.weight(1f),
                        onClick = { viewModel.setColorStyle(0) }
                    )
                    ColorStyleOption(
                        label = "Material You Soft",
                        swatch = Color(0xFFDCEFE6),
                        accent = Color(0xFF247A68),
                        selected = colorStyle == 1,
                        modifier = Modifier.weight(1f),
                        onClick = { viewModel.setColorStyle(1) }
                    )
                    ColorStyleOption(
                        label = "Clean Pro",
                        swatch = Color(0xFF142B3D),
                        accent = Color(0xFF35A6E8),
                        selected = colorStyle == 2,
                        modifier = Modifier.weight(1f),
                        onClick = { viewModel.setColorStyle(2) }
                    )
                }
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    PremiumToggle(
                        label       = "Dynamic Color (Material You)",
                        description = "Use colors from your wallpaper. When on, it overrides the colour style above.",
                        checked     = dynamicColor,
                        onChecked   = { viewModel.setDynamicColorEnabled(it) }
                    )
                }
            }
        }

        // ── Upload settings ────────────────────────────────────
        SettingsSection(label = "UPLOAD SETTINGS", icon = Icons.Default.CloudUpload) {
            Column(Modifier.padding(horizontal = 4.dp)) {
                PremiumToggle(
                    label       = "Auto Backup Service",
                    description = "Continuously scan and upload new media in the background.",
                    checked     = autoSync,
                    onChecked   = { autoSync = it; settings.autoSyncEnabled = it; viewModel.schedulePeriodicSync() }
                )
                GradientDivider(Modifier.padding(horizontal = 14.dp))
                PremiumToggle(
                    label       = "Wi-Fi Only",
                    description = "Only upload when connected to Wi-Fi — saves mobile data.",
                    checked     = wifiOnly,
                    onChecked   = {
                        wifiOnly = it; settings.wifiOnly = it
                        viewModel.schedulePeriodicSync(); viewModel.scheduleDbBackup()
                    }
                )
                GradientDivider(Modifier.padding(horizontal = 14.dp))
                PremiumToggle(
                    label       = "Upload as File",
                    description = "Send via Telegram's document mode — preserves original quality, no compression. Off uses photo/video mode (compressed, faster).",
                    checked     = uploadAsDoc,
                    onChecked   = { uploadAsDoc = it; settings.uploadAsDocument = it }
                )
                GradientDivider(Modifier.padding(horizontal = 14.dp))
                PremiumToggle(
                    label       = "Split-Upload Large Files",
                    description = "Large files are chunked into parts Telegram can download back, then reassembled on restore. Off: large files may be skipped or impossible to restore in the app.",
                    checked     = splitUploadEnabled,
                    onChecked   = { splitUploadEnabled = it; settings.splitUploadEnabled = it }
                )
                GradientDivider(Modifier.padding(horizontal = 14.dp))
                PremiumToggle(
                    label       = "Client-Side Encryption (AES)",
                    description = "Encrypt new uploads before they leave the phone. Already-uploaded files keep their current form. Save your encryption key below — without it, encrypted backups cannot be restored on a new phone.",
                    checked     = encryptionEnabled,
                    onChecked   = { encryptionEnabled = it; settings.encryptionEnabled = it; viewModel.setEncryptionEnabled(it) }
                )
                
                // Encryption Status Pane (MT-Manager Style)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    // Internal Storage Pane
                    StoragePane(
                        label = "Internal",
                        encrypted = storageStats.internalEncrypted,
                        plain = storageStats.internalPlain,
                        modifier = Modifier.weight(1f)
                    )
                    
                    if (storageStats.hasExternalStorage) {
                        // Vertical Divider
                        Box(Modifier.fillMaxHeight().width(1.dp).background(Border))
                        
                        // External Storage Pane
                        StoragePane(
                            label = "External",
                            encrypted = storageStats.externalEncrypted,
                            plain = storageStats.externalPlain,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                GradientDivider(Modifier.padding(horizontal = 14.dp))
                PremiumToggle(
                    label       = "Music Backup",
                    description = "Also scan and back up audio files (MP3, M4A, WAV, FLAC…) alongside photos and videos.",
                    checked     = includeMusicBackup,
                    onChecked   = { includeMusicBackup = it; viewModel.setIncludeMusicBackup(it) }
                )

                if (autoSync) {
                    GradientDivider(Modifier.padding(horizontal = 14.dp))
                    // Interval selector
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        FieldLabel("Sync Interval")
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            intervalOptions.forEach { h ->
                                val selected = intervalHours == h
                                FilterChip(
                                    selected = selected,
                                    onClick  = { intervalHours = h; settings.syncIntervalHours = h; viewModel.schedulePeriodicSync() },
                                    modifier = Modifier.weight(1f),
                                    label    = { Text("${h}h", fontSize = 12.sp, maxLines = 1, softWrap = false, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal) },
                                    colors   = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = Primary,
                                        selectedLabelColor     = MaterialTheme.colorScheme.onPrimary,
                                        containerColor         = SurfaceAlt,
                                        labelColor             = TextSecondary
                                    ),
                                    border = FilterChipDefaults.filterChipBorder(
                                        enabled = true,
                                        selected = selected,
                                        selectedBorderColor = Primary,
                                        borderColor = Border
                                    ),
                                    shape = RoundedCornerShape(14.dp)
                                )
                            }
                        }
                    }
                }

                GradientDivider(Modifier.padding(horizontal = 14.dp))
                PremiumToggle(
                    label       = "Quiet-Hours Backup Window",
                    description = "Only run the scheduled backup between these hours (e.g. overnight). Manual \"Start Sync\" always runs right away.",
                    checked     = quietHoursEnabled,
                    onChecked   = {
                        quietHoursEnabled = it; settings.quietHoursEnabled = it
                        viewModel.schedulePeriodicSync()
                    }
                )
                if (quietHoursEnabled) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                FieldLabel("Starts At")
                                HourStepper(
                                    hour = quietStart,
                                    onChange = { quietStart = it; settings.quietHoursStart = it; viewModel.schedulePeriodicSync() }
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                FieldLabel("Ends At")
                                HourStepper(
                                    hour = quietEnd,
                                    onChange = { quietEnd = it; settings.quietHoursEnd = it; viewModel.schedulePeriodicSync() }
                                )
                            }
                        }
                        Text(
                            "Scheduled backups will only run between ${formatHour(quietStart)} and ${formatHour(quietEnd)}.",
                            color = TextMuted, fontSize = 11.sp
                        )
                    }
                }
            }
        }

        // ── Encryption key (C2) ────────────────────────────────
        EncryptionKeySection(viewModel)

        // ── Battery ────────────────────────────────────────────
        SettingsSection(label = "BATTERY", icon = Icons.Default.BatteryFull) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Disable battery optimisation so the backup engine can run reliably in the background.",
                    color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp
                )
                Button(
                    onClick = {
                        val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}"))
                        context.startActivity(i)
                        isOptimized = !powerManager.isIgnoringBatteryOptimizations(context.packageName)
                    },
                    shape  = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isOptimized) Warning else SuccessDim,
                        contentColor   = if (isOptimized) Color.Black else Success
                    ),
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    enabled  = isOptimized,
                    elevation = ButtonDefaults.buttonElevation(0.dp)
                ) {
                    Icon(
                        if (isOptimized) Icons.Default.BatteryAlert else Icons.Default.BatteryFull,
                        null, modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (isOptimized) "Disable Battery Optimisation" else "Optimisation Already Disabled",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        maxLines = 1,
                        softWrap = false,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
        }

        // ── Auto DB backup ─────────────────────────────────────
        SettingsSection(label = "DATABASE BACKUP", icon = Icons.Default.Storage) {
            Column(Modifier.padding(horizontal = 4.dp)) {
                PremiumToggle(
                    label       = "Auto DB Backup",
                    description = "Periodically push an encrypted copy of your history to Telegram.",
                    checked     = dbBackup,
                    onChecked   = { dbBackup = it; settings.dbBackupEnabled = it; viewModel.scheduleDbBackup() }
                )
                if (dbBackup) {
                    GradientDivider(Modifier.padding(horizontal = 14.dp))
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        FieldLabel("Backup Interval")
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(6, 12, 24, 48).forEach { h ->
                                val selected = dbInterval == h
                                FilterChip(
                                    selected = selected,
                                    onClick  = { dbInterval = h; settings.dbBackupIntervalHours = h; viewModel.scheduleDbBackup() },
                                    modifier = Modifier.weight(1f),
                                    label    = { Text("${h}h", fontSize = 12.sp, maxLines = 1, softWrap = false, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal) },
                                    colors   = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = Primary,
                                        selectedLabelColor     = MaterialTheme.colorScheme.onPrimary,
                                        containerColor         = SurfaceAlt,
                                        labelColor             = TextSecondary
                                    ),
                                    border = FilterChipDefaults.filterChipBorder(
                                        enabled = true,
                                        selected = selected,
                                        selectedBorderColor = Primary,
                                        borderColor = Border
                                    ),
                                    shape = RoundedCornerShape(14.dp)
                                )
                            }
                        }
                    }
                }
                // Snapshots are never auto-deleted (owner rule): old DB
                // backup files stay in the group until the user removes
                // them manually in Telegram. The pinned index always
                // points at each device's latest one.
                GradientDivider(Modifier.padding(horizontal = 14.dp))
                Text(
                    "Old backup files are never deleted automatically. The pinned " +
                        "index message in your group always points to each device's " +
                        "latest backup; delete old backup files manually in Telegram " +
                        "if the group fills up.",
                    color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }
        }

        // ── Migrate to a new bot (after the old one is revoked/lost) ────
        MigrationSection(viewModel)

        // ── Local backup / export ──────────────────────────────
        SettingsSection(label = "LOCAL BACKUP", icon = Icons.Default.SaveAlt) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {

                val exportLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("application/json")
                ) { uri ->
                    uri?.let {
                        viewModel.exportBackupToUri(it) { ok ->
                            Toast.makeText(
                                context,
                                if (ok) "Backup exported." else "Export failed.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
                val importLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.GetContent()
                ) { uri ->
                    uri?.let {
                        // Fully validated first; nothing applies until the
                        // confirmation dialog at the top of this screen.
                        viewModel.previewImportFromUri(it) { preview ->
                            importPreview = preview
                        }
                    }
                }

                Text(
                    "Warning: the exported file is NOT encrypted. It contains your bot token, chat ID and file encryption key in plain text. Store it somewhere safe and never share it.",
                    color = Destructive, fontSize = 12.sp, lineHeight = 17.sp
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick  = { exportLauncher.launch("TGxBackup_${System.currentTimeMillis()}.json") },
                        shape    = RoundedCornerShape(18.dp),
                        border   = androidx.compose.foundation.BorderStroke(1.dp, Border),
                        colors   = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary),
                        modifier = Modifier.weight(1f).height(46.dp)
                    ) {
                        Icon(Icons.Default.Upload, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Export", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    }
                    OutlinedButton(
                        onClick  = { importLauncher.launch("application/json") },
                        shape    = RoundedCornerShape(18.dp),
                        border   = androidx.compose.foundation.BorderStroke(1.dp, Border),
                        colors   = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary),
                        modifier = Modifier.weight(1f).height(46.dp)
                    ) {
                        Icon(Icons.Default.Download, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    }
                }
            }
        }

        // ── How to set up ──────────────────────────────────────
        SettingsSection(label = "HOW TO SET UP", icon = Icons.Default.HelpOutline) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                SetupStep(
                    number = "1",
                    title  = "Create a Telegram Bot",
                    desc   = "Open @BotFather, send /newbot and follow the steps. Copy the API token."
                )
                GradientDivider()
                SetupStep(
                    number = "2",
                    title  = "Create a Forum Group",
                    desc   = "Create a Telegram group, enable Topics in group settings, and add your bot as admin with Post Messages, Manage Topics, Pin Messages and Delete Messages permissions. Pin Messages is required so the backup index can be pinned for restore."
                )
                GradientDivider()
                SetupStep(
                    number = "3",
                    title  = "Get the Chat ID",
                    desc   = "Forward any group message to @GetIDsBot to retrieve the chat ID (starts with -100…)."
                )
                GradientDivider()
                SetupStep(
                    number = "4",
                    title  = "Paste & Test",
                    desc   = "Enter your bot token and chat ID above, then tap Test & Save. If you use encryption, also copy your encryption key from Settings and store it somewhere safe."
                )
            }
        }

        // ── About ──────────────────────────────────────────────
        SettingsSection(label = "ABOUT", icon = Icons.Default.Info) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text("Version", color = TextSecondary, fontSize = 14.sp)
                    // FIX: this used to be a hardcoded "3.0.0" string that never
                    // matched the actual installed app version (e.g. it still
                    // said 3.0.0 after the app was built/installed as 3.1.0).
                    // Reading it from PackageManager keeps it truthful without
                    // needing to remember to bump a second copy of the version
                    // number by hand on every release.
                    val appVersion = remember {
                        try {
                            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "—"
                        } catch (e: Exception) { "—" }
                    }
                    StatusBadge(appVersion, Primary)
                }
                GradientDivider()
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !isCheckingUpdate) {
                        viewModel.checkForUpdateManually()
                    }
                ) {
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(50)).background(PrimaryDim), contentAlignment = Alignment.Center) {
                        if (isCheckingUpdate) {
                            CircularProgressIndicator(Modifier.size(18.dp), color = Primary, strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.SystemUpdate, null, tint = Primary, modifier = Modifier.size(19.dp))
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("App Updates", color = TextSecondary, fontSize = 12.sp)
                        Text(
                            if (isCheckingUpdate) "Checking GitHub…" else "Check for updates",
                            color = Primary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                    Icon(Icons.Default.ChevronRight, null, tint = TextMuted, modifier = Modifier.size(18.dp))
                }
                GradientDivider()
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/paradoxical_store")))
                    }
                ) {
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(50)).background(PrimaryDim), contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_telegram), null, tint = Primary, modifier = Modifier.size(19.dp)) }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Telegram Channel", color = TextSecondary, fontSize = 12.sp)
                        Text("@paradoxical_store", color = Primary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textDecoration = TextDecoration.Underline)
                    }
                    Icon(Icons.Default.OpenInNew, null, tint = TextMuted, modifier = Modifier.size(16.dp))
                }
                GradientDivider()
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/paradox1905006/TG-media-Backup-.git")))
                    }
                ) {
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(50)).background(SurfaceAlt), contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_github), null, tint = TextPrimary, modifier = Modifier.size(19.dp)) }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Source Code", color = TextSecondary, fontSize = 12.sp)
                        Text("GitHub Repository", color = Primary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textDecoration = TextDecoration.Underline)
                    }
                    Icon(Icons.Default.OpenInNew, null, tint = TextMuted, modifier = Modifier.size(16.dp))
                }
            }
        }

        // ── Danger zone ────────────────────────────────────────
        var showResetDialog by remember { mutableStateOf(false) }
        if (showResetDialog) {
            AlertDialog(
                onDismissRequest = { showResetDialog = false },
                title = { Text("Reset Database?", fontWeight = FontWeight.Bold, color = TextPrimary) },
                text  = { Text("This permanently removes all upload history from your device. This cannot be undone.", color = TextSecondary, lineHeight = 20.sp) },
                confirmButton = {
                    Button(
                        onClick = { viewModel.resetDatabase(); showResetDialog = false },
                        colors  = ButtonDefaults.buttonColors(containerColor = Destructive),
                        shape   = RoundedCornerShape(16.dp)
                    ) { Text("Reset", fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(onClick = { showResetDialog = false }) { Text("Cancel", color = TextSecondary) }
                },
                containerColor = SurfaceElevated,
                shape = RoundedCornerShape(28.dp)
            )
        }

        OutlinedButton(
            onClick  = { showResetDialog = true },
            shape    = RoundedCornerShape(20.dp),
            border   = androidx.compose.foundation.BorderStroke(1.dp, Destructive.copy(alpha = 0.4f)),
            colors   = ButtonDefaults.outlinedButtonColors(contentColor = Destructive),
            modifier = Modifier.fillMaxWidth().height(48.dp)
        ) {
            Icon(Icons.Default.DeleteForever, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Reset Upload Database", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
        }

        Spacer(Modifier.height(16.dp))
    }
}

// ── Migrate to a new bot ─────────────────────────────────────────────────
// Shown when the old bot token gets revoked/lost. Recovers everything from
// the group's pinned backup index (or a manually imported copy) and re-links
// every file to a new bot — no old bot token needed. See MigrationWorker.

@Composable
private fun MigrationSection(viewModel: MainViewModel) {
    val context = LocalContext.current
    val settings = viewModel.settings
    val migrationState by viewModel.migrationState.collectAsStateWithLifecycle()

    var expanded      by remember { mutableStateOf(false) }
    var newBotToken   by remember { mutableStateOf("") }
    var migrateChatId by remember { mutableStateOf(settings.chatId) }
    var showNewToken  by remember { mutableStateOf(false) }
    var manualFilePath by remember { mutableStateOf<String?>(null) }
    var manualFileName by remember { mutableStateOf<String?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            viewModel.importManualBackupFileAsync(uri) { path ->
                if (path != null) {
                    manualFilePath = path
                    manualFileName = uri.lastPathSegment ?: "backup.json"
                }
            }
        }
    }

    // The temp import copy is deleted by the ViewModel when migration ends;
    // forget it here too so it cannot be reused by accident.
    LaunchedEffect(migrationState) {
        if (migrationState?.running == false) {
            manualFilePath = null
            manualFileName = null
        }
    }

    val isRunning = migrationState?.running == true

    SettingsSection(label = "MIGRATE TO NEW BOT", icon = Icons.Default.SwapHoriz) {
        Column(Modifier.padding(horizontal = 4.dp)) {
            PremiumToggle(
                label       = "Old Bot Revoked or Lost?",
                description = "Recover your full backup history under a brand-new bot — no old bot token needed.",
                checked     = expanded,
                onChecked   = { expanded = it }
            )
            if (expanded) {
                GradientDivider(Modifier.padding(horizontal = 14.dp))
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(
                        "Add the new bot as admin (Post Messages, Manage Topics, Pin Messages and Delete Messages) to the SAME group, then enter its token below. " +
                            "The app will find your DB backup through the pinned index in the group, re-link every file to the new bot, and push a fresh backup — the old bot's token is never needed. Old backups are never deleted.",
                        fontSize   = 12.sp,
                        lineHeight = 17.sp,
                        color      = TextSecondary
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FieldLabel("New Bot Token")
                        OutlinedTextField(
                            value              = newBotToken,
                            onValueChange      = { newBotToken = it },
                            modifier           = Modifier.fillMaxWidth(),
                            placeholder        = { Text("1234567890:ABCDef…", color = TextMuted, fontSize = 13.sp) },
                            visualTransformation = if (showNewToken) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon       = {
                                TextButton(onClick = { showNewToken = !showNewToken }) {
                                    Text(if (showNewToken) "Hide" else "Show", color = Primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            },
                            keyboardOptions    = KeyboardOptions(keyboardType = KeyboardType.Password),
                            singleLine         = true,
                            enabled            = !isRunning,
                            colors             = credentialFieldColors(),
                            shape              = RoundedCornerShape(16.dp)
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FieldLabel("Group / Channel Chat ID (same old group)")
                        OutlinedTextField(
                            value           = migrateChatId,
                            onValueChange   = { migrateChatId = it },
                            modifier        = Modifier.fillMaxWidth(),
                            placeholder     = { Text("-1001234567890", color = TextMuted, fontSize = 13.sp) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                            singleLine      = true,
                            enabled         = !isRunning,
                            colors          = credentialFieldColors(),
                            shape           = RoundedCornerShape(16.dp)
                        )
                    }

                    GradientDivider(Modifier)

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FieldLabel("Can't find the old backup automatically? Import it manually")
                        OutlinedButton(
                            onClick  = { filePicker.launch("application/json") },
                            enabled  = !isRunning,
                            modifier = Modifier.fillMaxWidth(),
                            shape    = RoundedCornerShape(16.dp),
                            colors   = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary),
                            border   = androidx.compose.foundation.BorderStroke(1.dp, Border)
                        ) {
                            Icon(Icons.Default.UploadFile, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(manualFileName ?: "Choose backup .json file", fontSize = 13.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    }

                    migrationState?.let { state ->
                        if (!state.running) {
                            val message = state.error
                                ?: "Migration complete — ${state.migrated} file(s) migrated, ${state.skipped} skipped."
                            val isError = state.error != null
                            Box(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                    .background(if (isError) DestructiveDim else SuccessDim)
                            ) {
                                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Icon(
                                        if (isError) Icons.Default.Error else Icons.Default.CheckCircle,
                                        null,
                                        tint = if (isError) Destructive else Success,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(message, color = if (isError) Destructive else Success, fontSize = 13.sp, lineHeight = 18.sp)
                                }
                            }
                        }
                    }

                    Button(
                        onClick  = { viewModel.startMigration(newBotToken.trim(), migrateChatId.trim(), manualFilePath) },
                        enabled  = !isRunning && newBotToken.isNotBlank() && migrateChatId.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape    = RoundedCornerShape(18.dp),
                        colors   = ButtonDefaults.buttonColors(
                            containerColor          = Primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            disabledContainerColor  = SurfaceElevated,
                            disabledContentColor    = TextMuted
                        ),
                        elevation = ButtonDefaults.buttonElevation(0.dp)
                    ) {
                        if (isRunning) {
                            CircularProgressIndicator(Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text("Migrating…", fontWeight = FontWeight.Bold)
                        } else {
                            Icon(Icons.Default.SwapHoriz, null, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Start Migration", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

// ── Encryption key (C2) ─────────────────────────────────────────────────────
// The key is the only way to decrypt encrypted backups on another phone.
// Masked by default; reveal needs confirmation; importing a key needs an
// overwrite warning because the current key stops working for new uploads.

@Composable
private fun EncryptionKeySection(viewModel: MainViewModel) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val settingsVersion by viewModel.settingsVersion.collectAsStateWithLifecycle()

    var currentKey by remember { mutableStateOf(viewModel.currentEncryptionKey()) }
    var revealed by remember { mutableStateOf(false) }
    var showRevealConfirm by remember { mutableStateOf(false) }
    var importInput by remember { mutableStateOf("") }
    var showImportConfirm by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(settingsVersion) {
        currentKey = viewModel.currentEncryptionKey()
        revealed = false
    }

    if (showRevealConfirm) {
        AlertDialog(
            onDismissRequest = { showRevealConfirm = false },
            title = { Text("Show encryption key?", fontWeight = FontWeight.Bold, color = TextPrimary) },
            text = {
                Text(
                    "Anyone who sees this key can decrypt your encrypted backups. " +
                        "Make sure nobody is watching or recording your screen.",
                    color = TextSecondary, lineHeight = 19.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = { showRevealConfirm = false; revealed = true },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    shape = RoundedCornerShape(16.dp)
                ) { Text("Show Key", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showRevealConfirm = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            },
            containerColor = SurfaceElevated,
            shape = RoundedCornerShape(28.dp)
        )
    }

    if (showImportConfirm) {
        AlertDialog(
            onDismissRequest = { showImportConfirm = false },
            title = { Text("Replace encryption key?", fontWeight = FontWeight.Bold, color = TextPrimary) },
            text = {
                Text(
                    "Files encrypted with the current key will NOT decrypt with the new key. " +
                        "Only do this when entering the key from your old device, and keep a copy " +
                        "of the current key first if this phone has encrypted backups of its own.",
                    color = TextSecondary, lineHeight = 19.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showImportConfirm = false
                        val error = viewModel.importEncryptionKey(importInput)
                        importError = error
                        if (error == null) {
                            importInput = ""
                            revealed = false
                            Toast.makeText(context, "Encryption key saved.", Toast.LENGTH_SHORT).show()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Destructive),
                    shape = RoundedCornerShape(16.dp)
                ) { Text("Replace Key", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showImportConfirm = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            },
            containerColor = SurfaceElevated,
            shape = RoundedCornerShape(28.dp)
        )
    }

    SettingsSection(label = "ENCRYPTION KEY", icon = Icons.Default.VpnKey) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "This key decrypts your encrypted backups. If you lose this phone, " +
                    "you must enter the same key on the new phone or those files are gone forever. " +
                    "Store a copy somewhere safe, never share it.",
                color = Destructive, fontSize = 12.sp, lineHeight = 17.sp
            )

            FieldLabel("Current key")
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(SurfaceAlt)
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Text(
                    if (revealed) currentKey
                    else "•••• •••• •••• •••• " + currentKey.takeLast(4),
                    color = TextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = { if (revealed) revealed = false else showRevealConfirm = true },
                    shape = RoundedCornerShape(18.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Border),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary),
                    modifier = Modifier.weight(1f).height(46.dp)
                ) {
                    Icon(
                        if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        null, modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (revealed) "Hide" else "Reveal", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(currentKey))
                        Toast.makeText(
                            context,
                            "Key copied. Paste it somewhere safe, then clear your clipboard.",
                            Toast.LENGTH_LONG
                        ).show()
                    },
                    shape = RoundedCornerShape(18.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Border),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary),
                    modifier = Modifier.weight(1f).height(46.dp)
                ) {
                    Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Copy Key", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            }

            GradientDivider()

            FieldLabel("Enter key from old device")
            OutlinedTextField(
                value = importInput,
                onValueChange = { importInput = it; importError = null },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Paste the full key", color = TextMuted, fontSize = 13.sp) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true,
                isError = importError != null,
                colors = credentialFieldColors(),
                shape = RoundedCornerShape(16.dp)
            )
            importError?.let { error ->
                Text(error, color = Destructive, fontSize = 12.sp, lineHeight = 17.sp)
            }
            Button(
                onClick = {
                    val candidate = importInput.trim()
                    importError = when {
                        candidate.length < 32 ->
                            "Key is too short. Paste the full key from your old device (at least 32 characters)."
                        candidate.any { it.isWhitespace() } ->
                            "Key must not contain spaces. Paste it exactly as shown on your old device."
                        candidate == currentKey -> "That is already the current key."
                        else -> null
                    }
                    if (importError == null) showImportConfirm = true
                },
                enabled = importInput.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    disabledContainerColor = SurfaceElevated,
                    disabledContentColor = TextMuted
                ),
                elevation = ButtonDefaults.buttonElevation(0.dp)
            ) {
                Icon(Icons.Default.Key, null, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(8.dp))
                Text("Save Entered Key", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
        }
    }
}

// ── Settings section card ───────────────────────────────────────────────────

@Composable
private fun SettingsSection(
    label: String,
    icon: ImageVector,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(icon, null, tint = Primary, modifier = Modifier.size(18.dp))
            Text(
                label.lowercase().split(" ").joinToString(" ") { it.replaceFirstChar(Char::uppercase) },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = Primary
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer)
        ) {
            content()
        }
    }
}

// ── Toggle row ──────────────────────────────────────────────────────────────

@Composable
private fun PremiumToggle(
    label: String,
    description: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(description, color = TextMuted, fontSize = 12.sp, lineHeight = 17.sp)
        }
        Switch(
            checked         = checked,
            onCheckedChange = onChecked
        )
    }
}

// ── Setup step ─────────────────────────────────────────────────────────────

@Composable
private fun SetupStep(number: String, title: String, desc: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(
            Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(PrimaryDim),
            contentAlignment = Alignment.Center
        ) {
            Text(number, color = Primary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(desc, color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp)
        }
    }
}

// ── Private helpers ────────────────────────────────────────────────────────

@Composable
private fun StoragePane(label: String, encrypted: Int, plain: Int, modifier: Modifier) {
    Column(
        modifier = modifier
            .background(SurfaceAlt)
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(label.uppercase(), fontSize = 9.sp, fontWeight = FontWeight.SemiBold, color = TextMuted)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(encrypted.toString(), color = Success, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("Encrypted", color = TextMuted, fontSize = 8.sp)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(plain.toString(), color = Warning, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("Plain", color = TextMuted, fontSize = 8.sp)
            }
        }
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary, letterSpacing = 0.3.sp)
}

@Composable
private fun credentialFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor      = Primary,
    unfocusedBorderColor    = Border,
    focusedTextColor        = TextPrimary,
    unfocusedTextColor      = TextPrimary,
    cursorColor             = Primary,
    focusedContainerColor   = SurfaceAlt,
    unfocusedContainerColor = SurfaceAlt,
    focusedLabelColor       = Primary
)

// ── Cloud restore dialog (also used from SettingsScreen) ──────────────────

@Composable
fun CloudRestoreDialog(
    folderCounts: Map<String, Int>,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val folders         = remember(folderCounts) { folderCounts.keys.sorted() }
    val selectedFolders = remember { mutableStateOf(folders.toSet()) }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.82f)
                .clip(RoundedCornerShape(26.dp))
                .background(SurfaceElevated)
        ) {
            Column(Modifier.fillMaxSize()) {
                // Header
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(PrimaryDim, Color.Transparent)))
                        .padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Select Folders to Restore", fontWeight = FontWeight.SemiBold, fontSize = 18.sp, color = TextPrimary)
                    Text("${folders.size} folders found in cloud backup", fontSize = 12.sp, color = TextSecondary)
                }
                GradientDivider()

                // Select all
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            selectedFolders.value = if (selectedFolders.value.size == folders.size) emptySet() else folders.toSet()
                        }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(
                            if (selectedFolders.value.size == folders.size) Icons.Default.CheckBox else Icons.Default.CheckBoxOutlineBlank,
                            null, tint = if (selectedFolders.value.size == folders.size) Primary else TextMuted,
                            modifier = Modifier.size(20.dp)
                        )
                        Text("Select All", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    }
                    Text("${selectedFolders.value.size}/${folders.size}", color = TextMuted, fontSize = 12.sp)
                }
                GradientDivider()

                // Folder list
                LazyColumn(
                    Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 6.dp)
                ) {
                    items(folders) { folder ->
                        val selected  = folder in selectedFolders.value
                        val count     = folderCounts[folder] ?: 0
                        val name      = folder.ifBlank { "Uncategorised" }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedFolders.value = if (selected) selectedFolders.value - folder else selectedFolders.value + folder
                                }
                                .background(if (selected) PrimaryDim else Color.Transparent)
                                .padding(horizontal = 20.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(if (selected) Icons.Default.CheckBox else Icons.Default.CheckBoxOutlineBlank,
                                null, tint = if (selected) Primary else TextMuted, modifier = Modifier.size(20.dp))
                            Icon(Icons.Default.Folder, null, tint = if (selected) Primary else TextMuted, modifier = Modifier.size(20.dp))
                            Column(Modifier.weight(1f)) {
                                Text(name, color = TextPrimary, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, fontSize = 14.sp, maxLines = 1)
                                Text("$count files", color = TextMuted, fontSize = 11.sp)
                            }
                        }
                    }
                }

                GradientDivider()
                Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = onDismiss, shape = RoundedCornerShape(18.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Border),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary),
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) { Text("Cancel", fontWeight = FontWeight.SemiBold) }

                    Button(
                        onClick = { onConfirm(selectedFolders.value) },
                        enabled = selectedFolders.value.isNotEmpty(),
                        shape   = RoundedCornerShape(18.dp),
                        colors  = ButtonDefaults.buttonColors(
                            containerColor = Primary, contentColor = MaterialTheme.colorScheme.onPrimary,
                            disabledContainerColor = SurfaceAlt, disabledContentColor = TextMuted
                        ),
                        modifier = Modifier.weight(2f).height(48.dp),
                        elevation = ButtonDefaults.buttonElevation(0.dp)
                    ) {
                        Icon(Icons.Default.CloudDownload, null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(8.dp))
                        val total = selectedFolders.value.sumOf { folderCounts[it] ?: 0 }
                        Text("Download · $total files", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

// ── Quiet-hours hour stepper ─────────────────────────────────────────────

private fun formatHour(hour: Int): String {
    val h = hour % 24
    val period = if (h < 12) "AM" else "PM"
    val display = when {
        h == 0 -> 12
        h > 12 -> h - 12
        else -> h
    }
    return "$display:00 $period"
}

@Composable
private fun HourStepper(hour: Int, onChange: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(SurfaceAlt)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        IconButton(onClick = { onChange((hour + 23) % 24) }, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.Remove, null, tint = Primary, modifier = Modifier.size(16.dp))
        }
        Text(
            formatHour(hour),
            color = TextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp
        )
        IconButton(onClick = { onChange((hour + 1) % 24) }, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.Add, null, tint = Primary, modifier = Modifier.size(16.dp))
        }
    }
}


@Composable
private fun ColorStyleOption(
    label: String,
    swatch: Color,
    accent: Color,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(22.dp))
            .background(if (selected) PrimaryDim else SurfaceAlt)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) Primary else Border,
                shape = RoundedCornerShape(22.dp)
            )
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(38.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(swatch),
            contentAlignment = Alignment.BottomStart
        ) {
            Box(
                Modifier
                    .padding(7.dp)
                    .size(14.dp)
                    .clip(RoundedCornerShape(50))
                    .background(accent)
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            // Always reserve the check-icon slot so selecting a card does
            // not re-wrap its label and change the row height.
            Box(Modifier.size(15.dp), contentAlignment = Alignment.Center) {
                if (selected) {
                    Icon(Icons.Default.CheckCircle, null, tint = Primary, modifier = Modifier.size(15.dp))
                }
            }
            Text(
                label,
                color = TextPrimary,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                fontSize = 11.sp,
                lineHeight = 13.sp,
                minLines = 2,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
    }
}
