package com.zaya.m5chub.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.zaya.m5chub.printables.PrintablesApi

/** Cover-art card for the Printables browse grid. */
@Composable
fun ModelCard(m: PrintablesApi.Model, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column {
            if (m.image.isNotEmpty()) {
                AsyncImage(
                    model = imageUrl(m.image),
                    contentDescription = m.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(120.dp),
                )
            } else {
                Box(
                    Modifier.fillMaxWidth().height(90.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Description, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
            Column(Modifier.padding(8.dp)) {
                Text(m.name, fontSize = 13.sp, maxLines = 2,
                    modifier = Modifier.height(34.dp))
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatBadge(Icons.Filled.Favorite, m.likes.toString(), AppTheme.Pink, 14)
                    if (m.downloads >= 0) {
                        StatBadge(Icons.Filled.Download, m.downloads.toString(), AppTheme.Blue, 14)
                    }
                }
            }
        }
    }
}

/** Full model page: banner, stats, description, files, comments. */
@Composable
fun ModelDetailContent(
    d: PrintablesApi.ModelDetail,
    comments: List<PrintablesApi.Comment>,
    files: List<PrintablesApi.GcodeFile>,
    selectedRemote: PrintablesApi.GcodeFile?,
    onSelect: (PrintablesApi.GcodeFile) -> Unit,
    onSave: (PrintablesApi.GcodeFile) -> Unit,
    onSlice: (PrintablesApi.GcodeFile) -> Unit,
) {
    LazyColumn(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (d.images.isNotEmpty()) {
            item {
                AsyncImage(
                    model = imageUrl(d.images.first()),
                    contentDescription = d.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(200.dp),
                )
            }
        }
        item {
            Column(Modifier.padding(horizontal = 4.dp)) {
                Text(d.name, fontSize = 20.sp)
                Text("by ${d.author}", fontSize = 12.sp, color = Color.Gray)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatBadge(Icons.Filled.Favorite, d.likes.toString(), AppTheme.Pink, 16)
                    StatBadge(Icons.Filled.Download, d.downloads.toString(), AppTheme.Blue, 16)
                    StatBadge(Icons.Filled.Star, "%.1f".format(d.rating), AppTheme.Amber, 16)
                }
                if (d.summary.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(d.summary, fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (d.description.isNotEmpty()) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp)) {
                        Text("Description", fontSize = 12.sp, color = Color.Gray)
                        Text(d.description, fontSize = 13.sp)
                    }
                }
            }
        }
        item {
            Text("Files (${files.size})", fontSize = 13.sp, color = Color.Gray,
                modifier = Modifier.padding(horizontal = 4.dp))
        }
        items(files.size) { i ->
            val f = files[i]
            Card(
                onClick = { onSelect(f) },
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (selectedRemote == f)
                        MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surface,
                ),
            ) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Description, null)
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        Text(f.name, fontSize = 13.sp, maxLines = 1)
                        Text("${f.type.uppercase()} · %.1f MB".format(f.size / 1e6), fontSize = 11.sp, color = Color.Gray)
                    }
                    if (selectedRemote == f) {
                        Text("SELECTED ✓", color = Color(0xFF69F0AE), fontSize = 11.sp)
                    } else {
                        TextButton(onClick = { onSelect(f) }) { Text("Select") }
                    }
                    if (f.type == "stl") {
                        TextButton(onClick = { onSlice(f) }) { Text("Slice") }
                    } else if (f.type == "3mf") {
                        Text("3MF", fontSize = 10.sp, color = Color.Gray)
                    }
                    TextButton(onClick = { onSave(f) }) { Text("Save") }
                }
            }
        }
        item {
            Text("Comments (${comments.size})", fontSize = 13.sp, color = Color.Gray,
                modifier = Modifier.padding(horizontal = 4.dp))
        }
        items(comments.size) { i ->
            val c = comments[i]
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp)) {
                    Row {
                        Text(c.author, fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f))
                        Text(c.date, fontSize = 10.sp, color = Color.Gray)
                    }
                    Text(c.text, fontSize = 13.sp)
                    if (c.replies > 0) {
                        Text("${c.replies} replies", fontSize = 11.sp, color = Color.Gray)
                    }
                }
            }
        }
    }
}

@Composable
fun StatBadge(icon: ImageVector, text: String, tint: Color, sizeDp: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = tint,
            modifier = Modifier.height(sizeDp.dp).width(sizeDp.dp))
        Text(" $text", fontSize = 13.sp)
    }
}

internal fun imageUrl(path: String): String =
    if (path.startsWith("http")) path else "https://media.printables.com/$path"
