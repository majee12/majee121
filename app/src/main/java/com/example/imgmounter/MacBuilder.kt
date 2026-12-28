package com.example.imgmounter

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.w3c.dom.Element

/** [max] is the newest macOS Apple supports on the model (10 = older than Big Sur). */
class MacModel(val id: String, val max: Int, val avx2: Boolean)

private fun group(max: Int, avx2: Boolean, ids: String) = ids.split(" ").map { MacModel(it, max, avx2) }

val MAC_MODELS: List<MacModel> =
    group(10, false, "MacBook5,2 MacBook6,1 MacBook7,1 MacBookAir2,1 MacBookAir3,1 MacBookAir3,2 MacBookAir4,1 MacBookAir4,2 MacBookAir5,1 MacBookAir5,2 MacBookPro4,1 MacBookPro5,1 MacBookPro5,2 MacBookPro5,3 MacBookPro5,4 MacBookPro5,5 MacBookPro6,2 MacBookPro7,1 MacBookPro8,1 MacBookPro8,2 MacBookPro8,3 MacBookPro9,1 MacBookPro9,2 MacBookPro10,1 MacBookPro10,2 iMac9,1 iMac10,1 iMac11,2 iMac11,3 iMac12,1 iMac12,2 iMac13,1 iMac13,2 Macmini3,1 Macmini4,1 Macmini5,1 Macmini6,1 Macmini6,2 MacPro3,1 MacPro4,1 MacPro5,1 Xserve3,1") +
    group(10, true, "iMac14,1 iMac14,2") +
    group(11, true, "MacBook8,1 MacBookAir6,1 MacBookAir6,2 MacBookPro11,1 MacBookPro11,2 iMac14,4 iMac15,1") +
    group(12, true, "MacBook9,1 MacBookAir7,1 MacBookAir7,2 MacBookPro11,4 MacBookPro12,1 MacBookPro13,1 MacBookPro13,3 iMac16,1 iMac17,1 Macmini7,1") +
    group(12, false, "MacPro6,1") +
    group(13, true, "MacBook10,1 MacBookPro14,1 MacBookPro14,3 iMac18,1 iMac18,3") +
    group(14, true, "MacBookAir8,1 MacBookAir8,2") +
    group(15, true, "MacBookAir9,1 MacBookPro15,1 MacBookPro15,2 MacBookPro16,3 iMac19,1 iMacPro1,1 Macmini8,1") +
    group(26, true, "MacBookPro16,1 MacBookPro16,2 MacBookPro16,4 iMac20,1 iMac20,2 MacPro7,1")

val MACOS = listOf(11 to "Big Sur", 12 to "Monterey", 13 to "Ventura", 14 to "Sonoma", 15 to "Sequoia", 26 to "Tahoe")

fun suggestedSpoof(m: MacModel, os: Int): String? = when {
    m.max >= os -> null
    m.id.startsWith("iMac") -> "iMac20,1"
    m.id.startsWith("MacPro") || m.id.startsWith("Xserve") -> "MacPro7,1"
    m.id.startsWith("Macmini") && os <= 15 -> "Macmini8,1"
    else -> "MacBookPro16,2"
}

class EfiOptions(
    val model: MacModel, val os: Int, val spoof: String?, val picker: Boolean, val timeout: Int,
    val verbose: Boolean, val kextDebug: Boolean, val ocDebug: Boolean, val sip: Long, val secureBoot: Boolean,
    val noAmfi: Boolean, val skipCheck: Boolean, val updates: Boolean, val kexts: Set<String>, val extraArgs: String
)

val EXTRA_KEXTS = listOf("WhateverGreen" to "graphics fixes", "FeatureUnlock" to "Sidecar, AirPlay",
    "NVMeFix" to "third-party NVMe", "AirportBrcmFixup" to "Broadcom Wi-Fi cards")

private fun addKext(cacheDir: File, name: String, into: File) {
    val release = JSONObject(ghOpen("https://api.github.com/repos/acidanthera/$name/releases/latest").inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
    val assets = release.getJSONArray("assets")
    val asset = (0 until assets.length()).map { assets.getJSONObject(it) }
        .firstOrNull { it.getString("name").endsWith("-RELEASE.zip") } ?: throw IOException("$name has no RELEASE download")
    val zip = File(cacheDir, "dl/$name-${release.getString("tag_name")}.zip")
    Downloads.fetch(asset.getString("browser_download_url"), zip, "$name.kext")
    val bytes = zip.readBytes()
    zip.delete()
    val want = asset.optString("digest").removePrefix("sha256:")
    val got = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    if (want.length == 64 && !want.equals(got, true)) throw IOException("$name failed its checksum")
    ZipInputStream(bytes.inputStream()).use { z ->
        while (true) {
            val e = z.nextEntry ?: break
            if (e.isDirectory || !e.name.startsWith("$name.kext/") || e.name.contains("/PlugIns/")) continue
            val target = File(into, e.name)
            if (!target.canonicalPath.startsWith(into.canonicalPath + File.separator)) throw IOException("Unsafe path in the zip")
            target.parentFile?.mkdirs()
            target.outputStream().use { z.copyTo(it) }
        }
    }
    if (!File(into, "$name.kext/Contents/Info.plist").exists()) throw IOException("$name has an unexpected layout")
}

private fun read(e: Element): Any {
    val kids = (0 until e.childNodes.length).mapNotNull { e.childNodes.item(it) as? Element }
    return when (e.tagName) {
        "dict" -> LinkedHashMap<String, Any>().also { m -> kids.chunked(2).forEach { m[it[0].textContent] = read(it[1]) } }
        "array" -> kids.map { read(it) }
        "string" -> e.textContent
        "integer" -> e.textContent.trim().toLong()
        "true" -> true
        "false" -> false
        "data" -> android.util.Base64.decode(e.textContent, android.util.Base64.DEFAULT)
        else -> throw IOException("Unexpected <${e.tagName}> in Sample.plist")
    }
}

private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

private fun write(v: Any?, out: StringBuilder) {
    when (v) {
        is Map<*, *> -> { out.append("<dict>\n"); v.forEach { (k, x) -> out.append("<key>").append(esc(k as String)).append("</key>\n"); write(x, out) }; out.append("</dict>\n") }
        is List<*> -> { out.append("<array>\n"); v.forEach { write(it, out) }; out.append("</array>\n") }
        is String -> out.append("<string>").append(esc(v)).append("</string>\n")
        is Boolean -> out.append(if (v) "<true/>\n" else "<false/>\n")
        is Long -> out.append("<integer>").append(v).append("</integer>\n")
        is ByteArray -> out.append("<data>").append(android.util.Base64.encodeToString(v, android.util.Base64.NO_WRAP)).append("</data>\n")
        else -> throw IOException("Can't write that value to config.plist")
    }
}

@Suppress("UNCHECKED_CAST")
private fun MutableMap<String, Any>.dict(key: String) =
    this[key] as? MutableMap<String, Any> ?: throw IOException("Sample.plist has no $key section")

@Suppress("UNCHECKED_CAST")
private fun config(sample: File, o: EfiOptions, kexts: List<String>): String {
    val xml = sample.readText().replace(Regex("<!DOCTYPE[^>]*>"), "")
    val top = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream()).documentElement
    val first = (0 until top.childNodes.length).mapNotNull { top.childNodes.item(it) as? Element }.first()
    val root = read(first) as MutableMap<String, Any>
    root.keys.removeAll { it.startsWith("#") }
    // Drop the sample's demonstration entries.
    for (k in listOf("Add", "Delete", "Patch")) root.dict("ACPI")[k] = emptyList<Any>()
    for (k in listOf("MmioWhitelist", "Patch")) root.dict("Booter")[k] = emptyList<Any>()
    for (k in listOf("Add", "Delete")) root.dict("DeviceProperties")[k] = emptyMap<String, Any>()
    val kernel = root.dict("Kernel")
    for (k in listOf("Block", "Force", "Patch")) kernel[k] = emptyList<Any>()
    kernel["Add"] = kexts.map { mapOf("Arch" to "x86_64", "BundlePath" to "$it.kext", "Comment" to it, "Enabled" to true,
        "ExecutablePath" to "Contents/MacOS/$it", "MaxKernel" to "", "MinKernel" to "", "PlistPath" to "Contents/Info.plist") }
    kernel.dict("Quirks").apply { put("DisableLinkeditJettison", true); put("PanicNoKextDump", true); put("CustomSMBIOSGuid", o.spoof != null) }
    val misc = root.dict("Misc")
    misc["Entries"] = emptyList<Any>(); misc["Tools"] = emptyList<Any>()
    misc.dict("Boot").apply { put("ShowPicker", o.picker); put("Timeout", o.timeout.toLong()); put("PickerMode", "Builtin") }
    misc.dict("Security").apply { put("ScanPolicy", 0L); put("SecureBootModel", if (o.secureBoot) "Default" else "Disabled"); put("Vault", "Optional") }
    if (o.ocDebug) misc.dict("Debug").apply { put("AppleDebug", true); put("ApplePanic", true); put("DisableWatchDog", true); put("Target", 67L) }

    val args = mutableListOf<String>()
    if (o.verbose) args += "-v"
    if (o.kextDebug) args += listOf("keepsyms=1", "debug=0x100", "-liludbgall")
    if (o.noAmfi) args += "amfi=0x80"
    if (o.skipCheck) args += "-no_compat_check"
    if (o.updates) args += "revpatch=sbvmm"
    if (o.extraArgs.isNotBlank()) args += o.extraArgs.trim()
    val apple = "7C436110-AB2A-4BBB-A880-FE41995C9F82"
    val nvram = root.dict("NVRAM")
    nvram.dict("Add").dict(apple).apply {
        put("boot-args", args.joinToString(" "))
        put("csr-active-config", ByteArray(4) { (o.sip shr (8 * it)).toByte() })
    }
    val delete = nvram.dict("Delete")
    delete[apple] = ((delete[apple] as? List<*>).orEmpty().filterNotNull() + listOf("boot-args", "csr-active-config")).distinct()

    val info = root.dict("PlatformInfo")
    val spoof = o.spoof != null
    info["Automatic"] = true
    for (k in listOf("UpdateSMBIOS", "UpdateDataHub", "UpdateNVRAM")) info[k] = spoof
    info["UpdateSMBIOSMode"] = if (spoof) "Custom" else "Create"
    // Serial fields stay empty so none are invented.
    info.dict("Generic").apply {
        put("SystemProductName", o.spoof ?: o.model.id)
        put("MLB", ""); put("SystemSerialNumber", ""); put("SystemUUID", ""); put("ROM", ByteArray(0))
    }
    val drivers = root.dict("UEFI")["Drivers"] as List<MutableMap<String, Any>>
    val runtime = drivers.firstOrNull { it["Path"] == "OpenRuntime.efi" } ?: throw IOException("Sample.plist has no OpenRuntime.efi entry")
    runtime["Enabled"] = true
    root.dict("UEFI")["Drivers"] = listOf(runtime)

    val out = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<plist version=\"1.0\">\n")
    write(root, out)
    return out.append("</plist>\n").toString()
}

/** Builds a folder holding EFI/BOOT and EFI/OC. */
suspend fun buildMacEfi(cacheDir: File, o: EfiOptions): File = withContext(Dispatchers.IO) {
    val oc = downloadOpenCore(cacheDir)
    val out = File(cacheDir, "mac-efi").apply { deleteRecursively() }
    val dir = File(out, "EFI/OC")
    for (s in listOf("ACPI", "Drivers", "Kexts", "Resources", "Tools")) File(dir, s).mkdirs()
    for (p in listOf("EFI/BOOT/BOOTx64.efi", "EFI/OC/OpenCore.efi", "EFI/OC/Drivers/OpenRuntime.efi"))
        File(oc, "X64/$p").copyTo(File(out, p).apply { parentFile?.mkdirs() }, overwrite = true)
    // Lilu first: the others are its plugins.
    val names = mutableListOf("Lilu", "RestrictEvents")
    if (o.os >= 13 && !o.model.avx2) names += "CryptexFixup"
    names += EXTRA_KEXTS.map { it.first }.filter { it in o.kexts }
    for (n in names) { Live.add("$n.kext"); addKext(cacheDir, n, File(dir, "Kexts")) }
    File(dir, "config.plist").writeText(config(File(oc, "Docs/Sample.plist"), o, names))
    out
}

/** Downloads the EFI that OpenCore Legacy Patcher built for [model] in this repository's releases. */
suspend fun downloadOclpEfi(cacheDir: File, model: String): File = withContext(Dispatchers.IO) {
    if (BuildConfig.REPO.isEmpty()) throw IOException("Build the app with GitHub Actions to use this")
    val out = File(cacheDir, "oclp-efi").apply { deleteRecursively(); mkdirs() }
    val url = "https://github.com/${BuildConfig.REPO}/releases/download/oclp-efi/${model.replace(',', '_')}.zip"
    val zip = File(cacheDir, "dl/oclp-${model.replace(',', '_')}.zip")
    zip.delete() // the release asset is replaced under the same name, so never continue an old one
    File(zip.path + ".aria2").delete()
    Downloads.fetch(url, zip, "OCLP EFI for $model")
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
