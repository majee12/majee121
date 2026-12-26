package com.example.imgmounter

/** Names under [dir], subfolders included, that contain [query]. Paths are relative; folders end in "/". */
suspend fun searchTree(dir: String, query: String): List<String> {
    // The query is plain text, so wildcard characters in it are escaped.
    val pattern = "*" + query.replace(Regex("""[\\*?\[]""")) { "\\" + it.value } + "*"
    val find = "find . -mindepth 1 \\( -path ./proc -o -path ./sys -o -path ./dev \\) -prune -o -iname ${q(pattern)} -print 2>/dev/null | head -n 500"
    val mark = "while IFS= read -r f; do if [ -d \"\$f\" ]; then echo \"\$f/\"; else echo \"\$f\"; fi; done"
    val (_, out) = Root.run(ns("cd ${q(dir)} && $find | $mark"))
    return out.lines().filter { it.startsWith("./") }.map { it.removePrefix("./") }
}

/** When each entry directly inside [dir] was last changed, in seconds. */
suspend fun entryTimes(dir: String): Map<String, Long> {
    val (_, out) = Root.run(ns("cd ${q(dir)} && find . -mindepth 1 -maxdepth 1 -exec stat -c '%Y %n' {} + 2>/dev/null"))
    return out.lines().mapNotNull { line ->
        val time = line.substringBefore(' ').toLongOrNull()
        if (time == null || ' ' !in line) null else line.substringAfter(' ').removePrefix("./") to time
    }.toMap()
}
