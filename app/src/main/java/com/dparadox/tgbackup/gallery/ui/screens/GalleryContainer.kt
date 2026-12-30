package com.dparadox.tgbackup.gallery.ui.screens

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dparadox.tgbackup.ui.theme.*

/**
 * Gallery tab container — hosts the Timeline and Albums sub-views with a
 * segmented top toggle, mirroring the app's blue-on-black aesthetic.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryContainer(
    onOpenAlbum: (String, String) -> Unit,
    onOpenMedia: (Long) -> Unit = {},
    onOpenFavorites: () -> Unit = {},
    onOpenTrash: () -> Unit = {},
    onOpenDuplicates: () -> Unit = {}
) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    // Honest permission state: without media access the grids are empty
    // because Android hides the library, not because there are no photos.
    val context = LocalContext.current
    var hasMediaAccess by remember { mutableStateOf(hasAnyMediaAccess(context)) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { hasMediaAccess = hasAnyMediaAccess(context) }
    // Re-check on resume so granting access in Android Settings and
    // coming back clears the banner without restarting the app.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasMediaAccess = hasAnyMediaAccess(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Background)
    ) {
        // Top Header
        TopAppBar(
            title = {
                Text(
                    "Gallery",
                    style = MaterialTheme.typography.headlineMedium,
                    color = TextPrimary,
                    maxLines = 1
                )
            },
            actions = {
                IconButton(onClick = onOpenDuplicates) {
                    Icon(Icons.Default.ContentCopy, "Find Duplicates", tint = TextMuted)
                }
                IconButton(onClick = onOpenFavorites) {
                    Icon(Icons.Default.Star, "Favorites", tint = Primary)
                }
                IconButton(onClick = onOpenTrash) {
                    Icon(Icons.Default.Delete, "Trash", tint = TextMuted)
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = Background
            )
        )

        if (!hasMediaAccess) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Media permission not granted",
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Text(
                        "The gallery cannot see your photos and videos until you allow media access. Nothing is wrong with your files.",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontSize = 13.sp
                    )
                    Button(onClick = { permissionLauncher.launch(mediaPermissions()) }) {
                        Text("Grant media access")
                    }
                }
            }
        }

        // Segmented toggle
        Row(
            Modifier
                .widthIn(max = 400.dp)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            GalleryTabChip(
                label = "Timeline",
                icon = Icons.Default.GridView,
                selected = selectedTab == 0,
                onClick = { selectedTab = 0 },
                modifier = Modifier.weight(1f)
            )
            GalleryTabChip(
                label = "Albums",
                icon = Icons.Default.PhotoLibrary,
                selected = selectedTab == 1,
                onClick = { selectedTab = 1 },
                modifier = Modifier.weight(1f)
            )
        }

        AnimatedContent(
            targetState = selectedTab,
            transitionSpec = {
                fadeIn(tween(180)) togetherWith fadeOut(tween(120))
            },
            label = "gallery_tab"
        ) { tab ->
            when (tab) {
                0 -> TimelineScreen(onOpenMedia)
                1 -> AlbumsScreen(onOpenAlbum)
            }
        }
    }
}

@Composable
private fun GalleryTabChip(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        modifier = modifier.height(44.dp)
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                icon,
                null,
                tint = if (selected) MaterialTheme.colorScheme.onPrimary else TextMuted,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                label,
                color = if (selected) MaterialTheme.colorScheme.onPrimary else TextMuted,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

/** Runtime permissions that expose the photo/video library on this Android version. */
internal fun mediaPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    } else {
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

/** True when at least part of the photo/video library is visible to the app. */
internal fun hasAnyMediaAccess(context: android.content.Context): Boolean =
    mediaPermissions().any { permission ->
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

internal const val MEDIA_PERMISSION_EMPTY_TEXT =
    "Media permission not granted. Grant Photos and Videos access above, or in Android Settings > Apps > TG x Media Backup > Permissions, then reopen the Gallery."
