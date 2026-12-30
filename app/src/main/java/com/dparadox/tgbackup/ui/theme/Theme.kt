package com.dparadox.tgbackup.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/*
 * Three user-selectable colour styles on one shared layout (Calm Premium):
 *   0 = Calm Premium      — matte Telegram blue, white surfaces (Light look)
 *   1 = Material You Soft — tonal pastel teal, soft containers
 *   2 = Clean Pro         — deep slate-navy, single blue accent (Dark look)
 * Theme mode (System / Light / Dark / AMOLED) is independent of the style.
 * Dynamic colour (Material You), when ON, takes precedence over the style
 * palette; the hero card then follows the dynamic primary container.
 */

// ── A · Calm Premium ───────────────────────────────────────────────────────
private val CalmLight = lightColorScheme(
    primary = Color(0xFF116FA8), onPrimary = Color.White,
    primaryContainer = Color(0xFFD6EAF7), onPrimaryContainer = Color(0xFF0B2E45),
    secondary = Color(0xFF4E6577), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE9F2), onSecondaryContainer = Color(0xFF16232C),
    tertiary = Color(0xFF2E7D68), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD3EEE4), onTertiaryContainer = Color(0xFF0E2E25),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF6F8FA), onBackground = Color(0xFF16232C),
    surface = Color(0xFFF6F8FA), onSurface = Color(0xFF16232C),
    surfaceVariant = Color(0xFFDCE5EC), onSurfaceVariant = Color(0xFF42525E),
    outline = Color(0xFF71828E), outlineVariant = Color(0xFFC9D5DE),
    inverseSurface = Color(0xFF2A363F), inverseOnSurface = Color(0xFFEEF3F7),
    inversePrimary = Color(0xFF8FCBF0), surfaceTint = Color(0xFF116FA8),
    surfaceDim = Color(0xFFD9E1E8), surfaceBright = Color(0xFFF6F8FA),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF0F4F7),
    surfaceContainer = Color(0xFFEAF0F4),
    surfaceContainerHigh = Color(0xFFE2EAF0),
    surfaceContainerHighest = Color(0xFFD9E4EC),
)
private val CalmDark = darkColorScheme(
    primary = Color(0xFF7CC4F2), onPrimary = Color(0xFF06324E),
    primaryContainer = Color(0xFF124E74), onPrimaryContainer = Color(0xFFD6EAF7),
    secondary = Color(0xFFB4C9D8), onSecondary = Color(0xFF1E303E),
    secondaryContainer = Color(0xFF33485A), onSecondaryContainer = Color(0xFFDCE9F2),
    tertiary = Color(0xFF8FD8C0), onTertiary = Color(0xFF0B352A),
    tertiaryContainer = Color(0xFF1D5546), onTertiaryContainer = Color(0xFFD3EEE4),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0E161D), onBackground = Color(0xFFE3ECF2),
    surface = Color(0xFF0E161D), onSurface = Color(0xFFE3ECF2),
    surfaceVariant = Color(0xFF3C4C59), onSurfaceVariant = Color(0xFFC2D2DD),
    outline = Color(0xFF8A9CA9), outlineVariant = Color(0xFF3C4C59),
    inverseSurface = Color(0xFFE3ECF2), inverseOnSurface = Color(0xFF24333F),
    inversePrimary = Color(0xFF1479B8), surfaceTint = Color(0xFF7CC4F2),
    surfaceDim = Color(0xFF0E161D), surfaceBright = Color(0xFF33424E),
    surfaceContainerLowest = Color(0xFF091017),
    surfaceContainerLow = Color(0xFF141F28),
    surfaceContainer = Color(0xFF18242F),
    surfaceContainerHigh = Color(0xFF22303C),
    surfaceContainerHighest = Color(0xFF2C3D4B),
)

// ── B · Material You Soft ──────────────────────────────────────────────────
private val SoftLight = lightColorScheme(
    primary = Color(0xFF247A68), onPrimary = Color.White,
    primaryContainer = Color(0xFFCDEBDD), onPrimaryContainer = Color(0xFF0C2E26),
    secondary = Color(0xFF4E6B7A), onSecondary = Color.White,
    secondaryContainer = Color(0xFFD8E9F0), onSecondaryContainer = Color(0xFF17262E),
    tertiary = Color(0xFF1479B8), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD6EAF7), onTertiaryContainer = Color(0xFF0B2E45),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF3F7F4), onBackground = Color(0xFF17261F),
    surface = Color(0xFFF3F7F4), onSurface = Color(0xFF17261F),
    surfaceVariant = Color(0xFFD9E6DC), onSurfaceVariant = Color(0xFF41534A),
    outline = Color(0xFF71857A), outlineVariant = Color(0xFFC6D6CB),
    inverseSurface = Color(0xFF2C3831), inverseOnSurface = Color(0xFFEEF4F0),
    inversePrimary = Color(0xFF8FD8C0), surfaceTint = Color(0xFF247A68),
    surfaceDim = Color(0xFFD8E2DA), surfaceBright = Color(0xFFF3F7F4),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFEDF3EE),
    surfaceContainer = Color(0xFFE5EFE7),
    surfaceContainerHigh = Color(0xFFDDE9DF),
    surfaceContainerHighest = Color(0xFFD2E2D6),
)
private val SoftDark = darkColorScheme(
    primary = Color(0xFF8FD8C0), onPrimary = Color(0xFF0B352A),
    primaryContainer = Color(0xFF1D5546), onPrimaryContainer = Color(0xFFCDEBDD),
    secondary = Color(0xFFB2CBD6), onSecondary = Color(0xFF1E313B),
    secondaryContainer = Color(0xFF334A56), onSecondaryContainer = Color(0xFFD8E9F0),
    tertiary = Color(0xFF8FCBF0), onTertiary = Color(0xFF06324E),
    tertiaryContainer = Color(0xFF124E74), onTertiaryContainer = Color(0xFFD6EAF7),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0E1713), onBackground = Color(0xFFE1EFE7),
    surface = Color(0xFF0E1713), onSurface = Color(0xFFE1EFE7),
    surfaceVariant = Color(0xFF3C4D43), onSurfaceVariant = Color(0xFFC0D4C7),
    outline = Color(0xFF899C90), outlineVariant = Color(0xFF3C4D43),
    inverseSurface = Color(0xFFE1EFE7), inverseOnSurface = Color(0xFF26332C),
    inversePrimary = Color(0xFF247A68), surfaceTint = Color(0xFF8FD8C0),
    surfaceDim = Color(0xFF0E1713), surfaceBright = Color(0xFF32443A),
    surfaceContainerLowest = Color(0xFF09120E),
    surfaceContainerLow = Color(0xFF14201A),
    surfaceContainer = Color(0xFF18261F),
    surfaceContainerHigh = Color(0xFF223329),
    surfaceContainerHighest = Color(0xFF2C4235),
)

// ── C · Clean Pro ──────────────────────────────────────────────────────────
private val ProLight = lightColorScheme(
    primary = Color(0xFF1B6FA8), onPrimary = Color.White,
    primaryContainer = Color(0xFFD3E6F3), onPrimaryContainer = Color(0xFF0D2A3F),
    secondary = Color(0xFF55636E), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDEE6EC), onSecondaryContainer = Color(0xFF1A242C),
    tertiary = Color(0xFF3E7C6B), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD7ECE4), onTertiaryContainer = Color(0xFF102E26),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF4F6F8), onBackground = Color(0xFF141D24),
    surface = Color(0xFFF4F6F8), onSurface = Color(0xFF141D24),
    surfaceVariant = Color(0xFFDAE2E9), onSurfaceVariant = Color(0xFF3F4E5A),
    outline = Color(0xFF6E7E8A), outlineVariant = Color(0xFFC4D0DA),
    inverseSurface = Color(0xFF28333D), inverseOnSurface = Color(0xFFEDF2F6),
    inversePrimary = Color(0xFF8FCBF0), surfaceTint = Color(0xFF1B6FA8),
    surfaceDim = Color(0xFFD6DEE5), surfaceBright = Color(0xFFF4F6F8),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFEEF2F5),
    surfaceContainer = Color(0xFFE7EDF1),
    surfaceContainerHigh = Color(0xFFDFE8EE),
    surfaceContainerHighest = Color(0xFFD4E0E8),
)
private val ProDark = darkColorScheme(
    primary = Color(0xFF35A6E8), onPrimary = Color(0xFF06263C),
    primaryContainer = Color(0xFF173F5C), onPrimaryContainer = Color(0xFFCFE9F8),
    secondary = Color(0xFFAFC3D1), onSecondary = Color(0xFF1C2C38),
    secondaryContainer = Color(0xFF2E4252), onSecondaryContainer = Color(0xFFDCE9F2),
    tertiary = Color(0xFF8FD8C0), onTertiary = Color(0xFF0B352A),
    tertiaryContainer = Color(0xFF1D5546), onTertiaryContainer = Color(0xFFD3EEE4),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0C1218), onBackground = Color(0xFFE9EFF4),
    surface = Color(0xFF0C1218), onSurface = Color(0xFFE9EFF4),
    surfaceVariant = Color(0xFF36434F), onSurfaceVariant = Color(0xFFBCCBD6),
    outline = Color(0xFF8596A3), outlineVariant = Color(0xFF36434F),
    inverseSurface = Color(0xFFE9EFF4), inverseOnSurface = Color(0xFF212E38),
    inversePrimary = Color(0xFF1B6FA8), surfaceTint = Color(0xFF35A6E8),
    surfaceDim = Color(0xFF0C1218), surfaceBright = Color(0xFF2E3C47),
    surfaceContainerLowest = Color(0xFF070D12),
    surfaceContainerLow = Color(0xFF111A22),
    surfaceContainer = Color(0xFF151F28),
    surfaceContainerHigh = Color(0xFF1C2834),
    surfaceContainerHighest = Color(0xFF253443),
)

private fun styleScheme(style: Int, dark: Boolean): ColorScheme = when (style) {
    1 -> if (dark) SoftDark else SoftLight
    2 -> if (dark) ProDark else ProLight
    else -> if (dark) CalmDark else CalmLight
}

/** AMOLED: pure-black backgrounds/surfaces, style accent kept. */
private fun ColorScheme.toAmoled(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0A0A0A),
    surfaceContainer = Color(0xFF101010),
    surfaceContainerHigh = Color(0xFF171717),
    surfaceContainerHighest = Color(0xFF1F1F1F),
    surfaceBright = Color(0xFF242424),
)

/** Hero-card tokens per style; dynamic colour follows its own container. */
private data class HeroTokens(
    val container: Color, val onContainer: Color,
    val onMuted: Color, val iconContainer: Color,
)

private fun heroTokens(style: Int, dark: Boolean, cs: ColorScheme, dynamic: Boolean): HeroTokens {
    if (dynamic) return HeroTokens(
        container = cs.primaryContainer,
        onContainer = cs.onPrimaryContainer,
        onMuted = cs.onPrimaryContainer.copy(alpha = 0.85f),
        iconContainer = cs.onPrimaryContainer.copy(alpha = 0.12f),
    )
    return when (style) {
        1 -> if (dark) HeroTokens(
            Color(0xFF1B332A), Color(0xFFE4F2EA),
            Color(0xFFA9C6B6), Color.White.copy(alpha = 0.10f),
        ) else HeroTokens(
            Color(0xFFDCEFE6), Color(0xFF16352B),
            Color(0xFF4D6F61), Color.White.copy(alpha = 0.55f),
        )
        2 -> HeroTokens(
            Color(0xFF142B3D), Color.White,
            Color(0xFFA9C8DC), Color.White.copy(alpha = 0.10f),
        )
        else -> HeroTokens(
            Color(0xFF12486B), Color.White,
            Color(0xFFB9D6E7), Color.White.copy(alpha = 0.14f),
        )
    }
}

/** Maps the active Material 3 scheme onto the app's own tokens. */
private fun appColorsFrom(cs: ColorScheme, hero: HeroTokens, dark: Boolean): AppColors = AppColors(
    background      = cs.background,
    surface         = cs.surfaceContainerLow,
    surfaceAlt      = cs.surfaceContainer,
    surfaceElevated = cs.surfaceContainerHigh,
    border          = cs.outlineVariant,
    borderSubtle    = cs.outlineVariant.copy(alpha = 0.5f),
    textPrimary     = cs.onSurface,
    textSecondary   = cs.onSurfaceVariant,
    // Muted/hint are used for 11-13sp body text, so they must stay at
    // WCAG AA on the background: 0.9/0.85 alpha of onSurfaceVariant is
    // ~5.8:1 / ~5.2:1 in the light styles (was ~3.8:1 / ~2.1:1).
    textMuted       = cs.onSurfaceVariant.copy(alpha = 0.9f),
    textHint        = cs.onSurfaceVariant.copy(alpha = 0.85f),
    glass           = cs.onSurface.copy(alpha = 0.06f),
    glassStrong     = cs.onSurface.copy(alpha = 0.10f),
    scrim           = cs.scrim.copy(alpha = 0.6f),
    primary         = cs.primary,
    onPrimary       = cs.onPrimary,
    primaryDark     = cs.primary.copy(alpha = 0.88f),
    primaryDim      = cs.primaryContainer.copy(alpha = 0.55f),
    primaryGlow     = cs.primary.copy(alpha = 0.12f),
    primaryBorder   = cs.primary.copy(alpha = 0.28f),
    primaryContainer   = cs.primaryContainer,
    onPrimaryContainer = cs.onPrimaryContainer,
    success         = if (dark) SuccessDark else SuccessLight,
    onSuccess       = if (dark) OnSuccessDark else OnSuccessLight,
    warning         = if (dark) WarningDark else WarningLight,
    onWarning       = if (dark) OnWarningDark else OnWarningLight,
    destructive     = cs.error,
    onDestructive   = cs.onError,
    heroContainer     = hero.container,
    onHeroContainer   = hero.onContainer,
    onHeroMuted       = hero.onMuted,
    heroIconContainer = hero.iconContainer,
)

/**
 * TGxMediaBackup Material 3 theme.
 *
 * @param darkTheme dark or light palette.
 * @param amoled pure-black surfaces (implies dark).
 * @param colorStyle 0 = Calm Premium, 1 = Material You Soft, 2 = Clean Pro.
 * @param dynamicColor Material You wallpaper colours (Android 12+); when ON
 *        it takes precedence over [colorStyle].
 */
@Composable
fun TgBackupTheme(
    darkTheme: Boolean = true,
    amoled: Boolean = false,
    colorStyle: Int = 0,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val useDynamic = dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val dark = darkTheme || amoled

    val baseScheme = when {
        useDynamic && dark -> dynamicDarkColorScheme(context)
        useDynamic         -> dynamicLightColorScheme(context)
        else               -> styleScheme(colorStyle, dark)
    }
    val colorScheme = if (amoled) baseScheme.toAmoled() else baseScheme
    val appColors = remember(colorScheme, colorStyle, dark, useDynamic) {
        appColorsFrom(colorScheme, heroTokens(colorStyle, dark, colorScheme, useDynamic), dark)
    }

    // Status / navigation bar icons follow the theme.
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }

    CompositionLocalProvider(LocalAppColors provides appColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography  = appTypography(appColors),
            shapes      = AppShapes,
            content     = content,
        )
    }
}
