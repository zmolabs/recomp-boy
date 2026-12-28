package com.recompboy.storage

data class CartSaveSpec(
    val hasBattery: Boolean,
    val hasRtc: Boolean,
    val expectedSramBytes: Int?
) {
    val supportsBatterySave: Boolean
        get() = hasBattery && (expectedSramBytes == null || expectedSramBytes > 0)
}

data class PreparedSaveImport(
    val sramBytes: ByteArray,
    val trimmedRtcTrailerBytes: Int
)

/**
 * Pure-Kotlin `.srm` / `.sav` SRAM size validator, RetroArch RTC trailer trimmer,
 * and safe export filename generator.
 */
object SaveTransferCodec {
    const val MAX_IMPORT_BYTES = 256 * 1024

    val VALID_SRAM_SIZES: Set<Int> = setOf(
        512,
        2 * 1024,
        8 * 1024,
        32 * 1024,
        64 * 1024,
        128 * 1024
    )

    val RTC_TRAILER_SIZES: Set<Int> = setOf(44, 48)

    private const val MAX_EXPORT_STEM_LENGTH = 64
    private val INVALID_FILENAME_CHARS = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

    fun expectedSramBytesFromRomHeader(header: ByteArray): Int {
        if (header.size <= 0x149) return 0
        val mbcType = header[0x0147].toInt() and 0xFF
        if (!RomHeaderInspector.isBatteryMbc(mbcType)) return 0
        if (mbcType == 0x05 || mbcType == 0x06) return 512

        val ramCode = header[0x0149].toInt() and 0xFF
        return when (ramCode) {
            0x01 -> 2 * 1024
            0x02 -> 8 * 1024
            0x03 -> 32 * 1024
            0x04 -> 128 * 1024
            0x05 -> 64 * 1024
            else -> 0
        }
    }

    fun validateImport(
        rawBytes: ByteArray,
        spec: CartSaveSpec,
        fileName: String = "save.srm"
    ): Result<PreparedSaveImport> {
        if (!spec.supportsBatterySave) {
            return Result.failure(
                IllegalArgumentException("This cartridge does not use battery SRAM saves.")
            )
        }
        if (rawBytes.isEmpty()) {
            return Result.failure(
                IllegalArgumentException("Save file '$fileName' is empty.")
            )
        }
        if (rawBytes.size > MAX_IMPORT_BYTES) {
            return Result.failure(
                IllegalArgumentException(
                    "Save file '$fileName' is too large (${rawBytes.size} bytes)."
                )
            )
        }

        val expected = spec.expectedSramBytes
        if (expected != null) {
            if (rawBytes.size == expected) {
                return Result.success(PreparedSaveImport(rawBytes.copyOf(), 0))
            }
            val trailer = rawBytes.size - expected
            if (spec.hasRtc && trailer in RTC_TRAILER_SIZES) {
                return Result.success(PreparedSaveImport(rawBytes.copyOf(expected), trailer))
            }
            return Result.failure(
                IllegalArgumentException(
                    "Invalid save size for '$fileName': got ${rawBytes.size} bytes, expected $expected bytes."
                )
            )
        }

        if (rawBytes.size in VALID_SRAM_SIZES) {
            return Result.success(PreparedSaveImport(rawBytes.copyOf(), 0))
        }
        if (spec.hasRtc) {
            for (base in VALID_SRAM_SIZES) {
                val trailer = rawBytes.size - base
                if (trailer in RTC_TRAILER_SIZES) {
                    return Result.success(PreparedSaveImport(rawBytes.copyOf(base), trailer))
                }
            }
        }
        return Result.failure(
            IllegalArgumentException(
                "Invalid Game Boy save size for '$fileName' (${rawBytes.size} bytes)."
            )
        )
    }

    fun suggestedExportFileName(cartTitle: String, cartId: String): String {
        val source = cartTitle.ifBlank { cartId }
        val replaced = buildString(source.length) {
            for (ch in source) {
                if (ch.code < 0x20 || ch.code == 0x7F || ch in INVALID_FILENAME_CHARS) {
                    append(' ')
                } else {
                    append(ch)
                }
            }
        }
        val stem = replaced
            .replace(Regex("""\s+"""), " ")
            .trim('.', ' ')
            .take(MAX_EXPORT_STEM_LENGTH)
            .trim('.', ' ')
            .ifEmpty { "save" }
        return "$stem.srm"
    }

    fun formatByteSize(bytes: Int): String =
        if (bytes >= 1024 && bytes % 1024 == 0) {
            "${bytes / 1024} KiB"
        } else {
            "$bytes B"
        }
}
