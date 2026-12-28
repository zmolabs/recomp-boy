#pragma once

#include "gbrt_hash.h"

/* Check the standard 48-byte ROM header field without shipping its contents. */
static inline int recomp_valid_header_mark(const uint8_t *field) {
    return gbrt_sha256_matches_hex(field, 48,
        "daf4cabdc852baa0291849203f0b41fd0b4ecd58e0d7aff4a509f5de4d7f9a2e");
}

static inline int recomp_secondary_header(const uint8_t *rom, size_t size) {
    const size_t offset = 16u * 0x4000u + 0x104u;
    return rom && size >= offset + 48 && recomp_valid_header_mark(rom + offset);
}
