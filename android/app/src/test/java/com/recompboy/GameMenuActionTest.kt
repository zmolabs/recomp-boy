package com.recompboy

import com.recompboy.ui.GameMenuAction
import com.recompboy.ui.GameMenuAction.*
import org.junit.Assert.assertEquals
import org.junit.Test

class GameMenuActionTest {
    @Test
    fun drawerSectionsMatchTheCompanionGrid() {
        assertEquals(
            listOf(
                listOf(PAUSE, EDIT_TOUCH, FAST_FORWARD, GUIDE),
                listOf(REWIND, SAVE, LOAD),
                listOf(DISPLAY, CONTROLS, TOUCH),
                listOf(CHEATS, COVER, EXIT)
            ),
            GameMenuAction.sections.map { it.actions.toList() }
        )
    }

    @Test
    fun bothMenusOfferEachActionExactlyOnce() {
        val tiles = GameMenuAction.sections.flatMap { it.actions.toList() }
        assertEquals(GameMenuAction.entries.toList(), tiles.sortedBy { it.ordinal })
    }

    @Test
    fun touchReaderAndImmediateActionsDoNotEnterModalSettings() {
        assertEquals(
            setOf(GUIDE, TOUCH, PAUSE, REWIND),
            GameMenuAction.entries.filterNot { it.opensDialog }.toSet()
        )
    }
}
