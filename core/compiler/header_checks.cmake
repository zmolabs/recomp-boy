# Replace the pinned sources' embedded validation tables in build-tree copies.
# A conventional deletion patch would itself redistribute all the removed bytes.
function(recomp_replace_region begin end replacement)
    string(FIND "${code}" "${begin}" first)
    string(FIND "${code}" "${end}" last)
    if(first LESS 0 OR last LESS_EQUAL first)
        message(FATAL_ERROR "Review upstream ${unit} before building. Cannot locate region starting at ${begin}")
    endif()
    string(SUBSTRING "${code}" 0 ${first} prefix)
    string(SUBSTRING "${code}" ${last} -1 suffix)
    set(code "${prefix}${replacement}${suffix}" PARENT_SCOPE)
endfunction()

# Generated carts select native DMG or CGB. For a custom cart that explicitly
# requests compatibility mode, use the existing DMG colors for all three slots.
function(recomp_prepare_ppu input output)
    set(unit ppu)
    file(READ "${input}" code)
    recomp_replace_region(" * CGB compatibility palette tables" " * Helpers" "")
    recomp_replace_region("static bool compat_license_is_nintendo(" "static void ppu_fill_palette_ram(" "")
    recomp_replace_region("static void ppu_load_compatibility_palettes(" "static void latch_scanline_registers("
        [=[static void ppu_load_compatibility_palettes(GBPPU* ppu, const GBContext* ctx) {
    (void)ctx;
    memset(ppu->bg_palette_ram, 0, sizeof(ppu->bg_palette_ram));
    memset(ppu->obj_palette_ram, 0, sizeof(ppu->obj_palette_ram));
    for (size_t i = 0; i < 4; ++i) {
        ppu->bg_palette_ram[2 * i] = (uint8_t)dmg_palette_rgb555[i];
        ppu->bg_palette_ram[2 * i + 1] = (uint8_t)(dmg_palette_rgb555[i] >> 8);
    }
    memcpy(ppu->obj_palette_ram, ppu->bg_palette_ram, 8);
    memcpy(ppu->obj_palette_ram + 8, ppu->bg_palette_ram, 8);
}

]=])
    if(code MATCHES "compat_(title|dup|palette_|copy_palette)")
        message(FATAL_ERROR "Review remaining compatibility data in ppu.c")
    endif()
    file(CONFIGURE OUTPUT "${output}" CONTENT "${code}" @ONLY)
endfunction()

function(recomp_header_checks unit input output)
    file(READ "${input}" code)
    if(unit STREQUAL "rom")
        recomp_replace_region("static const uint8_t NINTENDO_LOGO[48]" "std::optional<ROM> ROM::load(" "")
        recomp_replace_region("header_.logo_valid = std::equal(" "// Validate header checksum"
            "header_.logo_valid = recomp_valid_header_mark(header_.nintendo_logo);\n\n    ")
    elseif(unit STREQUAL "analyzer")
        recomp_replace_region("static bool is_mbc1_multicart(" "static BankId mapper_upper_bank("
            [=[static bool is_mbc1_multicart(const ROM& rom) {
    return rom.bank_count() > 0x10 && recomp_secondary_header(rom.data(), rom.size());
}

]=])
    elseif(unit STREQUAL "gbrt")
        recomp_replace_region("static bool gb_detect_mbc1_multicart(" "static uint16_t gb_wrap_rom_bank("
            [=[static bool gb_detect_mbc1_multicart(const uint8_t* rom, size_t rom_size) {
    return recomp_secondary_header(rom, rom_size);
}

]=])
    else()
        message(FATAL_ERROR "Unrecognized header check ${unit}")
    endif()
    file(CONFIGURE OUTPUT "${output}" CONTENT "#include \"recomp_header_checks.h\"\n${code}" @ONLY)
endfunction()
