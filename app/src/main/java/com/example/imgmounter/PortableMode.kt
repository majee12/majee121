package com.example.imgmounter

/**
 * Answer file for a Windows applied straight from the phone. Windows reads Windows\Panther\unattend.xml
 * on its first boot, and the specialize pass sets the same two values as the Windows To Go script:
 * SanPolicy 4 keeps the PC's internal disks offline, PortableOperatingSystem marks a portable install.
 */
fun portableXml(): String {
    val commands = listOf(
        """reg add HKLM\SYSTEM\CurrentControlSet\Services\partmgr\Parameters /v SanPolicy /t REG_DWORD /d 4 /f""",
        """reg add HKLM\SYSTEM\CurrentControlSet\Control /v PortableOperatingSystem /t REG_DWORD /d 1 /f"""
    ).mapIndexed { i, c ->
        "<RunSynchronousCommand wcm:action=\"add\"><Order>${i + 1}</Order><Path>cmd /c $c</Path></RunSynchronousCommand>"
    }.joinToString("")
    val components = listOf("amd64", "arm64", "x86").joinToString("") { arch ->
        "<component name=\"Microsoft-Windows-Deployment\" processorArchitecture=\"$arch\" publicKeyToken=\"31bf3856ad364e35\" " +
            "language=\"neutral\" versionScope=\"nonSxS\" xmlns:wcm=\"http://schemas.microsoft.com/WMIConfig/2002/State\">" +
            "<RunSynchronous>$commands</RunSynchronous></component>"
    }
    return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n<unattend xmlns=\"urn:schemas-microsoft-com:unattend\">" +
        "<settings pass=\"specialize\">$components</settings></unattend>\r\n"
}
