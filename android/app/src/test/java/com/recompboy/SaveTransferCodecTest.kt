package com.recompboy

import com.recompboy.storage.CartSaveSpec
import com.recompboy.storage.RomHeaderInspector
import com.recompboy.storage.SaveTransferCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveTransferCodecTest {

    private fun makeHeader(mbcType: Int, ramCode: Int): ByteArray {
        val header = ByteArray(RomHeaderInspector.MIN_HEADER_SIZE)
        header[0x0147] = mbcType.toByte()
        header[0x0149] = ramCode.toByte()
        return header
    }

    @Test
    fun decodesExpectedSramBytesFromRomHeader() {
        // Non-battery MBCs -> 0
        assertEquals(0, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x00, 0x03)))
        assertEquals(0, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x01, 0x02)))
        assertEquals(0, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x11, 0x03)))

        // MBC2+BATTERY -> 512 B regardless of RAM code
        assertEquals(512, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x06, 0x00)))
        assertEquals(512, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x06, 0x03)))

        // MBC1/MBC3/MBC5 battery RAM codes
        assertEquals(0, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x03, 0x00)))
        assertEquals(2 * 1024, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x03, 0x01)))
        assertEquals(8 * 1024, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x03, 0x02)))
        assertEquals(32 * 1024, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x10, 0x03)))
        assertEquals(128 * 1024, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x1B, 0x04)))
        assertEquals(64 * 1024, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0x1B, 0x05)))

        // HuC3 (0xFE) has battery + RTC
        assertTrue(RomHeaderInspector.isBatteryMbc(0xFE))
        assertTrue(RomHeaderInspector.isRtcMbc(0xFE))
        assertEquals(32 * 1024, SaveTransferCodec.expectedSramBytesFromRomHeader(makeHeader(0xFE, 0x03)))

        // Too-short header
        assertEquals(0, SaveTransferCodec.expectedSramBytesFromRomHeader(ByteArray(0x100)))
    }

    @Test
    fun acceptsExactSizeAndTrimsRtcTrailersOnlyOnRtcCarts() {
        val base = ByteArray(32 * 1024) { (it and 0xFF).toByte() }
        val rtcSpec = CartSaveSpec(hasBattery = true, hasRtc = true, expectedSramBytes = 32 * 1024)
        val nonRtcSpec = CartSaveSpec(hasBattery = true, hasRtc = false, expectedSramBytes = 32 * 1024)

        val exact = SaveTransferCodec.validateImport(base, rtcSpec, "exact.srm").getOrThrow()
        assertEquals(0, exact.trimmedRtcTrailerBytes)
        assertArrayEquals(base, exact.sramBytes)

        val with44 = base + ByteArray(44) { 0x5A }
        val trimmed44 = SaveTransferCodec.validateImport(with44, rtcSpec, "rtc44.srm").getOrThrow()
        assertEquals(44, trimmed44.trimmedRtcTrailerBytes)
        assertArrayEquals(base, trimmed44.sramBytes)

        val with48 = base + ByteArray(48) { 0x7E }
        val trimmed48 = SaveTransferCodec.validateImport(with48, rtcSpec, "rtc48.srm").getOrThrow()
        assertEquals(48, trimmed48.trimmedRtcTrailerBytes)
        assertArrayEquals(base, trimmed48.sramBytes)

        // Non-RTC cart rejects +44 / +48 trailer
        assertTrue(SaveTransferCodec.validateImport(with44, nonRtcSpec, "bad44.srm").isFailure)
        assertTrue(SaveTransferCodec.validateImport(with48, nonRtcSpec, "bad48.srm").isFailure)
    }

    @Test
    fun rejectsWrongSizeEmptyOversizedAndNonBattery() {
        val noBattery = CartSaveSpec(hasBattery = false, hasRtc = false, expectedSramBytes = 0)
        assertFalse(noBattery.supportsBatterySave)
        assertTrue(SaveTransferCodec.validateImport(ByteArray(8 * 1024), noBattery).isFailure)

        val spec = CartSaveSpec(hasBattery = true, hasRtc = false, expectedSramBytes = 8 * 1024)
        assertTrue(SaveTransferCodec.validateImport(ByteArray(0), spec, "empty.srm").isFailure)
        assertTrue(SaveTransferCodec.validateImport(ByteArray(4 * 1024), spec, "wrong.srm").isFailure)
        assertTrue(
            SaveTransferCodec.validateImport(
                ByteArray(SaveTransferCodec.MAX_IMPORT_BYTES + 1),
                spec,
                "huge.srm"
            ).isFailure
        )
    }

    @Test
    fun validatesEmbeddedRomWhenExpectedSizeUnknown() {
        val unknownRtc = CartSaveSpec(hasBattery = true, hasRtc = true, expectedSramBytes = null)
        assertTrue(unknownRtc.supportsBatterySave)

        val exact8k = ByteArray(8 * 1024) { 1 }
        val ok = SaveTransferCodec.validateImport(exact8k, unknownRtc, "emb.sav").getOrThrow()
        assertEquals(0, ok.trimmedRtcTrailerBytes)
        assertEquals(8 * 1024, ok.sramBytes.size)

        val withTrailer = exact8k + ByteArray(48) { 2 }
        val trimmed = SaveTransferCodec.validateImport(withTrailer, unknownRtc, "emb_rtc.srm").getOrThrow()
        assertEquals(48, trimmed.trimmedRtcTrailerBytes)
        assertEquals(8 * 1024, trimmed.sramBytes.size)

        assertTrue(SaveTransferCodec.validateImport(ByteArray(1234), unknownRtc, "bad.srm").isFailure)
    }

    @Test
    fun sanitizesExportFileNamesAndFormatsByteSizes() {
        assertEquals(
            "Pokemon Crystal.srm",
            SaveTransferCodec.suggestedExportFileName("  Pokemon: Crystal?  ", "poke_crystal")
        )
        assertEquals(
            "my_cart_id.srm",
            SaveTransferCodec.suggestedExportFileName("   ", "my_cart_id")
        )
        assertEquals(
            "save.srm",
            SaveTransferCodec.suggestedExportFileName("///...", "")
        )

        val longTitle = "A".repeat(100)
        assertEquals("A".repeat(64) + ".srm", SaveTransferCodec.suggestedExportFileName(longTitle, "x"))

        assertEquals("512 B", SaveTransferCodec.formatByteSize(512))
        assertEquals("8 KiB", SaveTransferCodec.formatByteSize(8 * 1024))
        assertEquals("1000 B", SaveTransferCodec.formatByteSize(1000))
    }
}
