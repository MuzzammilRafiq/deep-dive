package com.deep.dive.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.googlefonts.Font
import androidx.compose.ui.text.googlefonts.GoogleFont
import androidx.compose.ui.unit.sp
import com.deep.dive.R
import com.deep.dive.app.ThemeMode

/** Design tokens for the light and dark themes. */
@Immutable
data class PuColors(
    val dark: Boolean,
    val bg: Color,
    val surface: Color,
    val line: Color,
    val lineSoft: Color,
    val inputBorder: Color,
    val text: Color,
    val textSub: Color,
    /** Secondary body text (step lines, card bodies). */
    val text2: Color,
    val bubble: Color,
    /** Fill of primary buttons and send: the text colour. */
    val primary: Color,
    val onPrimary: Color,
    val accent: Color,
    val accentText: Color,
    val accentSoft: Color,
    val accentBorder: Color,
    val danger: Color,
    val dangerSoft: Color,
    val dangerBorder: Color,
    val money: Color,
    val moneySoft: Color,
    val moneyBorder: Color,
    val secure: Color,
    val secureSoft: Color,
    val secureBorder: Color,
    val success: Color,
    /** Sunken boxes inside cards (file lists, quoted content). */
    val sunken: Color,
    val chip: Color,
    val segmentBg: Color,
    val segmentOn: Color,
    val switchOff: Color,
    val radioOff: Color,
    val scrim: Color,
    val glow: Color,
    val agentDot: Color,
    val liveBg: Color,
    val liveBorder: Color,
    val liveText: Color,
    /** Memory purple: used-memory chips, the "기억했어요" line. */
    val memory: Color,
    val memorySoft: Color,
    val memoryText: Color,
    /** Background of a memory the app is not sure about ("맞나요?"). */
    val guessBg: Color,
)

val LightPu = PuColors(
    dark = false,
    bg = Color(0xFFF6F7F9),
    surface = Color(0xFFFFFFFF),
    line = Color(0xFFE5E8EE),
    lineSoft = Color(0xFFEFF1F5),
    inputBorder = Color(0xFFD7DCE5),
    text = Color(0xFF111318),
    textSub = Color(0xFF646D7C),
    text2 = Color(0xFF374151),
    bubble = Color(0xFFE9EDF4),
    primary = Color(0xFF111318),
    onPrimary = Color(0xFFFFFFFF),
    accent = Color(0xFFE34B2B),
    accentText = Color(0xFFB43418),
    accentSoft = Color(0xFFFFEDE7),
    accentBorder = Color(0xFFF9C9BB),
    danger = Color(0xFFB91C34),
    dangerSoft = Color(0xFFFFECEF),
    dangerBorder = Color(0xFFF9C7D0),
    money = Color(0xFF975000),
    moneySoft = Color(0xFFFFF4E2),
    moneyBorder = Color(0xFFF1DBB7),
    secure = Color(0xFF204E83),
    secureSoft = Color(0xFFEAF3FF),
    secureBorder = Color(0xFFCFDFF5),
    success = Color(0xFF127759),
    sunken = Color(0xFFF3F5F8),
    chip = Color(0xFFF8F9FB),
    segmentBg = Color(0xFFECEFF4),
    segmentOn = Color(0xFFFFFFFF),
    switchOff = Color(0xFFB6BFCD),
    radioOff = Color(0xFF939EAF),
    scrim = Color(0x52101520),
    glow = Color(0xFFFF6B4A),
    agentDot = Color(0xFFE34B2B),
    liveBg = Color(0xFFFFEDE7),
    liveBorder = Color(0xFFF9C9BB),
    liveText = Color(0xFFB43418),
    memory = Color(0xFF644BB0),
    memorySoft = Color(0xFFF1EEFC),
    memoryText = Color(0xFF493481),
    guessBg = Color(0xFFFFF7ED),
)

val DarkPu = PuColors(
    dark = true,
    bg = Color(0xFF0B0D11),
    surface = Color(0xFF141820),
    line = Color(0xFF232936),
    lineSoft = Color(0xFF202632),
    inputBorder = Color(0xFF303847),
    text = Color(0xFFF2F4F8),
    textSub = Color(0xFF8E97A8),
    text2 = Color(0xFFC2CAD7),
    bubble = Color(0xFF202836),
    primary = Color(0xFFF2F4F8),
    onPrimary = Color(0xFF0B0D11),
    accent = Color(0xFFFF6B4A),
    accentText = Color(0xFFFF9C84),
    accentSoft = Color(0xFF351F1D),
    accentBorder = Color(0xFF66352C),
    danger = Color(0xFFFF8596),
    dangerSoft = Color(0xFF371D27),
    dangerBorder = Color(0xFF5C2B38),
    money = Color(0xFFFFC47A),
    moneySoft = Color(0xFF302418),
    moneyBorder = Color(0xFF564026),
    secure = Color(0xFFA5CAFF),
    secureSoft = Color(0xFF18273D),
    secureBorder = Color(0xFF2B4162),
    success = Color(0xFF67D8AE),
    sunken = Color(0xFF10141B),
    chip = Color(0xFF1A202A),
    segmentBg = Color(0xFF0E1219),
    segmentOn = Color(0xFF28303E),
    switchOff = Color(0xFF3C4656),
    radioOff = Color(0xFF647085),
    scrim = Color(0xA6000000),
    glow = Color(0xFFFF6B4A),
    agentDot = Color(0xFFFF6B4A),
    liveBg = Color(0xFF351F1D),
    liveBorder = Color(0xFF66352C),
    liveText = Color(0xFFFF9C84),
    memory = Color(0xFFC1AEFF),
    memorySoft = Color(0xFF27213C),
    memoryText = Color(0xFFD8CCFF),
    guessBg = Color(0xFF302519),
)

val LocalPu = staticCompositionLocalOf { LightPu }

/** Shorthand for the current palette. */
val pu: PuColors
    @Composable get() = LocalPu.current

private val fontProvider = GoogleFont.Provider(
    providerAuthority = "com.google.android.gms.fonts",
    providerPackage = "com.google.android.gms",
    certificates = R.array.com_google_android_gms_fonts_certs,
)

/** IBM Plex Sans KR, downloaded on demand; text falls back to the system sans-serif until (or unless) it loads. */
val PlexSans = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { w ->
        Font(GoogleFont("IBM Plex Sans KR"), fontProvider, w)
    },
)

/** IBM Plex Mono for times, distances and counts. */
val PlexMono = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold).map { w ->
        Font(GoogleFont("IBM Plex Mono"), fontProvider, w)
    },
)

/** Tabular figures, as the boards' `.mono` class. */
val MonoStyle = TextStyle(fontFamily = PlexMono, fontFeatureSettings = "tnum")

private val BaseText = TextStyle(fontFamily = PlexSans, fontSize = 15.sp, lineHeight = 22.sp, letterSpacing = 0.sp)

private val PuTypography = Typography().let { t ->
    Typography(
        displayLarge = t.displayLarge.copy(fontFamily = PlexSans),
        displayMedium = t.displayMedium.copy(fontFamily = PlexSans),
        displaySmall = t.displaySmall.copy(fontFamily = PlexSans),
        headlineLarge = t.headlineLarge.copy(fontFamily = PlexSans, letterSpacing = (-0.8).sp, fontWeight = FontWeight.SemiBold),
        headlineMedium = t.headlineMedium.copy(fontFamily = PlexSans, letterSpacing = (-0.6).sp, fontWeight = FontWeight.SemiBold),
        headlineSmall = t.headlineSmall.copy(fontFamily = PlexSans, letterSpacing = (-0.5).sp, fontWeight = FontWeight.SemiBold),
        titleLarge = t.titleLarge.copy(fontFamily = PlexSans, letterSpacing = (-0.4).sp, fontWeight = FontWeight.SemiBold),
        titleMedium = t.titleMedium.copy(fontFamily = PlexSans, letterSpacing = (-0.2).sp, fontWeight = FontWeight.SemiBold),
        titleSmall = t.titleSmall.copy(fontFamily = PlexSans, letterSpacing = (-0.1).sp, fontWeight = FontWeight.SemiBold),
        bodyLarge = BaseText.copy(fontSize = 16.sp, lineHeight = 24.sp),
        bodyMedium = BaseText,
        bodySmall = t.bodySmall.copy(fontFamily = PlexSans),
        labelLarge = t.labelLarge.copy(fontFamily = PlexSans),
        labelMedium = t.labelMedium.copy(fontFamily = PlexSans),
        labelSmall = t.labelSmall.copy(fontFamily = PlexSans),
    )
}

@Composable
fun isDark(mode: ThemeMode): Boolean = when (mode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

/** [fontScale]: Settings "글자 크기", on top of the system font size. */
@Composable
fun PhoneUseTheme(dark: Boolean, fontScale: Float = 1f, content: @Composable () -> Unit) {
    val c = if (dark) DarkPu else LightPu
    val scheme = if (dark) {
        darkColorScheme(
            primary = c.primary, onPrimary = c.onPrimary, background = c.bg, onBackground = c.text,
            surface = c.surface, onSurface = c.text, onSurfaceVariant = c.textSub, outline = c.inputBorder,
            secondary = c.accentText, secondaryContainer = c.accentSoft, onSecondaryContainer = c.accentText,
            surfaceVariant = c.sunken, outlineVariant = c.line, error = c.danger, surfaceContainerLow = c.surface, surfaceContainer = c.surface,
            surfaceContainerHigh = c.surface, surfaceContainerHighest = c.surface, scrim = Color.Black,
        )
    } else {
        lightColorScheme(
            primary = c.primary, onPrimary = c.onPrimary, background = c.bg, onBackground = c.text,
            surface = c.surface, onSurface = c.text, onSurfaceVariant = c.textSub, outline = c.inputBorder,
            secondary = c.accentText, secondaryContainer = c.accentSoft, onSecondaryContainer = c.accentText,
            surfaceVariant = c.sunken, outlineVariant = c.line, error = c.danger, surfaceContainerLow = c.surface, surfaceContainer = c.surface,
            surfaceContainerHigh = c.surface, surfaceContainerHighest = c.surface, scrim = Color.Black,
        )
    }
    val selection = TextSelectionColors(handleColor = c.accent, backgroundColor = c.accent.copy(alpha = 0.3f))
    MaterialTheme(colorScheme = scheme, typography = PuTypography) {
        CompositionLocalProvider(
            LocalPu provides c,
            androidx.compose.foundation.text.selection.LocalTextSelectionColors provides selection,
        ) {
            if (fontScale == 1f) {
                content()
            } else {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale * fontScale), content = content)
            }
        }
    }
}
