package com.example.imgmounter

import java.io.File
import java.io.IOException

/**
 * Builds the installer volume complete, with every file already in its catalog, so nothing has to
 * grow the catalog afterwards. [manifest] uses hfsedit's lines: D path mode | F path source mode | L path target.
 * [blocks] is the volume size in 4 KiB blocks. Symlink targets are stored as small files under [work].
 */
fun buildInstallVolume(manifest: List<String>, blocks: Int, work: File, label: String): HfsImage {
    val root = HNode(label, true)
    val folders = HashMap<String, HNode>().apply { put("", root) }
    fun folder(path: String): HNode = folders[path] ?: HNode(path.substringAfterLast('/'), true, 0, 0, 493).also {
        folder(path.substringBeforeLast('/')).kids.add(it)
        folders[path] = it
    }
    var links = 0
    // One entry per name, as in hfsedit, where a later line replaces an earlier file. A folder stays.
    fun put(parent: String, node: HNode) {
        val kids = folder(parent).kids
        if (kids.any { it.dir && it.name.equals(node.name, true) }) return
        kids.removeAll { it.name.equals(node.name, true) }
        kids.add(node)
    }
    for (line in manifest) {
        val p = line.split('\t')
        if (p.size < 3) continue
        val path = p[1]
        val parent = path.substringBeforeLast('/')
        val name = path.substringAfterLast('/')
        when (p[0]) {
            "D" -> folder(path)
            "F" -> {
                val source = File(disp(p[2]))
                if (!source.isFile) throw IOException("Can't read ${source.path}")
                put(parent, HNode(name, false, source.length(), 0, p.getOrNull(3)?.toIntOrNull() ?: 420, p[2]))
            }
            "L" -> {
                val target = File(work, "link-${links++}").apply { writeText(p[2]) }
                put(parent, HNode(name, false, target.length(), 0, 493, realPath(target.path), link = true))
            }
        }
    }
    return HfsPlus.build(root, label, blocks, bless = true)
}

/**
 * Shell lines that copy every file to its place on the volume at $d. They use the caller's track and fail.
 * "BASE n" tells the progress display how much was copied before the current file.
 */
fun copyScript(image: HfsImage): String {
    val out = StringBuilder()
    var done = 0L
    for ((source, block, size) in image.copies) {
        val name = q(source.substringAfterLast('/'))
        out.append("echo \"BASE $done\"; echo \"adding \"$name\n")
        // If a source isn't what was planned, say what was found and which installer file it is.
        out.append("got=\$(stat -c %s ${q(source)} 2>/dev/null)\n")
        out.append("[ \"\$got\" = $size ] || { sync; sleep 2; got=\$(stat -c %s ${q(source)} 2>/dev/null); }\n")
        val list = q(source.substringBeforeLast('/') + "/manifest")
        out.append("[ \"\$got\" = $size ] || fail \"\"$name\": planned $size bytes, found \${got:-no file}. It is \$(grep -F ${q(source + "\t")} $list | cut -f2)\"\n")
        val dd = "dd if=${q(source)} of=\$d bs=1048576 oflag=seek_bytes seek=${block * 4096} conv=notrunc"
        // track reports once a second, which would slow down thousands of small files.
        out.append(if (size > (64L shl 20)) "track $dd" else dd).append(" 2>/dev/null || fail \"Could not copy \"$name\n")
        done += size
    }
    return out.toString()
}
