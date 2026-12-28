package com.example.imgmounter

/** Gadget drivers can't read through the FUSE view of /sdcard, so point at the real backing path. */
fun realPath(p: String) = p.replace(Regex("^(/sdcard|/storage/emulated/0|/storage/self/primary)/"), "/data/media/0/")

// '@' stands for '$' (shell variables); it is swapped in before any user value is inserted.
private fun hdr(img: String = "''", ro: String = "0", cd: String = "0", mode: String = "auto") =
    "IMG=$img; RO=$ro; CD=$cd; MODE=$mode; M=none\n"

private val COMMON = """
ST=/data/local/tmp/imgms.state
C=/config; [ -d @C/usb_gadget ] || C=/sys/kernel/config
G=@(ls -d @C/usb_gadget/*/ 2>/dev/null | head -n 1); G=@{G%/}
L=/sys/class/android_usb/android0

# Look for a mass-storage LUN node in all the places kernels put it.
find_lun() {
  for d in /config/usb_gadget/*/functions/mass_storage.0/lun.0 /sys/kernel/config/usb_gadget/*/functions/mass_storage.0/lun.0 \
    /sys/class/android_usb/android0/f_mass_storage/lun /sys/class/android_usb/android0/f_mass_storage/lun0 \
    /sys/class/android_usb/f_mass_storage/lun0 /sys/devices/virtual/android_usb/android0/f_mass_storage/lun \
    /sys/devices/platform/*/gadget/lun0 /sys/devices/platform/*/*/gadget/lun0 /sys/devices/platform/*/*/*/gadget/lun0 \
    /sys/devices/soc/*/*/gadget/lun0 /sys/devices/*/gadget/lun0; do
    if [ -e "@d/file" ]; then echo "@d"; return 0; fi
  done
  return 1
}

# ro/cdrom can only change while no file is attached, so eject first.
set_lun() {
  echo "" > "@1/file" 2>/dev/null
  echo @RO > "@1/ro" 2>/dev/null; echo @CD > "@1/cdrom" 2>/dev/null; echo 1 > "@1/removable" 2>/dev/null
  echo "@IMG" > "@1/file" 2>/dev/null
  # Read-write only: skip the forced flush after every write. Faster; eject on the PC before disconnecting.
  [ "@RO" = 0 ] && echo 0 > "@1/nofua" 2>/dev/null
  [ "@(cat "@1/file" 2>/dev/null)" = "@IMG" ]
}

# Method 1: ask Android's init to switch the USB mode (sys.usb.config), then use the LUN it creates.
try_prop() {
  echo "PROP|@(getprop sys.usb.config)" > @ST
  setprop sys.usb.config mass_storage,adb
  for i in 1 2 3 4 5 6; do
    sleep 1
    D=@(find_lun) && set_lun "@D" && { M=setprop; return 0; }
  done
  return 1
}

# Method 2: build the mass_storage function by hand in configfs.
try_cfg() {
  [ -n "@G" ] && [ -d "@G/configs" ] || return 1
  U=@(cat @G/UDC 2>/dev/null); [ -n "@U" ] || U=@(ls /sys/class/udc | head -n 1)
  CFG=@(ls -d @G/configs/*/ | head -n 1); CFG=@{CFG%/}
  echo "UDC|@U" > @ST
  for f in @CFG/*; do [ -L "@f" ] && echo "@f|@(readlink "@f")" >> @ST; done
  echo "" > @G/UDC
  for f in @CFG/*; do [ -L "@f" ] && rm "@f"; done
  mkdir -p @G/functions/mass_storage.0
  set_lun @G/functions/mass_storage.0/lun.0 || return 1
  ln -s @G/functions/mass_storage.0 @CFG/f_ms
  grep "ffs.adb" @ST | while IFS='|' read l t; do ln -s "@t" "@l"; done
  echo @U > @G/UDC
  M=configfs
}

# Method 3: old android_usb sysfs interface.
try_legacy() {
  [ -d @L ] || return 1
  echo "FN|@(cat @L/functions)" > @ST
  echo 0 > @L/enable
  echo mass_storage,adb > @L/functions
  echo 1 > @L/enable; sleep 1
  D=@(find_lun) && set_lun "@D" && { M=legacy; return 0; }
  return 1
}

undo() {
  D=@(find_lun) && echo "" > "@D/file" 2>/dev/null
  if [ -f @ST ]; then
    if grep -q '^UDC|' @ST && [ -n "@G" ]; then
      U=@(grep '^UDC|' @ST | cut -d'|' -f2)
      CFG=@(ls -d @G/configs/*/ | head -n 1); CFG=@{CFG%/}
      echo "" > @G/UDC; rm -f @CFG/f_ms
      grep -v -e '^UDC|' -e '^PROP|' -e '^FN|' @ST | while IFS='|' read l t; do [ -L "@l" ] || ln -s "@t" "@l"; done
      echo @U > @G/UDC
    fi
    P=@(grep '^PROP|' @ST | cut -d'|' -f2-); [ -n "@P" ] && setprop sys.usb.config "@P"
    F=@(grep '^FN|' @ST | cut -d'|' -f2-)
    if [ -n "@F" ]; then echo 0 > @L/enable; echo "@F" > @L/functions; echo 1 > @L/enable; fi
  fi
  rm -f @ST
}
""".trimIndent()

private val START = """
[ -f "@IMG" ] || { echo "Image not found"; exit 1; }
case "@MODE" in
  setprop) try_prop || { undo; echo "setprop method failed"; exit 1; } ;;
  configfs) try_cfg || { undo; echo "configfs method failed"; exit 1; } ;;
  legacy) try_legacy || { undo; echo "legacy method failed"; exit 1; } ;;
  *) try_prop || { undo; try_cfg; } || { undo; try_legacy; } || { undo; echo "No method worked. This kernel may not support USB mass storage."; exit 1; } ;;
esac
echo "ok:@M"
""".trimIndent()

private val DIAG = """
echo "device: @(getprop ro.product.model), Android @(getprop ro.build.version.release), SELinux @(getenforce 2>&1)"
echo "sys.usb.config=@(getprop sys.usb.config) state=@(getprop sys.usb.state) configfs=@(getprop sys.usb.configfs)"
echo "udc: @(ls /sys/class/udc 2>&1) state: @(cat /sys/class/udc/*/state 2>&1) link: @(cat /sys/class/udc/*/current_speed 2>&1)"
echo "gadget dir: @G  UDC=@(cat @G/UDC 2>&1)"
echo "functions: @(ls @G/functions 2>&1 | tr '\n' ' ')"
echo "config links: @(ls @G/configs/*/ 2>&1 | tr '\n' ' ')"
echo "lun node: @(find_lun 2>&1)"
echo "legacy android_usb: @(ls @L 2>&1 | head -n 4 | tr '\n' ' ')"
echo "kernel config: @(zcat /proc/config.gz 2>/dev/null | grep -i MASS_STORAGE | tr '\n' ' ')"
echo "modules: @(ls /sys/module 2>/dev/null | grep -i -e mass -e usb_f | tr '\n' ' ')"
""".trimIndent()

private fun sh(script: String) = "sh -c " + q(script.replace("@", "$"))

suspend fun usbStatus(): Pair<String, Boolean>? {
    val body = """D=@(find_lun) || exit 0
V=@(cat "@D/file" 2>/dev/null)
[ -n "@V" ] && echo "@V|@(cat "@D/ro" 2>/dev/null)"""
    val (_, o) = Root.run(sh(hdr() + COMMON + "\n" + body))
    val p = o.lines().lastOrNull().orEmpty().split("|")
    return if (p.size >= 2 && p[0].startsWith("/")) p[0] to (p[1].trim() == "1") else null
}

suspend fun shareUsb(file: String, ro: Boolean, cd: Boolean, mode: String): String {
    // Switching the port to share would disconnect a drive being written.
    Locks.blocked(Locks.DRIVE, Locks.file(file))?.let { return "Failed: $it" }
    val script = (hdr(q(realPath(file)), if (ro) "1" else "0", if (cd) "1" else "0", mode) + COMMON + "\n" + START).replace("@", "$")
    val (c, o) = Root.run("sh -c " + q(script))
    if (c != 0) {
        stopUsb()
        return o.lines().lastOrNull().orEmpty().ifEmpty { "Could not start USB sharing" }
    }
    val m = o.lines().lastOrNull().orEmpty().removePrefix("ok:")
    return "Sharing ${file.substringAfterLast('/')} (${if (ro) "read-only" else "read-write"}) via $m"
}

suspend fun stopUsb(): String {
    val (_, o) = Root.run(sh(hdr() + COMMON + "\nsync\nundo\nsync\necho done"))
    return if (o.endsWith("done")) "USB sharing stopped" else o.lines().lastOrNull().orEmpty()
}

suspend fun usbDiag(): String = Root.run(sh(hdr() + COMMON + "\n" + DIAG)).second
