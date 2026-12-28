#!/usr/bin/env python3
"""Inspect a local ARM64 release APK against this checkout, without uploading it."""

import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def expected_assets():
    files = {}
    for folder, prefix in (("LICENSES", "licenses"), ("shaders", "shaders"),
                           ("core/compiler/shim_include", "compiler_headers/shim")):
        base = ROOT / folder
        for path in base.rglob("*"):
            if path.is_file():
                files[f"assets/{prefix}/{path.relative_to(base).as_posix()}"] = path
    for name in ("LICENSE", "BRANDING.md", "THIRD_PARTY_NOTICES.md"):
        files["assets/licenses/" + name] = ROOT / name
    files["assets/compiler_headers/abi/recomp_cart_abi.h"] = ROOT / "core/include/recomp_cart_abi.h"
    for name in ("gbrt.h", "gbrt_host_configuration.h"):
        files["assets/compiler_headers/runtime/" + name] = ROOT / "third_party/gb-recompiled/runtime/include" / name
    return files


def excluded_palette_tables():
    """Derive signatures from the pinned submodule without embedding the tables."""
    source = (ROOT / "third_party/gb-recompiled/runtime/src/ppu.c").read_text()
    for name, count, width in (
        ("compat_title_checksums", 94, 1),
        ("compat_palette_per_checksum", 94, 1),
        ("compat_palette_combo_offsets", 165, 1),
        ("compat_palette_words", 128, 2),
    ):
        match = re.search(rf"\b{name}\[\] = \{{([^}}]+)\}}", source)
        require(match, f"Review upstream palette definition: {name}")
        values = [int(v.strip(), 0) for v in match[1].split(",") if v.strip()]
        require(len(values) == count, f"Review upstream palette size: {name}")
        yield name, b"".join(v.to_bytes(width, "little") for v in values)
    letters = re.search(r'compat_dup_fourth_letters\[\] = "([^"]+)"', source)
    require(letters, "Review upstream palette disambiguation string")
    yield "compat_dup_fourth_letters", letters[1].encode("ascii")


def inspect(apk):
    expected = expected_assets()
    excluded = list(excluded_palette_tables())
    profiles = {"assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm"}
    names = {"libgbrt.so", "librecomp_shell.so", "liblibrashader.so", "libtcc.so", "libc++_shared.so"}
    header = (ROOT / "core/compiler/recomp_header_checks.h").read_text()
    mark = bytes.fromhex(re.search(r'"([0-9a-f]{64})"', header).group(1))
    with ZipFile(apk) as z:
        paths = set(z.namelist())
        require(len(paths) == len(z.namelist()), "Duplicate APK member")
        actual = {p for p in paths if p.startswith("assets/")} - profiles
        require(actual == set(expected), f"Asset mismatch {sorted(actual ^ set(expected))}")
        for name, source in expected.items():
            require(z.read(name) == source.read_bytes(), f"Asset changed: {name}")
        libs = {p for p in paths if p.endswith(".so")}
        require(libs == {"lib/arm64-v8a/" + n for n in names}, f"Check native libraries: {sorted(libs)}")
        for name in paths:
            require(not name.lower().endswith((".gb", ".gbc", ".rcb", ".cht", ".keystore", ".jks")),
                    f"Private input in APK: {name}")
            data = z.read(name)
            for table, pattern in excluded:
                require(pattern not in data, f"Excluded palette data {table} in {name}")
            require(not any(s in data for s in (b"/home/", b"/Users/", b"\\Users\\")),
                    f"Possible local build path in {name}")
            if name in libs:
                # Test every possible offset without storing the original field here.
                for offset in range(len(data) - 47):
                    if hashlib.sha256(data[offset:offset + 48]).digest() == mark:
                        raise SystemExit(f"Embedded validation table in {name}")
    print(f"{len(expected)} source assets match, {len(libs)} ARM64 libraries checked")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--build-tools", type=Path, default=Path(os.getenv("ANDROID_HOME", "")) / "build-tools/35.0.0")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--rehearsal", action="store_true", help="Skip signer identity check for a local build")
    mode.add_argument("--signer-sha256", help="Expected signing certificate SHA-256 from the release owner")
    args = parser.parse_args()
    apk, tools = args.apk, args.build_tools
    info = subprocess.check_output([tools / "aapt", "dump", "badging", apk], text=True)
    require("package: name='com.recompboy'" in info and "application-debuggable" not in info,
            "Unexpected package or debuggable APK")
    print(info.splitlines()[0])
    subprocess.run([tools / "zipalign", "-c", "-P", "16", "4", apk], check=True)
    if args.rehearsal:
        print("Local rehearsal only. Signing identity unchecked.")
    else:
        result = subprocess.check_output([tools / "apksigner", "verify", "--print-certs", apk], text=True)
        digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", result, re.M)
        require(digests == [args.signer_sha256.lower().replace(":", "")], "Unexpected APK signing certificate")
    inspect(apk)
    print(hashlib.sha256(apk.read_bytes()).hexdigest(), apk.name)


if __name__ == "__main__":
    main()
