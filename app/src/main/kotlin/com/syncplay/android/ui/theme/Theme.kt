package com.syncplay.android.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// A curated palette rather than Material You dynamic colour. A media player is a branded,
// mostly-dark surface that sits behind video: letting the wallpaper retint the controls
// would undermine both the identity and the contrast the overlay depends on.

private val Indigo = Color(0xFF7C8CFF)
private val IndigoBright = Color(0xFF9AA6FF)
private val IndigoDeep = Color(0xFF4B5BD6)

private val DarkColors = darkColorScheme(
    primary = Indigo,
    onPrimary = Color(0xFF0A0C18),
    primaryContainer = IndigoDeep,
    onPrimaryContainer = Color(0xFFE6E9FF),
    secondary = Color(0xFF8FD3C4),
    onSecondary = Color(0xFF06231D),
    background = Color(0xFF0A0A0E),
    onBackground = Color(0xFFECEDF4),
    surface = Color(0xFF121218),
    onSurface = Color(0xFFECEDF4),
    surfaceVariant = Color(0xFF1E1E27),
    onSurfaceVariant = Color(0xFFA9ACBE),
    surfaceContainer = Color(0xFF17171F),
    surfaceContainerHigh = Color(0xFF20202A),
    surfaceContainerHighest = Color(0xFF272733),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF2A0000),
    outline = Color(0xFF3A3A49),
    outlineVariant = Color(0xFF2A2A36),
)

private val LightColors = lightColorScheme(
    primary = IndigoDeep,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDDE1FF),
    onPrimaryContainer = Color(0xFF0A1050),
    secondary = Color(0xFF276A5D),
    background = Color(0xFFF7F8FC),
    onBackground = Color(0xFF14151C),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF14151C),
    surfaceVariant = Color(0xFFE9EBF3),
    onSurfaceVariant = Color(0xFF5A5D6B),
    error = Color(0xFFC62828),
    outline = Color(0xFFC3C6D4),
)

/**
 * Status colours for the sync indicator. Deliberately outside the colour scheme: these
 * signal state and must not shift with the theme, the way a decorative accent may.
 */
object SyncColors {
    val Synced = Color(0xFF3DD68C)
    val Drifting = Color(0xFFF5B544)
    val Resyncing = Color(0xFFFF7A5C)
    val Idle = Color(0xFF8A8C9B)
}

/** Shared overlay values for the player, where content sits directly on video. */
object PlayerScrim {
    /** Top scrim: strongest at the very top, clear by roughly a third down. */
    val Top = Brush.verticalGradient(
        0f to Color.Black.copy(alpha = 0.78f),
        0.55f to Color.Black.copy(alpha = 0.30f),
        1f to Color.Transparent,
    )

    /** Bottom scrim, weighted more heavily since the transport controls live there. */
    val Bottom = Brush.verticalGradient(
        0f to Color.Transparent,
        0.40f to Color.Black.copy(alpha = 0.42f),
        1f to Color.Black.copy(alpha = 0.88f),
    )

    /** Dim applied behind centre controls so a bright frame cannot wash them out. */
    val CenterDim = Color.Black.copy(alpha = 0.22f)

    /** Background for floating pills (sync chip, gesture HUD, banners). */
    val Pill = Color(0xFF000000).copy(alpha = 0.62f)
}

private val AppTypography = Typography(
    displaySmall = TextStyle(fontSize = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    headlineMedium = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontSize = 14.5.sp, lineHeight = 21.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.5.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun SyncPlayTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = AppTypography,
        shapes = AppShapes,
        content = content,
    )
}
