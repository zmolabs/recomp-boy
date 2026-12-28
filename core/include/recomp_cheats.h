#ifndef RECOMP_CHEATS_H
#define RECOMP_CHEATS_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "gbrt.h"
#include "recomp_cart_abi.h"

#ifdef __cplusplus
extern "C" {
#endif

#define RECOMP_CHEAT_MAX_OPS   64u
#define RECOMP_CHEAT_DESC_MAX  128u
#define RECOMP_CHEAT_CODE_MAX  512u

typedef enum RecompCheatOpType {
    RECOMP_CHEAT_OP_INVALID = 0,
    RECOMP_CHEAT_OP_GAMESHARK,  /* 01VVLLHH or 90..97VVLLHH */
    RECOMP_CHEAT_OP_GAMEGENIE,  /* XXX-XXX or XXX-XXX-XXX */
} RecompCheatOpType;

typedef struct RecompCheatOp {
    RecompCheatOpType type;
    uint8_t  gs_type;       /* GameShark bank/type byte (0x01, 0x90..0x97) */
    uint16_t addr;          /* Target 16-bit GB address */
    uint8_t  value;         /* Replacement / write byte */
    uint8_t  compare;       /* Game Genie 9-char compare byte */
    bool     has_compare;   /* True for 9-char Game Genie */
} RecompCheatOp;

typedef struct RecompCheatEntry {
    char          desc[RECOMP_CHEAT_DESC_MAX];
    char          raw_code[RECOMP_CHEAT_CODE_MAX];
    bool          enabled;
    bool          has_game_genie;
    bool          requires_interpreter;
    RecompCheatOp ops[RECOMP_CHEAT_MAX_OPS];
    size_t        op_count;
} RecompCheatEntry;

typedef struct RecompCheatList {
    RecompCheatEntry* entries;
    size_t            count;
    size_t            capacity;
    bool              interpreter_forced;
} RecompCheatList;

/* Initialize / destroy a cheat list. */
void recomp_cheats_init(RecompCheatList* list);
void recomp_cheats_free(RecompCheatList* list);

/* Parse a single GameShark or Game Genie code token (e.g. "010F38C1", "00A-12B-34C"). */
bool recomp_cheat_parse_op(const char* token, RecompCheatOp* out_op);

/* Decode common HTML entities (&amp;, &eacute;, &quot;, &lt;, &gt;, &#NN;, &#xHH;) in-place/copy. */
void recomp_cheat_decode_html(const char* src, char* dst, size_t dst_size);

/* Parse a RetroArch .cht text buffer into list (appends or replaces if list is freshly initialized).
 * Returns number of parsed cheats (0 if none). */
size_t recomp_cheats_parse_cht(RecompCheatList* list, const char* cht_text, size_t len);

/* Enable or disable a cheat by index. */
bool recomp_cheats_set_enabled(RecompCheatList* list, size_t index, bool enabled);

/* Rebuild the active Game Genie ROM overlay on ctx (via gbrt_data_mod) and update
 * recomp_gbrt_set_force_interpreter() based on RecompCartDescriptor.code_ranges.
 * Returns true if interpreter fallback is currently required by enabled Game Genie ops. */
bool recomp_cheats_sync_rom_patches(
    RecompCheatList* list,
    GBContext* ctx,
    const RecompCartDescriptor* desc);

/* Apply all enabled GameShark RAM writes once per frame (call at VBlank / frame boundary). */
void recomp_cheats_tick(const RecompCheatList* list, GBContext* ctx);

#ifdef __cplusplus
}
#endif

#endif /* RECOMP_CHEATS_H */
