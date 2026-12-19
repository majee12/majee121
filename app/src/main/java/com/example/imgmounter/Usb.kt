package com.example.imgmounter

/** Gadget filesystems can't read through the FUSE view of /sdcard, so point at the real backing path. */
fun realPath(p: String) = p.replace(Regex("^(/sdcard|/storage/emulated/0|/storage/self/primary)/"), "/data/media/0/")

// '@' stands for '$' (shell variables); swapped in before user values are inserted.
private val START = """
IMG={{IMG}}; RO={{RO}}; CD={{CD}}; ST=/data/local/tmp/imgms.state
[ -f "@IMG" ] || { echo "Image not found"; exit 1; }
C=/config; [ -d @C/usb_gadget ] || C=/sys/kernel/config
G=@(ls -d @C/usb_gadget/*/ 2>/dev/null | head -n 1); G=@{G%/}
L=/sys/class/android_usb/android0
if [ -n "@G" ] && [ -d "@G/configs" ]; then
  U=@(cat @G/UDC 2>/dev/null); [ -n "@U" ] || U=@(ls /sys/class/udc | head -n 1)
  CFG=@(ls -d @G/configs/*/ | head -n 1); CFG=@{CFG%/}
  echo "UDC|@U" > @ST
  for f in @CFG/*; do [ -L "@f" ] && echo "@f|@(readlink "@f")" >> @ST; done
  echo "" > @G/UDC
  for f in @CFG/*; do [ -L "@f" ] && rm "@f"; done
  mkdir -p @G/functions/mass_storage.0
  F=@G/functions/mass_storage.0/lun.0
  echo "" > @F/file 2>/dev/null
  echo @RO > @F/ro 2>/dev/null; echo @CD > @F/cdrom 2>/dev/null; echo 1 > @F/removable 2>/dev/null
  echo "@IMG" > @F/file || { echo "Kernel refused the image"; exit 1; }
  ln -s @G/functions/mass_storage.0 @CFG/f_ms
  grep "ffs.adb" @ST | while IFS='|' read l t; do ln -s "@t" "@l"; done
  echo @U > @G/UDC
elif [ -d @L ]; then
  echo "FN|@(cat @L/functions)" > @ST
  echo 0 > @L/enable
  echo mass_storage,adb > @L/functions
  echo "" > @L/f_mass_storage/lun/file
  echo @RO > @L/f_mass_storage/lun/ro
  echo "@IMG" > @L/f_mass_storage/lun/file || { echo "Kernel refused the image"; exit 1; }
  echo 1 > @L/enable
else
  echo "No USB mass-storage gadget found. This kernel may not support it."; exit 1
fi
echo ok
""".trimIndent()

private val STOP = """
ST=/data/local/tmp/imgms.state
C=/config; [ -d @C/usb_gadget ] || C=/sys/kernel/config
G=@(ls -d @C/usb_gadget/*/ 2>/dev/null | head -n 1); G=@{G%/}
L=/sys/class/android_usb/android0
if [ -n "@G" ] && [ -d "@G/configs" ]; then
  U=@(grep '^UDC|' @ST 2>/dev/null | cut -d'|' -f2); [ -n "@U" ] || U=@(ls /sys/class/udc | head -n 1)
  CFG=@(ls -d @G/configs/*/ | head -n 1); CFG=@{CFG%/}
  echo "" > @G/UDC
  rm -f @CFG/f_ms
  echo "" > @G/functions/mass_storage.0/lun.0/file 2>/dev/null
  grep -v '^UDC|' @ST 2>/dev/null | while IFS='|' read l t; do [ -L "@l" ] || ln -s "@t" "@l"; done
  echo @U > @G/UDC
elif [ -d @L ]; then
  F=@(grep '^FN|' @ST 2>/dev/null | cut -d'|' -f2); [ -n "@F" ] || F=mtp,adb
  echo 0 > @L/enable; echo "" > @L/f_mass_storage/lun/file; echo @F > @L/functions; echo 1 > @L/enable
fi
rm -f @ST
echo done
""".trimIndent()

private fun sh(script: String) = "sh -c " + q(script.replace("@", "$"))

suspend fun usbStatus(): Pair<String, Boolean>? {
    val s = """
        C=/config; [ -d @C/usb_gadget ] || C=/sys/kernel/config
        for F in @C/usb_gadget/*/functions/mass_storage.0/lun.0 /sys/class/android_usb/android0/f_mass_storage/lun; do
          V=@(cat "@F/file" 2>/dev/null)
          if [ -n "@V" ]; then echo "@V|@(cat "@F/ro" 2>/dev/null)"; exit 0; fi
        done
    """.trimIndent()
    val (_, o) = Root.run(sh(s))
    val p = o.lines().lastOrNull().orEmpty().split("|")
    return if (p.size >= 2 && p[0].startsWith("/")) p[0] to (p[1].trim() == "1") else null
}

suspend fun shareUsb(file: String, ro: Boolean, cd: Boolean): String {
    val script = START.replace("@", "$")
        .replace("{{IMG}}", q(realPath(file))).replace("{{RO}}", if (ro) "1" else "0").replace("{{CD}}", if (cd) "1" else "0")
    val (c, o) = Root.run("sh -c " + q(script))
    if (c != 0) {
        stopUsb()
        return o.lines().lastOrNull().orEmpty().ifEmpty { "Could not start USB sharing" }
    }
    return "Sharing ${file.substringAfterLast('/')} over USB (${if (ro) "read-only" else "read-write"})"
}

suspend fun stopUsb(): String {
    val (_, o) = Root.run(sh(STOP))
    return if (o.endsWith("done")) "USB sharing stopped" else o.lines().lastOrNull().orEmpty()
}
