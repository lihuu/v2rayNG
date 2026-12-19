package com.v2ray.ang.ui.mobile.compose

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.AppNotificationManager
import com.v2ray.ang.handler.MmkvManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Locked Emerald Minimal Utility design tokens from DESIGN.md.
 */
data class EmeraldPalette(
    val canvas: Color,
    val surface: Color,
    val inset: Color,
    val border: Color,
    val divider: Color,
    val primary: Color,
    val primarySolid: Color,
    val primaryText: Color,
    val primaryGlow: Color,
    val primarySoft: Color,
    val primaryBorder: Color,
    val primaryPill: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val warnSoft: Color,
    val warnText: Color,
    val dangerSoft: Color,
    val dangerText: Color,
    val darkPill: Color,
    val darkPillText: Color,
)

private val EmeraldLightPalette = EmeraldPalette(
    canvas = Color(0xFFF4F7F6),
    surface = Color(0xFFFFFFFF),
    inset = Color(0xFFEEF3F1),
    border = Color(0xFFE5EBE8),
    divider = Color(0xFFEEF3F1),
    primary = Color(0xFF059669),
    primarySolid = Color(0xFF047857),
    primaryText = Color(0xFF065F46),
    primaryGlow = Color(0xFF10B981),
    primarySoft = Color(0xFFECFDF5),
    primaryBorder = Color(0xFFA7F3D0),
    primaryPill = Color(0xFFD1FAE5),
    textPrimary = Color(0xFF0F172A),
    textSecondary = Color(0xFF475569),
    textMuted = Color(0xFF5B697C),
    warnSoft = Color(0xFFFEF3C7),
    warnText = Color(0xFF92400E),
    dangerSoft = Color(0xFFFFF1F2),
    dangerText = Color(0xFFBE123C),
    darkPill = Color(0xFF0F172A),
    darkPillText = Color(0xFFFFFFFF),
)

private val EmeraldDarkPalette = EmeraldPalette(
    canvas = Color(0xFF0E1412),
    surface = Color(0xFF17201C),
    inset = Color(0xFF202C27),
    border = Color(0xFF273530),
    divider = Color(0xFF222F2A),
    primary = Color(0xFF34D399),
    primarySolid = Color(0xFF059669),
    primaryText = Color(0xFF34D399),
    primaryGlow = Color(0xFF10B981),
    primarySoft = Color(0xFF133025),
    primaryBorder = Color(0xFF1F5C44),
    primaryPill = Color(0xFF174031),
    textPrimary = Color(0xFFECF2EF),
    textSecondary = Color(0xFFA3B3AC),
    textMuted = Color(0xFF889A92),
    warnSoft = Color(0xFF3B2C11),
    warnText = Color(0xFFFBBF24),
    dangerSoft = Color(0xFF3B1620),
    dangerText = Color(0xFFFB7185),
    darkPill = Color(0xFFECF2EF),
    darkPillText = Color(0xFF0E1412),
)

object EmeraldSpacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 20.dp
    val xxl = 24.dp
}

object EmeraldRadii {
    val tile = 11.dp
    val input = 14.dp
    val navPill = 16.dp
    val cardSm = 18.dp
    val card = 20.dp
    val pill = 999.dp
}

object EmeraldElevation {
    val Card = 0.dp
    val FloatingBar = 6.dp
    val Hero = 12.dp
}

val EmeraldShapes = Shapes(
    small = RoundedCornerShape(EmeraldRadii.tile),
    medium = RoundedCornerShape(EmeraldRadii.input),
    large = RoundedCornerShape(EmeraldRadii.cardSm),
    extraLarge = RoundedCornerShape(EmeraldRadii.card),
)

val EmeraldTypography = Typography(
    headlineSmall = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Bold, lineHeight = 31.sp, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold, lineHeight = 26.sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Bold, lineHeight = 22.sp),
    titleSmall = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold, lineHeight = 16.sp, letterSpacing = 0.3.sp),
    bodyLarge = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Normal, lineHeight = 21.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Normal, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Normal, lineHeight = 18.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, lineHeight = 14.sp),
)

@Composable
fun emeraldSwitchColors(): SwitchColors {
    val em = LocalEmeraldPalette.current
    return SwitchDefaults.colors(
        checkedThumbColor = Color.White,
        checkedTrackColor = em.primarySolid,
        checkedBorderColor = em.primarySolid,
        uncheckedThumbColor = em.textSecondary,
        uncheckedTrackColor = em.inset,
        uncheckedBorderColor = em.border,
    )
}

val LocalEmeraldPalette = compositionLocalOf { EmeraldLightPalette }

private val LightColor = lightColorScheme(
    primary = EmeraldLightPalette.primarySolid,
    onPrimary = Color.White,
    primaryContainer = EmeraldLightPalette.primaryPill,
    onPrimaryContainer = EmeraldLightPalette.primaryText,
    secondary = EmeraldLightPalette.primary,
    onSecondary = Color.White,
    secondaryContainer = EmeraldLightPalette.primarySoft,
    onSecondaryContainer = EmeraldLightPalette.primaryText,
    tertiary = EmeraldLightPalette.primaryGlow,
    onTertiary = Color.White,
    tertiaryContainer = EmeraldLightPalette.primarySoft,
    onTertiaryContainer = EmeraldLightPalette.primaryText,
    error = EmeraldLightPalette.dangerText,
    errorContainer = EmeraldLightPalette.dangerSoft,
    onError = Color.White,
    onErrorContainer = EmeraldLightPalette.dangerText,
    background = EmeraldLightPalette.canvas,
    onBackground = EmeraldLightPalette.textPrimary,
    surface = EmeraldLightPalette.surface,
    onSurface = EmeraldLightPalette.textPrimary,
    surfaceVariant = EmeraldLightPalette.inset,
    onSurfaceVariant = EmeraldLightPalette.textSecondary,
    outline = EmeraldLightPalette.textMuted,
    outlineVariant = EmeraldLightPalette.border,
    inverseSurface = EmeraldLightPalette.darkPill,
    inverseOnSurface = Color(0xFFF8FAFC),
    inversePrimary = Color(0xFF6EE7B7),
    scrim = EmeraldLightPalette.textPrimary,
    surfaceTint = EmeraldLightPalette.primary,
    surfaceContainerLowest = EmeraldLightPalette.surface,
    surfaceContainerLow = EmeraldLightPalette.canvas,
    surfaceContainer = EmeraldLightPalette.surface,
    surfaceContainerHigh = EmeraldLightPalette.inset,
    surfaceContainerHighest = EmeraldLightPalette.inset,
)

private val DarkColor = darkColorScheme(
    primary = EmeraldDarkPalette.primary,
    onPrimary = Color(0xFF052E1F),
    primaryContainer = EmeraldDarkPalette.primarySoft,
    onPrimaryContainer = Color(0xFFA7F3D0),
    secondary = EmeraldDarkPalette.primary,
    onSecondary = Color(0xFF052E1F),
    secondaryContainer = EmeraldDarkPalette.primarySoft,
    onSecondaryContainer = Color(0xFFA7F3D0),
    tertiary = EmeraldDarkPalette.primaryGlow,
    onTertiary = Color(0xFF052E1F),
    tertiaryContainer = EmeraldDarkPalette.primarySoft,
    onTertiaryContainer = Color(0xFFA7F3D0),
    error = EmeraldDarkPalette.dangerText,
    errorContainer = EmeraldDarkPalette.dangerSoft,
    onError = Color(0xFF4C0519),
    onErrorContainer = Color(0xFFFECDD3),
    background = EmeraldDarkPalette.canvas,
    onBackground = EmeraldDarkPalette.textPrimary,
    surface = EmeraldDarkPalette.surface,
    onSurface = EmeraldDarkPalette.textPrimary,
    surfaceVariant = EmeraldDarkPalette.inset,
    onSurfaceVariant = EmeraldDarkPalette.textSecondary,
    outline = EmeraldDarkPalette.textMuted,
    outlineVariant = EmeraldDarkPalette.border,
    inverseSurface = EmeraldDarkPalette.textPrimary,
    inverseOnSurface = EmeraldDarkPalette.canvas,
    inversePrimary = Color(0xFF059669),
    scrim = Color.Black,
    surfaceTint = EmeraldDarkPalette.primary,
    surfaceContainerLowest = EmeraldDarkPalette.surface,
    surfaceContainerLow = EmeraldDarkPalette.canvas,
    surfaceContainer = EmeraldDarkPalette.surface,
    surfaceContainerHigh = EmeraldDarkPalette.inset,
    surfaceContainerHighest = EmeraldDarkPalette.inset,
)

// Semantic color aliases kept compatible across existing screens
val colorPing = Color(0xFF059669)
val colorPingWarn = Color(0xFFB45309)
val colorPingRed = Color(0xFFBE123C)
val colorConfigType = Color(0xFF334155)
val colorFabActive = Color(0xFF047857)
val colorFabInactiveLight = Color(0xFF94A3B8)
val colorFabInactiveDark = Color(0xFF475569)
val dividerColorLight = Color(0xFFE5EBE8)
val dividerColorDark = Color(0xFF273530)

object ThemeManager {
    // Default to Light ("1") to match the approved Stitch Emerald Minimal design unless user chooses otherwise.
    private val _themeMode = MutableStateFlow(
        MmkvManager.decodeSettingsString(AppConfig.PREF_UI_MODE_NIGHT, "1") ?: "1"
    )
    val themeMode: StateFlow<String> = _themeMode.asStateFlow()

    // Default to false so the locked Emerald Minimal palette is always applied unless user opts in.
    private val _dynamicColorEnabled = MutableStateFlow(
        MmkvManager.decodeSettingsBool(AppConfig.PREF_DYNAMIC_COLOR, false)
    )
    val dynamicColorEnabled: StateFlow<Boolean> = _dynamicColorEnabled.asStateFlow()

    fun setThemeMode(mode: String) {
        MmkvManager.encodeSettings(AppConfig.PREF_UI_MODE_NIGHT, mode)
        _themeMode.value = mode
    }

    fun setDynamicColorEnabled(enabled: Boolean) {
        MmkvManager.encodeSettings(AppConfig.PREF_DYNAMIC_COLOR, enabled)
        _dynamicColorEnabled.value = enabled
    }

    fun refresh() {
        _themeMode.value =
            MmkvManager.decodeSettingsString(AppConfig.PREF_UI_MODE_NIGHT, "1") ?: "1"
        _dynamicColorEnabled.value =
            MmkvManager.decodeSettingsBool(AppConfig.PREF_DYNAMIC_COLOR, false)
    }
}

@Composable
fun resolveDarkTheme(): Boolean {
    val mode by ThemeManager.themeMode.collectAsState()
    return when (mode) {
        "2" -> true
        "0" -> isSystemInDarkTheme()
        else -> false
    }
}

val LocalDarkTheme = compositionLocalOf { false }

@Composable
fun AppTheme(
    darkTheme: Boolean = resolveDarkTheme(),
    content: @Composable () -> Unit
) {
    val dynamicColor by ThemeManager.dynamicColorEnabled.collectAsState()
    val context = LocalContext.current
    val palette = if (darkTheme) EmeraldDarkPalette else EmeraldLightPalette
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColor
        else -> LightColor
    }
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val activity = view.context as? Activity ?: return@SideEffect
            val window = activity.window
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    CompositionLocalProvider(
        LocalDarkTheme provides darkTheme,
        LocalEmeraldPalette provides palette,
        LocalAppNotification provides AppNotificationManager
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = EmeraldTypography,
            shapes = EmeraldShapes,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                AppNotificationBridge()
                content()
            }
        }
    }
}
