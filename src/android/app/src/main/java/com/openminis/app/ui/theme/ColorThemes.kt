package com.openminis.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * [m3e-color-themes] User-selectable Material 3 Expressive color themes.
 *
 * Every palette is a complete M3 tonal scheme (all 7 surface-container tiers
 * filled) following the same Expressive principle as the default Cobalt theme:
 * a lightly tinted canvas (`background`/`surface`) with crisp
 * `surfaceContainerLowest` cards on top, so segmented groups lift without
 * hairline borders. Persisted as [id] under `KEY_COLOR_THEME`.
 */
enum class MinisColorTheme(val id: Int) {
    /** Default: electric cobalt-iris primary, slate secondary, plum tertiary. */
    COBALT(0),

    /** Warm "Sunset": terracotta-ember primary, clay secondary, honey-gold tertiary. */
    WARM(1),

    /** Warm "Rose": rosewood-coral primary, dusty mauve secondary, amber tertiary. */
    ROSE(2);

    companion object {
        fun fromId(id: Int): MinisColorTheme = entries.firstOrNull { it.id == id } ?: COBALT
    }
}

/** Resolves the static (non-dynamic) [ColorScheme] for a theme + brightness. */
fun colorSchemeFor(theme: MinisColorTheme, dark: Boolean): ColorScheme = when (theme) {
    MinisColorTheme.COBALT -> if (dark) cobaltDarkScheme() else cobaltLightScheme()
    MinisColorTheme.WARM -> if (dark) WarmDarkColorScheme else WarmLightColorScheme
    MinisColorTheme.ROSE -> if (dark) RoseDarkColorScheme else RoseLightColorScheme
}

// ── Warm · Sunset ────────────────────────────────────────────────────────────

private val WarmLightColorScheme = lightColorScheme(
    primary = Color(0xFF9C4A1F),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDBCB),
    onPrimaryContainer = Color(0xFF351000),
    inversePrimary = Color(0xFFFFB691),
    secondary = Color(0xFF77574A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFFDBCE),
    onSecondaryContainer = Color(0xFF2C160C),
    tertiary = Color(0xFF6B5E10),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF5E388),
    onTertiaryContainer = Color(0xFF201C00),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFBF0EA),
    onBackground = Color(0xFF221A16),
    surface = Color(0xFFFBF0EA),
    onSurface = Color(0xFF221A16),
    surfaceVariant = Color(0xFFF4DED5),
    onSurfaceVariant = Color(0xFF52443D),
    surfaceDim = Color(0xFFE8D7CF),
    surfaceBright = Color(0xFFFFF8F5),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFF4EF),
    surfaceContainer = Color(0xFFF8E9E2),
    surfaceContainerHigh = Color(0xFFF3E2DA),
    surfaceContainerHighest = Color(0xFFEDDBD2),
    outline = Color(0xFF85736B),
    outlineVariant = Color(0xFFD7C2B9),
    inverseSurface = Color(0xFF382E2A),
    inverseOnSurface = Color(0xFFFFEDE6),
    scrim = Color(0xFF000000),
)

private val WarmDarkColorScheme = darkColorScheme(
    primary = Color(0xFFFFB691),
    onPrimary = Color(0xFF552100),
    primaryContainer = Color(0xFF7B3209),
    onPrimaryContainer = Color(0xFFFFDBCB),
    inversePrimary = Color(0xFF9C4A1F),
    secondary = Color(0xFFE7BDAE),
    onSecondary = Color(0xFF442A1F),
    secondaryContainer = Color(0xFF5D4034),
    onSecondaryContainer = Color(0xFFFFDBCE),
    tertiary = Color(0xFFD8C76F),
    onTertiary = Color(0xFF383000),
    tertiaryContainer = Color(0xFF524600),
    onTertiaryContainer = Color(0xFFF5E388),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF1A120E),
    onBackground = Color(0xFFF0DFD7),
    surface = Color(0xFF1A120E),
    onSurface = Color(0xFFF0DFD7),
    surfaceVariant = Color(0xFF52443D),
    onSurfaceVariant = Color(0xFFD7C2B9),
    surfaceDim = Color(0xFF1A120E),
    surfaceBright = Color(0xFF423732),
    surfaceContainerLowest = Color(0xFF140C09),
    surfaceContainerLow = Color(0xFF221A16),
    surfaceContainer = Color(0xFF271E1A),
    surfaceContainerHigh = Color(0xFF322824),
    surfaceContainerHighest = Color(0xFF3D332E),
    outline = Color(0xFFA08D85),
    outlineVariant = Color(0xFF52443D),
    inverseSurface = Color(0xFFF0DFD7),
    inverseOnSurface = Color(0xFF382E2A),
    scrim = Color(0xFF000000),
)

// ── Warm · Rose ──────────────────────────────────────────────────────────────

private val RoseLightColorScheme = lightColorScheme(
    primary = Color(0xFF9A4058),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFD9DF),
    onPrimaryContainer = Color(0xFF3F0018),
    inversePrimary = Color(0xFFFFB1C1),
    secondary = Color(0xFF75565C),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFFD9DF),
    onSecondaryContainer = Color(0xFF2B151A),
    tertiary = Color(0xFF7B5733),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFDCBE),
    onTertiaryContainer = Color(0xFF2C1600),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFBEEF0),
    onBackground = Color(0xFF22191B),
    surface = Color(0xFFFBEEF0),
    onSurface = Color(0xFF22191B),
    surfaceVariant = Color(0xFFF3DDE0),
    onSurfaceVariant = Color(0xFF524346),
    surfaceDim = Color(0xFFE7D6D8),
    surfaceBright = Color(0xFFFFF8F7),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFF3F4),
    surfaceContainer = Color(0xFFF8E8EA),
    surfaceContainerHigh = Color(0xFFF3E1E4),
    surfaceContainerHighest = Color(0xFFEDDBDE),
    outline = Color(0xFF847376),
    outlineVariant = Color(0xFFD6C2C4),
    inverseSurface = Color(0xFF382E30),
    inverseOnSurface = Color(0xFFFEEDEE),
    scrim = Color(0xFF000000),
)

private val RoseDarkColorScheme = darkColorScheme(
    primary = Color(0xFFFFB1C1),
    onPrimary = Color(0xFF5E112B),
    primaryContainer = Color(0xFF7C2941),
    onPrimaryContainer = Color(0xFFFFD9DF),
    inversePrimary = Color(0xFF9A4058),
    secondary = Color(0xFFE4BDC3),
    onSecondary = Color(0xFF43292E),
    secondaryContainer = Color(0xFF5C3F44),
    onSecondaryContainer = Color(0xFFFFD9DF),
    tertiary = Color(0xFFEFBD94),
    onTertiary = Color(0xFF48290A),
    tertiaryContainer = Color(0xFF61401E),
    onTertiaryContainer = Color(0xFFFFDCBE),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF191113),
    onBackground = Color(0xFFEFDEE1),
    surface = Color(0xFF191113),
    onSurface = Color(0xFFEFDEE1),
    surfaceVariant = Color(0xFF524346),
    onSurfaceVariant = Color(0xFFD6C2C4),
    surfaceDim = Color(0xFF191113),
    surfaceBright = Color(0xFF413738),
    surfaceContainerLowest = Color(0xFF140C0E),
    surfaceContainerLow = Color(0xFF22191B),
    surfaceContainer = Color(0xFF261D1F),
    surfaceContainerHigh = Color(0xFF312829),
    surfaceContainerHighest = Color(0xFF3C3234),
    outline = Color(0xFF9F8C8F),
    outlineVariant = Color(0xFF524346),
    inverseSurface = Color(0xFFEFDEE1),
    inverseOnSurface = Color(0xFF382E30),
    scrim = Color(0xFF000000),
)
