package com.example.imgmounter

import java.io.File
import java.io.IOException

// Sierra and older. The drive is Apple's BaseSystem volume, with its "Packages" link replaced by the
// real packages from InstallESD.dmg. No installer .app is needed on it.

private val LEGACY_NAMES = setOf("installesd.dmg", "installos.dmg", "installmacosx.dmg", "installmacosx.pkg",
    "installesd.img", "installos.img", "installmacosx.img")

/** Apple's own download names for Yosemite, El Capitan and Sierra, or an InstallESD.dmg taken from an app. */
fun isLegacyInstaller(f: File) = f.name.lowercase() in LEGACY_NAMES

class LegacySource(val baseDmg: File, val removals: List<String>, val lines: List<String>, val bytes: Long)

private const val PACKAGES = "/System/Installation/Packages"

suspend fun legacySource(sevenZip: String, input: File, work: File, step: (String) -> Unit): LegacySource {
    suspend fun unpack(archive: File, into: String): File {
        val dir = File(work, into)
        step("Unpacking ${archive.name}")
        // 7-Zip can report warnings on Apple images, so what counts is whether the files arrive.
        Root.stream(ns("${q(sevenZip)} x -y -bb1 -o${q(realPath(dir.path))} ${q(realPath(archive.path))} 2>&1")) { line ->
            line.startsWith("- ").also { if (it) Live.add(line.drop(2)) }
        }
        return dir
    }
    fun find(dir: File, name: String) = dir.walkTopDown().firstOrNull { it.name.equals(name, ignoreCase = true) }

    var esd = input
    if (!input.nameWithoutExtension.equals("InstallESD", ignoreCase = true)) {
        var outer = unpack(input, "outer")
        if (find(outer, "InstallESD.dmg") == null) {
            val pkg = outer.walkTopDown().firstOrNull { it.isFile && isPkg(it.name) }
                ?: throw IOException("no installer package was found in ${input.name}")
            outer = unpack(pkg, "package")
        }
        esd = find(outer, "InstallESD.dmg") ?: throw IOException("InstallESD.dmg wasn't found in ${input.name}")
    }
    var contents = unpack(esd, "esd")
    if (find(contents, "BaseSystem.dmg") == null) {
        // Some images come out as partition files first.
        val volume = contents.walkTopDown().filter { it.isFile && it.extension.equals("hfs", true) }
            .maxByOrNull { it.length() }
        if (volume != null) contents = unpack(volume, "volume")
    }
    val base = find(contents, "BaseSystem.dmg") ?: throw IOException("BaseSystem.dmg wasn't found in ${esd.name}")
    val chunklist = find(contents, "BaseSystem.chunklist") ?: throw IOException("BaseSystem.chunklist wasn't found in ${esd.name}")
    val packages = find(contents, "Packages")?.takeIf { it.isDirectory }
        ?: throw IOException("the Packages folder wasn't found in ${esd.name}")

    val (lines, bytes) = scanTree(packages, PACKAGES)
    val rootFiles = listOf(base, chunklist).map { "F\t/${it.name}\t${realPath(it.path)}\t420" }
    return LegacySource(base, listOf("R\t$PACKAGES\t-"), lines + rootFiles, bytes + base.length() + chunklist.length())
}
