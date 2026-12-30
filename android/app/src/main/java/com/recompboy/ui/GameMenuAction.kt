package com.recompboy.ui

import androidx.annotation.DrawableRes
import com.recompboy.R

internal enum class GameMenuAction(val label: String, @DrawableRes val icon: Int) {
    PAUSE("Resume", R.drawable.ic_resume),
    EDIT_TOUCH("Edit touch layout", R.drawable.ic_touch),
    FAST_FORWARD("Fast forward", R.drawable.ic_fast_forward),
    GUIDE("Guide", R.drawable.ic_guide),
    REWIND("Rewind", R.drawable.ic_rewind),
    SAVE("Save state", R.drawable.ic_save),
    LOAD("Load state", R.drawable.ic_load),
    DISPLAY("Display", R.drawable.ic_display),
    CONTROLS("Controls", R.drawable.ic_controls),
    TOUCH("Show controls", R.drawable.ic_touch),
    CHEATS("Cheats", R.drawable.ic_cheats),
    COVER("Set cover art", R.drawable.ic_cover),
    EXIT("Exit game", R.drawable.ic_exit);

    val opensDialog: Boolean
        get() = when (this) {
            PAUSE, GUIDE, REWIND, TOUCH -> false
            else -> true
        }

    /** Each drawer section corresponds to one row on the companion display. */
    class Section(val title: String, vararg val actions: GameMenuAction)

    companion object {
        val sections = listOf(
            Section("Play", PAUSE, EDIT_TOUCH, FAST_FORWARD, GUIDE),
            Section("Progress", REWIND, SAVE, LOAD),
            Section("Settings", DISPLAY, CONTROLS, TOUCH),
            Section("More", CHEATS, COVER, EXIT)
        )
    }
}
