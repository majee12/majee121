#!/usr/bin/env bash
# Cross-compiles the bundled userspace (FUSE) filesystem drivers for Android and places them at
#   app/src/main/jniLibs/<abi>/lib<name>.so
# so Android extracts them with the exec bit set. Names must match Drivers.kt.
#
# Usage: ANDROID_NDK_HOME=/path/to/ndk scripts/build-drivers.sh [arm64-v8a|x86_64]
#
# Each driver is built statically against a static libfuse3, so the phone needs nothing extra (only /dev/fuse,
# which Android provides for /sdcard anyway). A driver whose build or flag check fails is skipped with a warning and
# the rest still build: the app just won't offer that filesystem as a fallback.
#
# NOT TESTED in the environment this was written in (no NDK or network there). Pinned tags were chosen from the
# upstream projects; check each one still exists before relying on it.
set -uo pipefail

ABI="${1:-arm64-v8a}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}"
API=24
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/app/src/main/jniLibs/$ABI"
WORK="${WORK:-$ROOT/build-drivers}"
JOBS="$(nproc 2>/dev/null || echo 2)"

case "$ABI" in
  arm64-v8a) TRIPLE=aarch64-linux-android ;;
  x86_64)    TRIPLE=x86_64-linux-android ;;
  *) echo "unsupported ABI $ABI"; exit 1 ;;
esac
[ -n "$NDK" ] || { echo "Set ANDROID_NDK_HOME"; exit 1; }
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$BIN/${TRIPLE}${API}-clang"
CXX="$BIN/${TRIPLE}${API}-clang++"
AR="$BIN/llvm-ar"; RANLIB="$BIN/llvm-ranlib"; STRIP="$BIN/llvm-strip"
PREFIX="$WORK/prefix-$ABI"
mkdir -p "$WORK" "$OUT" "$PREFIX"

export CC CXX AR RANLIB
export CFLAGS="-fPIE -fPIC -O2" LDFLAGS="-static-libgcc"
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig"

fetch() { # url dir
  [ -d "$2" ] || { git clone --depth 1 --branch "$3" "$1" "$2" || return 1; }
}

# Every driver must show the mount flags it's given in its own --help output, or it is dropped.
check_flags() { # binary flag...
  local bin="$1"; shift
  local help; help="$("$bin" --help 2>&1 || true)"
  for f in "$@"; do
    grep -q -- "$f" <<<"$help" || { echo "::warning::$(basename "$bin") does not list '$f'; not bundled"; return 1; }
  done
}

install_lib() { # built-binary libname
  "$STRIP" --strip-unneeded "$1" 2>/dev/null
  cp "$1" "$OUT/$2" && chmod 755 "$OUT/$2" && echo "bundled $2"
}

# --- static libfuse3 (shared by every FUSE driver below)
build_fuse3() {
  [ -f "$PREFIX/lib/libfuse3.a" ] && return 0
  fetch https://github.com/libfuse/libfuse.git fuse-3.16.2 "$WORK/libfuse" || return 1
  ( cd "$WORK/libfuse" && rm -rf build && mkdir build && cd build
    meson setup .. --default-library=static --prefix="$PREFIX" \
      -Dexamples=false -Dutils=false -Dtests=false \
      --cross-file <(printf "[host_machine]\nsystem='android'\ncpu_family='%s'\ncpu='%s'\nendian='little'\n[binaries]\nc='%s'\ncpp='%s'\nar='%s'\nstrip='%s'\n" \
        "${ABI%%-*}" "${TRIPLE%%-*}" "$CC" "$CXX" "$AR" "$STRIP") \
      && ninja -j"$JOBS" && ninja install ) >"$WORK/fuse3.log" 2>&1
}

# --- imgview: exposes an image byte range as a file, so drivers work without a kernel loop device (our own C, native/)
build_imgview() {
  local src="$ROOT/native/imgview/imgview.c"
  [ -f "$src" ] || return 1
  "$CC" $CFLAGS -Wall -Wextra -I"$PREFIX/include/fuse3" "$src" -o "$WORK/imgview" -static -L"$PREFIX/lib" -lfuse3 -lpthread -ldl \
    >"$WORK/imgview.log" 2>&1 || return 1
  check_flags "$WORK/imgview" "usage" && install_lib "$WORK/imgview" libimgview.so
}

# --- ntfs-3g (FUSE): flags checked: -o ro, windows_names
build_ntfs3g() {
  fetch https://github.com/tuxera/ntfs-3g.git 2022.10.3 "$WORK/ntfs-3g" || return 1
  ( cd "$WORK/ntfs-3g" && ./autogen.sh && ./configure --host="$TRIPLE" --prefix="$PREFIX" \
      --disable-shared --enable-static --disable-ntfsprogs --disable-plugins --with-fuse=external \
      CPPFLAGS="-I$PREFIX/include/fuse3" LDFLAGS="-L$PREFIX/lib" \
    && make -j"$JOBS" && make -C src ntfs-3g ) >"$WORK/ntfs3g.log" 2>&1 || return 1
  check_flags "$WORK/ntfs-3g/src/ntfs-3g" "windows_names" && install_lib "$WORK/ntfs-3g/src/ntfs-3g" libntfs3g.so
}

# --- e2fsprogs' fuse2fs (ext2/3/4): flags checked: -o ro
build_fuse2fs() {
  fetch https://github.com/tytso/e2fsprogs.git v1.47.1 "$WORK/e2fsprogs" || return 1
  ( cd "$WORK/e2fsprogs" && mkdir -p build && cd build && ../configure --host="$TRIPLE" --enable-fuse2fs \
      --disable-shared --enable-static --disable-uuidd --disable-defrag --disable-fsck --disable-libblkid \
      CPPFLAGS="-I$PREFIX/include/fuse3" LDFLAGS="-static -L$PREFIX/lib" \
    && make -j"$JOBS" && make -C misc fuse2fs ) >"$WORK/fuse2fs.log" 2>&1 || return 1
  check_flags "$WORK/e2fsprogs/build/misc/fuse2fs" "-o" && install_lib "$WORK/e2fsprogs/build/misc/fuse2fs" libfuse2fs.so
}

# --- exFAT (relan/exfat, FUSE): flags checked: -o ro
build_exfat() {
  fetch https://github.com/relan/exfat.git v1.4.0 "$WORK/exfat" || return 1
  ( cd "$WORK/exfat" && scons CC="$CC" CFLAGS="-I$PREFIX/include/fuse3" LINKFLAGS="-static -L$PREFIX/lib -lfuse3 -lpthread" \
      >"$WORK/exfat.log" 2>&1 ) || return 1
  check_flags "$WORK/exfat/dump/mount.exfat-fuse" "-o" && install_lib "$WORK/exfat/dump/mount.exfat-fuse" libexfatfuse.so
}

# --- HFS+ (hfsfuse) and APFS (apfs-fuse): built best-effort; both are read-only projects.
build_hfsfuse() {
  fetch https://github.com/0x09/hfsfuse.git master "$WORK/hfsfuse" || return 1
  ( cd "$WORK/hfsfuse" && make CC="$CC" CFLAGS="$CFLAGS -I$PREFIX/include/fuse3" LDFLAGS="-static -L$PREFIX/lib" ) >"$WORK/hfsfuse.log" 2>&1 || return 1
  check_flags "$WORK/hfsfuse/hfsfuse" "-o" && install_lib "$WORK/hfsfuse/hfsfuse" libhfsfuse.so
}
build_apfsfuse() {
  fetch https://github.com/sgan81/apfs-fuse.git master "$WORK/apfs-fuse" || return 1
  ( cd "$WORK/apfs-fuse" && rm -rf build && mkdir build && cd build && cmake .. \
      -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$ABI" -DANDROID_PLATFORM="android-$API" \
      -DCMAKE_EXE_LINKER_FLAGS="-static -L$PREFIX/lib" -DCMAKE_PREFIX_PATH="$PREFIX" \
    && make -j"$JOBS" ) >"$WORK/apfs.log" 2>&1 || return 1
  local bin; bin="$(find "$WORK/apfs-fuse/build" -maxdepth 1 -name apfs-fuse -type f | head -1)"
  [ -n "$bin" ] && check_flags "$bin" "-o" && install_lib "$bin" libapfsfuse.so
}

# --- mkntfs (ntfsprogs, from the same ntfs-3g tree): formats NTFS images for Windows To Go (flags checked: label)
build_mkntfs() {
  fetch https://github.com/tuxera/ntfs-3g.git 2022.10.3 "$WORK/ntfs-3g-mk" || return 1
  ( cd "$WORK/ntfs-3g-mk" && ./autogen.sh && ./configure --host="$TRIPLE" --prefix="$PREFIX" \
      --disable-shared --enable-static --disable-plugins --without-fuse \
      CPPFLAGS="-I$PREFIX/include/fuse3" LDFLAGS="-static -L$PREFIX/lib" \
    && make -j"$JOBS" && make -C ntfsprogs mkntfs ) >"$WORK/mkntfs.log" 2>&1 || return 1
  check_flags "$WORK/ntfs-3g-mk/ntfsprogs/mkntfs" "label" && install_lib "$WORK/ntfs-3g-mk/ntfsprogs/mkntfs" libmkntfs.so
}

build_fuse3 || { echo "::warning::libfuse3 failed to build (see $WORK/fuse3.log); FUSE drivers skipped"; exit 0; }
for d in build_imgview build_ntfs3g build_mkntfs build_fuse2fs build_exfat build_hfsfuse build_apfsfuse; do
  $d || echo "::warning::$d failed (see $WORK/*.log); skipped"
done
echo "bundled drivers for $ABI:"; ls -1 "$OUT" 2>/dev/null || true
exit 0
