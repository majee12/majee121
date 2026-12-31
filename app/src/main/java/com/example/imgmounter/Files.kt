package com.example.imgmounter

/** Mounted volumes are written through their real mount point, so Android's media layer is not in between. */
private fun direct(p: String) = if (Regex("^(/sdcard|/storage/emulated/0|/storage/self/primary)/Mounted/").containsMatchIn(p)) realPath(p) else p

/** File operations run as root in the global mount namespace, so mounted images are reachable too. */
suspend fun pasteItems(srcs: List<String>, dest: String, move: Boolean): String {
    var ok = false
    var last = ""
    val script = """
        need=@(du -sck {{LIST}} 2>/dev/null | tail -n 1 | cut -f1); echo "TOTAL @need"; base=0
        room() { set -- @(df -Pk {{DEST}} 2>/dev/null | tail -n 1); echo "@4"; }
        if [ {{OP}} = copy ]; then
          free=@(room)
          case "@free@need" in *[!0-9]*) ;; *) [ "@need" -gt "@free" ] && { echo "NOSPACE @need @free"; exit 1; } ;; esac
        fi
        # exFAT, FAT and NTFS can't keep owners or permissions, and "cp -a" would report that as a failed copy.
        t={{DEST}}/.probe@@; keep=-r
        : > "@t" 2>/dev/null && chown 1000:1000 "@t" 2>/dev/null && chmod 600 "@t" 2>/dev/null && [ "@(stat -c %u:%a "@t" 2>/dev/null)" = 1000:600 ] && keep=-a
        rm -f "@t"
        for s in {{LIST}}; do
          b=@{s##*/}; d={{DEST}}/@b; i=1
          while [ -e "@d" ]; do d={{DEST}}/@{b}_copy@i; i=@((i+1)); done
          ( while sleep 1; do k=@(du -sk "@d" 2>/dev/null | cut -f1); echo "AT @((base + @{k:-0}))"; done ) & P=@!
          if [ "{{OP}}" = move ]; then mv -v "@s" "@d" || E=1; else
            cp @keep -v "@s" "@d" 2>&1; rc=@?
            # Report it, and remove the unfinished copy so it doesn't keep taking up space.
            [ "@rc" = 0 ] || { E=1; echo "FAILED @rc @(room)"; rm -rf "@d"; }
          fi
          kill @P 2>/dev/null
          k=@(du -sk "@d" 2>/dev/null | cut -f1); base=@((base + @{k:-0})); echo "AT @base"
        done
        [ -z "@E" ] && echo ok || echo fail
    """.trimIndent().replace("@", "$")
        .replace("{{LIST}}", srcs.joinToString(" ") { q(direct(it)) }).replace("{{DEST}}", q(direct(dest))).replace("{{OP}}", if (move) "move" else "copy")
    var total = 0L
    var why = ""
    var reason = ""
    val (_, o) = Root.stream(ns(script)) { line ->
        when {
            line == "ok" -> { ok = true; true }
            line == "fail" -> true
            line.startsWith("TOTAL ") -> { total = line.substringAfter(' ').trim().toLongOrNull() ?: 0; true }
            line.startsWith("AT ") -> {
                val kb = line.substringAfter(' ').trim().toLongOrNull() ?: 0
                Live.bytes(kb * 1024, total * 1024)
                if (total > 0) Operation.fraction = (kb.toFloat() / total).coerceIn(0f, 1f)
                true
            }
            line.startsWith("cp:") || line.startsWith("mv:") -> { why = line; true }
            line.startsWith("NOSPACE ") -> {
                val (need, free) = line.split(' ').drop(1).map { it.toLong() * 1024 }
                reason = "Not enough space: this needs ${human(need)}, but the destination has ${human(free)} free."
                true
            }
            line.startsWith("FAILED ") -> {
                val f = line.split(' ')
                val free = f.getOrNull(2)?.toLongOrNull()
                reason = "The copy stopped (code ${f.getOrNull(1)}" + (free?.let { ", ${human(it * 1024)} free" } ?: "") +
                    "). A FAT32 partition can't hold a file over 4 GB."
                true
            }
            else -> {
                last = line
                // "cp -v" prints the source and destination; show where the file is going, with its folders.
                Live.add(line.substringAfterLast(" -> ").removePrefix("cp ").removePrefix("mv ").trim('\'', '"'))
                true
            }
        }
    }
    val n = srcs.size
    val failed = "Some items could not be ${if (move) "moved" else "copied"}"
    return when {
        ok -> "${if (move) "Moved" else "Copied"} $n item${if (n > 1) "s" else ""}"
        "Read-only file system" in why -> "This image is mounted read-only. Unmount it, then mount it again with writing turned on."
        why.isNotEmpty() -> "$failed: ${why.takeLast(200)}"
        reason.isNotEmpty() -> reason
        else -> (o.lines().lastOrNull { it.isNotBlank() } ?: last).let { if (it.isBlank()) failed else "$failed: ${it.takeLast(200)}" }
    }
}

suspend fun deleteItems(srcs: List<String>): String {
    if (srcs.any { it.trimEnd('/').count { c -> c == '/' } < 2 }) return "Refusing to delete a top-level folder"
    val (_, o) = Root.run(ns("rm -rf " + srcs.joinToString(" ") { q(direct(it)) } + " && echo ok"))
    return if (o.endsWith("ok")) "Deleted ${srcs.size} item${if (srcs.size > 1) "s" else ""}" else "Delete failed"
}

suspend fun renameItem(src: String, newName: String): String {
    val n = newName.trim()
    if (n.isEmpty() || n.contains('/')) return "Invalid name"
    val dst = src.trimEnd('/').substringBeforeLast('/') + "/" + n
    val (_, o) = Root.run(ns("[ -e ${q(dst)} ] && echo exists || { mv ${q(src)} ${q(dst)} && echo ok; }"))
    return when (o.lines().lastOrNull()) { "ok" -> "Renamed"; "exists" -> "That name already exists"; else -> "Rename failed" }
}

suspend fun makeDir(dir: String, name: String): String {
    val n = name.trim()
    if (n.isEmpty() || n.contains('/')) return "Invalid name"
    val (_, o) = Root.run(ns("mkdir ${q(dir.trimEnd('/') + "/" + n)} && echo ok"))
    return if (o.endsWith("ok")) "Folder created" else "Could not create folder"
}

/**
 * Sizes in bytes of the entries directly inside [dir], keyed by name: plain files, or (with [folders]) the space
 * each folder uses including everything in it. Entries that can't be read are left out.
 */
suspend fun entrySizes(dir: String, folders: Boolean): Map<String, Long> {
    val cmd = if (folders) {
        // Skip the kernel's virtual trees. -x stays on each folder's own filesystem.
        "find . -mindepth 1 -maxdepth 1 -type d ! -path ./proc ! -path ./sys ! -path ./dev -exec du -skx {} + 2>/dev/null"
    } else {
        "find . -mindepth 1 -maxdepth 1 ! -type d -exec stat -L -c '%s %n' {} + 2>/dev/null"
    }
    val (_, out) = Root.run(ns("cd ${q(dir)} && $cmd"))
    return out.lines().mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"), limit = 2)
        val n = parts.getOrNull(0)?.toLongOrNull()
        if (n == null || parts.size < 2) null else parts[1].removePrefix("./") to (if (folders) n * 1024 else n)
    }.toMap()
}

/** Creates an empty file without overwriting an existing one. */
suspend fun makeFile(dir: String, name: String): String {
    val n = name.trim()
    if (n.isEmpty() || n.contains('/')) return "Invalid name"
    val f = q(dir.trimEnd('/') + "/" + n)
    val (_, o) = Root.run(ns("[ -e $f ] && echo exists || { : > $f && echo ok; }"))
    return when (o.lines().lastOrNull()) { "ok" -> "File created"; "exists" -> "That name already exists"; else -> "Could not create the file" }
}
