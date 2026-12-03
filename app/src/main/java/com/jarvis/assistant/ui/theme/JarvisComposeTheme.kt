package com.jarvis.assistant.ui.theme

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R

@Immutable
data class JarvisGlassTokens(
    val isDark: Boolean,
    val glassSurface: Color,
    val glassElevated: Color,
    val glassBorder: Color,
    val glassSpecular: Color,
    val primaryInk: Color,
    val secondaryInk: Color,
    val accentCyan: Color,
    val accentBlue: Color,
    val accentAmber: Color,
    val accentIndigo: Color,
    val vocabHighlight: Color,
    val grammarHighlight: Color,
    val syncHighlight: Color,
    val correctTint: Color,
    val correctAccent: Color,
    val wrongTint: Color,
    val wrongAccent: Color,
    val pointerGlow: Color
)

private val LightGlassTokens = JarvisGlassTokens(
    isDark = false,
    glassSurface = Color(0xB8FFFFFF),
    glassElevated = Color(0xD9F8FAFC),
    glassBorder = Color(0x520F172A),
    glassSpecular = Color(0xCCFFFFFF),
    primaryInk = Color(0xFF0F172A),
    secondaryInk = Color(0xFF475569),
    accentCyan = Color(0xFF0284C7),
    accentBlue = Color(0xFF2563EB),
    accentAmber = Color(0xFFD97706),
    accentIndigo = Color(0xFF7C3AED),
    vocabHighlight = Color(0x380EA5E9),   // 22% alpha sky cyan
    grammarHighlight = Color(0x338B5CF6), // 20% alpha violet
    syncHighlight = Color(0x40FFEB3B),    // 25% alpha translucent yellow
    correctTint = Color(0x3822C55E),      // 22% alpha emerald
    correctAccent = Color(0xFF16A34A),
    wrongTint = Color(0x33EF4444),        // 20% alpha coral red
    wrongAccent = Color(0xFFDC2626),
    pointerGlow = Color(0xFF0EA5E9)
)

private val DarkGlassTokens = JarvisGlassTokens(
    isDark = true,
    glassSurface = Color(0x9E0B1224),
    glassElevated = Color(0xCC111A33),
    glassBorder = Color(0x47FFFFFF),
    glassSpecular = Color(0x40A5F3FC),
    primaryInk = Color(0xFFF8FAFC),
    secondaryInk = Color(0xFFCBD5E1),
    accentCyan = Color(0xFF38BDF8),
    accentBlue = Color(0xFF60A5FA),
    accentAmber = Color(0xFFFBBF24),
    accentIndigo = Color(0xFFA78BFA),
    vocabHighlight = Color(0x3D38BDF8),   // 24% alpha luminous cyan
    grammarHighlight = Color(0x38A78BFA), // 22% alpha lavender
    syncHighlight = Color(0x40FFEB3B),    // 25% alpha translucent yellow
    correctTint = Color(0x3B4ADE80),      // 23% alpha soft green
    correctAccent = Color(0xFF22C55E),
    wrongTint = Color(0x38F87171),        // 22% alpha soft red
    wrongAccent = Color(0xFFEF4444),
    pointerGlow = Color(0xFF38BDF8)
)

val LocalJarvisGlass = staticCompositionLocalOf { DarkGlassTokens }
val LocalReduceMotion = staticCompositionLocalOf { false }

private val LightScheme = lightColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color.White,
    secondary = Color(0xFF0EA5E9),
    surface = Color(0xCCF8FAFC),
    onSurface = Color(0xFF0F172A),
    background = Color(0xFFEEF2F9),
    onBackground = Color(0xFF0F172A)
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFF60A5FA),
    onPrimary = Color(0xFF081022),
    secondary = Color(0xFF38BDF8),
    surface = Color(0xCC0F172A),
    onSurface = Color(0xFFF8FAFC),
    background = Color(0xFF070914),
    onBackground = Color(0xFFF8FAFC)
)

private val BengaliUiFontFamily: FontFamily = try {
    FontFamily(Font(R.font.noto_sans_bengali, FontWeight.Normal))
} catch (_: Exception) {
    try {
        FontFamily(Font(R.font.plus_jakarta_sans, FontWeight.Normal))
    } catch (_: Exception) {
        FontFamily.SansSerif
    }
}

private val JarvisTypography = Typography(
    titleMedium = TextStyle(
        fontFamily = BengaliUiFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 26.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = BengaliUiFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 28.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = BengaliUiFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 24.sp
    ),
    labelLarge = TextStyle(
        fontFamily = BengaliUiFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontFamily = BengaliUiFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 19.sp
    )
)

fun isSystemOrAppReduceMotion(context: Context): Boolean {
    val systemScale = runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
    }.getOrDefault(1f)
    val appPref = runCatching {
        JarvisApp.instance.preferences.isReduceMotionEnabled
    }.getOrDefault(false)
    return systemScale == 0f || appPref
}

fun resolveAppDarkTheme(context: Context, systemDark: Boolean): Boolean {
    val appTheme = runCatching {
        JarvisApp.instance.preferences.appTheme.lowercase()
    }.getOrDefault("")
    return when {
        appTheme.contains("light") || appTheme == "sunset" -> false
        appTheme.contains("dark") || appTheme == "red" -> true
        else -> systemDark
    }
}

@Composable
fun JarvisComposeTheme(
    context: Context,
    forceDark: Boolean? = null,
    reduceMotionOverride: Boolean? = null,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val isDark = forceDark ?: resolveAppDarkTheme(context, systemDark)
    val tokens = if (isDark) DarkGlassTokens else LightGlassTokens
    val reduceMotion = reduceMotionOverride ?: isSystemOrAppReduceMotion(context)

    CompositionLocalProvider(
        LocalJarvisGlass provides tokens,
        LocalReduceMotion provides reduceMotion
    ) {
        MaterialTheme(
            colorScheme = if (isDark) DarkScheme else LightScheme,
            typography = JarvisTypography,
            content = content
        )
    }
}

@Composable
fun AppleGlassPillSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 24.dp,
    tonal: Boolean = false,
    content: @Composable () -> Unit
) {
    val glass = LocalJarvisGlass.current
    val fill = if (tonal) {
        glass.glassElevated.copy(alpha = if (glass.isDark) 0.78f else 0.84f)
    } else {
        glass.glassSurface.copy(alpha = if (glass.isDark) 0.62f else 0.72f)
    }
    val specularBrush = androidx.compose.ui.graphics.Brush.verticalGradient(
        colors = listOf(
            glass.glassSpecular.copy(alpha = if (glass.isDark) 0.42f else 0.78f),
            glass.glassBorder
        )
    )
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(cornerRadius),
        color = fill,
        contentColor = glass.primaryInk,
        border = BorderStroke(0.85.dp, specularBrush),
        shadowElevation = 8.dp
    ) {
        content()
    }
}

@Composable
fun AppleGlassCircleButtonSurface(
    modifier: Modifier = Modifier,
    activeTint: Color? = null,
    content: @Composable () -> Unit
) {
    val glass = LocalJarvisGlass.current
    val fill = activeTint?.copy(alpha = if (glass.isDark) 0.24f else 0.18f)
        ?: glass.glassSurface.copy(alpha = if (glass.isDark) 0.46f else 0.64f)
    val rimColor = activeTint?.copy(alpha = 0.76f) ?: glass.glassBorder
    val specularBrush = androidx.compose.ui.graphics.Brush.verticalGradient(
        colors = listOf(
            glass.glassSpecular.copy(alpha = if (activeTint != null) 0.65f else 0.48f),
            rimColor
        )
    )
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = fill,
        contentColor = glass.primaryInk,
        border = BorderStroke(0.9.dp, specularBrush),
        shadowElevation = 4.dp
    ) {
        content()
    }
}
