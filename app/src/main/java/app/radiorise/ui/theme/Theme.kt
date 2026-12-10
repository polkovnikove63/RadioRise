package app.radiorise.ui.theme

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.radiorise.data.ce.ThemeMode

/**
 * Яркий акцент FAB — единый на всех экранах (Будильники, Радио): не тёмный
 * primary светлой темы (0xFF875000), а заметный оранжевый AMOLED-темы.
 * Объявлен ДО AmoledDarkColors: top-level val инициализируются по порядку,
 * схема ссылается на него в primary.
 */
val FabAccent = Color(0xFFFF9800)
val FabOnAccent = Color(0xFF1E1E1E)

/**
 * AMOLED / AOD: чистый чёрный фон (пиксели выключены), яркий оранжевый как акцент.
 * Карточки — едва приподнятые серые, без «синей ночи» и лишней заливки.
 */
private val AmoledDarkColors = darkColorScheme(
    // Тот же FabAccent, что и FAB/кольцо: Switch/Slider/кнопки — сочные 0xFFFF9800,
    // прежний 0xFFFFC27A выглядел бледным персиком на AMOLED-чёрном.
    primary = FabAccent,
    // Тёмный текст/иконки на оранжевом: «кружочек» Switch и ползунок Slider читаемы.
    onPrimary = FabOnAccent,
    primaryContainer = Color(0xFF3D2A14),
    onPrimaryContainer = Color(0xFFFFE0B5),
    secondary = Color(0xFFB8C0CC),
    onSecondary = Color(0xFF12151A),
    secondaryContainer = Color(0xFF1C1F24),
    onSecondaryContainer = Color(0xFFD5DBE4),
    tertiary = Color(0xFFFFB4A0),
    onTertiary = Color(0xFF2A1210),
    background = Color(0xFF000000),
    onBackground = Color(0xFFF2F4F7),
    surface = Color(0xFF000000),
    onSurface = Color(0xFFF2F4F7),
    surfaceVariant = Color(0xFF1A1C1E),
    onSurfaceVariant = Color(0xFFA8B0BA),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF0A0A0A),
    surfaceContainer = Color(0xFF121212),
    surfaceContainerHigh = Color(0xFF1A1A1A),
    surfaceContainerHighest = Color(0xFF222222),
    outline = Color(0xFF5C6570),
    outlineVariant = Color(0xFF2A2E33),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    inverseSurface = Color(0xFFE3E5E8),
    inverseOnSurface = Color(0xFF1B1B1B),
    inversePrimary = Color(0xFF6B3F00),
    scrim = Color(0xFF000000),
)

private val LightColors = lightColorScheme(
    background = Color(0xFFF6F7FB),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFE9EDF3),
    onBackground = Color(0xFF17212E),
    onSurface = Color(0xFF17212E),
    onSurfaceVariant = Color(0xFF536174),
    primary = Color(0xFF875000),
    onPrimary = Color(0xFFFFFFFF),
    outline = Color(0xFF778394),
    error = Color(0xFFB3261E),
)

/** Успех/ошибка — семантические расширения помимо стандартной схемы. */
val SuccessColorDark = Color(0xFF84D7A7)
val SuccessColorLight = Color(0xFF176A41)

/**
 * Единая тонкая рамка карточек: на AMOLED чёрная карточка сливается с чёрным
 * фоном — outlineVariant даёт мягкую границу без «серых плит»; в светлой теме
 * работает как штатный разделитель поверх белых карточек.
 */
@Composable
fun cardBorder(): BorderStroke = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)

/**
 * Типографика: звонок — крупный светлый циферблат (AOD), список — читаемое время.
 * letterSpacing у часов чуть шире — меньше «каши» на OLED.
 */
val AppTypography = Typography(
    displayLarge = TextStyle(
        fontSize = 72.sp,
        fontWeight = FontWeight.Light,
        letterSpacing = 1.5.sp,
        lineHeight = 80.sp,
    ),
    displayMedium = TextStyle(
        fontSize = 40.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
    ),
    displaySmall = TextStyle(
        fontSize = 36.sp,
        fontWeight = FontWeight.Medium,
    ),
    headlineLarge = TextStyle(
        fontSize = 40.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
    ),
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Medium),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 16.sp),
    bodyMedium = TextStyle(fontSize = 14.sp),
    bodySmall = TextStyle(fontSize = 12.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 12.sp),
)

/** SYSTEM → системная тема; LIGHT/DARK — явный выбор. */
fun resolveDarkTheme(mode: ThemeMode?, systemDark: Boolean): Boolean = when (mode) {
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
    ThemeMode.SYSTEM, null -> systemDark
}

@Composable
fun RadioRiseTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColors: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        // Dynamic на AMOLED часто даёт цветной surface — для экономии энергии держим
        // статическую чёрную схему, пока пользователь явно не включил Material You.
        dynamicColors && Build.VERSION.SDK_INT >= 31 -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> AmoledDarkColors
        else -> LightColors
    }
    MaterialTheme(
        colorScheme = colorScheme,
        typography = AppTypography,
    ) {
        // Без Surface LocalContentColor = чёрный → время на экране звонка «пропадает».
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = colorScheme.background,
            contentColor = colorScheme.onBackground,
        ) {
            content()
        }
    }
}
