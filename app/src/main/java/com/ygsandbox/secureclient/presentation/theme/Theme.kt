package com.ygsandbox.secureclient.presentation.theme

import android.content.Context
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Palette ids. "dynamic" follows the system wallpaper on Android 12+ and
 * falls back to indigo elsewhere. All names are neutral engineering labels. */
const val PALETTE_DYNAMIC = "dynamic"
const val PALETTE_INDIGO = "indigo"
const val PALETTE_OCEAN = "ocean"
const val PALETTE_FOREST = "forest"
const val PALETTE_ROSE = "rose"
const val PALETTE_AMBER = "amber"
const val PALETTE_SLATE = "slate"

val PALETTE_OPTIONS = listOf(
    PALETTE_DYNAMIC, PALETTE_INDIGO, PALETTE_OCEAN,
    PALETTE_FOREST, PALETTE_ROSE, PALETTE_AMBER, PALETTE_SLATE,
)

/** Neutral surface base shared by every fixed palette. Only the accent roles
 * are swapped per palette, so surfaces stay coherent and low-glare. */
private val DarkBase = darkColorScheme(
    primary = Color(0xFFA8C7FF),
    onPrimary = Color(0xFF0A1B3D),
    primaryContainer = Color(0xFF243A61),
    onPrimaryContainer = Color(0xFFD8E4FF),
    secondary = Color(0xFFC2C7E8),
    onSecondary = Color(0xFF1B1F3A),
    secondaryContainer = Color(0xFF2E3352),
    onSecondaryContainer = Color(0xFFDDE0F5),
    tertiary = Color(0xFFE8B9C8),
    onTertiary = Color(0xFF40212C),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0B0D12),
    onBackground = Color(0xFFE6E8F0),
    surface = Color(0xFF0F1117),
    onSurface = Color(0xFFE6E8F0),
    surfaceVariant = Color(0xFF1C2030),
    onSurfaceVariant = Color(0xFFA8ACC4),
    surfaceTint = Color(0xFFA8C7FF),
    inverseSurface = Color(0xFFE6E8F0),
    inverseOnSurface = Color(0xFF1A1C26),
    outline = Color(0xFF4A5068),
    outlineVariant = Color(0xFF2E3346),
    scrim = Color(0xFF000000),
)

private val LightBase = lightColorScheme(
    primary = Color(0xFF3456C8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE3FF),
    onPrimaryContainer = Color(0xFF0A1B4A),
    secondary = Color(0xFF565E8C),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDEE0F5),
    onSecondaryContainer = Color(0xFF141930),
    tertiary = Color(0xFF8C4A63),
    onTertiary = Color(0xFFFFFFFF),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF16192B),
    surface = Color(0xFFF7F8FC),
    onSurface = Color(0xFF16192B),
    surfaceVariant = Color(0xFFE8EAF2),
    onSurfaceVariant = Color(0xFF4A5068),
    surfaceTint = Color(0xFF3456C8),
    inverseSurface = Color(0xFF2B2E3C),
    inverseOnSurface = Color(0xFFF2F3FA),
    outline = Color(0xFF767C96),
    outlineVariant = Color(0xFFC6CADB),
    scrim = Color(0xFF000000),
)

/** Accent roles for one palette in one brightness. */
private data class Accent(
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val secondary: Color,
    val tertiary: Color,
)

private fun accents(palette: String, dark: Boolean): Accent = when (palette) {
    PALETTE_OCEAN -> if (dark) Accent(
        Color(0xFF7FD8E8), Color(0xFF00343B), Color(0xFF12525C), Color(0xFFC4EDF5),
        Color(0xFFA6CCD4), Color(0xFFE0B99A),
    ) else Accent(
        Color(0xFF0E7C8A), Color(0xFFFFFFFF), Color(0xFFC3EFF5), Color(0xFF003F47),
        Color(0xFF447A84), Color(0xFF8A5E42),
    )

    PALETTE_FOREST -> if (dark) Accent(
        Color(0xFF9BD6A8), Color(0xFF0A3418), Color(0xFF1C5130), Color(0xFFC7EFD0),
        Color(0xFFB2CDB6), Color(0xFFE0C49A),
    ) else Accent(
        Color(0xFF2E7D45), Color(0xFFFFFFFF), Color(0xFFCFEDD6), Color(0xFF0A3016),
        Color(0xFF4E7D57), Color(0xFF7A633C),
    )

    PALETTE_ROSE -> if (dark) Accent(
        Color(0xFFF0A9BE), Color(0xFF40121F), Color(0xFF63293A), Color(0xFFFFDCE5),
        Color(0xFFDDB0BD), Color(0xFFA9C7E0),
    ) else Accent(
        Color(0xFFB33558), Color(0xFFFFFFFF), Color(0xFFFBDCE4), Color(0xFF40101E),
        Color(0xFF8A5A6B), Color(0xFF456A8A),
    )

    PALETTE_AMBER -> if (dark) Accent(
        Color(0xFFE8C07C), Color(0xFF3D2C0A), Color(0xFF5E451C), Color(0xFFFFE3B0),
        Color(0xFFD9C39A), Color(0xFFB8A2D8),
    ) else Accent(
        Color(0xFF9A6A16), Color(0xFFFFFFFF), Color(0xFFF7E3BD), Color(0xFF3A2705),
        Color(0xFF7A6647), Color(0xFF6E5A94),
    )

    PALETTE_SLATE -> if (dark) Accent(
        Color(0xFFB8C2D0), Color(0xFF20262E), Color(0xFF3A434F), Color(0xFFDCE3EC),
        Color(0xFFA8B0BC), Color(0xFFC9B8A8),
    ) else Accent(
        Color(0xFF4A5A6E), Color(0xFFFFFFFF), Color(0xFFDCE2EA), Color(0xFF131C26),
        Color(0xFF5E6B7A), Color(0xFF7A6B5E),
    )

    // Dynamic (on legacy devices) and indigo both fall back to the base accent.
    else -> if (dark) Accent(
        Color(0xFFA8C7FF), Color(0xFF0A1B3D), Color(0xFF243A61), Color(0xFFD8E4FF),
        Color(0xFFC2C7E8), Color(0xFFE8B9C8),
    ) else Accent(
        Color(0xFF3456C8), Color(0xFFFFFFFF), Color(0xFFDCE3FF), Color(0xFF0A1B4A),
        Color(0xFF565E8C), Color(0xFF8C4A63),
    )
}

/** Warm, low-blue override applied on top of any palette when eye comfort is on. */
private val EyeDark = darkColorScheme(
    primary = Color(0xFFE8B97C), onPrimary = Color(0xFF3A2410),
    primaryContainer = Color(0xFF553C1F), onPrimaryContainer = Color(0xFFFFDFB8),
    secondary = Color(0xFFD9A879), tertiary = Color(0xFFC9A98C),
    background = Color(0xFF140F0B), onBackground = Color(0xFFF0E2D0),
    surface = Color(0xFF1A1410), onSurface = Color(0xFFF0E2D0),
    surfaceVariant = Color(0xFF2A2018), onSurfaceVariant = Color(0xFFC9B69D),
    surfaceTint = Color(0xFFE8B97C), inverseSurface = Color(0xFFF0E2D0),
    inverseOnSurface = Color(0xFF2A2018), inversePrimary = Color(0xFF8D5524),
    outline = Color(0xFF7A644B), outlineVariant = Color(0xFF4A3928), scrim = Color(0xFF000000),
)

private val EyeLight = lightColorScheme(
    primary = Color(0xFF8D5524), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF0D9B8), onPrimaryContainer = Color(0xFF3A220C),
    secondary = Color(0xFF7A5C3E), tertiary = Color(0xFF9C6B4A),
    background = Color(0xFFFBF4E9), onBackground = Color(0xFF3A2B1C),
    surface = Color(0xFFF5E8D5), onSurface = Color(0xFF3A2B1C),
    surfaceVariant = Color(0xFFEBDAC0), onSurfaceVariant = Color(0xFF6B563E),
    surfaceTint = Color(0xFF8D5524), inverseSurface = Color(0xFF4A3928),
    inverseOnSurface = Color(0xFFFBF4E9), inversePrimary = Color(0xFFE8B97C),
    outline = Color(0xFF9C8468), outlineVariant = Color(0xFFD8C4A8), scrim = Color(0xFF000000),
)

private fun colorSchemeFor(palette: String, dark: Boolean, context: Context): ColorScheme {
    // Dynamic color is preserved: it follows the wallpaper on Android 12+ and
    // gracefully falls back to the indigo base on older devices.
    if (palette == PALETTE_DYNAMIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        return if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
    val base = if (dark) DarkBase else LightBase
    val a = accents(palette, dark)
    return base.copy(
        primary = a.primary,
        onPrimary = a.onPrimary,
        primaryContainer = a.primaryContainer,
        onPrimaryContainer = a.onPrimaryContainer,
        secondary = a.secondary,
        tertiary = a.tertiary,
        surfaceTint = a.primary,
    )
}

private val AppTypography = Typography(
    headlineMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 28.sp, lineHeight = 36.sp),
    headlineSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 32.sp),
    titleLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 28.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 16.sp),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/** Theme entry point. Palette choice and light/dark mode are independent:
 * dynamic color is one palette option, not the only path. Eye comfort overrides
 * the palette with a warm scheme. Toggles affect presentation only — never
 * networking, parsing or storage. */
@Composable
fun AppTheme(
    themeMode: String = "system",
    palette: String = PALETTE_DYNAMIC,
    eyeComfort: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val systemDark = isSystemInDarkTheme()
    val dark = when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> systemDark
    }
    val scheme = when {
        eyeComfort && dark -> EyeDark
        eyeComfort -> EyeLight
        else -> colorSchemeFor(palette, dark, context)
    }
    MaterialTheme(colorScheme = scheme, typography = AppTypography, shapes = AppShapes, content = content)
}
