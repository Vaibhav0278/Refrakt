package dev.facet.files.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Hue runs around the wheel and saturation from the centre outwards. */
@Composable
fun ColorWheel(hue: Float, saturation: Float, onPick: (hue: Float, saturation: Float) -> Unit) {
    val pick by rememberUpdatedState(onPick)
    Canvas(
        Modifier.size(220.dp).pointerInput(Unit) {
            fun report(position: Offset) {
                val radius = size.width / 2f
                val x = position.x - radius
                val y = position.y - radius
                val degrees = atan2(y, x) * 180f / PI.toFloat()
                pick((degrees + 360f) % 360f, (hypot(x, y) / radius).coerceIn(0f, 1f))
            }
            awaitEachGesture {
                val down = awaitFirstDown()
                // Consuming keeps the page from scrolling under the finger.
                down.consume()
                report(down.position)
                drag(down.id) {
                    it.consume()
                    report(it.position)
                }
            }
        },
    ) {
        val hues = listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red)
        drawCircle(Brush.sweepGradient(hues))
        drawCircle(Brush.radialGradient(listOf(Color.White, Color.Transparent)))
        val radians = hue * PI.toFloat() / 180f
        val radius = size.width / 2f
        val marker = center + Offset(cos(radians), sin(radians)) * (saturation * radius)
        drawCircle(Color.White, 10.dp.toPx(), marker, style = Stroke(3.dp.toPx()))
        drawCircle(Color.Black, 12.dp.toPx(), marker, style = Stroke(1.dp.toPx()))
    }
}
