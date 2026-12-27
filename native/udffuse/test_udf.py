#!/usr/bin/env python3
"""Builds a small UDF image by hand and reads it back with udf.h. Checks the reader's logic; it is not a
substitute for trying a real ISO."""
import pathlib, random, struct, subprocess, tempfile

BS, PART = 2048, 300
here = pathlib.Path(__file__).parent
blocks = {}                                  # absolute sector -> bytes
free = [1]                                   # next free block inside the partition

def tag(n, body=b"", size=BS):
    b = bytearray(size); struct.pack_into("<H", b, 0, n); b[16:16 + len(body)] = body; return b
def alloc(data):
    lbn = free[0]; count = max(1, (len(data) + BS - 1) // BS); free[0] += count + 1   # gaps between extents
    for i in range(count): blocks[PART + lbn + i] = data[i * BS:(i + 1) * BS].ljust(BS, b"\0")
    return lbn

def entry(isdir, size, ads, kind, ext=False):
    head, lea = (216, 208) if ext else (176, 168)
    b = tag(266 if ext else 261)
    b[27] = 4 if isdir else 5
    struct.pack_into("<H", b, 34, kind); struct.pack_into("<Q", b, 56, size)
    struct.pack_into("<HHBBBBB", b, 92 if ext else 84, 0x1000, 2026, 12, 27, 1, 2, 3)
    struct.pack_into("<II", b, lea, 0, len(ads)); b[head:head + len(ads)] = ads
    return alloc(bytes(b))

def plain(data, **kw):                       # short allocation descriptors, data split into 2-block extents
    ads = b"".join(struct.pack("<II", len(data[i:i + 2 * BS]), alloc(data[i:i + 2 * BS])) for i in range(0, len(data), 2 * BS))
    return entry(False, len(data), ads, 0, **kw)

def chained(data):                           # the descriptor list continues in another block
    first, rest = data[:BS], data[BS:]
    tail = struct.pack("<II", len(rest), alloc(rest))
    aed = tag(258); struct.pack_into("<I", aed, 20, len(tail)); aed[24:24 + len(tail)] = tail
    ads = struct.pack("<II", len(first), alloc(first)) + struct.pack("<II", 3 << 30 | BS, alloc(bytes(aed)))
    return entry(False, len(data), ads, 0)

def directory(children):
    out = bytearray()
    for name, lbn, isdir in [("", 0, None)] + children:
        ident = b"" if isdir is None else (b"\x08" + name.encode() if name.isascii() else b"\x10" + name.encode("utf-16-be"))
        f = tag(257, size=(38 + len(ident) + 3) & ~3)
        f[18] = 0x0A if isdir is None else 2 if isdir else 0; f[19] = len(ident)
        struct.pack_into("<IIH", f, 20, BS, lbn, 0); f[38:38 + len(ident)] = ident; out += f
    lbn = alloc(bytes(out))                  # long allocation descriptor
    return entry(True, len(out), struct.pack("<IIH6x", len(out), lbn, 0), 1)

rnd = random.Random(7)
files = {"readme.txt": b"hello\n", "sources/install.wim": rnd.randbytes(9 * BS + 77),
         "sources/boot.wim": rnd.randbytes(3 * BS + 5), "sources/Ünï €.bin": rnd.randbytes(5000)}
small = entry(False, 6, files["readme.txt"], 3)                    # embedded in the entry
sources = directory([("install.wim", plain(files["sources/install.wim"], ext=True), False),
                     ("boot.wim", chained(files["sources/boot.wim"]), False),
                     ("Ünï €.bin", plain(files["sources/Ünï €.bin"]), False)])
root = directory([("readme.txt", small, False), ("sources", sources, True)])

blocks[256] = bytes(tag(2, struct.pack("<II", 3 * BS, 257)))
pd = tag(5); struct.pack_into("<H", pd, 22, 0); struct.pack_into("<I", pd, 188, PART); blocks[257] = bytes(pd)
lvd = tag(6); struct.pack_into("<I", lvd, 212, BS); struct.pack_into("<IIH", lvd, 248, BS, 0, 0)
struct.pack_into("<II", lvd, 264, 6, 1); lvd[440:446] = struct.pack("<BBHH", 1, 6, 1, 0); blocks[258] = bytes(lvd)
blocks[259] = bytes(tag(8))
fsd = tag(256); struct.pack_into("<IIH", fsd, 400, BS, root, 0); blocks[PART] = bytes(fsd)

t = pathlib.Path(tempfile.mkdtemp())
with open(t / "udf.img", "wb") as f:
    for sector, data in sorted(blocks.items()): f.seek(sector * BS); f.write(data)
(t / "t.c").write_text(r'''
#define _GNU_SOURCE
#include <fcntl.h>
#include "udf.h"
static int show(const char *name, Icb icb, void *arg) { (void)icb; (void)arg; puts(name); return 0; }
int main(int c, char **v) {
    udf_fd = open(v[1], O_RDONLY); if (udf_open_volume()) return 2;
    Node n; int rc = lookup(v[3], &n); if (rc) return 3;
    if (v[2][0] == 'l') { rc = dir_each(&n, show, 0); node_free(&n); return rc; }
    static char buf[7001]; uint64_t off = 0; long got;          /* odd size: reads cross extents */
    while ((got = node_read(&n, buf, sizeof(buf), off)) > 0) { fwrite(buf, 1, got, stdout); off += got; }
    node_free(&n);
    return got < 0;
}
''')
subprocess.check_call(["gcc", "-Wall", "-Wextra", "-Wno-unused-parameter", "-fsanitize=address,undefined",
                       "-D_FILE_OFFSET_BITS=64", f"-I{here}", t / "t.c", "-o", t / "t"])
run = lambda *a: subprocess.check_output([t / "t", t / "udf.img", *a])
assert run("l", "/").decode().split("\n")[:-1] == ["readme.txt", "sources"]
assert run("l", "/sources").decode().split("\n")[:-1] == ["install.wim", "boot.wim", "Ünï €.bin"]
for path, data in files.items():
    assert run("c", "/" + path) == data, path
assert subprocess.run([t / "t", t / "udf.img", "c", "/nothing"]).returncode == 3
print("ok: listing, extents, chained and embedded data, extended entries, unicode names")
