#!/usr/bin/env python3
"""Points a BCD copied from a working UEFI/GPT Windows To Go drive at a new drive.

Usage: bcd-retarget.py BCD_FILE DISK

DISK has the wtg-install.sh layout (partition 1 = EFI, 3 = Windows). Needs sgdisk and hivexregedit.
The template's boot manager entry identifies its EFI partition, and its default loader identifies its
Windows partition. Every GPT device element naming either one is rewritten. Other elements are left alone.
"""
import re, subprocess, sys, tempfile, uuid

BOOTMGR = "{9dea862c-5cdd-4e70-acc1-f32b344d4795}"
KEY = re.compile(r"^\[.*\\Objects\\(\{[0-9a-fA-F-]+\})\\Elements\\([0-9a-fA-F]{8})\]$")
VAL = re.compile(r'^"Element"=hex\(([0-9a-fA-F]+)\):([0-9a-fA-F,]*)$')


def parse(text):
    """{(object, element): (key line, registry type, bytes)}"""
    out, key = {}, None
    for line in text.splitlines():
        line = line.strip()
        if line.startswith("["):
            m = KEY.match(line)
            key = (m[1].lower(), m[2].lower(), line) if m else None
        elif key and (m := VAL.match(line)):
            out[key[:2]] = (key[2], int(m[1], 16), bytes.fromhex(m[2].replace(",", "")))
    return out


def is_gpt(b):
    """88-byte qualified-partition device on a GPT disk."""
    return len(b) == 88 and b[16:20] == b"\x06\0\0\0" and b[24:28] == b"\x48\0\0\0" and b[48:56] == bytes(8)


def retarget(text, disk, esp, win):
    """Returns .reg text that changes only the matching device elements. disk/esp/win are uuid.UUID."""
    el = parse(text)

    def part_of(obj, element):
        v = el.get((obj, element))
        if not v or not is_gpt(v[2]):
            raise ValueError(f"template: {obj} element {element} is not a GPT partition (MBR and VHD aren't supported)")
        return v[2][32:48]

    d = el.get((BOOTMGR, "23000003"))
    if not d:
        raise ValueError("template: the boot manager has no default entry")
    loader = d[2].decode("utf-16-le").rstrip("\0").lower()
    mapping = {part_of(BOOTMGR, "11000001"): esp.bytes_le, part_of(loader, "21000001"): win.bytes_le}
    if len(mapping) != 2:
        raise ValueError("template: EFI and Windows are the same partition")

    out = ["Windows Registry Editor Version 5.00", ""]
    for (obj, element), (line, kind, b) in el.items():
        if element in ("11000001", "21000001") and is_gpt(b) and b[32:48] in mapping:
            new = b[:32] + mapping[b[32:48]] + b[48:56] + disk.bytes_le + b[72:]
            out += [line, f'"Element"=hex({kind:x}):' + ",".join(f"{x:02x}" for x in new), ""]
    return "\n".join(out)


def guid(args, label):
    out = subprocess.check_output(["sgdisk", *args], text=True)
    return uuid.UUID(re.search(label + r":\s*([0-9A-Fa-f-]{36})", out)[1])


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    bcd, dev = sys.argv[1:]
    disk = guid(["-p", dev], r"Disk identifier \(GUID\)")
    esp, win = (guid(["-i", n, dev], "Partition unique GUID") for n in ("1", "3"))
    text = subprocess.check_output(["hivexregedit", "--export", "--prefix", "BCD", bcd, "\\"], text=True)
    try:
        reg = retarget(text, disk, esp, win)
    except ValueError as e:
        sys.exit(f"bcd-retarget: {e}")
    with tempfile.NamedTemporaryFile("w", suffix=".reg") as f:
        f.write(reg)
        f.flush()
        subprocess.check_call(["hivexregedit", "--merge", "--prefix", "BCD", bcd, f.name])


if __name__ == "__main__":
    main()
