#!/usr/bin/env python3
"""Tests the rewrite logic on a made-up export (no real BCD or hivex tools needed)."""
import importlib.util, pathlib, uuid
spec = importlib.util.spec_from_file_location("r", pathlib.Path(__file__).with_name("bcd-retarget.py"))
r = importlib.util.module_from_spec(spec); spec.loader.exec_module(r)

U = [uuid.uuid4() for _ in range(7)]
old_disk, old_esp, old_win, other, disk, esp, win = U
LOADER = "{11111111-2222-3333-4444-555555555555}"

def dev(part):
    return (bytes(16) + b"\x06\0\0\0" + bytes(4) + b"\x48\0\0\0" + bytes(4) + part.bytes_le + bytes(8)
            + old_disk.bytes_le + bytes(16))

def key(obj, el, kind, data):
    return f'[BCD\\Objects\\{obj}\\Elements\\{el}]\n"Element"=hex({kind}):' + ",".join(f"{x:02x}" for x in data) + "\n\n"

text = (key(r.BOOTMGR, "11000001", 3, dev(old_esp)) + key(r.BOOTMGR, "23000003", 1, (LOADER + "\0").encode("utf-16-le"))
        + key(LOADER, "11000001", 3, dev(old_win)) + key(LOADER, "21000001", 3, dev(old_win))
        + key("{99999999-0000-0000-0000-000000000000}", "11000001", 3, dev(other)))
got = r.parse(r.retarget(text, disk, esp, win))
assert len(got) == 3, got.keys()
for k, part in [((r.BOOTMGR, "11000001"), esp), ((LOADER, "11000001"), win), ((LOADER, "21000001"), win)]:
    b = got[k][2]
    assert len(b) == 88 and b[32:48] == part.bytes_le and b[56:72] == disk.bytes_le
print("ok")
