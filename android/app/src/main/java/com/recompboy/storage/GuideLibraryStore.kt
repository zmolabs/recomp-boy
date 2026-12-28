package com.recompboy.storage

import com.recompboy.guide.GuideFormat
import com.recompboy.guide.GuideIndexCodec
import com.recompboy.guide.MiniJsonParser

/**
 * Persisted reading position within a single attached guide.
 * [blockIndex] and [offsetPx] map directly to `LinearLayoutManager.scrollToPositionWithOffset`.
 */
data class GuidePosition(
    val blockIndex: Int = 0,
    val offsetPx: Int = 0,
    val percentTenths: Int = 0,
    val updatedAtMs: Long = 0L
) {
    val percentRounded: Int
        get() = (percentTenths.coerceIn(0, 1000) + 5) / 10
}

/**
 * Metadata for one guide attached to a cartridge.
 */
data class AttachedGuide(
    val id: String,
    val title: String,
    val format: GuideFormat,
    val fileName: String,
    val sourceName: String,
    val sizeBytes: Long,
    val sha256: String,
    val addedAtMs: Long,
    val position: GuidePosition = GuidePosition()
)

/**
 * Ordered per-cartridge guide collection plus the last opened guide ID.
 */
data class CartGuideLibrary(
    val lastGuideId: String? = null,
    val guides: List<AttachedGuide> = emptyList()
) {
    fun findById(guideId: String?): AttachedGuide? =
        if (guideId.isNullOrBlank()) null else guides.firstOrNull { it.id == guideId }

    fun indexOfGuide(guideId: String?): Int =
        if (guideId.isNullOrBlank()) -1 else guides.indexOfFirst { it.id == guideId }

    fun resolveActiveGuide(): AttachedGuide? =
        findById(lastGuideId) ?: guides.firstOrNull()
}

enum class GuideTextScale(val key: String, val label: String, val bodySp: Float, val monoSp: Float) {
    SMALL("small", "Small", 13f, 10.5f),
    MEDIUM("medium", "Medium", 15f, 12f),
    LARGE("large", "Large", 17.5f, 14f),
    XLARGE("xlarge", "Extra large", 20f, 16f);

    companion object {
        fun fromKey(key: String?): GuideTextScale =
            entries.firstOrNull { it.key == key } ?: MEDIUM
    }
}

enum class GuideWrapMode(val key: String, val label: String) {
    WRAP("wrap", "Wrap to screen"),
    ASCII_PRESERVE("ascii", "80-Col ASCII (Pan L/R)");

    companion object {
        fun fromKey(key: String?): GuideWrapMode =
            entries.firstOrNull { it.key == key } ?: WRAP
    }
}

data class GuideReaderPrefs(
    val textScale: GuideTextScale = GuideTextScale.MEDIUM,
    val wrapMode: GuideWrapMode = GuideWrapMode.WRAP,
    val showImages: Boolean = true
)

/**
 * Pure-Kotlin codec and state transitions for per-cartridge multi-guide libraries.
 */
object GuideLibraryStore {
    const val SCHEMA_VERSION = 1
    const val MANIFEST_FILE = "guides.json"
    const val MAX_GUIDES_PER_CART = 20
    const val MAX_TITLE_LENGTH = 80

    fun sanitizeTitle(raw: String?, fallback: String = "Guide"): String {
        val cleaned = raw.orEmpty()
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_TITLE_LENGTH)
        return cleaned.ifEmpty { fallback.take(MAX_TITLE_LENGTH).ifEmpty { "Guide" } }
    }

    fun defaultTitleFromFileName(fileName: String?): String {
        val base = fileName.orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("\\.(txt|html|htm)$", RegexOption.IGNORE_CASE), "")
            .replace('_', ' ')
            .trim()
        return sanitizeTitle(base, "Guide")
    }

    fun addGuide(library: CartGuideLibrary, guide: AttachedGuide): Result<CartGuideLibrary> {
        if (library.guides.size >= MAX_GUIDES_PER_CART) {
            return Result.failure(
                IllegalStateException("A cartridge can have at most $MAX_GUIDES_PER_CART attached guides.")
            )
        }
        val normalized = guide.copy(title = sanitizeTitle(guide.title, defaultTitleFromFileName(guide.sourceName)))
        val updated = library.guides.filterNot { it.id == normalized.id } + normalized
        val nextLast = library.lastGuideId?.takeIf { id -> updated.any { it.id == id } } ?: normalized.id
        return Result.success(CartGuideLibrary(lastGuideId = nextLast, guides = updated))
    }

    fun renameGuide(library: CartGuideLibrary, guideId: String, newTitle: String): CartGuideLibrary {
        val clean = sanitizeTitle(newTitle)
        val updated = library.guides.map { g ->
            if (g.id == guideId) g.copy(title = clean) else g
        }
        return library.copy(guides = updated)
    }

    fun moveGuide(library: CartGuideLibrary, guideId: String, delta: Int): CartGuideLibrary {
        val idx = library.indexOfGuide(guideId)
        if (idx < 0 || delta == 0) return library
        val target = (idx + delta).coerceIn(0, library.guides.lastIndex)
        if (target == idx) return library
        val list = library.guides.toMutableList()
        val item = list.removeAt(idx)
        list.add(target, item)
        return library.copy(guides = list)
    }

    fun updatePosition(
        library: CartGuideLibrary,
        guideId: String,
        position: GuidePosition,
        markActive: Boolean = true
    ): CartGuideLibrary {
        if (library.findById(guideId) == null) return library
        val sanitized = GuidePosition(
            blockIndex = position.blockIndex.coerceAtLeast(0),
            offsetPx = position.offsetPx,
            percentTenths = position.percentTenths.coerceIn(0, 1000),
            updatedAtMs = position.updatedAtMs.coerceAtLeast(0L)
        )
        val updated = library.guides.map { g ->
            if (g.id == guideId) g.copy(position = sanitized) else g
        }
        return CartGuideLibrary(
            lastGuideId = if (markActive) guideId else library.lastGuideId,
            guides = updated
        )
    }

    fun resetPosition(library: CartGuideLibrary, guideId: String): CartGuideLibrary =
        updatePosition(library, guideId, GuidePosition(), markActive = false)

    fun removeGuide(library: CartGuideLibrary, guideId: String): CartGuideLibrary {
        val remaining = library.guides.filterNot { it.id == guideId }
        val nextLast = when {
            remaining.isEmpty() -> null
            library.lastGuideId == guideId -> remaining.first().id
            remaining.any { it.id == library.lastGuideId } -> library.lastGuideId
            else -> remaining.first().id
        }
        return CartGuideLibrary(lastGuideId = nextLast, guides = remaining)
    }

    fun formatByteSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${(bytes + 512L) / 1024L} KiB"
        else -> String.format(java.util.Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0))
    }

    fun formatHubSummary(library: CartGuideLibrary): String {
        val count = library.guides.size
        if (count == 0) return "No guides attached"
        val active = library.resolveActiveGuide() ?: library.guides.first()
        val pct = active.position.percentRounded
        return if (count == 1) {
            if (pct > 0) "${active.title} (${pct}%)" else "${active.title} • ${active.format.badge}"
        } else {
            if (pct > 0) "$count guides • ${active.title} (${pct}%)" else "$count guides • ${active.title}"
        }
    }

    fun toJsonString(library: CartGuideLibrary): String {
        val sb = StringBuilder(256 + library.guides.size * 160)
        sb.append("{\"version\":").append(SCHEMA_VERSION)
        sb.append(",\"last_guide_id\":")
        if (library.lastGuideId == null) {
            sb.append("null")
        } else {
            sb.append('"').append(GuideIndexCodec.escapeJson(library.lastGuideId)).append('"')
        }
        sb.append(",\"guides\":[")
        library.guides.forEachIndexed { idx, g ->
            if (idx > 0) sb.append(',')
            sb.append("{\"id\":\"").append(GuideIndexCodec.escapeJson(g.id)).append('"')
            sb.append(",\"title\":\"").append(GuideIndexCodec.escapeJson(g.title)).append('"')
            sb.append(",\"format\":\"").append(g.format.key).append('"')
            sb.append(",\"file_name\":\"").append(GuideIndexCodec.escapeJson(g.fileName)).append('"')
            sb.append(",\"source_name\":\"").append(GuideIndexCodec.escapeJson(g.sourceName)).append('"')
            sb.append(",\"size_bytes\":").append(g.sizeBytes)
            sb.append(",\"sha256\":\"").append(GuideIndexCodec.escapeJson(g.sha256)).append('"')
            sb.append(",\"added_at_ms\":").append(g.addedAtMs)
            sb.append(",\"pos_block\":").append(g.position.blockIndex)
            sb.append(",\"pos_offset_px\":").append(g.position.offsetPx)
            sb.append(",\"pos_percent_tenths\":").append(g.position.percentTenths)
            sb.append(",\"pos_updated_at_ms\":").append(g.position.updatedAtMs)
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun fromJsonString(raw: String?): CartGuideLibrary {
        if (raw.isNullOrBlank()) return CartGuideLibrary()
        val obj = MiniJsonParser(raw).parseObject() ?: return CartGuideLibrary()
        val rawGuides = obj["guides"] as? List<*> ?: return CartGuideLibrary()
        val seenIds = mutableSetOf<String>()
        val guides = mutableListOf<AttachedGuide>()
        for (item in rawGuides) {
            val map = item as? Map<*, *> ?: continue
            val id = (map["id"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (!seenIds.add(id)) continue
            val format = GuideFormat.fromKey(map["format"] as? String) ?: continue
            val fileName = (map["file_name"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val sourceName = (map["source_name"] as? String)?.trim().orEmpty().ifEmpty { fileName }
            val title = sanitizeTitle(map["title"] as? String, defaultTitleFromFileName(sourceName))
            val sizeBytes = ((map["size_bytes"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
            val sha256 = (map["sha256"] as? String)?.trim().orEmpty()
            val addedAtMs = ((map["added_at_ms"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
            val pos = GuidePosition(
                blockIndex = ((map["pos_block"] as? Number)?.toInt() ?: 0).coerceAtLeast(0),
                offsetPx = (map["pos_offset_px"] as? Number)?.toInt() ?: 0,
                percentTenths = ((map["pos_percent_tenths"] as? Number)?.toInt() ?: 0).coerceIn(0, 1000),
                updatedAtMs = ((map["pos_updated_at_ms"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
            )
            guides.add(
                AttachedGuide(
                    id = id,
                    title = title,
                    format = format,
                    fileName = fileName,
                    sourceName = sourceName,
                    sizeBytes = sizeBytes,
                    sha256 = sha256,
                    addedAtMs = addedAtMs,
                    position = pos
                )
            )
            if (guides.size >= MAX_GUIDES_PER_CART) break
        }
        val rawLast = (obj["last_guide_id"] as? String)?.trim()
        val lastId = rawLast?.takeIf { id -> guides.any { it.id == id } } ?: guides.firstOrNull()?.id
        return CartGuideLibrary(lastGuideId = lastId, guides = guides)
    }
}
