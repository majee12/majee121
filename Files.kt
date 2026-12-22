package com.example.imgmounter

/** File operations run as root in the global mount namespace, so mounted images are reachable too. */
suspend fun pasteItems(srcs: List<String>, dest: String, move: Boolean): String {
    val script = """
        for s in {{LIST}}; do
          b=@{s##*/}; d={{DEST}}/@b; i=1
          while [ -e "@d" ]; do d={{DEST}}/@{b}_copy@i; i=@((i+1)); done
          if [ "{{OP}}" = move ]; then mv "@s" "@d" || E=1; else cp -a "@s" "@d" 2>/dev/null || cp -r "@s" "@d" || E=1; fi
        done
        [ -z "@E" ] && echo ok || echo fail
    """.trimIndent().replace("@", "$")
        .replace("{{LIST}}", srcs.joinToString(" ") { q(it) }).replace("{{DEST}}", q(dest)).replace("{{OP}}", if (move) "move" else "copy")
    val (_, o) = Root.run(ns(script))
    val n = srcs.size
    return if (o.endsWith("ok")) "${if (move) "Moved" else "Copied"} $n item${if (n > 1) "s" else ""}" else "Some items could not be ${if (move) "moved" else "copied"}"
}

suspend fun deleteItems(srcs: List<String>): String {
    if (srcs.any { it.trimEnd('/').count { c -> c == '/' } < 2 }) return "Refusing to delete a top-level folder"
    val (_, o) = Root.run(ns("rm -rf " + srcs.joinToString(" ") { q(it) } + " && echo ok"))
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
