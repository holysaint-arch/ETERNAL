package app.smartvpn

import androidx.compose.ui.graphics.Color
import app.smartvpn.ui.eternalPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The single glass palette keeps its exact colors and stays readable. */
class PaletteTest {
    private fun lum(c: Color): Double {
        fun f(v: Float): Double = v.toDouble().let { if (it <= 0.03928) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
        return 0.2126 * f(c.red) + 0.7152 * f(c.green) + 0.0722 * f(c.blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val x = lum(a)
        val y = lum(b)
        return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
    }

    @Test
    fun exactColors() {
        val p = eternalPalette()
        assertEquals(Color(0xFF000000), p.background)
        assertEquals(Color(0xFF020204), p.surface) // Jan 2027 "Morphing Ring" theme's --bg-deep
        assertEquals(Color(0xFF111111), p.surfaceHigh)
        assertEquals(Color(0xFFFFFFFF), p.text)
        assertEquals(Color(0xFFA0A0A0), p.muted)
        assertEquals(Color(0xFFFFFFFF), p.glow)
        assertEquals(Color(0xFF000000), p.onGlow)
    }

    @Test
    fun textIsReadableOnEverySurface() {
        val p = eternalPalette()
        for (bg in listOf(p.background, p.surface, p.surfaceHigh)) {
            for ((name, fg) in listOf("text" to p.text, "muted" to p.muted, "ok" to p.ok, "warn" to p.warn, "danger" to p.danger)) {
                assertTrue("$name on $bg is ${contrast(fg, bg)}", contrast(fg, bg) >= 4.5)
            }
        }
    }

    @Test
    fun buttonTextAndAccent() {
        val p = eternalPalette()
        assertTrue("onGlow on glow ${contrast(p.onGlow, p.glow)}", contrast(p.onGlow, p.glow) >= 4.5)
        assertTrue("glow on background ${contrast(p.glow, p.background)}", contrast(p.glow, p.background) >= 7.0)
    }

    @Test
    fun lightPaletteKeepsItsColors() {
        val p = eternalPalette(dark = false)
        assertEquals(false, p.dark)
        assertEquals(Color(0xFFF7F6F2), p.background)
        assertEquals(Color(0xFFFFFFFF), p.surface)
        assertEquals(Color(0xFFECEAE4), p.surfaceHigh)
        assertEquals(Color(0xFF0A0A0A), p.text)
        assertEquals(Color(0xFF525252), p.muted)
        assertEquals(Color(0xFF0A0A0A), p.glow)
        assertEquals(Color(0xFFFFFFFF), p.onGlow)
    }

    @Test
    fun lightTextIsReadableOnEverySurface() {
        val p = eternalPalette(dark = false)
        for (bg in listOf(p.background, p.surface, p.surfaceHigh)) {
            for ((name, fg) in listOf("text" to p.text, "muted" to p.muted, "faint" to p.faint, "ok" to p.ok, "warn" to p.warn, "danger" to p.danger, "destructive" to p.destructive)) {
                assertTrue("light $name on $bg is ${contrast(fg, bg)}", contrast(fg, bg) >= 4.5)
            }
        }
    }

    @Test
    fun lightButtonsAndSelectedTab() {
        val p = eternalPalette(dark = false)
        assertTrue("onGlow on glow ${contrast(p.onGlow, p.glow)}", contrast(p.onGlow, p.glow) >= 4.5)
        assertTrue("glow on background ${contrast(p.glow, p.background)}", contrast(p.glow, p.background) >= 7.0)
        assertTrue("selected text ${contrast(p.selectedText, p.selectedFillB)}", contrast(p.selectedText, p.selectedFillB) >= 7.0)
    }

    @Test
    fun violetKeepsItsColorsAndIsDark() {
        val p = eternalPalette(dark = true, violet = true)
        assertTrue(p.dark && p.violet)
        assertEquals(Color(0xFF07050D), p.background)
        assertEquals(Color(0xFF0C0816), p.surface)
        assertEquals(Color(0xFFA78BFA), p.glow)
    }

    @Test
    fun violetTextIsReadableOnEverySurface() {
        val p = eternalPalette(dark = true, violet = true)
        for (bg in listOf(p.background, p.surface, p.surfaceHigh)) {
            for ((name, fg) in listOf("text" to p.text, "muted" to p.muted, "faint" to p.faint, "ok" to p.ok, "warn" to p.warn, "danger" to p.danger, "destructive" to p.destructive)) {
                assertTrue("violet $name on $bg is ${contrast(fg, bg)}", contrast(fg, bg) >= 4.5)
            }
        }
    }

    @Test
    fun violetButtonsAndSelectedTab() {
        val p = eternalPalette(dark = true, violet = true)
        assertTrue("onGlow on glow ${contrast(p.onGlow, p.glow)}", contrast(p.onGlow, p.glow) >= 4.5)
        assertTrue("selected text A ${contrast(p.selectedText, p.selectedFillA)}", contrast(p.selectedText, p.selectedFillA) >= 4.5)
        assertTrue("selected text B ${contrast(p.selectedText, p.selectedFillB)}", contrast(p.selectedText, p.selectedFillB) >= 4.5)
    }
}
