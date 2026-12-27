package dev.facet.files.ui

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView

/**
 * Touch feedback through the view system: it needs no vibrate permission and
 * follows the phone's own "touch feedback" setting.
 */
class Haptics(private val view: View, private val enabled: Boolean) {
    fun tap() = play(HapticFeedbackConstants.VIRTUAL_KEY)
    fun select() = play(HapticFeedbackConstants.LONG_PRESS)

    fun success() = play(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.CONFIRM
        else HapticFeedbackConstants.VIRTUAL_KEY,
    )

    fun error() = play(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.REJECT
        else HapticFeedbackConstants.LONG_PRESS,
    )

    private fun play(effect: Int) {
        if (enabled) view.performHapticFeedback(effect)
    }
}

@Composable
fun rememberHaptics(): Haptics {
    val view = LocalView.current
    val enabled = LocalAppearance.current.haptics
    return remember(view, enabled) { Haptics(view, enabled) }
}
