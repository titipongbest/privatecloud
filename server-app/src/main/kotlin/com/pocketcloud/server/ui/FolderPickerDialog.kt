package com.pocketcloud.server.ui

import android.os.Environment
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File

@Composable
fun FolderPickerDialog(
    volumes: List<File>,
    onSelect: (File) -> Unit,
    onDismiss: () -> Unit
) {
    var currentPath by rememberSaveable { mutableStateOf(volumes.first().path) }
    val current = File(currentPath)
    val isVolumeRoot = volumes.any { it.path == currentPath }
    val folders = remember(currentPath) {
        current.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()
    }
    val download = File(volumes.first(), Environment.DIRECTORY_DOWNLOADS)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("เลือกโฟลเดอร์ที่จะแชร์") },
        text = {
            Column {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    volumes.forEachIndexed { index, volume ->
                        AssistChip(
                            onClick = { currentPath = volume.path },
                            label = { Text(if (index == 0) "ที่เก็บข้อมูลหลัก" else "SD ${volume.name}") }
                        )
                    }
                    AssistChip(onClick = { currentPath = download.path }, label = { Text("Download") })
                }
                Text(currentPath, style = MaterialTheme.typography.bodySmall)
                if (isVolumeRoot) {
                    Text(
                        "คำเตือน: จะแชร์ทุกไฟล์ในที่เก็บข้อมูลนี้ ใครมี PIN จะเข้าถึงได้ทั้งหมด",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                LazyColumn(modifier = Modifier.fillMaxWidth().height(320.dp)) {
                    if (!isVolumeRoot) {
                        item {
                            ListItem(
                                headlineContent = { Text(".. ย้อนกลับ") },
                                modifier = Modifier.clickable {
                                    currentPath = current.parent ?: currentPath
                                }
                            )
                        }
                    }
                    items(folders, key = { it.path }) { folder ->
                        ListItem(
                            headlineContent = { Text(folder.name) },
                            leadingContent = { Icon(Icons.Rounded.Folder, contentDescription = null) },
                            modifier = Modifier.clickable { currentPath = folder.path }
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSelect(current) }) { Text("แชร์โฟลเดอร์นี้") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("ยกเลิก") }
        }
    )
}
