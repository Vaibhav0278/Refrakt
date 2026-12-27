package dev.facet.files.ui

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** User choices that reach deep into the UI. */
data class Appearance(
    /** Null follows the theme. */
    val folderColor: Color? = null,
    val iconScale: Float = 1f,
    val haptics: Boolean = true,
)

val LocalAppearance = staticCompositionLocalOf { Appearance() }
