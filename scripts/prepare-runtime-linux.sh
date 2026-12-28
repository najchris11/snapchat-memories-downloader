#!/bin/bash
# Bundles ExifTool for the Linux installer, from the archive already committed for macOS.
#
# ExifTool is platform-independent Perl run by the system perl, so the same archive works on
# both. This used to download it during each release, until upstream removed that version and
# no Linux installer could be built.
#
# FFmpeg is intentionally NOT bundled on Linux. A binary copied from apt is dynamically linked
# and fails on machines that don't already have ffmpeg's shared libraries, which are exactly
# the machines a bundled fallback would exist for. The app finds ffmpeg on the PATH instead,
# and the Settings screen tells users to install it with their package manager.
set -euo pipefail

BIN_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/composeApp/src/desktopMain/resources/bin"
# archiveSha256 of darwin-arm64/exiftool.zip in bin/manifest.json. ShippedToolManifestTest
# keeps the two in step.
EXIFTOOL_ZIP_SHA256="7f55823916066217b9e885796cc7213746c6841015f6caf9495bae88a17baa01"

echo "$EXIFTOOL_ZIP_SHA256  $BIN_DIR/darwin-arm64/exiftool.zip" | sha256sum --check --quiet
mkdir -p "$BIN_DIR/linux-x64"
cp "$BIN_DIR/darwin-arm64/exiftool.zip" "$BIN_DIR/linux-x64/exiftool.zip"
echo "Linux ExifTool bundled. FFmpeg comes from the system PATH on Linux."
