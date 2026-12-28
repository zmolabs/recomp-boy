package com.recompboy.guide

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Disk-backed random-access guide reader with a strict bounded LRU block cache
 * and streaming sequential search. Keeps resident memory tiny regardless of
 * total guide size.
 */
class GuideDocumentReader private constructor(
    private val indexDir: File,
    val meta: GuideIndexMeta,
    private val offsetsFile: RandomAccessFile,
    private val blocksFile: RandomAccessFile,
    private val lruCapacity: Int
) : Closeable {

    val blockCount: Int get() = meta.blockCount
    val toc: List<GuideTocEntry> get() = meta.toc

    private val lock = Any()
    private val recordBuf = ByteArray(GuideIndexLimits.OFFSET_RECORD_BYTES)
    private var closed = false

    private val blockCache = object : LinkedHashMap<Int, GuideBlock>(lruCapacity + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, GuideBlock>?): Boolean =
            size > lruCapacity
    }

    /** Exposed for tests to verify bounded cache retention. */
    val cachedBlockCount: Int
        get() = synchronized(lock) { blockCache.size }

    fun readBlock(index: Int): GuideBlock {
        if (index !in 0 until blockCount) {
            throw IndexOutOfBoundsException("Block index $index out of range 0 until $blockCount")
        }
        synchronized(lock) {
            check(!closed) { "GuideDocumentReader is closed" }
            blockCache[index]?.let { return it }
            val block = readBlockUncachedLocked(index)
            blockCache[index] = block
            return block
        }
    }

    fun resolveAnchor(anchorId: String): Int? {
        val clean = anchorId.trim().removePrefix("#")
        if (clean.isEmpty()) return null
        meta.anchors[clean]?.let { return it.coerceIn(0, (blockCount - 1).coerceAtLeast(0)) }
        val ci = meta.anchors.entries.firstOrNull { it.key.equals(clean, ignoreCase = true) }?.value
        return ci?.coerceIn(0, (blockCount - 1).coerceAtLeast(0))
    }

    /**
     * Resolves an extracted image path strictly inside `indexDir/images/`, blocking path traversal.
     */
    fun resolveImageFile(relativePath: String?): File? {
        if (relativePath.isNullOrBlank()) return null
        val imagesRoot = File(indexDir, GuideIndexCodec.DIR_IMAGES).canonicalFile
        val candidate = File(indexDir, relativePath).canonicalFile
        if (!candidate.path.startsWith(imagesRoot.path + File.separator)) {
            return null
        }
        return candidate.takeIf { it.isFile }
    }

    /**
     * Streaming case-insensitive search across `blocks.dat` without loading the
     * full guide into RAM or evicting the active viewport's LRU blocks.
     */
    fun search(
        query: String,
        maxResults: Int = 200,
        isCancelled: () -> Boolean = { false }
    ): List<GuideSearchMatch> {
        val needle = query.trim()
        if (needle.isEmpty() || maxResults <= 0) return emptyList()
        val results = mutableListOf<GuideSearchMatch>()
        var scratchBuf = ByteArray(4096)
        val localRecord = ByteArray(GuideIndexLimits.OFFSET_RECORD_BYTES)

        val offsetsRaf = RandomAccessFile(File(indexDir, GuideIndexCodec.FILE_OFFSETS), "r")
        val blocksRaf = RandomAccessFile(File(indexDir, GuideIndexCodec.FILE_BLOCKS), "r")
        try {
            for (idx in 0 until blockCount) {
                if (isCancelled() || results.size >= maxResults) break
                offsetsRaf.seek(idx.toLong() * GuideIndexLimits.OFFSET_RECORD_BYTES)
                offsetsRaf.readFully(localRecord)
                val rec = decodeRecord(localRecord)
                if (rec.type == GuideBlockType.DIVIDER || rec.byteLength <= 0) continue
                if (rec.byteLength > scratchBuf.size) {
                    scratchBuf = ByteArray(minOf(rec.byteLength, GuideIndexLimits.MAX_BLOCK_PAYLOAD_BYTES))
                }
                val toRead = minOf(rec.byteLength, scratchBuf.size)
                blocksRaf.seek(rec.byteOffset)
                blocksRaf.readFully(scratchBuf, 0, toRead)
                val block = decodePayload(idx, rec, String(scratchBuf, 0, toRead, Charsets.UTF_8))
                val haystack = block.text
                val hit = haystack.indexOf(needle, ignoreCase = true)
                if (hit >= 0) {
                    val snippetStart = (hit - 32).coerceAtLeast(0)
                    val snippetEnd = (hit + needle.length + 56).coerceAtMost(haystack.length)
                    val prefix = if (snippetStart > 0) "…" else ""
                    val suffix = if (snippetEnd < haystack.length) "…" else ""
                    val body = haystack.substring(snippetStart, snippetEnd)
                        .replace('\r', ' ')
                        .replace('\n', ' ')
                    results.add(
                        GuideSearchMatch(
                            blockIndex = idx,
                            snippet = "$prefix$body$suffix",
                            matchStartInSnippet = prefix.length + (hit - snippetStart),
                            matchLength = needle.length
                        )
                    )
                }
            }
        } finally {
            runCatching { offsetsRaf.close() }
            runCatching { blocksRaf.close() }
        }
        return results
    }

    fun clearCache() {
        synchronized(lock) {
            blockCache.clear()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            blockCache.clear()
            runCatching { offsetsFile.close() }
            runCatching { blocksFile.close() }
        }
    }

    private fun readBlockUncachedLocked(index: Int): GuideBlock {
        offsetsFile.seek(index.toLong() * GuideIndexLimits.OFFSET_RECORD_BYTES)
        offsetsFile.readFully(recordBuf)
        val rec = decodeRecord(recordBuf)
        if (rec.type == GuideBlockType.DIVIDER || rec.byteLength <= 0) {
            return GuideBlock(
                index = index,
                type = rec.type,
                text = "",
                headingLevel = rec.headingLevel,
                aux = rec.aux
            )
        }
        val toRead = rec.byteLength.coerceIn(0, GuideIndexLimits.MAX_BLOCK_PAYLOAD_BYTES)
        val bytes = ByteArray(toRead)
        blocksFile.seek(rec.byteOffset)
        blocksFile.readFully(bytes)
        val raw = String(bytes, Charsets.UTF_8)
        return decodePayload(index, rec, raw)
    }

    private data class OffsetRecord(
        val type: GuideBlockType,
        val headingLevel: Int,
        val flags: Short,
        val byteOffset: Long,
        val byteLength: Int,
        val aux: Int
    )

    private fun decodeRecord(buf: ByteArray): OffsetRecord {
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN)
        val type = GuideBlockType.fromCode(bb.get())
        val level = bb.get().toInt() and 0xFF
        val flags = bb.short
        val offset = bb.long
        val length = bb.int
        val aux = bb.int
        return OffsetRecord(type, level, flags, offset, length, aux)
    }

    private fun decodePayload(index: Int, rec: OffsetRecord, raw: String): GuideBlock {
        if (rec.type == GuideBlockType.IMAGE) {
            val nl = raw.indexOf('\n')
            val relPath = if (nl >= 0) raw.substring(0, nl) else raw
            val alt = if (nl >= 0) raw.substring(nl + 1) else ""
            return GuideBlock(
                index = index,
                type = GuideBlockType.IMAGE,
                text = alt,
                imageRelativePath = relPath.ifBlank { null },
                aux = rec.aux
            )
        }
        val hasLink = (rec.flags.toInt() and GuideIndexLimits.FLAG_HAS_LINK.toInt()) != 0
        if (hasLink) {
            val nl = raw.indexOf('\n')
            if (nl >= 0) {
                return GuideBlock(
                    index = index,
                    type = rec.type,
                    text = raw.substring(nl + 1),
                    headingLevel = rec.headingLevel,
                    linkAnchor = raw.substring(0, nl).ifBlank { null },
                    aux = rec.aux
                )
            }
        }
        return GuideBlock(
            index = index,
            type = rec.type,
            text = raw,
            headingLevel = rec.headingLevel,
            aux = rec.aux
        )
    }

    companion object {
        fun open(
            indexDir: File,
            lruCapacity: Int = GuideIndexLimits.READER_LRU_BLOCKS
        ): GuideDocumentReader {
            val meta = GuideIndexCodec.readMeta(indexDir)
                ?: throw GuideIndexException("Guide index metadata is missing or unreadable.")
            if (meta.version != GuideIndexLimits.SCHEMA_VERSION) {
                throw GuideIndexException("Guide index version ${meta.version} is incompatible.")
            }
            val offsets = File(indexDir, GuideIndexCodec.FILE_OFFSETS)
            val blocks = File(indexDir, GuideIndexCodec.FILE_BLOCKS)
            if (!offsets.isFile || !blocks.isFile) {
                throw GuideIndexException("Guide index files are missing.")
            }
            val expectedLen = meta.blockCount.toLong() * GuideIndexLimits.OFFSET_RECORD_BYTES
            if (offsets.length() < expectedLen) {
                throw GuideIndexException("Guide offset table is truncated.")
            }
            val offsetsRaf = RandomAccessFile(offsets, "r")
            val blocksRaf = try {
                RandomAccessFile(blocks, "r")
            } catch (e: IOException) {
                runCatching { offsetsRaf.close() }
                throw e
            }
            return GuideDocumentReader(
                indexDir = indexDir,
                meta = meta,
                offsetsFile = offsetsRaf,
                blocksFile = blocksRaf,
                lruCapacity = lruCapacity.coerceAtLeast(1)
            )
        }
    }
}
