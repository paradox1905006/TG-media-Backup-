package com.dparadox.tgbackup.gallery.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import com.dparadox.tgbackup.gallery.ui.GalleryGridViewModel
import com.dparadox.tgbackup.ui.components.DeleteConfirmationDialog
import com.dparadox.tgbackup.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpecialGalleryScreen(
    type: String, // "favorites" or "trash"
    onBack: () -> Unit,
    onOpenMedia: (Long, String) -> Unit,
    viewModel: GalleryGridViewModel = hiltViewModel()
) {
    val isSelectionMode by viewModel.isSelectionMode.collectAsStateWithLifecycle()
    val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
    val pendingDeleteIntent by viewModel.pendingDeleteIntent.collectAsStateWithLifecycle()
    val backedUpPaths by viewModel.backedUpPaths.collectAsStateWithLifecycle()
    var showDeleteDialog by rememberSaveable { mutableStateOf(false) }
    var showEmptyTrashDialog by rememberSaveable { mutableStateOf(false) }

    // Back exits selection first instead of leaving the screen.
    BackHandler(enabled = isSelectionMode) { viewModel.exitSelectionMode() }

    val deleteLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            viewModel.refreshMedia()
        }
        viewModel.consumeDeleteIntent()
    }

    LaunchedEffect(pendingDeleteIntent) {
        pendingDeleteIntent?.let {
            deleteLauncher.launch(IntentSenderRequest.Builder(it).build())
        }
    }

    if (showDeleteDialog) {
        // Permanent delete only from the Recycle Bin; from Favorites the
        // items go to the Recycle Bin like everywhere else.
        val permanent = type == "trash"
        DeleteConfirmationDialog(
            count = selectedIds.size,
            isPermanent = permanent,
            onConfirm = {
                if (permanent) {
                    viewModel.deletePermanently(selectedIds.toList())
                } else {
                    viewModel.moveToTrash(selectedIds.toList())
                }
                showDeleteDialog = false
            },
            onDismiss = { showDeleteDialog = false }
        )
    }

    if (showEmptyTrashDialog) {
        AlertDialog(
            onDismissRequest = { showEmptyTrashDialog = false },
            title = { Text("Empty Recycle Bin?", fontWeight = FontWeight.Bold, color = TextPrimary) },
            text = {
                Text(
                    "Every item in the Recycle Bin will be permanently deleted from this device. This cannot be undone. Copies already backed up to Telegram are not affected.",
                    color = TextSecondary, fontSize = 14.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.emptyTrash()
                        showEmptyTrashDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) { Text("Empty Bin", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showEmptyTrashDialog = false }) { Text("Cancel") }
            }
        )
    }
    
    val pagingItems = when (type) {
        "favorites" -> viewModel.pagingFavorites.collectAsLazyPagingItems()
        else -> viewModel.pagingTrash.collectAsLazyPagingItems()
    }

    val title = when (type) {
        "favorites" -> "Favorites"
        "trash" -> "Recycle Bin"
        else -> "Gallery"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            if (isSelectionMode) "${selectedIds.size} selected" else title,
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                            color = TextPrimary
                        )
                        if (!isSelectionMode) {
                            Text("${pagingItems.itemCount} items", fontSize = 12.sp, color = TextMuted)
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = TextPrimary)
                    }
                },
                actions = {
                    if (isSelectionMode) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (type == "trash") {
                                IconButton(onClick = { viewModel.restoreFromTrash(selectedIds.toList()) }) {
                                    Icon(Icons.Default.Restore, "Restore", tint = Primary)
                                }
                                IconButton(onClick = { showDeleteDialog = true }) {
                                    Icon(Icons.Default.DeleteForever, "Delete Permanently", tint = TextPrimary)
                                }
                            } else {
                                IconButton(onClick = { viewModel.batchUnfavorite(selectedIds.toList()) }) {
                                    Icon(Icons.Default.StarBorder, "Unfavorite", tint = Primary)
                                }
                                IconButton(onClick = { showDeleteDialog = true }) {
                                    Icon(Icons.Default.Delete, "Delete", tint = TextPrimary)
                                }
                            }
                            TextButton(onClick = { viewModel.exitSelectionMode() }) {
                                Text("Cancel")
                            }
                        }
                    } else if (type == "trash" && pagingItems.itemCount > 0) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { viewModel.restoreAllFromTrash() }) {
                                Icon(Icons.Default.Restore, "Restore all", tint = Primary)
                            }
                            IconButton(onClick = { showEmptyTrashDialog = true }) {
                                Icon(Icons.Default.DeleteSweep, "Empty Recycle Bin", tint = TextPrimary)
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        },
        containerColor = Background
    ) { padding ->
        if (pagingItems.itemCount == 0) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text(
                    if (type == "favorites") {
                        "No favorite items yet. Star a photo or video and it will appear here."
                    } else {
                        "Recycle Bin is empty. Deleted items stay here and can be restored; after 30 days the app permanently deletes them (Android may ask you to confirm)."
                    },
                    color = TextMuted,
                    fontSize = 14.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 24.dp)
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(4.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                items(
                    count = pagingItems.itemCount,
                    key = pagingItems.itemKey { it.mediaStoreId }
                ) { index ->
                    val media = pagingItems[index]
                    if (media != null) {
                        MediaGridCell(
                            media = media,
                            isBackedUp = media.uri.toString() in backedUpPaths,
                            isSelected = media.mediaStoreId in selectedIds,
                            isSelectionMode = isSelectionMode,
                            onClick = {
                                if (isSelectionMode) viewModel.toggleSelect(media.mediaStoreId)
                                else onOpenMedia(media.mediaStoreId, type)
                            },
                            onLongClick = { viewModel.enterSelectionMode(media.mediaStoreId) }
                        )
                    }
                }
            }
        }
    }
}
