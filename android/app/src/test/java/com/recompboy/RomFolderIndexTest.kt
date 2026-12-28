package com.recompboy

import com.recompboy.storage.Folder
import com.recompboy.storage.RomDocument
import com.recompboy.storage.RomFolderCache
import com.recompboy.storage.RomFolderIndex
import com.recompboy.storage.RomRoot
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class RomFolderIndexTest {
    private val gb = RomRoot(Folder.GB, "first", "card", "card:Roms/gb", true)
    private val gbc = RomRoot(Folder.GBC, "second", "card", "card:Roms/gbc", true)
    private fun file(name: String, id: String = name) = RomDocument(id, name, false)
    private fun dir(id: String, name: String) = RomDocument(id, name, true)

    @Test fun mixedExtensionsAndArchivesUseOnlyMetadata() {
        val index = RomFolderIndex.scan(listOf(gb, gbc)) { root, _ ->
            if (root == gb) listOf(file("Color.gBc"), file("One.ZiP"), file("One.srm"), file("two.PNG"))
            else listOf(file("Classic.GB"), file("Two.zip"), file("Color.gbc.bak"), file("other.gba"))
        }
        assertEquals(listOf("Classic", "One"), index.search("", Folder.GB).map { it.title })
        assertEquals(listOf("Color", "Two"), index.search("", Folder.GBC).map { it.title })
        assertEquals("One.ZiP", index.search("one", null).single().document.name)
        assertEquals(4, index.rows.size)
    }

    @Test fun nestedCyclesOverlapsAndDuplicateNames() {
        val visits = mutableListOf<String>()
        val index = RomFolderIndex.scan(listOf(gb, gbc, gb.copy(provider = "other"))) { root, id ->
            visits.add(id)
            when {
                root.provider == "other" -> listOf(file("Game.gb", "A"))
                id == gb.id -> listOf(dir("sub", "Japan"), file("Game.gb", "A"))
                id == "sub" -> listOf(dir(gb.id, "cycle"), file("Game.gb", "B"))
                else -> listOf(file("Game.gb", "B"))
            }
        }
        assertEquals(4, visits.size)
        assertEquals(listOf("Roms/gb", "Roms/gb", "Roms/gb/Japan"), index.rows.map { it.path })
        assertEquals(listOf("A", "A", "B"), index.rows.map { it.document.id })
    }

    @Test fun searchFoldsAccentsPunctuationSpacingAndRanksMatches() {
        val names = listOf("A Star Road.gb", "Star Road (Europe) (Rev 1).gb", "Stár-Road.GB", "Star Runner.gb")
        val index = RomFolderIndex.scan(listOf(gb)) { _, _ -> names.map { file(it) } }
        assertEquals(listOf("Stár-Road", "Star Road (Europe) (Rev 1)", "A Star Road"),
            index.search("  STAR...  roád ", null).map { it.title })
        assertEquals(3, index.search("road star", null).size)
        assertEquals("Star Road (Europe) (Rev 1)", index.search("rev 1 europe star", null).single().title)
        assertTrue(index.search("star missing", null).isEmpty())
        assertEquals(index.rows, index.search("---", null))
    }

    @Test fun revokedAndUnreadableTreesKeepOtherResultsAndCanRetry() {
        val roots = listOf(gb, gbc.copy(granted = false))
        val index = RomFolderIndex.scan(roots) { root, id ->
            assertEquals(gb, root)
            if (id == "bad") throw SecurityException("revoked")
            listOf(file("Good.gb"), dir("bad", "blocked"))
        }
        assertEquals(setOf(Folder.GB, Folder.GBC), index.unavailable)
        assertEquals("Good", index.rows.single().title)
        val cache = RomFolderCache()
        assertTrue(cache.publish(cache.begin(roots), index))
        assertNull(cache.get(roots))
    }

    @Test fun cancelledScanStopsInTheMiddleOfALargeDirectory() {
        var checks = 0
        assertThrows(CancellationException::class.java) {
            RomFolderIndex.scan(listOf(gb), { ++checks > 20 }) { _, _ ->
                List(500) { file("$it.gb") }
            }
        }
        assertEquals(21, checks)
    }

    @Test fun staleResultsCannotReturnAfterDisconnectRescanOrClose() {
        val cache = RomFolderCache()
        val roots = listOf(gb, gbc)
        val index = RomFolderIndex.scan(roots) { root, _ -> listOf(file("${root.slot}.gb")) }
        val old = cache.begin(roots)
        val newest = cache.begin(roots)
        assertTrue(cache.publish(newest, index))
        assertFalse(cache.publish(old, index))
        assertSame(index, cache.get(roots))
        assertNull(cache.get(listOf(gb)))
        assertNull(cache.get(listOf(gb, gbc.copy(granted = false))))
        val refresh = cache.begin(roots)
        cache.cancel()
        assertFalse(cache.publish(refresh, index))
        assertNull(cache.get(roots))
        cache.begin(emptyList())
        assertFalse(cache.publish(newest, index))
    }

    @Test fun tenThousandTitlesHaveStableOrderWithoutRequeryingTheProvider() {
        val docs = List(10000) { file("Race $it (World).gb") }
        var calls = 0
        val index = RomFolderIndex.scan(listOf(gb)) { _, _ -> calls++; docs }
        val reverse = RomFolderIndex.scan(listOf(gb)) { _, _ -> docs.reversed() }
        assertEquals(index.rows, reverse.rows)
        assertEquals(10000, index.search("race", null).size)
        assertEquals("Race 9876 (World)", index.search("world 9876 race", null).single().title)
        assertEquals(1, calls)
    }
}
