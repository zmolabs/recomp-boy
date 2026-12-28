#!/usr/bin/env python3
"""Host validation suite for Recomp Boy curated .slangp presets and fractional-scale math."""

from __future__ import annotations

import math
import pathlib
import re
import sys


REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
SHADERS_DIR = REPO_ROOT / "shaders"
SAF_STORAGE_KT = (
    REPO_ROOT
    / "android/app/src/main/java/com/recompboy/storage/SafStorage.kt"
)

PI = math.pi
TWO_PI = 2.0 * math.pi


def parse_slangp(path: pathlib.Path) -> dict[str, str]:
    kv: dict[str, str] = {}
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith("//"):
            continue
        if "=" not in line:
            raise AssertionError(f"{path}: invalid line without '=': {line!r}")
        k, v = line.split("=", 1)
        kv[k.strip()] = v.strip().strip('"')
    return kv


def test_preset_manifest_and_structure() -> None:
    kt_text = SAF_STORAGE_KT.read_text(encoding="utf-8")
    registered = re.findall(r'"([^"]+)"\s+to\s+"([^"]+\.slangp)"', kt_text)
    assert registered, "Failed to parse curated shader list from SafStorage.kt"

    registered_files = {fname for _, fname in registered}
    disk_files = {p.name for p in SHADERS_DIR.glob("*.slangp")}
    assert registered_files == disk_files, (
        f"Mismatch between SafStorage.kt presets {sorted(registered_files)} "
        f"and shaders/ {sorted(disk_files)}"
    )

    for label, fname in registered:
        preset_path = SHADERS_DIR / fname
        kv = parse_slangp(preset_path)
        assert "textures" not in kv, f"{fname}: external textures are forbidden (no paper texture)"

        num_passes = int(kv.get("shaders", "0"))
        assert num_passes >= 1, f"{fname}: expected shaders >= 1"

        for i in range(num_passes):
            shader_rel = kv.get(f"shader{i}")
            assert shader_rel, f"{fname}: missing shader{i}"
            shader_path = (preset_path.parent / shader_rel).resolve()
            assert shader_path.is_file(), f"{fname}: missing shader file {shader_path}"

            src = shader_path.read_text(encoding="utf-8")
            assert "#version 450" in src, f"{shader_path.name}: missing #version 450"
            assert "#pragma stage vertex" in src, f"{shader_path.name}: missing vertex stage"
            assert "#pragma stage fragment" in src, f"{shader_path.name}: missing fragment stage"
            assert "FragColor" in src, f"{shader_path.name}: missing FragColor output"
            assert "BACKGROUND" not in src, f"{shader_path.name}: must not sample BACKGROUND texture"

            uses_shimmerless = "sharp_shimmerless_uv" in src or shader_path.name == "sharp_shimmerless.slang"
            filter_linear = kv.get(f"filter_linear{i}", "").lower()
            assert filter_linear in ("true", "false"), f"{fname}: filter_linear{i} must be true/false"
            if uses_shimmerless:
                assert filter_linear == "true", f"{fname}: sharp_shimmerless requires filter_linear{i} = true"
            if shader_path.name == "pixellate.slang":
                assert filter_linear == "false", f"{fname}: pixellate requires filter_linear{i} = false"

    print(f"PASS: preset manifest & structure ({len(registered)} presets verified)")


def clamp(x: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, x))


def fract(x: float) -> float:
    return x - math.floor(x)


def sinc_pi(x: float) -> float:
    px = PI * x
    return 1.0 if abs(px) < 1e-4 else math.sin(px) / px


def integrate_grid_1d(u: float, h: float, gap: float) -> float:
    a = u - 0.5 * h
    b = u + 0.5 * h
    body = 1.0 - gap
    fa = math.floor(a) * body + clamp(fract(a) - 0.5 * gap, 0.0, body)
    fb = math.floor(b) * body + clamp(fract(b) - 0.5 * gap, 0.0, body)
    return (fb - fa) / max(h, 1e-5)


def test_lcd_coverage() -> None:
    # Compare gutter overlap with integration of the periodic cell mask.
    for gap in (0.16, 0.18):
        for scale in (1.5, 1.625, 2, 3.75, 4.5, 7, 9.25, 16):
            width = 1.0 / scale
            for step in range(-256, 1025):
                pos = step / 256
                distance = abs(fract(pos + 0.5) - 0.5)
                overlap = clamp((width + gap) / 2 - distance, 0, min(width, gap))
                actual = 1 - overlap / width
                assert abs(actual - integrate_grid_1d(pos, width, gap)) < 1e-9


def sharp_shimmerless_sample_1d(src: list[float], out_idx: int, out_len: int) -> float:
    src_len = len(src)
    pixel = (out_idx + 0.5)
    pixel_floored = math.floor(pixel)
    pixel_ceiled = math.ceil(pixel)
    scale = out_len / src_len
    invscale = src_len / out_len
    texel_floored = math.floor(invscale * pixel_floored)
    texel_ceiled = math.floor(invscale * pixel_ceiled)

    if texel_floored == texel_ceiled:
        mod_texel = texel_ceiled + 0.5
    else:
        w = clamp(scale * texel_ceiled - pixel_floored, 0.0, 1.0)
        mod_texel = texel_ceiled + 0.5 - w

    # Simulate GL_LINEAR + GL_CLAMP_TO_EDGE in 1D texel space
    pos = mod_texel - 0.5
    i0 = int(clamp(math.floor(pos), 0, src_len - 1))
    i1 = int(clamp(i0 + 1, 0, src_len - 1))
    frac = clamp(pos - math.floor(pos), 0.0, 1.0)
    return src[i0] * (1.0 - frac) + src[i1] * frac


def test_fractional_flat_field_no_moire() -> None:
    """Verify exact per-period luminance invariance at 4.5x (720x648) and 3.75x (600x540)."""
    for src_w, out_w, period_out in [(160, 720, 9), (160, 600, 15)]:
        h = src_w / out_w

        # 1. Analytic box grid (simple_lcd_dmg / simple_lcd_gbc)
        grid_vals = [integrate_grid_1d((i + 0.5) * h, h, 0.18) for i in range(out_w)]
        period_means = [
            sum(grid_vals[s : s + period_out]) / period_out
            for s in range(0, out_w - period_out + 1, period_out)
        ]
        spread = max(period_means) - min(period_means)
        assert spread < 1e-6, f"Analytic grid moire spread too high at {out_w}/{src_w}: {spread}"

        # 2. Analytic raised-cosine dot (dot_balanced)
        sx = sinc_pi(h)
        dot_vals = [0.5 - 0.5 * math.cos(TWO_PI * (i + 0.5) * h) * sx for i in range(out_w)]
        dot_means = [
            sum(dot_vals[s : s + period_out]) / period_out
            for s in range(0, out_w - period_out + 1, period_out)
        ]
        dot_spread = max(dot_means) - min(dot_means)
        assert dot_spread < 1e-6, f"Analytic dot moire spread too high at {out_w}/{src_w}: {dot_spread}"

        # 3. Analytic lcd3x sinusoid (lcd3x_gbc_balanced)
        for phi in (PI * 0.5, PI * (0.5 - 2.0 / 3.0), PI * (0.5 - 4.0 / 3.0)):
            lcd_vals = [math.sin(TWO_PI * (i + 0.5) * h + phi) * sx for i in range(out_w)]
            lcd_means = [
                sum(lcd_vals[s : s + period_out]) / period_out
                for s in range(0, out_w - period_out + 1, period_out)
            ]
            lcd_spread = max(lcd_means) - min(lcd_means)
            assert lcd_spread < 1e-6, f"Analytic lcd3x moire spread too high: {lcd_spread}"

    print("PASS: fractional flat-field moire invariance (4.5x and 3.75x)")


def test_scroll_shimmer_and_integer_sharpness() -> None:
    """Verify 8-phase 1px line energy invariance at 4.5x and bit-exact sharpness at 4x/5x."""
    src_w = 160
    out_w = 720  # 4.5x (RG Cube Aspect)
    energies = []
    for phase in range(8):
        src = [0.0] * src_w
        src[40 + phase] = 1.0
        out = [sharp_shimmerless_sample_1d(src, i, out_w) for i in range(out_w)]
        energies.append(sum(out))

    spread = max(energies) - min(energies)
    assert spread < 1e-5, f"Scroll line energy varied across 8 phases at 4.5x: {energies}"
    assert abs(energies[0] - 4.5) < 1e-5, f"Expected 4.5 output-pixel energy, got {energies[0]}"

    # Integer scales 4x and 5x must be 100% crisp (only 0.0 and 1.0, zero blur)
    for scale in (4, 5):
        src = [1.0 if (x % 2 == 0) else 0.0 for x in range(src_w)]
        out = [sharp_shimmerless_sample_1d(src, i, src_w * scale) for i in range(src_w * scale)]
        for i, v in enumerate(out):
            expected = src[i // scale]
            assert abs(v - expected) < 1e-6, (
                f"Integer scale {scale}x blurred at out[{i}]: got {v}, expected {expected}"
            )

    print("PASS: 8-phase scroll shimmer invariance (4.5x) & integer sharpness (4x, 5x)")


def main() -> int:
    test_preset_manifest_and_structure()
    test_lcd_coverage()
    test_fractional_flat_field_no_moire()
    test_scroll_shimmer_and_integer_sharpness()
    return 0


if __name__ == "__main__":
    sys.exit(main())
