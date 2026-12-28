package com.recompboy.storage

import java.text.Normalizer
import java.util.concurrent.CancellationException

private val marks = Regex("\\p{M}+")
private val gaps = Regex("[^\\p{L}\\p{N}]+")
private fun searchKey(value: String): String {
    val folded = Normalizer.normalize(value.lowercase(), Normalizer.Form.NFD)
    return gaps.replace(marks.replace(folded, ""), " ").trim()
}

data class RomRoot(val slot: Folder, val tree: String, val provider: String, val id: String, val granted: Boolean)
data class RomDocument(val id: String, val name: String, val directory: Boolean)
data class RomRow(val root: RomRoot, val document: RomDocument, val path: String, val system: Folder) {
    val title = document.name.substringBeforeLast('.')
    val key = searchKey(title)
    val format = document.name.substringAfterLast('.').uppercase()
}

class RomFolderIndex private constructor(val rows: List<RomRow>, val unavailable: Set<Folder>) {
    fun search(query: String, system: Folder?): List<RomRow> {
        val key = searchKey(query)
        if (key.isEmpty()) return if (system == null) rows else rows.filter { it.system == system }
        val words = key.split(' ')
        val exact = ArrayList<RomRow>()
        val prefix = ArrayList<RomRow>()
        val other = ArrayList<RomRow>()
        for (row in rows) {
            if (system != null && system != row.system) continue
            when {
                row.key == key -> exact.add(row)
                row.key.startsWith(key) -> prefix.add(row)
                words.all { it in row.key } -> other.add(row)
            }
        }
        exact.addAll(prefix)
        exact.addAll(other)
        return exact
    }

    companion object {
        fun scan(
            roots: List<RomRoot>,
            cancelled: () -> Boolean = { false },
            children: (RomRoot, String) -> List<RomDocument>
        ): RomFolderIndex {
            fun checkActive() {
                if (cancelled()) throw CancellationException()
            }
            val failed = mutableSetOf<Folder>()
            val rows = mutableListOf<RomRow>()
            val seen = mutableSetOf<Pair<String, String>>()
            for (root in roots) {
                checkActive()
                if (!root.granted) {
                    failed.add(root.slot)
                    continue
                }
                // Track directories per grant. Overlapping trees can have different access.
                val visited = mutableSetOf<String>()
                val queue = ArrayDeque<Pair<String, String>>()
                queue.add(root.id to root.id.substringAfterLast(':').trim('/').ifBlank { root.slot.name })
                while (queue.isNotEmpty()) {
                    checkActive()
                    val (parent, path) = queue.removeFirst()
                    if (!visited.add(parent)) continue
                    val docs = try {
                        children(root, parent)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        checkActive()
                        failed.add(root.slot)
                        continue
                    }
                    for (doc in docs) {
                        checkActive()
                        if (doc.directory) {
                            queue.add(doc.id to "$path/${doc.name}")
                            continue
                        }
                        val system = when (doc.name.substringAfterLast('.', "").lowercase()) {
                            "gb" -> Folder.GB
                            "gbc" -> Folder.GBC
                            // Use the source as a hint until selection inspects the archive.
                            "zip" -> root.slot
                            else -> continue
                        }
                        if (seen.add(root.provider to doc.id)) rows.add(RomRow(root, doc, path, system))
                    }
                }
            }
            checkActive()
            rows.sortWith(compareBy<RomRow> { it.key }.thenBy { it.title }.thenBy { it.path }
                .thenBy { it.document.name }.thenBy { it.root.provider }.thenBy { it.document.id })
            checkActive()
            return RomFolderIndex(rows, failed)
        }
    }
}

/** Only the UI thread changes the current request and publishes completed scans. */
class RomFolderCache {
    private var generation = 0
    private var roots = emptyList<RomRoot>()
    private var index: RomFolderIndex? = null

    fun get(selected: List<RomRoot>) = index?.takeIf { selected == roots }
    fun begin(selected: List<RomRoot>): Int {
        roots = selected
        index = null
        return ++generation
    }
    fun cancel() { generation++ }
    fun publish(request: Int, result: RomFolderIndex): Boolean {
        if (request != generation) return false
        if (result.unavailable.isEmpty()) index = result
        return true
    }
}
