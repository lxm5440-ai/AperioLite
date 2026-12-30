#!/usr/bin/env bash
set -euo pipefail

# Builds app/libs/ap_tsnet.aar (arm64-v8a) from tsnet_bridge/ using gomobile.
# Requirements: Go 1.23+, Android SDK + NDK, internet access for Go module download.

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
BRIDGE_DIR="$ROOT_DIR/tsnet_bridge"
OUT_AAR="$ROOT_DIR/app/libs/ap_tsnet.aar"

mkdir -p "$ROOT_DIR/app/libs"

export PATH="$(go env GOPATH)/bin:$PATH"

if ! command -v gomobile >/dev/null 2>&1; then
  echo "Installing gomobile..."
  go install golang.org/x/mobile/cmd/gomobile@latest
fi

echo "Initializing gomobile..."
gomobile init

echo "Tidying tsnet_bridge Go module..."
cd "$BRIDGE_DIR"
go mod tidy

echo "Binding arm64 AAR -> $OUT_AAR"
gomobile bind -target=android/arm64 -androidapi=28 -ldflags="-s -w" -o "$OUT_AAR" .

echo "Built $OUT_AAR ($(du -h "$OUT_AAR" | cut -f1))"
