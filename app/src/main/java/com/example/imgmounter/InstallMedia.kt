package com.example.imgmounter

import java.io.File
import java.io.IOException

// The layout Apple's createinstallmedia produces, taken from a drive it made: one Mac OS Extended volume
// that the computer boots from, straight into the installer.

private const val BOOT = "AssetData/boot"
private const val MANIFESTS = "$BOOT/Firmware/Manifests"

/** Where the installer's version file lands after unpacking. */
const val MEDIA_VERSION_PATH = "$BOOT/SystemVersion.plist"

/** The major macOS version in a SystemVersion.plist, such as 15 for "15.7.1". */
fun systemMajor(plist: File): Int? = plist.takeIf { it.isFile }?.let {
    Regex("<key>ProductVersion</key>\\s*<string>(\\d+)").find(it.readText())?.groupValues?.get(1)?.toIntOrNull()
}

/** What to take out of the installer's update zip. */
val MEDIA_ZIP_PATHS = listOf(
    "$BOOT/Firmware/usr/standalone/i386/boot.efi",
    "$BOOT/System/Library/KernelCollections/BootKernelExtensions.kc",
    "$BOOT/BridgeVersion.bin", "$BOOT/BridgeVersion.plist", "$BOOT/PlatformSupport.plist",
    "$BOOT/SystemVersion.plist", "$BOOT/BuildManifest.plist",
    "$MANIFESTS/RecoveryBoot", "$MANIFESTS/Boot/restore"
)

private fun plist(body: String) = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
    "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n" +
    "<plist version=\"1.0\">\n<dict>\n$body</dict>\n</plist>\n"

/**
 * Writes [from] to [to] the way createinstallmedia puts it on the drive: identities that erase the disk
 * lose their "Cryptex1," entries, and everything else stays byte for byte. On the 26.7.4 installer this
 * gives the same file as Apple's tool. It reads Apple's tab-indented XML one identity at a time.
 */
fun trimBuildManifest(from: File, to: File) {
    val erase = Regex("<key>RestoreBehavior</key>\\s*<string>Erase</string>")
    to.bufferedWriter().use { out ->
        fun put(line: String) { out.write(line); out.write("\n") }
        fun flush(identity: List<String>) {
            if (!erase.containsMatchIn(identity.joinToString("\n"))) return identity.forEach(::put)
            var end: String? = null // the closing line of the entry being left out
            identity.forEachIndexed { i, line ->
                val indent = line.takeWhile { it == '\t' }
                if (end != null) {
                    if (line == end) end = null
                } else if (line.startsWith("$indent<key>Cryptex1,") && identity.getOrNull(i + 1) == "$indent<dict>") {
                    end = "$indent</dict>"
                } else put(line)
            }
        }
        var identity: MutableList<String>? = null
        from.useLines { lines ->
            for (line in lines) {
                if (line == "\t\t<dict>") identity = mutableListOf()
                val current = identity
                if (current == null) put(line) else {
                    current.add(line)
                    if (line == "\t\t</dict>") { flush(current); identity = null }
                }
            }
        }
        identity?.forEach(::put) // a file that ends early is passed on as it was
    }
}

/**
 * Manifest lines for the files that make the volume bootable. [boot] is the folder the zip was unpacked into,
 * [base] Apple's startup system, kept as one compressed file.
 */
fun mediaLines(boot: File, base: File, chunklist: File?, app: String, work: File): List<String> {
    val lines = linkedMapOf<String, String>()
    fun add(to: String, from: File) { lines[to] = "F\t$to\t${realPath(from.path)}\t420" }
    fun need(path: String) = File(boot, path).takeIf { it.isFile }
        ?: throw IOException("this installer has no ${path.substringAfterLast('/')}")
    fun tree(path: String, to: String) {
        val top = File(boot, path)
        top.walkTopDown().filter { it.isFile }.forEach { add(to + "/" + it.relativeTo(top).invariantSeparatorsPath, it) }
    }
    val core = "/System/Library/CoreServices"
    add("$core/boot.efi", need("$BOOT/Firmware/usr/standalone/i386/boot.efi"))
    add("/System/Library/KernelCollections/BootKernelExtensions.kc", need("$BOOT/System/Library/KernelCollections/BootKernelExtensions.kc"))
    val version = need("$BOOT/SystemVersion.plist")
    add("$core/SystemVersion.plist", version)
    for (name in listOf("BridgeVersion.bin", "BridgeVersion.plist", "PlatformSupport.plist"))
        File(boot, "$BOOT/$name").takeIf { it.isFile }?.let { add("$core/$name", it) }
    File(boot, "$BOOT/BuildManifest.plist").takeIf { it.isFile }?.let {
        val trimmed = File(work, "BuildManifest.plist")
        trimBuildManifest(it, trimmed)
        add("/usr/standalone/i386/SecureBoot.bundle/Contents/Resources/BuildManifest.plist", trimmed)
    }
    // Apple's signatures, used by Macs with secure boot.
    tree("$MANIFESTS/Boot/restore", "/restore")
    tree("$MANIFESTS/RecoveryBoot", "")
    add("/BaseSystem/BaseSystem.dmg", base)
    if (chunklist != null && chunklist.isFile) add("/BaseSystem/BaseSystem.chunklist", chunklist)

    fun made(to: String, text: String) = add(to, File(work, "made-${lines.size}").apply { writeText(text) })
    made("/Library/Preferences/SystemConfiguration/com.apple.Boot.plist",
        plist("\t<key>Kernel Flags</key>\n\t<string>root-dmg=file:///BaseSystem/BaseSystem.dmg</string>\n"))
    val text = version.readText()
    fun value(key: String) = Regex("<key>$key</key>\\s*<string>([^<]*)</string>").find(text)?.groupValues?.get(1) ?: ""
    made("/.IAPhysicalMedia", plist(
        "\t<key>AppName</key>\n\t<string>$app</string>\n" +
            "\t<key>ProductBuildVersion</key>\n\t<string>${value("ProductBuildVersion")}</string>\n" +
            "\t<key>ProductVersion</key>\n\t<string>${value("ProductVersion")}</string>\n"))
    return lines.values.toList()
}
