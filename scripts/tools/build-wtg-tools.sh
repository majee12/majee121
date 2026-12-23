#!/usr/bin/env bash
# Installs and verifies the tools wtg-install.sh needs on a Linux test machine.
#   sgdisk        gdisk package       partition table
#   mkfs.vfat     dosfstools          EFI FAT32 partition
#   wimlib-imagex wimtools            applies install.wim / install.esd
#   hivexsh       libhivex-bin        edits the BCD hive
#   hivexregedit  libwin-hivex-perl   merges values into the SYSTEM hive
#   mkntfs        ntfs-3g             NTFS partition
#
# Usage:  sudo scripts/tools/build-wtg-tools.sh          (install on Ubuntu/Debian, then verify)
#         scripts/tools/build-wtg-tools.sh --check       (verify only)
set -uo pipefail

PKGS="gdisk dosfstools wimtools libhivex-bin libwin-hivex-perl python3 ntfs-3g parted util-linux"
declare -A TOOL_PKG=( [sgdisk]=gdisk [mkfs.vfat]=dosfstools [wimlib-imagex]=wimtools [hivexsh]=libhivex-bin [hivexregedit]=libwin-hivex-perl [python3]=python3 [mkntfs]=ntfs-3g )

if [ "${1:-}" != "--check" ]; then
  [ "$(id -u)" -eq 0 ] || { echo "run with sudo to install packages"; exit 1; }
  command -v apt-get >/dev/null || { echo "this installer needs apt (Ubuntu/Debian). Use --check on other systems."; exit 1; }
  apt-get update -y && apt-get install -y $PKGS || { echo "apt install failed"; exit 1; }
fi

missing=0
for t in sgdisk mkfs.vfat wimlib-imagex hivexsh hivexregedit python3 mkntfs; do
  if p=$(command -v "$t"); then
    v=$("$t" --version 2>&1 | head -n 1 | cut -c1-70)
    [ -n "$v" ] || v="(no version output)"
    printf "  ok       %-14s %s\n" "$t" "$v"
  else
    printf "  MISSING  %-14s (package: %s)\n" "$t" "${TOOL_PKG[$t]}"; missing=1
  fi
done
[ "$missing" -eq 0 ] && echo "all tools present" || { echo "some tools are missing"; exit 1; }
