package com.recompboy

import com.recompboy.storage.CheatFileValidator
import com.recompboy.storage.CheatOpType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CheatFileValidatorTest {

    @Test
    fun parsesValidGameSharkAndGameGenieOps() {
        assertEquals(CheatOpType.GAMESHARK, CheatFileValidator.parseOpType("01FF12C3"))
        assertEquals(CheatOpType.GAMESHARK, CheatFileValidator.parseOpType("910510D0"))
        assertEquals(CheatOpType.GAMESHARK, CheatFileValidator.parseOpType("97AABBCC"))
        assertNull(CheatFileValidator.parseOpType("02FF12C3"))
        assertNull(CheatFileValidator.parseOpType("01-FF-12-C3")) // dash rejects GameShark

        // 6-char Game Genie (d[5] ^ 0xF <= 7 -> d[5] in 8..F)
        assertEquals(CheatOpType.GAMEGENIE, CheatFileValidator.parseOpType("001-23F"))
        // 9-char Game Genie
        assertEquals(CheatOpType.GAMEGENIE, CheatFileValidator.parseOpType("001-23A-456"))
        // addr > 0x7FFF rejected (d[5] = 0 -> high nibble 0xF)
        assertNull(CheatFileValidator.parseOpType("001-230"))
        assertNull(CheatFileValidator.parseOpType("ZZZZZZ"))
        assertNull(CheatFileValidator.parseOpType("01020304050607")) // > 12 hex digits
    }

    @Test
    fun decodesKnownHtmlEntitiesAndPreservesUnknown() {
        val input = "Pok&eacute;mon &amp; &quot;R&amp;B&quot; &lt;1&gt; &apos;ok&apos; &Eacute; &nbsp;"
        val expected = "Pokémon & \"R&B\" <1> 'ok' É &nbsp;"
        assertEquals(expected, CheatFileValidator.decodeHtmlEntities(input))
    }

    @Test
    fun parsesSparseOutOfOrderCrlfAndStripsBom() {
        val raw = "\uFEFF# Sample cheats\r\n" +
            "cheats = 2\r\n" +
            "cheat10_desc = \"Infinite &amp; Lives\"\r\n" +
            "cheat10_code = \"010912C3+010813C3\"\r\n" +
            "cheat10_enable = true\r\n" +
            "\r\n" +
            "cheat2_desc = \"\"\r\n" +
            "cheat2_code = \"001-23F,002-34E;010101D0\"\r\n" +
            "cheat2_enable = 1\r\n" +
            "cheat5_enable = true\r\n"

        val result = CheatFileValidator.parseAndValidate(raw.toByteArray(Charsets.UTF_8), "test.cht")
        assertTrue(result.isSuccess)
        val file = result.getOrThrow()
        assertFalse(file.normalizedText.startsWith('\uFEFF'))
        assertEquals(2, file.totalCount)
        assertEquals(2, file.enabledCount)
        assertEquals(2, file.gameSharkCount)
        assertEquals(1, file.gameGenieCount)

        // Sorted numerically: cheat2 before cheat10
        assertEquals("Unnamed Cheat", file.entries[0].description)
        assertTrue(file.entries[0].hasGameGenie)
        assertTrue(file.entries[0].hasGameShark)
        assertEquals(3, file.entries[0].opCount)

        assertEquals("Infinite & Lives", file.entries[1].description)
        assertFalse(file.entries[1].hasGameGenie)
        assertTrue(file.entries[1].hasGameShark)
        assertEquals(2, file.entries[1].opCount)
    }

    @Test
    fun rejectsEmptyOversizedBinaryAndInvalidCheatFiles() {
        val empty = CheatFileValidator.parseAndValidate(ByteArray(0), "empty.cht")
        assertTrue(empty.isFailure)
        assertTrue(empty.exceptionOrNull()!!.message!!.contains("empty"))

        val oversized = ByteArray(CheatFileValidator.MAX_CHEAT_FILE_BYTES + 1) { 'a'.code.toByte() }
        assertTrue(CheatFileValidator.parseAndValidate(oversized, "big.cht").isFailure)

        val binary = "cheat0_code = \"01FF12C3\"".toByteArray() + byteArrayOf(0x00, 0x01)
        val binResult = CheatFileValidator.parseAndValidate(binary, "bin.cht")
        assertTrue(binResult.isFailure)
        assertTrue(binResult.exceptionOrNull()!!.message!!.contains("text .cht"))

        val nonGb = """
            cheat0_desc = "SNES cheat"
            cheat0_code = "DEAD-BEEF"
            cheat0_enable = false
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val nonGbResult = CheatFileValidator.parseAndValidate(nonGb, "snes.cht")
        assertTrue(nonGbResult.isFailure)
        assertTrue(nonGbResult.exceptionOrNull()!!.message!!.contains("No valid Game Boy"))
    }

    @Test
    fun formatsSummariesCleanly() {
        assertEquals("None imported", CheatFileValidator.formatSummary(null))

        val singleGg = CheatFileValidator.summarizeText(
            """
            cheat0_desc = "Jump"
            cheat0_code = "001-23F"
            cheat0_enable = false
            """.trimIndent()
        )
        assertEquals("1 cheat (Game Genie)", CheatFileValidator.formatSummary(singleGg))

        val multiGs = CheatFileValidator.summarizeText(
            """
            cheat0_code = "010101C0"
            cheat1_code = "910202D0"
            """.trimIndent()
        )
        assertEquals("2 cheats (GameShark)", CheatFileValidator.formatSummary(multiGs))

        val mixed = CheatFileValidator.summarizeText(
            """
            cheat0_code = "010101C0"
            cheat1_code = "001-23F"
            """.trimIndent()
        )
        assertEquals("2 cheats (1 GameShark, 1 Game Genie)", CheatFileValidator.formatSummary(mixed))
    }
}
