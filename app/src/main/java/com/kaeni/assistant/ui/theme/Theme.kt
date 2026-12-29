package com.kaeni.assistant.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val OledBlack = Color(0xFF000000)
val SurfaceDark = Color(0xFF0C0E11)
val SurfaceElevated = Color(0xFF14181D)
val BorderSubtle = Color(0xFF232A32)
val TextPrimary = Color(0xFFF2F6FA)
val TextSecondary = Color(0xFF8C98A6)
val DefaultIceWhite = Color(0xFFF2F7FA)
val SoftBlueBloom = Color(0xFFBBE0FF)
val ErrorAmber = Color(0xFFFFC98B)

val AccentOptions = listOf(
    "#F2F7FA" to "ثلجي",
    "#CBE4FF" to "سماوي",
    "#7AD7FF" to "نيون",
    "#FFEBD2" to "دافي",
    "#D9F5EC" to "نعناعي",
    "#E4DBFF" to "لافندر",
    "#FFC0D9" to "وردي"
)

fun parseHexColor(hex: String, fallback: Color = DefaultIceWhite): Color {
    return try {
        Color(android.graphics.Color.parseColor(hex))
    } catch (_: Exception) {
        fallback
    }
}

@Composable
fun KaeniTheme(
    accentColor: Color = DefaultIceWhite,
    content: @Composable () -> Unit
) {
    val colorScheme = darkColorScheme(
        primary = accentColor,
        onPrimary = Color(0xFF080D12),
        secondary = accentColor.copy(alpha = 0.78f),
        background = OledBlack,
        onBackground = TextPrimary,
        surface = SurfaceDark,
        onSurface = TextPrimary,
        surfaceVariant = SurfaceElevated,
        onSurfaceVariant = TextSecondary,
        outline = BorderSubtle,
        error = ErrorAmber
    )

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}