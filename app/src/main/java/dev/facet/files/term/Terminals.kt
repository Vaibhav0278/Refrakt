package dev.facet.files.term

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import java.io.File

class Shell(val number: Int, val session: TerminalSession)

private const val TAG = "Terminal"
private const val SHELL = "/system/bin/sh"
private const val HISTORY_ROWS = 2000

/**
 * The open shells. They belong to the process rather than a screen, so that they
 * keep running while files are browsed. Used from the main thread only.
 */
object Terminals : TerminalSessionClient {
    val shells = mutableStateListOf<Shell>()
    var current by mutableStateOf<Shell?>(null)
    /** The view on screen, if the terminal is showing. */
    var view: TerminalView? = null
    private var app: Context? = null
    private var next = 1

    /** Starts the phone's own shell in [folder]. */
    fun open(context: Context, folder: String) {
        app = context.applicationContext
        val home = File(context.filesDir, "home").apply { mkdirs() }
        val environment = HashMap(System.getenv()).apply {
            put("HOME", home.path)
            put("TMPDIR", context.cacheDir.path)
            put("TERM", "xterm-256color")
            put("COLORTERM", "truecolor")
            put("LANG", "en_US.UTF-8")
        }
        val session = TerminalSession(
            SHELL,
            folder,
            arrayOf("sh"),
            environment.map { "${it.key}=${it.value}" }.toTypedArray(),
            HISTORY_ROWS,
            this,
        )
        val shell = Shell(next++, session)
        shells.add(shell)
        current = shell
    }

    fun close(shell: Shell) {
        // A shell that was never shown has no process yet, and must not be signalled.
        if (shell.session.emulator != null) shell.session.finishIfRunning()
        remove(shell.session)
    }

    private fun remove(session: TerminalSession) {
        val index = shells.indexOfFirst { it.session === session }
        if (index < 0) return
        val removed = shells.removeAt(index)
        if (current === removed) current = shells.getOrNull(index.coerceAtMost(shells.lastIndex))
    }

    fun paste() {
        val clipboard = app?.getSystemService(ClipboardManager::class.java) ?: return
        val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(app) ?: return
        current?.session?.emulator?.paste(text.toString())
    }

    override fun onTextChanged(changedSession: TerminalSession) {
        view?.let { if (it.currentSession === changedSession) it.onScreenUpdated() }
    }

    override fun onTitleChanged(changedSession: TerminalSession) = Unit

    /** Typing "exit" closes the tab. */
    override fun onSessionFinished(finishedSession: TerminalSession) = remove(finishedSession)

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
        app?.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Terminal", text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession) = paste()

    override fun onBell(session: TerminalSession) = Unit
    override fun onColorsChanged(session: TerminalSession) {
        view?.invalidate()
    }

    override fun onTerminalCursorStateChange(state: Boolean) = Unit
    override fun getTerminalCursorStyle(): Int? = null

    override fun logError(tag: String?, message: String?) {
        Log.e(TAG, message.orEmpty())
    }

    override fun logWarn(tag: String?, message: String?) {
        Log.w(TAG, message.orEmpty())
    }

    override fun logInfo(tag: String?, message: String?) = Unit
    override fun logDebug(tag: String?, message: String?) = Unit
    override fun logVerbose(tag: String?, message: String?) = Unit

    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
        Log.e(TAG, message.orEmpty(), e)
    }

    override fun logStackTrace(tag: String?, e: Exception?) {
        Log.e(TAG, "Error", e)
    }
}
