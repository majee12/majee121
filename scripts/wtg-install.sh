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
for t in sgdisk mkfs.vfat mkntfs wimlib-imagex hivexregedit python3; do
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
  case "$(lsblk -dno TYPE "$DISK")" in disk|loop) ;; *) echo "$DISK is not a whole disk" >&2; exit 1 ;; esac
  if lsblk -nro MOUNTPOINT "$DISK" | grep -q .; then echo "$DISK is in use (mounted or swap)" >&2; exit 1; fi
else
  case "$TARGET" in /dev/*) echo "$TARGET is not a block device" >&2; exit 1 ;; esac
  echo "+ create image $TARGET (${SIZE_GB} GB, sparse)"
  [ "$YES" -eq 1 ] && { truncate -s "${SIZE_GB}G" "$TARGET"; LOOP=$(losetup -fP --show "$TARGET"); }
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

# ---- 3. apply to the unmounted partition: wimlib's NTFS mode keeps ACLs, short names and reparse points
run wimlib-imagex apply "$IMG" "$INDEX" "$WIN_DEV"
run mkdir -p "$MNT_WIN" "$MNT_ESP"
run mount -t ntfs3 "$WIN_DEV" "$MNT_WIN"

# ---- 4. UEFI boot files, taken from the applied Windows (the ISO has no bootmgfw.efi)
run mount -t vfat "$ESP_DEV" "$MNT_ESP"
run mkdir -p "$MNT_ESP/EFI/Boot" "$MNT_ESP/EFI/Microsoft/Boot"
run cp "$MNT_WIN/Windows/Boot/EFI/bootmgfw.efi" "$MNT_ESP/EFI/Boot/bootx64.efi"
run cp "$MNT_WIN/Windows/Boot/EFI/bootmgfw.efi" "$MNT_ESP/EFI/Microsoft/Boot/bootmgfw.efi"
run cp -r "$MNT_WIN/Windows/Boot/Fonts" "$MNT_ESP/EFI/Microsoft/Boot/Fonts"

# ---- 5. boot configuration: the BCD must point at the NTFS partition
#      A BCD from a known-good Windows To Go drive is the safe starting point. Editing it is the riskiest step;
#      see the test plan. The template's device entries are rewritten to this drive's Windows partition.
if [ -n "$BCD_TPL" ]; then
  [ -f "$SCRIPT_DIR/bcd-retarget.py" ] || { echo "bcd-retarget.py is missing: refusing to write an unverified BCD" >&2; exit 1; }
  run cp "$BCD_TPL" "$MNT_ESP/EFI/Microsoft/Boot/BCD"
  run python3 "$SCRIPT_DIR/bcd-retarget.py" "$MNT_ESP/EFI/Microsoft/Boot/BCD" "$DISK"
else
  # No template: generate the store for this drive's own disk and partition GUIDs.
  guid_of() { sgdisk "$@" "$DISK" | awk -F': ' '/unique GUID|Disk identifier/ { split($2, a, " "); print a[1]; exit }'; }
  if [ "$YES" -eq 1 ]; then
    command -v gcc >/dev/null || { echo "gcc is needed to build mkbcd" >&2; exit 1; }
    MKBCD="$(mktemp)"
    gcc -O2 -o "$MKBCD" "$SCRIPT_DIR/../native/mkbcd/mkbcd.c"
    "$MKBCD" "$MNT_ESP/EFI/Microsoft/Boot/BCD" "$(guid_of -p)" "$(guid_of -i 1)" "$(guid_of -i 3)"
    rm -f "$MKBCD"
  else
    echo "+ mkbcd $MNT_ESP/EFI/Microsoft/Boot/BCD <disk guid> <EFI guid> <Windows guid>"
  fi
fi

# ---- 6. portable mode: Windows treats the drive as removable, and doesn't keep state on the host
# hivexregedit --merge changes only the named value. (hivexsh "setval" would delete every other value in the key.)
[ -f "$SCRIPT_DIR/portable-registry.reg" ] || { echo "portable-registry.reg is missing" >&2; exit 1; }
run hivexregedit --merge --prefix 'HKEY_LOCAL_MACHINE\SYSTEM' "$MNT_WIN/Windows/System32/config/SYSTEM" "$SCRIPT_DIR/portable-registry.reg"

run sync
if [ "$YES" -eq 1 ]; then echo "done. Disk: $DISK"; else echo "dry run: nothing was written; add --yes to write"; fi
