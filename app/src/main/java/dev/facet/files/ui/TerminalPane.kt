package dev.facet.files.ui

import android.content.Context
import android.graphics.Typeface
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.facet.files.term.Shell
import dev.facet.files.term.Terminals
import kotlin.math.roundToInt

private const val MIN_FONT = 7
private const val MAX_FONT = 32
private const val DEFAULT_FONT = 13

/** Ctrl and Alt on the extra row stay down for the next key. */
private class Modifiers {
    var ctrl by mutableStateOf(false)
    var alt by mutableStateOf(false)

    fun takeCtrl() = ctrl.also { ctrl = false }
    fun takeAlt() = alt.also { alt = false }
}

private class ViewClient(
    private val view: TerminalView,
    private val modifiers: Modifiers,
    private val zoom: (bigger: Boolean) -> Unit,
) : TerminalViewClient {
    fun showKeyboard() {
        view.requestFocus()
        view.context.getSystemService(InputMethodManager::class.java).showSoftInput(view, 0)
    }

    fun hideKeyboard() {
        if (!view.hasFocus()) return
        view.clearFocus()
        view.context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
    }

    override fun onScale(scale: Float): Float {
        if (scale in 0.9f..1.1f) return scale
        zoom(scale > 1f)
        return 1f
    }

    override fun onSingleTapUp(e: MotionEvent?) = showKeyboard()
    override fun shouldBackButtonBeMappedToEscape() = false
    override fun shouldEnforceCharBasedInput() = true
    override fun shouldUseCtrlSpaceWorkaround() = false
    override fun isTerminalViewSelected() = true
    override fun copyModeChanged(copyMode: Boolean) = Unit
    override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?) = false
    override fun onKeyUp(keyCode: Int, e: KeyEvent?) = false
    override fun onLongPress(event: MotionEvent?) = false
    override fun readControlKey() = modifiers.takeCtrl()
    override fun readAltKey() = modifiers.takeAlt()
    override fun readShiftKey() = false
    override fun readFnKey() = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?) = false
    override fun onEmulatorSet() = Unit
    override fun logError(tag: String?, message: String?) {
        Log.e("Terminal", message.orEmpty())
    }

    override fun logWarn(tag: String?, message: String?) = Unit
    override fun logInfo(tag: String?, message: String?) = Unit
    override fun logDebug(tag: String?, message: String?) = Unit
    override fun logVerbose(tag: String?, message: String?) = Unit
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
        Log.e("Terminal", message.orEmpty(), e)
    }

    override fun logStackTrace(tag: String?, e: Exception?) {
        Log.e("Terminal", "Error", e)
    }
}

private sealed class ExtraKey(val label: String) {
    class Code(label: String, val code: Int) : ExtraKey(label)
    class Char(label: String) : ExtraKey(label)
    data object Ctrl : ExtraKey("CTRL")
    data object Alt : ExtraKey("ALT")
}

private val extraKeys = listOf(
    listOf(
        ExtraKey.Code("ESC", KeyEvent.KEYCODE_ESCAPE), ExtraKey.Char("/"), ExtraKey.Char("|"), ExtraKey.Char("-"),
        ExtraKey.Code("HOME", KeyEvent.KEYCODE_MOVE_HOME), ExtraKey.Code("↑", KeyEvent.KEYCODE_DPAD_UP),
        ExtraKey.Code("END", KeyEvent.KEYCODE_MOVE_END), ExtraKey.Code("PGUP", KeyEvent.KEYCODE_PAGE_UP),
    ),
    listOf(
        ExtraKey.Code("TAB", KeyEvent.KEYCODE_TAB), ExtraKey.Ctrl, ExtraKey.Alt, ExtraKey.Char("~"),
        ExtraKey.Code("←", KeyEvent.KEYCODE_DPAD_LEFT), ExtraKey.Code("↓", KeyEvent.KEYCODE_DPAD_DOWN),
        ExtraKey.Code("→", KeyEvent.KEYCODE_DPAD_RIGHT), ExtraKey.Code("PGDN", KeyEvent.KEYCODE_PAGE_DOWN),
    ),
)

/** One shell, with the keys that phone keyboards lack while it is focused. */
@Composable
fun TerminalPane(shell: Shell, focused: Boolean, onTouching: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val haptics = rememberHaptics()
    val modifiers = remember { Modifiers() }
    val prefs = remember { context.getSharedPreferences("facet", Context.MODE_PRIVATE) }
    var font by remember { mutableStateOf(prefs.getInt("terminalFont", DEFAULT_FONT)) }
    var shown by remember { mutableStateOf<ViewClient?>(null) }

    // The keyboard goes away with the focus.
    LaunchedEffect(focused, shown) {
        val client = shown ?: return@LaunchedEffect
        if (focused) client.showKeyboard() else client.hideKeyboard()
    }

    Column(modifier) {
        AndroidView(
            factory = { viewContext ->
                TerminalView(viewContext, null).apply {
                    val created = ViewClient(this, modifiers) { bigger ->
                        font = (font + if (bigger) 1 else -1).coerceIn(MIN_FONT, MAX_FONT)
                        prefs.edit().putInt("terminalFont", font).apply()
                    }
                    setTerminalViewClient(created)
                    // The size must be set first: it creates what draws the text.
                    setTextSize(with(density) { font.sp.toPx() }.roundToInt())
                    setTypeface(Typeface.MONOSPACE)
                    setBackgroundColor(android.graphics.Color.BLACK)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    attachSession(shell.session)
                    Terminals.views[shell.session] = this
                    post { shown = created }
                }
            },
            update = { view ->
                view.setTextSize(with(density) { font.sp.toPx() }.roundToInt())
                view.onScreenUpdated()
            },
            onRelease = { view -> Terminals.views.remove(shell.session, view) },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                // Dragging inside the terminal selects and scrolls; it must not move the panes.
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        onTouching(true)
                        try {
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                            } while (event.changes.any { it.pressed })
                        } finally {
                            onTouching(false)
                        }
                    }
                },
        )
        if (focused) {
            extraKeys.forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { key ->
                        val down = (key == ExtraKey.Ctrl && modifiers.ctrl) || (key == ExtraKey.Alt && modifiers.alt)
                        Box(
                            Modifier
                                .weight(1f)
                                .height(34.dp)
                                .background(if (down) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                .clickable {
                                    haptics.tap()
                                    press(key, Terminals.views[shell.session], modifiers)
                                    shown?.showKeyboard()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                key.label,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun press(key: ExtraKey, view: TerminalView?, modifiers: Modifiers) {
    if (view == null || view.currentSession?.emulator == null) return
    when (key) {
        ExtraKey.Ctrl -> modifiers.ctrl = !modifiers.ctrl
        ExtraKey.Alt -> modifiers.alt = !modifiers.alt
        is ExtraKey.Char -> view.inputCodePoint(key.label.codePointAt(0), false, false)
        is ExtraKey.Code -> {
            var held = 0
            if (modifiers.takeCtrl()) held = held or KeyHandler.KEYMOD_CTRL
            if (modifiers.takeAlt()) held = held or KeyHandler.KEYMOD_ALT
            view.handleKeyCode(key.code, held)
        }
    }
}
