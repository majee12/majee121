package com.example.imgmounter

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.times

/** The dark rounded square beside a screen title. */
@Composable
fun TitleTile(icon: ImageVector) {
    IconTile(icon, MaterialTheme.colorScheme.primary)
}

/** Left-hand navigation for wide screens: each entry has an icon tile, a name and a short line under it. */
@Composable
fun SideBar(entries: List<Triple<ImageVector, String, String>>, selected: Int, onSelect: (Int) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.surfaceContainerLow, modifier = Modifier.width(260.dp).fillMaxHeight()) {
        Column(Modifier.statusBarsPadding().navigationBarsPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                TitleTile(Ic.Disc)
                Spacer(Modifier.width(12.dp))
                Text("IMG Mounter", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            entries.forEachIndexed { i, (icon, name, sub) ->
                val on = i == selected
                Surface(
                    onClick = { onSelect(i) }, shape = RoundedCornerShape(18.dp),
                    color = if (on) cs.secondaryContainer else cs.surfaceContainerLow, modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconTile(icon, if (on) cs.primary else cs.secondary, 40.dp)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(name, style = MaterialTheme.typography.bodyLarge)
                            Text(sub, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Partitions drawn side by side, each as wide as its share of the total (with a minimum so small ones stay
 * tappable). A tile is also its own capacity bar: it is shaded from the left as far as the volume is full, and
 * says what is used and free. [live] holds the exact figures of mounted volumes, by offset; the others are read
 * from [source].
 */
@Composable
fun VolumeBar(parts: List<Part>, selected: Int, source: String? = null, live: Map<Long, Usage> = emptyMap(), onSelect: (Int) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val read by produceState(emptyMap<Long, Usage>(), source, parts) {
        var found = emptyMap<Long, Usage>()
        if (source != null) parts.forEach { p ->
            volumeUsage(source, p.offset)?.let { found = found + (p.offset to it); value = found }
        }
    }
    val textScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val min = 164.dp * textScale
        val gap = 6.dp
        // Read here: inside the Row below, the box's own width can no longer be reached.
        val full = maxWidth
        val spare = (full - min * parts.size - gap * (parts.size - 1)).coerceAtLeast(0.dp)
        // A whole image or drive may come without a size, so the volume's own figure stands in for it.
        val sizes = parts.map { p -> if (p.size > 0) p.size else (live[p.offset] ?: read[p.offset])?.total ?: 0L }
        val total = sizes.sum()
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(gap)) {
            parts.forEachIndexed { i, p ->
                val on = i == selected
                val found = live[p.offset] ?: read[p.offset]
                // A file system that claims more than its partition holds would give nonsense figures.
                val oversized = found != null && p.size > 0 && found.total > p.size + (1L shl 20)
                val use = found?.takeUnless { oversized }
                val share = if (total > 0) sizes[i].toFloat() / total else 1f / parts.size
                Surface(
                    onClick = { onSelect(i) }, shape = RoundedCornerShape(16.dp),
                    color = if (on) cs.primaryContainer else if (p.fs == "unknown") cs.surfaceContainer else cs.tertiaryContainer,
                    border = if (on) BorderStroke(2.dp, cs.onPrimaryContainer) else null,
                    // A single volume takes the whole row.
                    modifier = Modifier.width(if (parts.size == 1) full else min + spare * share).height(68.dp * textScale)
                ) {
                    Box(Modifier.fillMaxSize()) {
                        // The shaded part is the space in use. It takes the tile's own text colour, faintly.
                        if (use != null && use.total > 0) Box(
                            Modifier.fillMaxHeight().fillMaxWidth((use.used.toFloat() / use.total).coerceIn(0f, 1f))
                                .background(LocalContentColor.current.copy(alpha = 0.18f))
                        )
                        Column(Modifier.fillMaxHeight().padding(horizontal = 10.dp), verticalArrangement = Arrangement.Center) {
                            Text(p.label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val kind = if (p.fs == "unknown") "No file system" else if (p.fs.startsWith("fuse")) "FUSE" else p.fs.uppercase()
                            Text("${human(sizes[i])} · $kind", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (use != null) Text("${human(use.used)} used · ${human(use.free)} free", style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            else if (oversized) Text("File system too big: reformat", style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/** What to call a mounted file system: the bundled drivers report their program's name. */
fun fsName(fs: String) = if (fs.startsWith("fuse.")) "Bundled driver (" + fs.removePrefix("fuse.").removePrefix("lib").removeSuffix(".so") + ")" else fs.uppercase()

@Composable
fun DetailRow(label: String, value: String) {
    Column {
        Row(Modifier.padding(vertical = 10.dp)) {
            Text(label, Modifier.width(110.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, Modifier.weight(1f))
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}
