#include "recomp_cheats.h"

#include <ctype.h>
#include <stdlib.h>
#include <string.h>

#include "gbrt_data_mod.h"
#include "recomp_gbrt_bridge.h"

/* Mirrors GBDataModEntry / GBDataModState in upstream gbrt_data_mod.c so
 * gbrt_data_mod_read_rom() and gbrt_data_mod_unload() work seamlessly without
 * modifying third_party/gb-recompiled/. */
typedef struct RecompDataModEntry {
    size_t   offset;
    size_t   size;
    uint8_t* replacement;
} RecompDataModEntry;

typedef struct RecompDataModState {
    uint8_t             package_set_sha256[32];
    size_t              entry_count;
    RecompDataModEntry* entries;
} RecompDataModState;

static int hex_val(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
    if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
    return -1;
}

static uint8_t ror8(uint8_t v, unsigned shift) {
    return (uint8_t)((v >> shift) | (v << (8u - shift)));
}

void recomp_cheats_init(RecompCheatList* list) {
    if (!list) return;
    memset(list, 0, sizeof(*list));
}

void recomp_cheats_free(RecompCheatList* list) {
    if (!list) return;
    free(list->entries);
    memset(list, 0, sizeof(*list));
}

bool recomp_cheat_parse_op(const char* token, RecompCheatOp* out_op) {
    if (!token || !out_op) return false;
    memset(out_op, 0, sizeof(*out_op));

    /* Strip whitespace and dashes, collect hex digits */
    uint8_t d[12];
    size_t n = 0;
    bool saw_dash = false;
    for (const char* p = token; *p; ++p) {
        if (*p == '-' || *p == ' ' || *p == '\t' || *p == ':') {
            if (*p == '-') saw_dash = true;
            continue;
        }
        int v = hex_val(*p);
        if (v < 0 || n >= sizeof(d)) {
            return false;
        }
        d[n++] = (uint8_t)v;
    }

    if (n == 8 && !saw_dash) {
        /* GameShark: TTVVLLHH */
        uint8_t gs_type = (uint8_t)((d[0] << 4) | d[1]);
        if (gs_type != 0x01u && (gs_type < 0x90u || gs_type > 0x97u)) {
            return false;
        }
        uint8_t value = (uint8_t)((d[2] << 4) | d[3]);
        uint8_t lo    = (uint8_t)((d[4] << 4) | d[5]);
        uint8_t hi    = (uint8_t)((d[6] << 4) | d[7]);
        out_op->type = RECOMP_CHEAT_OP_GAMESHARK;
        out_op->gs_type = gs_type;
        out_op->value = value;
        out_op->addr = (uint16_t)(((uint16_t)hi << 8) | lo);
        out_op->has_compare = false;
        return true;
    }

    if (n == 6 || n == 9) {
        /* Game Genie: ABC-DEF or ABC-DEF-GHI */
        uint8_t value = (uint8_t)((d[0] << 4) | d[1]);
        uint16_t addr = (uint16_t)((((uint16_t)(d[5] ^ 0x0Fu)) << 12) |
                                   ((uint16_t)d[2] << 8) |
                                   ((uint16_t)d[3] << 4) |
                                   (uint16_t)d[4]);
        if (addr > 0x7FFFu) {
            return false;
        }
        out_op->type = RECOMP_CHEAT_OP_GAMEGENIE;
        out_op->value = value;
        out_op->addr = addr;
        if (n == 9) {
            uint8_t raw_cmp = (uint8_t)((d[6] << 4) | d[8]);
            out_op->compare = (uint8_t)(ror8(raw_cmp, 2u) ^ 0xBAu);
            out_op->has_compare = true;
        } else {
            out_op->has_compare = false;
        }
        return true;
    }

    return false;
}

void recomp_cheat_decode_html(const char* src, char* dst, size_t dst_size) {
    if (!dst || dst_size == 0) return;
    if (!src) {
        dst[0] = '\0';
        return;
    }

    size_t out = 0;
    const char* p = src;
    while (*p && out + 1 < dst_size) {
        if (*p == '&') {
            if (strncmp(p, "&amp;", 5) == 0) {
                dst[out++] = '&'; p += 5; continue;
            }
            if (strncmp(p, "&quot;", 6) == 0) {
                dst[out++] = '"'; p += 6; continue;
            }
            if (strncmp(p, "&apos;", 6) == 0) {
                dst[out++] = '\''; p += 6; continue;
            }
            if (strncmp(p, "&lt;", 4) == 0) {
                dst[out++] = '<'; p += 4; continue;
            }
            if (strncmp(p, "&gt;", 4) == 0) {
                dst[out++] = '>'; p += 4; continue;
            }
            if (strncmp(p, "&eacute;", 8) == 0) {
                /* UTF-8 for U+00E9 (é): 0xC3 0xA9 */
                if (out + 2 < dst_size) {
                    dst[out++] = (char)0xC3;
                    dst[out++] = (char)0xA9;
                }
                p += 8;
                continue;
            }
            if (strncmp(p, "&Eacute;", 8) == 0) {
                if (out + 2 < dst_size) {
                    dst[out++] = (char)0xC3;
                    dst[out++] = (char)0x89;
                }
                p += 8;
                continue;
            }
        }
        dst[out++] = *p++;
    }
    dst[out] = '\0';
}

typedef struct RawCheatSlot {
    int  index;
    bool has_desc;
    bool has_code;
    bool has_enable;
    char desc[RECOMP_CHEAT_DESC_MAX];
    char code[RECOMP_CHEAT_CODE_MAX];
    bool enabled;
} RawCheatSlot;

static RawCheatSlot* find_or_add_slot(RawCheatSlot** slots, size_t* count, size_t* cap, int index) {
    for (size_t i = 0; i < *count; ++i) {
        if ((*slots)[i].index == index) {
            return &(*slots)[i];
        }
    }
    if (*count == *cap) {
        size_t new_cap = (*cap == 0) ? 16u : (*cap * 2u);
        RawCheatSlot* next = (RawCheatSlot*)realloc(*slots, new_cap * sizeof(RawCheatSlot));
        if (!next) return NULL;
        *slots = next;
        *cap = new_cap;
    }
    RawCheatSlot* slot = &(*slots)[(*count)++];
    memset(slot, 0, sizeof(*slot));
    slot->index = index;
    return slot;
}

static int compare_raw_slots(const void* a, const void* b) {
    const RawCheatSlot* sa = (const RawCheatSlot*)a;
    const RawCheatSlot* sb = (const RawCheatSlot*)b;
    return (sa->index > sb->index) - (sa->index < sb->index);
}

static void trim_value(const char* start, const char* end, char* out, size_t out_size) {
    while (start < end && isspace((unsigned char)*start)) start++;
    while (end > start && isspace((unsigned char)end[-1])) end--;
    if (end - start >= 2 && start[0] == '"' && end[-1] == '"') {
        start++;
        end--;
    }
    size_t n = (size_t)(end - start);
    if (n >= out_size) n = out_size - 1;
    memcpy(out, start, n);
    out[n] = '\0';
}

static void parse_multi_code(const char* raw_code, RecompCheatEntry* entry) {
    entry->op_count = 0;
    entry->has_game_genie = false;

    const char* p = raw_code;
    while (*p && entry->op_count < RECOMP_CHEAT_MAX_OPS) {
        while (*p && (*p == '+' || *p == ' ' || *p == '\t' || *p == ',' || *p == ';')) p++;
        if (!*p) break;
        const char* start = p;
        while (*p && *p != '+' && *p != ',' && *p != ';') p++;
        const char* end = p;
        while (end > start && isspace((unsigned char)end[-1])) end--;

        char tok[64];
        size_t len = (size_t)(end - start);
        if (len > 0 && len < sizeof(tok)) {
            memcpy(tok, start, len);
            tok[len] = '\0';
            RecompCheatOp op;
            if (recomp_cheat_parse_op(tok, &op)) {
                if (op.type == RECOMP_CHEAT_OP_GAMEGENIE) {
                    entry->has_game_genie = true;
                }
                entry->ops[entry->op_count++] = op;
            }
        }
    }
}

size_t recomp_cheats_parse_cht(RecompCheatList* list, const char* cht_text, size_t len) {
    if (!list || !cht_text || len == 0) return 0;

    RawCheatSlot* slots = NULL;
    size_t slot_count = 0;
    size_t slot_cap = 0;

    const char* p = cht_text;
    const char* end = cht_text + len;
    while (p < end) {
        const char* line_start = p;
        while (p < end && *p != '\n' && *p != '\r') p++;
        const char* line_end = p;
        while (p < end && (*p == '\n' || *p == '\r')) p++;

        while (line_start < line_end && isspace((unsigned char)*line_start)) line_start++;
        if (line_start == line_end || *line_start == '#') continue;

        const char* eq = (const char*)memchr(line_start, '=', (size_t)(line_end - line_start));
        if (!eq) continue;

        const char* key_end = eq;
        while (key_end > line_start && isspace((unsigned char)key_end[-1])) key_end--;
        size_t key_len = (size_t)(key_end - line_start);

        if (key_len > 5 && strncmp(line_start, "cheat", 5) == 0 && isdigit((unsigned char)line_start[5])) {
            const char* num_p = line_start + 5;
            int idx = 0;
            while (num_p < key_end && isdigit((unsigned char)*num_p)) {
                idx = idx * 10 + (*num_p - '0');
                num_p++;
            }
            if (num_p < key_end && *num_p == '_') {
                num_p++;
                size_t suffix_len = (size_t)(key_end - num_p);
                RawCheatSlot* slot = find_or_add_slot(&slots, &slot_count, &slot_cap, idx);
                if (!slot) break;

                if (suffix_len == 4 && strncmp(num_p, "desc", 4) == 0) {
                    char tmp[RECOMP_CHEAT_DESC_MAX];
                    trim_value(eq + 1, line_end, tmp, sizeof(tmp));
                    recomp_cheat_decode_html(tmp, slot->desc, sizeof(slot->desc));
                    slot->has_desc = true;
                } else if (suffix_len == 4 && strncmp(num_p, "code", 4) == 0) {
                    trim_value(eq + 1, line_end, slot->code, sizeof(slot->code));
                    slot->has_code = true;
                } else if (suffix_len == 6 && strncmp(num_p, "enable", 6) == 0) {
                    char tmp[32];
                    trim_value(eq + 1, line_end, tmp, sizeof(tmp));
                    slot->enabled = (strcmp(tmp, "true") == 0 || strcmp(tmp, "1") == 0);
                    slot->has_enable = true;
                }
            }
        }
    }

    if (slot_count > 1) {
        qsort(slots, slot_count, sizeof(RawCheatSlot), compare_raw_slots);
    }

    size_t added = 0;
    for (size_t i = 0; i < slot_count; ++i) {
        const RawCheatSlot* s = &slots[i];
        /* Skip trailing empty enable-only lines that have no code and no desc */
        if (!s->has_code || s->code[0] == '\0') continue;

        RecompCheatEntry entry;
        memset(&entry, 0, sizeof(entry));
        if (s->has_desc && s->desc[0] != '\0') {
            strncpy(entry.desc, s->desc, sizeof(entry.desc) - 1);
        } else {
            strncpy(entry.desc, "Unnamed Cheat", sizeof(entry.desc) - 1);
        }
        strncpy(entry.raw_code, s->code, sizeof(entry.raw_code) - 1);
        entry.enabled = s->enabled;
        parse_multi_code(entry.raw_code, &entry);
        if (entry.op_count == 0) continue;

        if (list->count == list->capacity) {
            size_t new_cap = (list->capacity == 0) ? 16u : (list->capacity * 2u);
            RecompCheatEntry* next = (RecompCheatEntry*)realloc(
                list->entries, new_cap * sizeof(RecompCheatEntry));
            if (!next) break;
            list->entries = next;
            list->capacity = new_cap;
        }
        list->entries[list->count++] = entry;
        added++;
    }

    free(slots);
    return added;
}

bool recomp_cheats_set_enabled(RecompCheatList* list, size_t index, bool enabled) {
    if (!list || index >= list->count) return false;
    list->entries[index].enabled = enabled;
    return true;
}

typedef struct PendingPatch {
    size_t  offset;
    uint8_t value;
} PendingPatch;

static int compare_patches(const void* a, const void* b) {
    const PendingPatch* pa = (const PendingPatch*)a;
    const PendingPatch* pb = (const PendingPatch*)b;
    return (pa->offset > pb->offset) - (pa->offset < pb->offset);
}

static bool patch_overlaps_code(
    uint16_t bank,
    uint16_t addr,
    const RecompCartDescriptor* desc)
{
    /* Conservative fallback if no code_ranges inventory was provided */
    if (!desc || !desc->code_ranges || desc->code_range_count == 0) {
        return true;
    }
    for (uint32_t i = 0; i < desc->code_range_count; ++i) {
        const RecompCodeRange* r = &desc->code_ranges[i];
        if (r->bank == bank && addr >= r->start_addr && addr < r->end_addr) {
            return true;
        }
    }
    return false;
}

bool recomp_cheats_sync_rom_patches(
    RecompCheatList* list,
    GBContext* ctx,
    const RecompCartDescriptor* desc)
{
    if (!ctx) return false;

    /* Clear any existing overlay first */
    gbrt_data_mod_unload(ctx);

    if (!list || !ctx->rom || ctx->rom_size == 0) {
        if (list) list->interpreter_forced = false;
        recomp_gbrt_set_force_interpreter(false);
        return false;
    }

    const size_t bank_count = (ctx->rom_size + 0x3FFFu) / 0x4000u;
    PendingPatch* patches = NULL;
    size_t patch_count = 0;
    size_t patch_cap = 0;
    bool any_code_overlap = false;

    for (size_t i = 0; i < list->count; ++i) {
        RecompCheatEntry* entry = &list->entries[i];
        entry->requires_interpreter = false;
        if (!entry->enabled || !entry->has_game_genie) continue;

        for (size_t j = 0; j < entry->op_count; ++j) {
            const RecompCheatOp* op = &entry->ops[j];
            if (op->type != RECOMP_CHEAT_OP_GAMEGENIE) continue;

            size_t b_start = (op->addr < 0x4000u) ? 0u : 1u;
            size_t b_end   = (op->addr < 0x4000u) ? 1u : bank_count;
            uint16_t bank_offset = (op->addr < 0x4000u) ? op->addr : (uint16_t)(op->addr - 0x4000u);

            for (size_t b = b_start; b < b_end; ++b) {
                size_t phys = b * 0x4000u + bank_offset;
                if (phys >= ctx->rom_size) continue;
                if (op->has_compare && ctx->rom[phys] != op->compare) continue;

                if (patch_overlaps_code((uint16_t)b, op->addr, desc)) {
                    entry->requires_interpreter = true;
                    any_code_overlap = true;
                }

                if (patch_count == patch_cap) {
                    size_t new_cap = (patch_cap == 0) ? 16u : (patch_cap * 2u);
                    PendingPatch* next = (PendingPatch*)realloc(patches, new_cap * sizeof(PendingPatch));
                    if (!next) break;
                    patches = next;
                    patch_cap = new_cap;
                }
                patches[patch_count].offset = phys;
                patches[patch_count].value = op->value;
                patch_count++;
            }
        }
    }

    if (patch_count > 0) {
        qsort(patches, patch_count, sizeof(PendingPatch), compare_patches);

        /* Deduplicate identical offsets (last write wins) */
        size_t unique = 0;
        for (size_t i = 0; i < patch_count; ++i) {
            if (unique > 0 && patches[unique - 1].offset == patches[i].offset) {
                patches[unique - 1].value = patches[i].value;
            } else {
                patches[unique++] = patches[i];
            }
        }

        RecompDataModState* state = (RecompDataModState*)calloc(1, sizeof(RecompDataModState));
        if (state) {
            state->entries = (RecompDataModEntry*)calloc(unique, sizeof(RecompDataModEntry));
            if (state->entries) {
                for (size_t i = 0; i < unique; ++i) {
                    uint8_t* rep = (uint8_t*)malloc(1);
                    if (!rep) break;
                    rep[0] = patches[i].value;
                    state->entries[state->entry_count].offset = patches[i].offset;
                    state->entries[state->entry_count].size = 1u;
                    state->entries[state->entry_count].replacement = rep;
                    state->entry_count++;
                }
                ctx->data_mod_state = state;
            } else {
                free(state);
            }
        }
    }

    free(patches);
    list->interpreter_forced = any_code_overlap;
    recomp_gbrt_set_force_interpreter(any_code_overlap);
    return any_code_overlap;
}

void recomp_cheats_tick(const RecompCheatList* list, GBContext* ctx) {
    if (!list || !ctx) return;

    for (size_t i = 0; i < list->count; ++i) {
        const RecompCheatEntry* entry = &list->entries[i];
        if (!entry->enabled) continue;

        for (size_t j = 0; j < entry->op_count; ++j) {
            const RecompCheatOp* op = &entry->ops[j];
            if (op->type != RECOMP_CHEAT_OP_GAMESHARK) continue;

            if (op->gs_type == 0x01u) {
                gb_write8(ctx, op->addr, op->value);
            } else if (op->gs_type >= 0x90u && op->gs_type <= 0x97u) {
                uint8_t bank = (uint8_t)(op->gs_type & 0x07u);
                if (ctx->wram) {
                    if (op->addr >= 0xD000u && op->addr <= 0xDFFFu) {
                        size_t offset = (size_t)bank * 0x1000u + (size_t)(op->addr - 0xD000u);
                        ctx->wram[offset] = op->value;
                    } else if (op->addr >= 0xC000u && op->addr <= 0xCFFFu) {
                        ctx->wram[op->addr - 0xC000u] = op->value;
                    }
                }
            }
        }
    }
}
