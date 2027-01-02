package dev.facet.files

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.facet.files.term.Shell

/** What one pane of a split screen shows. */
sealed interface Cell {
    data class Files(val tab: Tab) : Cell
    data class Terminal(val shell: Shell) : Cell
}

/** Panes stacked top to bottom. Columns sit side by side on a strip that scrolls sideways. */
class PaneColumn(first: Cell) {
    val cells = mutableStateListOf(first)
    /** The share of the screen's width, or null for the usual one. */
    var width by mutableStateOf<Float?>(null)
}

/** How many panes fit one above another. */
const val MAX_STACK = 3
