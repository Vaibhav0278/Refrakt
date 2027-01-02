package dev.facet.files

import dev.facet.files.term.Shell

/** What one pane of a split screen shows. */
sealed interface Cell {
    data class Files(val tab: Tab) : Cell
    data class Terminal(val shell: Shell) : Cell
}

/** The sizes of the first of two panes that can be chosen, as a share of the screen. */
val SPLIT_RATIOS = 0.3f..0.7f
