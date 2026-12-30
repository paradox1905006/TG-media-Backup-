package com.dparadox.tgbackup.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.compose.*
import com.dparadox.tgbackup.gallery.ui.screens.*
import com.dparadox.tgbackup.ui.screens.*
import com.dparadox.tgbackup.ui.theme.*
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

// FIX: Smooth cubic easing for enter/exit — replaces the bouncy spring that
//      made every screen transition feel rubbery and slow.
private val EaseOutCubic = CubicBezierEasing(0.215f, 0.61f, 0.355f, 1f)
private val EaseInCubic  = CubicBezierEasing(0.55f, 0.055f, 0.675f, 0.19f)

@Composable
fun AppNavigation(viewModel: MainViewModel) {
    val navController = rememberNavController()

    val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS
        )
    } else {
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // Result is re-read where it matters: the Gallery tab shows an
        // honest permission banner with a Grant button when access is
        // denied, and re-checks on resume after a Settings visit.
    }
    LaunchedEffect(Unit) {
        val alreadyGranted = permissions.all { permission ->
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, permission
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (!alreadyGranted) permissionLauncher.launch(permissions)
    }

    data class Tab(val route: String, val label: String, val icon: ImageVector)
    val tabs = listOf(
        Tab("dashboard", "Dashboard",      Icons.Default.Home),
        Tab("gallery",   "Gallery",   Icons.Default.PhotoLibrary),
        Tab("music",     "Music",     Icons.Default.MusicNote),
        Tab("folders",   "Folders",   Icons.Default.FolderOpen),
        Tab("history",   "History",   Icons.Default.History),
        Tab("settings",  "Settings",  Icons.Default.Settings),
    )

    // GitHub-release update dialog: lives above navigation so the
    // auto check can show it on whichever tab is open.
    AppUpdateDialog(viewModel)

    Scaffold(
        containerColor = Background,
        bottomBar = {
            val navBackStackEntry by navController.currentBackStackEntryAsState()
            val currentRoute = navBackStackEntry?.destination?.route
            if (currentRoute == "terms") return@Scaffold

            // Custom 6-tab bar: the stock NavigationBarItem indicator (56dp)
            // plus labelMedium text does not fit 6 tabs on a 360dp phone —
            // "Dashboard" truncated and the edge pills clipped at the corners.
            // Equal-weight cells, a 48dp pill and a 10sp single-line label
            // keep every label fully visible with the pill inside the screen.
            val currentDest = navBackStackEntry?.destination
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    tabs.forEach { tab ->
                        val isSelected = currentDest?.hierarchy?.any { it.route == tab.route } == true
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(20.dp))
                                .selectable(selected = isSelected, role = Role.Tab) {
                                    navController.navigate(tab.route) {
                                        popUpTo(navController.graph.startDestinationId) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                                .padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(52.dp)
                                    .height(32.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(
                                        if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                        else Color.Transparent
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = tab.icon,
                                    contentDescription = tab.label,
                                    tint = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                           else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Text(
                                tab.label,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Visible,
                                fontSize = 10.sp,
                                lineHeight = 12.sp,
                                letterSpacing = 0.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (isSelected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController    = navController,
            startDestination = if (viewModel.settings.termsAccepted) "dashboard" else "terms",
            modifier         = Modifier.padding(innerPadding),
            // FIX: Replaced Spring.DampingRatioMediumBouncy with smooth EaseOutCubic tween.
            //      The spring caused a rubbery bounce on every screen change and felt slow
            //      because the spring always overshoots before settling.
            enterTransition  = {
                fadeIn(tween(180, easing = LinearEasing)) +
                slideInVertically(tween(220, easing = EaseOutCubic)) { it / 14 }
            },
            exitTransition   = {
                fadeOut(tween(140, easing = LinearEasing)) +
                slideOutVertically(tween(160, easing = EaseInCubic)) { -(it / 18) }
            },
            popEnterTransition  = {
                fadeIn(tween(180, easing = LinearEasing)) +
                slideInVertically(tween(220, easing = EaseOutCubic)) { -(it / 14) }
            },
            popExitTransition   = {
                fadeOut(tween(140, easing = LinearEasing)) +
                slideOutVertically(tween(160, easing = EaseInCubic)) { it / 18 }
            }
        ) {
            composable("terms") {
                TermsScreen(viewModel) {
                    navController.navigate("dashboard") {
                        popUpTo("terms") { inclusive = true }
                    }
                }
            }
            composable("gallery") {
                GalleryContainer(
                    onOpenAlbum = { bucketId, bucketName ->
                        val encodedId = URLEncoder.encode(bucketId, StandardCharsets.UTF_8.toString())
                        val encodedName = URLEncoder.encode(bucketName, StandardCharsets.UTF_8.toString())
                        navController.navigate("album_detail/$encodedId/$encodedName")
                    },
                    onOpenMedia = { mediaId ->
                        navController.navigate("media_viewer/$mediaId/timeline/null")
                    },
                    onOpenFavorites = {
                        navController.navigate("special_gallery/favorites")
                    },
                    onOpenTrash = {
                        navController.navigate("special_gallery/trash")
                    },
                    onOpenDuplicates = {
                        navController.navigate("duplicates")
                    }
                )
            }
            composable("duplicates") {
                DuplicatesScreen(onBack = { navController.popBackStack() })
            }
            composable("album_detail/{bucketId}/{bucketName}") { backStackEntry ->
                val bucketId = backStackEntry.arguments?.getString("bucketId") ?: ""
                val bucketName = backStackEntry.arguments?.getString("bucketName") ?: "Album"
                AlbumDetailScreen(
                    bucketId = bucketId,
                    bucketName = java.net.URLDecoder.decode(bucketName, StandardCharsets.UTF_8.toString()),
                    onBack = { navController.popBackStack() },
                    onOpenMedia = { mediaId ->
                        navController.navigate("media_viewer/$mediaId/album/$bucketId")
                    }
                )
            }
            composable("special_gallery/{type}") { backStackEntry ->
                val type = backStackEntry.arguments?.getString("type") ?: "favorites"
                SpecialGalleryScreen(
                    type = type,
                    onBack = { navController.popBackStack() },
                    onOpenMedia = { mediaId, contextType ->
                        navController.navigate("media_viewer/$mediaId/$contextType/null")
                    }
                )
            }
            composable("media_viewer/{mediaId}/{type}/{bucketId}") { backStackEntry ->
                val mediaId = backStackEntry.arguments?.getString("mediaId")?.toLongOrNull() ?: 0L
                val type = backStackEntry.arguments?.getString("type") ?: "timeline"
                val bucketId = backStackEntry.arguments?.getString("bucketId").takeIf { it != "null" }
                MediaViewerScreen(
                    initialMediaId = mediaId,
                    contextType = type,
                    bucketId = bucketId,
                    onBack = { navController.popBackStack() }
                )
            }
            composable("dashboard") { DashboardScreen(viewModel) }
            composable("music") { MusicScreen(viewModel) }
            composable("folders") {
                FoldersScreen(viewModel) { folderPath ->
                    val encoded = URLEncoder.encode(folderPath, StandardCharsets.UTF_8.toString())
                    navController.navigate("folder_detail/$encoded")
                }
            }
            composable("folder_detail/{folderPath}") { backStackEntry ->
                val folderPath = backStackEntry.arguments?.getString("folderPath") ?: ""
                FolderDetailScreen(viewModel, folderPath) { navController.popBackStack() }
            }
            composable("history")  { HistoryScreen(viewModel) }
            composable("settings") { SettingsScreen(viewModel) }
        }
    }
}

/**
 * Update dialog for GitHub releases: new version + scrollable release
 * notes, download progress with cancel, install-permission guidance,
 * and error state. "Later" snoozes the version for 24 hours.
 */
@Composable
private fun AppUpdateDialog(viewModel: MainViewModel) {
    val state by viewModel.updateState.collectAsStateWithLifecycle()
    val current = state ?: return
    val info = current.info
    val downloading = current.phase == MainViewModel.UpdatePhase.DOWNLOADING

    AlertDialog(
        onDismissRequest = {
            // Back / outside tap = "Later", except mid-download.
            if (!downloading) viewModel.snoozeUpdate()
        },
        containerColor = SurfaceElevated,
        shape = RoundedCornerShape(28.dp),
        icon = {
            Box(
                Modifier.size(48.dp).clip(RoundedCornerShape(50)).background(PrimaryDim),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.SystemUpdate, null, tint = Primary, modifier = Modifier.size(24.dp))
            }
        },
        title = {
            Text(
                when (current.phase) {
                    MainViewModel.UpdatePhase.DOWNLOADING -> "Downloading update"
                    MainViewModel.UpdatePhase.NEED_INSTALL_PERMISSION -> "Allow installs first"
                    MainViewModel.UpdatePhase.ERROR -> "Update failed"
                    MainViewModel.UpdatePhase.AVAILABLE -> "Update available"
                },
                fontWeight = FontWeight.Bold, color = TextPrimary
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (current.phase) {
                    MainViewModel.UpdatePhase.AVAILABLE -> {
                        Text(
                            "Version ${info.version} is available on GitHub" +
                                if (info.apkSize > 0) " (%.1f MB).".format(info.apkSize / (1024f * 1024f)) else ".",
                            color = TextSecondary, lineHeight = 20.sp
                        )
                        if (info.notes.isNotBlank()) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(SurfaceAlt)
                                    .verticalScroll(rememberScrollState())
                                    .padding(12.dp)
                            ) {
                                Text(info.notes, color = TextSecondary, fontSize = 13.sp, lineHeight = 18.sp)
                            }
                        }
                        if (info.apkUrl == null) {
                            Text(
                                "This release has no APK attached, so Update now opens the GitHub release page.",
                                color = TextSecondary, fontSize = 13.sp, lineHeight = 18.sp
                            )
                        }
                    }
                    MainViewModel.UpdatePhase.DOWNLOADING -> {
                        Text(
                            "Downloading version ${info.version} from GitHub…",
                            color = TextSecondary, lineHeight = 20.sp
                        )
                        if (current.progress >= 0f) {
                            LinearProgressIndicator(
                                progress = { current.progress },
                                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(50)),
                                color = Primary
                            )
                            Text(
                                "${(current.progress * 100).toInt()}%",
                                color = TextSecondary, fontSize = 13.sp
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(50)),
                                color = Primary
                            )
                        }
                    }
                    MainViewModel.UpdatePhase.NEED_INSTALL_PERMISSION -> {
                        Text(
                            "Android needs your permission before this app can install updates. " +
                                "Tap Open Settings, allow \"Install unknown apps\" for TG \u00d7 Media Backup, " +
                                "then come back — the download will start automatically.",
                            color = TextSecondary, lineHeight = 20.sp
                        )
                    }
                    MainViewModel.UpdatePhase.ERROR -> {
                        Text(
                            current.message ?: "Something went wrong while updating.",
                            color = TextSecondary, lineHeight = 20.sp
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (current.phase) {
                MainViewModel.UpdatePhase.AVAILABLE -> Button(
                    onClick = { viewModel.startUpdateDownload() },
                    colors = ButtonDefaults.buttonColors(containerColor = Primary),
                    shape = RoundedCornerShape(16.dp)
                ) { Text("Update now", fontWeight = FontWeight.Bold, maxLines = 1) }
                MainViewModel.UpdatePhase.DOWNLOADING -> Button(
                    onClick = { viewModel.cancelUpdateDownload() },
                    colors = ButtonDefaults.buttonColors(containerColor = Destructive),
                    shape = RoundedCornerShape(16.dp)
                ) { Text("Cancel download", fontWeight = FontWeight.Bold, maxLines = 1) }
                MainViewModel.UpdatePhase.NEED_INSTALL_PERMISSION -> Button(
                    onClick = { viewModel.openInstallPermissionSettings() },
                    colors = ButtonDefaults.buttonColors(containerColor = Primary),
                    shape = RoundedCornerShape(16.dp)
                ) { Text("Open Settings", fontWeight = FontWeight.Bold, maxLines = 1) }
                MainViewModel.UpdatePhase.ERROR -> Button(
                    onClick = { viewModel.startUpdateDownload() },
                    colors = ButtonDefaults.buttonColors(containerColor = Primary),
                    shape = RoundedCornerShape(16.dp)
                ) { Text("Try again", fontWeight = FontWeight.Bold, maxLines = 1) }
            }
        },
        dismissButton = {
            if (!downloading) {
                TextButton(onClick = { viewModel.snoozeUpdate() }) {
                    Text("Later", color = TextSecondary, maxLines = 1)
                }
            }
        }
    )
}
