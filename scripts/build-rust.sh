#!/usr/bin/env bash
# Cross-compiles the Rust core (crates/term-core) for every Android ABI the app
# ships and drops libterm_core.so into app/src/main/jniLibs, where the Android
# plugin picks it up. Gradle builds the same library through cargo-ndk; this
# script is the offline/manual path and must stay in sync with abiFilters.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/android-sdk}}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$NDK" ]]; then
    for candidate in "$SDK"/ndk/*; do
        [[ -d "$candidate" ]] && NDK="$candidate"
    done
fi
[[ -d "$NDK" ]] || { echo "ANDROID_NDK_HOME is not set and no NDK was found" >&2; exit 1; }

API="${ANDROID_API_LEVEL:-26}"
HOST_TAG="linux-x86_64"
[[ "$(uname -s)" == "Darwin" ]] && HOST_TAG="darwin-x86_64"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
OUT="$ROOT/android/app/src/main/jniLibs"
CARGO="${CARGO:-$HOME/.cargo/bin/cargo}"
[[ -x "$CARGO" ]] || CARGO=cargo

build() {
    local abi="$1" target="$2" clang="$3"
    local upper="${target^^}"
    upper="${upper//-/_}"
    echo ">> $abi ($target)"
    (
        cd "$ROOT"
        # Target names contain dashes, so the per-target variables are passed
        # through `env` instead of `export`.
        env \
            "CARGO_TARGET_${upper}_LINKER=$TOOLCHAIN/$clang" \
            "CC_${target}=$TOOLCHAIN/$clang" \
            "AR_${target}=$TOOLCHAIN/llvm-ar" \
            "RANLIB_${target}=$TOOLCHAIN/llvm-ranlib" \
            "$CARGO" build --release --target "$target" -p term-core --features jni-api
    )
    mkdir -p "$OUT/$abi"
    cp "$ROOT/target/$target/release/libterm_core.so" "$OUT/$abi/libterm_core.so"
}

build arm64-v8a aarch64-linux-android "aarch64-linux-android$API-clang"
build x86_64 x86_64-linux-android "x86_64-linux-android$API-clang"

echo "Rust libraries installed into $OUT"
