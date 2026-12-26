package su.diafilm.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Палитра «вечер у фильмоскопа»: тёплый тёмный фон, янтарь, кумач, кремовая плёнка. */
object Dia {
    val Bg = Color(0xFF17110D)
    val Surface = Color(0xFF241A14)
    val SurfaceHi = Color(0xFF33251C)
    val Amber = Color(0xFFE8A33D)
    val Red = Color(0xFFB3261E)
    val Cream = Color(0xFFF3E6C8)
    val Sepia = Color(0xFFE6D3A3)
    val Ink = Color(0xFF4A2E1A)
    val FilmBase = Color(0xFF2A1B10)
    val Muted = Color(0xFFD2C2A2)
}

private val scheme = darkColorScheme(
    primary = Dia.Amber,
    onPrimary = Color(0xFF2A1700),
    secondary = Dia.Red,
    onSecondary = Dia.Cream,
    background = Dia.Bg,
    onBackground = Dia.Cream,
    surface = Dia.Surface,
    onSurface = Dia.Cream,
    surfaceVariant = Dia.SurfaceHi,
    onSurfaceVariant = Dia.Muted,
    outline = Color(0xFF6B5843),
    error = Color(0xFFFF8A80),
)

private val serif = FontFamily.Serif
private val sans = FontFamily.SansSerif

private val typography = Typography(
    headlineMedium = TextStyle(fontFamily = serif, fontWeight = FontWeight.Bold, fontSize = 26.sp, color = Dia.Cream),
    headlineSmall = TextStyle(fontFamily = serif, fontWeight = FontWeight.Bold, fontSize = 22.sp, color = Dia.Cream),
    titleLarge = TextStyle(fontFamily = sans, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, color = Dia.Cream),
    titleMedium = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 16.sp, color = Dia.Cream),
    titleSmall = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 18.sp, color = Dia.Cream),
    bodyLarge = TextStyle(fontFamily = sans, fontSize = 16.sp, color = Dia.Cream),
    bodyMedium = TextStyle(fontFamily = sans, fontSize = 14.sp, color = Dia.Cream),
    bodySmall = TextStyle(fontFamily = sans, fontSize = 12.sp, color = Dia.Muted),
    labelLarge = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 14.sp),
    labelSmall = TextStyle(fontFamily = sans, fontSize = 12.sp, color = Dia.Muted),
)

@Composable
fun DiafilmTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = typography) {
        // Без этого текст без явного цвета рисуется чёрным
        CompositionLocalProvider(LocalContentColor provides Dia.Cream, content = content)
    }
}
