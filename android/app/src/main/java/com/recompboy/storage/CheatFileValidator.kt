package com.recompboy.storage

enum class CheatOpType {
    GAMESHARK,
    GAMEGENIE
}

data class ParsedCheatEntry(
    val description: String,
    val rawCode: String,
    val enabled: Boolean,
    val hasGameShark: Boolean,
    val hasGameGenie: Boolean,
    val opCount: Int
)

data class ValidatedCheatFile(
    val normalizedText: String,
    val entries: List<ParsedCheatEntry>
) {
    val totalCount: Int get() = entries.size
    val gameGenieCount: Int get() = entries.count { it.hasGameGenie }
    val gameSharkCount: Int get() = entries.count { it.hasGameShark }
    val enabledCount: Int get() = entries.count { it.enabled }
}

/**
 * Pure-Kotlin RetroArch/libretro `.cht` validator and inspector.
 * Mirrors parsing rules in core/src/recomp_cheats.c.
 */
object CheatFileValidator {
    const val MAX_CHEAT_FILE_BYTES = 2 * 1024 * 1024
    const val MAX_OPS_PER_CHEAT = 64

    private val HTML_ENTITIES = listOf(
        "&amp;" to "&",
        "&quot;" to "\"",
        "&apos;" to "'",
        "&lt;" to "<",
        "&gt;" to ">",
        "&eacute;" to "é",
        "&Eacute;" to "É"
    )

    private data class RawSlot(
        val index: Int,
        var hasDesc: Boolean = false,
        var hasCode: Boolean = false,
        var desc: String = "",
        var code: String = "",
        var enabled: Boolean = false
    )

    fun parseOpType(token: String): CheatOpType? {
        val d = IntArray(12)
        var n = 0
        var sawDash = false
        for (ch in token) {
            if (ch == '-' || ch == ' ' || ch == '\t' || ch == ':') {
                if (ch == '-') sawDash = true
                continue
            }
            val v = hexVal(ch)
            if (v < 0 || n >= d.size) return null
            d[n++] = v
        }

        if (n == 8 && !sawDash) {
            val gsType = (d[0] shl 4) or d[1]
            return if (gsType == 0x01 || gsType in 0x90..0x97) {
                CheatOpType.GAMESHARK
            } else {
                null
            }
        }

        if (n == 6 || n == 9) {
            val addr = ((d[5] xor 0x0F) shl 12) or (d[2] shl 8) or (d[3] shl 4) or d[4]
            return if (addr <= 0x7FFF) {
                CheatOpType.GAMEGENIE
            } else {
                null
            }
        }

        return null
    }

    fun decodeHtmlEntities(src: String): String {
        if (src.isEmpty() || !src.contains('&')) return src
        val sb = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            if (src[i] == '&') {
                var matched = false
                for ((entity, replacement) in HTML_ENTITIES) {
                    if (src.startsWith(entity, startIndex = i)) {
                        sb.append(replacement)
                        i += entity.length
                        matched = true
                        break
                    }
                }
                if (matched) continue
            }
            sb.append(src[i])
            i++
        }
        return sb.toString()
    }

    fun parseAndValidate(
        rawBytes: ByteArray,
        fileName: String = "cheats.cht"
    ): Result<ValidatedCheatFile> {
        if (rawBytes.isEmpty()) {
            return Result.failure(IllegalArgumentException("Cheat file '$fileName' is empty."))
        }
        if (rawBytes.size > MAX_CHEAT_FILE_BYTES) {
            return Result.failure(
                IllegalArgumentException(
                    "Cheat file '$fileName' exceeds ${MAX_CHEAT_FILE_BYTES / (1024 * 1024)} MiB limit."
                )
            )
        }
        for (b in rawBytes) {
            if (b.toInt() == 0) {
                return Result.failure(
                    IllegalArgumentException(
                        "Cheat file '$fileName' does not appear to be a text .cht file."
                    )
                )
            }
        }

        val decoded = String(rawBytes, Charsets.UTF_8)
        val normalizedText = if (decoded.startsWith('\uFEFF')) decoded.substring(1) else decoded

        val slots = LinkedHashMap<Int, RawSlot>()
        var lineStart = 0
        val len = normalizedText.length
        while (lineStart < len) {
            var lineEnd = lineStart
            while (lineEnd < len && normalizedText[lineEnd] != '\n' && normalizedText[lineEnd] != '\r') {
                lineEnd++
            }
            val line = normalizedText.substring(lineStart, lineEnd).trim()
            lineStart = lineEnd
            while (lineStart < len && (normalizedText[lineStart] == '\n' || normalizedText[lineStart] == '\r')) {
                lineStart++
            }

            if (line.isEmpty() || line.startsWith('#')) continue
            val eq = line.indexOf('=')
            if (eq < 0) continue

            val key = line.substring(0, eq).trimEnd()
            val valueRaw = line.substring(eq + 1)

            if (key.length > 5 && key.startsWith("cheat") && key[5].isDigit()) {
                var numEnd = 5
                var idx = 0L
                while (numEnd < key.length && key[numEnd].isDigit()) {
                    idx = (idx * 10L + (key[numEnd] - '0')).coerceAtMost(Int.MAX_VALUE.toLong())
                    numEnd++
                }
                if (numEnd < key.length && key[numEnd] == '_') {
                    val suffix = key.substring(numEnd + 1)
                    val slotIdx = idx.toInt()
                    val slot = slots.getOrPut(slotIdx) { RawSlot(slotIdx) }
                    when (suffix) {
                        "desc" -> {
                            slot.desc = decodeHtmlEntities(trimValue(valueRaw))
                            slot.hasDesc = true
                        }
                        "code" -> {
                            slot.code = trimValue(valueRaw)
                            slot.hasCode = true
                        }
                        "enable" -> {
                            val enableVal = trimValue(valueRaw)
                            slot.enabled = enableVal == "true" || enableVal == "1"
                        }
                    }
                }
            }
        }

        val sortedSlots = slots.values.sortedBy { it.index }
        val entries = ArrayList<ParsedCheatEntry>(sortedSlots.size)
        for (slot in sortedSlots) {
            if (!slot.hasCode || slot.code.isEmpty()) continue
            val parsedOps = parseMultiCode(slot.code)
            if (parsedOps.opCount == 0) continue
            val desc = if (slot.hasDesc && slot.desc.isNotEmpty()) slot.desc else "Unnamed Cheat"
            entries.add(
                ParsedCheatEntry(
                    description = desc,
                    rawCode = slot.code,
                    enabled = slot.enabled,
                    hasGameShark = parsedOps.hasGameShark,
                    hasGameGenie = parsedOps.hasGameGenie,
                    opCount = parsedOps.opCount
                )
            )
        }

        if (entries.isEmpty()) {
            return Result.failure(
                IllegalArgumentException(
                    "No valid Game Boy / Game Boy Color cheats found in '$fileName'."
                )
            )
        }

        return Result.success(ValidatedCheatFile(normalizedText, entries))
    }

    fun summarizeText(chtText: String): ValidatedCheatFile? {
        if (chtText.isBlank()) return null
        return parseAndValidate(chtText.toByteArray(Charsets.UTF_8)).getOrNull()
    }

    fun formatSummary(cheats: ValidatedCheatFile?): String {
        if (cheats == null || cheats.totalCount == 0) return "None imported"
        val total = cheats.totalCount
        val noun = if (total == 1) "cheat" else "cheats"
        val gs = cheats.gameSharkCount
        val gg = cheats.gameGenieCount
        val breakdown = when {
            gs > 0 && gg > 0 -> "$gs GameShark, $gg Game Genie"
            gs > 0 -> "GameShark"
            gg > 0 -> "Game Genie"
            else -> ""
        }
        return if (breakdown.isNotEmpty()) "$total $noun ($breakdown)" else "$total $noun"
    }

    private data class MultiCodeResult(
        val opCount: Int,
        val hasGameShark: Boolean,
        val hasGameGenie: Boolean
    )

    private fun parseMultiCode(rawCode: String): MultiCodeResult {
        var opCount = 0
        var hasGameShark = false
        var hasGameGenie = false

        var p = 0
        val len = rawCode.length
        while (p < len && opCount < MAX_OPS_PER_CHEAT) {
            while (p < len && isCodeSeparator(rawCode[p])) p++
            if (p >= len) break
            val start = p
            while (p < len && rawCode[p] != '+' && rawCode[p] != ',' && rawCode[p] != ';') p++
            val token = rawCode.substring(start, p).trimEnd()
            if (token.isNotEmpty() && token.length < 64) {
                when (parseOpType(token)) {
                    CheatOpType.GAMESHARK -> {
                        hasGameShark = true
                        opCount++
                    }
                    CheatOpType.GAMEGENIE -> {
                        hasGameGenie = true
                        opCount++
                    }
                    null -> Unit
                }
            }
        }
        return MultiCodeResult(opCount, hasGameShark, hasGameGenie)
    }

    private fun isCodeSeparator(ch: Char): Boolean =
        ch == '+' || ch == ' ' || ch == '\t' || ch == ',' || ch == ';'

    private fun trimValue(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.length >= 2 && trimmed.first() == '"' && trimmed.last() == '"') {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
    }

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> 10 + (c - 'a')
        in 'A'..'F' -> 10 + (c - 'A')
        else -> -1
    }
}
