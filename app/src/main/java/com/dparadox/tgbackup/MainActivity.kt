package com.dparadox.tgbackup

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dparadox.tgbackup.ui.AppNavigation
import com.dparadox.tgbackup.ui.MainViewModel
import com.dparadox.tgbackup.ui.theme.TgBackupTheme
import dagger.hilt.android.AndroidEntryPoint

/**
 * Single-activity app. Compose handles all navigation internally
 * through AppNavigation (bottom nav bar with tabs for Dashboard,
 * Gallery, Folders, History, Settings).
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()   // Draw behind status bar and nav bar
        setContent {
            // Single shared ViewModel for the whole app so the Settings > Appearance
            // toggle (light/dark) is reflected immediately at the theme root.
            val viewModel: MainViewModel = viewModel()
            // Refresh settings-backed state whenever the app returns to the
            // foreground (e.g. after granting a permission in system
            // Settings), so screens never show stale toggles/status.
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner, viewModel) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        viewModel.refreshSettingsState()
                        viewModel.ensureSchedules()
                        // GitHub update check (throttled inside the
                        // ViewModel) + resume an update that was waiting
                        // for the install permission.
                        viewModel.retryUpdateAfterPermission()
                        viewModel.maybeAutoCheckForUpdate()
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }
            val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
            val dynamicColor by viewModel.dynamicColorEnabled.collectAsStateWithLifecycle()
            val colorStyle by viewModel.colorStyle.collectAsStateWithLifecycle()
            // 0 = system, 1 = light, 2 = dark, 3 = AMOLED (pure black)
            val darkTheme = when (themeMode) {
                1 -> false
                2, 3 -> true
                else -> isSystemInDarkTheme()
            }

            TgBackupTheme(
                darkTheme = darkTheme,
                amoled = themeMode == 3,
                colorStyle = colorStyle,
                dynamicColor = dynamicColor
            ) {
                AppNavigation(viewModel)
            }
        }
    }
}
