#!/usr/bin/env python3
"""Builds mkbcd, then reads the hive back with a separate small parser and checks its contents."""
import pathlib, struct, subprocess, tempfile, uuid
here = pathlib.Path(__file__).parent
t = pathlib.Path(tempfile.mkdtemp())
subprocess.check_call(["gcc", "-Wall", "-Wextra", "-Werror", "-o", t / "mkbcd", here / "mkbcd.c"])
disk, esp, win = (uuid.uuid4() for _ in range(3))
subprocess.check_call([t / "mkbcd", t / "BCD", str(disk), str(esp), str(win)])
raw = (t / "BCD").read_bytes(); bins = raw[4096:]
u32 = lambda b, o: struct.unpack_from("<I", b, o)[0]
assert raw[:4] == b"regf" and bins[:4] == b"hbin" and len(bins) == u32(raw, 40)
x = 0
for i in range(0, 508, 4): x ^= u32(raw, i)
assert x == u32(raw, 508)
o = 32
while o < len(bins):                       # cells must tile the bin exactly
    n = abs(struct.unpack_from("<i", bins, o)[0]); assert n and n % 8 == 0; o += n
assert o == len(bins)

def walk(o, path, out):
    c = bins[o + 4:]; assert c[:2] == b"nk"
    name = c[76:76 + struct.unpack_from("<H", c, 72)[0]].decode()
    path = path + [name]
    for i in range(u32(c, 36)):
        v = bins[u32(bins, u32(c, 40) + 4 + 4 * i) + 4:]
        nl = struct.unpack_from("<H", v, 2)[0]; size = u32(v, 4)
        data = v[8:8 + (size & 0x7fffffff)] if size >> 31 else bins[u32(v, 8) + 4:][:size]
        out["\\".join(path[1:]) + ":" + v[20:20 + nl].decode()] = data
    if u32(c, 20):
        l = u32(c, 28) + 4; assert bins[l:l + 2] == b"li"
        kids = [u32(bins, l + 4 + 4 * i) for i in range(u32(c, 20))]
        names = [walk(k, path, out) for k in kids]
        assert names == sorted(names, key=str.upper), names
    return name

v = {}; walk(u32(raw, 36), [], v)
B = "Objects\\{9dea862c-5cdd-4e70-acc1-f32b344d4795}\\Elements\\"
L = v[B + "23000003:Element"].decode("utf-16-le").rstrip("\0")
for key, part in [(B + "11000001", esp), (f"Objects\\{L}\\Elements\\11000001", win), (f"Objects\\{L}\\Elements\\21000001", win)]:
    d = v[key + ":Element"]
    assert len(d) == 88 and d[32:48] == part.bytes_le and d[56:72] == disk.bytes_le
print("ok:", len(v), "values")

# MBR: style 1, partition offsets in bytes at 32, disk signature at 56.
subprocess.check_call([t / "mkbcd", t / "BCD", "mbr:1a2b3c4d", "1048576", "210763776"])
raw = (t / "BCD").read_bytes(); bins = raw[4096:]
v = {}; walk(u32(raw, 36), [], v)
for key, off in [(B + "11000001", 1048576), (f"Objects\\{L}\\Elements\\11000001", 210763776), (f"Objects\\{L}\\Elements\\21000001", 210763776)]:
    d = v[key + ":Element"]
    assert len(d) == 88 and u32(d, 52) == 1
    assert d[32:48] == struct.pack("<QQ", off, 0) and d[56:72] == struct.pack("<I12x", 0x1a2b3c4d)
print("ok: MBR")

# Legacy BIOS store: same devices, winload.exe, no EFI path for the boot manager.
subprocess.check_call([t / "mkbcd", t / "BCD", "mbr:1a2b3c4d", "1048576", "210763776", "bios"])
raw = (t / "BCD").read_bytes(); bins = raw[4096:]
v = {}; walk(u32(raw, 36), [], v)
assert v[f"Objects\\{L}\\Elements\\12000002:Element"].decode("utf-16-le").rstrip("\0") == "\\Windows\\system32\\winload.exe"
assert B + "12000002:Element" not in v
print("ok: BIOS")
