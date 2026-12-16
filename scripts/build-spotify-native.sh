#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
MODULE="$ROOT/import-streaming"
SDK_DIR=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$(sed -n 's/^sdk.dir=//p' "$ROOT/local.properties")}}
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  NDK_DIR=$(find "$SDK_DIR/ndk" -mindepth 1 -maxdepth 1 -type d | sort | tail -1)
  export ANDROID_NDK_HOME="$NDK_DIR"
fi
export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
export CARGO_HOME=${AHOY_CARGO_HOME:-"$ROOT/build/cargo-home"}
export CARGO_TARGET_DIR="$MODULE/build/rust-target"
export RUSTFLAGS="${RUSTFLAGS:-} -C link-arg=-Wl,-z,max-page-size=16384"

cd "$MODULE/rust/spotify"
# Upstream calls exit(1) for non-Premium accounts. Never let an account error kill the app process.
CORE_SESSION=$(find "$CARGO_HOME/registry/src" -path '*/librespot-core-0.8.0/src/session.rs' | head -1)
if [[ -n "$CORE_SESSION" ]] && grep -q 'exit(1);' "$CORE_SESSION"; then
  python3 - "$CORE_SESSION" <<'PY'
from pathlib import Path
import sys
path = Path(sys.argv[1])
text = path.read_text()
path.write_text(text.replace("exit(1);", "return;"))
PY
fi
cargo ndk -t arm64-v8a -t x86_64 -o "$MODULE/build/spotify-jni" build --release
