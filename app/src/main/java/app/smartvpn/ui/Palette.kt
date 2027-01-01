package app.smartvpn.ui

import android.content.Context
import android.graphics.Typeface
import androidx.compose.material3.Typography
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.ExperimentalTextApi

/**
 * The colors and font of ETERNAL. There is one design in two modes: frosted glass over slowly moving light ribbons,
 * on near-black (dark) or on warm white alabaster (light). Structure, sizes and motion are the same in both.
 *
 * Names: [glow] is the strong ink (white in dark, near-black in light), [glowSecondary] the softer ink,
 * [surfaceHigh] the raised surface. [muted] is secondary text; [faint] and [disabled] are the quieter greys.
 * Contrast is checked in PaletteTest.
 */
data class Palette(
    val background: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val glow: Color,
    val glowSecondary: Color,
    val highlight: Color,
    val text: Color,
    val muted: Color,
    /** Text and icons drawn on top of a [glow] fill. */
    val onGlow: Color,
    val ok: Color,
    val warn: Color,
    val danger: Color,
    val fonts: FontFamily,
    // ---- the rest differs between dark and light; the defaults are the dark values ----
    val dark: Boolean = true,
    /** Midnight Violet: a dark palette whose glass, page and ring are tinted violet instead of grey. */
    val violet: Boolean = false,
    /** The color every hairline and outline is drawn in (at some alpha): white on dark, black on light. */
    val lineBase: Color = Color.White,
    val hairline: Color = Color.White.copy(alpha = 0.12f),
    val hairlineStrong: Color = Color.White.copy(alpha = 0.55f),
    val borderSoft: Color = Color.White.copy(alpha = 0.16f),
    val borderStrong: Color = Color.White.copy(alpha = 0.44f),
    val faint: Color = Color(0xFF666666),
    val disabled: Color = Color(0xFF666666),
    /** A recessed fill: a switch that is off, a small code chip, a disabled button. */
    val field: Color = Color(0xFF111111),
    /** The fill of a secondary button. */
    val fieldHigh: Color = Color(0xFF090909),
    /** Delete and other destructive actions. */
    val destructive: Color = Color(0xFFFF8A80),
    /** The selected tab inside a page: a two-color fill, its border and its text. */
    val selectedFillA: Color = Color.White.copy(alpha = 0.14f),
    val selectedFillB: Color = Color.White.copy(alpha = 0.04f),
    val selectedBorder: Color = Color.White.copy(alpha = 0.26f),
    val selectedText: Color = Color.White,
    /** A switch that is on. */
    val switchOnTrack: Color = Color.White.copy(alpha = 0.16f),
    val switchOnBorder: Color = Color.White.copy(alpha = 0.55f),
    val switchKnobOn: Color = Color.White,
    /** The bottom bar and the bottom sheets (top color, bottom color), and the bright line along a sheet's top edge. */
    val dockTop: Color = Color(0xC7101010),
    val dockBottom: Color = Color(0xF0040404),
    val sheetA: Color = Color(0xE0181818),
    val sheetB: Color = Color(0xF0080808),
    val sheetC: Color = Color(0xFA020202),
    val sheetEdge: Color = Color.White.copy(alpha = 0.24f),
    val sheetHandle: Color = Color.White.copy(alpha = 0.28f),
    /** The page behind everything: a base and a lift near the middle. */
    val pageBase: Color = Color.Black,
    val pageLift: Color = Color.White.copy(alpha = 0.022f),
)

val LocalPalette = staticCompositionLocalOf { eternalPalette() }

/** Straight blend in sRGB (the same maths the contrast test uses). */
internal fun mix(a: Color, b: Color, t: Float): Color = Color(
    red = a.red + (b.red - a.red) * t,
    green = a.green + (b.green - a.green) * t,
    blue = a.blue + (b.blue - a.blue) * t,
    alpha = 1f,
)

private fun luminance(c: Color): Double {
    fun f(v: Float): Double = v.toDouble().let { if (it <= 0.03928) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
    return 0.2126 * f(c.red) + 0.7152 * f(c.green) + 0.0722 * f(c.blue)
}

internal fun contrastRatio(a: Color, b: Color): Double {
    val x = luminance(a)
    val y = luminance(b)
    return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
}

/** Pure (no Android classes), so it works in unit tests. [dark] = false gives the light mode. */
fun eternalPalette(dark: Boolean = true, violet: Boolean = false): Palette {
    if (violet) return violetPalette()
    if (!dark) return lightPalette()
    // Pure black and white. The design uses no accent color at all; hierarchy comes from white, grey and borders.
    // Jan 2027 "Morphing Ring" refresh: bg-void/bg-deep, text-secondary/muted/disabled and the glass border alphas
    // below are the exact tokens from that theme (see Glass.kt's dark brushesFor() for the matching glass-surface
    // and glass-sheen gradients).
    val white = Color(0xFFFFFFFF)
    return Palette(
        background = Color(0xFF000000),
        surface = Color(0xFF020204),
        surfaceHigh = Color(0xFF111111),
        glow = white,
        glowSecondary = Color(0xFFA0A0A0),
        highlight = white,
        text = white,
        muted = Color(0xFFA0A0A0),
        onGlow = Color(0xFF000000),
        ok = white,
        warn = Color(0xFFA0A0A0),
        danger = white,
        fonts = FontFamily.SansSerif,
        hairline = Color.White.copy(alpha = 0.15f),
        hairlineStrong = Color.White.copy(alpha = 0.45f),
        borderSoft = Color.White.copy(alpha = 0.15f),
        borderStrong = Color.White.copy(alpha = 0.45f),
        faint = Color(0xFF727272),
        disabled = Color(0xFF555555),
    )
}

/** Frosted alabaster: warm white page, white glass, near-black ink. The values come from the approved light design. */
private fun lightPalette(): Palette {
    val ink = Color(0xFF0A0A0A)
    val black = Color.Black
    return Palette(
        background = Color(0xFFF7F6F2),
        surface = Color(0xFFFFFFFF),
        surfaceHigh = Color(0xFFECEAE4),
        glow = ink,
        glowSecondary = Color(0xFF525252),
        highlight = ink,
        text = ink,
        muted = Color(0xFF525252),
        onGlow = Color(0xFFFFFFFF),
        ok = ink,
        warn = Color(0xFF525252),
        danger = ink,
        fonts = FontFamily.SansSerif,
        dark = false,
        lineBase = black,
        hairline = black.copy(alpha = 0.10f),
        hairlineStrong = black.copy(alpha = 0.36f),
        borderSoft = black.copy(alpha = 0.11f),
        borderStrong = black.copy(alpha = 0.36f),
        faint = Color(0xFF666666),
        disabled = Color(0xFF9E9E9E),
        field = Color(0xFFE2E0DA),
        fieldHigh = Color(0xFFFFFFFF),
        destructive = Color(0xFFB3261E),
        selectedFillA = Color(0xFF161616),
        selectedFillB = Color(0xFF050505),
        selectedBorder = ink,
        selectedText = Color(0xFFFFFFFF),
        switchOnTrack = Color(0xFF0A0A0A),
        switchOnBorder = ink,
        switchKnobOn = Color(0xFFFFFFFF),
        dockTop = Color(0xD1FCFBF8),
        dockBottom = Color(0xF0EEECE6),
        sheetA = Color(0xF0FFFFFF),
        sheetB = Color(0xF5F7F6F2),
        sheetC = Color(0xFAEEECE6),
        sheetEdge = Color.White.copy(alpha = 0.95f),
        sheetHandle = black.copy(alpha = 0.20f),
        pageBase = Color(0xFFEFEDE8),
        pageLift = Color(0xFFFFFFFF),
    )
}

/** Midnight Violet: deep indigo page, violet-tinted glass, lavender ink. Values come from the approved violet design. */
private fun violetPalette(): Palette {
    val lav = Color(0xFFC4B5FD)
    return Palette(
        background = Color(0xFF07050D),
        surface = Color(0xFF0C0816),
        surfaceHigh = Color(0xFF1A1230),
        glow = Color(0xFFA78BFA),
        glowSecondary = Color(0xFFB0A4C8),
        highlight = Color(0xFFEDE9FE),
        text = Color(0xFFFFFFFF),
        muted = Color(0xFFB0A4C8),
        onGlow = Color(0xFF07050D),
        ok = lav,
        warn = Color(0xFFB0A4C8),
        danger = Color(0xFFFFB4AB),
        fonts = FontFamily.SansSerif,
        dark = true,
        violet = true,
        lineBase = lav,
        hairline = lav.copy(alpha = 0.14f),
        hairlineStrong = lav.copy(alpha = 0.55f),
        borderSoft = lav.copy(alpha = 0.18f),
        borderStrong = lav.copy(alpha = 0.55f),
        faint = Color(0xFF9186AB),
        disabled = Color(0xFF564D6B),
        field = Color(0xFF120C22),
        fieldHigh = Color(0xFF0C0816),
        destructive = Color(0xFFFF8A80),
        selectedFillA = Color(0xFF7F4FF0),
        selectedFillB = Color(0xFF6D28D9),
        selectedBorder = lav,
        selectedText = Color(0xFFFFFFFF),
        switchOnTrack = Color(0xFFA78BFA).copy(alpha = 0.34f),
        switchOnBorder = lav.copy(alpha = 0.55f),
        switchKnobOn = Color(0xFFEDE9FE),
        dockTop = Color(0xD90F0A1C),
        dockBottom = Color(0xF505030A),
        sheetA = Color(0xEB241644),
        sheetB = Color(0xF20E091C),
        sheetC = Color(0xFA06040C),
        sheetEdge = Color(0xFFEDE9FE).copy(alpha = 0.28f),
        sheetHandle = lav.copy(alpha = 0.34f),
        pageBase = Color(0xFF07050D),
        pageLift = Color(0xFF2A1B54),
    )
}

// ------------------------------------------------------------------ Fonts

/** Neue Montreal is the app font. Its three weights are looked for in assets/fonts/ (see the README there). */
const val APP_FONT_NAME = "Neue Montreal"

private val NEUE_MONTREAL_FILES = listOf(
    "NeueMontreal-Regular" to FontWeight.Normal,
    "NeueMontreal-Medium" to FontWeight.Medium,
    "NeueMontreal-SemiBold" to FontWeight.SemiBold,
)

private fun bundledFontNames(context: Context): Set<String> = try {
    context.assets.list("fonts")?.toSet() ?: emptySet()
} catch (e: Exception) {
    emptySet()
}

/** True when at least one Neue Montreal file is bundled. Without it the app really is using the system font. */
fun fontAvailable(context: Context): Boolean {
    val present = bundledFontNames(context)
    return NEUE_MONTREAL_FILES.any { fontFileName(it.first, present) != null }
}

/** The bundled file for [name]: .otf or .ttf, whichever exists. */
private fun fontFileName(name: String, present: Set<String>): String? =
    listOf("$name.otf", "$name.ttf").firstOrNull { it in present }

/**
 * The app font family. [systemFont] = true gives the phone's own font. Otherwise Neue Montreal is used;
 * when its files are not bundled, the system font is used and [fontAvailable] says so (the Settings screen shows it).
 */
fun fontsFor(context: Context, systemFont: Boolean): FontFamily =
    if (systemFont) FontFamily.Default else loadFonts(context, NEUE_MONTREAL_FILES, FontFamily.Default)

/**
 * Builds a family from assets/fonts/<name>.otf or .ttf for every name that exists and loads.
 * Missing or unreadable files are skipped; with none left, [fallback] is returned.
 */
@OptIn(ExperimentalTextApi::class)
fun loadFonts(context: Context, names: List<Pair<String, FontWeight>>, fallback: FontFamily): FontFamily {
    val present = bundledFontNames(context)
    val found = ArrayList<Font>()
    for ((name, weight) in names) {
        val file = fontFileName(name, present) ?: continue
        try {
            // Throws when the file is corrupt, so a bad font cannot crash later while drawing text.
            Typeface.createFromAsset(context.assets, "fonts/$file")
            found.add(Font(path = "fonts/$file", assetManager = context.assets, weight = weight))
        } catch (e: Exception) {
            // skip this file
        }
    }
    return if (found.isEmpty()) fallback else FontFamily(found)
}

/** Material typography in the theme's font. Headings use the heaviest weight the font has. */
internal fun typographyFor(fonts: FontFamily, heavy: FontWeight): Typography {
    val d = Typography()
    fun TextStyle.styled(weight: FontWeight? = null): TextStyle =
        copy(fontFamily = fonts, fontWeight = weight ?: fontWeight)
    return Typography(
        displayLarge = d.displayLarge.styled(),
        displayMedium = d.displayMedium.styled(),
        displaySmall = d.displaySmall.styled(),
        headlineLarge = d.headlineLarge.styled(heavy),
        headlineMedium = d.headlineMedium.styled(heavy),
        headlineSmall = d.headlineSmall.styled(heavy),
        titleLarge = d.titleLarge.styled(heavy),
        titleMedium = d.titleMedium.styled(FontWeight.Medium),
        titleSmall = d.titleSmall.styled(FontWeight.Medium),
        bodyLarge = d.bodyLarge.styled(FontWeight.Normal),
        bodyMedium = d.bodyMedium.styled(FontWeight.Normal),
        bodySmall = d.bodySmall.styled(FontWeight.Normal),
        labelLarge = d.labelLarge.styled(FontWeight.Medium),
        labelMedium = d.labelMedium.styled(FontWeight.Medium),
        labelSmall = d.labelSmall.styled(FontWeight.Medium),
    )
}
