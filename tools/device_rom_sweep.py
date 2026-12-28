#!/usr/bin/env python3
"""Compile, play and unload GB/GBC ROMs on Android or a native host."""

import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile
import zlib

ROOT = Path(__file__).resolve().parents[1]
STAGES = ("prepare", "build", "load", "run", "close")
ROMS = (".gb", ".gbc")
MAX_BYTES = 16 * 1024 * 1024
EM_AARCH64 = 183
ANDROID_BUILD_FILES = (
    ("runner_sha256", "recomp_rom_runner"),
    ("libgbrt_sha256", "core/libgbrt.so"),
    ("libtcc_sha256", "core/tinycc/libtcc.so"),
)


def discover(folder):
    paths = (p for p in folder.rglob("*") if p.is_file() and not p.is_symlink()
             and p.suffix.lower() in (*ROMS, ".zip"))
    return sorted(paths, key=lambda p: p.relative_to(folder).as_posix())


def read_rom(path):
    if path.suffix.lower() == ".zip":
        with zipfile.ZipFile(path) as archive:
            members = [m for m in archive.infolist() if not m.is_dir()
                       and m.filename.lower().endswith(ROMS)]
            if len(members) != 1:
                raise ValueError(f"expected one GB/GBC ROM in ZIP, found {len(members)}")
            with archive.open(members[0]) as f:
                data = f.read(MAX_BYTES + 1)
    else:
        with path.open("rb") as f:
            data = f.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise ValueError("ROM exceeds 16 MiB")
    return data


def _file_sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _parse_cmake_cache(cache_path):
    entries = {}
    for line in cache_path.read_text(errors="replace").splitlines():
        line = line.strip()
        if not line or line.startswith(("#", "//")):
            continue
        if "=" not in line:
            continue
        key_type, value = line.split("=", 1)
        key = key_type.split(":", 1)[0]
        entries[key] = value
    return entries


def _validate_elf64_aarch64(path, label):
    with path.open("rb") as f:
        header = f.read(20)
    if len(header) < 20 or header[:4] != b"\x7fELF":
        raise ValueError(f"{label} is not a valid ELF file: {path}")
    ei_class, ei_data = header[4], header[5]
    if ei_class != 2 or ei_data != 1:
        raise ValueError(
            f"{label} must be 64-bit little-endian ELF (got class={ei_class}, data={ei_data}): {path}"
        )
    e_machine = struct.unpack_from("<H", header, 18)[0]
    if e_machine != EM_AARCH64:
        raise ValueError(
            f"{label} must target AArch64 (e_machine={EM_AARCH64}, got {e_machine}): {path}"
        )


def validate_android_build(build_dir):
    raw = Path(build_dir)
    if raw.is_symlink() and not raw.exists():
        raise ValueError(f"broken symlink for Android build directory: {raw}")
    resolved = raw.resolve(strict=False)
    if not resolved.exists() or not resolved.is_dir():
        raise ValueError(f"Android build directory does not exist or is not a directory: {raw}")

    required = [rel for _, rel in ANDROID_BUILD_FILES] + ["CMakeCache.txt"]
    for rel in required:
        path = resolved / rel
        if path.is_symlink() and not path.exists():
            raise ValueError(f"broken symlink in Android build directory: {rel}")
        if not path.is_file():
            raise ValueError(f"missing required file in Android build directory: {rel}")

    cache = _parse_cmake_cache(resolved / "CMakeCache.txt")
    build_type = cache.get("CMAKE_BUILD_TYPE", "").strip()
    if not build_type:
        raise ValueError("missing or empty CMAKE_BUILD_TYPE in CMakeCache.txt")
    if "ANDROID_ABI" in cache and cache["ANDROID_ABI"].strip() != "arm64-v8a":
        raise ValueError(
            f"expected ANDROID_ABI=arm64-v8a in CMakeCache.txt, got {cache['ANDROID_ABI']!r}"
        )
    if "CMAKE_SYSTEM_NAME" in cache and cache["CMAKE_SYSTEM_NAME"].strip() != "Android":
        raise ValueError(
            f"expected CMAKE_SYSTEM_NAME=Android in CMakeCache.txt, got {cache['CMAKE_SYSTEM_NAME']!r}"
        )
    if "CMAKE_CACHEFILE_DIR" in cache:
        cache_dir = Path(cache["CMAKE_CACHEFILE_DIR"].strip()).resolve(strict=False)
        if cache_dir != resolved:
            raise ValueError(
                f"stale or relocated CMakeCache.txt: CMAKE_CACHEFILE_DIR={cache['CMAKE_CACHEFILE_DIR']!r} "
                f"does not match {str(resolved)!r}"
            )

    info = {"build_dir": resolved, "build_type": build_type}
    for key, rel in ANDROID_BUILD_FILES:
        path = resolved / rel
        _validate_elf64_aarch64(path, rel)
        info[key] = _file_sha256(path)
    return info


def build_runner(sdk):
    ndk = Path(os.environ.get("ANDROID_NDK_HOME", sdk / "ndk/27.2.12479018"))
    build = ROOT / "build-device-sweep"
    subprocess.run([
        "cmake", "-G", "Ninja", "-S", ROOT / "android/app/src/main/cpp", "-B", build,
        f"-DCMAKE_TOOLCHAIN_FILE={ndk}/build/cmake/android.toolchain.cmake",
        "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-28",
        "-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release",
    ], check=True)
    subprocess.run(["cmake", "--build", build, "--target", "recomp_rom_runner"], check=True)
    return build


def evaluate(row, log, exit_code, frames):
    stages = row["stages"]
    stats = {}
    for line in log.splitlines():
        if line.startswith("RECOMP_DONE "):
            name = line.split(" ", 1)[1]
            if name in STAGES:
                stages[name] = "ok"
        elif line.startswith(("RECOMP_PROFILE ", "RECOMP_FRAME ", "RECOMP_SAMPLE ")):
            try:
                marker, payload = line.split(" ", 1)
                record = json.loads(payload)
            except json.JSONDecodeError:
                continue  # A timeout may truncate the last checkpoint.
            if marker == "RECOMP_SAMPLE":
                row.setdefault("frame_samples", []).append(record)
            elif marker == "RECOMP_FRAME":
                row["last_run_checkpoint"] = record
            else:
                row["last_compile_checkpoint"] = record
        elif line.startswith('{"compile_ok":'):
            try:
                stats = json.loads(line)
            except json.JSONDecodeError:
                continue
    row["runner"] = stats
    row["exit_code"] = exit_code
    row["undefined_instructions"] = log.count("[ERROR] Undefined instruction at")
    failed = next((s for s in STAGES if stages[s] != "ok"), None)
    if not failed and exit_code == 0 and stats.get("frames_run") != frames:
        failed = "run"
    if not failed and exit_code != 0:
        failed = "close"
    if failed:
        stages[failed] = "failed"
        row["error"] = (stats.get("compile_error") or stats.get("run_error")
                        or ("device timeout" if exit_code == 124 else
                            f"{failed} did not complete correctly (exit {exit_code})"))


def input_period(period):
    if type(period) is not int or not 0 < period < 2**31:
        raise ValueError("invalid input period")
    return period


def gameplay_cases(paths, manifest):
    default_period = input_period(manifest["period"])
    profiles = {}
    for name, profile in manifest["profiles"].items():
        period, events = default_period, profile
        if isinstance(profile, dict):
            period = input_period(profile["period"])
            events = profile["events"]
        if not isinstance(events, list) or not 1 <= len(events) <= 32:
            raise ValueError(f"{name} needs 1–32 input events")
        for event in events:
            if (not isinstance(event, list) or len(event) != 3 or
                    any(type(n) is not int for n in event)):
                raise ValueError(f"invalid input event in {name}")
            start, mask, duration = event
            if not (0 <= start < start + duration <= period and 0 < mask <= 255):
                raise ValueError(f"input outside period or invalid mask in {name}")
        profiles[name] = dict(profile=name, period=period, events=events)
    cases = {}
    games = manifest["games"]
    for path in paths:
        name = games.get(path.name, games.get("*"))
        if name is not None:
            cases[path] = profiles[name]
    return cases


def check_gameplay(row):
    if "error" in row:
        if row["stages"]["run"] == "failed" and row["exit_code"] == 124:
            row["warning"] = "possible hang"
        return
    samples = row.get("frame_samples", [])
    generated, interpreted = ([s for s in samples if s["interpreter"] == mode]
                              for mode in (False, True))
    expected = list(range(60, row["frames_requested"] + 1, 60))
    if any([s["frame"] for s in group] != expected for group in (generated, interpreted)):
        row["error"] = "incomplete differential samples"
        return
    stats = row["runner"]
    mismatches = [g["frame"] for g, i in zip(generated, interpreted)
                  if g["fb_sha256"] != i["fb_sha256"]]
    if not stats.get("differential_fb_match"):
        mismatches.append(row["frames_requested"])
    if mismatches:
        row["first_mismatch"] = mismatches[0]
        row["error"] = f"framebuffer mismatch at frame {mismatches[0]}"
    elif not stats.get("differential_serial_match"):
        row["error"] = "serial mismatch"

    # Equal samples can also mean a static menu or a repeating animation.
    longest = 0
    for index, sample in enumerate(generated):
        if not index or generated[index - 1]["fb_sha256"] != sample["fb_sha256"]:
            start = sample["frame"]
        longest = max(longest, sample["frame"] - start)
    row["longest_static_frames"] = longest
    if longest >= 600:
        row["warning"] = "possible frozen screen"


def run_one(adb, remote, path, local, log_path, args, script):
    row = {"rom": path.relative_to(args.folder).as_posix(), "log": log_path.name,
           "frames_requested": args.frames, "stages": dict.fromkeys(STAGES, "skipped")}
    try:
        data = read_rom(path)
        row["sha256"] = hashlib.sha256(data).hexdigest()
        local.write_bytes(data)
        flags = ["--sweep", "--frames", str(args.frames), "--backend", "tcc"]
        captures = log_path.with_suffix("")
        if script:
            row.update(script=script, capture_every=args.capture_every)
            flags.extend(["--apu", "--differential", "--input-period", str(script["period"])])
            for start, mask, duration in script["events"]:
                flags.extend(["--input", f"{start}:{mask:x}:{duration}"])
            if args.capture_every:
                captures.mkdir()
                flags.extend(["--capture-every", str(args.capture_every),
                              "work/shots" if adb else str(captures)])
        if adb:
            adb("shell", f"cd {remote} && rm -rf work && mkdir work")
            if script and args.capture_every:
                adb("shell", f"mkdir {remote}/work/shots")
            adb("push", local, f"{remote}/input.gb")
            command = (
                f"cd {remote} && LD_LIBRARY_PATH={remote} timeout -k 3 {args.timeout} "
                "./recomp_rom_runner --rom input.gb --shim-inc shim "
                f"--rt-inc runtime --abi-inc abi --libgbrt-dir {remote} --work-dir work "
                + " ".join(flags)
            )
        else:
            command = [args.host / "bin/recomp_rom_runner", "--rom", local,
                       "--shim-inc", ROOT / "core/compiler/shim_include",
                       "--rt-inc", ROOT / "third_party/gb-recompiled/runtime/include",
                       "--abi-inc", ROOT / "core/include", "--libgbrt-dir", args.host / "lib",
                       "--work-dir", local.parent, *flags]
        row["stages"]["prepare"] = "ok"
        with log_path.open("wb") as output:
            try:
                if adb:
                    result = adb("shell", command, timeout=args.timeout + 15,
                                 check=False, stdout=output)
                else:
                    result = subprocess.run(command, timeout=args.timeout, stdout=output,
                                            stderr=subprocess.STDOUT)
                code = result.returncode
            except subprocess.TimeoutExpired:
                code = 124
        evaluate(row, log_path.read_text(errors="replace"), code, args.frames)
        if script:
            check_gameplay(row)
            if adb and args.capture_every and args.frames >= args.capture_every:
                adb("pull", f"{remote}/work/shots/.", captures)
            if args.capture_every and "error" not in row:
                for frame in range(args.capture_every, args.frames + 1, args.capture_every):
                    for mode in ("generated", "interp"):
                        shot = captures / f"{mode}-{frame:06}.ppm"
                        if not shot.is_file():
                            row["error"] = f"missing screenshot {shot.name}"
                            return row
    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile, zlib.error, subprocess.SubprocessError) as exc:
        if "runner" in row:
            row.setdefault("error", f"screenshot retrieval failed: {exc}")
            return row
        stage = "prepare" if row["stages"]["prepare"] != "ok" else "build"
        row["stages"][stage] = "failed"
        row["error"] = str(exc)
        if isinstance(exc, subprocess.CalledProcessError) and exc.stdout:
            row["error"] += " " + exc.stdout.decode(errors="replace").strip()
        log_path.write_text(row["error"] + "\n")
    return row


@contextmanager
def target(args):
    if args.host and getattr(args, "android_build", None):
        raise ValueError("--host cannot be combined with --android-build")
    if args.host:
        build_info = {}
        cache_path = args.host / "CMakeCache.txt"
        if cache_path.is_file():
            build_type = _parse_cmake_cache(cache_path).get("CMAKE_BUILD_TYPE", "").strip()
            if build_type:
                build_info["build_type"] = build_type
        yield None, None, "host", None, build_info
        return
    frozen_info = None
    if getattr(args, "android_build", None):
        frozen_info = validate_android_build(args.android_build)
    sdk = Path(os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT") or Path.home() / "Android/Sdk")
    command = [shutil.which("adb") or sdk / "platform-tools/adb"]
    if args.serial:
        command.extend(["-s", args.serial])

    def adb(*params, timeout=60, check=True, stdout=subprocess.PIPE):
        return subprocess.run([*command, *params], check=check, timeout=timeout,
                              stdout=stdout, stderr=subprocess.STDOUT)

    serial = adb("get-serialno").stdout.decode().strip()
    command[:] = [command[0], "-s", serial]
    model = adb("shell", "getprop ro.product.vendor.model").stdout.decode().strip()
    if b"arm64-v8a" not in adb("shell", "getprop ro.product.cpu.abilist").stdout:
        raise RuntimeError("device needs arm64-v8a support")
    if frozen_info is not None:
        build = frozen_info["build_dir"]
        build_info = {k: v for k, v in frozen_info.items() if k != "build_dir"}
    else:
        build = build_runner(sdk)
        validated = validate_android_build(build)
        build_info = {k: v for k, v in validated.items() if k != "build_dir"}
    remote = adb("shell", "mktemp -d /data/local/tmp/recomp.XXXXXX").stdout.decode().strip()
    if not re.fullmatch(r"/data/local/tmp/recomp\.[a-zA-Z0-9]{6}", remote):
        raise RuntimeError(f"unexpected device directory: {remote!r}")
    try:
        adb("push", build / "recomp_rom_runner", build / "core/libgbrt.so",
            build / "core/tinycc/libtcc.so", remote + "/")
        for src, dest in [("core/include", "abi"), ("core/compiler/shim_include", "shim"),
                          ("third_party/gb-recompiled/runtime/include", "runtime")]:
            adb("push", ROOT / src, f"{remote}/{dest}")
        yield adb, remote, model, serial, build_info
    finally:
        try:
            adb("shell", f"rm -rf {remote}")
        except subprocess.SubprocessError:
            print(f"Device cleanup failed, check {remote}", file=sys.stderr)
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--frames", type=int, default=None)
    parser.add_argument("--timeout", type=int, default=180, help="seconds per device run")
    parser.add_argument("--out", type=Path, help="new report directory")
    parser.add_argument("--host", type=Path, help="use a native CMake build directory")
    parser.add_argument("--android-build", type=Path, help="use a frozen arm64-v8a Android CMake build directory")
    parser.add_argument("--gameplay", type=Path, help="scripted differential suite JSON")
    parser.add_argument("--capture-every", type=int, default=600)
    args = parser.parse_args()
    if args.frames is None:
        args.frames = 3600 if args.gameplay else 600
    if args.capture_every < 0 or args.capture_every % 60:
        parser.error("capture interval must be zero or a positive multiple of 60")
    if args.host and args.android_build:
        parser.error("--host cannot be combined with --android-build")
    if args.host and args.serial is not None:
        parser.error("--host cannot be combined with --serial")
    if not args.host and args.serial is None:
        args.serial = os.getenv("ANDROID_SERIAL")
    if args.host:
        args.host = args.host.resolve()
        if not (args.host / "bin/recomp_rom_runner").is_file():
            parser.error("build recomp_rom_runner in the host directory first")
    if args.android_build:
        try:
            validated = validate_android_build(args.android_build)
        except ValueError as exc:
            parser.error(str(exc))
        args.android_build = validated["build_dir"]
    if not args.folder.is_dir() or not (0 < args.frames < 2**31) or args.timeout <= 0:
        parser.error("provide a directory and positive frame count and timeout")
    paths = discover(args.folder)
    if not paths:
        parser.error("no .gb, .gbc or .zip files found")
    cases = {}
    if args.gameplay:
        try:
            cases = gameplay_cases(paths, json.loads(args.gameplay.read_text()))
        except (AttributeError, KeyError, TypeError, ValueError) as exc:
            parser.error(f"invalid gameplay manifest: {exc}")
        paths = list(cases)
        if not paths:
            parser.error("no games in the folder matched the gameplay manifest")
    if args.out:
        out = args.out
        out.mkdir(parents=True, exist_ok=False)
    else:
        reports = ROOT / ".cache/device-sweeps"
        reports.mkdir(parents=True, exist_ok=True)
        out = Path(tempfile.mkdtemp(dir=reports))
    failures = warnings = 0
    with target(args) as (adb, remote, model, serial, build_info):
        target_name = f"{model} ({serial})" if serial else model
        print(f"{target_name} | {len(paths)} files | {out.resolve()}", flush=True)
        with (out / "results.jsonl").open("w") as report:
            for i, path in enumerate(paths, 1):
                with tempfile.TemporaryDirectory() as tmp:
                    row = run_one(adb, remote, path, Path(tmp) / "input.gb",
                                  out / f"{i:05}.log", args, cases.get(path))
                row.update(device=model, serial=serial, timeout_seconds=args.timeout)
                row.update(build_info)
                print(json.dumps(row), file=report, flush=True)
                warnings += int("warning" in row)
                failures += int("error" in row)
                status = " ".join(f"{k}={v}" for k, v in row["stages"].items())
                print(f"[{i}/{len(paths)}] {row['rom']} {status}", row.get("error", ""), row.get("warning", ""), flush=True)
    print(f"{len(paths) - failures} passed, {failures} failed, {warnings} warnings. Report: {out / 'results.jsonl'}")
    return int(failures > 0)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        print(error, file=sys.stderr)
        if isinstance(error, subprocess.CalledProcessError) and error.stdout:
            print(error.stdout.decode(errors="replace"), file=sys.stderr)
        sys.exit(2)
