package com.recompboy.storage

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** One private snapshot. Only accepted payloads are copied. Keep rejected names in the
 * index so filtering out an unsupported variant cannot make a match appear unique. */
internal class CheatDatabase(private val file: File) {
    data class Index(val source: String, val entries: List<CatalogEntry>) {
        val accepted = entries.count { it.format.isNotEmpty() }
        val skipped = entries.size - accepted
    }

    val installed get() = file.isFile
    val catalog get() = CheatCatalog(this)

    fun clear() {
        Files.deleteIfExists(file.toPath())
    }

    /** Accept a RetroArch root, its cheats/cht folder, or one system directory.
     * Restrict traversal to known folders and never request write access. */
    fun importFolder(
        root: RomDocument, children: (String) -> List<RomDocument>, open: (String) -> InputStream
    ): Index = replace(root.name) { writer ->
        val visited = mutableSetOf<String>()
        fun visit(folder: RomDocument, depth: Int) {
            if (!visited.add(folder.id)) return
            val platform = system(folder.name)
            for (child in children(folder.id)) {
                if (platform != null) {
                    if (!child.directory) writer.add(platform, child.name) { open(child.id) }
                } else if (child.directory && (system(child.name) != null ||
                        (depth < 2 && child.name.lowercase() in setOf("cht", "cheats")))) {
                    visit(child, depth + 1)
                }
            }
        }
        visit(root, 0)
    }

    /** Use the central directory so other platforms are never decompressed. No entry is
     * extracted by name. A temporary file also handles non-seekable document providers. */
    fun importZip(input: InputStream, source: String): Index {
        val temp = File.createTempFile("cheats-", ".zip", file.parentFile)
        try {
            temp.outputStream().buffered().use { out ->
                val buffer = ByteArray(65536)
                var total = 0
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(n > 0 && n <= MAX_ARCHIVE - total) { "Choose a ZIP of 128 MiB or less." }
                    total += n
                    out.write(buffer, 0, n)
                }
            }
            return ZipFile(temp).use { zip ->
                require(zip.size() <= 100_000) { "Too many files in this ZIP." }
                replace(source) { writer ->
                    for (entry in zip.entries()) {
                        val path = entry.name
                        if (!path.endsWith(".cht", true)) continue
                        val parent = path.substringBeforeLast('/', "").substringAfterLast('/')
                        val system = system(parent) ?: continue
                        require(!path.startsWith('/') && '\\' !in path && ".." !in path.split('/')) {
                            "Invalid cheat path in ZIP."
                        }
                        writer.add(system, path.substringAfterLast('/'), entry.crc) { zip.getInputStream(entry) }
                    }
                }
            }
        } finally {
            temp.delete()
        }
    }

    /** Stage all bytes and a trailing index, then publish with one same-directory rename. */
    private fun replace(source: String, collect: (Writer) -> Unit): Index {
        val temp = File.createTempFile("cheats-", ".tmp", file.parentFile)
        try {
            temp.outputStream().use { stream ->
                val out = DataOutputStream(stream.buffered())
                val writer = Writer(out)
                collect(writer)
                writer.finish(source)
                out.flush()
                stream.fd.sync()
            }
            val index = CheatDatabase(temp).readIndex()
            require(index.accepted > 0) {
                "No compatible cheats found. Select a collection containing Nintendo - Game Boy or Nintendo - Game Boy Color."
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return index
        } finally {
            temp.delete()
        }
    }

    private class Writer(private val out: DataOutputStream) {
        private val entries = linkedMapOf<String, CatalogEntry>()
        private var total = 0
        private val buffer = ByteArray(8192)

        fun add(system: String, name: String, crc: Long? = null, open: () -> InputStream) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (!name.endsWith(".cht", true)) return
            require(name.length in 5..512 && name.none { it.isISOControl() || it == '/' || it == '\\' }) {
                "Invalid cheat filename."
            }
            val path = "$system/${name.dropLast(4)}.cht"
            require(entries.size < MAX_FILES) { "Too many Game Boy cheat files." }
            require(path !in entries) { "Duplicate cheat file. Select just one collection." }
            val bytes = open().use { input ->
                val data = ByteArrayOutputStream()
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(n > 0 && n <= CheatFileValidator.MAX_CHEAT_FILE_BYTES - data.size()) {
                        "A cheat file exceeds 2 MiB."
                    }
                    total += n
                    require(total <= MAX_CONTENT) { "Game Boy cheats exceed 64 MiB." }
                    data.write(buffer, 0, n)
                }
                data.toByteArray()
            }
            if (crc != null) require(CRC32().apply { update(bytes) }.value == crc) { "Damaged ZIP entry." }
            val valid = CheatCatalog.disabled(bytes, path).getOrNull()
            val format = when {
                valid == null -> ""
                valid.gameGenieCount == 0 -> "GameShark"
                valid.gameSharkCount == 0 -> "Game Genie"
                else -> "Game Genie + GameShark"
            }
            val length = if (valid == null) 0 else bytes.size
            entries[path] = CatalogEntry(system, out.size(), length, sha256(bytes), path, format)
            if (valid != null) out.write(bytes)
        }

        fun finish(source: String) {
            val start = out.size()
            out.writeUTF("RBC1")
            out.writeUTF(source.filterNot { it.isISOControl() }.take(128))
            out.writeInt(entries.size)
            for (entry in entries.values.sortedBy { it.path }) {
                out.writeUTF(entry.path)
                out.writeInt(entry.offset)
                out.writeInt(entry.length)
                out.writeUTF(entry.sha256)
                out.writeUTF(entry.format)
            }
            out.writeInt(start)
        }
    }

    fun readIndex(): Index {
        if (!installed) return Index("", emptyList())
        return RandomAccessFile(file, "r").use { data ->
            val end = data.length() - 4
            data.seek(end)
            val start = data.readInt()
            require(start in 0..MAX_CONTENT && end - start in 1..(20L * 1024 * 1024))
            data.seek(start.toLong())
            val input = DataInputStream(ByteArray((end - start).toInt()).also { data.readFully(it) }.inputStream())
            require(input.readUTF() == "RBC1")
            val source = input.readUTF()
            val count = input.readInt()
            require(count in 0..MAX_FILES)
            val entries = List(count) {
                val path = input.readUTF()
                val offset = input.readInt()
                val length = input.readInt()
                require(offset in 0..start && length in 0..minOf(start - offset, CheatFileValidator.MAX_CHEAT_FILE_BYTES))
                CatalogEntry(path.substringBefore('/'), offset, length, input.readUTF(), path, input.readUTF(), source)
            }
            require(input.available() == 0)
            Index(source, entries)
        }
    }

    fun read(entry: CatalogEntry): ByteArray {
        require(entry.length in 1..CheatFileValidator.MAX_CHEAT_FILE_BYTES)
        val bytes = ByteArray(entry.length)
        RandomAccessFile(file, "r").use {
            it.seek(entry.offset.toLong())
            it.readFully(bytes)
        }
        check(sha256(bytes) == entry.sha256) { "Cheat database changed. Search again." }
        return bytes
    }

    companion object {
        private const val MAX_ARCHIVE = 128 * 1024 * 1024
        private const val MAX_CONTENT = 64 * 1024 * 1024
        private const val MAX_FILES = 10_000

        private fun system(folder: String) = when (folder.lowercase()) {
            "nintendo - game boy" -> "GB"
            "nintendo - game boy color" -> "GBC"
            else -> null
        }

        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}
