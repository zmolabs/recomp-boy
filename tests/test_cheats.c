#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "gbrt.h"
#include "recomp_cheats.h"
#include "recomp_gbrt_bridge.h"

#define CHECK_VOID(cond) do { \
    if (!(cond)) { \
        fprintf(stderr, "CHECK FAILED at %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        exit(1); \
    } \
} while (0)
#undef assert
#define assert CHECK_VOID

static void test_html_decode(void) {
    char out[128];
    recomp_cheat_decode_html("Pok&eacute;mon &amp; &quot;Friends&quot; &unknown;", out, sizeof(out));
    assert(strcmp(out, "Pok\xC3\xA9mon & \"Friends\" &unknown;") == 0);
}

static void test_code_decoders(void) {
    RecompCheatOp op;

    /* GameShark 01VVLLHH: write 0x63 to 0xC138 */
    assert(recomp_cheat_parse_op("016338C1", &op));
    assert(op.type == RECOMP_CHEAT_OP_GAMESHARK);
    assert(op.gs_type == 0x01u);
    assert(op.value == 0x63u);
    assert(op.addr == 0xC138u);

    /* GameShark CGB banked WRAM 91VVLLHH: write 0x7F to WRAM bank 1, 0xD210 */
    assert(recomp_cheat_parse_op("917F10D2", &op));
    assert(op.type == RECOMP_CHEAT_OP_GAMESHARK);
    assert(op.gs_type == 0x91u);
    assert(op.value == 0x7Fu);
    assert(op.addr == 0xD210u);

    /* Game Genie 6-char: 00A-12B -> value=0x00, addr=((0xB^0xF)<<12)|0xA12 = 0x4A12 */
    assert(recomp_cheat_parse_op("00A-12B", &op));
    assert(op.type == RECOMP_CHEAT_OP_GAMEGENIE);
    assert(op.value == 0x00u);
    assert(op.addr == 0x4A12u);
    assert(!op.has_compare);

    /* Game Genie 9-char: 001-23F-E69
     * value=0x00, addr=((0xF^0xF)<<12)|0x123 = 0x0123
     * raw_cmp = (0xE << 4) | 0x9 = 0xE9
     * ror8(0xE9, 2) = (0xE9 >> 2) | (0xE9 << 6) = 0x3A | 0x40 = 0x7A
     * compare = 0x7A ^ 0xBA = 0xC0 */
    assert(recomp_cheat_parse_op("001-23F-E69", &op));
    assert(op.type == RECOMP_CHEAT_OP_GAMEGENIE);
    assert(op.value == 0x00u);
    assert(op.addr == 0x0123u);
    assert(op.has_compare);
    assert(op.compare == 0xC0u);

    /* Invalid code rejected */
    assert(!recomp_cheat_parse_op("ZZZZ-ZZZ", &op));
}

static void test_cht_parser(void) {
    const char* sample_cht =
        "cheats = 4\r\n"
        "\r\n"
        "cheat2_desc = \"Pok&eacute;mon &amp; Items\"\r\n"
        "cheat2_code = \"016338C1 + 917F10D2\"\r\n"
        "cheat2_enable = true\r\n"
        "\n"
        "cheat0_desc = Infinite Lives\n"
        "cheat0_code = 001-23F-E69\n"
        "cheat0_enable = false\n"
        "\n"
        "cheat5_enable = false\n"; /* Trailing empty enable-only line */

    RecompCheatList list;
    recomp_cheats_init(&list);
    size_t n = recomp_cheats_parse_cht(&list, sample_cht, strlen(sample_cht));
    assert(n == 2);
    assert(list.count == 2);

    /* Sorted by index: cheat0 first, then cheat2 */
    assert(strcmp(list.entries[0].desc, "Infinite Lives") == 0);
    assert(!list.entries[0].enabled);
    assert(list.entries[0].has_game_genie);
    assert(list.entries[0].op_count == 1);

    assert(strcmp(list.entries[1].desc, "Pok\xC3\xA9mon & Items") == 0);
    assert(list.entries[1].enabled);
    assert(!list.entries[1].has_game_genie);
    assert(list.entries[1].op_count == 2);

    recomp_cheats_free(&list);
}

static void test_runtime_gameshark_and_gamegenie_split(void) {
    uint8_t* rom = (uint8_t*)calloc(1, 32768);
    assert(rom != NULL);
    /* Place a known data byte at 0x0500 (outside code range) */
    rom[0x0500] = 0x11u;
    /* Place a small instruction sequence at 0x0150:
     * 0x0150: 3E 42 (LD A, 0x42)
     * 0x0152: 00    (NOP) */
    rom[0x0150] = 0x3Eu;
    rom[0x0151] = 0x42u;
    rom[0x0152] = 0x00u;

    GBConfig cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.model = GB_MODEL_CGB;
    cfg.enable_audio = false;

    GBContext* ctx = gb_context_create(&cfg);
    assert(ctx != NULL);
    assert(gb_context_load_rom(ctx, rom, 32768));

    /* Define compiled code range [0x0150, 0x0160) in bank 0 */
    RecompCodeRange ranges[1] = { { 0u, 0x0150u, 0x0160u } };
    RecompCartDescriptor desc;
    memset(&desc, 0, sizeof(desc));
    desc.code_ranges = ranges;
    desc.code_range_count = 1u;

    const char* cht =
        "cheats = 3\n"
        "cheat0_desc = \"GS WRAM + CGB Bank 1\"\n"
        "cheat0_code = \"019900C0+91AA05D0\"\n"
        "cheat0_enable = true\n"
        "cheat1_desc = \"GG Data Patch 0x0500 -> 0x77\"\n"
        "cheat1_code = \"775-00F\"\n"
        "cheat1_enable = true\n"
        "cheat2_desc = \"GG Code Patch 0x0151 -> 0x99\"\n"
        "cheat2_code = \"991-51F\"\n"
        "cheat2_enable = false\n";

    RecompCheatList list;
    recomp_cheats_init(&list);
    assert(recomp_cheats_parse_cht(&list, cht, strlen(cht)) == 3);

    /* 1. GameShark tick writes WRAM and CGB WRAM bank 1 */
    recomp_cheats_tick(&list, ctx);
    assert(ctx->wram[0x0000] == 0x99u);
    assert(ctx->wram[0x1000u * 1u + 0x0005u] == 0xAAu);

    /* 2. Game Genie targeting non-code ROM data: patched byte visible via gb_read8(),
     *    native dispatch remains active (force_interpreter == false). */
    bool forced = recomp_cheats_sync_rom_patches(&list, ctx, &desc);
    assert(!forced);
    assert(!recomp_gbrt_get_force_interpreter());
    assert(gb_read8(ctx, 0x0500u) == 0x77u);
    assert(ctx->rom[0x0500u] == 0x11u); /* Original ROM untouched */

    /* 3. Enable Game Genie targeting compiled code range [0x0150, 0x0160):
     *    flips force_interpreter == true and executes patched opcode via gb_interpret(). */
    recomp_cheats_set_enabled(&list, 2, true);
    forced = recomp_cheats_sync_rom_patches(&list, ctx, &desc);
    assert(forced);
    assert(recomp_gbrt_get_force_interpreter());
    assert(list.entries[2].requires_interpreter);
    assert(gb_read8(ctx, 0x0151u) == 0x99u);

    ctx->pc = 0x0150u;
    ctx->a = 0x00u;
    ctx->single_step_mode = 1u;
    gb_interpret(ctx, 0x0150u);
    assert(ctx->a == 0x99u); /* Executed patched LD A, 0x99 instead of 0x42! */

    /* 4. Disable code patch -> native dispatch restored immediately */
    recomp_cheats_set_enabled(&list, 2, false);
    forced = recomp_cheats_sync_rom_patches(&list, ctx, &desc);
    assert(!forced);
    assert(!recomp_gbrt_get_force_interpreter());
    assert(gb_read8(ctx, 0x0151u) == 0x42u);

    recomp_cheats_free(&list);
    gb_context_destroy(ctx);
    free(rom);
}

int main(void) {
    test_html_decode();
    test_code_decoders();
    test_cht_parser();
    test_runtime_gameshark_and_gamegenie_split();
    printf("test_cheats: ALL PASSED\n");
    return 0;
}
