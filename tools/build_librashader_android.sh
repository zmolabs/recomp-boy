#!/usr/bin/env bash
# Deterministic cross-compilation of librashader-capi (OpenGL/GLES 3.0 runtime)
# for Android arm64-v8a (API 26+).
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIBRASHADER_TAG=librashader-capi-v0.12.1
LIBRASHADER_COMMIT=07ac790cdb9826f37cf8e1daf5011f03e3c4daa7
LOCK_SHA256=8c694b51d7b079f5136fd06b24b8e7712463d958219bf101b2cd95198228b3f9
SRC_DIR="${REPO_ROOT}/build/librashader-src"
OUT_JNI_DIR="${REPO_ROOT}/android/app/src/main/jniLibs/arm64-v8a"
VENDOR_INC_DIR="${REPO_ROOT}/third_party/librashader/include"

# Auto-detect ANDROID_NDK_HOME if unset
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    for candidate in "${ANDROID_HOME:-$HOME/Android/Sdk}"/ndk/*; do
        if [[ -d "${candidate}" ]]; then
            export ANDROID_NDK_HOME="${candidate}"
        fi
    done
fi

if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
    echo "ERROR: ANDROID_NDK_HOME not found. Export ANDROID_NDK_HOME or install NDK under ~/Android/Sdk/ndk/." >&2
    exit 1
fi

echo "Using ANDROID_NDK_HOME=${ANDROID_NDK_HOME}"

if [[ ! -d "${SRC_DIR}/.git" ]]; then
    mkdir -p "$(dirname "${SRC_DIR}")"
    git clone --depth 1 --branch "${LIBRASHADER_TAG}" \
        https://github.com/SnowflakePowered/librashader.git "${SRC_DIR}"
fi

# Only build the reviewed source. Never reset a developer checkout or copy
# unverified headers into the repository.
if [[ "$(git -C "$SRC_DIR" rev-parse HEAD)" != "$LIBRASHADER_COMMIT" ||
      -n "$(git -C "$SRC_DIR" status --porcelain --untracked-files=normal)" ]]; then
    echo "Expected a clean librashader checkout at $LIBRASHADER_COMMIT in $SRC_DIR" >&2
    exit 1
fi
python3 - "$SRC_DIR/Cargo.lock" "$LOCK_SHA256" <<'CHECK'
import hashlib, pathlib, sys
if hashlib.sha256(pathlib.Path(sys.argv[1]).read_bytes()).hexdigest() != sys.argv[2]:
    sys.exit("Unexpected librashader Cargo.lock")
CHECK
for header in librashader.h librashader_ld.h README.md; do
    cmp "$SRC_DIR/include/$header" "$VENDOR_INC_DIR/$header"
done

# Ensure cargo & rustup are on PATH
export PATH="${HOME}/.cargo/bin:${PATH}"

if ! command -v cargo-ndk >/dev/null 2>&1; then
    echo "ERROR: cargo-ndk is not installed. Run: cargo install cargo-ndk" >&2
    exit 1
fi

mkdir -p "${OUT_JNI_DIR}"
pushd "${SRC_DIR}" >/dev/null
# Align ELF PT_LOAD segments to 16 KiB for Android 15+ (API 35+) 16 KB page-size devices
export RUSTFLAGS="${RUSTFLAGS:-} -C link-arg=-Wl,-z,max-page-size=16384"
export RUSTFLAGS="$RUSTFLAGS --remap-path-prefix=$SRC_DIR=librashader --remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=cargo"
export CXXFLAGS_aarch64_linux_android="${CXXFLAGS_aarch64_linux_android:-} -ffile-prefix-map=$HOME=/build"
export CFLAGS_aarch64_linux_android="${CFLAGS_aarch64_linux_android:-} -ffile-prefix-map=$HOME=/build"
cargo ndk \
    -t arm64-v8a \
    --platform 26 \
    -o "${REPO_ROOT}/android/app/src/main/jniLibs" \
    build --locked --release \
    -p librashader-capi \
    --no-default-features \
    --features runtime-opengl
popd >/dev/null

# cargo-ndk emits liblibrashader_capi.so -> also ensure liblibrashader.so matches librashader_ld.h
if [[ -f "${OUT_JNI_DIR}/liblibrashader_capi.so" ]]; then
    mv -f "${OUT_JNI_DIR}/liblibrashader_capi.so" "${OUT_JNI_DIR}/liblibrashader.so"
fi

if [[ ! -f "${OUT_JNI_DIR}/liblibrashader.so" ]]; then
    echo "ERROR: Expected ${OUT_JNI_DIR}/liblibrashader.so not produced!" >&2
    ls -la "${OUT_JNI_DIR}" >&2
    exit 1
fi

# Strip unneeded symbols to keep APK size lean while preserving exported C API symbols
LLVM_STRIP="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
if [[ -x "${LLVM_STRIP}" ]]; then
    "${LLVM_STRIP}" --strip-unneeded "${OUT_JNI_DIR}/liblibrashader.so"
fi

echo "Successfully built ${OUT_JNI_DIR}/liblibrashader.so ($(du -h "${OUT_JNI_DIR}/liblibrashader.so" | cut -f1))"
