#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
JNI_OUT="$REPO_ROOT/app/src/main/jniLibs"
UNIFFI_KOTLIN_OUT="$REPO_ROOT/app/src/main/java"

cd "$SCRIPT_DIR"

echo "[cadence-core] Building 16 KB-aligned Android native libraries (NDK r28+)..."
cargo ndk \
  -t arm64-linux-android \
  -t armeabi-v7a \
  -p 28 \
  -o "$JNI_OUT" \
  build --release -p cadence-core

HOST_LIB="$SCRIPT_DIR/target/release/libcadence_core.so"
cargo build --release -p cadence-core

echo "[cadence-core] Generating UniFFI Kotlin bindings..."
TARGET_LIB="$JNI_OUT/arm64-v8a/libcadence_core.so"
cargo run --bin uniffi-bindgen -- generate \
  --library "$TARGET_LIB" \
  --language kotlin \
  --out-dir "$UNIFFI_KOTLIN_OUT"

echo "[cadence-core] Verifying 16 KB ELF LOAD alignment..."
READELF_BIN="${LLVM_READELF:-readelf}"
for abi in arm64-v8a armeabi-v7a; do
  SO_FILE="$JNI_OUT/$abi/libcadence_core.so"
  if [[ ! -f "$SO_FILE" ]]; then
    echo "ERROR: Missing $SO_FILE" >&2
    exit 1
  fi
  echo "Checking $SO_FILE"
  "$READELF_BIN" -l "$SO_FILE" | awk '
    /LOAD/ {
      align = $NF
      if (strtonum(align) < 16384) {
        printf("ERROR: LOAD segment alignment %s < 0x4000 (16384)\n", align) > "/dev/stderr"
        exit 1
      }
    }
  '
done

echo "[cadence-core] Done. Native libs and UniFFI bindings ready."
