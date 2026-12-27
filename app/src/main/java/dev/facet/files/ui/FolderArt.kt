package dev.facet.files.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp

/** A folder with two sheets peeking out and an optional symbol at its bottom right. */
@Composable
fun FolderArt(
    size: Dp,
    glyph: ImageVector?,
    modifier: Modifier = Modifier,
    color: Color? = LocalAppearance.current.folderColor,
) {
    val palette = LocalLightScheme.current
    val body = color ?: palette.primary
    // Keep the symbol readable on whatever color was picked.
    val ink = when {
        color == null -> palette.onPrimary
        color.luminance() > 0.4f -> Color(0xFF1A1C20)
        else -> Color.White
    }
    Box(modifier.size(size)) {
        Canvas(Modifier.size(size)) {
            // Draw on a 100 x 100 grid, stretched to the icon's size.
            scale(this.size.width / 100f, pivot = Offset.Zero) { drawFolder(body) }
        }
        if (glyph != null) {
            Icon(
                glyph,
                null,
                Modifier.offset(x = size * 0.56f, y = size * 0.54f).size(size * 0.34f),
                ink,
            )
        }
    }
}

private fun DrawScope.drawFolder(color: Color) {
    fun panel(x: Float, y: Float, width: Float, height: Float, radius: Float, fill: Color) =
        drawRoundRect(fill, Offset(x, y), Size(width, height), CornerRadius(radius))

    val back = lerp(color, Color.Black, 0.3f)
    panel(8f, 10f, 40f, 22f, 8f, back)
    panel(8f, 18f, 84f, 66f, 10f, back)
    rotate(-4f, Offset(50f, 50f)) { panel(18f, 22f, 64f, 40f, 6f, lerp(color, Color.White, 0.7f)) }
    rotate(3f, Offset(50f, 50f)) { panel(17f, 30f, 66f, 40f, 6f, lerp(color, Color.White, 0.35f)) }

    // The front flap, with a raised tab that slopes down on the left.
    val front = Path().apply {
        moveTo(5f, 46f)
        quadraticTo(5f, 36f, 15f, 36f)
        lineTo(38f, 36f)
        quadraticTo(42f, 36f, 45f, 39f)
        lineTo(50f, 44f)
        quadraticTo(52f, 46f, 56f, 46f)
        lineTo(85f, 46f)
        quadraticTo(95f, 46f, 95f, 56f)
        lineTo(95f, 82f)
        quadraticTo(95f, 92f, 85f, 92f)
        lineTo(15f, 92f)
        quadraticTo(5f, 92f, 5f, 82f)
        close()
    }
    drawPath(front, color)
}
