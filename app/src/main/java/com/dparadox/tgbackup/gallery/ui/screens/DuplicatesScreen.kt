package com.dparadox.tgbackup.gallery.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.dparadox.tgbackup.gallery.duplicates.DuplicateGroup
import com.dparadox.tgbackup.gallery.duplicates.DuplicatesViewModel
import com.dparadox.tgbackup.ui.components.EmptyState
import com.dparadox.tgbackup.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DuplicatesScreen(
    onBack: () -> Unit,
    viewModel: DuplicatesViewModel = viewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val pendingDeleteIntent by viewModel.pendingDeleteIntent.collectAsStateWithLifecycle()
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }

    // Groups where every copy is selected: deleting would leave no copy
    // of that file on the device at all.
    val allCopiesSelectedGroups = state.groups.count { group ->
        group.items.isNotEmpty() && group.items.all { it.uri in state.selected }
    }

    val deleteLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            viewModel.onDeleteConfirmed()
        }
        viewModel.consumeDeleteIntent()
    }

    LaunchedEffect(pendingDeleteIntent) {
        pendingDeleteIntent?.let { deleteLauncher.launch(IntentSenderRequest.Builder(it).build()) }
    }

    LaunchedEffect(Unit) {
        if (!state.hasScanned && !state.isScanning) viewModel.scan()
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = SurfaceElevated,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            title = { Text("Delete ${state.selected.size} duplicate file(s)?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "This frees up ${formatBytesDup(viewModel.reclaimableBytes)} of on-device storage. Files already backed up to Telegram remain there." +
                        if (allCopiesSelectedGroups > 0) {
                            "\n\nWarning: in $allCopiesSelectedGroups group(s) every copy is selected, so no copy will remain on this device."
                        } else {
                            ""
                        }
                )
            },
            confirmButton = {
                Button(
                    onClick = { showDeleteConfirm = false; viewModel.deleteSelected() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) { Text("Delete", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                OutlinedButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
            }
        )
    }

    Column(Modifier.fillMaxSize().background(Background)) {
        TopAppBar(
            title = { Text("Duplicate Finder", fontWeight = FontWeight.SemiBold, color = TextPrimary) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = TextPrimary)
                }
            },
            actions = {
                IconButton(onClick = { viewModel.scan() }, enabled = !state.isScanning) {
                    Icon(Icons.Default.Refresh, "Rescan", tint = Primary)
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
        )

        when {
            state.isScanning -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(color = Primary)
                        Text(
                            if (state.totalToScan > 0) "Scanning ${state.scannedCount} / ${state.totalToScan}" else "Scanning device media…",
                            color = TextSecondary, fontSize = 13.sp
                        )
                    }
                }
            }
            state.groups.isEmpty() -> {
                val context = LocalContext.current
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (hasAnyMediaAccess(context)) {
                        EmptyState(
                            icon = Icons.Default.ContentCopy,
                            title = "No duplicates found",
                            subtitle = "Every photo and video on this device is unique."
                        )
                    } else {
                        EmptyState(
                            icon = Icons.Default.ContentCopy,
                            title = "Media permission not granted",
                            subtitle = MEDIA_PERMISSION_EMPTY_TEXT
                        )
                    }
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    item {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = PrimaryDim
                        ) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    "${state.groups.size} duplicate group(s) found · ${formatBytesDup(viewModel.reclaimableBytes)} selected for removal",
                                    color = OnPrimaryContainer,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (allCopiesSelectedGroups > 0) {
                                    Text(
                                        "Warning: in $allCopiesSelectedGroups group(s) every copy is selected. Deleting them leaves no copy on this device.",
                                        color = LocalAppColors.current.warning,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }
                    items(state.groups, key = { it.hash }) { group ->
                        DuplicateGroupCard(
                            group = group,
                            selected = state.selected,
                            onToggle = { viewModel.toggleSelected(it) }
                        )
                    }
                    item { Spacer(Modifier.height(80.dp)) }
                }
            }
        }
    }

    if (state.groups.isNotEmpty() && state.selected.isNotEmpty()) {
        Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.BottomCenter) {
            Button(
                onClick = { showDeleteConfirm = true },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                )
            ) {
                Icon(Icons.Default.DeleteSweep, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Delete ${state.selected.size} selected · ${formatBytesDup(viewModel.reclaimableBytes)}", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun DuplicateGroupCard(
    group: DuplicateGroup,
    selected: Set<android.net.Uri>,
    onToggle: (android.net.Uri) -> Unit
) {
    val allSelected = group.items.isNotEmpty() && group.items.all { it.uri in selected }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            "${group.items.size} copies · ${formatBytesDup(group.items.firstOrNull()?.sizeBytes ?: 0)} each",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (allSelected) {
            Text(
                "Warning: every copy in this group is selected. Deleting them leaves no copy on this device.",
                color = LocalAppColors.current.warning,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(group.items, key = { it.uri.toString() }) { file ->
                val isSelected = file.uri in selected
                val isNewest = file == group.items.first()
                Column(
                    modifier = Modifier.width(96.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(96.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .clickable { onToggle(file.uri) }
                    ) {
                        AsyncImage(
                            model = file.uri,
                            contentDescription = file.displayName,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop
                        )
                        if (isSelected) {
                            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)))
                        }
                        if (isNewest) {
                            Box(
                                Modifier
                                    .align(Alignment.TopStart)
                                    .padding(4.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(LocalAppColors.current.success)
                                    .padding(horizontal = 5.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    "Keep",
                                    color = LocalAppColors.current.onSuccess,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                        Box(
                            Modifier
                                .align(Alignment.BottomEnd)
                                .padding(4.dp)
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isSelected) MaterialTheme.colorScheme.error
                                    else Color.Black.copy(alpha = 0.5f)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                if (isSelected) Icons.Default.Check else Icons.Default.Circle,
                                null,
                                tint = if (isSelected) MaterialTheme.colorScheme.onError else Color.White,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                    // Which copy is which: name + folder, so the user can
                    // tell e.g. Camera/ from Download/ before deleting.
                    Text(
                        file.displayName,
                        fontSize = 11.sp,
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        file.folderName.ifBlank { "Folder unknown" },
                        fontSize = 10.sp,
                        color = TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

private fun formatBytesDup(bytes: Long): String = when {
    bytes >= 1_073_741_824 -> "%.2f GB".format(bytes / 1_073_741_824.0)
    bytes >= 1_048_576     -> "%.1f MB".format(bytes / 1_048_576.0)
    bytes >= 1_024         -> "${bytes / 1_024} KB"
    else                   -> "$bytes B"
}
