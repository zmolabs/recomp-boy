package com.recompboy

/** Two small raw layouts sharing one tile pattern and palette. No external files required. */
internal object SyntheticMapProfile {
    val hash = "ab".repeat(32)
    val json = """
        {
          "version": 1, "game": "Test Climber", "romSha256": "$hash",
          "stage": {
            "decoder": "gb-metatiles", "address": "0xC040", "count": 2,
            "columns": 2, "rows": 1, "mask": 127, "encoding": "raw",
            "patterns": [{"offset": 16, "first": 0, "count": 1, "encoding": "raw"}],
            "styles": [{"metatiles": 4, "attributes": 8, "palettes": 48, "patterns": [0]}],
            "stages": [
              {"layout": 0, "regions": [[0, 0, 1, 1, 0]]},
              {"layout": 2, "regions": [[1, 0, 1, 1, 0]]}
            ]
          },
          "player": {"x": "0xC020", "y": "0xC022", "format": "u16be", "offsetY": -14,
                     "requireWindow": true, "skipZeroPosition": true}
        }
    """.trimIndent() + "\n"

    fun edit(from: String, to: String) = json.replaceFirst(from, to).also { check(it != json) }

    fun rom() = ByteArray(112).apply {
        this[16] = 0x80.toByte()
        this[50] = 31
    }
}
