package com.example.imgmounter

import java.io.File

/**
 * A userspace (FUSE) filesystem driver bundled as jniLibs/<abi>/lib<name>.so. Android extracts these with the
 * exec bit set (useLegacyPackaging = true), so they run from nativeLibraryDir. They are used only when the kernel
 * can't mount a filesystem, so the app doesn't depend on which drivers the phone's kernel was built with.
 * Built by scripts/build-drivers.sh. A driver that wasn't bundled simply isn't offered.
 */
class FsDriver(
    /** Filesystem type this driver serves, using the names mountImage uses (ext4, ntfs, exfat, hfsplus, apfs). */
    val fs: String,
    /** File inside nativeLibraryDir. */
    val libName: String,
    /** Shown in messages. */
    val title: String,
    /** Extra options for mounts other apps should reach: without allow_other only root can open a FUSE mount. */
    val shared: String = "-o allow_other",
    /** Mount options for ro/rw. The build script checks these flags against the driver's --help output. */
    val args: (ro: Boolean) -> String
)

object Drivers {
    /** Set once from MainActivity: applicationInfo.nativeLibraryDir. */
    @Volatile var nativeDir: String = ""

    /** Exposes a byte range of an image as a plain file, so no kernel loop device is needed (native/imgview). */
    const val IMGVIEW_LIB = "libimgview.so"

    val all: List<FsDriver> = listOf(
        FsDriver("ntfs", "libntfs3g.so", "ntfs-3g", shared = "-o allow_other,umask=000", args = { ro -> if (ro) "-o ro,windows_names" else "-o rw,windows_names" }),
        FsDriver("ext4", "libfuse2fs.so", "fuse2fs") { ro -> if (ro) "-o ro" else "-o rw" },
        FsDriver("exfat", "libexfatfuse.so", "exfat-fuse", shared = "-o allow_other,umask=0", args = { ro -> if (ro) "-o ro" else "-o rw" }),
        // hfsfuse cannot write, so --force (open despite an unclean journal) changes nothing on the volume.
        FsDriver("hfsplus", "libhfsfuse.so", "hfsfuse (read-only)", shared = "-o allow_other", args = { _ -> "--force -o ro" }),
        // Read-write HFS+. Only asked for when a volume is mounted with Read-only off; hfsfuse stays as the fallback.
        FsDriver("hfsplus-rw", "liblklfuse.so", "lklfuse", shared = "-o allow_other", args = { _ -> "-o type=hfsplus" }),
        // Read-write APFS (linux-apfs-rw inside the same program). apfs-fuse below stays as the read-only fallback.
        FsDriver("apfs-rw", "liblklfuse.so", "lklfuse APFS", shared = "-o allow_other", args = { _ -> "-o type=apfs,opts=readwrite" }),
        FsDriver("udf", "libudffuse.so", "udffuse") { _ -> "-o ro" },
        FsDriver("apfs", "libapfsfuse.so", "apfs-fuse") { _ -> "-o ro" }   // apfs-fuse is read-only by design
    )

    fun byFs(fs: String): FsDriver? = all.firstOrNull { it.fs == fs }

    /** Every bundled driver matching [types], in order. The kernel calls NTFS "ntfs3"; the driver entry is "ntfs". */
    fun forTypes(types: List<String>): List<FsDriver> =
        types.mapNotNull { byFs(if (it == "ntfs3") "ntfs" else it) }.distinct()
            .filter { nativeDir.isNotEmpty() && File(nativeDir, it.libName).exists() }

    /** Which drivers this build actually contains, for the Diagnostics line. */
    fun bundled(): List<String> = all.filter { nativeDir.isNotEmpty() && File(nativeDir, it.libName).exists() }.map { it.title }
}
