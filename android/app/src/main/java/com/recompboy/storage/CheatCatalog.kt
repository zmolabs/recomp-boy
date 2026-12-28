package com.recompboy.storage

private val separators = Regex("""[^\p{L}\p{N}]+""")
private val codeType = Regex("""\s*\((Game Genie|GameShark|Xploder)\)$""", RegexOption.IGNORE_CASE)
private fun normalize(name: String) = separators.replace(name.lowercase(), " ").trim()

data class CatalogEntry(
    val system: String, val offset: Int, val length: Int, val sha256: String,
    val path: String, val format: String = "", val source: String = ""
) {
    val title = path.substringAfterLast('/').removeSuffix(".cht")
    val key = normalize(title.replace(codeType, ""))
    val label = if (format.isEmpty() || title.endsWith("($format)", ignoreCase = true)) "$system • $title"
        else "$system • $title • $format"
    private val searchText = label.lowercase()
    fun matches(words: List<String>) = words.all { it in searchText }
}

data class CheatMatch(val automatic: CatalogEntry?, val suggestions: List<CatalogEntry>)

enum class CatalogResult { SKIPPED, ATTACHED, CHOOSE, UNAVAILABLE }

/** Read a consistent index for one search or assignment. Verify payloads again on use. */
class CheatCatalog internal constructor(private val database: CheatDatabase) {
    val entries by lazy { database.readIndex().entries }
    val available by lazy { entries.filter { it.format.isNotEmpty() } }

    fun match(filename: String, cgbFlag: Int?): CheatMatch {
        val base = filename.substringAfterLast('/').substringAfterLast('\\')
        val ext = base.substringAfterLast('.', "").uppercase()
        val system = when (cgbFlag) {
            null -> null
            0x80, 0xc0 -> "GBC"
            in 0..0x7f -> "GB"
            else -> null
        }
        val key = normalize(base.substringBeforeLast('.'))
        if (key.isBlank()) return CheatMatch(null, emptyList())
        val exact = entries.filter { it.system == system && it.key == key }.singleOrNull()
        val automatic = if (exact != null && ext == system) available.find { it.path == exact.path } else null
        val stem = normalize(base.substringBeforeLast('.').substringBefore('(').substringBefore('['))
        val suggestions = available.filter {
            it.key == key || (stem.length >= 3 && (it.key.contains(stem) || (it.key.length >= 3 && stem.contains(it.key))))
        }.sortedWith(compareByDescending<CatalogEntry> { it.system == system }
            .thenByDescending { it.key == key }.thenBy { it.title.length }.thenBy { it.label })
        return CheatMatch(automatic, suggestions)
    }

    fun attach(
        filename: String, cgbFlag: Int?, removed: Boolean, occupied: () -> Boolean,
        save: (CatalogEntry, ValidatedCheatFile) -> Unit
    ): CatalogResult {
        if (removed || !database.installed) return CatalogResult.SKIPPED
        return try {
            if (occupied()) return CatalogResult.SKIPPED
            val match = match(filename, cgbFlag)
            val entry = match.automatic ?: return if (match.suggestions.isEmpty()) CatalogResult.SKIPPED
                else CatalogResult.CHOOSE
            val validated = load(entry)
            if (occupied()) return CatalogResult.SKIPPED
            save(entry, validated)
            CatalogResult.ATTACHED
        } catch (_: Exception) {
            CatalogResult.UNAVAILABLE
        }
    }

    fun load(entry: CatalogEntry): ValidatedCheatFile =
        disabled(database.read(entry), entry.path).getOrThrow()

    companion object {
        private val enable = Regex("""^\s*(cheat\d+_enable)\s*=.*$""", RegexOption.IGNORE_CASE)

        fun disabled(bytes: ByteArray, path: String): Result<ValidatedCheatFile> = runCatching {
            val original = CheatFileValidator.parseAndValidate(bytes, path).getOrThrow()
            val text = original.normalizedText.lineSequence().joinToString("\n") { line ->
                enable.matchEntire(line)?.let { "${it.groupValues[1]} = false" } ?: line
            }
            val result = CheatFileValidator.parseAndValidate(text.toByteArray(), path).getOrThrow()
            check(result.enabledCount == 0 && original.totalCount == result.totalCount)
            result
        }

        fun words(query: String) = normalize(query).split(' ').filter { it.isNotEmpty() }
    }
}
