package app.smartvpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

// The surfaces of ETERNAL's glass design, in two modes.
//  Dark:  smoked glass, a dark diagonal gradient on black with a soft sheen and a bright hairline.
//  Light: frosted alabaster, white glass fading to warm grey with a white sheen and a dark hairline.
// Both have a soft sheen across the top-left, a hairline border and one bright highlight along the top edge.
// Compose cannot blur what is behind a panel, so the panels are tinted instead.

private class GlassBrushes(val tint: Brush, val sheen: Brush)

private val VIOLET_LAV = Color(0xFFC4B5FD)

private fun violetBrushes() = GlassBrushes(
    tint = Brush.linearGradient(
        0f to Color(0xFFA78BFA).copy(alpha = 0.14f),
        0.48f to Color(0xFF4C1D95).copy(alpha = 0.08f),
        1f to Color(0xFF07050D).copy(alpha = 0.78f),
        start = Offset.Zero,
        end = Offset.Infinite,
    ),
    sheen = Brush.linearGradient(
        0f to Color(0xFFEDE9FE).copy(alpha = 0.09f),
        0.44f to Color(0xFFA78BFA).copy(alpha = 0.025f),
        0.446f to Color.Transparent,
        1f to Color.Transparent,
        start = Offset.Zero,
        end = Offset.Infinite,
    ),
)

private fun brushesFor(dark: Boolean): GlassBrushes = if (dark) {
    // Jan 2027 "Morphing Ring" theme: --glass-surface is a vertical (not diagonal) gradient between two near-black
    // greys at high opacity -- rgba(24,24,28,.72) to rgba(7,7,10,.88) -- with --glass-sheen layered on top as its
    // own vertical highlight (white .08 -> .015 fading out by 52% down the panel). Compose still can't blur what's
    // behind a panel, so both layers are tinted brushes exactly as before; only the direction and stop colors moved
    // to match the new spec.
    GlassBrushes(
        tint = Brush.verticalGradient(
            0f to Color(0xFF18181C).copy(alpha = 0.72f),
            1f to Color(0xFF07070A).copy(alpha = 0.88f),
        ),
        sheen = Brush.verticalGradient(
            0f to Color.White.copy(alpha = 0.08f),
            0.45f to Color.White.copy(alpha = 0.015f),
            0.52f to Color.Transparent,
            1f to Color.Transparent,
        ),
    )
} else {
    GlassBrushes(
        tint = Brush.linearGradient(
            0f to Color.White.copy(alpha = 0.86f),
            0.48f to Color.White.copy(alpha = 0.56f),
            1f to Color(0xFFEBE9E3).copy(alpha = 0.78f),
            start = Offset.Zero,
            end = Offset.Infinite,
        ),
        sheen = Brush.linearGradient(
            0f to Color.White.copy(alpha = 0.55f),
            0.44f to Color.White.copy(alpha = 0.14f),
            0.446f to Color.Transparent,
            1f to Color.Transparent,
            start = Offset.Zero,
            end = Offset.Infinite,
        ),
    )
}

private fun Modifier.smoked(shape: Shape, strong: Boolean, highlight: Boolean): Modifier = composed {
    val p = LocalPalette.current
    val brushes = remember(p.dark, p.violet) { if (p.violet) violetBrushes() else brushesFor(p.dark) }
    val topLine = if (p.violet) Color(0xFFEDE9FE).copy(alpha = 0.45f) else Color.White.copy(alpha = if (p.dark) 0.55f else 0.95f)
    this
        .background(if (p.violet) Color(0xFF07050D) else if (p.dark) Color(0xFF07070A) else Color.Transparent, shape)
        .background(brushes.tint, shape)
        .background(brushes.sheen, shape)
        .border(1.dp, if (strong) p.borderStrong else p.borderSoft, shape)
        .drawBehind {
            if (highlight) {
                // The thin bright line along the top edge, from about 16% to 56% of the width.
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(Color.Transparent, topLine, Color.Transparent),
                        startX = size.width * 0.16f,
                        endX = size.width * 0.56f,
                    ),
                    start = Offset(size.width * 0.16f, 0.5f),
                    end = Offset(size.width * 0.56f, 0.5f),
                    strokeWidth = 1.dp.toPx(),
                )
            }
        }
}

/** A page card. [selected] strengthens its border. */
fun Modifier.glass(shape: Shape, selected: Boolean = false): Modifier =
    smoked(shape, selected, highlight = true)

/** A row or button outline. */
fun Modifier.outlinedPill(shape: Shape, selected: Boolean = false): Modifier =
    smoked(shape, selected, highlight = true)

fun Modifier.glassDock(shape: Shape): Modifier = smoked(shape, false, highlight = true)

fun Modifier.actionPill(shape: Shape, strong: Boolean): Modifier =
    smoked(shape, strong, highlight = strong)

/** A thin round outline at the given strength (0..1 of the mode's line color). */
fun Modifier.glassRing(alpha: Float): Modifier = composed {
    this.border(1.dp, LocalPalette.current.lineBase.copy(alpha = alpha), CircleShape)
}
