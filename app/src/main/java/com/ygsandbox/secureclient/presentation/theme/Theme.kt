package com.ygsandbox.secureclient.presentation.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AB4F8),
    secondary = Color(0xFF81C995),
    surface = Color(0xFF131316),
    surfaceVariant = Color(0xFF1E1F24),
    onSurface = Color(0xFFE8EAED),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF1A73E8),
    secondary = Color(0xFF188038),
)

/** Eye-comfort palette: warm, low-blue surfaces applied over whichever base
 * scheme is active. Toggleable; it never changes networking or parsing. */
private val EyeDark = darkColorScheme(
    primary = Color(0xFFE8B97C),
    secondary = Color(0xFFD9A879),
    surface = Color(0xFF1A1410),
    surfaceVariant = Color(0xFF2A2018),
    onSurface = Color(0xFFF0E2D0),
)

private val EyeLight = lightColorScheme(
    primary = Color(0xFF8D5524),
    secondary = Color(0xFF7A5C3E),
    surface = Color(0xFFF5E8D5),
    surfaceVariant = Color(0xFFEBDAC0),
    onSurface = Color(0xFF3A2B1C),
)

@Composable
fun AppTheme(
    themeMode: String = "system",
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
        dark && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> dynamicDarkColorScheme(context)
        !dark && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> dynamicLightColorScheme(context)
        dark -> DarkColors
        else -> LightColors
    }

    MaterialTheme(colorScheme = scheme, content = content)
}
