#!/usr/bin/env python3
"""Build Dusk Relay, an original, logo-free color demo for Recomp Boy (MIT)."""

import argparse
from pathlib import Path
from zipfile import ZipFile, ZipInfo

from gen_smoke_roms import Sm83Asm, emit_wait_vblank, finalize_rom

# Five pixels per row, most significant pixel on the left.
GLYPHS = {
    " ": (0,) * 7,
    "A": (14, 17, 17, 31, 17, 17, 17),
    "D": (30, 17, 17, 17, 17, 17, 30),
    "E": (31, 16, 16, 30, 16, 16, 31),
    "K": (17, 18, 20, 24, 20, 18, 17),
    "L": (16, 16, 16, 16, 16, 16, 31),
    "N": (17, 25, 25, 21, 19, 19, 17),
    "R": (30, 17, 17, 30, 20, 18, 17),
    "S": (15, 16, 16, 14, 1, 1, 30),
    "T": (31, 4, 4, 4, 4, 4, 4),
    "U": (17, 17, 17, 17, 17, 17, 14),
    "Y": (17, 17, 10, 4, 4, 4, 4),
    "-": (0, 0, 0, 14, 0, 0, 0),
}
# One 16x8 glider and one 8x8 beacon. Zero is transparent.
GLIDER = (
    "0001110000000000",
    "0001221100000000",
    "0100122211111000",
    "0111122233332100",
    "3222233333333311",
    "0111112222221100",
    "0000122211110000",
    "0001111000000000",
)
BEACON = ("00011000", "00133100", "01133110", "12333321", "12333321", "01133110", "00133100", "00011000")
SKY = [
    ("201b43", "534485", "ee6490", "ffefa5"),  # night
    ("534485", "9558a1", "ff91a0", "ffefa5"),  # twilight
    ("9558a1", "f0748d", "ffac79", "ffefa5"),  # sunset
    ("f0748d", "ffac79", "9558a1", "ffefa5"),  # horizon
    ("9558a1", "534485", "34295b", "ffac79"),  # ridge
    ("534485", "34295b", "201b43", "ffac79"),  # skyline
    ("201b43", "34295b", "ee6490", "ffefa5"),  # rooftops
]
OBJECTS = [("000000", "201b43", "ff3769", "fffeef"), ("000000", "201b43", "ffb431", "fffe71")]


def palette_bytes(palettes):
    data = bytearray()
    for palette in palettes:
        for color in palette:
            r, g, b = bytes.fromhex(color)
            data += ((r >> 3) | (g >> 3) << 5 | (b >> 3) << 10).to_bytes(2, "little")
    return data


def tile(rows):
    data = bytearray()
    for row in rows:
        for plane in range(2):
            data.append(sum(((int(p) >> plane) & 1) << (7 - i) for i, p in enumerate(row)))
    return bytes(data)


def landscape():
    pixels = [[0] * 160 for _ in range(144)]
    bands = [0, 0, 0, 0, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 6]
    for y, row in enumerate(pixels):
        for x in range(160):
            if y in (29, 30, 54, 55, 70, 71) and (x + y) % 2 == 0:
                row[x] = 1
            if 31 <= y < 88 and (x - 112) ** 2 + (y - 60) ** 2 < 26**2:
                row[x] = 3 if y not in (65, 72, 73, 81, 82) else 1
            if y >= 72 and y >= 70 + abs((x + 8) % 52 - 26) + (x // 60) * 6:
                row[x] = 2 if y < 88 else 1
            if y >= 88 and y >= 87 + abs((x + 30) % 66 - 33) // 2:
                row[x] = 2
            if y >= 104:
                roof = 104 + (x // 10 * 7 % 5) * 4
                if y >= roof:
                    row[x] = 2 if y < 120 else 0
                    if x % 10 in (2, 3, 6, 7) and y % 5 in (2, 3) and (x // 4 + y // 5) % 3:
                        row[x] = 3 if y < 120 or x % 10 < 5 else 2
            if y >= 130 + ((x // 16) % 3) * 4:
                row[x] = 1 if y < 142 else 0
    for x, y in [(7, 21), (18, 38), (45, 23), (55, 45), (85, 36), (126, 19), (146, 41)]:
        pixels[y][x - 1 : x + 2] = [3] * 3
        pixels[y - 1][x] = pixels[y + 1][x] = 3
    for x, y, length in [(0, 47, 30), (15, 49, 25), (72, 60, 32), (85, 58, 14), (138, 51, 22)]:
        pixels[y][x : x + length] = [2] * length
    return pixels, bands


def graphics():
    pixels, bands = landscape()
    tiles = [tile([row[i : i + 8] for row in GLIDER]) for i in (0, 8)] + [tile(BEACON)]

    def index(data):
        if data not in tiles:
            tiles.append(data)
        return tiles.index(data)

    def text(s):
        return bytes(
            index(
                tile(
                    [
                        [0] + [3 if bits & (16 >> i) else 0 for i in range(5)] + [0, 0]
                        for bits in (*GLYPHS[c], 0)
                    ]
                )
            )
            for c in s
        )

    grid, attrs = bytearray(32 * 18), bytearray(32 * 18)
    for y, palette in enumerate(bands):
        for x in range(20):
            grid[y * 32 + x] = index(tile([r[x * 8 : x * 8 + 8] for r in pixels[y * 8 : y * 8 + 8]]))
            attrs[y * 32 + x] = palette
    grid[33:43] = text("DUSK RELAY")
    grid[46:51] = text("-----")
    finish = text(" LANDED   A RETRY   ")
    star = index(tile(BEACON))
    if len(tiles) > 256:
        raise ValueError("Scene exceeds one tile bank")
    return b"".join(tiles), grid, attrs, finish, star


def build():
    tiles, grid, attrs, finish, star = graphics()
    a = Sm83Asm()
    blocks = {}

    def write(addr, value):
        a.ld_a_n(value)
        a.ld_nn_a(addr)

    def transfer(label, data, addr, port=False):
        blocks[label] = data
        a.ld_hl_label(label)
        a.ld_bc_nn(len(data))
        if not port:
            a.ld_de_nn(addr)
        a.label("copy_" + label)
        a.ld_a_hli()
        if port:
            a.ldh_n_a(addr)
        else:
            a.emit(0x12)  # LD (DE),A
            a.inc_de()
        a.dec_bc()
        a.ld_a_b()
        a.or_c()
        a.jr_nz("copy_" + label)

    a.label("start")
    a.di()
    a.ld_sp_nn(0xFFFE)
    emit_wait_vblank(a, "boot")
    write(0xFF40, 0)
    write(0xFF42, 0)
    write(0xFF43, 0)
    write(0xFF4F, 1)
    transfer("attributes", attrs, 0x9800)
    write(0xFF4F, 0)
    transfer("tiles", tiles, 0x8000)
    write(0xFF68, 0x80)
    transfer("sky", palette_bytes(SKY), 0x69, True)
    write(0xFF6A, 0x80)
    transfer("objects", palette_bytes(OBJECTS), 0x6B, True)
    transfer("scenery", grid, 0x9800)
    # Sprite positions include the hardware offsets (+8, +16).
    oam = bytes([80, 32, 0, 0, 80, 40, 1, 0, 80, 160, 2, 1]).ljust(160, b"\0")
    transfer("sprites", oam, 0xFE00)
    score, player, beacon_y, beacon_x = 0xC000, 0xC001, 0xC002, 0xC003
    write(score, 0)
    write(player, 80)
    write(beacon_y, 80)
    write(beacon_x, 160)
    write(0xFF40, 0x93)  # LCD, unsigned BG tiles and 8x8 sprites
    write(0xFFFF, 1)
    write(0xFF0F, 0)
    a.ei()

    def read_keys(group):
        write(0xFF00, group)
        for _ in range(3):
            a.ldh_a_n(0)
        a.cpl()

    a.label("frame")
    a.halt()
    a.nop()
    read_keys(0x20)
    a.ld_b_a()
    a.ld_a_nn(player)
    a.emit(0xCB, 0x50)  # BIT 2,B (up)
    a.jr_z("down")
    a.cp_n(38)
    a.jr_c("draw")
    a.dec_a()
    a.dec_a()
    a.jr("draw")
    a.label("down")
    a.emit(0xCB, 0x58)  # BIT 3,B (down)
    a.jr_z("draw")
    a.cp_n(138)
    a.jr_z("draw")
    a.inc_a()
    a.inc_a()
    a.label("draw")
    for addr in (player, 0xFE00, 0xFE04):
        a.ld_nn_a(addr)
    a.ld_b_a()
    a.ld_a_nn(beacon_x)
    a.dec_a()
    a.ld_nn_a(beacon_x)
    a.ld_nn_a(0xFE09)
    a.cp_n(36)
    a.jr_nz("miss")
    # B still holds the player altitude. Missed beacons repeat at the same height.
    a.ld_a_nn(beacon_y)
    a.emit(0x90, 0xC6, 7)  # Y difference + 7, unsigned in [0,14] on contact
    a.cp_n(15)
    a.jr_c("catch")
    a.jp("frame")
    a.label("miss")
    a.cp_n(0)
    a.jr_z("spawn")
    a.jp("frame")
    a.label("catch")
    a.ld_a_nn(score)
    a.ld_c_a()
    a.ld_b_n(0)
    a.ld_hl_nn(0x982E)
    a.emit(0x09)  # ADD HL,BC
    a.ld_a_n(star)
    a.ld_hl_a()
    a.ld_a_nn(score)
    a.inc_a()
    a.ld_nn_a(score)
    a.cp_n(5)
    a.jr_z("land")
    a.label("spawn")
    write(beacon_x, 160)
    write(0xFE09, 160)
    a.ld_a_nn(score)
    a.ld_c_a()
    a.ld_b_n(0)
    a.ld_hl_label("route")
    a.emit(0x09)
    a.ld_a_hl()
    a.ld_nn_a(beacon_y)
    a.ld_nn_a(0xFE08)
    a.jp("frame")
    a.label("land")
    write(0xFE09, 0)
    transfer("finish", finish, 0x9820)
    a.label("retry")
    a.halt()
    a.nop()
    read_keys(0x10)
    a.and_n(1)
    a.jr_z("retry")
    a.jp("start")
    blocks["route"] = bytes([80, 48, 112, 64, 96])
    for name, data in blocks.items():
        a.label(name)
        a.emit(*data)
    code = a.link()
    rom = bytearray(32768)
    rom[a.origin : a.origin + len(code)] = code
    return finalize_rom(rom, "DUSK RELAY", 0xC0, 0, 0, 0)


def release_zip(path, rom):
    """The Android importer opens the first cartridge in a ZIP directly."""
    repo = Path(__file__).resolve().parents[1]
    with ZipFile(path, "w") as archive:
        # Fixed metadata and stored entries make the release asset reproducible.
        for name, data in (
            ("Dusk Relay.gbc", rom),
            ("Dusk Relay.png", (repo / "branding/dusk-relay.png").read_bytes()),
            ("LICENSE", (repo / "LICENSE").read_bytes()),
            ("BRANDING.md", (repo / "BRANDING.md").read_bytes()),
            (
                "Play.txt",
                (
                    b"Dusk Relay by zmolabs\n\nIn Recomp Boy choose Library > Compile ROM and select this ZIP.\n"
                    b"Use Up and Down to catch five beacons. Press A after landing to restart.\n"
                    b"Optional: extract the PNG and select Choose artwork while compiling.\n"
                ),
            ),
        ):
            archive.writestr(ZipInfo(name), data)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "output", type=Path, help="Raw .gbc file or importable .zip with artwork and notices"
    )
    path = parser.parse_args().output
    if path.suffix.lower() not in (".gbc", ".zip"):
        parser.error("Use a .gbc or .zip output path")
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.suffix.lower() == ".zip":
        release_zip(path, build())
    else:
        path.write_bytes(build())
