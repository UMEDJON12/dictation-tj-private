package com.umedjon.dictationtj.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.umedjon.dictationtj.data.AppThemeMode

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF58A6FF),
    onPrimary = Color(0xFF061B33),
    primaryContainer = Color(0xFF16355B),
    onPrimaryContainer = Color(0xFFD6E9FF),
    secondary = Color(0xFF2DD4BF),
    onSecondary = Color(0xFF04221F),
    secondaryContainer = Color(0xFF123B36),
    onSecondaryContainer = Color(0xFFC2F5EC),
    background = Color(0xFF0E1218),
    onBackground = Color(0xFFE6EDF3),
    surface = Color(0xFF131820),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF1B222D),
    onSurfaceVariant = Color(0xFFA7B3C2),
    surfaceContainer = Color(0xFF171D26),
    surfaceContainerHigh = Color(0xFF1F2733),
    surfaceContainerHighest = Color(0xFF273140),
    error = Color(0xFFEF4444),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFF5C1919),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = Color(0xFF364252),
    outlineVariant = Color(0xFF252E3B),
)

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF0B57D0),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3E3FD),
    onPrimaryContainer = Color(0xFF041E49),
    secondary = Color(0xFF0F766E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCCFBF1),
    onSecondaryContainer = Color(0xFF042F2E),
    background = Color(0xFFF6F8FA),
    onBackground = Color(0xFF141920),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF141920),
    surfaceVariant = Color(0xFFEAEFF5),
    onSurfaceVariant = Color(0xFF475467),
    surfaceContainer = Color(0xFFF0F4F8),
    surfaceContainerHigh = Color(0xFFE7ECF2),
    surfaceContainerHighest = Color(0xFFDFE6EE),
    error = Color(0xFFDC2626),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D),
    outline = Color(0xFF8C98A9),
    outlineVariant = Color(0xFFD0D7E2),
)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun DictationTheme(
    themeMode: String,
    content: @Composable () -> Unit,
) {
    val isDark = when (themeMode) {
        AppThemeMode.LIGHT.value -> false
        AppThemeMode.SYSTEM.value -> isSystemInDarkTheme()
        else -> true
    }
    val colorScheme = if (isDark) DarkColorScheme else LightColorScheme
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivity()?.window ?: return@SideEffect
            val barColor = colorScheme.background.toArgb()
            @Suppress("DEPRECATION")
            window.statusBarColor = barColor
            @Suppress("DEPRECATION")
            window.navigationBarColor = barColor
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !isDark
                isAppearanceLightNavigationBars = !isDark
            }
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}
