"""Fly the original demo, land and restart on both execution paths."""

import json
import subprocess
import sys
import tempfile
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
runner, lib = sys.argv[1:]
with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    package = work / "Dusk-Relay.zip"
    rom = work / "Dusk Relay.gbc"
    generator = [sys.executable, ROOT / "tools/gen_dusk_relay.py"]
    for path in (rom, package):
        subprocess.run([*generator, path], check=True)
    data = rom.read_bytes()
    assert len(data) == 32768 and data[0x104:0x134] == bytes(48)
    assert (sum(data[0x134:0x14E]) + 25) % 256 == 0
    assert (sum(data[:0x14E] + data[0x150:]) & 0xFFFF) == int.from_bytes(data[0x14E:0x150], "big")
    with ZipFile(package) as archive:
        assert archive.namelist() == [rom.name, "Dusk Relay.png", "LICENSE", "BRANDING.md", "Play.txt"]
        assert archive.read(rom.name) == data
        assert archive.read("Dusk Relay.png") == (ROOT / "branding/dusk-relay.png").read_bytes()
        for name in ("LICENSE", "BRANDING.md"):
            assert archive.read(name) == (ROOT / name).read_bytes()

    output = subprocess.check_output(
        [
            runner,
            "--rom",
            rom,
            "--work-dir",
            work,
            "--frames",
            "780",
            "--differential",
            "--libgbrt-dir",
            lib,
            "--shim-inc",
            ROOT / "core/compiler/shim_include",
            "--rt-inc",
            ROOT / "third_party/gb-recompiled/runtime/include",
            "--abi-inc",
            ROOT / "core/include",
            "--capture-every",
            "60",
            work,
            "--input",
            "165:04:16",
            "--input",
            "290:08:32",
            "--input",
            "428:04:24",
            "--input",
            "550:08:16",
            "--input",
            "702:10:4",
        ],
        text=True,
        stderr=subprocess.PIPE,
        timeout=45,
    )
    result = json.loads(output.splitlines()[-1])
    assert result["title"] == "DUSK RELAY" and result["differential_fb_match"]
    assert result["non_uniform_fb"] and result["frames_run"] == 780
    hud = {}
    for frame in range(60, 781, 60):
        generated = (work / f"generated-{frame:06}.ppm").read_bytes()
        assert generated == (work / f"interp-{frame:06}.ppm").read_bytes()
        pixels = generated.split(b"\n", 3)[3]
        hud[frame] = pixels[160 * 8 * 3 : 160 * 16 * 3]
    # Each pickup changes the score, then landing replaces the title until A.
    assert len({hud[f] for f in (60, 180, 300, 420, 540, 660)}) == 6
    assert hud[660][: 80 * 3] != hud[60][: 80 * 3]
    assert hud[780] == hud[60]
