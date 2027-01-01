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
# One folder per ABI: shared source trees would reuse the other architecture's objects and overwrite its logs.
WORK="${WORK:-$ROOT/build-drivers}/$ABI"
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

# fetch URL REF DIR: shallow-clones one tag or branch into DIR (a partial clone from a failed run is removed first).
fetch() {
  local url="$1" ref="$2" dir="$3"
  if [ ! -d "$dir/.git" ]; then
    rm -rf "$dir"
    git clone --depth 1 --branch "$ref" "$url" "$dir" || return 1
  fi
}

# Every driver must show the mount flags it's given in its own --help output, or it is dropped.
check_flags() { # binary flag...
  local bin="$1"; shift
  local help rc=0; help="$("$bin" --help 2>&1)" || rc=$?
  # 126/127: the build host can't run it (arm64 on an x86_64 runner). Search the binary's own strings instead.
  if [ "$rc" -eq 126 ] || [ "$rc" -eq 127 ]; then help=""; fi
  for f in "$@"; do
    grep -q -- "$f" <<<"$help" || { [ -z "$help" ] && grep -aq -- "$f" "$bin"; } || { echo "::warning::$(basename "$bin") does not list '$f'; not bundled"; return 1; }
  done
}

install_lib() { # built-binary libname
  "$STRIP" --strip-unneeded "$1" 2>/dev/null
  cp "$1" "$OUT/$2" && chmod 755 "$OUT/$2" && echo "bundled $2"
}

# --- static libfuse3 (shared by every FUSE driver below)
# Meson needs a real cross file on disk and a CPU family name it recognises (aarch64, not arm64).
case "$ABI" in
  arm64-v8a) CPU=aarch64 ;;
  x86_64)    CPU=x86_64 ;;
esac
write_cross() {
  cat >"$WORK/cross-$ABI.txt" <<CROSS
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
strip = '$STRIP'

[host_machine]
# Android runs the Linux kernel; libfuse selects its Linux mount code (not mount_bsd.c) only for 'linux'.
system = 'linux'
cpu_family = '$CPU'
cpu = '$CPU'
endian = 'little'

[built-in options]
c_args = ['-I$WORK', '-include', '$WORK/android_compat.h']
c_link_args = ['-L$PREFIX/lib']
CROSS
}

# Bionic has no separate librt (its realtime calls live in libc since API 21), but libfuse asks the linker for -lrt.
# An empty librt.a satisfies that lookup; the real functions come from libc.
# Bionic has no pthread_cancel or pthread_setcancelstate, but libfuse uses both. This header is force-included
# into the libfuse build only (Android defines __ANDROID__). Cancellation is a signal that makes the thread exit.
# EXPERIMENTAL: untested against a real device; threads blocked in a syscall may take a moment to exit.
write_compat_header() {
  # mount_bsd.c includes an autotools config.h that the meson build never creates (it is only used on BSD).
  : >"$WORK/config.h"
  cat >"$WORK/android_compat.h" <<'COMPAT'
#ifndef IMGMOUNTER_ANDROID_COMPAT_H
#define IMGMOUNTER_ANDROID_COMPAT_H
#ifdef __ANDROID__
#include <pthread.h>
#include <signal.h>
#include <string.h>
#ifndef PTHREAD_CANCEL_ENABLE
#define PTHREAD_CANCEL_ENABLE 0
#define PTHREAD_CANCEL_DISABLE 1
#endif
static inline int pthread_setcancelstate(int state, int *old) {
    (void)state;
    if (old) *old = PTHREAD_CANCEL_ENABLE;
    return 0;
}
static void imgmounter_cancel_handler(int sig) {
    (void)sig;
    pthread_exit(NULL);
}
static inline int pthread_cancel(pthread_t t) {
    static int installed = 0;
    if (!installed) {
        struct sigaction sa;
        memset(&sa, 0, sizeof(sa));
        sa.sa_handler = imgmounter_cancel_handler;
        sigaction(SIGUSR2, &sa, NULL);
        installed = 1;
    }
    return pthread_kill(t, SIGUSR2);
}
#endif
#endif
COMPAT
}

# Bionic keeps the pthread and realtime calls inside libc, so there is no libpthread or librt to link against.
# Empty archives satisfy the -lpthread / -lrt that configure scripts and Makefiles ask for.
make_libc_stubs() {
  mkdir -p "$PREFIX/lib"
  printf 'int imgmounter_stub;\n' >"$WORK/stub.c"
  "$CC" -c "$WORK/stub.c" -o "$WORK/stub.o" || return 1
  local l
  for l in rt pthread; do
    [ -f "$PREFIX/lib/lib$l.a" ] || "$AR" rcs "$PREFIX/lib/lib$l.a" "$WORK/stub.o" || return 1
  done
  # libfuse logs through Android's liblog, which the NDK ships only as a shared library. Send it to stderr instead.
  cat >"$WORK/log.c" <<'LOG'
#include <stdarg.h>
#include <stdio.h>
int __android_log_vprint(int prio, const char *tag, const char *fmt, va_list ap) { (void)prio; (void)tag; return vfprintf(stderr, fmt, ap); }
int __android_log_print(int prio, const char *tag, const char *fmt, ...) {
  va_list ap; va_start(ap, fmt); int n = __android_log_vprint(prio, tag, fmt, ap); va_end(ap); return n;
}
LOG
  "$CC" -fPIE -c "$WORK/log.c" -o "$WORK/log.o" && "$AR" rcs "$PREFIX/lib/liblog.a" "$WORK/log.o" || return 1
}

# hasmntopt is missing from bionic before API 26; ntfs-3g uses it.
write_mnt_compat() {
  cat >"$WORK/mnt_compat.h" <<'COMPAT'
#include <mntent.h>
#include <string.h>
#include <strings.h>
#include <sys/stat.h>
#ifndef S_IEXEC
#define S_IREAD S_IRUSR
#define S_IWRITE S_IWUSR
#define S_IEXEC S_IXUSR
#endif
static inline char *imgmounter_hasmntopt(const struct mntent *m, const char *o) { return strstr(m->mnt_opts, o); }
#define hasmntopt imgmounter_hasmntopt
COMPAT
}

build_fuse3() {
  [ -f "$PREFIX/lib/libfuse3.a" ] && return 0
  rm -rf "$WORK/libfuse"
  git clone --depth 1 --branch fuse-3.16.2 https://github.com/libfuse/libfuse.git "$WORK/libfuse" >"$WORK/fuse3.log" 2>&1 || return 1
  make_libc_stubs || return 1
  write_compat_header
  write_cross
  # Diagnostics: show how libfuse chooses its mount source, so the log explains any mismatch.
  { echo '--- libfuse lib/meson.build mount/system lines:'; grep -n 'mount\|system()' "$WORK/libfuse/lib/meson.build" || true; echo '--- cross file:'; cat "$WORK/cross-$ABI.txt"; echo '---'; } >>"$WORK/fuse3.log" 2>&1
  ( cd "$WORK/libfuse" && meson setup build --cross-file "$WORK/cross-$ABI.txt" \
      --prefix="$PREFIX" --libdir=lib --default-library=static --buildtype=release \
      -Dexamples=false -Dutils=false \
    && meson compile -C build \
    && meson install -C build ) >>"$WORK/fuse3.log" 2>&1
}

# --- imgview: exposes an image byte range as a file, so drivers work without a kernel loop device (our own C, native/)
build_imgview() {
  local src="$ROOT/native/imgview/imgview.c"
  [ -f "$src" ] || return 1
  "$CC" $CFLAGS -Wall -Wextra -I"$PREFIX/include" -I"$PREFIX/include/fuse3" "$src" -o "$WORK/imgview" -static -L"$PREFIX/lib" -lfuse3 -lpthread -ldl \
    >"$WORK/imgview.log" 2>&1 || return 1
  check_flags "$WORK/imgview" "usage" && install_lib "$WORK/imgview" libimgview.so
}

# --- ntfs-3g (FUSE): flags checked: -o ro, windows_names
build_ntfs3g() {
  fetch https://github.com/tuxera/ntfs-3g.git 2022.10.3 "$WORK/ntfs-3g" || return 1
  write_mnt_compat
  ( cd "$WORK/ntfs-3g" && ./autogen.sh && ./configure --host="$TRIPLE" --prefix="$PREFIX" \
      --disable-shared --enable-static --disable-ntfsprogs --disable-plugins --with-fuse=internal ac_cv_func_ffs=yes \
      CFLAGS="$CFLAGS -include $WORK/mnt_compat.h" LDFLAGS="-L$PREFIX/lib" \
    && make -j"$JOBS" && make -C src ntfs-3g ) >"$WORK/ntfs3g.log" 2>&1 || return 1
  check_flags "$WORK/ntfs-3g/src/ntfs-3g" "windows_names" && install_lib "$WORK/ntfs-3g/src/ntfs-3g" libntfs3g.so
}

# --- e2fsprogs' fuse2fs (ext2/3/4): flags checked: -o ro
build_fuse2fs() {
  fetch https://github.com/tytso/e2fsprogs.git v1.47.1 "$WORK/e2fsprogs" || return 1
  write_mnt_compat
  cat >"$WORK/e2-cc" <<WRAP
#!/bin/sh
for a in "\$@"; do
  case "\$a" in -c|-E) exec "$CC" -include "$WORK/mnt_compat.h" "\$@" ;; esac
done
exec "$CC" -include "$WORK/mnt_compat.h" "\$@" -L"$PREFIX/lib" -ldl -llog
WRAP
  chmod +x "$WORK/e2-cc"
  ( cd "$WORK/e2fsprogs" && mkdir -p build && cd build && ../configure --host="$TRIPLE" --build=x86_64-pc-linux-gnu BUILD_CC=gcc --enable-fuse2fs \
      ac_cv_func_getrandom=no ac_cv_func_getentropy=no ac_cv_func_futimes=no \
      --disable-shared --enable-static --disable-uuidd --disable-defrag --disable-fsck \
      CPPFLAGS="-I$PREFIX/include/fuse3" LDFLAGS="-static -L$PREFIX/lib" LIBS="-llog" \
    && make -j"$JOBS" CC="$WORK/e2-cc" && make -C misc fuse2fs CC="$WORK/e2-cc" ) >"$WORK/fuse2fs.log" 2>&1 || return 1
  check_flags "$WORK/e2fsprogs/build/misc/fuse2fs" "-o" && install_lib "$WORK/e2fsprogs/build/misc/fuse2fs" libfuse2fs.so || return 1
  # The partition tool needs these to resize ext2/3/4; Android often has no resize2fs.
  local t
  for t in e2fsck/e2fsck resize/resize2fs; do
    [ -x "$WORK/e2fsprogs/build/$t" ] && install_lib "$WORK/e2fsprogs/build/$t" "lib${t##*/}.so" ||
      echo "::warning::${t##*/} was not built; see fuse2fs.log"
  done
}

# --- fsresize: shrinks HFS+ and resizes FAT, with GNU libparted. Uses libuuid from the e2fsprogs build above.
build_fsresize() {
  local p="$WORK/parted" e="$WORK/e2fsprogs"
  [ -f "$e/build/lib/uuid/libuuid.a" ] || return 1
  rm -rf "$p"; mkdir -p "$p"
  write_mnt_compat
  ( cd "$p" && curl -fsSL --retry 3 https://ftp.gnu.org/gnu/parted/parted-3.6.tar.xz | tar -xJ --strip-components=1 \
    && ./configure --host="$TRIPLE" --disable-shared --enable-static --without-readline --disable-device-mapper --disable-nls \
         CPPFLAGS="-D_GNU_SOURCE=1 -include $WORK/mnt_compat.h -I$e/lib -I$e/build/lib" LDFLAGS="-L$e/build/lib/uuid" \
    && make -j"$JOBS" -C lib && make -j"$JOBS" -C libparted \
    && "$CC" $CFLAGS -D_FILE_OFFSET_BITS=64 -static -I"$p/include" -I"$p/lib" "$ROOT/native/fsresize.c" \
         "$p/libparted/fs/.libs/libparted-fs-resize.a" "$p/libparted/.libs/libparted.a" "$e/build/lib/uuid/libuuid.a" -o fsresize \
  ) >"$WORK/fsresize.log" 2>&1 || return 1
  check_flags "$p/fsresize" "fsresize" && install_lib "$p/fsresize" libfsresize.so
}

# --- exFAT (relan/exfat, FUSE): flags checked: -o ro
build_exfat() {
  fetch https://github.com/relan/exfat.git v1.4.0 "$WORK/exfat" || return 1
  ( cd "$WORK/exfat" && autoreconf -fi && PKG_CONFIG=pkg-config ./configure --host="$TRIPLE" \
      CPPFLAGS="-I$PREFIX/include" LDFLAGS="-static -L$PREFIX/lib" LIBS="-lpthread -ldl -llog" \
    && make -j"$JOBS" ) >"$WORK/exfat.log" 2>&1 || return 1
  check_flags "$WORK/exfat/fuse/mount.exfat-fuse" "-o" && install_lib "$WORK/exfat/fuse/mount.exfat-fuse" libexfatfuse.so
}

# --- HFS+ (hfsfuse) and APFS (apfs-fuse): built best-effort; both are read-only projects.
build_hfsfuse() {
  fetch https://github.com/0x09/hfsfuse.git master "$WORK/hfsfuse" || return 1
  cat >"$WORK/hfs-cc" <<WRAP
#!/bin/sh
version="-UFUSE_USE_VERSION -DFUSE_USE_VERSION=35"
for a in "\$@"; do
  case "\$a" in -c|-E) exec "$CC" "\$@" \$version ;; -shared) exec "$CC" "\$@" ;; esac
done
exec "$CC" -static "\$@" \$version -L"$PREFIX/lib" -lfuse3 -llog -lpthread -ldl
WRAP
  chmod +x "$WORK/hfs-cc"
  cp "$PREFIX/lib/libfuse3.a" "$PREFIX/lib/libfuse.a"
  # Flags go in the environment: on make's command line they would replace the Makefile's own additions.
  ( cd "$WORK/hfsfuse" && make version \
    && CFLAGS="$CFLAGS -DFUSE_USE_VERSION=35 -I$PREFIX/include -I$PREFIX/include/fuse3" LDFLAGS="-L$PREFIX/lib" LDLIBS="-lpthread -ldl -llog" \
       make CC="$WORK/hfs-cc" LD="$(dirname "$AR")/ld.lld" AR="$AR" RANLIB="$RANLIB" HAVE_FUSE3=yes hfsfuse ) >"$WORK/hfsfuse.log" 2>&1 || return 1
  check_flags "$WORK/hfsfuse/hfsfuse" "-o" && install_lib "$WORK/hfsfuse/hfsfuse" libhfsfuse.so
}
# The NDK has zlib but no bzip2, which apfs-fuse needs.
build_bzip2() {
  [ -f "$PREFIX/lib/libbz2.a" ] && return 0
  fetch https://sourceware.org/git/bzip2.git bzip2-1.0.8 "$WORK/bzip2" || return 1
  ( cd "$WORK/bzip2" && objs="" \
    && for n in blocksort huffman crctable randtable compress decompress bzlib; do
         "$CC" $CFLAGS -D_FILE_OFFSET_BITS=64 -c "$n.c" -o "$n.o" || exit 1; objs="$objs $n.o"
       done \
    && "$AR" rcs "$PREFIX/lib/libbz2.a" $objs && mkdir -p "$PREFIX/include" && cp bzlib.h "$PREFIX/include/" )
}

build_apfsfuse() {
  fetch https://github.com/sgan81/apfs-fuse.git master "$WORK/apfs-fuse" || return 1
  build_bzip2 >"$WORK/bzip2.log" 2>&1 || return 1
  git -C "$WORK/apfs-fuse" submodule update --init --depth 1 >"$WORK/apfs.log" 2>&1 || return 1
  ( cd "$WORK/apfs-fuse" && rm -rf build && mkdir build && cd build && cmake .. \
      -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$ABI" -DANDROID_PLATFORM="android-$API" \
      -DCMAKE_C_FLAGS="-fPIE -O2 -I$PREFIX/include" -DCMAKE_CXX_FLAGS="-fPIE -O2 -I$PREFIX/include" \
      -DCMAKE_EXE_LINKER_FLAGS="-static -L$PREFIX/lib -llog" -DCMAKE_PREFIX_PATH="$PREFIX" -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
      -DCMAKE_CXX_STANDARD_LIBRARIES="-latomic -lm -ldl -llog" -DCMAKE_C_STANDARD_LIBRARIES="-latomic -lm -ldl -llog" \
      -DBZIP2_INCLUDE_DIR="$PREFIX/include" -DBZIP2_LIBRARIES="$PREFIX/lib/libbz2.a" \
    && make -j"$JOBS" ) >>"$WORK/apfs.log" 2>&1 || return 1
  local bin; bin="$(find "$WORK/apfs-fuse/build" -maxdepth 1 -name apfs-fuse -type f | head -1)"
  [ -n "$bin" ] && check_flags "$bin" "-o" && install_lib "$bin" libapfsfuse.so
}

# --- mkntfs (ntfsprogs, from the same ntfs-3g tree): formats NTFS images for Windows To Go (flags checked: label)
build_mkntfs() {
  fetch https://github.com/tuxera/ntfs-3g.git 2022.10.3 "$WORK/ntfs-3g-mk" || return 1
  write_mnt_compat
  ( cd "$WORK/ntfs-3g-mk" && ./autogen.sh && ./configure --host="$TRIPLE" --prefix="$PREFIX" \
      --disable-shared --enable-static --disable-plugins --without-fuse ac_cv_func_ffs=yes \
      CFLAGS="$CFLAGS -include $WORK/mnt_compat.h" LDFLAGS="-static -L$PREFIX/lib" \
    && make -j"$JOBS" -C libntfs-3g && make -C ntfsprogs mkntfs ) >"$WORK/mkntfs.log" 2>&1 || return 1
  check_flags "$WORK/ntfs-3g-mk/ntfsprogs/mkntfs" "label" && install_lib "$WORK/ntfs-3g-mk/ntfsprogs/mkntfs" libmkntfs.so
  # ntfsfix resets the journal of a disk Windows left open (the "Force" option of Windows To Go). Optional.
  make -C "$WORK/ntfs-3g-mk/ntfsprogs" ntfsfix >>"$WORK/mkntfs.log" 2>&1 &&
    check_flags "$WORK/ntfs-3g-mk/ntfsprogs/ntfsfix" "clear-dirty" && install_lib "$WORK/ntfs-3g-mk/ntfsprogs/ntfsfix" libntfsfix.so ||
    echo "::warning::ntfsfix was not built; see mkntfs.log"
  # ntfsresize lets the partition tool shrink and grow NTFS. Optional.
  make -C "$WORK/ntfs-3g-mk/ntfsprogs" ntfsresize >>"$WORK/mkntfs.log" 2>&1 &&
    check_flags "$WORK/ntfs-3g-mk/ntfsprogs/ntfsresize" "info" && install_lib "$WORK/ntfs-3g-mk/ntfsprogs/ntfsresize" libntfsresize.so ||
    echo "::warning::ntfsresize was not built; see mkntfs.log"
}

# --- udffuse: our own read-only UDF driver (native/udffuse), for kernels that can't mount Windows ISOs.
build_udffuse() {
  local src="$ROOT/native/udffuse/udffuse.c"
  [ -f "$src" ] || return 1
  "$CC" $CFLAGS -Wall -D_FILE_OFFSET_BITS=64 -I"$PREFIX/include" -I"$PREFIX/include/fuse3" "$src" -o "$WORK/udffuse" -static -L"$PREFIX/lib" -lfuse3 -lpthread -ldl \
    >"$WORK/udffuse.log" 2>&1 || return 1
  check_flags "$WORK/udffuse" "usage" && install_lib "$WORK/udffuse" libudffuse.so
}

# --- mkapfs: the APFS formatter from linux-apfs/apfsprogs (experimental upstream).
build_mkapfs() {
  local d="$WORK/apfsprogs"
  fetch https://github.com/linux-apfs/apfsprogs.git master "$d" || return 1
  make -C "$d/mkapfs" CC="$CC" AR="$AR" LDFLAGS="-static" >"$WORK/mkapfs.log" 2>&1 || return 1
  check_flags "$d/mkapfs/mkapfs" "usage" && install_lib "$d/mkapfs/mkapfs" libmkapfs.so
}

# --- aria2c: the app's downloader (pause/resume, several connections). HTTPS comes from a static OpenSSL.
# Linked against the phone's own libc, not fully static, so that name lookups work on Android.
build_openssl() {
  [ -f "$PREFIX/lib/libssl.a" ] && return 0
  local v=3.5.10 d="$WORK/openssl" target
  case "$ABI" in arm64-v8a) target=android-arm64 ;; x86_64) target=android-x86_64 ;; esac
  rm -rf "$d"; mkdir -p "$d"
  local url="https://github.com/openssl/openssl/releases/download/openssl-$v/openssl-$v.tar.gz"
  ( cd "$d" && curl -fsSL --retry 3 -o "openssl-$v.tar.gz" "$url" && curl -fsSL --retry 3 -o sum "$url.sha256" \
    && echo "$(awk '{print $1}' sum)  openssl-$v.tar.gz" | sha256sum -c - && tar -xzf "openssl-$v.tar.gz" --strip-components=1 \
    && env -u CC -u CXX -u AR -u RANLIB -u CFLAGS -u LDFLAGS ANDROID_NDK_ROOT="$NDK" PATH="$BIN:$PATH" \
         ./Configure "$target" -D__ANDROID_API__=$API no-shared no-module no-tests no-docs --prefix="$PREFIX" --libdir=lib \
    && env -u CC -u CXX -u AR -u RANLIB -u CFLAGS -u LDFLAGS PATH="$BIN:$PATH" make -j"$JOBS" build_libs \
    && env -u CC -u CXX -u AR -u RANLIB -u CFLAGS -u LDFLAGS PATH="$BIN:$PATH" make install_dev )
}
build_aria2() {
  local v=1.37.0 d="$WORK/aria2"
  build_openssl >"$WORK/openssl.log" 2>&1 || return 1
  rm -rf "$d"; mkdir -p "$d"
  ( cd "$d" && curl -fsSL --retry 3 "https://github.com/aria2/aria2/releases/download/release-$v/aria2-$v.tar.xz" | tar -xJ --strip-components=1 \
    && PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig" PKG_CONFIG_PATH= ./configure --host="$TRIPLE" --build=x86_64-pc-linux-gnu \
         --disable-nls --disable-bittorrent --disable-metalink --disable-websocket \
         --with-openssl --without-gnutls --without-libnettle --without-libgmp --without-libgcrypt --without-libssh2 \
         --without-libcares --without-libxml2 --without-libexpat --without-sqlite3 --with-libz \
         ZLIB_CFLAGS=" " ZLIB_LIBS="-lz" LDFLAGS="-static-libstdc++ -L$PREFIX/lib" LIBS="-ldl" \
    && make -j"$JOBS" ) >"$WORK/aria2.log" 2>&1 || return 1
  check_flags "$d/src/aria2c" "usage" && install_lib "$d/src/aria2c" libaria2c.so
}
# Built before libfuse: the FUSE drivers failing must not take the downloader with them.
build_aria2 || echo "::warning::aria2 failed to build (see $WORK/openssl.log and aria2.log); downloads use the built-in fallback"

if ! build_fuse3; then
  echo "::warning::libfuse3 failed to build; FUSE drivers skipped. Last lines of $WORK/fuse3.log:"
  tail -n 60 "$WORK/fuse3.log" 2>/dev/null || true
  exit 0
fi
# --- hfsedit: our tool (native/hfsedit) on libdmg-hfsplus's HFS+ library, to add files to a Mac volume.
build_hfsedit() {
  local d="$WORK/libdmg-hfsplus"
  fetch https://github.com/planetbeing/libdmg-hfsplus master "$d" || return 1
  "$CC" $CFLAGS -static -D_FILE_OFFSET_BITS=64 -I"$d/includes" "$ROOT/native/hfsedit/hfsedit.c" "$d/common/abstractfile.c" \
    $(ls "$d"/hfs/*.c | grep -v '/hfs\.c$') -o "$WORK/hfsedit" -lz >"$WORK/hfsedit.log" 2>&1 || { tail -20 "$WORK/hfsedit.log"; return 1; }
  # Recorded so that this version can be pinned later.
  echo "libdmg-hfsplus commit: $(git -C "$d" rev-parse HEAD)" >>"$WORK/hfsedit.log"
  check_flags "$WORK/hfsedit" "usage" && install_lib "$WORK/hfsedit" libhfsedit.so
}

# --- lklfuse: the Linux kernel's own HFS+ code (and linux-apfs-rw for APFS) built as a program (Linux Kernel Library), for read-write Mac volumes on
# phones whose kernel has no HFS+. It is a static glibc Linux binary, not an NDK one: that is how LKL is normally built,
# and a static binary only needs the phone's system calls.
build_lklfuse() {
  local cross="" host="" d="$WORK/lkl" gnu="$WORK/gnu"
  [ "$ABI" = arm64-v8a ] && { cross=aarch64-linux-gnu-; host=aarch64-linux-gnu; }
  # On x86_64 the kernel's zstd asks for a compiler header the kernel build hides, so its hand-written SIMD is off.
  local extra=""
  [ -z "$cross" ] && extra=KCFLAGS=-DZSTD_NO_INTRINSICS
  sudo apt-get install -y bc bison flex libelf-dev ${host:+gcc-$host libc6-dev-arm64-cross binutils-$host} || return 1
  (
    # The NDK settings exported above must not leak into this build.
    unset CC CXX AR RANLIB CFLAGS LDFLAGS PKG_CONFIG_PATH
    set -e
    rm -rf "$WORK/fuse-gnu" "$gnu"
    git clone --depth 1 --branch fuse-3.16.2 https://github.com/libfuse/libfuse.git "$WORK/fuse-gnu"
    cross_file=""
    if [ -n "$host" ]; then
      printf '%s\n' '[binaries]' "c = '${cross}gcc'" "ar = '${cross}ar'" "strip = '${cross}strip'" \
        '[host_machine]' "system = 'linux'" "cpu_family = 'aarch64'" "cpu = 'aarch64'" "endian = 'little'" >"$WORK/cross-gnu.txt"
      cross_file="--cross-file $WORK/cross-gnu.txt"
    fi
    cd "$WORK/fuse-gnu"
    meson setup build $cross_file --prefix="$gnu" --libdir=lib --default-library=static --buildtype=release -Dexamples=false -Dutils=false
    meson compile -C build
    meson install -C build || true   # it may fail only on the system files it cannot set up without root
    [ -f "$gnu/lib/libfuse3.a" ]
    # Both pinned to the versions the APFS read-write build was tested with.
    pin() { rm -rf "$3" && git init -q "$3" && git -C "$3" fetch -q --depth 1 "$1" "$2" && git -C "$3" checkout -q FETCH_HEAD; }
    pin https://github.com/lkl/linux.git 81e4bf92d7b9af95ddf37b11908824e6dc3f4913 "$d" || exit 1
    pin https://github.com/linux-apfs/linux-apfs-rw.git 84d02be3d0d9cbbd38cbd1b71866dd275c1427a4 "$WORK/linux-apfs-rw" || exit 1
    sh "$ROOT/scripts/lkl/addapfs.sh" "$d" "$WORK/linux-apfs-rw" || exit 1
    cd "$d"
    # Without a real unmount on exit, files written to APFS are lost.
    python3 "$ROOT/scripts/lkl/lklfuse-unmount.py" tools/lkl/lklfuse.c || exit 1
    echo "lkl commit: $(git rev-parse HEAD)"
    printf 'CONFIG_HFS_FS=y\nCONFIG_HFSPLUS_FS=y\nCONFIG_NLS_UTF8=y\nCONFIG_APFS_FS=y\n' >>arch/lkl/configs/defconfig
    # zstd's AVX2 block includes immintrin.h even with ZSTD_NO_INTRINSICS, and a kernel build has no such header.
    # On x86_64 its "#if" is switched off, which leaves the plain C version.
    z=lib/zstd/compress/zstd_compress.c
    line="$(grep -n '^#[[:space:]]*include <immintrin.h>' "$z" | head -1 | cut -d: -f1 || true)"
    if [ -z "$cross" ] && [ -n "$line" ]; then
      at="$(head -n "$line" "$z" | grep -n '^#[[:space:]]*if' | tail -1 | cut -d: -f1)"
      sed -i "${at}s/.*/#if 0 \/* no immintrin.h here *\//" "$z"
      echo "switched off the AVX2 block at line $at of $z"
    fi
    # -k: the other example programs may want libraries that are not here; only the kernel library matters.
    make -k -C tools/lkl -j"$JOBS" CROSS_COMPILE="$cross" $extra || true
    lib="$(find "$d/tools/lkl" -name liblkl.a | head -1)"
    [ -n "$lib" ]
    "${cross}gcc" -O2 -static -D_FILE_OFFSET_BITS=64 -Itools/lkl/include -I"$gnu/include" -I"$gnu/include/fuse3" \
      tools/lkl/lklfuse.c -Wl,--whole-archive "$lib" -Wl,--no-whole-archive "$gnu/lib/libfuse3.a" -lpthread -lrt -ldl -o "$WORK/lklfuse"
    grep -aq hfsplus "$WORK/lklfuse"
    grep -aq apfs "$WORK/lklfuse"
  ) >"$WORK/lklfuse.log" 2>&1 || { tail -n 80 "$WORK/lklfuse.log"; return 1; }
  check_flags "$WORK/lklfuse" "lklfuse" && install_lib "$WORK/lklfuse" liblklfuse.so
}

for d in build_lklfuse build_hfsedit build_imgview build_ntfs3g build_mkntfs build_fuse2fs build_fsresize build_exfat build_hfsfuse build_apfsfuse build_udffuse build_mkapfs; do
  $d || echo "::warning::$d failed (see $WORK/*.log); skipped"
done
# --- direct Windows install: our BCD writer, and wimlib linked against the libntfs-3g that mkntfs built
build_mkbcd() {
  "$CC" $CFLAGS -static "$ROOT/native/mkbcd/mkbcd.c" -o "$WORK/mkbcd" >"$WORK/mkbcd.log" 2>&1 || return 1
  check_flags "$WORK/mkbcd" "usage" && install_lib "$WORK/mkbcd" libmkbcd.so
}
build_wimlib() {
  local ntfs="$WORK/ntfs-3g-mk" d="$WORK/wimlib"
  [ -f "$ntfs/libntfs-3g/.libs/libntfs-3g.a" ] || return 1
  rm -rf "$d"; mkdir -p "$d/pc" "$d/ntfslib"
  # Link it as -lntfs-3g: given the .a by path, libtool packs the whole archive inside libwim.a, where the linker can't read it.
  cp "$ntfs/libntfs-3g/.libs/libntfs-3g.a" "$d/ntfslib/"
  # wimlib uses glob(), which bionic declares from API 28. It is linked fully static, so it still runs on older Android.
  # libntfs-3g was built but never installed, so describe it to pkg-config ourselves.
  cat >"$d/pc/libntfs-3g.pc" <<PC
Name: libntfs-3g
Description: libntfs-3g from the mkntfs build
Version: 2022.10.3
Cflags: -I$ntfs/include -DHAVE_FFS=1
Libs: -L$d/ntfslib -lntfs-3g
PC
  ( cd "$d" && curl -fsSL --retry 3 https://wimlib.net/downloads/wimlib-1.14.4.tar.gz | tar -xz --strip-components=1 \
    && PKG_CONFIG_LIBDIR="$d/pc" PKG_CONFIG_PATH= ./configure CC="$BIN/${TRIPLE}28-clang" --host="$TRIPLE" --without-fuse --disable-shared --enable-static \
         LIBNTFS_3G_CFLAGS="-I$ntfs/include -DHAVE_FFS=1" LIBNTFS_3G_LIBS="-L$d/ntfslib -lntfs-3g" \
    && make -j"$JOBS" LDFLAGS="-all-static -L$PREFIX/lib" ) >"$WORK/wimlib.log" 2>&1 || return 1
  check_flags "$d/wimlib-imagex" "apply" && install_lib "$d/wimlib-imagex" libwimlib.so
}
for d in build_mkbcd build_wimlib; do
  $d || echo "::warning::$d failed (see $WORK/*.log); skipped"
done

# --- fsck_hfs (Apple's HFS+ checker and repairer, APSL licence): Alpine's ready-built musl binary plus the musl loader
# it needs, so nothing has to be compiled. The app runs it as: libmuslld.so libfsckhfs.so ...
fetch_fsckhfs() {
  local arch=x86_64 base=https://dl-cdn.alpinelinux.org/alpine/v3.20 d="$WORK/alpine" repo pkg ver bin needed
  [ "$ABI" = arm64-v8a ] && arch=aarch64
  rm -rf "$d"; mkdir -p "$d/root"
  for repo in main:musl main:libcrypto3 community:hfsprogs; do
    pkg="${repo#*:}"; repo="${repo%:*}"
    curl -fsSL "$base/$repo/$arch/APKINDEX.tar.gz" | tar -xzO APKINDEX >"$d/index" || return 1
    ver="$(awk -v p="P:$pkg" '$0==p{f=1} f&&/^V:/{print substr($0,3); exit}' "$d/index")"
    [ -n "$ver" ] || return 1
    curl -fsSL "$base/$repo/$arch/$pkg-$ver.apk" -o "$d/$pkg.apk" || return 1
    tar -xzf "$d/$pkg.apk" -C "$d/root" 2>/dev/null
    echo "fetched $pkg $ver"
  done
  bin="$(find "$d/root" -type f \( -name 'fsck.hfs' -o -name 'fsck.hfsplus' -o -name 'fsck_hfs' \) | head -1)"
  [ -n "$bin" ] || { echo "no fsck binary in the package:"; find "$d/root" -name '*fsck*'; return 1; }
  needed="$("$BIN/llvm-readelf" -d "$bin" | grep NEEDED | grep -v -e libc.musl -e 'libcrypto.so.3')"
  [ -z "$needed" ] || { echo "fsck_hfs needs more libraries: $needed"; return 1; }
  # Android only unpacks files named lib*.so, so libcrypto.so.3 is renamed, and fsck told the new (shorter) name.
  # Only some hfsprogs builds link libcrypto at all; without it there is nothing to rename or bundle.
  if "$BIN/llvm-readelf" -d "$bin" | grep NEEDED | grep -q 'libcrypto\.so\.3'; then
    local crypto; crypto="$(find "$d/root" -type f -name 'libcrypto.so.3' | head -1)"
    [ -n "$crypto" ] || { echo "no libcrypto in the package"; return 1; }
    python3 -c 'import sys; p=sys.argv[1]; b=open(p,"rb").read(); old=b"libcrypto.so.3\0"; assert old in b; open(p,"wb").write(b.replace(old, b"libhfscr.so".ljust(len(old), b"\0")))' "$bin" || return 1
    install_lib "$crypto" libhfscr.so || return 1
  else
    echo "fsck_hfs does not link libcrypto"
  fi
  install_lib "$d/root/lib/ld-musl-$arch.so.1" libmuslld.so && install_lib "$bin" libfsckhfs.so
}
fetch_fsckhfs >"$WORK/fsckhfs.log" 2>&1 || echo "::warning::fsck_hfs not bundled (see fsckhfs.log)"
cat "$WORK/fsckhfs.log"

echo "bundled drivers for $ABI:"; ls -1 "$OUT" 2>/dev/null || true
exit 0
