package screen.party.game.local.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val MesclaDarkColorScheme = darkColorScheme(
    primary = AccentCoral,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF4A1926),
    onPrimaryContainer = Color(0xFFFFD9DF),
    secondary = AccentCyan,
    onSecondary = StatusOnAccentDark,
    secondaryContainer = Color(0xFF0B3A4A),
    onSecondaryContainer = Color(0xFFC9F2FF),
    tertiary = AccentAmber,
    onTertiary = StatusOnAccentDark,
    tertiaryContainer = Color(0xFF4A3500),
    onTertiaryContainer = Color(0xFFFFEAB3),
    background = MesclaMidnight,
    onBackground = Color(0xFFF3F5FA),
    surface = MesclaSurfaceDark,
    onSurface = Color(0xFFF3F5FA),
    surfaceVariant = MesclaSurfaceVariantDark,
    onSurfaceVariant = Color(0xFFB4BDD4),
    outline = MesclaBorderDark,
    outlineVariant = Color(0xFF282E42),
    error = StatusDisconnected,
    onError = Color.White
)

private val MesclaLightColorScheme = lightColorScheme(
    primary = Color(0xFFE03156),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE1E7),
    onPrimaryContainer = Color(0xFF4D0014),
    secondary = Color(0xFF0088B8),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD6F4FF),
    onSecondaryContainer = Color(0xFF003247),
    tertiary = Color(0xFFD48800),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFF0C7),
    onTertiaryContainer = Color(0xFF422800),
    background = MesclaAlabaster,
    onBackground = Color(0xFF151924),
    surface = MesclaSurfaceLight,
    onSurface = Color(0xFF151924),
    surfaceVariant = MesclaSurfaceVariantLight,
    onSurfaceVariant = Color(0xFF52586A),
    outline = MesclaBorderLight,
    outlineVariant = Color(0xFFE4E1D9),
    error = Color(0xFFDC2626),
    onError = Color.White
)

val MesclaShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun MesclaTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) MesclaDarkColorScheme else MesclaLightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = AppTypography,
        shapes = MesclaShapes,
        content = content
    )
}
