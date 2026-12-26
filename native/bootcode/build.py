import pathlib, subprocess, tempfile
here = pathlib.Path(__file__).parent

def assemble(name, origin):
    t = pathlib.Path(tempfile.mkdtemp())
    subprocess.check_call(["as", "--32", here / (name + ".s"), "-o", t / "o"])
    subprocess.check_call(["ld", "-m", "elf_i386", "-Ttext", hex(origin), "--oformat", "binary", "-o", t / "b", t / "o"])
    return (t / "b").read_bytes()

def mbr(): return assemble("mbr", 0x600 - 0)
def vbr(): return assemble("fat32vbr", 0x7C5A)
