package com.recompboy

import com.recompboy.storage.Folder
import com.recompboy.storage.FolderPreferences
import org.junit.Assert.*
import org.junit.Test

class FolderPreferencesTest {
    private val values = mutableMapOf<String, String?>()
    private val grants = mutableMapOf<String, Boolean>() // present = read, true = also write
    private val folders = FolderPreferences(
        read = { values[it] },
        write = { key, uri -> values[key] = uri },
        take = { uri, writable ->
            if (uri == "denied") throw SecurityException()
            grants[uri] = writable || grants[uri] == true
        },
        release = { uri, read, write ->
            if (read) grants.remove(uri) else if (write) grants[uri] = false
        }
    )

    @Test fun defaultsAndIndependentKeys() {
        Folder.entries.forEach { assertNull(folders.selected(it)) }
        Folder.entries.forEach { folders.picked(it, it.name) }
        Folder.entries.forEach { assertEquals(it.name, folders.selected(it)) }
        assertEquals(mapOf("DATA" to true, "GB" to false, "GBC" to false, "COPIES" to true), grants)
    }

    @Test fun cancelledOrDeniedReplacementKeepsOldSelection() {
        folders.picked(Folder.GB, "original")
        folders.picked(Folder.GB, null)
        assertThrows(SecurityException::class.java) { folders.picked(Folder.GB, "denied") }
        assertEquals("original", folders.selected(Folder.GB))
        assertEquals(mapOf("original" to false), grants)
    }

    @Test fun legacyRootSurvivesSharedRowsAndCannotBeDisconnected() {
        values["saf_tree_uri"] = "root"
        grants["root"] = true
        folders.picked(Folder.GB, "root")
        folders.picked(Folder.COPIES, "root")
        folders.disconnect(Folder.COPIES)
        folders.picked(Folder.GB, "new")
        assertThrows(IllegalArgumentException::class.java) { folders.disconnect(Folder.DATA) }
        assertEquals("root", folders.selected(Folder.DATA))
        assertEquals(true, grants["root"])
    }

    @Test fun sharedSourcesRetainOnlyReadUntilLastDisconnect() {
        folders.picked(Folder.GB, "shared")
        folders.picked(Folder.GBC, "shared")
        folders.picked(Folder.COPIES, "shared")
        assertEquals(true, grants["shared"])
        folders.picked(Folder.COPIES, "copies")
        assertEquals(false, grants["shared"])
        folders.disconnect(Folder.GBC)
        assertEquals(false, grants["shared"])
        folders.disconnect(Folder.GB)
        assertEquals(mapOf("copies" to true), grants)
        folders.disconnect(Folder.COPIES)
        assertTrue(grants.isEmpty())
    }

    @Test fun replacingRootPreservesSourceAndReselectionRepairsRevocation() {
        folders.picked(Folder.DATA, "old")
        folders.picked(Folder.GBC, "old")
        folders.picked(Folder.DATA, "new")
        assertEquals(false, grants["old"])
        grants.clear()
        folders.picked(Folder.DATA, "new")
        assertEquals(true, grants["new"])
    }
}
