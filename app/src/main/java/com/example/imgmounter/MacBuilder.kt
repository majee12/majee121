package com.example.imgmounter

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

// OpenCore for Macs comes from OpenCore Legacy Patcher (Dortania, BSD 3-Clause). The EFIs are built with it by
// the "Build OCLP EFIs" workflow, and its Mac app can go on the installer drive for the patches after install.

const val OCLP_VERSION = "2.5.1"
private const val OCLP_RELEASES = "https://api.github.com/repos/dortania/OpenCore-Legacy-Patcher/releases?per_page=20"
private const val OCLP_PKG = "https://github.com/dortania/OpenCore-Legacy-Patcher/releases/download/$OCLP_VERSION/OpenCore-Patcher.pkg"
private const val OCLP_PKG_SHA256 = "e4b65f633f97818b26135ba19e528e59dd100a986cf11bdcde62ef51f1e1603a"

/** The models OpenCore Legacy Patcher $OCLP_VERSION supports. */
val OCLP_MODELS: List<String> = (
    "MacBook5,1 MacBook5,2 MacBook6,1 MacBook7,1 MacBook8,1 MacBook9,1 MacBook10,1 " +
    "MacBookAir2,1 MacBookAir3,1 MacBookAir3,2 MacBookAir4,1 MacBookAir4,2 MacBookAir5,1 MacBookAir5,2 " +
    "MacBookAir6,1 MacBookAir6,2 MacBookAir7,1 MacBookAir7,2 MacBookPro4,1 MacBookPro5,1 MacBookPro5,2 " +
    "MacBookPro5,3 MacBookPro5,4 MacBookPro5,5 MacBookPro6,1 MacBookPro6,2 MacBookPro7,1 MacBookPro8,1 " +
    "MacBookPro8,2 MacBookPro8,3 MacBookPro9,1 MacBookPro9,2 MacBookPro10,1 MacBookPro10,2 MacBookPro11,1 " +
    "MacBookPro11,2 MacBookPro11,3 MacBookPro11,4 MacBookPro11,5 MacBookPro12,1 MacBookPro13,1 MacBookPro13,2 " +
    "MacBookPro13,3 MacBookPro14,1 MacBookPro14,2 MacBookPro14,3 MacPro3,1 MacPro4,1 MacPro5,1 " +
    "MacPro6,1 Macmini3,1 Macmini4,1 Macmini5,1 Macmini5,2 Macmini5,3 Macmini6,1 " +
    "Macmini6,2 Macmini7,1 Xserve2,1 Xserve3,1 iMac7,1 iMac8,1 iMac9,1 " +
    "iMac10,1 iMac11,1 iMac11,2 iMac11,3 iMac12,1 iMac12,2 iMac13,1 " +
    "iMac13,2 iMac13,3 iMac14,1 iMac14,2 iMac14,3 iMac14,4 iMac15,1 " +
    "iMac16,1 iMac16,2 iMac17,1 iMac18,1 iMac18,2 iMac18,3"
    ).split(" ")

/** One EFI setting; [values] are pairs of what is sent to the build and what is shown. "" keeps OCLP's own choice. */
class OclpSetting(val group: String, val key: String, val label: String, val values: List<Pair<String, String>>)

/** The tabs, in the order of OpenCore Legacy Patcher's own Settings window. */
val OCLP_GROUPS = listOf("Boot", "Hardware", "Graphics", "SMBIOS", "Security", "Advanced")

private val DEFAULT = "" to "OCLP default"
private val ON_OFF = listOf(DEFAULT, "on" to "On", "off" to "Off")

val OCLP_SETTINGS = listOf(
    OclpSetting("SMBIOS", "spoof", "Model to spoof", listOf(DEFAULT) + ("MacBookAir8,1 MacBookAir9,1 MacBookPro15,1 MacBookPro15,2 " +
        "MacBookPro16,1 Macmini8,1 iMac18,3 iMac19,1 iMac20,1 iMacPro1,1 MacPro7,1").split(" ").map { it to it }),
    OclpSetting("SMBIOS", "level", "Spoof level", listOf(DEFAULT, "None" to "None", "Minimal" to "Minimal (board ID)",
        "Moderate" to "Moderate (model)", "Advanced" to "Advanced (model and serial)")),
    OclpSetting("Security", "sip", "System Integrity Protection", listOf(DEFAULT, "enabled" to "Enabled", "lowered" to "Lowered")),
    OclpSetting("Security", "secureboot", "SecureBootModel", ON_OFF),
    OclpSetting("Security", "amfi", "AMFI", listOf(DEFAULT, "disabled" to "Disabled")),
    OclpSetting("Boot", "verbose", "Verbose boot", ON_OFF),
    OclpSetting("Advanced", "kextdebug", "Kext debug logging", ON_OFF),
    OclpSetting("Boot", "picker", "Boot picker", listOf(DEFAULT, "on" to "Shown", "off" to "Hidden")),
    OclpSetting("Boot", "timeout", "Picker timeout", listOf(DEFAULT, "0" to "Wait for me", "5" to "5 seconds", "10" to "10 seconds", "30" to "30 seconds")),
    // On/off switches, named as in scripts/oclp-build-efis.py.
    OclpSetting("Boot", "firewire", "FireWire boot", ON_OFF),
    OclpSetting("Boot", "nvmeboot", "NVMe boot in firmware", ON_OFF),
    OclpSetting("Boot", "xhciboot", "XHCI (USB 3 card) boot in firmware", ON_OFF),
    OclpSetting("Boot", "vault", "OpenCore vaulting", ON_OFF),
    OclpSetting("Hardware", "thunderboltoff", "Disable Thunderbolt", ON_OFF),
    OclpSetting("Hardware", "wowlan", "Wake on Wireless LAN", ON_OFF),
    OclpSetting("Hardware", "gmux", "Windows GPU switching (GMUX)", ON_OFF),
    OclpSetting("Hardware", "nocpufriend", "Disable CPUFriend", ON_OFF),
    OclpSetting("Hardware", "nothrottle", "Disable firmware throttling", ON_OFF),
    OclpSetting("Hardware", "quadthread", "Force quad thread", ON_OFF),
    OclpSetting("Hardware", "applealc", "AppleALC audio", ON_OFF),
    OclpSetting("Hardware", "otherdrives", "Third-party drive support", ON_OFF),
    OclpSetting("Hardware", "nvmefix", "NVMe power fixes", ON_OFF),
    OclpSetting("Hardware", "trimtimeout", "APFS TRIM timeout", ON_OFF),
    OclpSetting("Hardware", "nohibernatefix", "Disable ConnectDrivers (hibernation)", ON_OFF),
    OclpSetting("Graphics", "ts2", "TeraScale 2 acceleration", ON_OFF),
    OclpSetting("Graphics", "drm", "iMac14,x DRM support", ON_OFF),
    OclpSetting("Graphics", "nvweb", "Nvidia Web Drivers", ON_OFF),
    OclpSetting("Graphics", "output", "Mac Pro output with PC graphics card", ON_OFF),
    OclpSetting("Graphics", "amdgop", "AMD GOP injection", ON_OFF),
    OclpSetting("Graphics", "keplergop", "Nvidia Kepler GOP injection", ON_OFF),
    OclpSetting("Graphics", "demux", "Software demux", ON_OFF),
    OclpSetting("SMBIOS", "nativespoof", "Allow spoofing native models", ON_OFF),
    OclpSetting("Advanced", "ocdebug", "OpenCore debug build", ON_OFF),
    OclpSetting("Advanced", "nvram", "Write to NVRAM", ON_OFF),
    OclpSetting("Advanced", "featureunlock", "FeatureUnlock (Sidecar, AirPlay)", ON_OFF),
    OclpSetting("Advanced", "nomediaanalysis", "Disable mediaanalysisd", ON_OFF),
    OclpSetting("Advanced", "surplus", "Force SurPlus patch", ON_OFF),
    OclpSetting("Advanced", "vmm", "Force VMM patch", ON_OFF),
    OclpSetting("Advanced", "vmmcpuid", "Set VMM bit in CPUID", ON_OFF)
)

/** What the build is asked for: the model, then the changed settings in a fixed order. */
fun oclpRequest(model: String, chosen: Map<String, String>): String =
    (listOf(model) + chosen.filterValues { it.isNotEmpty() }.map { "${it.key}=${it.value}" }.sorted()).joinToString(" ")

/** The name of the release asset for [request]; scripts/oclp-build-efis.py works out the same one. */
fun oclpAsset(request: String): String {
    val model = request.substringBefore(' ').replace(',', '_')
    if (' ' !in request) return "$model.zip"
    val hash = MessageDigest.getInstance("SHA-1").digest(request.toByteArray())
    return model + "-" + hash.take(4).joinToString("") { "%02x".format(it) } + ".zip"
}

/** Downloads the EFI that OpenCore Legacy Patcher built for [request] in this repository's releases. */
suspend fun downloadOclpEfi(cacheDir: File, request: String): File = withContext(Dispatchers.IO) {
    if (BuildConfig.REPO.isEmpty()) throw IOException("Build the app with GitHub Actions to use this")
    val out = File(cacheDir, "oclp-efi").apply { deleteRecursively(); mkdirs() }
    val url = "https://github.com/${BuildConfig.REPO}/releases/download/oclp-efi/${oclpAsset(request)}"
    val zip = File(cacheDir, "dl/oclp-${oclpAsset(request)}")
    zip.delete() // the release asset is replaced under the same name, so never continue an old one
    File(zip.path + ".aria2").delete()
    Downloads.fetch(url, zip, "OCLP EFI for ${request.substringBefore(' ')}")
    ZipInputStream(zip.inputStream().buffered()).use { z ->
        while (true) {
            val e = z.nextEntry ?: break
            val target = File(out, e.name)
            if (!target.canonicalPath.startsWith(out.canonicalPath + File.separator)) throw IOException("Unsafe path in the zip")
            if (e.isDirectory) continue
            target.parentFile?.mkdirs()
            target.outputStream().use { z.copyTo(it) }
        }
    }
    if (!File(out, "EFI/OC/config.plist").exists()) throw IOException("The download has no config.plist")
    out
}

private fun sha256(f: File): String {
    val hash = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { input ->
        val buf = ByteArray(1 shl 20)
        while (true) { val n = input.read(buf); if (n < 0) break; hash.update(buf, 0, n) }
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}

/** OpenCore Legacy Patcher's Mac installer package, downloaded once and checked against its known checksum. */
suspend fun downloadOclpApp(folder: File): File = withContext(Dispatchers.IO) {
    val pkg = File(folder, "OpenCore-Patcher-$OCLP_VERSION.pkg")
    if (pkg.isFile && sha256(pkg) == OCLP_PKG_SHA256) return@withContext pkg
    folder.mkdirs()
    val job = currentCoroutineContext()
    Downloads.fetch(OCLP_PKG, pkg, "OpenCore Legacy Patcher $OCLP_VERSION", { !job.isActive })
    if (sha256(pkg) != OCLP_PKG_SHA256) { pkg.delete(); throw IOException("OpenCore-Patcher.pkg failed its check. Try again") }
    pkg
}

/** The newest official release above the stable $OCLP_VERSION, such as a release candidate, or null if there is none. */
suspend fun latestOclpPreview(): String? = withContext(Dispatchers.IO) {
    val list = JSONArray(ghOpen(OCLP_RELEASES).inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
    fun number(tag: String) = tag.substringBefore('-').split('.').fold(0) { n, p -> n * 1000 + (p.toIntOrNull() ?: 0) }
    (0 until list.length()).map { list.getJSONObject(it).getString("tag_name") }
        .firstOrNull { it.matches(Regex("[0-9A-Za-z._-]+")) && number(it) > number(OCLP_VERSION) }
}

/** The Mac app of preview [tag], checked against the checksum GitHub lists for it. */
suspend fun downloadOclpPreviewApp(folder: File, tag: String): File = withContext(Dispatchers.IO) {
    val url = "https://api.github.com/repos/dortania/OpenCore-Legacy-Patcher/releases/tags/$tag"
    val assets = JSONObject(ghOpen(url).inputStream.use { it.readBytes().toString(Charsets.UTF_8) }).getJSONArray("assets")
    val asset = (0 until assets.length()).map { assets.getJSONObject(it) }
        .firstOrNull { it.getString("name") == "OpenCore-Patcher.pkg" } ?: throw IOException("$tag has no OpenCore-Patcher.pkg")
    val expected = asset.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
        ?: throw IOException("$tag has no checksum, so it can't be verified")
    val pkg = File(folder, "OpenCore-Patcher-$tag.pkg")
    if (pkg.isFile && sha256(pkg).equals(expected, ignoreCase = true)) return@withContext pkg
    folder.mkdirs()
    val job = currentCoroutineContext()
    Downloads.fetch(asset.getString("browser_download_url"), pkg, "OpenCore Legacy Patcher $tag", { !job.isActive })
    if (!sha256(pkg).equals(expected, ignoreCase = true)) { pkg.delete(); throw IOException("The download failed its check. Try again") }
    pkg
}
