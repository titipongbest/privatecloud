package com.pocketcloud.client.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.pocketcloud.client.CloudCacheStats
import com.pocketcloud.client.CloudFileCacheManager
import com.pocketcloud.shared.CloudProtocol

private val CACHE_PRESETS_MB = listOf(
    0 to "ปิด",
    256 to "256 MB",
    512 to "512 MB",
    1024 to "1 GB",
    2048 to "2 GB",
    4096 to "4 GB",
    8192 to "8 GB"
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CacheSettingsDialog(
    stats: CloudCacheStats,
    onApplyMaxCacheMb: (Int) -> Unit,
    onToggleAutoClearOnDisconnect: (Boolean) -> Unit = {},
    onClearFileCache: () -> Unit,
    onClearAllCaches: () -> Unit,
    onDismiss: () -> Unit
) {
    var selectedMb by remember(stats.maxFileCacheMb) { mutableStateOf(stats.maxFileCacheMb) }
    var customMbText by remember(stats.maxFileCacheMb) { mutableStateOf(stats.maxFileCacheMb.toString()) }
    var customError by remember { mutableStateOf<String?>(null) }

    val usageRatio = if (stats.maxFileCacheBytes > 0L) {
        (stats.usedFileCacheBytes.toFloat() / stats.maxFileCacheBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Rounded.Storage,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text("ตั้งค่าแคชไฟล์ (เปิดซ้ำไวขึ้น)", fontWeight = FontWeight.Bold)
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "ไฟล์ รูป และวิดีโอที่เคยเปิดผ่านแอป PocketCloud หรือผ่าน BestSpace / แอป Files จะถูกเก็บแคชร่วมกันไว้ในเครื่อง เพื่อให้เปิดซ้ำรอบหน้าได้ทันที",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // Current cache usage summary
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "แคชไฟล์ที่ใช้งานอยู่",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        val limitLabel = if (stats.maxFileCacheMb == 0) {
                            "ปิดแคช"
                        } else {
                            CloudProtocol.formatFileSize(stats.maxFileCacheBytes)
                        }
                        Text(
                            "${CloudProtocol.formatFileSize(stats.usedFileCacheBytes)} / $limitLabel",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    LinearProgressIndicator(
                        progress = { usageRatio },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "ไฟล์เต็ม ${stats.cachedWholeFileCount} รายการ • บล็อกสตรีม ${stats.cachedBlockFileCount} ชิ้น • แคชรูปย่อ ${CloudProtocol.formatFileSize(stats.usedAuxCacheBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "ล้างแคชอัตโนมัติตอนตัดการเชื่อมต่อ",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "ลบแคชไฟล์ รูปย่อ และรายชื่อโฟลเดอร์ทันทีเมื่อตัดการเชื่อมต่อหรือปิด Server",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = stats.autoClearOnDisconnect,
                        onCheckedChange = onToggleAutoClearOnDisconnect
                    )
                }

                HorizontalDivider()

                Text(
                    text = "เลือกขนาดแคชสูงสุด",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    CACHE_PRESETS_MB.forEach { (mb, label) ->
                        FilterChip(
                            selected = selectedMb == mb,
                            onClick = {
                                selectedMb = mb
                                customMbText = mb.toString()
                                customError = null
                            },
                            label = { Text(label) }
                        )
                    }
                }

                OutlinedTextField(
                    value = customMbText,
                    onValueChange = { raw ->
                        val digits = raw.filter { it.isDigit() }.take(5)
                        customMbText = digits
                        val parsed = digits.toIntOrNull()
                        if (parsed == null) {
                            customError = "กรุณากรอกตัวเลข (0 - ${CloudFileCacheManager.MAX_ALLOWED_CACHE_MB} MB)"
                        } else if (parsed > CloudFileCacheManager.MAX_ALLOWED_CACHE_MB) {
                            customError = "ตั้งได้สูงสุด ${CloudFileCacheManager.MAX_ALLOWED_CACHE_MB} MB (32 GB)"
                        } else {
                            selectedMb = parsed
                            customError = null
                        }
                    },
                    label = { Text("กำหนดเอง (MB) • 0 = ปิดแคช") },
                    singleLine = true,
                    isError = customError != null,
                    supportingText = customError?.let { err -> { Text(err) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = onClearFileCache,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("ล้างแคชไฟล์", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onClearAllCaches,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("ล้างทั้งหมด", maxLines = 1)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = customError == null,
                onClick = {
                    onApplyMaxCacheMb(selectedMb)
                    onDismiss()
                }
            ) {
                Text("บันทึกขนาดแคช")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("ปิด")
            }
        }
    )
}
