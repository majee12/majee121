package com.example.imgmounter

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.times

/** The dark rounded square beside a screen title. */
@Composable
fun TitleTile(icon: ImageVector) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.onPrimaryContainer, contentColor = cs.primaryContainer, shape = RoundedCornerShape(14.dp), modifier = Modifier.size(44.dp)) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, null) }
    }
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
                        Surface(color = if (on) cs.primaryContainer else cs.surfaceContainerHigh, shape = RoundedCornerShape(12.dp), modifier = Modifier.size(40.dp)) {
                            Box(contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(22.dp)) }
                        }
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

/** Partitions drawn side by side, each as wide as its share of the total (with a minimum so small ones stay tappable). */
@Composable
fun VolumeBar(parts: List<Part>, selected: Int, onSelect: (Int) -> Unit) {
    val cs = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val min = 64.dp
        val gap = 6.dp
        val spare = (maxWidth - parts.size * min - (parts.size - 1) * gap).coerceAtLeast(0.dp)
        val total = parts.sumOf { it.size }.coerceAtLeast(1L)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(gap)) {
            parts.forEachIndexed { i, p ->
                val on = i == selected
                Surface(
                    onClick = { onSelect(i) }, shape = RoundedCornerShape(12.dp),
                    color = if (on) cs.primaryContainer else if (p.fs == "unknown") cs.surfaceContainer else cs.tertiaryContainer,
                    border = if (on) BorderStroke(2.dp, cs.onPrimaryContainer) else null,
                    modifier = Modifier.width(min + spare * (p.size.toFloat() / total)).height(84.dp)
                ) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.Center) {
                        Text(p.label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(human(p.size), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        Text(if (p.fs == "unknown") "No file system" else p.fs.uppercase(), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    }
                }
            }
        }
    }
}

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
