package com.recompboy.storage

sealed class ArtworkChange {
    data object Keep : ArtworkChange()
    data class Replace(
        val pngBytes: ByteArray,
        val fitMode: ArtworkFitMode
    ) : ArtworkChange()
    data class UpdateFitOnly(val fitMode: ArtworkFitMode) : ArtworkChange()
    data object Clear : ArtworkChange()
}

data class CartCustomizationFields(
    val title: String,
    val romTitle: String,
    val artworkFile: String,
    val artworkFitMode: ArtworkFitMode,
    val artworkUpdatedAt: Long
)

/**
 * Pure-Kotlin cartridge customization rules persisted via [RecoverableFileReplacer].
 */
object CartCustomization {
    const val ARTWORK_FILE_NAME = "artwork.png"
    const val KEY_TITLE = "title"
    const val KEY_ROM_TITLE = "rom_title"
    const val KEY_ARTWORK_FILE = "artwork_file"
    const val KEY_ARTWORK_FIT = "artwork_fit"
    const val KEY_ARTWORK_UPDATED_AT = "artwork_updated_at"

    private const val PATCHED_SUFFIX = " (Patched)"

    fun applyCustomization(
        ops: RecoverableFileOps,
        existing: CartCustomizationFields?,
        romHeaderTitle: String,
        customTitle: String?,
        artworkChange: ArtworkChange,
        nowMs: Long
    ): CartCustomizationFields {
        val resolvedRomTitle = when {
            romHeaderTitle.isNotBlank() ->
                RomHeaderInspector.normalizeCustomTitle(romHeaderTitle, "Untitled")
            existing != null && existing.romTitle.isNotBlank() ->
                RomHeaderInspector.normalizeCustomTitle(existing.romTitle, "Untitled")
            else -> "Untitled"
        }

        val resolvedTitle = when {
            customTitle != null ->
                RomHeaderInspector.normalizeCustomTitle(customTitle, resolvedRomTitle)
            existing != null && existing.title.isNotBlank() ->
                RomHeaderInspector.normalizeCustomTitle(existing.title, resolvedRomTitle)
            else -> resolvedRomTitle
        }

        return when (artworkChange) {
            is ArtworkChange.Replace -> {
                require(artworkChange.pngBytes.isNotEmpty()) {
                    "Artwork image data must not be empty"
                }
                val wrote = RecoverableFileReplacer.write(ops, ARTWORK_FILE_NAME, artworkChange.pngBytes)
                if (!wrote) {
                    throw IllegalStateException("Failed to write cartridge artwork '$ARTWORK_FILE_NAME'")
                }
                CartCustomizationFields(
                    title = resolvedTitle,
                    romTitle = resolvedRomTitle,
                    artworkFile = ARTWORK_FILE_NAME,
                    artworkFitMode = artworkChange.fitMode,
                    artworkUpdatedAt = nowMs
                )
            }
            is ArtworkChange.Clear -> {
                RecoverableFileReplacer.delete(ops, ARTWORK_FILE_NAME)
                CartCustomizationFields(
                    title = resolvedTitle,
                    romTitle = resolvedRomTitle,
                    artworkFile = "",
                    artworkFitMode = ArtworkFitMode.CROP,
                    artworkUpdatedAt = nowMs
                )
            }
            is ArtworkChange.UpdateFitOnly -> {
                val existingFile = existing?.artworkFile.orEmpty()
                val keepFile = existingFile.isNotEmpty() &&
                    RecoverableFileReplacer.exists(ops, existingFile)
                CartCustomizationFields(
                    title = resolvedTitle,
                    romTitle = resolvedRomTitle,
                    artworkFile = if (keepFile) existingFile else "",
                    artworkFitMode = artworkChange.fitMode,
                    artworkUpdatedAt = nowMs
                )
            }
            is ArtworkChange.Keep -> {
                val existingFile = existing?.artworkFile.orEmpty()
                val keepFile = existingFile.isNotEmpty() &&
                    RecoverableFileReplacer.exists(ops, existingFile)
                CartCustomizationFields(
                    title = resolvedTitle,
                    romTitle = resolvedRomTitle,
                    artworkFile = if (keepFile) existingFile else "",
                    artworkFitMode = existing?.artworkFitMode ?: ArtworkFitMode.CROP,
                    artworkUpdatedAt = existing?.artworkUpdatedAt ?: 0L
                )
            }
        }
    }

    fun formatPatchedTitle(sourceTitle: String): String {
        val base = RomHeaderInspector.normalizeCustomTitle(sourceTitle, "Untitled")
        if (base.endsWith("(Patched)", ignoreCase = true)) {
            return base
        }
        val maxBaseLen = (RomHeaderInspector.MAX_TITLE_LENGTH - PATCHED_SUFFIX.length)
            .coerceAtLeast(1)
        val trimmedBase = if (base.length > maxBaseLen) {
            base.take(maxBaseLen).trimEnd()
        } else {
            base
        }
        return "$trimmedBase$PATCHED_SUFFIX"
    }

    fun copyArtwork(
        srcOps: RecoverableFileOps,
        dstOps: RecoverableFileOps,
        srcFileName: String
    ): Boolean {
        if (srcFileName.isBlank()) return false
        val bytes = RecoverableFileReplacer.read(srcOps, srcFileName) ?: return false
        if (bytes.isEmpty()) return false
        return RecoverableFileReplacer.write(dstOps, ARTWORK_FILE_NAME, bytes)
    }
}
