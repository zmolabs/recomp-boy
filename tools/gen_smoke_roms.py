#!/usr/bin/env python3
"""
Deterministic synthetic legal Game Boy / Game Boy Color test ROM generator.

License: MIT (Recomp Boy project, 100% repo-owned synthetic test fixtures).
No copyrighted commercial code, graphics, or Nintendo BIOS bytes are used.
"""

from __future__ import annotations

import argparse
from pathlib import Path
from typing import Dict, List, Tuple


class Sm83Asm:
    """Minimal deterministic SM83 (Sharp LR35902) assembler for synthetic test ROMs."""

    def __init__(self, origin: int = 0x0150) -> None:
        self.origin = origin
        self.buf = bytearray()
        self.labels: Dict[str, int] = {}
        self.fixups_abs16: List[Tuple[int, str]] = []
        self.fixups_rel8: List[Tuple[int, str]] = []

    @property
    def pc(self) -> int:
        return self.origin + len(self.buf)

    def label(self, name: str) -> None:
        if name in self.labels:
            raise ValueError(f"Duplicate label: {name}")
        self.labels[name] = self.pc

    def emit(self, *bs: int) -> None:
        for b in bs:
            self.buf.append(b & 0xFF)

    def emit16(self, val: int) -> None:
        self.emit(val & 0xFF, (val >> 8) & 0xFF)

    def nop(self) -> None:
        self.emit(0x00)

    def di(self) -> None:
        self.emit(0xF3)

    def ei(self) -> None:
        self.emit(0xFB)

    def halt(self) -> None:
        self.emit(0x76)

    def ret(self) -> None:
        self.emit(0xC9)

    def reti(self) -> None:
        self.emit(0xD9)

    def ld_a_n(self, n: int) -> None:
        self.emit(0x3E, n)

    def ld_b_n(self, n: int) -> None:
        self.emit(0x06, n)

    def ld_c_n(self, n: int) -> None:
        self.emit(0x0E, n)

    def ld_d_n(self, n: int) -> None:
        self.emit(0x16, n)

    def ld_e_n(self, n: int) -> None:
        self.emit(0x1E, n)

    def ld_hl_nn(self, nn: int) -> None:
        self.emit(0x21)
        self.emit16(nn)

    def ld_hl_label(self, label: str) -> None:
        self.emit(0x21)
        self.fixups_abs16.append((len(self.buf), label))
        self.emit16(0)

    def ld_de_nn(self, nn: int) -> None:
        self.emit(0x11)
        self.emit16(nn)

    def ld_bc_nn(self, nn: int) -> None:
        self.emit(0x01)
        self.emit16(nn)

    def ld_sp_nn(self, nn: int) -> None:
        self.emit(0x31)
        self.emit16(nn)

    def ldh_n_a(self, reg_low: int) -> None:
        self.emit(0xE0, reg_low)

    def ldh_a_n(self, reg_low: int) -> None:
        self.emit(0xF0, reg_low)

    def ld_nn_a(self, addr: int) -> None:
        self.emit(0xEA)
        self.emit16(addr)

    def ld_a_nn(self, addr: int) -> None:
        self.emit(0xFA)
        self.emit16(addr)

    def ld_hli_a(self) -> None:
        self.emit(0x22)

    def ld_a_hli(self) -> None:
        self.emit(0x2A)

    def ld_a_hl(self) -> None:
        self.emit(0x7E)

    def ld_hl_a(self) -> None:
        self.emit(0x77)

    def ld_a_de(self) -> None:
        self.emit(0x1A)

    def ld_de_a(self) -> None:
        self.emit(0x12)

    def ld_b_a(self) -> None:
        self.emit(0x47)

    def ld_c_a(self) -> None:
        self.emit(0x4F)

    def ld_a_b(self) -> None:
        self.emit(0x78)

    def ld_a_c(self) -> None:
        self.emit(0x79)

    def ld_a_e(self) -> None:
        self.emit(0x7B)

    def ld_e_a(self) -> None:
        self.emit(0x5F)

    def inc_a(self) -> None:
        self.emit(0x3C)

    def dec_a(self) -> None:
        self.emit(0x3D)

    def inc_b(self) -> None:
        self.emit(0x04)

    def dec_b(self) -> None:
        self.emit(0x05)

    def inc_c(self) -> None:
        self.emit(0x0C)

    def dec_c(self) -> None:
        self.emit(0x0D)

    def inc_e(self) -> None:
        self.emit(0x1C)

    def inc_hl(self) -> None:
        self.emit(0x23)

    def inc_de(self) -> None:
        self.emit(0x13)

    def dec_bc(self) -> None:
        self.emit(0x0B)

    def xor_a(self) -> None:
        self.emit(0xAF)

    def and_n(self, n: int) -> None:
        self.emit(0xE6, n)

    def or_b(self) -> None:
        self.emit(0xB0)

    def or_c(self) -> None:
        self.emit(0xB1)

    def cp_n(self, n: int) -> None:
        self.emit(0xFE, n)

    def bit_a(self, bit: int) -> None:
        self.emit(0xCB, 0x47 | ((bit & 7) << 3))

    def cpl(self) -> None:
        self.emit(0x2F)

    def jr(self, label: str) -> None:
        self.emit(0x18)
        self.fixups_rel8.append((len(self.buf), label))
        self.emit(0)

    def jr_z(self, label: str) -> None:
        self.emit(0x28)
        self.fixups_rel8.append((len(self.buf), label))
        self.emit(0)

    def jr_nz(self, label: str) -> None:
        self.emit(0x20)
        self.fixups_rel8.append((len(self.buf), label))
        self.emit(0)

    def jr_c(self, label: str) -> None:
        self.emit(0x38)
        self.fixups_rel8.append((len(self.buf), label))
        self.emit(0)

    def jp(self, label: str) -> None:
        self.emit(0xC3)
        self.fixups_abs16.append((len(self.buf), label))
        self.emit16(0)

    def call(self, label: str) -> None:
        self.emit(0xCD)
        self.fixups_abs16.append((len(self.buf), label))
        self.emit16(0)

    def push_af(self) -> None:
        self.emit(0xF5)

    def pop_af(self) -> None:
        self.emit(0xF1)

    def push_bc(self) -> None:
        self.emit(0xC5)

    def pop_bc(self) -> None:
        self.emit(0xC1)

    def push_hl(self) -> None:
        self.emit(0xE5)

    def pop_hl(self) -> None:
        self.emit(0xE1)

    def link(self) -> bytes:
        out = bytearray(self.buf)
        for off, lbl in self.fixups_abs16:
            addr = self.labels[lbl]
            out[off] = addr & 0xFF
            out[off + 1] = (addr >> 8) & 0xFF
        for off, lbl in self.fixups_rel8:
            target = self.labels[lbl]
            next_pc = self.origin + off + 1
            delta = target - next_pc
            if not (-128 <= delta <= 127):
                raise ValueError(f"Relative jump to {lbl} out of range: {delta}")
            out[off] = delta & 0xFF
        return bytes(out)


def finalize_rom(
    rom: bytearray,
    title: str,
    cgb_flag: int,
    cart_type: int,
    rom_size_code: int,
    ram_size_code: int,
) -> bytes:
    """Populate standard Game Boy cartridge header and valid checksums."""
    # Entry point at 0x0100: NOP; JP 0x0150
    rom[0x0100:0x0104] = bytes([0x00, 0xC3, 0x50, 0x01])

    # VBlank interrupt vector at 0x0040: RETI
    rom[0x0040] = 0xD9

    # Title (0x0134..0x0142 for DMG, 0x0134..0x013E for CGB)
    max_len = 11 if cgb_flag in (0x80, 0xC0) else 15
    encoded_title = title.encode("ascii")[:max_len]
    for i in range(0x0134, 0x0143):
        rom[i] = 0x00
    rom[0x0134 : 0x0134 + len(encoded_title)] = encoded_title

    rom[0x0143] = cgb_flag & 0xFF
    rom[0x0144] = ord("R")
    rom[0x0145] = ord("B")
    rom[0x0146] = 0x00  # No SGB
    rom[0x0147] = cart_type & 0xFF
    rom[0x0148] = rom_size_code & 0xFF
    rom[0x0149] = ram_size_code & 0xFF
    rom[0x014A] = 0x01  # Non-Japanese
    rom[0x014B] = 0x33  # Use new licensee code
    rom[0x014C] = 0x00  # Version 0

    # Header checksum (0x014D)
    chk = 0
    for addr in range(0x0134, 0x014D):
        chk = (chk - rom[addr] - 1) & 0xFF
    rom[0x014D] = chk

    # Global checksum (0x014E..0x014F)
    gsum = 0
    for idx, b in enumerate(rom):
        if idx not in (0x014E, 0x014F):
            gsum = (gsum + b) & 0xFFFF
    rom[0x014E] = (gsum >> 8) & 0xFF
    rom[0x014F] = gsum & 0xFF
    return bytes(rom)


def emit_wait_vblank(a: Sm83Asm, prefix: str) -> None:
    a.label(f"{prefix}_wait_vb")
    a.ldh_a_n(0x44)  # LY
    a.cp_n(144)
    a.jr_c(f"{prefix}_wait_vb")


def emit_trigger_tone(a: Sm83Asm, freq_low: int, freq_hi: int) -> None:
    """Trigger a short Channel 1 square-wave beep."""
    a.ld_a_n(0x00)
    a.ldh_n_a(0x10)  # NR10 sweep off
    a.ld_a_n(0x80)
    a.ldh_n_a(0x11)  # NR11 50% duty
    a.ld_a_n(0xF3)
    a.ldh_n_a(0x12)  # NR12 vol 15, decay 3
    a.ld_a_n(freq_low)
    a.ldh_n_a(0x13)  # NR13 freq low
    a.ld_a_n(0x80 | (freq_hi & 0x07))
    a.ldh_n_a(0x14)  # NR14 trigger


def build_smoke_dmg() -> bytes:
    """
    32 KiB DMG test ROM (MBC1 + 8 KiB Battery RAM):
      - Renders 4-shade vertical test bars + checkerboard band (tests scaling & DMG shaders)
      - Smoothly scrolls SCX each frame; D-pad adjusts SCX/SCY
      - A/B plays Ch1 square-wave audio tones
      - Increments battery SRAM boot counter at $A000 and Start-press counter at $A003
      - Maintains frame counter in WRAM $C000/$C001
    """
    rom = bytearray(32 * 1024)
    a = Sm83Asm(0x0150)

    a.di()
    a.ld_sp_nn(0xDFF0)

    # Wait for VBlank and turn LCD off to safely load VRAM
    emit_wait_vblank(a, "init")
    a.xor_a()
    a.ldh_n_a(0x40)  # LCDC = 0 (LCD off)

    # Copy 5 tiles (80 bytes) from tile_data to VRAM 0x8000
    a.ld_hl_label("tile_data")
    a.ld_de_nn(0x8000)
    a.ld_b_n(5 * 16)
    a.label("copy_tiles")
    a.ld_a_hli()
    a.ld_de_a()
    a.inc_de()
    a.dec_b()
    a.jr_nz("copy_tiles")

    # Fill 32x32 BG tilemap at 0x9800:
    # Rows 0..3 & 14..17: checkerboard (tile 4) for LCD grid / overscale crop visibility
    # Rows 4..13: 4-shade vertical bars (tiles 0,1,2,3 repeating every 4 cols)
    a.ld_hl_nn(0x9800)
    a.ld_b_n(0)  # row 0..31
    a.label("map_row")
    a.ld_c_n(0)  # col 0..31
    a.label("map_col")
    a.ld_a_b()
    a.cp_n(4)
    a.jr_c("use_checker")
    a.cp_n(14)
    a.jr_c("use_bars")
    a.cp_n(18)
    a.jr_c("use_checker")
    a.label("use_bars")
    a.ld_a_c()
    a.and_n(0x03)
    a.jr("write_tile")
    a.label("use_checker")
    a.ld_a_n(4)
    a.label("write_tile")
    a.ld_hli_a()
    a.inc_c()
    a.ld_a_c()
    a.cp_n(32)
    a.jr_nz("map_col")
    a.inc_b()
    a.ld_a_b()
    a.cp_n(32)
    a.jr_nz("map_row")

    # Palette & scroll defaults
    a.ld_a_n(0xE4)  # BGP: 3,2,1,0
    a.ldh_n_a(0x47)
    a.xor_a()
    a.ldh_n_a(0x42)  # SCY = 0
    a.ldh_n_a(0x43)  # SCX = 0
    a.ld_nn_a(0xC000)  # frame_lo = 0
    a.ld_nn_a(0xC001)  # frame_hi = 0
    a.ld_nn_a(0xC002)  # prev_buttons = 0

    # Enable APU master + stereo output
    a.ld_a_n(0x80)
    a.ldh_n_a(0x26)  # NR52 on
    a.ld_a_n(0x77)
    a.ldh_n_a(0x24)  # NR50 max vol L/R
    a.ld_a_n(0xFF)
    a.ldh_n_a(0x25)  # NR51 all channels L/R

    # Increment battery SRAM boot counter at $A000 and stamp magic "RB" at $A001..$A002
    a.ld_a_n(0x0A)
    a.ld_nn_a(0x0000)  # Enable MBC1 SRAM
    a.ld_a_nn(0xA000)
    a.inc_a()
    a.ld_nn_a(0xA000)
    a.ld_a_n(ord("R"))
    a.ld_nn_a(0xA001)
    a.ld_a_n(ord("B"))
    a.ld_nn_a(0xA002)
    a.xor_a()
    a.ld_nn_a(0x0000)  # Disable MBC1 SRAM

    # Turn LCD ON (LCDC = 0x91: LCD on, unsigned 0x8000 tile data, 0x9800 BG map, BG on)
    a.ld_a_n(0x91)
    a.ldh_n_a(0x40)

    # Enable VBlank interrupt
    a.ld_a_n(0x01)
    a.ldh_n_a(0xFF)  # IE = VBlank
    a.xor_a()
    a.ldh_n_a(0x0F)  # IF = 0
    a.ei()

    # Main per-frame loop
    a.label("main_loop")
    a.halt()
    a.nop()

    # Increment 16-bit frame counter at $C000/$C001
    a.ld_a_nn(0xC000)
    a.inc_a()
    a.ld_nn_a(0xC000)
    a.jr_nz("no_frame_carry")
    a.ld_a_nn(0xC001)
    a.inc_a()
    a.ld_nn_a(0xC001)
    a.label("no_frame_carry")

    # Auto-scroll SCX by +1 every frame
    a.ldh_a_n(0x43)
    a.inc_a()
    a.ldh_n_a(0x43)

    # Read D-pad (select P14 low -> write 0x20 to 0xFF00)
    a.ld_a_n(0x20)
    a.ldh_n_a(0x00)
    a.ldh_a_n(0x00)
    a.ldh_a_n(0x00)
    a.cpl()
    a.and_n(0x0F)
    a.ld_b_a()  # B = active-high D-pad (bit0=R, bit1=L, bit2=U, bit3=D)

    # Up -> SCY--
    a.ld_a_b()
    a.bit_a(2)
    a.jr_z("no_up")
    a.ldh_a_n(0x42)
    a.dec_a()
    a.ldh_n_a(0x42)
    a.label("no_up")

    # Down -> SCY++
    a.ld_a_b()
    a.bit_a(3)
    a.jr_z("no_down")
    a.ldh_a_n(0x42)
    a.inc_a()
    a.ldh_n_a(0x42)
    a.label("no_down")

    # Right -> SCX += 2
    a.ld_a_b()
    a.bit_a(0)
    a.jr_z("no_right")
    a.ldh_a_n(0x43)
    a.inc_a()
    a.inc_a()
    a.ldh_n_a(0x43)
    a.label("no_right")

    # Left -> SCX -= 2
    a.ld_a_b()
    a.bit_a(1)
    a.jr_z("no_left")
    a.ldh_a_n(0x43)
    a.dec_a()
    a.dec_a()
    a.ldh_n_a(0x43)
    a.label("no_left")

    # Read Action buttons (select P15 low -> write 0x10 to 0xFF00)
    a.ld_a_n(0x10)
    a.ldh_n_a(0x00)
    a.ldh_a_n(0x00)
    a.ldh_a_n(0x00)
    a.cpl()
    a.and_n(0x0F)
    a.ld_c_a()  # C = active-high buttons (bit0=A, bit1=B, bit2=Sel, bit3=Start)

    # Edge-detect newly pressed buttons: E = C & ~prev_buttons
    a.ld_a_nn(0xC002)
    a.cpl()
    a.ld_e_a()
    a.ld_a_c()
    a.ld_nn_a(0xC002)
    # A = C & E
    a.ld_hl_nn(0xC003)
    a.ld_hl_a()
    a.ld_a_e()
    a.emit(0xA6)  # AND (HL)
    a.ld_e_a()  # E = rising edges

    # A pressed -> high tone
    a.ld_a_e()
    a.bit_a(0)
    a.jr_z("no_btn_a")
    emit_trigger_tone(a, 0x00, 0x07)
    a.label("no_btn_a")

    # B pressed -> lower tone
    a.ld_a_e()
    a.bit_a(1)
    a.jr_z("no_btn_b")
    emit_trigger_tone(a, 0x80, 0x06)
    a.label("no_btn_b")

    # Start pressed -> increment battery SRAM Start counter at $A003 + confirm beep
    a.ld_a_e()
    a.bit_a(3)
    a.jr_z("no_btn_start")
    a.ld_a_n(0x0A)
    a.ld_nn_a(0x0000)
    a.ld_a_nn(0xA003)
    a.inc_a()
    a.ld_nn_a(0xA003)
    a.xor_a()
    a.ld_nn_a(0x0000)
    emit_trigger_tone(a, 0xC0, 0x06)
    a.label("no_btn_start")

    a.jp("main_loop")

    # 5 tiles (2bpp, 16 bytes each)
    a.label("tile_data")
    # Tile 0: solid shade 0 (00)
    for _ in range(16):
        a.emit(0x00)
    # Tile 1: solid shade 1 (lo=1, hi=0)
    for _ in range(8):
        a.emit(0xFF, 0x00)
    # Tile 2: solid shade 2 (lo=0, hi=1)
    for _ in range(8):
        a.emit(0x00, 0xFF)
    # Tile 3: solid shade 3 (lo=1, hi=1)
    for _ in range(8):
        a.emit(0xFF, 0xFF)
    # Tile 4: 2x2 checkerboard alternating shade 0 and shade 3
    for row in range(8):
        pat = 0xCC if (row // 2) % 2 == 0 else 0x33
        a.emit(pat, pat)

    code = a.link()
    rom[0x0150 : 0x0150 + len(code)] = code
    return finalize_rom(
        rom,
        title="RECOMP SMOKE",
        cgb_flag=0x00,
        cart_type=0x03,  # MBC1 + RAM + BATTERY
        rom_size_code=0x00,  # 32 KiB
        ram_size_code=0x02,  # 8 KiB
    )


def build_smoke_gbc() -> bytes:
    """
    32 KiB GBC-only test ROM (CGB flag 0xC0, MBC1 + 8 KiB Battery RAM):
      - Programs 8 saturated RGB555 CGB background palettes (Red, Green, Blue, Cyan,
        Magenta, Yellow, White, Warm Orange) with 4 luminance steps each
      - Renders vertical color bars across VRAM bank 0 tiles + VRAM bank 1 attributes
      - Scrolls SCX smoothly and writes signature "GBC" + boot counter to SRAM
    """
    rom = bytearray(32 * 1024)
    a = Sm83Asm(0x0150)

    a.di()
    a.ld_sp_nn(0xDFF0)

    emit_wait_vblank(a, "gbc_init")
    a.xor_a()
    a.ldh_n_a(0x40)  # LCD off

    # Load 4 solid tiles (shades 0..3) into VRAM bank 0
    a.xor_a()
    a.ldh_n_a(0x4F)  # VBK = 0
    a.ld_hl_label("gbc_tiles")
    a.ld_de_nn(0x8000)
    a.ld_b_n(4 * 16)
    a.label("gbc_copy_tiles")
    a.ld_a_hli()
    a.ld_de_a()
    a.inc_de()
    a.dec_b()
    a.jr_nz("gbc_copy_tiles")

    # Fill BG tilemap (VRAM bank 0): vertical gradient rows using tiles 0..3
    a.ld_hl_nn(0x9800)
    a.ld_b_n(0)
    a.label("gbc_map_row")
    a.ld_c_n(0)
    a.label("gbc_map_col")
    # Tile index = (row / 4) & 3 (4 brightness bands vertically)
    a.ld_a_b()
    a.emit(0xCB, 0x3F)  # SRL A
    a.emit(0xCB, 0x3F)  # SRL A
    a.and_n(0x03)
    a.ld_hli_a()
    a.inc_c()
    a.ld_a_c()
    a.cp_n(32)
    a.jr_nz("gbc_map_col")
    a.inc_b()
    a.ld_a_b()
    a.cp_n(32)
    a.jr_nz("gbc_map_row")

    # Fill BG attribute map (VRAM bank 1): palette index = (col / 2) & 7 (8 color bars horizontally)
    a.ld_a_n(0x01)
    a.ldh_n_a(0x4F)  # VBK = 1
    a.ld_hl_nn(0x9800)
    a.ld_b_n(0)
    a.label("gbc_attr_row")
    a.ld_c_n(0)
    a.label("gbc_attr_col")
    a.ld_a_c()
    a.emit(0xCB, 0x3F)  # SRL A
    a.and_n(0x07)
    a.ld_hli_a()
    a.inc_c()
    a.ld_a_c()
    a.cp_n(32)
    a.jr_nz("gbc_attr_col")
    a.inc_b()
    a.ld_a_b()
    a.cp_n(32)
    a.jr_nz("gbc_attr_row")

    a.xor_a()
    a.ldh_n_a(0x4F)  # Back to VBK = 0

    # Program all 8 CGB BG palettes (64 bytes via BCPS=0x80 auto-inc, BCPD=0xFF69)
    a.ld_a_n(0x80)
    a.ldh_n_a(0x68)  # BCPS = 0 | auto-increment
    a.ld_hl_label("gbc_palettes")
    a.ld_b_n(64)
    a.label("gbc_copy_pal")
    a.ld_a_hli()
    a.ldh_n_a(0x69)  # BCPD
    a.dec_b()
    a.jr_nz("gbc_copy_pal")

    # Stamp battery SRAM marker "GBC" + boot count
    a.ld_a_n(0x0A)
    a.ld_nn_a(0x0000)
    a.ld_a_nn(0xA000)
    a.inc_a()
    a.ld_nn_a(0xA000)
    a.ld_a_n(ord("G"))
    a.ld_nn_a(0xA001)
    a.ld_a_n(ord("B"))
    a.ld_nn_a(0xA002)
    a.ld_a_n(ord("C"))
    a.ld_nn_a(0xA003)
    a.xor_a()
    a.ld_nn_a(0x0000)

    # Enable APU
    a.ld_a_n(0x80)
    a.ldh_n_a(0x26)
    a.ld_a_n(0x77)
    a.ldh_n_a(0x24)
    a.ld_a_n(0xFF)
    a.ldh_n_a(0x25)

    # Turn LCD on + VBlank IRQ
    a.xor_a()
    a.ldh_n_a(0x42)
    a.ldh_n_a(0x43)
    a.ld_a_n(0x91)
    a.ldh_n_a(0x40)
    a.ld_a_n(0x01)
    a.ldh_n_a(0xFF)
    a.xor_a()
    a.ldh_n_a(0x0F)
    a.ei()

    a.label("gbc_loop")
    a.halt()
    a.nop()
    a.ldh_a_n(0x43)
    a.inc_a()
    a.ldh_n_a(0x43)
    a.jp("gbc_loop")

    # 4 solid tiles
    a.label("gbc_tiles")
    for _ in range(16):
        a.emit(0x00)
    for _ in range(8):
        a.emit(0xFF, 0x00)
    for _ in range(8):
        a.emit(0x00, 0xFF)
    for _ in range(8):
        a.emit(0xFF, 0xFF)

    # 8 CGB palettes x 4 RGB555 colors (little-endian 16-bit)
    def rgb555(r: int, g: int, b: int) -> int:
        return (r & 0x1F) | ((g & 0x1F) << 5) | ((b & 0x1F) << 10)

    base_colors = [
        (31, 0, 0),    # Red
        (0, 31, 0),    # Green
        (0, 0, 31),    # Blue
        (0, 31, 31),   # Cyan
        (31, 0, 31),   # Magenta
        (31, 31, 0),   # Yellow
        (31, 31, 31),  # White
        (31, 16, 0),   # Orange
    ]
    a.label("gbc_palettes")
    for r, g, b in base_colors:
        for scale in (1.0, 0.72, 0.44, 0.16):
            c = rgb555(int(r * scale), int(g * scale), int(b * scale))
            a.emit16(c)

    code = a.link()
    rom[0x0150 : 0x0150 + len(code)] = code
    return finalize_rom(
        rom,
        title="RECOMP GBC",
        cgb_flag=0xC0,
        cart_type=0x03,  # MBC1 + RAM + BATTERY
        rom_size_code=0x00,  # 32 KiB
        ram_size_code=0x02,  # 8 KiB
    )


def build_smoke_mbc3_rtc() -> bytes:
    """
    64 KiB (4-bank) MBC3 + Timer + Battery RAM fixture ROM:
      - Reads marker bytes from ROM banks 1, 2, 3 ($4000) and stores them into SRAM $A000..$A002
      - Latches MBC3 RTC and copies RTC seconds register ($08) into WRAM $C010
      - Renders a diagonal tile pattern on screen
    """
    rom = bytearray(64 * 1024)
    # Place unique bank markers at offset 0 of banks 1, 2, 3
    rom[0x4000] = 0xB1
    rom[0x8000] = 0xB2
    rom[0xC000] = 0xB3

    a = Sm83Asm(0x0150)
    a.di()
    a.ld_sp_nn(0xDFF0)

    emit_wait_vblank(a, "rtc_init")
    a.xor_a()
    a.ldh_n_a(0x40)

    # Enable SRAM/RTC
    a.ld_a_n(0x0A)
    a.ld_nn_a(0x0000)

    # Read bank 1, 2, 3 markers into SRAM $A000..$A002
    for bank, dest in ((1, 0xA000), (2, 0xA001), (3, 0xA002)):
        a.ld_a_n(bank)
        a.ld_nn_a(0x2000)  # Select ROM bank
        a.ld_a_nn(0x4000)
        a.ld_nn_a(dest)

    # Latch RTC and read RTC seconds register (0x08) into WRAM $C010
    a.xor_a()
    a.ld_nn_a(0x6000)
    a.ld_a_n(0x01)
    a.ld_nn_a(0x6000)
    a.ld_a_n(0x08)
    a.ld_nn_a(0x4000)  # Select RTC seconds
    a.ld_a_nn(0xA000)
    a.ld_nn_a(0xC010)
    a.xor_a()
    a.ld_nn_a(0x4000)  # Back to RAM bank 0
    a.ld_nn_a(0x0000)  # Disable SRAM/RTC

    # Load 2 tiles (shade 0 and shade 2) and draw diagonal stripes
    a.ld_hl_nn(0x8000)
    a.ld_b_n(16)
    a.xor_a()
    a.label("rtc_t0")
    a.ld_hli_a()
    a.dec_b()
    a.jr_nz("rtc_t0")

    a.ld_b_n(8)
    a.label("rtc_t1")
    a.xor_a()
    a.ld_hli_a()
    a.ld_a_n(0xFF)
    a.ld_hli_a()
    a.dec_b()
    a.jr_nz("rtc_t1")

    a.ld_hl_nn(0x9800)
    a.ld_b_n(0)
    a.label("rtc_row")
    a.ld_c_n(0)
    a.label("rtc_col")
    a.ld_a_b()
    a.emit(0x81)  # ADD A, C
    a.and_n(0x01)
    a.ld_hli_a()
    a.inc_c()
    a.ld_a_c()
    a.cp_n(32)
    a.jr_nz("rtc_col")
    a.inc_b()
    a.ld_a_b()
    a.cp_n(32)
    a.jr_nz("rtc_row")

    a.ld_a_n(0xE4)
    a.ldh_n_a(0x47)
    a.ld_a_n(0x91)
    a.ldh_n_a(0x40)
    a.ld_a_n(0x01)
    a.ldh_n_a(0xFF)
    a.xor_a()
    a.ldh_n_a(0x0F)
    a.ei()

    a.label("rtc_loop")
    a.halt()
    a.nop()
    a.jp("rtc_loop")

    code = a.link()
    rom[0x0150 : 0x0150 + len(code)] = code
    return finalize_rom(
        rom,
        title="RECOMP MBC3RTC",
        cgb_flag=0x00,
        cart_type=0x10,  # MBC3 + TIMER + RAM + BATTERY
        rom_size_code=0x01,  # 64 KiB
        ram_size_code=0x02,  # 8 KiB
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate synthetic legal GB/GBC test ROMs.")
    parser.add_argument(
        "-o",
        "--output-dir",
        type=Path,
        required=True,
        help="Output directory for generated test ROM files",
    )
    args = parser.parse_args()
    args.output_dir.mkdir(parents=True, exist_ok=True)

    outputs = {
        "smoke_dmg.gb": build_smoke_dmg(),
        "smoke_gbc.gbc": build_smoke_gbc(),
        "smoke_mbc3_rtc.gb": build_smoke_mbc3_rtc(),
    }
    for name, data in outputs.items():
        path = args.output_dir / name
        path.write_bytes(data)
        print(f"Generated {path} ({len(data)} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
