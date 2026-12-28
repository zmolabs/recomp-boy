package com.recompboy.storage

enum class Folder(val key: String, val writable: Boolean) {
    DATA("saf_tree_uri", true), // Keep the original data root across upgrades.
    GB("gb_rom_tree_uri", false),
    GBC("gbc_rom_tree_uri", false),
    COPIES("save_copies_tree_uri", true)
}

/** All tree grants are shared by URI, even when the picker was opened for just one row. */
class FolderPreferences(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Unit,
    private val take: (String, Boolean) -> Unit,
    private val release: (String, Boolean, Boolean) -> Unit
) {
    fun selected(folder: Folder): String? = read(folder.key)

    fun picked(folder: Folder, uri: String?) {
        if (uri == null) return
        // Re-selecting the same tree can repair a revoked grant.
        take(uri, folder.writable)
        replace(folder, uri)
    }

    fun disconnect(folder: Folder) {
        require(folder != Folder.DATA) // Never silently switch battery saves to internal storage.
        replace(folder, null)
    }

    private fun replace(folder: Folder, uri: String?) {
        val old = selected(folder)
        if (old == uri) return
        write(folder.key, uri)
        if (old == null) return

        val remaining = Folder.entries.filter { selected(it) == old }
        val dropRead = remaining.isEmpty()
        val dropWrite = folder.writable && remaining.none { it.writable }
        if (dropRead || dropWrite) release(old, dropRead, dropWrite)
    }
}
