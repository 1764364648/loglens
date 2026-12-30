package dev.loglens.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme as miuixDarkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme as miuixLightColorScheme

/*
 * 配色走 Material 3 语义角色：界面只认 primary / surfaceVariant / error 这些名字，
 * 不直接写死色值，深浅色各给一套，系统切主题时整页一起变。
 */

/**
 * 配色角色。字段是界面真正会读的那些，命名沿用 Material 的语义（primary / surfaceVariant…），
 * 因为界面代码只认角色名、不认色值；但容器是自己的，不再依赖 material3 的 ColorScheme。
 */
@Immutable
data class AppColors(
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val secondary: Color,
    val onSecondary: Color,
    val secondaryContainer: Color,
    val onSecondaryContainer: Color,
    val tertiaryContainer: Color,
    val onTertiaryContainer: Color,
    val error: Color,
    val onError: Color,
    val errorContainer: Color,
    val onErrorContainer: Color,
    val background: Color,
    val onBackground: Color,
    val surface: Color,
    val onSurface: Color,
    val surfaceVariant: Color,
    val onSurfaceVariant: Color,
    val outline: Color,
    val outlineVariant: Color
)

private val DarkScheme = AppColors(
    primary = Color(0xFF9DC0FF),
    onPrimary = Color(0xFF00305F),
    primaryContainer = Color(0xFF10487F),
    onPrimaryContainer = Color(0xFFD4E3FF),
    secondary = Color(0xFF5FD6E8),
    onSecondary = Color(0xFF00363D),
    secondaryContainer = Color(0xFF004F58),
    onSecondaryContainer = Color(0xFFA8EFF8),
    tertiaryContainer = Color(0xFF493B74),
    onTertiaryContainer = Color(0xFFE9DDFF),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0D1117),
    onBackground = Color(0xFFE4E7EE),
    surface = Color(0xFF0D1117),
    onSurface = Color(0xFFE4E7EE),
    surfaceVariant = Color(0xFF1A2029),
    onSurfaceVariant = Color(0xFFAAB4C3),
    outline = Color(0xFF5A6573),
    outlineVariant = Color(0xFF2A323D),
)

private val LightScheme = AppColors(
    primary = Color(0xFF1B5E9B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD4E3FF),
    onPrimaryContainer = Color(0xFF001C38),
    secondary = Color(0xFF006874),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFA8EFF8),
    onSecondaryContainer = Color(0xFF001F24),
    tertiaryContainer = Color(0xFFE9DDFF),
    onTertiaryContainer = Color(0xFF170A3D),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF8FAFF),
    onBackground = Color(0xFF191C20),
    surface = Color(0xFFF8FAFF),
    onSurface = Color(0xFF191C20),
    surfaceVariant = Color(0xFFE2E6EF),
    onSurfaceVariant = Color(0xFF44474E),
    outline = Color(0xFF74777F),
    outlineVariant = Color(0xFFC4C6CF),
)

/**
 * 字号体系。以前挂在 Material 的 Typography 上，现在自己拿着——
 * 这些值就是设计本身（14sp/20sp 行高之类），不需要第三方主题包一层。
 */
object AppType {
    val headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.3).sp
    )
    val titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp
    )
    val titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp
    )
    val titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.sp
    )
    val bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp
    )
    val bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        letterSpacing = 0.sp
    )
    val labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.2.sp
    )
    val labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.3.sp
    )
    val labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.4.sp
    )
}

/**
 * 日志级别的颜色。等级色是信息本身的一部分，不跟随 Material 主题走，
 * 所以单独放一套，深浅色各配一遍。
 */
@Immutable
data class LogPalette(
    val verbose: Color,
    val debug: Color,
    val info: Color,
    val warn: Color,
    val error: Color,
    val raw: Color,
    val crashBackground: Color,
    val codeBackground: Color
)

private val DarkLogPalette = LogPalette(
    verbose = Color(0xFF8C96A5),
    debug = Color(0xFF7FB2FF),
    info = Color(0xFF4ADE9B),
    warn = Color(0xFFFFC24B),
    error = Color(0xFFFF8585),
    raw = Color(0xFFC1A2FF),
    crashBackground = Color(0x1FFF8585),
    codeBackground = Color(0xFF0A0E14)
)

private val LightLogPalette = LogPalette(
    verbose = Color(0xFF667085),
    debug = Color(0xFF1F63C8),
    info = Color(0xFF13784A),
    warn = Color(0xFF9A5B00),
    error = Color(0xFFB3261E),
    raw = Color(0xFF6544A8),
    crashBackground = Color(0x14B3261E),
    codeBackground = Color(0xFFF1F4F9)
)

val LocalLogPalette = staticCompositionLocalOf { DarkLogPalette }

@Composable
fun LogLensTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    // Miuix 的窗口级组件（弹窗 / 底部抽屉）内部用 NavigationBackHandler 处理返回手势，
    // 会直接读 LocalNavigationEventDispatcherOwner；本项目单 Activity、没接 Navigation，
    // 不提供这个 owner 时它们一组合就抛 IllegalStateException。
    // 这里用官方给「无导航 app」准备的 helper 补一个，返回键行为仍交给系统。
    // 第二个参数是父 owner：LogLens 没有导航宿主，传 null 表示这里就是根分发器
    val navigationEventOwner = rememberNavigationEventDispatcherOwner(true, null)
    CompositionLocalProvider(
        LocalLogPalette provides if (darkTheme) DarkLogPalette else LightLogPalette,
        LocalNavigationEventDispatcherOwner provides navigationEventOwner
    ) {
        // Miuix 组件（Card / Button / Tab / Dialog / Switch…）读的是 MiuixTheme.colorScheme，
        // 不是 Material 那套。如果这里给默认色板，页面上就会出现两套配色：
        // 自己写的 Text、背景走 Material 的深蓝，mx 组件走 Miuix 自带的默认蓝，摆在一起明显不是一家。
        // 所以把同一组色值同时喂给两边，全app只有一份配色。
        val base = if (darkTheme) DarkScheme else LightScheme
        val miuixColors = if (darkTheme) {
            miuixDarkColorScheme(
                primary = base.primary,
                onPrimary = base.onPrimary,
                primaryVariant = base.primaryContainer,
                onPrimaryVariant = base.onPrimaryContainer,
                primaryContainer = base.primaryContainer,
                onPrimaryContainer = base.onPrimaryContainer,
                secondary = base.secondary,
                onSecondary = base.onSecondary,
                secondaryVariant = base.secondaryContainer,
                onSecondaryVariant = base.onSecondaryContainer,
                secondaryContainer = base.secondaryContainer,
                onSecondaryContainer = base.onSecondaryContainer,
                tertiaryContainer = base.tertiaryContainer,
                onTertiaryContainer = base.onTertiaryContainer,
                error = base.error,
                onError = base.onError,
                errorContainer = base.errorContainer,
                onErrorContainer = base.onErrorContainer,
                background = base.background,
                onBackground = base.onBackground,
                surface = base.surface,
                onSurface = base.onSurface,
                surfaceVariant = base.surfaceVariant,
                onSurfaceSecondary = base.onSurfaceVariant,
                onSurfaceVariantSummary = base.onSurfaceVariant,
                onSurfaceVariantActions = base.onSurfaceVariant,
                outline = base.outline,
                dividerLine = base.outlineVariant
            )
        } else {
            miuixLightColorScheme(
                primary = base.primary,
                onPrimary = base.onPrimary,
                primaryVariant = base.primaryContainer,
                onPrimaryVariant = base.onPrimaryContainer,
                primaryContainer = base.primaryContainer,
                onPrimaryContainer = base.onPrimaryContainer,
                secondary = base.secondary,
                onSecondary = base.onSecondary,
                secondaryVariant = base.secondaryContainer,
                onSecondaryVariant = base.onSecondaryContainer,
                secondaryContainer = base.secondaryContainer,
                onSecondaryContainer = base.onSecondaryContainer,
                tertiaryContainer = base.tertiaryContainer,
                onTertiaryContainer = base.onTertiaryContainer,
                error = base.error,
                onError = base.onError,
                errorContainer = base.errorContainer,
                onErrorContainer = base.onErrorContainer,
                background = base.background,
                onBackground = base.onBackground,
                surface = base.surface,
                onSurface = base.onSurface,
                surfaceVariant = base.surfaceVariant,
                onSurfaceSecondary = base.onSurfaceVariant,
                onSurfaceVariantSummary = base.onSurfaceVariant,
                onSurfaceVariantActions = base.onSurfaceVariant,
                outline = base.outline,
                dividerLine = base.outlineVariant
            )
        }
        MiuixTheme(colors = miuixColors) {
            content()
        }
    }
}
