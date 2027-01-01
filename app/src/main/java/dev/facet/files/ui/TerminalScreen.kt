package dev.facet.files.ui

import android.content.Context
import android.graphics.Typeface
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import dev.facet.files.FilesViewModel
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

/** The shells opened from folders, with the keys that phone keyboards lack. */
@Composable
fun TerminalScreen(model: FilesViewModel) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val haptics = rememberHaptics()
    val modifiers = remember { Modifiers() }
    val prefs = remember { context.getSharedPreferences("facet", Context.MODE_PRIVATE) }
    var font by remember { mutableStateOf(prefs.getInt("terminalFont", DEFAULT_FONT)) }
    var client by remember { mutableStateOf<ViewClient?>(null) }
    val current = Terminals.current

    fun leave() {
        model.overlay = null
        // Commands may have changed what is on screen.
        model.refresh()
    }
    BackHandler(onBack = ::leave)
    // The last shell exited or was closed.
    LaunchedEffect(Terminals.shells.isEmpty()) { if (Terminals.shells.isEmpty()) leave() }
    DisposableEffect(Unit) { onDispose { Terminals.view = null } }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ActionIcon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to files", ::leave)
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                    Terminals.shells.forEach { shell ->
                        FilterChip(
                            selected = shell === current,
                            onClick = {
                                haptics.tap()
                                Terminals.current = shell
                            },
                            label = { Text("Shell ${shell.number}") },
                            modifier = Modifier.padding(end = 6.dp),
                        )
                    }
                }
                ActionIcon(Icons.Rounded.Add, "New shell") { model.openTerminal(context, model.tab.path) }
                ActionIcon(Icons.Rounded.ContentPaste, "Paste", Terminals::paste)
                ActionIcon(Icons.Rounded.Close, "Close shell") { Terminals.current?.let(Terminals::close) }
            }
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
                        keepScreenOn = false
                        Terminals.view = this
                        client = created
                        post { created.showKeyboard() }
                    }
                },
                update = { view ->
                    view.setTextSize(with(density) { font.sp.toPx() }.roundToInt())
                    // Attaching again is ignored if this shell is already attached.
                    current?.let { if (view.attachSession(it.session)) view.onScreenUpdated() }
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            extraKeys.forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { key ->
                        val down = (key == ExtraKey.Ctrl && modifiers.ctrl) || (key == ExtraKey.Alt && modifiers.alt)
                        Box(
                            Modifier
                                .weight(1f)
                                .height(40.dp)
                                .background(if (down) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                .clickable {
                                    haptics.tap()
                                    press(key, Terminals.view, modifiers)
                                    client?.showKeyboard()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(key.label, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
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
