#!/usr/bin/env bash
# Linux/macOS-Gegenstück zu build-rust.ps1: baut die native Bibliothek und die APK.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODE="${1:-debug}"
ABIS="${ABIS:-arm64-v8a x86_64}"

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/29.0.14206865}"
# Slint-Android-Backend: android.jar explizit setzen; cargo-ndk nutzt sonst eine nicht installierte API-Stufe.
export ANDROID_JAR="${ANDROID_JAR:-$ANDROID_HOME/platforms/android-35/android.jar}"
export PATH="$HOME/.cargo/bin:$PATH"

read -r -a ABI_LIST <<< "$ABIS"
CARGO_TARGETS=()
for abi in "${ABI_LIST[@]}"; do
    CARGO_TARGETS+=(-t "$abi")
done

BUILD_OUT="$ROOT/rust/target/jniLibs-output"
rm -rf "$BUILD_OUT"

(cd "$ROOT/rust" && cargo ndk "${CARGO_TARGETS[@]}" -o "$BUILD_OUT" build --release)

for abi in "${ABI_LIST[@]}"; do
    if [ ! -f "$BUILD_OUT/$abi/libklang_offline_rust.so" ]; then
        echo "Native Bibliothek für ABI '$abi' fehlt unter $BUILD_OUT/$abi" >&2
        exit 1
    fi
done

for abi in "${ABI_LIST[@]}"; do
    mkdir -p "$ROOT/app/src/main/jniLibs/$abi"
    cp -f "$BUILD_OUT/$abi/"*.so "$ROOT/app/src/main/jniLibs/$abi/"
done
echo "Native Bibliotheken für ${ABI_LIST[*]} nach app/src/main/jniLibs kopiert."

if [ "$MODE" = "release" ]; then
    "$ROOT/gradlew" -p "$ROOT" assembleRelease
else
    "$ROOT/gradlew" -p "$ROOT" assembleDebug
fi
