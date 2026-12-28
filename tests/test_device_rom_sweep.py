"""Host checks for folder ordering, archive handling, frozen Android builds, and report comparison."""

import contextlib
import hashlib
import io
import json
import os
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
import compare_compiler
import device_rom_sweep
from device_rom_sweep import (
    STAGES,
    check_gameplay,
    discover,
    evaluate,
    gameplay_cases,
    read_rom,
    validate_android_build,
)


def make_elf64(e_machine=183, ei_class=2, ei_data=1):
    """Build a minimal 64-byte ELF header."""
    ident = bytes([0x7F, ord("E"), ord("L"), ord("F"), ei_class, ei_data, 1, 0]) + b"\x00" * 8
    return ident + struct.pack("<H", 3) + struct.pack("<H", e_machine) + b"\x00" * 44


def make_android_build(
    root: Path,
    *,
    build_type="Release",
    abi="arm64-v8a",
    system_name="Android",
    cachefile_dir=None,
    e_machine=183,
    runner_bytes=None,
    libgbrt_bytes=None,
    libtcc_bytes=None,
):
    root.mkdir(parents=True, exist_ok=True)
    (root / "core/tinycc").mkdir(parents=True, exist_ok=True)
    rb = make_elf64(e_machine=e_machine) + b"runner" if runner_bytes is None else runner_bytes
    gb = make_elf64(e_machine=e_machine) + b"gbrt" if libgbrt_bytes is None else libgbrt_bytes
    tb = make_elf64(e_machine=e_machine) + b"tcc" if libtcc_bytes is None else libtcc_bytes
    (root / "recomp_rom_runner").write_bytes(rb)
    (root / "core/libgbrt.so").write_bytes(gb)
    (root / "core/tinycc/libtcc.so").write_bytes(tb)
    cache_dir = str(root.resolve()) if cachefile_dir is None else str(cachefile_dir)
    lines = [
        f"CMAKE_BUILD_TYPE:STRING={build_type}",
        f"ANDROID_ABI:STRING={abi}",
        f"CMAKE_SYSTEM_NAME:STRING={system_name}",
        f"CMAKE_CACHEFILE_DIR:INTERNAL={cache_dir}",
    ]
    (root / "CMakeCache.txt").write_text("\n".join(lines) + "\n")
    return {
        "runner_sha256": hashlib.sha256(rb).hexdigest(),
        "libgbrt_sha256": hashlib.sha256(gb).hexdigest(),
        "libtcc_sha256": hashlib.sha256(tb).hexdigest(),
    }


def make_report_row(
    rom="game.gbc",
    sha256="a" * 64,
    *,
    device="RG Rotate",
    serial="ROTATE03730417",
    build_type="Release",
    runner_sha256="1" * 64,
    libgbrt_sha256="2" * 64,
    libtcc_sha256="3" * 64,
    frames=120,
    timeout_seconds=600,
    script=None,
    capture_every=600,
    compile_ms=1000.0,
    phase_analysis_ms=200.0,
    phase_ir_ms=100.0,
    phase_emit_ms=300.0,
    phase_compile_ms=250.0,
    phase_link_ms=150.0,
    compile_peak_rss_kib=100000,
    peak_rss_before_emit_kib=40000,
    peak_rss_before_codegen_kib=60000,
    peak_rss_before_compile_kib=75000,
    peak_rss_before_link_kib=85000,
    generated_c_bytes=50000,
    generated_header_bytes=5000,
    translation_units=4,
    module_bytes=200000,
    interpreter_fallbacks=0,
    fb_sha256="f" * 64,
    interp_fb_sha256="f" * 64,
    serial_out="",
    samples=None,
    stages=None,
    exit_code=0,
    error=None,
):
    if samples is None:
        modes = (False, True) if script is not None else (False,)
        samples = [
            {
                "frame": frame,
                "interpreter": mode,
                "fb_sha256": f"{frame:064x}",
                "unique_colors": 4,
            }
            for mode in modes
            for frame in range(60, frames + 1, 60)
        ]
    runner = {
        "compile_ok": True,
        "compile_ms": compile_ms,
        "phase_analysis_ms": phase_analysis_ms,
        "phase_ir_ms": phase_ir_ms,
        "phase_emit_ms": phase_emit_ms,
        "phase_compile_ms": phase_compile_ms,
        "phase_link_ms": phase_link_ms,
        "compile_peak_rss_kib": compile_peak_rss_kib,
        "peak_rss_before_emit_kib": peak_rss_before_emit_kib,
        "peak_rss_before_codegen_kib": peak_rss_before_codegen_kib,
        "peak_rss_before_compile_kib": peak_rss_before_compile_kib,
        "peak_rss_before_link_kib": peak_rss_before_link_kib,
        "generated_c_bytes": generated_c_bytes,
        "generated_header_bytes": generated_header_bytes,
        "translation_units": translation_units,
        "module_bytes": module_bytes,
        "interpreter_fallbacks": interpreter_fallbacks,
        "frames_run": frames,
        "fb_sha256": fb_sha256,
        "serial": serial_out,
    }
    if script is not None:
        runner.update(
            differential_tested=True,
            differential_fb_match=True,
            differential_serial_match=True,
            interp_fb_sha256=interp_fb_sha256,
        )
    row = {
        "rom": rom,
        "sha256": sha256,
        "device": device,
        "serial": serial,
        "build_type": build_type,
        "runner_sha256": runner_sha256,
        "libgbrt_sha256": libgbrt_sha256,
        "libtcc_sha256": libtcc_sha256,
        "frames_requested": frames,
        "timeout_seconds": timeout_seconds,
        "stages": dict.fromkeys(STAGES, "ok") if stages is None else stages,
        "runner": runner,
        "frame_samples": samples,
        "exit_code": exit_code,
    }
    if script is not None:
        row["script"] = script
        row["capture_every"] = capture_every
    if error is not None:
        row["error"] = error
    return row


def write_jsonl(path: Path, rows):
    path.write_text("\n".join(json.dumps(r) for r in rows) + "\n", encoding="utf-8")
    return path


class SweepTests(unittest.TestCase):
    def test_manifest(self):
        game = Path("a folder/title.zip")
        config = dict(period=60, profiles={"play": [[0, 128, 8], [7, 16, 4]]},
                      games={"title.zip": "play"})
        cases = gameplay_cases([game, Path("other.gb")], config)
        self.assertEqual(list(cases), [game])
        self.assertEqual(cases[game]["events"], config["profiles"]["play"])
        for bad in ([0, 256, 8], [-1, 1, 2], [59, 1, 2], [0, "1", 1]):
            config["profiles"]["play"] = [bad]
            with self.assertRaises(ValueError):
                gameplay_cases([game], config)

    def test_profile_period(self):
        short, long = Path("short.gb"), Path("long.gb")
        profile = dict(period=180, events=[[120, 1, 60]])
        config = dict(period=60, profiles={"intro": profile, "loop": [[0, 16, 8]]},
                      games={long.name: "intro", short.name: "loop"})
        cases = gameplay_cases([long, short], config)
        self.assertEqual(cases[long], dict(profile="intro", **profile))
        self.assertEqual(cases[short]["period"], 60)
        for invalid in (179, 0, True, "180", 2**31):
            profile["period"] = invalid
            with self.assertRaises(ValueError):
                gameplay_cases([long], config)

    def test_bundled_gameplay(self):
        manifest = Path(__file__).resolve().parents[1] / "tools/gameplay.example.json"
        config = json.loads(manifest.read_text())
        paths = [Path(name) for name in config["games"]]
        self.assertEqual(set(gameplay_cases(paths, config)), set(paths))

    def test_gameplay(self):
        samples = [dict(frame=f, interpreter=mode, fb_sha256="same")
                   for mode in (False, True) for f in range(60, 721, 60)]
        stats = dict(differential_fb_match=True, differential_serial_match=True)
        row = dict(frames_requested=720, frame_samples=samples, runner=stats)
        check_gameplay(row)
        self.assertNotIn("error", row)
        self.assertEqual(row["warning"], "possible frozen screen")
        self.assertEqual(row["longest_static_frames"], 660)
        # Transient divergence must fail even when final hashes agree.
        samples[13]["fb_sha256"] = "different"
        check_gameplay(row)
        self.assertEqual(row["first_mismatch"], 120)
        incomplete = dict(frames_requested=720, frame_samples=samples[:-1], runner=stats)
        check_gameplay(incomplete)
        self.assertIn("incomplete", incomplete["error"])

    def test_folder(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sub = root / "a folder"
            sub.mkdir()
            (root / "z.GBC").touch()
            (root / "save.sav").touch()
            archive = sub / "x.ZIP"
            with zipfile.ZipFile(archive, "w") as z:
                z.writestr("nested/cart.gb", b"cart")
                z.writestr("text", b"ignored")
            self.assertEqual(discover(root), [archive, root / "z.GBC"])
            self.assertEqual(read_rom(archive), b"cart")
            with zipfile.ZipFile(archive, "a") as z:
                z.writestr("other.gbc", b"other")
            with self.assertRaises(ValueError):
                read_rom(archive)

    def result(self, completed, code, stats=""):
        row = {"stages": dict.fromkeys(STAGES, "skipped")}
        row["stages"]["prepare"] = "ok"
        log = "".join(f"RECOMP_DONE {stage}\n" for stage in completed)
        evaluate(row, log + stats, code, 600)
        return row

    def test_partial_logs(self):
        for index, name in enumerate(STAGES[1:], 1):
            with self.subTest(stage=name):
                row = self.result(STAGES[1:index], 124)
                self.assertEqual(row["error"], "device timeout")
                self.assertEqual(list(row["stages"].values()),
                                 ["ok"] * index + ["failed"] + ["skipped"] * (4 - index))

    def test_compile_timeout(self):
        row = self.result([], 124, 'RECOMP_PROFILE {"phase":"ir"}\n'
                          'RECOMP_PROFILE {"phase":"compile","completed":16}\n'
                          'RECOMP_PROFILE {"phase":')
        self.assertEqual(row["last_compile_checkpoint"], {"phase": "compile", "completed": 16})
        self.assertEqual(row["stages"]["build"], "failed")

    def test_runtime_timeout(self):
        row = self.result(["build", "load"], 124,
                          'RECOMP_FRAME {"frames_run":60}\n'
                          'RECOMP_SAMPLE {"frame":60,"unique_colors":4}\n'
                          'RECOMP_SAMPLE {"frame":120,"unique_colors":1}\n'
                          'RECOMP_FRAME {"frames_run":137,"pc":1234}\n'
                          'RECOMP_FRAME {"frames_run":')
        check_gameplay(row)
        self.assertEqual(row["warning"], "possible hang")
        self.assertEqual(row["last_run_checkpoint"], {"frames_run": 137, "pc": 1234})
        self.assertEqual([s["unique_colors"] for s in row["frame_samples"]], [4, 1])
        self.assertEqual(row["stages"]["run"], "failed")
        self.assertEqual(row["error"], "device timeout")

    def test_failure_after_unload(self):
        row = self.result(STAGES[1:], 139, '{"compile_ok":true,"frames_run":600}')
        self.assertEqual(row["stages"]["close"], "failed")

    def test_frame_budget(self):
        for frames in (599, 600):
            row = self.result(STAGES[1:], 0, '{"compile_ok":true,"frames_run":%d}' % frames)
            self.assertEqual(row["stages"]["run"], "ok" if frames == 600 else "failed")


class AndroidBuildTests(unittest.TestCase):
    def _fake_adb_run(self, calls, frames=60):
        def fake_run(cmd, check=True, timeout=60, stdout=subprocess.PIPE, stderr=None):
            calls.append(list(map(str, cmd)))
            joined = " ".join(map(str, cmd))
            out_bytes = b""
            if "get-serialno" in cmd:
                out_bytes = b"ROTATE03730417\n"
            elif "ro.product.vendor.model" in joined:
                out_bytes = b"RG Rotate\n"
            elif "ro.product.cpu.abilist" in joined:
                out_bytes = b"arm64-v8a,armeabi-v7a\n"
            elif "mktemp -d" in joined:
                out_bytes = b"/data/local/tmp/recomp.Ab12Cd\n"
            elif "recomp_rom_runner" in joined and "--sweep" in joined:
                log = (
                    "".join(f"RECOMP_DONE {s}\n" for s in STAGES[1:])
                    + f'{{"compile_ok":true,"frames_run":{frames}}}\n'
                ).encode()
                if stdout is not None and stdout != subprocess.PIPE:
                    stdout.write(log)
                    stdout.flush()
                else:
                    out_bytes = log
            return subprocess.CompletedProcess(cmd, 0, stdout=out_bytes)

        return fake_run

    def test_android_build_happy_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            rom_dir = root / "roms"
            rom_dir.mkdir()
            (rom_dir / "a.gb").write_bytes(b"ROM_A")
            (rom_dir / "b.gbc").write_bytes(b"ROM_B")
            build_dir = root / "frozen-debug"
            hashes = make_android_build(build_dir, build_type="Debug")
            out_dir = root / "out"
            calls = []
            argv = [
                "device_rom_sweep.py",
                str(rom_dir),
                "--serial",
                "ROTATE03730417",
                "--android-build",
                str(build_dir),
                "--frames",
                "60",
                "--out",
                str(out_dir),
            ]
            with mock.patch.object(sys, "argv", argv), \
                 mock.patch.object(device_rom_sweep, "build_runner", side_effect=AssertionError("must not build")), \
                 mock.patch.object(device_rom_sweep.shutil, "which", return_value="/usr/bin/adb"), \
                 mock.patch.object(device_rom_sweep.subprocess, "run", side_effect=self._fake_adb_run(calls, 60)):
                rc = device_rom_sweep.main()
            self.assertEqual(rc, 0)
            rows = [json.loads(line) for line in (out_dir / "results.jsonl").read_text().splitlines()]
            self.assertEqual(len(rows), 2)
            for row in rows:
                self.assertEqual(row["build_type"], "Debug")
                self.assertEqual(row["runner_sha256"], hashes["runner_sha256"])
                self.assertEqual(row["libgbrt_sha256"], hashes["libgbrt_sha256"])
                self.assertEqual(row["libtcc_sha256"], hashes["libtcc_sha256"])
                self.assertEqual(row["serial"], "ROTATE03730417")
            # Confirm binaries were pushed from the frozen build directory.
            push_cmds = [c for c in calls if "push" in c and str(build_dir / "recomp_rom_runner") in c]
            self.assertEqual(len(push_cmds), 1)
            self.assertIn(str(build_dir / "core/libgbrt.so"), push_cmds[0])
            self.assertIn(str(build_dir / "core/tinycc/libtcc.so"), push_cmds[0])
            # Confirm per-ROM work scratch cleanup (2 ROMs) and remote directory cleanup on exit.
            work_resets = [c for c in calls if any("rm -rf work && mkdir work" in arg for arg in c)]
            self.assertEqual(len(work_resets), 2)
            cleanups = [c for c in calls if any("rm -rf /data/local/tmp/recomp.Ab12Cd" in arg for arg in c)]
            self.assertEqual(len(cleanups), 1)

    def test_default_build_runner_path_preserved(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            rom_dir = root / "roms"
            rom_dir.mkdir()
            (rom_dir / "a.gb").write_bytes(b"ROM_A")
            built_dir = root / "build-device-sweep"
            hashes = make_android_build(built_dir, build_type="Release")
            out_dir = root / "out"
            calls = []
            argv = [
                "device_rom_sweep.py",
                str(rom_dir),
                "--frames",
                "60",
                "--out",
                str(out_dir),
            ]
            with mock.patch.object(sys, "argv", argv), \
                 mock.patch.object(device_rom_sweep, "build_runner", return_value=built_dir) as mock_build, \
                 mock.patch.object(device_rom_sweep.shutil, "which", return_value="/usr/bin/adb"), \
                 mock.patch.object(device_rom_sweep.subprocess, "run", side_effect=self._fake_adb_run(calls, 60)):
                rc = device_rom_sweep.main()
            self.assertEqual(rc, 0)
            mock_build.assert_called_once()
            rows = [json.loads(line) for line in (out_dir / "results.jsonl").read_text().splitlines()]
            self.assertEqual(len(rows), 1)
            self.assertEqual(rows[0]["build_type"], "Release")
            self.assertEqual(rows[0]["runner_sha256"], hashes["runner_sha256"])
            cleanups = [c for c in calls if any("rm -rf /data/local/tmp/recomp.Ab12Cd" in arg for arg in c)]
            self.assertEqual(len(cleanups), 1)

    def test_mixed_host_device_rejected_and_env_serial_allowed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            rom_dir = root / "roms"
            rom_dir.mkdir()
            (rom_dir / "a.gb").write_bytes(b"ROM_A")
            host_dir = root / "host"
            (host_dir / "bin").mkdir(parents=True)
            (host_dir / "bin/recomp_rom_runner").write_bytes(b"fake")
            android_dir = root / "android"
            make_android_build(android_dir)

            for bad_args in (
                ["--host", str(host_dir), "--android-build", str(android_dir)],
                ["--host", str(host_dir), "--serial", "ROTATE03730417"],
            ):
                out_dir = root / f"out-{len(bad_args)}"
                argv = ["device_rom_sweep.py", str(rom_dir), "--out", str(out_dir), *bad_args]
                with mock.patch.object(sys, "argv", argv), \
                     mock.patch.object(device_rom_sweep.subprocess, "run", side_effect=AssertionError("adb must not run")), \
                     contextlib.redirect_stderr(io.StringIO()):
                    with self.assertRaises(SystemExit) as cm:
                        device_rom_sweep.main()
                    self.assertEqual(cm.exception.code, 2)
                self.assertFalse(out_dir.exists())

            # --host with ANDROID_SERIAL set in env must NOT be rejected.
            out_dir = root / "out-host-env"
            argv = ["device_rom_sweep.py", str(rom_dir), "--host", str(host_dir), "--frames", "60", "--out", str(out_dir)]

            def fake_host_run(cmd, timeout=60, stdout=None, stderr=None):
                log = ("".join(f"RECOMP_DONE {s}\n" for s in STAGES[1:]) + '{"compile_ok":true,"frames_run":60}\n').encode()
                stdout.write(log)
                stdout.flush()
                return subprocess.CompletedProcess(cmd, 0)

            with mock.patch.dict(os.environ, {"ANDROID_SERIAL": "ROTATE03730417"}), \
                 mock.patch.object(sys, "argv", argv), \
                 mock.patch.object(device_rom_sweep.subprocess, "run", side_effect=fake_host_run):
                rc = device_rom_sweep.main()
            self.assertEqual(rc, 0)
            row = json.loads((out_dir / "results.jsonl").read_text().strip())
            self.assertEqual(row["device"], "host")
            self.assertIsNone(row["serial"])

    def test_validate_android_build_rejections(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            rom_dir = root / "roms"
            rom_dir.mkdir()
            (rom_dir / "a.gb").write_bytes(b"ROM_A")

            def assert_rejected(build_path, label):
                out_dir = root / f"out-{label}"
                argv = [
                    "device_rom_sweep.py",
                    str(rom_dir),
                    "--android-build",
                    str(build_path),
                    "--out",
                    str(out_dir),
                ]
                with mock.patch.object(sys, "argv", argv), \
                     mock.patch.object(device_rom_sweep.subprocess, "run", side_effect=AssertionError("must not call adb")), \
                     contextlib.redirect_stderr(io.StringIO()):
                    with self.assertRaises(SystemExit) as cm:
                        device_rom_sweep.main()
                    self.assertEqual(cm.exception.code, 2, msg=label)
                self.assertFalse(out_dir.exists(), msg=label)

            # Missing directory
            assert_rejected(root / "does-not-exist", "missing-dir")

            # Broken symlink directory
            broken_dir = root / "broken-dir-link"
            broken_dir.symlink_to(root / "nope")
            assert_rejected(broken_dir, "broken-dir-symlink")

            # Missing each required file
            for rel in ("recomp_rom_runner", "core/libgbrt.so", "core/tinycc/libtcc.so", "CMakeCache.txt"):
                d = root / f"missing-{rel.replace('/', '_')}"
                make_android_build(d)
                (d / rel).unlink()
                assert_rejected(d, f"missing-{rel.replace('/', '_')}")

            # Broken symlink binary
            d = root / "broken-bin"
            make_android_build(d)
            (d / "core/libgbrt.so").unlink()
            (d / "core/libgbrt.so").symlink_to(root / "missing.so")
            assert_rejected(d, "broken-bin-symlink")

            # Empty CMAKE_BUILD_TYPE
            d = root / "empty-bt"
            make_android_build(d, build_type="")
            assert_rejected(d, "empty-build-type")

            # Wrong ANDROID_ABI
            d = root / "wrong-abi"
            make_android_build(d, abi="armeabi-v7a")
            assert_rejected(d, "wrong-abi")

            # Stale CMAKE_CACHEFILE_DIR
            d = root / "stale-cache"
            make_android_build(d, cachefile_dir=root / "other-place")
            assert_rejected(d, "stale-cache")

            # Wrong-ABI ELF (x86_64 e_machine=62)
            d = root / "x86-elf"
            make_android_build(d, e_machine=62)
            assert_rejected(d, "x86-elf")

            # Non-ELF file
            d = root / "non-elf"
            make_android_build(d, libtcc_bytes=b"not an elf binary at all")
            assert_rejected(d, "non-elf")


class CompareCompilerTests(unittest.TestCase):
    def _run_compare(self, before_files, after_files):
        out = io.StringIO()
        code = compare_compiler.compare_reports(before_files, after_files, stream=out)
        return code, out.getvalue()

    def test_identical_and_reordered_reports(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            a = make_report_row(rom="alpha.gbc", sha256="a" * 64)
            b = make_report_row(rom="beta.gbc", sha256="b" * 64)
            b1 = write_jsonl(root / "b1.jsonl", [a, b])
            a1 = write_jsonl(root / "a1.jsonl", [b, a])
            code, output = self._run_compare([b1], [a1])
            self.assertEqual(code, 0, msg=output)
            self.assertIn("RESULT: PASS", output)
            self.assertIn("+0.000", output)
            self.assertIn("+0.00%", output)

    def test_1_3_5_pair_medians(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # 1-pair gameplay validation
            script = {"profile": "play", "period": 120, "events": [[10, 16, 4]]}
            b1 = write_jsonl(root / "gp_b1.jsonl", [make_report_row(script=script, compile_ms=1000.0)])
            a1 = write_jsonl(root / "gp_a1.jsonl", [make_report_row(script=script, compile_ms=900.0)])
            code, output = self._run_compare([b1], [a1])
            self.assertEqual(code, 0, msg=output)
            self.assertIn("pairs=1", output)
            self.assertIn("-10.00%", output)

            # 3-pair medians: before [100, 1000, 200] -> median 200; after [180, 160, 500] -> median 180 (-10%)
            b3 = [
                write_jsonl(root / f"b3_{i}.jsonl", [make_report_row(compile_ms=v)])
                for i, v in enumerate((100.0, 1000.0, 200.0))
            ]
            a3 = [
                write_jsonl(root / f"a3_{i}.jsonl", [make_report_row(compile_ms=v)])
                for i, v in enumerate((180.0, 160.0, 500.0))
            ]
            code, output = self._run_compare(b3, a3)
            self.assertEqual(code, 0, msg=output)
            self.assertIn("pairs=3", output)
            self.assertIn("-20.000", output)
            self.assertIn("-10.00%", output)

            # 5-pair medians: before [10, 500, 100, 50, 200] -> median 100; after [90, 80, 95, 400, 70] -> median 90 (-10%)
            b5 = [
                write_jsonl(root / f"b5_{i}.jsonl", [make_report_row(compile_ms=v)])
                for i, v in enumerate((10.0, 500.0, 100.0, 50.0, 200.0))
            ]
            a5 = [
                write_jsonl(root / f"a5_{i}.jsonl", [make_report_row(compile_ms=v)])
                for i, v in enumerate((90.0, 80.0, 95.0, 400.0, 70.0))
            ]
            code, output = self._run_compare(b5, a5)
            self.assertEqual(code, 0, msg=output)
            self.assertIn("pairs=5", output)
            self.assertIn("-10.000", output)
            self.assertIn("-10.00%", output)

    def test_regression_thresholds(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # Exactly +5% compile_ms and peak RSS -> allowed (exit 0)
            b = write_jsonl(root / "b.jsonl", [make_report_row(compile_ms=100.0, compile_peak_rss_kib=200)])
            a_ok = write_jsonl(root / "a_ok.jsonl", [make_report_row(compile_ms=105.0, compile_peak_rss_kib=210)])
            code, output = self._run_compare([b], [a_ok])
            self.assertEqual(code, 0, msg=output)

            # >5% compile_ms -> exit 1
            a_time = write_jsonl(root / "a_time.jsonl", [make_report_row(compile_ms=106.0, compile_peak_rss_kib=200)])
            code, output = self._run_compare([b], [a_time])
            self.assertEqual(code, 1)
            self.assertIn("REGRESSION", output)
            self.assertIn("compile_ms", output)

            # >5% compile_peak_rss_kib -> exit 1
            a_rss = write_jsonl(root / "a_rss.jsonl", [make_report_row(compile_ms=100.0, compile_peak_rss_kib=211)])
            code, output = self._run_compare([b], [a_rss])
            self.assertEqual(code, 1)
            self.assertIn("REGRESSION", output)
            self.assertIn("compile_peak_rss_kib", output)

    def test_zero_baseline_and_unavailable_metrics(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            b_row = make_report_row(phase_ir_ms=0.0, phase_emit_ms=0.0, phase_link_ms=12.5)
            a_row = make_report_row(phase_ir_ms=0.0, phase_emit_ms=5.0)
            del a_row["runner"]["phase_link_ms"]
            b = write_jsonl(root / "b.jsonl", [b_row])
            a = write_jsonl(root / "a.jsonl", [a_row])
            code, output = self._run_compare([b], [a])
            self.assertEqual(code, 0, msg=output)
            self.assertIn("n/a (0->0)", output)
            self.assertIn("n/a (zero baseline)", output)
            self.assertIn("12.500", output)
            self.assertIn("unavailable", output)

    def test_input_validation_errors(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = make_report_row()
            base_file = write_jsonl(root / "base.jsonl", [base])

            def assert_invalid(before_list, after_list, label):
                with self.assertRaises(compare_compiler.InputError, msg=label):
                    self._run_compare(before_list, after_list)

            # Empty report
            empty = root / "empty.jsonl"
            empty.write_text("   \n\n")
            assert_invalid([empty], [base_file], "empty")

            # Truncated JSONL line
            trunc = root / "trunc.jsonl"
            trunc.write_text('{"rom": "game.gbc"\n')
            assert_invalid([trunc], [base_file], "truncated")

            # Invalid metric types (bool, str, NaN)
            for bad_val, name in ((True, "bool"), ("100", "str")):
                bad_row = make_report_row()
                bad_row["runner"]["compile_ms"] = bad_val
                f = write_jsonl(root / f"bad-{name}.jsonl", [bad_row])
                assert_invalid([base_file], [f], f"metric-{name}")
            nan_file = root / "bad-nan.jsonl"
            nan_file.write_text(json.dumps(make_report_row()).replace('"compile_ms": 1000.0', '"compile_ms": NaN') + "\n")
            assert_invalid([base_file], [nan_file], "metric-nan")

            # Duplicate rom in one file
            dup = write_jsonl(root / "dup.jsonl", [base, make_report_row()])
            assert_invalid([dup], [dup], "duplicate-rom")

            # Different SHA-256 under same rom name
            diff_sha = write_jsonl(root / "diff_sha.jsonl", [make_report_row(sha256="b" * 64)])
            assert_invalid([base_file], [diff_sha], "diff-sha")

            # Mismatched ROM sets
            other_rom = write_jsonl(root / "other_rom.jsonl", [make_report_row(rom="other.gbc")])
            assert_invalid([base_file], [other_rom], "mismatched-roms")

            # Unequal report counts
            assert_invalid([base_file, base_file], [base_file], "unequal-counts")

            # Differing config fields
            for kwargs, label in (
                ({"build_type": "Debug"}, "build-type"),
                ({"serial": "OTHER"}, "serial"),
                ({"frames": 60}, "frames"),
                ({"timeout_seconds": 300}, "timeout"),
                ({"script": {"profile": "p", "period": 120, "events": [[1, 1, 2]]}}, "script-mode"),
            ):
                f = write_jsonl(root / f"cfg-{label}.jsonl", [make_report_row(**kwargs)])
                assert_invalid([base_file], [f], f"cfg-{label}")

            # Invalid stage status
            bad_stage = make_report_row(stages={**dict.fromkeys(STAGES, "ok"), "run": "unknown"})
            assert_invalid([base_file], [write_jsonl(root / "bad-stage.jsonl", [bad_stage])], "bad-stage")

            # Inconsistent artifact hash within one arm
            b_art1 = write_jsonl(root / "art1.jsonl", [make_report_row(runner_sha256="1" * 64)])
            b_art2 = write_jsonl(root / "art2.jsonl", [make_report_row(runner_sha256="9" * 64)])
            a_ok = write_jsonl(root / "art_a.jsonl", [make_report_row(runner_sha256="2" * 64)])
            assert_invalid([b_art1, b_art2], [a_ok, a_ok], "inconsistent-arm-artifact")

    def test_output_and_sample_mismatches(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            b = write_jsonl(root / "b.jsonl", [make_report_row()])

            # Missing sample
            missing_sample = make_report_row()
            missing_sample["frame_samples"] = missing_sample["frame_samples"][:-1]
            code, output = self._run_compare([b], [write_jsonl(root / "ms.jsonl", [missing_sample])])
            self.assertEqual(code, 1)
            self.assertIn("incomplete frame_samples", output)

            # Changed sample fb_sha256
            diff_sample = make_report_row()
            diff_sample["frame_samples"][0]["fb_sha256"] = "0" * 64
            code, output = self._run_compare([b], [write_jsonl(root / "ds.jsonl", [diff_sample])])
            self.assertEqual(code, 1)
            self.assertIn("frame_samples differ", output)

            # Changed final fb_sha256
            code, output = self._run_compare([b], [write_jsonl(root / "df.jsonl", [make_report_row(fb_sha256="e" * 64)])])
            self.assertEqual(code, 1)
            self.assertIn("final fb_sha256", output)

            # Changed serial output
            code, output = self._run_compare([b], [write_jsonl(root / "dser.jsonl", [make_report_row(serial_out="OK")])])
            self.assertEqual(code, 1)
            self.assertIn("serial output", output)

            # Increased interpreter_fallbacks
            code, output = self._run_compare([b], [write_jsonl(root / "dfb.jsonl", [make_report_row(interpreter_fallbacks=1)])])
            self.assertEqual(code, 1)
            self.assertIn("FALLBACK INCREASE", output)

    def test_incomplete_correctness_and_gated_metrics_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # 3-pair regression test: one candidate missing interpreter_fallbacks while
            # another introduces 100 interpreter fallbacks must fail and report both issues.
            b_files = [
                write_jsonl(root / f"b_{i}.jsonl", [make_report_row(interpreter_fallbacks=0)])
                for i in range(3)
            ]
            cand_missing = make_report_row(interpreter_fallbacks=0)
            del cand_missing["runner"]["interpreter_fallbacks"]
            a_files = [
                write_jsonl(root / "a_0.jsonl", [cand_missing]),
                write_jsonl(root / "a_1.jsonl", [make_report_row(interpreter_fallbacks=100)]),
                write_jsonl(root / "a_2.jsonl", [make_report_row(interpreter_fallbacks=0)]),
            ]
            code, output = self._run_compare(b_files, a_files)
            self.assertEqual(code, 1, msg=output)
            self.assertIn("missing runner.interpreter_fallbacks", output)
            self.assertIn("FALLBACK INCREASE", output)

            # Missing interpreter_fallbacks in a single pair (explicit None or absent key) fails.
            none_fb = make_report_row()
            none_fb["runner"]["interpreter_fallbacks"] = None
            code, output = self._run_compare(
                [b_files[0]], [write_jsonl(root / "a_none_fb.jsonl", [none_fb])]
            )
            self.assertEqual(code, 1, msg=output)
            self.assertIn("missing runner.interpreter_fallbacks", output)

            # Missing serial in both arms cannot silently match as None == None.
            b_no_ser = make_report_row()
            a_no_ser = make_report_row()
            del b_no_ser["runner"]["serial"]
            del a_no_ser["runner"]["serial"]
            code, output = self._run_compare(
                [write_jsonl(root / "b_noser.jsonl", [b_no_ser])],
                [write_jsonl(root / "a_noser.jsonl", [a_no_ser])],
            )
            self.assertEqual(code, 1, msg=output)
            self.assertIn("missing or invalid runner.serial", output)

            # Missing interp_fb_sha256 in both arms in differential mode fails.
            script = {"profile": "play", "period": 120, "events": [[10, 16, 4]]}
            b_diff = make_report_row(script=script)
            a_diff = make_report_row(script=script)
            del b_diff["runner"]["interp_fb_sha256"]
            del a_diff["runner"]["interp_fb_sha256"]
            code, output = self._run_compare(
                [write_jsonl(root / "b_diff.jsonl", [b_diff])],
                [write_jsonl(root / "a_diff.jsonl", [a_diff])],
            )
            self.assertEqual(code, 1, msg=output)
            self.assertIn("missing runner.interp_fb_sha256", output)

            # Missing sample fb_sha256 in both arms cannot silently match as None == None.
            b_bad_samp = make_report_row()
            a_bad_samp = make_report_row()
            del b_bad_samp["frame_samples"][0]["fb_sha256"]
            del a_bad_samp["frame_samples"][0]["fb_sha256"]
            code, output = self._run_compare(
                [write_jsonl(root / "b_badsamp.jsonl", [b_bad_samp])],
                [write_jsonl(root / "a_badsamp.jsonl", [a_bad_samp])],
            )
            self.assertEqual(code, 1, msg=output)
            self.assertIn("missing or invalid sample fb_sha256", output)

            # Missing gated regression metrics (compile_ms, compile_peak_rss_kib) fail.
            for gated_key in ("compile_ms", "compile_peak_rss_kib"):
                a_missing = make_report_row()
                del a_missing["runner"][gated_key]
                code, output = self._run_compare(
                    [b_files[0]], [write_jsonl(root / f"a_miss_{gated_key}.jsonl", [a_missing])]
                )
                self.assertEqual(code, 1, msg=output)
                self.assertIn(f"missing runner.{gated_key}", output)

    def test_failed_and_timed_out_stage_reporting(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            b = write_jsonl(root / "b.jsonl", [make_report_row()])
            failed_row = make_report_row(
                stages={"prepare": "ok", "build": "failed", "load": "skipped", "run": "skipped", "close": "skipped"},
                exit_code=124,
                error="device timeout",
            )
            failed_row["runner"] = {}
            failed_row["last_compile_checkpoint"] = {"phase": "compile", "completed": 16, "total": 64}
            failed_row["last_run_checkpoint"] = {"frames_run": 0, "pc": 256, "rom_bank": 3}
            a = write_jsonl(root / "a.jsonl", [failed_row])
            code, output = self._run_compare([b], [a])
            self.assertEqual(code, 1)
            self.assertIn("build=failed", output)
            self.assertIn("load=skipped", output)
            self.assertIn("last_compile_checkpoint", output)
            self.assertIn("phase=compile", output)
            self.assertIn("last_run_checkpoint", output)
            self.assertIn("frames_run=0", output)
            self.assertIn("rom_bank=3", output)


if __name__ == "__main__":
    unittest.main()
