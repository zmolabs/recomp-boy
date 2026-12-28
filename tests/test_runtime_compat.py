"""Run synthetic CPU edge cases through libtcc and the interpreter."""

import json
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
runner, lib = sys.argv[1:]


def check(name, program, expected, segments=()):
    rom = bytearray(65536)
    rom[0x100:0x103] = bytes.fromhex("c3 50 01")
    rom[0x147:0x14a] = bytes([0x19, 1, 0])  # MBC5
    # Send A through serial, then wait with the LCD running.
    for address, code in [(0x150, program), (0x200, "e0 01 3e 81 e0 02 18 fe"), *segments]:
        data = bytes.fromhex(code)
        rom[address:address + len(data)] = data
    rom[0x14d] = (-sum(rom[0x134:0x14d]) - 25) & 255
    with tempfile.TemporaryDirectory() as work:
        path = Path(work) / (name + ".gb")
        path.write_bytes(rom)
        output = subprocess.check_output([
            runner, "--rom", path, "--work-dir", work, "--frames", "2", "--differential",
            "--libgbrt-dir", lib, "--shim-inc", ROOT / "core/compiler/shim_include",
            "--rt-inc", ROOT / "third_party/gb-recompiled/runtime/include",
            "--abi-inc", ROOT / "core/include"], text=True, timeout=15)
        result = json.loads(output.splitlines()[-1])
        if result["serial"] != expected or not result["differential_serial_match"]:
            raise AssertionError((name, result))


# CALL at 3FFE takes its high byte from the currently selected bank (2).
check("split_call", "3e 02 ea 00 20 c3 fe 3f", "B",
      [(0x3ffe, "cd 00 03"), (0x8000, "04"), (0x300, "3e 41 c3 00 02"),
       (0x400, "3e 42 c3 00 02")])
# Pending interrupt with IME off suppresses the fetch increment after HALT.
# LD A,n reads its own opcode (3E), then NOP executes.
check("halt_bug", "f3 3e 01 ea ff ff e0 0f 76 3e 00 c3 00 02", ">")


# Poll A until pressed, send 'A', then wait for release before polling again.
# The second press comes from the repeated input period.
with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    rom = bytearray(32768)
    rom[0x100:0x103] = bytes.fromhex("c3 50 01")
    program = bytes.fromhex(
        "3e 10 e0 00 f0 00 e6 01 20 fa "
        "3e 41 e0 01 3e 81 e0 02 f0 00 e6 01 28 fa 18 ea")
    rom[0x150:0x150 + len(program)] = program
    rom[0x14d] = (-sum(rom[0x134:0x14d]) - 25) & 255
    (work / "input.gb").write_bytes(rom)
    manifest = work / "suite.json"
    manifest.write_text(json.dumps(dict(period=60, profiles={"tap": [[5, 16, 3]]},
                                        games={"*": "tap"})))
    out = work / "report"
    subprocess.run([sys.executable, ROOT / "tools/device_rom_sweep.py", work,
                    "--gameplay", manifest, "--frames", "120", "--capture-every", "60",
                    "--host", Path(runner).parents[1], "--out", out], check=True, timeout=20)
    row = json.loads((out / "results.jsonl").read_text())
    if row["runner"]["serial"] != "AA" or len(row["frame_samples"]) != 4:
        raise AssertionError(row)
    for frame in (60, 120):
        generated, interp = [(out / "00001" / f"{mode}-{frame:06}.ppm").read_bytes()
                             for mode in ("generated", "interp")]
        if generated != interp or not generated.startswith(b"P6\n160 144\n255\n"):
            raise AssertionError(frame)
