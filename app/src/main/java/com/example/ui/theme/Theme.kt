package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.example.data.model.AppThemeMode

@Immutable
data class BootUsbSemanticColors(
    val success: Color,
    val successContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val consoleBackground: Color,
    val consoleText: Color
)

private val DarkSemanticColors = BootUsbSemanticColors(
    success = VerifiedGreen,
    successContainer = VerifiedGreenDim,
    warning = CautionAmber,
    warningContainer = CautionAmberDim,
    consoleBackground = Color(0xFF070A0E),
    consoleText = Color(0xFF9AF3E4)
)

private val LightSemanticColors = BootUsbSemanticColors(
    success = GreenLight,
    successContainer = GreenContainerLight,
    warning = AmberLight,
    warningContainer = AmberContainerLight,
    consoleBackground = Color(0xFF0F1722),
    consoleText = Color(0xFF7BEBD8)
)

val LocalSemanticColors = staticCompositionLocalOf { DarkSemanticColors }

private val DarkColorScheme = darkColorScheme(
    primary = SignalTeal,
    onPrimary = SignalTealDeep,
    primaryContainer = SignalTealDim,
    onPrimaryContainer = Color(0xFF7EF7E3),
    secondary = CautionAmber,
    onSecondary = CautionAmberDeep,
    secondaryContainer = CautionAmberDim,
    onSecondaryContainer = Color(0xFFFFD885),
    tertiary = Color(0xFF60A5FA),
    background = ObsidianBackground,
    onBackground = TextPrimaryDark,
    surface = GunmetalSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = SteelSurfaceHigh,
    onSurfaceVariant = TextSecondaryDark,
    surfaceContainerLowest = ObsidianBackground,
    surfaceContainerLow = Color(0xFF10161D),
    surfaceContainer = GunmetalSurface,
    surfaceContainerHigh = SteelSurfaceHigh,
    surfaceContainerHighest = SteelSurfaceHighest,
    outline = HairlineDark,
    outlineVariant = Color(0xFF1F2A37),
    error = SafetyRed,
    onError = Color(0xFF2B0608),
    errorContainer = SafetyRedDim,
    onErrorContainer = Color(0xFFFFB4B7)
)

private val LightColorScheme = lightColorScheme(
    primary = TealLight,
    onPrimary = Color.White,
    primaryContainer = TealContainerLight,
    onPrimaryContainer = Color(0xFF00201B),
    secondary = AmberLight,
    onSecondary = Color.White,
    secondaryContainer = AmberContainerLight,
    onSecondaryContainer = Color(0xFF331D00),
    tertiary = Color(0xFF2563EB),
    background = IceBackground,
    onBackground = TextPrimaryLight,
    surface = PureSurface,
    onSurface = TextPrimaryLight,
    surfaceVariant = SoftSteelSurface,
    onSurfaceVariant = TextSecondaryLight,
    surfaceContainerLowest = PureSurface,
    surfaceContainerLow = Color(0xFFF8FAFC),
    surfaceContainer = PureSurface,
    surfaceContainerHigh = SoftSteelSurface,
    surfaceContainerHighest = SoftSteelSurfaceHigh,
    outline = HairlineLight,
    outlineVariant = Color(0xFFE0E8F1),
    error = RedLight,
    onError = Color.White,
    errorContainer = RedContainerLight,
    onErrorContainer = Color(0xFF410002)
)

private val BootUsbShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun BootUsbTheme(
    themeMode: AppThemeMode = AppThemeMode.DARK,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        AppThemeMode.DARK -> true
        AppThemeMode.LIGHT -> false
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val semantic = if (darkTheme) DarkSemanticColors else LightSemanticColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    CompositionLocalProvider(LocalSemanticColors provides semantic) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = BootUsbTypography,
            shapes = BootUsbShapes,
            content = content
        )
    }
}
