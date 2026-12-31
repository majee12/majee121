#!/bin/sh
# addapfs.sh KERNEL_TREE APFS_SRC : adds linux-apfs-rw (https://github.com/linux-apfs/linux-apfs-rw, GPL-2.0) as fs/apfs
set -e
k="$1"; a="$2"
rm -rf "$k/fs/apfs"; cp -r "$a" "$k/fs/apfs"
( cd "$k/fs/apfs" && sh ./genver.sh )
{ echo 'obj-$(CONFIG_APFS_FS) += apfs.o'; awk '/^apfs-y/{p=1} p{print; if ($0 !~ /\\$/) p=0}' "$a/Makefile"; } >"$k/fs/apfs/Makefile"
printf 'config APFS_FS\n\ttristate "Apple APFS"\n\tselect ZLIB_INFLATE\n\tselect CRC32\n\tselect NLS\n' >"$k/fs/apfs/Kconfig"
grep -q fs/apfs/Kconfig "$k/fs/Kconfig" || sed -i 's|^source "fs/hfsplus/Kconfig"|&\nsource "fs/apfs/Kconfig"|' "$k/fs/Kconfig"
grep -q 'fs/apfs/Kconfig' "$k/fs/Kconfig"
grep -q 'CONFIG_APFS_FS' "$k/fs/Makefile" || echo 'obj-$(CONFIG_APFS_FS) += apfs/' >>"$k/fs/Makefile"
