package dev.facet.files.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp

private val slate = Color(0xFF232B3A)

/** A folder with two sheets peeking out and an optional symbol on its front. */
@Composable
fun FolderArt(size: Dp, color: Color, glyph: ImageVector?, modifier: Modifier = Modifier) {
    Box(modifier.size(size), contentAlignment = Alignment.TopCenter) {
        Canvas(Modifier.size(size)) {
            // All geometry is in fractions of the icon's width.
            fun panel(x: Float, y: Float, w: Float, h: Float, radius: Float, fill: Color) = drawRoundRect(
                fill,
                Offset(x * this.size.width, y * this.size.width),
                Size(w * this.size.width, h * this.size.width),
                CornerRadius(radius * this.size.width),
            )
            val back = lerp(color, slate, 0.2f)
            panel(0.07f, 0.08f, 0.42f, 0.24f, 0.08f, back)
            panel(0.07f, 0.17f, 0.86f, 0.68f, 0.10f, back)
            tilted(-4f) { panel(0.17f, 0.21f, 0.66f, 0.40f, 0.06f, lerp(color, Color.White, 0.6f)) }
            tilted(3f) { panel(0.16f, 0.29f, 0.68f, 0.40f, 0.06f, color) }
            drawRoundRect(
                Brush.verticalGradient(
                    listOf(lerp(color, slate, 0.45f), lerp(color, slate, 0.72f)),
                    startY = 0.40f * this.size.width,
                    endY = 0.93f * this.size.width,
                ),
                Offset(0.04f * this.size.width, 0.40f * this.size.width),
                Size(0.92f * this.size.width, 0.53f * this.size.width),
                CornerRadius(0.12f * this.size.width),
            )
        }
        if (glyph != null) {
            Icon(glyph, null, Modifier.offset(y = size * 0.485f).size(size * 0.36f), Color.White)
        }
    }
}

private fun DrawScope.tilted(degrees: Float, draw: DrawScope.() -> Unit) = rotate(degrees, block = draw)
