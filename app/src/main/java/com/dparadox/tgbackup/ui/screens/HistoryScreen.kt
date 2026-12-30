package com.dparadox.tgbackup.ui.screens

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dparadox.tgbackup.data.UploadedFile
import com.dparadox.tgbackup.ui.MainViewModel
import com.dparadox.tgbackup.ui.components.*
import com.dparadox.tgbackup.ui.theme.*
import java.text.SimpleDateFormat
import java.util.*

@Composable
fun HistoryScreen(viewModel: MainViewModel) {
    val history by viewModel.uploadHistory.collectAsStateWithLifecycle()
    val stats   by viewModel.stats.collectAsStateWithLifecycle()
    var pendingReupload by remember { mutableStateOf<UploadedFile?>(null) }

    // Legacy 20-50 MB non-split uploads exceed the Bot API download
    // ceiling: backed up, but the app cannot restore them (C1).
    val needsReuploadCount = remember(history) { history.count { it.needsReupload() } }

    pendingReupload?.let { record ->
        AlertDialog(
            onDismissRequest = { pendingReupload = null },
            title = { Text("Re-backup this file?", fontWeight = FontWeight.Bold, color = TextPrimary) },
            text = {
                Text(
                    "\"${record.fileName}\" was uploaded as one large file, so Telegram will not " +
                        "let the app download it back. Marking it for re-backup makes the next sync " +
                        "upload the copy still on this phone again in restorable parts " +
                        "(keep Split-Upload on in Settings). The old copy stays in the Telegram group.",
                    color = TextSecondary, lineHeight = 19.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingReupload = null
                        viewModel.markForReupload(record)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    shape = RoundedCornerShape(16.dp)
                ) { Text("Re-backup", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { pendingReupload = null }) {
                    Text("Cancel", color = TextSecondary)
                }
            },
            containerColor = SurfaceElevated,
            shape = RoundedCornerShape(28.dp)
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(Background),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // ── Header ───────────────────────────────────────────────
        item {
            Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                // Title row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Upload History",
                            style = MaterialTheme.typography.headlineMedium,
                            color = TextPrimary
                        )
                        Text(
                            "${history.size} total records",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted
                        )
                    }

                    if (stats.failed > 0) {
                        FilledTonalButton(
                            onClick = { viewModel.retryFailedUploads() },
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = DestructiveDim,
                                contentColor   = Destructive
                            ),
                            shape = RoundedCornerShape(16.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Default.Refresh, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "Retry ${stats.failed}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // Stats row
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    HistoryStatCard(
                        value = stats.uploaded.toString(),
                        label = "Backed Up",
                        color = Success,
                        modifier = Modifier.weight(1f)
                    )
                    HistoryStatCard(
                        value = stats.failed.toString(),
                        label = "Failed",
                        color = Destructive,
                        modifier = Modifier.weight(1f)
                    )
                    HistoryStatCard(
                        value = stats.tooLarge.toString(),
                        label = "Skipped",
                        color = Warning,
                        modifier = Modifier.weight(1f)
                    )
                }

                if (history.isNotEmpty()) {
                    SectionLabel("LAST 14 DAYS")
                    ActivityTimeline(history)
                }

                if (needsReuploadCount > 0) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(WarningDim)
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            Icons.Default.Warning, null, tint = Warning,
                            modifier = Modifier.size(18.dp).padding(top = 1.dp)
                        )
                        Text(
                            "$needsReuploadCount file(s) below were uploaded as single large files " +
                                "and cannot be restored in the app. Use Re-backup on each one while " +
                                "the original is still on this phone.",
                            color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp
                        )
                    }
                }

                SectionLabel("RECENT UPLOADS")
            }
        }

        // ── Empty state ───────────────────────────────────────────
        if (history.isEmpty()) {
            item {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 60.dp),
                    contentAlignment = Alignment.Center
                ) {
                    EmptyState(
                        icon = Icons.Default.CloudUpload,
                        title    = "No uploads yet",
                        subtitle = "Once your first sync runs, all uploaded files will appear here."
                    )
                }
            }
        }

        // ── List items ────────────────────────────────────────────
        itemsIndexed(
            history,
            key = { _, it -> it.hash },
            contentType = { _, _ -> "history_item" } // lets LazyColumn reuse composition slots while scrolling
        ) { _, record ->
            HistoryItem(record, onReupload = { pendingReupload = record })
        }
    }
}

// ── Activity timeline (last 14 days) ────────────────────────────────────────

@Composable
private fun ActivityTimeline(history: List<UploadedFile>) {
    val dayFormat = remember { SimpleDateFormat("d", Locale.getDefault()) }
    val cal = remember { Calendar.getInstance() }

    // Build 14 day buckets ending today, counting only successful uploads.
    val buckets = remember(history) {
        val dayKeyFormat = SimpleDateFormat("yyyyMMdd", Locale.getDefault())
        val counts = history
            .filter { it.status == "success" }
            .groupingBy { dayKeyFormat.format(Date(it.uploadDate)) }
            .eachCount()

        val today = Calendar.getInstance()
        (13 downTo 0).map { offset ->
            val c = today.clone() as Calendar
            c.add(Calendar.DAY_OF_YEAR, -offset)
            val key = dayKeyFormat.format(c.time)
            key to (counts[key] ?: 0)
        }
    }

    val maxCount = (buckets.maxOfOrNull { it.second } ?: 0).coerceAtLeast(1)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(Surface)
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(72.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            buckets.forEach { (key, count) ->
                val barHeightFraction = count / maxCount.toFloat()
                val dayOfMonth = remember(key) {
                    try {
                        val d = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).parse(key)
                        if (d != null) dayFormat.format(d) else ""
                    } catch (e: Exception) { "" }
                }
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Bottom
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.6f)
                            .weight(1f),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .fillMaxHeight(if (count > 0) barHeightFraction.coerceAtLeast(0.06f) else 0.02f)
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (count > 0) Primary else BorderSubtle)
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(dayOfMonth, fontSize = 8.sp, color = TextMuted)
                }
            }
        }
    }
}

// ── Stat card ──────────────────────────────────────────────────────────────

@Composable
private fun HistoryStatCard(value: String, label: String, color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(28.dp))
            .background(color.copy(alpha = 0.10f))
            .padding(vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                value,
                fontWeight = FontWeight.SemiBold,
                fontSize   = 22.sp,
                color      = color,
                maxLines = 1,
                softWrap = false,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 6.dp)
            )
            Text(
                label,
                fontSize   = 10.sp,
                fontWeight = FontWeight.Medium,
                color      = color.copy(alpha = 0.7f),
                maxLines = 1,
                softWrap = false,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 6.dp)
            )
        }
    }
}

// ── History item ───────────────────────────────────────────────────────────

private fun UploadedFile.needsReupload(): Boolean =
    status == "success" && !isSplit &&
        fileSize > MainViewModel.RESTORE_DOWNLOAD_LIMIT_BYTES

@Composable
private fun HistoryItem(record: UploadedFile, onReupload: () -> Unit = {}) {
    val (statusIcon, statusLabel, statusColor) = remember(record.status) {
        when (record.status) {
            "success"   -> Triple(Icons.Default.CheckCircle, "Uploaded",  Success)
            "too_large" -> Triple(Icons.Default.Warning,     "Skipped",   Warning)
            else        -> Triple(Icons.Default.Error,        "Failed",   Destructive)
        }
    }

    val dateStr = remember(record.uploadDate) {
        SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()).format(Date(record.uploadDate))
    }

    val mediaIcon = remember(record.mimeType) {
        when {
            record.mimeType.startsWith("video/") -> Icons.Default.Videocam
            record.mimeType.startsWith("image/") -> Icons.Default.Photo
            else                                 -> Icons.Default.InsertDriveFile
        }
    }

    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                Modifier.size(44.dp).clip(CircleShape).background(cs.secondaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(mediaIcon, null, tint = cs.onSecondaryContainer, modifier = Modifier.size(22.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    record.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                Text(
                    if (record.fileSize > 0) "$dateStr · ${formatBytes(record.fileSize)}" else dateStr,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
            }
            // Status badge
            StatusBadge(statusLabel, statusColor)
        }
        if (record.needsReupload()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 62.dp, end = 4.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Default.Warning, null, tint = Warning, modifier = Modifier.size(16.dp))
                Text(
                    "Needs re-upload to restore",
                    color = Warning, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f), maxLines = 2
                )
                FilledTonalButton(
                    onClick = onReupload,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WarningDim,
                        contentColor = Warning
                    ),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Default.CloudUpload, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Re-backup", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
            }
        }
        HorizontalDivider(Modifier.padding(start = 62.dp), color = cs.outlineVariant.copy(alpha = 0.5f))
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_048_576 -> "${"%.1f".format(bytes / 1_048_576.0)} MB"
    bytes >= 1_024     -> "${bytes / 1_024} KB"
    else               -> "$bytes B"
}
