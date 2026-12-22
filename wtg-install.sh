#!/usr/bin/env bash
# wtg-install.sh: installs Windows onto a whole disk (USB drive or image file) so it boots on any UEFI PC.
#
#   Layout: GPT, 200 MiB EFI System | 16 MiB Microsoft reserved | rest NTFS (Windows)
#   Steps:  1 partition  2 format  3 apply image  4 boot files  5 BCD  6 portable-mode registry
#
# Usage:  wtg-install.sh --src DIR --target DEV_OR_FILE --index N [--label NAME] [--bcd-template FILE] [--yes]
#   --src          extracted Windows ISO (has sources/, efi/, bootmgr.efi)
#   --target       /dev/sdX (whole disk, destroys it) or a file path (created at --size-gb)
#   --index        edition number from:  wimlib-imagex info DIR/sources/install.wim
#   --bcd-template BCD hive exported from a Windows To Go drive that already boots (see README in the plan)
#   --yes          actually write. Without it the script only prints the plan (dry run).
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
[ -f "$SCRIPT_DIR/tools/env.sh" ] && . "$SCRIPT_DIR/tools/env.sh"

SRC=""; TARGET=""; INDEX=""; LABEL="WINTOGO"; BCD_TPL=""; SIZE_GB=64; YES=0
while [ $# -gt 0 ]; do
  case "$1" in
    --src) SRC="$2"; shift 2 ;;
    --target) TARGET="$2"; shift 2 ;;
    --index) INDEX="$2"; shift 2 ;;
    --label) LABEL="$2"; shift 2 ;;
    --bcd-template) BCD_TPL="$2"; shift 2 ;;
    --size-gb) SIZE_GB="$2"; shift 2 ;;
    --yes) YES=1; shift ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done
[ -n "$SRC" ] && [ -n "$TARGET" ] && [ -n "$INDEX" ] || { sed -n '3,12p' "$0"; exit 2; }

WIM="$SRC/sources/install.wim"; ESD="$SRC/sources/install.esd"
[ -f "$WIM" ] || [ -f "$ESD" ] || { echo "no sources/install.wim or install.esd in $SRC" >&2; exit 1; }
[ -f "$SRC/efi/boot/bootx64.efi" ] || { echo "no efi/boot/bootx64.efi in $SRC: this ISO has no UEFI boot" >&2; exit 1; }
IMG="$WIM"; [ -f "$IMG" ] || IMG="$ESD"
for t in sgdisk mkfs.vfat mkntfs wimlib-imagex hivexsh; do
  command -v "$t" >/dev/null 2>&1 || { echo "missing tool: $t (bundle it, see build-drivers.sh)" >&2; exit 1; }
done

MNT_ESP=/mnt/wtg-esp; MNT_WIN=/mnt/wtg-win
LOOP=""

run() { # every disk-changing command goes through here
  echo "+ $*"
  [ "$YES" -eq 1 ] && "$@"
  return 0
}

# ---- target: a whole disk, or a file we create and attach as a loop device
if [ -b "$TARGET" ]; then
  DISK="$TARGET"
else
  echo "+ create image $TARGET (${SIZE_GB} GB, sparse)"
  [ "$YES" -eq 1 ] && { truncate -s "${SIZE_GB}G" "$TARGET"; LOOP=$(losetup -f --show "$TARGET"); }
  DISK="${LOOP:-$TARGET}"
fi

cleanup() {
  mountpoint -q "$MNT_WIN" 2>/dev/null && umount "$MNT_WIN" || true
  mountpoint -q "$MNT_ESP" 2>/dev/null && umount "$MNT_ESP" || true
  [ -n "$LOOP" ] && losetup -d "$LOOP" 2>/dev/null || true
}
trap cleanup EXIT

# ---- 1. partition: GPT with ESP, MSR, and NTFS filling the rest
run sgdisk --zap-all "$DISK"
run sgdisk -n 1:2048:+200M -t 1:EF00 -c 1:EFI "$DISK"
run sgdisk -n 2:0:+16M -t 2:0C01 -c 2:MSR "$DISK"
run sgdisk -n 3:0:0 -t 3:0700 -c 3:"$LABEL" "$DISK"
run partprobe "$DISK"
P() { case "$DISK" in *[0-9]) echo "${DISK}p$1" ;; *) echo "${DISK}$1" ;; esac; }
ESP_DEV=$(P 1); WIN_DEV=$(P 3)

# ---- 2. format
run mkfs.vfat -F 32 -n WTG_EFI "$ESP_DEV"
run mkntfs -F -Q -L "$LABEL" "$WIN_DEV"

# ---- 3. apply the chosen Windows edition straight into the NTFS partition
run mkdir -p "$MNT_WIN" "$MNT_ESP"
run mount -t ntfs3 "$WIN_DEV" "$MNT_WIN"
run wimlib-imagex apply "$IMG" "$INDEX" "$MNT_WIN"

# ---- 4. UEFI boot files on the EFI partition
run mount -t vfat "$ESP_DEV" "$MNT_ESP"
run mkdir -p "$MNT_ESP/EFI/Boot" "$MNT_ESP/EFI/Microsoft/Boot"
run cp "$SRC/efi/boot/bootx64.efi" "$MNT_ESP/EFI/Boot/bootx64.efi"
run cp "$SRC/efi/microsoft/boot/"*.efi "$MNT_ESP/EFI/Microsoft/Boot/" 2>/dev/null || true
run cp -r "$SRC/efi/microsoft/boot/fonts" "$MNT_ESP/EFI/Microsoft/Boot/" 2>/dev/null || true

# ---- 5. boot configuration: the BCD must point at the NTFS partition
#      A BCD from a known-good Windows To Go drive is the safe starting point. Editing it is the riskiest step;
#      see the test plan. The template's device entries are rewritten to this drive's Windows partition.
if [ -n "$BCD_TPL" ]; then
  [ -f "$SCRIPT_DIR/bcd-retarget.hsh" ] || { echo "bcd-retarget.hsh is missing: refusing to write an unverified BCD" >&2; exit 1; }
  run cp "$BCD_TPL" "$MNT_ESP/EFI/Microsoft/Boot/BCD"
  run hivexsh -w -f "$SCRIPT_DIR/bcd-retarget.hsh" "$MNT_ESP/EFI/Microsoft/Boot/BCD"
else
  echo "! no --bcd-template given: the drive will NOT boot until a BCD is provided (step 5 skipped)" >&2
fi

# ---- 6. portable mode: Windows treats the drive as removable, and doesn't keep state on the host
run mkdir -p "$MNT_WIN/Windows/System32/config"
[ -f "$SCRIPT_DIR/portable-registry.hsh" ] || { echo "portable-registry.hsh is missing" >&2; exit 1; }
run hivexsh -w -f "$SCRIPT_DIR/portable-registry.hsh" "$MNT_WIN/Windows/System32/config/SYSTEM"

run sync
echo "done. Disk: $DISK  (dry run: nothing was written; add --yes to write)"
