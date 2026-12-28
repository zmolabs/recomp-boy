#!/usr/bin/env python3
"""Compare paired Recomp Boy compiler sweep JSONL reports."""

import argparse
import json
import math
from pathlib import Path
import re
import statistics
import sys

STAGES = ("prepare", "build", "load", "run", "close")
STAGE_STATUSES = frozenset(("ok", "failed", "skipped"))
HEX64_RE = re.compile(r"^[0-9a-fA-F]{64}$")
ARTIFACT_KEYS = ("build_type", "runner_sha256", "libgbrt_sha256", "libtcc_sha256")
HASH_ARTIFACT_KEYS = ("runner_sha256", "libgbrt_sha256", "libtcc_sha256")

TIME_AND_PEAK_METRICS = (
    "compile_ms",
    "phase_analysis_ms",
    "phase_ir_ms",
    "phase_emit_ms",
    "phase_compile_ms",
    "phase_link_ms",
    "compile_peak_rss_kib",
)
CUMULATIVE_PEAK_METRICS = (
    "peak_rss_before_emit_kib",
    "peak_rss_before_codegen_kib",
    "peak_rss_before_compile_kib",
    "peak_rss_before_link_kib",
    "compile_peak_rss_kib",
)
SIZE_AND_COUNT_METRICS = (
    "generated_c_bytes",
    "generated_header_bytes",
    "translation_units",
    "module_bytes",
    "interpreter_fallbacks",
)
INT_METRICS = frozenset(SIZE_AND_COUNT_METRICS)
REGRESSION_METRICS = ("compile_ms", "compile_peak_rss_kib")
ALL_VALIDATED_METRICS = tuple(
    dict.fromkeys(TIME_AND_PEAK_METRICS + CUMULATIVE_PEAK_METRICS + SIZE_AND_COUNT_METRICS)
)
REGRESSION_THRESHOLD = 1.05


class InputError(ValueError):
    """Raised for invalid CLI arguments or malformed/mismatched report inputs (exit 2)."""


def _reject_json_constant(token):
    raise InputError(f"invalid JSON numeric constant: {token}")


def _is_int(value):
    return isinstance(value, int) and not isinstance(value, bool)


def _is_valid_hex64(value):
    return isinstance(value, str) and bool(HEX64_RE.match(value))


def _validate_metric_value(key, value, context):
    if value is None:
        return None
    if key in INT_METRICS:
        if not _is_int(value) or value < 0:
            raise InputError(f"{context}: metric {key!r} must be a non-negative integer, got {value!r}")
        return value
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise InputError(f"{context}: metric {key!r} must be numeric, got {value!r}")
    if not math.isfinite(value) or value < 0:
        raise InputError(f"{context}: metric {key!r} must be finite and non-negative, got {value!r}")
    return value


def _validate_row(row, path, line_no):
    ctx = f"{path}:{line_no}"
    if not isinstance(row, dict):
        raise InputError(f"{ctx}: row must be a JSON object")

    rom = row.get("rom")
    if not isinstance(rom, str) or not rom:
        raise InputError(f"{ctx}: missing or invalid 'rom' string")
    rom_path = Path(rom)
    if rom_path.is_absolute() or ".." in rom_path.parts:
        raise InputError(f"{ctx}: 'rom' must be a relative path, got {rom!r}")

    sha256 = row.get("sha256")
    if not _is_valid_hex64(sha256):
        raise InputError(f"{ctx}: missing or invalid 64-hex 'sha256' for {rom!r}")

    frames_requested = row.get("frames_requested")
    if not _is_int(frames_requested) or frames_requested <= 0:
        raise InputError(f"{ctx}: 'frames_requested' must be a positive integer, got {frames_requested!r}")

    timeout_seconds = row.get("timeout_seconds")
    if not _is_int(timeout_seconds) or timeout_seconds <= 0:
        raise InputError(f"{ctx}: 'timeout_seconds' must be a positive integer, got {timeout_seconds!r}")

    stages = row.get("stages")
    if not isinstance(stages, dict):
        raise InputError(f"{ctx}: 'stages' must be an object")
    for stage in STAGES:
        if stage not in stages or stages[stage] not in STAGE_STATUSES:
            raise InputError(f"{ctx}: 'stages' missing valid status for {stage!r}")

    runner = row.get("runner")
    if not isinstance(runner, dict):
        raise InputError(f"{ctx}: 'runner' must be an object")

    if "serial" not in row or not (row["serial"] is None or isinstance(row["serial"], str)):
        raise InputError(f"{ctx}: missing or invalid 'serial'")
    if "device" not in row or not isinstance(row["device"], str):
        raise InputError(f"{ctx}: missing or invalid 'device'")

    build_type = row.get("build_type")
    if not isinstance(build_type, str) or not build_type.strip():
        raise InputError(f"{ctx}: missing or invalid 'build_type'")
    for key in HASH_ARTIFACT_KEYS:
        if not _is_valid_hex64(row.get(key)):
            raise InputError(f"{ctx}: missing or invalid 64-hex {key!r}")

    for key in ALL_VALIDATED_METRICS:
        if key in runner:
            _validate_metric_value(key, runner[key], ctx)


def _load_report(path, arm):
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as exc:
        raise InputError(f"cannot read {arm} report {path}: {exc}") from exc

    if not text.strip():
        raise InputError(f"{arm} report is empty: {path}")

    rows = {}
    for line_no, raw_line in enumerate(text.splitlines(), 1):
        line = raw_line.strip()
        if not line:
            continue
        try:
            row = json.loads(line, parse_constant=_reject_json_constant)
        except json.JSONDecodeError as exc:
            raise InputError(f"{path}:{line_no}: malformed JSONL line: {exc}") from exc
        _validate_row(row, path, line_no)
        rom = row["rom"]
        if rom in rows:
            raise InputError(f"{path}:{line_no}: duplicate rom path {rom!r}")
        rows[rom] = (path, row)

    if not rows:
        raise InputError(f"{arm} report contains no rows: {path}")
    return rows


def _format_checkpoint(cp):
    if not isinstance(cp, dict):
        return str(cp)
    parts = []
    for key in (
        "phase", "completed", "total", "frames_run", "pc", "rom_bank",
        "bank", "interpreter", "halted", "elapsed_ms", "rss_kib", "peak_rss_kib",
    ):
        if key in cp:
            parts.append(f"{key}={cp[key]}")
    if parts:
        return " ".join(parts)
    return json.dumps(cp, sort_keys=True)


def _row_failure_message(arm, path, row):
    stages = row["stages"]
    runner = row["runner"]
    bad_stages = [f"{s}={stages[s]}" for s in STAGES if stages[s] != "ok"]
    reasons = []
    if bad_stages:
        reasons.append("stages: " + ", ".join(bad_stages))
    if row.get("error") is not None:
        reasons.append(f"error={row['error']!r}")
    if "exit_code" in row and row["exit_code"] != 0:
        reasons.append(f"exit_code={row['exit_code']}")
    if runner.get("compile_ok") is not True:
        reasons.append(f"compile_ok={runner.get('compile_ok')!r}")
    if runner.get("frames_run") != row["frames_requested"]:
        reasons.append(f"frames_run={runner.get('frames_run')!r} (expected {row['frames_requested']})")

    if not reasons:
        return None

    lines = [f"FAIL [{arm}] {path} {row['rom']}: {'; '.join(reasons)}"]
    if "last_compile_checkpoint" in row:
        lines.append(f"  last_compile_checkpoint: {_format_checkpoint(row['last_compile_checkpoint'])}")
    if "last_run_checkpoint" in row:
        lines.append(f"  last_run_checkpoint: {_format_checkpoint(row['last_run_checkpoint'])}")
    return "\n".join(lines)


def _extract_sample_tuples(row):
    """Return (sample_map, error_msg) where sample_map maps (interpreter, frame) -> (fb_sha256, unique_colors)."""
    frames_requested = row["frames_requested"]
    expected_frames = list(range(60, frames_requested + 1, 60))
    differential = "script" in row
    expected_modes = (False, True) if differential else (False,)

    raw_samples = row.get("frame_samples")
    if raw_samples is None:
        if not expected_frames:
            return {}, None
        return None, "missing frame_samples"
    if not isinstance(raw_samples, list):
        return None, "frame_samples is not a list"

    by_mode = {mode: {} for mode in expected_modes}
    for item in raw_samples:
        if not isinstance(item, dict):
            return None, "invalid frame sample entry"
        frame = item.get("frame")
        if not _is_int(frame):
            return None, f"invalid sample frame {frame!r}"
        interp = item.get("interpreter", False)
        if not isinstance(interp, bool):
            return None, f"invalid sample interpreter flag {interp!r}"
        if interp not in by_mode:
            return None, f"unexpected sample interpreter={interp} at frame {frame}"
        if frame in by_mode[interp]:
            return None, f"duplicate sample for interpreter={interp} frame={frame}"
        fb_sha = item.get("fb_sha256")
        if not isinstance(fb_sha, str) or not fb_sha:
            return None, f"missing or invalid sample fb_sha256 at interpreter={interp} frame={frame}"
        unique_colors = item.get("unique_colors")
        if not _is_int(unique_colors) or unique_colors < 0:
            return None, f"missing or invalid sample unique_colors at interpreter={interp} frame={frame}"
        by_mode[interp][frame] = (fb_sha, unique_colors)

    for mode in expected_modes:
        got = sorted(by_mode[mode])
        if got != expected_frames:
            missing = [f for f in expected_frames if f not in by_mode[mode]]
            extra = [f for f in got if f not in expected_frames]
            detail = []
            if missing:
                detail.append(f"missing {len(missing)} (first={missing[0]})")
            if extra:
                detail.append(f"extra {len(extra)} (first={extra[0]})")
            return None, f"incomplete frame_samples (interpreter={mode}): {', '.join(detail)}"

    normalized = {}
    for mode in expected_modes:
        for frame in expected_frames:
            normalized[(mode, frame)] = by_mode[mode][frame]
    return normalized, None


def _arm_median(rows, key):
    values = []
    for _, row in rows:
        runner = row["runner"]
        if key not in runner or runner[key] is None:
            return None, None
        values.append(runner[key])
    if not values:
        return None, None
    return statistics.median(values), values


def _format_num(value, is_int=False):
    if is_int and float(value).is_integer():
        return str(int(value))
    if isinstance(value, int):
        return str(value)
    return f"{value:.3f}" if abs(value) < 10000 else f"{value:.1f}"


def _format_pct(before_val, after_val):
    if before_val == 0:
        return "n/a (0->0)" if after_val == 0 else "n/a (zero baseline)"
    pct = (after_val - before_val) / before_val * 100.0
    return f"{pct:+.2f}%"


def _is_regression(before_val, after_val):
    if before_val is None or after_val is None:
        return False
    if before_val == 0:
        return after_val > 0
    return after_val > before_val * REGRESSION_THRESHOLD


def _validate_alignment(before_reports, after_reports):
    def check_arm(reports, arm):
        if not reports:
            raise InputError(f"no {arm} reports provided")
        arm_artifacts = None
        rom_hashes = {}
        first_keys = None
        for report in reports:
            for rom, (path, row) in report.items():
                artifacts = tuple(row[k].lower() if k in HASH_ARTIFACT_KEYS else row[k]
                                  for k in ARTIFACT_KEYS)
                if arm_artifacts is None:
                    arm_artifacts = artifacts
                elif artifacts != arm_artifacts:
                    raise InputError(
                        f"inconsistent artifact identity within {arm} arm at {path} ({rom}): "
                        f"expected {arm_artifacts}, got {artifacts}"
                    )
                sha = row["sha256"].lower()
                if rom in rom_hashes and rom_hashes[rom] != sha:
                    raise InputError(
                        f"differing sha256 for rom {rom!r} within {arm} arm: "
                        f"{rom_hashes[rom]} vs {sha}"
                    )
                rom_hashes[rom] = sha
            keys = set(report)
            if first_keys is None:
                first_keys = keys
            elif keys != first_keys:
                missing = sorted(first_keys - keys)
                extra = sorted(keys - first_keys)
                raise InputError(
                    f"mismatched ROM sets within {arm} arm: missing={missing}, extra={extra}"
                )
        return first_keys, rom_hashes, arm_artifacts

    before_roms, before_hashes, before_artifacts = check_arm(before_reports, "before")
    after_roms, after_hashes, after_artifacts = check_arm(after_reports, "after")

    for rom in sorted(before_roms & after_roms):
        if before_hashes[rom] != after_hashes[rom]:
            raise InputError(
                f"differing sha256 for rom {rom!r} between arms: "
                f"before={before_hashes[rom]} after={after_hashes[rom]}"
            )

    if before_roms != after_roms:
        only_before = sorted(before_roms - after_roms)
        only_after = sorted(after_roms - before_roms)
        raise InputError(
            f"mismatched ROM sets between arms: only_before={only_before}, only_after={only_after}"
        )

    all_rows = []
    for arm, reports in (("before", before_reports), ("after", after_reports)):
        for report in reports:
            for rom, (path, row) in report.items():
                all_rows.append((arm, path, rom, row))

    ref_arm, ref_path, ref_rom, ref_row = all_rows[0]
    ref_has_script = "script" in ref_row
    ref_config = (
        ref_row["device"],
        ref_row["serial"],
        ref_row["build_type"],
        ref_row["frames_requested"],
        ref_row["timeout_seconds"],
    )
    for arm, path, rom, row in all_rows[1:]:
        config = (
            row["device"],
            row["serial"],
            row["build_type"],
            row["frames_requested"],
            row["timeout_seconds"],
        )
        if config != ref_config:
            raise InputError(
                f"mismatched configuration at [{arm}] {path} ({rom}): "
                f"expected (device, serial, build_type, frames, timeout)={ref_config!r}, "
                f"got {config!r}"
            )
        if ("script" in row) != ref_has_script:
            raise InputError(
                f"mismatched mode (script presence) at [{arm}] {path} ({rom}): "
                f"expected script={ref_has_script}, got {'script' in row}"
            )

    titles = sorted((rom, before_hashes[rom]) for rom in before_roms)
    if ref_has_script:
        for rom, sha in titles:
            ref_script = before_reports[0][rom][1]["script"]
            ref_capture = before_reports[0][rom][1].get("capture_every")
            ref_has_capture = "capture_every" in before_reports[0][rom][1]
            for arm, reports in (("before", before_reports), ("after", after_reports)):
                for report in reports:
                    path, row = report[rom]
                    if row["script"] != ref_script:
                        raise InputError(
                            f"mismatched script for {rom!r} at [{arm}] {path}"
                        )
                    if ("capture_every" in row) != ref_has_capture or row.get("capture_every") != ref_capture:
                        raise InputError(
                            f"mismatched capture_every for {rom!r} at [{arm}] {path}: "
                            f"expected {ref_capture!r}, got {row.get('capture_every')!r}"
                        )

    return titles, before_artifacts, after_artifacts, ref_row


def compare_reports(before_paths, after_paths, stream=None):
    out = sys.stdout if stream is None else stream
    if not before_paths or not after_paths:
        raise InputError("both --before and --after require at least one report file")
    if len(before_paths) != len(after_paths):
        raise InputError(
            f"unequal report counts: --before has {len(before_paths)}, --after has {len(after_paths)}"
        )

    before_reports = [_load_report(Path(p), "before") for p in before_paths]
    after_reports = [_load_report(Path(p), "after") for p in after_paths]
    titles, before_artifacts, after_artifacts, ref_row = _validate_alignment(
        before_reports, after_reports
    )

    pair_count = len(before_reports)
    differential = "script" in ref_row
    print(
        f"Comparison: {ref_row['device']} (serial={ref_row['serial']}) | "
        f"build_type={ref_row['build_type']} | pairs={pair_count} | "
        f"frames={ref_row['frames_requested']} | timeout={ref_row['timeout_seconds']}s | "
        f"mode={'differential' if differential else 'standard'}",
        file=out,
    )
    print(
        f"  before artifacts: runner={before_artifacts[1]} libgbrt={before_artifacts[2]} libtcc={before_artifacts[3]}",
        file=out,
    )
    print(
        f"  after  artifacts: runner={after_artifacts[1]} libgbrt={after_artifacts[2]} libtcc={after_artifacts[3]}",
        file=out,
    )

    failures = []
    mismatches = []
    regressions = []

    for rom, sha in titles:
        before_runs = [report[rom] for report in before_reports]
        after_runs = [report[rom] for report in after_reports]

        title_failed = False
        for arm, runs in (("before", before_runs), ("after", after_runs)):
            for path, row in runs:
                msg = _row_failure_message(arm, path, row)
                if msg:
                    failures.append(msg)
                    title_failed = True
        if title_failed:
            continue

        # Output and sample correctness checks.
        all_runs = [("before", p, r) for p, r in before_runs] + [("after", p, r) for p, r in after_runs]
        ref_samples, sample_err = _extract_sample_tuples(before_runs[0][1])
        if sample_err:
            mismatches.append(f"MISMATCH {rom} [before] {before_runs[0][0]}: {sample_err}")
        else:
            for arm, path, row in all_runs[1:]:
                samples, err = _extract_sample_tuples(row)
                if err:
                    mismatches.append(f"MISMATCH {rom} [{arm}] {path}: {err}")
                elif samples != ref_samples:
                    diff_keys = sorted(k for k in ref_samples if ref_samples[k] != samples[k])
                    first_mode, first_frame = diff_keys[0]
                    mismatches.append(
                        f"MISMATCH {rom} [{arm}] {path}: frame_samples differ at "
                        f"interpreter={first_mode} frame={first_frame} "
                        f"(expected {ref_samples[(first_mode, first_frame)]}, "
                        f"got {samples[(first_mode, first_frame)]})"
                    )

        ref_fb = before_runs[0][1]["runner"].get("fb_sha256")
        ref_serial = before_runs[0][1]["runner"].get("serial")
        ref_interp_fb = before_runs[0][1]["runner"].get("interp_fb_sha256")
        ref_fb_valid = isinstance(ref_fb, str) and bool(ref_fb)
        for arm, path, row in all_runs:
            fb = row["runner"].get("fb_sha256")
            if not isinstance(fb, str) or not fb:
                mismatches.append(f"MISMATCH {rom} [{arm}] {path}: missing runner.fb_sha256")
            elif ref_fb_valid and fb != ref_fb:
                mismatches.append(
                    f"MISMATCH {rom} [{arm}] {path}: final fb_sha256 {fb!r} != {ref_fb!r}"
                )

        ref_serial_valid = isinstance(ref_serial, str)
        for arm, path, row in all_runs:
            ser = row["runner"].get("serial")
            if not isinstance(ser, str):
                mismatches.append(f"MISMATCH {rom} [{arm}] {path}: missing or invalid runner.serial")
            elif ref_serial_valid and ser != ref_serial:
                mismatches.append(
                    f"MISMATCH {rom} [{arm}] {path}: serial output {ser!r} != {ref_serial!r}"
                )

        if differential:
            ref_interp_valid = isinstance(ref_interp_fb, str) and bool(ref_interp_fb)
            for arm, path, row in all_runs:
                r = row["runner"]
                if r.get("differential_fb_match") is not True:
                    mismatches.append(
                        f"MISMATCH {rom} [{arm}] {path}: differential_fb_match={r.get('differential_fb_match')!r}"
                    )
                if r.get("differential_serial_match") is not True:
                    mismatches.append(
                        f"MISMATCH {rom} [{arm}] {path}: differential_serial_match={r.get('differential_serial_match')!r}"
                    )
                interp_fb = r.get("interp_fb_sha256")
                if not isinstance(interp_fb, str) or not interp_fb:
                    mismatches.append(
                        f"MISMATCH {rom} [{arm}] {path}: missing runner.interp_fb_sha256"
                    )
                elif ref_interp_valid and interp_fb != ref_interp_fb:
                    mismatches.append(
                        f"MISMATCH {rom} [{arm}] {path}: interp_fb_sha256 {interp_fb!r} != {ref_interp_fb!r}"
                    )

        before_fb_vals = []
        after_fb_vals = []
        fb_complete = True
        for arm, runs, dst in (("before", before_runs, before_fb_vals), ("after", after_runs, after_fb_vals)):
            for path, row in runs:
                val = row["runner"].get("interpreter_fallbacks")
                if val is None:
                    fb_complete = False
                    mismatches.append(
                        f"MISMATCH {rom} [{arm}] {path}: missing runner.interpreter_fallbacks"
                    )
                else:
                    dst.append(val)
        if before_fb_vals and after_fb_vals:
            before_fb_med = statistics.median(before_fb_vals)
            after_fb_med = statistics.median(after_fb_vals)
            if max(after_fb_vals) > max(before_fb_vals) or (fb_complete and after_fb_med > before_fb_med):
                mismatches.append(
                    f"FALLBACK INCREASE {rom}: before={before_fb_vals} (median {before_fb_med}), "
                    f"after={after_fb_vals} (median {after_fb_med})"
                )

        print(f"\nTitle: {rom} ({sha[:12]}...)", file=out)
        print("  metric                          before       after       delta              pct", file=out)
        for key in TIME_AND_PEAK_METRICS:
            b_med, _ = _arm_median(before_runs, key)
            a_med, _ = _arm_median(after_runs, key)
            is_int = key in INT_METRICS
            if b_med is None or a_med is None:
                if key in REGRESSION_METRICS:
                    for arm, runs in (("before", before_runs), ("after", after_runs)):
                        for path, row in runs:
                            if row["runner"].get(key) is None:
                                mismatches.append(f"MISMATCH {rom} [{arm}] {path}: missing runner.{key}")
                b_str = "unavailable" if b_med is None else _format_num(b_med, is_int)
                a_str = "unavailable" if a_med is None else _format_num(a_med, is_int)
                print(f"  {key:<30} {b_str:>10} {a_str:>10} {'n/a':>11} {'unavailable':>16}", file=out)
                continue
            delta = a_med - b_med
            pct_str = _format_pct(b_med, a_med)
            flag = ""
            if key in REGRESSION_METRICS and _is_regression(b_med, a_med):
                flag = "  [REGRESSION >5%]"
                regressions.append(
                    f"REGRESSION {rom} {key}: {_format_num(b_med, is_int)} -> "
                    f"{_format_num(a_med, is_int)} ({pct_str})"
                )
            print(
                f"  {key:<30} {_format_num(b_med, is_int):>10} {_format_num(a_med, is_int):>10} "
                f"{delta:>+11.3f} {pct_str:>16}{flag}",
                file=out,
            )

        print("  cumulative peaks (KiB):", file=out)
        for key in CUMULATIVE_PEAK_METRICS:
            b_med, _ = _arm_median(before_runs, key)
            a_med, _ = _arm_median(after_runs, key)
            if b_med is None or a_med is None:
                b_str = "unavailable" if b_med is None else _format_num(b_med)
                a_str = "unavailable" if a_med is None else _format_num(a_med)
                print(f"    {key:<28} {b_str:>10} -> {a_str:>10} (unavailable)", file=out)
            else:
                print(
                    f"    {key:<28} {_format_num(b_med):>10} -> {_format_num(a_med):>10} "
                    f"({a_med - b_med:+.1f}, {_format_pct(b_med, a_med)})",
                    file=out,
                )

        print("  sizes and counts:", file=out)
        for key in SIZE_AND_COUNT_METRICS:
            b_med, _ = _arm_median(before_runs, key)
            a_med, _ = _arm_median(after_runs, key)
            if b_med is None or a_med is None:
                b_str = "unavailable" if b_med is None else _format_num(b_med, True)
                a_str = "unavailable" if a_med is None else _format_num(a_med, True)
                print(f"    {key:<28} {b_str:>10} -> {a_str:>10} (unavailable)", file=out)
            else:
                print(
                    f"    {key:<28} {_format_num(b_med, True):>10} -> {_format_num(a_med, True):>10} "
                    f"({a_med - b_med:+.1f}, {_format_pct(b_med, a_med)})",
                    file=out,
                )

    issues = failures + mismatches + regressions
    if issues:
        print("\nIssues:", file=out)
        for issue in issues:
            print(issue, file=out)
        print(
            f"\nRESULT: FAIL ({len(failures)} failed runs, {len(mismatches)} mismatches, "
            f"{len(regressions)} regressions)",
            file=out,
        )
        return 1

    print(f"\nRESULT: PASS ({len(titles)} titles, {pair_count} pairs, no regressions or mismatches)", file=out)
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--before", nargs="+", action="append", required=True,
                        help="baseline results.jsonl file(s)")
    parser.add_argument("--after", nargs="+", action="append", required=True,
                        help="candidate results.jsonl file(s)")
    args = parser.parse_args(argv)
    before_paths = [p for group in args.before for p in group]
    after_paths = [p for group in args.after for p in group]
    try:
        return compare_reports(before_paths, after_paths)
    except InputError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
