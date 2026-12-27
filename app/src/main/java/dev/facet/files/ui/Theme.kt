package dev.facet.files.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Category colours, chosen to read on both light and dark backgrounds. */
object Accent {
    val blue = Color(0xFF3B82F6)
    val green = Color(0xFF22A06B)
    val red = Color(0xFFE5534B)
    val purple = Color(0xFF9B6DDF)
    val amber = Color(0xFFD99100)
    val teal = Color(0xFF12A5A5)
    val pink = Color(0xFFD9558F)
}

/** The light palette, whatever the current mode: folders keep its richer colour in the dark. */
val LocalLightScheme = staticCompositionLocalOf { lightColorScheme() }

@Composable
fun FacetTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val dynamic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val light =
        if (dynamic) dynamicLightColorScheme(context) else lightColorScheme(primary = Color(0xFF00639B))
    val colors = when {
        !dark -> light
        dynamic -> dynamicDarkColorScheme(context)
        else -> darkColorScheme(primary = Color(0xFF8FD0FF))
    }
    CompositionLocalProvider(LocalLightScheme provides light) {
        MaterialTheme(colorScheme = colors, content = content)
    }
}
