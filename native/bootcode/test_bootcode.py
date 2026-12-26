#!/usr/bin/env python3
"""Runs the assembled MBR and FAT32 boot code in a tiny real-mode simulator (only the instructions they use)
against an in-memory disk, and checks that BOOTMGR ends up at 2000:0000. Not a substitute for a real PC."""
import pathlib, random, re, struct, sys
sys.path.insert(0, str(pathlib.Path(__file__).parent)); sys.dont_write_bytecode = True
import build

AX, CX, DX, BX, SP, BP, SI, DI = range(8)
ES, CS, SS, DS = range(4)
SREG = 8

class Stop(Exception): pass

class Pc:
    def __init__(self, disk):
        self.m = bytearray(1 << 20); self.disk = disk; self.r = [0] * 8; self.s = [0] * 4
        self.ip = 0; self.cf = self.zf = 0; self.text = ""
    def rd(self, a, n): return int.from_bytes(self.m[a:a + n], "little")
    def wr(self, a, n, v): self.m[a:a + n] = (v & ((1 << 8 * n) - 1)).to_bytes(n, "little")
    def get(self, i, n):
        if n == 1: return (self.r[i & 3] >> (8 if i & 4 else 0)) & 255
        return self.r[i] & ((1 << 8 * n) - 1)
    def set(self, i, n, v):
        if n == 1:
            sh = 8 if i & 4 else 0; self.r[i & 3] = self.r[i & 3] & ~(255 << sh) | (v & 255) << sh
        else:
            mask = (1 << 8 * n) - 1; self.r[i] = self.r[i] & ~mask | v & mask
    def fetch(self, n=1):
        v = self.rd(self.s[CS] * 16 + self.ip, n); self.ip += n; return v
    def s8(self):
        v = self.fetch(); return v - 256 if v > 127 else v
    def push(self, v, n=2):
        self.r[SP] = (self.r[SP] - n) & 0xFFFF; self.wr(self.s[SS] * 16 + self.r[SP], n, v)
    def pop(self, n=2):
        v = self.rd(self.s[SS] * 16 + self.r[SP], n); self.r[SP] = (self.r[SP] + n) & 0xFFFF; return v
    def modrm(self):
        """-> (reg field, ('r', index) or ('m', linear address))"""
        b = self.fetch(); mod, reg, rm = b >> 6, (b >> 3) & 7, b & 7
        if mod == 3: return reg, ("r", rm)
        if mod == 0 and rm == 6: return reg, ("m", self.s[DS] * 16 + self.fetch(2))
        base = [self.r[BX] + self.r[SI], self.r[BX] + self.r[DI], self.r[BP] + self.r[SI], self.r[BP] + self.r[DI],
                self.r[SI], self.r[DI], self.r[BP], self.r[BX]][rm]
        disp = self.s8() if mod == 1 else self.fetch(2) if mod == 2 else 0
        seg = SS if rm in (2, 3, 6) else DS
        return reg, ("m", self.s[seg] * 16 + ((base + disp) & 0xFFFF))
    def load(self, x, n): return self.get(x[1], n) if x[0] == "r" else self.rd(x[1], n)
    def store(self, x, n, v): self.set(x[1], n, v) if x[0] == "r" else self.wr(x[1], n, v)
    def alu(self, op, a, b, n):
        mask = (1 << 8 * n) - 1
        v = {0: a + b, 1: a | b, 4: a & b, 5: a - b, 6: a ^ b, 7: a - b}[op]
        self.cf = int(v > mask or v < 0); v &= mask; self.zf = int(v == 0); return v

    def interrupt(self, n):
        if n == 0x10: self.text += chr(self.r[AX] & 255); return
        assert n == 0x13 and (self.r[AX] >> 8) & 255 == 0x42 and self.r[DX] & 255 == 0x80
        p = self.s[DS] * 16 + self.r[SI]
        size, count, off, seg, lba = struct.unpack_from("<HHHHQ", self.m, p)
        assert size == 16 and count == 1
        self.cf = int((lba + 1) * 512 > len(self.disk))
        if not self.cf:
            a = seg * 16 + off; self.m[a:a + 512] = self.disk[lba * 512:lba * 512 + 512]

    def step(self):
        n = 2; op = self.fetch(); rep = False
        while op in (0x66, 0xF3):
            if op == 0x66: n = 4
            else: rep = True
            op = self.fetch()
        if op in (0xFA, 0xFB, 0xFC): return
        if op == 0xF4: raise Stop("halt")
        if op < 0x40 and op & 7 in (1, 3):                     # add/or/and/sub/xor/cmp with modrm
            kind = op >> 3; reg, x = self.modrm()
            if op & 7 == 1: v = self.alu(kind, self.load(x, n), self.get(reg, n), n); d = x
            else: v = self.alu(kind, self.get(reg, n), self.load(x, n), n); d = ("r", reg)
            if kind != 7: self.store(d, n, v)
        elif op in (0x05, 0x25, 0x3D):
            kind = op >> 3; v = self.alu(kind, self.get(AX, n), self.fetch(n), n)
            if kind != 7: self.set(AX, n, v)
        elif op in (0x06, 0x0E): self.push(self.s[op >> 3])
        elif op == 0x07: self.s[ES] = self.pop()
        elif op == 0x0F:
            o = self.fetch()
            if 0x80 <= o < 0x90:
                d = self.fetch(2); d = d - 65536 if d > 32767 else d
                if {0x82: self.cf, 0x83: not self.cf, 0x84: self.zf, 0x85: not self.zf}[o]: self.ip += d
                return
            reg, x = self.modrm()
            assert o in (0xB6, 0xB7); self.set(reg, n, self.load(x, 1 if o == 0xB6 else 2))
        elif 0x50 <= op < 0x58: self.push(self.get(op & 7, n), n)
        elif 0x58 <= op < 0x60: self.set(op & 7, n, self.pop(n))
        elif op == 0x60:
            sp = self.r[SP]
            for i in range(8): self.push(sp if i == SP else self.get(i, n), n)
        elif op == 0x61:
            for i in reversed(range(8)):
                v = self.pop(n)
                if i != SP: self.set(i, n, v)
        elif op == 0x68: self.push(self.fetch(n), n)
        elif op == 0x6A: self.push(self.s8(), n)
        elif op in (0x72, 0x73, 0x74, 0x75, 0x82, 0xEB, 0xE2):
            d = self.s8()
            if op == 0xE2:
                self.r[CX] = (self.r[CX] - 1) & 0xFFFF; take = self.r[CX] != 0
            else: take = {0x72: self.cf, 0x73: not self.cf, 0x74: self.zf, 0x75: not self.zf, 0xEB: True}[op]
            if take: self.ip += d
        elif op in (0x80, 0x81, 0x83):
            size = 1 if op == 0x80 else n; kind, x = self.modrm()
            imm = self.s8() & ((1 << 8 * size) - 1) if op == 0x83 else self.fetch(size)
            v = self.alu(kind, self.load(x, size), imm, size)
            if kind != 7: self.store(x, size, v)
        elif op == 0x84: reg, x = self.modrm(); self.alu(4, self.load(x, 1), self.get(reg, 1), 1)
        elif op in (0x88, 0x89): reg, x = self.modrm(); size = 1 if op == 0x88 else n; self.store(x, size, self.get(reg, size))
        elif op in (0x8A, 0x8B): reg, x = self.modrm(); size = 1 if op == 0x8A else n; self.set(reg, size, self.load(x, size))
        elif op == 0x8C: reg, x = self.modrm(); self.store(x, 2, self.s[reg])
        elif op == 0x8E: reg, x = self.modrm(); self.s[reg] = self.load(x, 2)
        elif op == 0xA1: self.set(AX, n, self.rd(self.s[DS] * 16 + self.fetch(2), n))
        elif op == 0xA5:
            while self.r[CX]:
                self.wr(self.s[ES] * 16 + self.r[DI], 2, self.rd(self.s[DS] * 16 + self.r[SI], 2))
                self.r[SI] += 2; self.r[DI] += 2; self.r[CX] -= 1
        elif op == 0xA6:
            assert rep
            while self.r[CX]:
                self.zf = int(self.m[self.s[DS] * 16 + self.r[SI]] == self.m[self.s[ES] * 16 + self.r[DI]])
                self.r[SI] += 1; self.r[DI] += 1; self.r[CX] -= 1
                if not self.zf: break
        elif op == 0xAC: self.set(AX, 1, self.m[self.s[DS] * 16 + self.r[SI]]); self.r[SI] += 1
        elif 0xB0 <= op < 0xB8: self.set(op & 7, 1, self.fetch())
        elif 0xB8 <= op < 0xC0: self.set(op & 7, n, self.fetch(n))
        elif op == 0xC1:
            kind, x = self.modrm(); k = self.fetch(); v = self.load(x, n)
            assert kind in (4, 5); self.store(x, n, v << k if kind == 4 else v >> k)
        elif op == 0xC3: self.ip = self.pop()
        elif op == 0xCD: self.interrupt(self.fetch())
        elif op == 0xE8: d = self.fetch(2); self.push(self.ip); self.ip = (self.ip + d) & 0xFFFF
        elif op == 0xE9: d = self.fetch(2); self.ip = (self.ip + d) & 0xFFFF
        elif op == 0xEA:
            off = self.fetch(2); self.s[CS] = self.fetch(2); self.ip = off
        elif op == 0xF6:
            kind, x = self.modrm(); assert kind == 0; self.alu(4, self.load(x, 1), self.fetch(), 1)
        elif op == 0xF7:
            kind, x = self.modrm(); assert kind == 4
            v = self.get(AX, n) * self.load(x, n); self.set(AX, n, v); self.set(DX, n, v >> 8 * n)
        elif op == 0x40 + AX: self.set(AX, n, self.get(AX, n) + 1); self.zf = int(self.get(AX, n) == 0)
        elif op == 0xFF:
            kind, x = self.modrm(); assert kind == 6; self.push(self.load(x, n), n)
        else: raise AssertionError(f"unsimulated opcode {op:#x} at {self.ip - 1:#x}")

def make_disk(spc, files):
    """MBR + one FAT32 partition at sector 2048. files: {11-byte name: data}; clusters are deliberately scattered."""
    start, reserved, fatsz, clusters = 2048, 32, 600, 70000
    size = reserved + 2 * fatsz + clusters * spc
    disk = bytearray((start + size) * 512)
    mbr = build.mbr(); assert len(mbr) <= 440
    disk[:len(mbr)] = mbr
    disk[446:462] = struct.pack("<B3sB3sII", 0x80, b"\xfe\xff\xff", 0x0C, b"\xfe\xff\xff", start, size)
    disk[510:512] = b"\x55\xaa"
    fat = [0x0FFFFFF8, 0x0FFFFFFF] + [0] * clusters
    free = list(range(3, clusters + 2)); random.Random(1).shuffle(free)
    data = start + reserved + 2 * fatsz
    def put(chain, content):
        for i, c in enumerate(chain):
            fat[c] = chain[i + 1] if i + 1 < len(chain) else 0x0FFFFFFF
            at = (data + (c - 2) * spc) * 512
            piece = content[i * spc * 512:(i + 1) * spc * 512]; disk[at:at + len(piece)] = piece
    def take(length):
        k = max(1, (length + spc * 512 - 1) // (spc * 512)); c = free[:k]; del free[:k]; return c
    # Enough deleted entries in front that the root directory needs a second cluster.
    root = bytearray(b"".join(b"\xe5" + bytes(31) for _ in range(spc * 16 + 3)))
    for name, content in files.items():
        chain = take(len(content)); put(chain, content)
        root += struct.pack("<11sB8xH4xHI", name, 0x20, chain[0] >> 16, chain[0] & 0xFFFF, len(content))
    put([2] + take(len(root))[:-1], bytes(root))
    raw = struct.pack(f"<{len(fat)}I", *fat)
    for k in range(2):
        at = (start + reserved + k * fatsz) * 512; disk[at:at + len(raw)] = raw
    boot = bytearray(512); code = build.vbr(); assert len(code) <= 420
    boot[:3] = b"\xeb\x58\x90"
    struct.pack_into("<HBHB", boot, 11, 512, spc, reserved, 2)
    struct.pack_into("<II", boot, 28, start, size)
    struct.pack_into("<I4xI", boot, 36, fatsz, 2)
    boot[90:90 + len(code)] = code; boot[510:512] = b"\x55\xaa"
    disk[start * 512:start * 512 + 512] = boot
    return disk

def boot(disk):
    pc = Pc(disk); pc.m[0x7C00:0x7E00] = disk[:512]; pc.ip = 0x7C00; pc.r[DX] = 0x80
    for _ in range(3_000_000):
        if pc.s[CS] == 0x2000: return pc
        try: pc.step()
        except Stop: return pc
    raise AssertionError("boot code did not finish")

payload = random.Random(2).randbytes(430_000)
for spc in (1, 2, 8):
    pc = boot(make_disk(spc, {b"OTHER   BIN": b"x" * 3000, b"BOOTMGR    ": payload}))
    assert pc.s[CS] == 0x2000 and pc.ip == 0 and pc.r[DX] & 255 == 0x80, pc.text
    assert pc.m[0x20000:0x20000 + len(payload)] == payload
    print(f"ok: {spc} sectors per cluster")
pc = boot(make_disk(2, {b"OTHER   BIN": b"x"}))
assert pc.text == "BOOTMGR error", pc.text
d = make_disk(2, {}); d[446] = 0
assert boot(d).text == "Boot error"
print("ok: missing BOOTMGR and missing active partition are reported")

# The bytes embedded in the app must be the ones tested here.
kt = (pathlib.Path(__file__).parents[2] / "app/src/main/java/com/example/imgmounter/BootCode.kt").read_text()
got = [bytes.fromhex("".join(re.findall(r'"([0-9a-f]+)"', block))) for block in re.findall(r"hex\(([^)]*)\)", kt) if '"' in block]
assert got == [build.mbr(), build.vbr()], "BootCode.kt is out of date: run gen.py"
print("ok: BootCode.kt matches the sources")
