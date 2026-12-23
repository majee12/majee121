# Windows to disk: plan and test steps

Script: `scripts/wtg-install.sh`. Dry run by default (prints every command); `--yes` writes.

## What each step needs
| Step | Tool | Status |
|---|---|---|
| 1 partition (GPT: EFI 200 MiB, MSR 16 MiB, NTFS rest) | sgdisk | scripted |
| 2 format | mkfs.vfat, mkntfs | scripted |
| 3 apply edition | wimlib-imagex (reads .wim and .esd) | scripted |
| 4 UEFI boot files | copy from the applied Windows | scripted |
| 5 BCD | bcd-retarget.py + a reference BCD | logic tested on made-up data only; not on a real BCD |
| 6 portable mode | hivexregedit | not tested on a real hive |

## Test ladder (do these in order, stop at the first failure)
1. Dry run on a folder with `sources/install.wim` and `efi/boot/bootx64.efi`. Read the plan.
2. Image file, `--target test.img --size-gb 32 --yes`. Check with `gdisk -l test.img`: three partitions, names as above.
3. `ntfsinfo -m` on the NTFS partition: clean volume.
4. Apply only (skip 4 to 6). Mount the NTFS and confirm `Windows/System32` exists.
5. Boot a PC from the EFI partition of the image. Only after step 4 passes.
6. Boot the real drive on a second PC with Secure Boot off, then on.

## Known risks
- The BCD (step 5) decides whether the drive boots. A wrong device GUID makes a black screen.
- Portable mode (step 6) needs the exact value names, verified against a working Windows To Go drive.
- The script does not use bcdboot: it only runs on Windows. The BCD must come from a drive that already boots.
