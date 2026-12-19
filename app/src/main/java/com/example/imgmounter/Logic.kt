package com.example.imgmounter

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class Mount(val dev: String, val mp: String, val fs: String, val file: String)

/** Runs a shell snippet as root via `su -c`. Returns exit code to combined output. */
object Root {
    suspend fun run(cmd: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim()
            p.waitFor() to out
        } catch (e: Exception) {
            -1 to "Root (su) not available: ${e.message}"
        }
    }
}

fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

suspend fun listDir(dir: String): Pair<List<String>, String?> {
    val (c, o) = Root.run("ls -1Ap ${q(dir)}")
    return if (c == 0) (if (o.isEmpty()) emptyList<String>() else o.lines()) to null else emptyList<String>() to o
}

suspend fun mountImage(file: String, ro: Boolean, fs: String): Pair<Boolean, String> {
    val base = file.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
    val mp = "/mnt/imgmount/$base"
    val types = if (fs == "auto") "auto iso9660 udf ext4 vfat exfat" else fs
    // '@' is replaced by '$' below to keep shell variables readable
    val script = """
        DEV=@(losetup -f) || { echo "No free loop device"; exit 1; }
        losetup {{RO}} @DEV {{F}} || { echo "losetup failed (loop not supported?)"; exit 1; }
        mkdir -p {{MP}}
        for T in {{TYPES}}; do
          if [ "@T" = auto ]; then A=""; else A="-t @T"; fi
          mount @A -o {{OPT}} @DEV {{MP}} 2>/dev/null && { echo "Mounted at {{MP}}"; exit 0; }
        done
        losetup -d @DEV; rmdir {{MP}}
        echo "Mount failed: filesystem not supported by this kernel"; exit 1
    """.trimIndent()
        .replace("{{RO}}", if (ro) "-r" else "")
        .replace("{{OPT}}", if (ro) "ro" else "rw")
        .replace("{{F}}", q(file)).replace("{{MP}}", q(mp)).replace("{{TYPES}}", types)
        .replace("@", "$")
    val (c, o) = Root.run(script)
    return (c == 0) to o.lines().lastOrNull().orEmpty()
}

suspend fun unmountImage(m: Mount): String {
    val (_, o) = Root.run("umount ${q(m.mp)} || umount -l ${q(m.mp)}; losetup -d ${m.dev}; rmdir ${q(m.mp)}; echo done")
    return if (o.endsWith("done")) "Unmounted ${m.mp}" else o
}

suspend fun listMounts(): List<Mount> {
    val script = "grep ' /mnt/imgmount/' /proc/mounts | while read d m f o r; do " +
        "n=@{d##*/}; echo \"@d|@m|@f|@(cat /sys/block/@n/loop/backing_file 2>/dev/null)\"; done"
    val (_, o) = Root.run(script.replace("@", "$"))
    return o.lines().mapNotNull {
        val p = it.split("|")
        if (p.size >= 4) Mount(p[0], p[1], p[2], p[3]) else null
    }
}

