package com.example.imgmounter

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

// =============================================================================================
// Windows To Go mode.
//
// Applying a WIM to NTFS and building a BCD store needs Windows' own tools (DISM, bcdboot), and
// those can't run on a phone. So the phone prepares a drive that does it by itself on the first
// PC boot: a UEFI-bootable FAT32 partition with the Windows installer (install.wim split to
// install.swm if needed) plus an answer file that runs wtg.cmd inside Windows Setup (WinPE).
// wtg.cmd creates an NTFS partition in the free space, applies the chosen edition with DISM,
// writes the boot files with bcdboot and restarts into Windows.
// =============================================================================================

private val WTG_CMD = """
@echo off
rem ImgMounter Windows To Go: runs inside Windows Setup on the first boot of this drive.
set BOOTV=%1
set IDX=@IDX@
set LOG=%BOOTV%\wtg\wtg.log
echo [wtg] started > "%LOG%"
set DISKN=
> "%TEMP%\wtg1.txt" echo select volume %BOOTV:~0,1%
>> "%TEMP%\wtg1.txt" echo detail volume
diskpart /s "%TEMP%\wtg1.txt" > "%TEMP%\wtg1.out" 2>&1
for /f "tokens=3" %%a in ('findstr /b /c:"* " "%TEMP%\wtg1.out"') do set DISKN=%%a
echo [wtg] disk %DISKN% >> "%LOG%"
if "%DISKN%"=="" goto fail
set TL=
for %%d in (W V U T S R Q P) do if not exist %%d:\ set TL=%%d
if "%TL%"=="" goto fail
> "%TEMP%\wtg2.txt" echo select disk %DISKN%
>> "%TEMP%\wtg2.txt" echo create partition primary
>> "%TEMP%\wtg2.txt" echo format fs=ntfs quick label=Windows
>> "%TEMP%\wtg2.txt" echo assign letter=%TL%
diskpart /s "%TEMP%\wtg2.txt" >> "%LOG%" 2>&1
if not exist %TL%:\ goto fail
set SRC=%BOOTV%\sources
if exist "%SRC%\install.swm" goto swm
if exist "%SRC%\install.wim" goto wim
if exist "%SRC%\install.esd" goto esd
goto fail
:swm
dism /Apply-Image /ImageFile:"%SRC%\install.swm" /SWMFile:"%SRC%\install*.swm" /Index:%IDX% /ApplyDir:%TL%:\ >> "%LOG%" 2>&1
goto applied
:wim
dism /Apply-Image /ImageFile:"%SRC%\install.wim" /Index:%IDX% /ApplyDir:%TL%:\ >> "%LOG%" 2>&1
goto applied
:esd
dism /Apply-Image /ImageFile:"%SRC%\install.esd" /Index:%IDX% /ApplyDir:%TL%:\ >> "%LOG%" 2>&1
:applied
if errorlevel 1 goto fail
reg load HKLM\WTGSYS %TL%:\Windows\System32\config\SYSTEM >> "%LOG%" 2>&1
reg add HKLM\WTGSYS\ControlSet001\Services\partmgr\Parameters /v SanPolicy /t REG_DWORD /d 4 /f >> "%LOG%" 2>&1
reg add HKLM\WTGSYS\ControlSet001\Control /v PortableOperatingSystem /t REG_DWORD /d 1 /f >> "%LOG%" 2>&1
reg unload HKLM\WTGSYS >> "%LOG%" 2>&1
attrib -s -h -r "%BOOTV%\efi\microsoft\boot\bcd" >> "%LOG%" 2>&1
del /f /q "%BOOTV%\efi\microsoft\boot\bcd" >> "%LOG%" 2>&1
bcdboot %TL%:\Windows /s %BOOTV% /f UEFI >> "%LOG%" 2>&1
if errorlevel 1 goto fail
del /f /q "%BOOTV%\autounattend.xml"
echo [wtg] done >> "%LOG%"
wpeutil reboot
exit /b 0
:fail
echo [wtg] FAILED >> "%LOG%"
exit /b 1
""".trimIndent().replace("\n", "\r\n") + "\r\n"

private fun wtgXml(): String {
    fun comp(arch: String) = """
      <component name="Microsoft-Windows-Setup" processorArchitecture="$arch" publicKeyToken="31bf3856ad364e35" language="neutral" versionScope="nonSxS" xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
        <RunSynchronous>
          <RunSynchronousCommand wcm:action="add">
            <Order>1</Order>
            <Path>cmd /c for %i in (C D E F G H I J K L M N O P Q R S T U V W X Y Z) do @if exist %i:\wtg\wtg.cmd call %i:\wtg\wtg.cmd %i:</Path>
            <Description>Windows To Go</Description>
          </RunSynchronousCommand>
        </RunSynchronous>
      </component>"""
    return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n<unattend xmlns=\"urn:schemas-microsoft-com:unattend\">\r\n  <settings pass=\"windowsPE\">" +
        comp("amd64") + comp("arm64") + comp("x86") + "\r\n  </settings>\r\n</unattend>\r\n"
}

/** [windowsBytes] is only used for virtual images: the free space left for the Windows partition. */
fun buildWtgMedia(
    dir: File, sink: Sink, label0: String, index: Int, windowsBytes: Long,
    cancel: () -> Boolean, progress: (Long, Long) -> Unit
): String {
    val closers = ArrayList<RandomAccessFile>()
    try {
        if (sink.logicalSector != 512) throw IOException("This drive uses " + sink.logicalSector + "-byte sectors, which this mode doesn't support.")
        val root = scanTree(dir, closers, true, true)
        val efi = root.kids.firstOrNull { it.name.equals("efi", true) }?.kids?.firstOrNull { it.name.equals("boot", true) }
        if (efi == null || efi.kids.none { val n = it.name.lowercase(); n.startsWith("boot") && n.endsWith(".efi") })
            throw IOException("No UEFI boot files (efi/boot/boot*.efi) found in this installer.")
        val src = root.kids.firstOrNull { it.name.equals("sources", true) }
        if (src == null || src.kids.none { it.name.lowercase() in listOf("install.swm", "install.wim", "install.esd") })
            throw IOException("No install.wim or install.esd found: this isn't a Windows installer.")
        val image = File(dir, "sources").listFiles()?.firstOrNull { it.name.lowercase() in listOf("install.wim", "install.esd") }
        val editions = image?.let { try { wimInfo(it) } catch (e: Exception) { null } }.orEmpty()
        if (editions.isNotEmpty() && editions.none { it.index == index })
            throw IOException("There is no edition $index. This installer has: " + editions.joinToString { "${it.index} = ${it.name}" })
        val virtual = sink.capacity == Long.MAX_VALUE
        if (virtual && windowsBytes < (16L shl 30)) throw IOException("Windows needs at least 16 GB: raise the partition size.")
        val now = System.currentTimeMillis() / 1000
        root.kids.removeAll { it.name.equals("autounattend.xml", true) || it.name.equals("wtg", true) }
        val wtg = FNode("wtg", true, null, now)
        wtg.kids.add(FNode("wtg.cmd", false, MemContent(WTG_CMD.replace("@IDX@", index.coerceAtLeast(1).toString()).toByteArray(Charsets.US_ASCII)), now))
        root.kids.add(wtg)
        root.kids.add(FNode("autounattend.xml", false, MemContent(wtgXml().toByteArray(Charsets.UTF_8)), now))

        val label = label0.uppercase().map { if (it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-') it else '_' }.joinToString("").take(11).ifEmpty { "WTG_BOOT" }
        val total = totalBytes(root)
        var vs = ((total + total / 50 + (192L shl 20)) / 512 + 2047) / 2048 * 2048
        val winSectors = (windowsBytes / 512 + 2047) / 2048 * 2048
        var plan: FatPlan? = null
        var last: IOException? = null
        for (i in 0 until 8) {
            val diskSectors = if (virtual) 2048 + vs + winSectors + 34 else sink.capacity / 512
            if (!virtual && (diskSectors - 2048 - vs - 34) * 512 < (16L shl 30))
                throw IOException("This drive is too small: the installer takes " + human(vs * 512) + " and Windows needs at least 16 GB more. Use a drive of 32 GB or more.")
            try { plan = buildFat32(root, vs, label, true, diskSectors, 0); break } catch (e: IOException) { last = e; vs = (vs + vs / 10 + 2047) / 2048 * 2048 }
        }
        val p = plan ?: throw (last ?: IOException("Could not size the installer partition"))
        val counting = CountingSink(sink)
        p.write(counting, cancel) { done -> progress(done, total) }
        counting.finish()
        return "Windows To Go drive written. Boot a PC from it in UEFI mode: Windows is applied on the first boot (20-40 minutes), then the PC restarts into Windows."
    } finally {
        for (c in closers) try { c.close() } catch (e: Exception) { }
    }
}
