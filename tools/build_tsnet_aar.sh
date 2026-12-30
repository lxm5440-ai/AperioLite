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

# Newer Go releases require gomobile's gobind tool to be declared in the
# module tool graph; otherwise gomobile bind exits with "missing
# golang.org/x/mobile dependency" even when gomobile itself is installed.
echo "Registering gomobile gobind tool dependency..."
go get -tool golang.org/x/mobile/cmd/gobind

echo "Binding arm64 AAR -> $OUT_AAR"
# Verify Android Funnel certificate route and ACME feature are linked.
if ! GOOS=android GOARCH=arm64 go list -f '{{.GoFiles}}' . | grep -q 'localapi_cert_android.go'; then
  echo "ERROR: missing Android LocalAPI cert route required by tsnet.ListenFunnel" >&2
  exit 1
fi
if ! GOOS=android GOARCH=arm64 go list -deps . | grep -qx 'tailscale.com/feature/acme'; then
  echo "ERROR: missing tailscale.com/feature/acme" >&2
  exit 1
fi
if ! GOOS=android GOARCH=arm64 go list -deps . | grep -qx 'tailscale.com/feature/androidbin'; then
  echo "ERROR: missing official Android userspace networking fallback" >&2
  exit 1
fi

gomobile bind -target=android/arm64 -androidapi=28 -ldflags="-s -w" -o "$OUT_AAR" .

echo "Built $OUT_AAR ($(du -h "$OUT_AAR" | cut -f1))"
