package com.openminis.app.ui.theme

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ============================================================================
// Google Material 3 Expressive Color System
// Signature palette: Electric Cobalt-Iris primary + Cool Slate secondary +
// Plum-Orchid tertiary + full 7-tier tonal surface container ramp.
// ============================================================================

private val ExpressiveLightColorScheme = lightColorScheme(
    primary = Color(0xFF2956D8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE3FF),
    onPrimaryContainer = Color(0xFF00164E),
    inversePrimary = Color(0xFFB5C4FF),
    secondary = Color(0xFF475D82),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDCE4F8),
    onSecondaryContainer = Color(0xFF10203E),
    tertiary = Color(0xFF7D4970),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD8F0),
    onTertiaryContainer = Color(0xFF330A2B),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    // Tinted cool-mist Expressive canvas so pure white surfaceContainerLowest
    // segmented cards pop cleanly with zero hairline borders.
    background = Color(0xFFEEF1F9),
    onBackground = Color(0xFF171B23),
    surface = Color(0xFFEEF1F9),
    onSurface = Color(0xFF171B23),
    surfaceVariant = Color(0xFFDFE3F0),
    onSurfaceVariant = Color(0xFF444856),
    surfaceDim = Color(0xFFD6DAE6),
    surfaceBright = Color(0xFFFCFDFE),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF6F8FD),
    surfaceContainer = Color(0xFFE6EBF6),
    surfaceContainerHigh = Color(0xFFDCE2F1),
    surfaceContainerHighest = Color(0xFFD2D9EC),
    outline = Color(0xFF747886),
    outlineVariant = Color(0xFFC4C8D8),
    inverseSurface = Color(0xFF2C3039),
    inverseOnSurface = Color(0xFFEEF0FA),
    scrim = Color(0xFF000000),
)

private val ExpressiveDarkColorScheme = darkColorScheme(
    primary = Color(0xFFB5C4FF),
    onPrimary = Color(0xFF00287D),
    primaryContainer = Color(0xFF1E3FA8),
    onPrimaryContainer = Color(0xFFDCE3FF),
    inversePrimary = Color(0xFF2956D8),
    secondary = Color(0xFFB8C6EA),
    onSecondary = Color(0xFF22304F),
    secondaryContainer = Color(0xFF303F5F),
    onSecondaryContainer = Color(0xFFDCE4F8),
    tertiary = Color(0xFFEDB4DD),
    onTertiary = Color(0xFF4A1B40),
    tertiaryContainer = Color(0xFF633258),
    onTertiaryContainer = Color(0xFFFFD8F0),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0D1119),
    onBackground = Color(0xFFE3E6F0),
    surface = Color(0xFF0D1119),
    onSurface = Color(0xFFE3E6F0),
    surfaceVariant = Color(0xFF434754),
    onSurfaceVariant = Color(0xFFC2C6D6),
    surfaceDim = Color(0xFF0D1119),
    surfaceBright = Color(0xFF343946),
    surfaceContainerLowest = Color(0xFF080B12),
    surfaceContainerLow = Color(0xFF171C27),
    surfaceContainer = Color(0xFF1D2331),
    surfaceContainerHigh = Color(0xFF262D3E),
    surfaceContainerHighest = Color(0xFF31394E),
    outline = Color(0xFF8D91A0),
    outlineVariant = Color(0xFF434754),
    inverseSurface = Color(0xFFE3E6F0),
    inverseOnSurface = Color(0xFF2C3039),
    scrim = Color(0xFF000000),
)

/**
 * Primary Material 3 Expressive lifted card surface:
 * pure crisp white on the tinted light canvas, elevated tonal slate in dark mode.
 */
@Composable
@ReadOnlyComposable
fun expressiveCardColor(): Color =
    if (ChatColors.isDark) MaterialTheme.colorScheme.surfaceContainerLow
    else MaterialTheme.colorScheme.surfaceContainerLowest

/**
 * Expressive elevated chrome color for circular top-bar buttons, search bars,
 * and floating docks that sit directly over the tinted page canvas.
 */
@Composable
@ReadOnlyComposable
fun expressiveChromeColor(): Color =
    if (ChatColors.isDark) MaterialTheme.colorScheme.surfaceContainerHigh
    else MaterialTheme.colorScheme.surfaceContainerLowest

/** Default Cobalt theme schemes, exposed to [colorSchemeFor]. */
internal fun cobaltLightScheme(): androidx.compose.material3.ColorScheme = ExpressiveLightColorScheme
internal fun cobaltDarkScheme(): androidx.compose.material3.ColorScheme = ExpressiveDarkColorScheme

/** Expressive primary FAB container color (replaces legacy iOS warm beige). */
@Composable
fun minisFabColor(): Color = MaterialTheme.colorScheme.primaryContainer

// ============================================================================
// Material 3 Expressive Shape Architecture & Articulated Group Helpers
// ============================================================================

/**
 * Full M3 Expressive corner scale (adds largeIncreased / extraLargeIncreased /
 * extraExtraLarge). New UI should read `MaterialTheme.shapes.*` instead of
 * hard-coding `RoundedCornerShape(N.dp)`.
 */
val ExpressiveShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
    largeIncreased = RoundedCornerShape(24.dp),
    extraLargeIncreased = RoundedCornerShape(32.dp),
    extraExtraLarge = RoundedCornerShape(48.dp),
)

object ExpressiveTokens {
    /** Outer corners of a segmented (articulated) group — M3E list group. */
    val OuterGroupRadius = 24.dp
    /** Inner corners between connected segments. */
    val InnerGroupRadius = 6.dp
    /** Gap between connected segments. */
    val GroupItemGap = 2.dp
    val BentoCornerRadius = 28.dp
    val SheetTopRadius = 28.dp
    val PillCornerRadius = 999.dp

    // --- Chat layout tokens (shared by the redesigned chat surface) ---
    /** Max readable width of the transcript & composer on wide windows. */
    val ChatContentMaxWidth = 840.dp
    /** Horizontal gutter of the transcript and the composer dock. */
    val ChatGutter = 16.dp
    /** Corner radius of the floating composer dock. */
    val ComposerRadius = 28.dp
    /** Corner radius of message bubbles / cards in the transcript. */
    val BubbleRadius = 24.dp
    /** Small "tail" corner of a message bubble. */
    val BubbleTailRadius = 6.dp
}

/**
 * Computes the signature Material 3 Expressive articulated card shape for item [index]
 * inside a vertical segmented stack of [count] items:
 * - Single item: 26dp all around
 * - First item:  26dp top, 6dp bottom
 * - Middle item: 6dp all around
 * - Last item:   6dp top, 26dp bottom
 */
fun articulatedItemShape(
    index: Int,
    count: Int,
    outerRadius: Dp = ExpressiveTokens.OuterGroupRadius,
    innerRadius: Dp = ExpressiveTokens.InnerGroupRadius,
): RoundedCornerShape {
    if (count <= 1) return RoundedCornerShape(outerRadius)
    return when (index) {
        0 -> RoundedCornerShape(
            topStart = outerRadius,
            topEnd = outerRadius,
            bottomStart = innerRadius,
            bottomEnd = innerRadius,
        )
        count - 1 -> RoundedCornerShape(
            topStart = innerRadius,
            topEnd = innerRadius,
            bottomStart = outerRadius,
            bottomEnd = outerRadius,
        )
        else -> RoundedCornerShape(innerRadius)
    }
}

/**
 * Returns a distinctive Material 3 Expressive polygon [Shape] for category badges,
 * avatars, and hero accents using [MaterialShapes].
 */
@Composable
fun expressivePolygonShape(seed: Int): Shape {
    val polygon = when (seed.mod(8)) {
        0 -> MaterialShapes.Sunny
        1 -> MaterialShapes.Cookie9Sided
        2 -> MaterialShapes.Clover4Leaf
        3 -> MaterialShapes.Pentagon
        4 -> MaterialShapes.SoftBurst
        5 -> MaterialShapes.Cookie12Sided
        6 -> MaterialShapes.Arch
        else -> MaterialShapes.Gem
    }
    return polygon.toShape()
}

/**
 * Material 3 Expressive loading indicator.
 *
 * Delegates to the official `androidx.compose.material3.LoadingIndicator` (the
 * morphing-polygon M3 Expressive spinner). When the system animator duration
 * scale is 0 ("Remove animations" / battery saver on some OEMs) infinite
 * transitions would spin a frame loop for nothing, so we fall back to a static
 * Sunny badge + arc drawn in a single GPU layer — the same zero-recomposition
 * fallback the previous hand-rolled indicator used.
 */
@Composable
fun ExpressiveLoadingIndicator(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    val context = LocalContext.current
    val animationsDisabled = remember(context) {
        runCatching {
            android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    }
    if (!animationsDisabled) {
        LoadingIndicator(modifier = modifier, color = color)
        return
    }
    val containerTint = remember(color) { color.copy(alpha = 0.22f) }
    val cachedSide = remember { floatArrayOf(-1f) }
    val cachedPath = remember { arrayOf<androidx.compose.ui.graphics.Path?>(null) }
    Canvas(modifier = modifier.graphicsLayer()) {
        val side = size.minDimension * 0.94f
        if (side > 1f) {
            if (cachedPath[0] == null || cachedSide[0] != side) {
                cachedSide[0] = side
                cachedPath[0] = MaterialShapes.Sunny.buildScaledComposePath(side, side)
            }
            val badgePath = cachedPath[0]
            if (badgePath != null && !badgePath.isEmpty) {
                withTransform({
                    translate(left = (size.width - side) * 0.5f, top = (size.height - side) * 0.5f)
                }) { drawPath(path = badgePath, color = containerTint) }
            }
        }
        val arcSide = size.minDimension * 0.64f
        if (arcSide > 2f) {
            val strokePx = (size.minDimension * 0.14f).coerceIn(1.75.dp.toPx(), 3.5.dp.toPx())
            val arcDiameter = (arcSide - strokePx).coerceAtLeast(1f)
            drawArc(
                color = color,
                startAngle = -90f,
                sweepAngle = 255f,
                useCenter = false,
                topLeft = Offset((size.width - arcDiameter) * 0.5f, (size.height - arcDiameter) * 0.5f),
                size = Size(arcDiameter, arcDiameter),
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
        }
    }
}

// ============================================================================
// Material 3 Expressive Editorial Typography Architecture
// High-contrast display/headline hierarchy with tight negative tracking,
// confident semi-bold titles/labels, and generous readable body leading.
// ============================================================================

private val ExpressiveBaseTypography = Typography(
    displayLarge = TextStyle(
        fontSize = 54.sp,
        lineHeight = 60.sp,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = (-1.2).sp,
    ),
    displayMedium = TextStyle(
        fontSize = 42.sp,
        lineHeight = 48.sp,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = (-0.8).sp,
    ),
    displaySmall = TextStyle(
        fontSize = 34.sp,
        lineHeight = 40.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.5).sp,
    ),
    headlineLarge = TextStyle(
        fontSize = 30.sp,
        lineHeight = 36.sp,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = (-0.5).sp,
    ),
    headlineMedium = TextStyle(
        fontSize = 25.sp,
        lineHeight = 31.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.3).sp,
    ),
    headlineSmall = TextStyle(
        fontSize = 21.sp,
        lineHeight = 27.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp,
    ),
    titleLarge = TextStyle(
        fontSize = 19.sp,
        lineHeight = 25.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.15).sp,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.05.sp,
    ),
    bodyLarge = TextStyle(
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.1.sp,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.15.sp,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.2.sp,
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.25.sp,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.35.sp,
    ),
)

@Composable
fun MinisTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    fontScale: Float = 1f,
    dynamicColor: Boolean = false,
    colorTheme: MinisColorTheme = MinisColorTheme.COBALT,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) {
                dynamicDarkColorScheme(context)
            } else {
                // Anchor light Material You canvas on surfaceContainer so pure white
                // surfaceContainerLowest segmented cards retain crisp M3 Expressive lift.
                val dyn = dynamicLightColorScheme(context)
                dyn.copy(
                    background = dyn.surfaceContainer,
                    surface = dyn.surfaceContainer,
                )
            }
        }
        else -> colorSchemeFor(colorTheme, darkTheme)
    }
    val typography = scaledExpressiveTypography(fontScale)
    val chatPalette = expressiveChatPalette(colorScheme, darkTheme)

    MaterialExpressiveTheme(
        colorScheme = colorScheme,
        motionScheme = MotionScheme.expressive(),
        shapes = ExpressiveShapes,
        typography = typography,
    ) {
        CompositionLocalProvider(LocalChatPalette provides chatPalette, content = content)
    }
}

private fun TextStyle.scale(factor: Float): TextStyle =
    if (factor == 1f) this else copy(
        fontSize = fontSize * factor,
        lineHeight = lineHeight * factor,
    )

/** M3 Expressive "emphasized" companion style: one weight step heavier. */
private fun TextStyle.emphasized(): TextStyle {
    val w = (fontWeight ?: FontWeight.Normal).weight
    return copy(fontWeight = FontWeight((w + 200).coerceAtMost(900)))
}

private fun scaledExpressiveTypography(factor: Float): Typography {
    val b = ExpressiveBaseTypography
    val dl = b.displayLarge.scale(factor)
    val dm = b.displayMedium.scale(factor)
    val ds = b.displaySmall.scale(factor)
    val hl = b.headlineLarge.scale(factor)
    val hm = b.headlineMedium.scale(factor)
    val hs = b.headlineSmall.scale(factor)
    val tl = b.titleLarge.scale(factor)
    val tm = b.titleMedium.scale(factor)
    val ts = b.titleSmall.scale(factor)
    val bl = b.bodyLarge.scale(factor)
    val bm = b.bodyMedium.scale(factor)
    val bs = b.bodySmall.scale(factor)
    val ll = b.labelLarge.scale(factor)
    val lm = b.labelMedium.scale(factor)
    val ls = b.labelSmall.scale(factor)
    return Typography(
        displayLarge = dl, displayMedium = dm, displaySmall = ds,
        headlineLarge = hl, headlineMedium = hm, headlineSmall = hs,
        titleLarge = tl, titleMedium = tm, titleSmall = ts,
        bodyLarge = bl, bodyMedium = bm, bodySmall = bs,
        labelLarge = ll, labelMedium = lm, labelSmall = ls,
        displayLargeEmphasized = dl.emphasized(),
        displayMediumEmphasized = dm.emphasized(),
        displaySmallEmphasized = ds.emphasized(),
        headlineLargeEmphasized = hl.emphasized(),
        headlineMediumEmphasized = hm.emphasized(),
        headlineSmallEmphasized = hs.emphasized(),
        titleLargeEmphasized = tl.emphasized(),
        titleMediumEmphasized = tm.emphasized(),
        titleSmallEmphasized = ts.emphasized(),
        bodyLargeEmphasized = bl.emphasized(),
        bodyMediumEmphasized = bm.emphasized(),
        bodySmallEmphasized = bs.emphasized(),
        labelLargeEmphasized = ll.emphasized(),
        labelMediumEmphasized = lm.emphasized(),
        labelSmallEmphasized = ls.emphasized(),
    )
}
