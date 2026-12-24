package com.pocketcloud.server.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pocketcloud.server.QrCodeGenerator
import com.pocketcloud.server.ServerUiState
import com.pocketcloud.shared.CloudCrypto
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.RelayStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerScreen(
    state: ServerUiState,
    onPickFolder: () -> Unit,
    onPickSystemFolder: () -> Unit,
    onToggleServer: () -> Unit,
    onSaveSettings: (
        deviceName: String,
        port: Int,
        pin: String,
        allowWrite: Boolean,
        relayEnabled: Boolean,
        relayUrl: String,
        relayRoomId: String
    ) -> Unit,
    onRegeneratePin: () -> Unit,
    onRegenerateCloudCode: () -> Unit,
    onRefreshNetwork: () -> Unit,
    onClearLogs: () -> Unit
) {
    val context = LocalContext.current

    var deviceNameInput by rememberSaveable(state.deviceName) { mutableStateOf(state.deviceName) }
    var portInput by rememberSaveable(state.port) { mutableStateOf(state.port.toString()) }
    var pinInput by rememberSaveable(state.accessPin) { mutableStateOf(state.accessPin) }
    var allowWriteInput by rememberSaveable(state.allowWrite) { mutableStateOf(state.allowWrite) }
    var relayEnabledInput by rememberSaveable(state.relayEnabled) { mutableStateOf(state.relayEnabled) }
    var relayUrlInput by rememberSaveable(state.relayUrl) { mutableStateOf(state.relayUrl) }
    var relayRoomInput by rememberSaveable(state.relayRoomId) { mutableStateOf(state.relayRoomId) }
    var showQr by rememberSaveable { mutableStateOf(true) }

    LaunchedEffect(state.accessPin) {
        pinInput = state.accessPin
    }
    LaunchedEffect(state.allowWrite) {
        allowWriteInput = state.allowWrite
    }

    val primaryConnectUrl = remember(state.publicRelayUrl, state.relayStatus, state.localUrls, state.cloudCode) {
        when {
            state.relayStatus == RelayStatus.CONNECTED && state.publicRelayUrl.isNotBlank() -> state.publicRelayUrl
            state.localUrls.isNotEmpty() -> state.localUrls.first()
            state.cloudCode.isNotBlank() -> "cloud://${state.cloudCode}"
            else -> ""
        }
    }

    val connectionLink = remember(primaryConnectUrl, state.accessPin, state.deviceName, state.cloudCode, state.tlsCertSha256) {
        if (primaryConnectUrl.isNotBlank() || state.cloudCode.isNotBlank()) {
            CloudProtocol.buildConnectionLink(
                url = primaryConnectUrl,
                pin = state.accessPin,
                name = state.deviceName,
                cloudId = state.cloudCode,
                tlsCertSha256 = state.tlsCertSha256
            )
        } else ""
    }

    val qrBitmap = remember(connectionLink) {
        if (connectionLink.isNotBlank()) QrCodeGenerator.generate(connectionLink, 460) else null
    }

    val appVersion = remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "1.7.1" }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                windowInsets = TopAppBarDefaults.windowInsets.union(
                    WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                ),
                title = {
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text("PocketCloud Server", fontWeight = FontWeight.Bold)
                            Text(
                                text = "v$appVersion",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Text(
                            "เปลี่ยนโฟลเดอร์ในมือถือเป็นคลาวด์ส่วนตัว",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onRefreshNetwork) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "รีเฟรชเครือข่าย")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Hero Status Card
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (state.isRunning) Color(0xFF0F766E) else Color(0xFF1E293B)
                ),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.18f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (state.isRunning) Icons.Rounded.CloudDone else Icons.Rounded.CloudOff,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                text = if (state.isRunning) "เซิร์ฟเวอร์ออนไลน์" else "เซิร์ฟเวอร์ปิดอยู่",
                                color = Color.White,
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (state.isRunning) {
                                    "เชื่อมต่อ ${state.activeConnections} เครื่อง | รับ-ส่งแล้ว ${CloudProtocol.formatFileSize(state.bytesTransferred)}"
                                } else if (state.folderUri == null) {
                                    "ขั้นตอนที่ 1: เลือกโฟลเดอร์ที่จะแชร์ แล้วกดเปิดเซิร์ฟเวอร์"
                                } else {
                                    "พร้อมแชร์โฟลเดอร์ \"${state.folderName}\" กดปุ่มด้านล่างเพื่อเปิด"
                                },
                                color = Color.White.copy(alpha = 0.88f),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    if (state.tlsCertSha256.isNotBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.Black.copy(alpha = 0.22f))
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = Color(0xFFA7F3D0),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "เข้ารหัสเต็มรูปแบบ: HTTPS TLS + E2EE PFS • Pin: ${
                                    com.pocketcloud.shared.TlsCertManager.formatShortFingerprint(state.tlsCertSha256)
                                }",
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }

                    if (state.isRunning && state.diagnosticText.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.Black.copy(alpha = 0.22f))
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = if (state.diagnosticOk == false) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = if (state.diagnosticOk == false) Color(0xFFFCA5A5) else Color(0xFFA7F3D0),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = state.diagnosticText,
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }

                    if (!state.errorMessage.isNullOrBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = state.errorMessage,
                            color = Color(0xFFFECACA),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = {
                            if (!state.isRunning && state.folderUri == null) {
                                Toast.makeText(context, "กรุณาเลือกโฟลเดอร์ที่จะแชร์ก่อนครับ", Toast.LENGTH_SHORT).show()
                                onPickFolder()
                                return@Button
                            }
                            if (!state.isRunning) {
                                val normalizedPort = (portInput.toIntOrNull() ?: CloudProtocol.DEFAULT_PORT)
                                    .coerceIn(1024, 65535)
                                portInput = normalizedPort.toString()
                                onSaveSettings(
                                    deviceNameInput,
                                    normalizedPort,
                                    pinInput,
                                    allowWriteInput,
                                    relayEnabledInput,
                                    relayUrlInput,
                                    relayRoomInput
                                )
                            }
                            onToggleServer()
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (state.isRunning) Color(0xFFEF4444) else Color.White,
                            contentColor = if (state.isRunning) Color.White else Color(0xFF0F172A),
                            disabledContainerColor = Color.White.copy(alpha = 0.28f),
                            disabledContentColor = Color.White
                        ),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        Icon(
                            imageVector = if (state.isRunning) {
                                Icons.Rounded.Stop
                            } else if (state.folderUri == null) {
                                Icons.Rounded.FolderOpen
                            } else {
                                Icons.Rounded.PlayArrow
                            },
                            contentDescription = null
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = when {
                                state.isRunning -> "หยุดเซิร์ฟเวอร์"
                                state.folderUri == null -> "เลือกโฟลเดอร์เพื่อเริ่มใช้งาน"
                                else -> "เปิดคลาวด์เซิร์ฟเวอร์"
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp
                        )
                    }
                }
            }

            // 2. Folder Selection Card
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "โฟลเดอร์ที่แชร์เป็นคลาวด์",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(12.dp)
                    ) {
                        Icon(
                            Icons.Rounded.FolderOpen,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (state.folderName.isNotBlank()) state.folderName else "ยังไม่ได้เลือกโฟลเดอร์",
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = if (state.folderUri != null) {
                                    if (state.folderUri.startsWith("file:")) {
                                        "เข้าถึงไฟล์โดยตรง"
                                    } else {
                                        "ได้รับสิทธิ์เข้าถึงโฟลเดอร์ถาวร (SAF)"
                                    }
                                } else {
                                    "เลือกได้ทั้ง Download หรือทั้งที่เก็บข้อมูล"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    FilledTonalButton(
                        onClick = onPickFolder,
                        enabled = !state.isRunning,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (state.folderUri != null) "เปลี่ยนโฟลเดอร์ที่แชร์" else "เลือกโฟลเดอร์ในเครื่อง")
                    }
                    TextButton(
                        onClick = onPickSystemFolder,
                        enabled = !state.isRunning,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("ใช้ตัวเลือกโฟลเดอร์ของ Android")
                    }
                }
            }

            // 3. Connection Info Card (visible when running)
            if (state.isRunning) {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "ข้อมูลสำหรับเครื่อง Client เชื่อมต่อ",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            IconButton(onClick = { showQr = !showQr }) {
                                Icon(Icons.Rounded.QrCode2, contentDescription = "สลับ QR")
                            }
                        }

                        // Highlighted Cloud ID + PIN row (works everywhere: same Wi-Fi, AP-isolated Wi-Fi, 4G/5G!)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1.2f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f))
                                    .padding(12.dp)
                            ) {
                                Text("รหัส Cloud ID (ทุกเครือข่าย)", style = MaterialTheme.typography.labelSmall)
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = CloudCrypto.formatCloudCodeDisplay(state.cloudCode),
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 19.sp,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    IconButton(
                                        onClick = { copyToClipboard(context, "Cloud ID", state.cloudCode) },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(Icons.Rounded.ContentCopy, contentDescription = "คัดลอก Cloud ID", modifier = Modifier.size(16.dp))
                                    }
                                }
                                Text(
                                    text = if (state.cloudOnline) "ออนไลน์ (Wi-Fi/4G/5G)" else "กำลังลงทะเบียน...",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (state.cloudOnline) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f))
                                    .padding(12.dp)
                            ) {
                                Text("รหัส PIN", style = MaterialTheme.typography.labelSmall)
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = state.accessPin.ifBlank { "(ไม่มี)" },
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 19.sp,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                    IconButton(
                                        onClick = { copyToClipboard(context, "PIN", state.accessPin) },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(Icons.Rounded.ContentCopy, contentDescription = "คัดลอก PIN", modifier = Modifier.size(16.dp))
                                    }
                                }
                                Text(
                                    text = if (state.allowWrite) "อ่าน/เขียนได้" else "อ่านอย่างเดียว",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        if (state.localUrls.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "URL ตรงบน Wi-Fi / Hotspot / Tailscale (ความเร็วสูงสุด):",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(4.dp))
                            state.localUrls.forEach { url ->
                                CopyableRow(label = url, onCopy = { copyToClipboard(context, "Server URL", url) })
                                Spacer(Modifier.height(4.dp))
                            }
                        }

                        if (state.relayStatus == RelayStatus.CONNECTED && state.publicRelayUrl.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Custom Relay URL:",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.height(4.dp))
                            CopyableRow(
                                label = state.publicRelayUrl,
                                onCopy = { copyToClipboard(context, "Relay URL", state.publicRelayUrl) }
                            )
                        }

                        if (showQr && qrBitmap != null) {
                            Spacer(Modifier.height(14.dp))
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    bitmap = qrBitmap.asImageBitmap(),
                                    contentDescription = "QR เชื่อมต่อ PocketCloud",
                                    modifier = Modifier
                                        .size(200.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "เปิดแอป PocketCloud Client แล้วกดปุ่ม \"สแกน QR\" (หรือกรอก Cloud ID + PIN ด้านบนได้เลย)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (connectionLink.isNotBlank()) {
                            Spacer(Modifier.height(10.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                OutlinedButton(
                                    onClick = { copyToClipboard(context, "โค้ดเชื่อมต่อ", connectionLink) },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("คัดลอกโค้ด")
                                }
                                FilledTonalButton(
                                    onClick = { shareText(context, connectionLink) },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("แชร์โค้ด")
                                }
                            }
                        }
                    }
                }
            }

            // 4. Settings Card
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "ตั้งค่าเซิร์ฟเวอร์และความปลอดภัย",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )

                    OutlinedTextField(
                        value = deviceNameInput,
                        onValueChange = { deviceNameInput = it },
                        label = { Text("ชื่อเครื่องคลาวด์") },
                        singleLine = true,
                        enabled = !state.isRunning,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = portInput,
                            onValueChange = { portInput = it.filter(Char::isDigit).take(5) },
                            label = { Text("พอร์ต") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            enabled = !state.isRunning,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = pinInput,
                            onValueChange = { pinInput = it.filter { ch -> ch.code in 33..126 }.take(12) },
                            label = { Text("รหัส PIN") },
                            singleLine = true,
                            enabled = !state.isRunning,
                            trailingIcon = {
                                if (!state.isRunning) {
                                    IconButton(onClick = onRegeneratePin) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = "สุ่ม PIN ใหม่")
                                    }
                                }
                            },
                            modifier = Modifier.weight(1.4f)
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "รหัส Cloud ID ประจำเครื่อง: ${CloudCrypto.formatCloudCodeDisplay(state.cloudCode)}",
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                "ใช้เชื่อมต่อข้าม Wi-Fi หรือผ่านเน็ตซิม 4G/5G ได้อัตโนมัติโดยไม่ต้องตั้งค่า Router",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!state.isRunning) {
                            TextButton(onClick = onRegenerateCloudCode) {
                                Text("สุ่มใหม่")
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("อนุญาตให้อัปโหลด / สร้างโฟลเดอร์ / ลบไฟล์", fontWeight = FontWeight.Medium)
                            Text(
                                if (state.hasWritePermission) {
                                    "ปิดไว้หากต้องการให้เครื่องอื่นเปิดดูและดาวน์โหลดได้อย่างเดียว"
                                } else {
                                    "โฟลเดอร์ที่เลือกให้สิทธิ์อ่านอย่างเดียว"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = allowWriteInput,
                            enabled = state.hasWritePermission,
                            onCheckedChange = {
                                allowWriteInput = it
                                onSaveSettings(
                                    deviceNameInput,
                                    portInput.toIntOrNull() ?: CloudProtocol.DEFAULT_PORT,
                                    pinInput,
                                    it,
                                    relayEnabledInput,
                                    relayUrlInput,
                                    relayRoomInput
                                )
                            }
                        )
                    }

                    HorizontalDivider()

                    // Optional Custom Self-Hosted Relay section
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.Public, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text("ใช้ Custom Relay Server ส่วนตัว (ตัวเลือกเสริม)", fontWeight = FontWeight.Medium)
                                Text(
                                    "ไม่จำเป็นต้องเปิด (แอปมีระบบ Cloud ID ให้ในตัวอยู่แล้ว)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(
                            checked = relayEnabledInput,
                            enabled = !state.isRunning,
                            onCheckedChange = { relayEnabledInput = it }
                        )
                    }

                    if (relayEnabledInput) {
                        OutlinedTextField(
                            value = relayUrlInput,
                            onValueChange = { relayUrlInput = it },
                            label = { Text("Relay Server URL (เช่น https://my-relay.onrender.com)") },
                            singleLine = true,
                            enabled = !state.isRunning,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = relayRoomInput,
                            onValueChange = { relayRoomInput = it },
                            label = { Text("Room ID") },
                            singleLine = true,
                            enabled = !state.isRunning,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    if (!state.isRunning) {
                        OutlinedButton(
                            onClick = {
                                val normalizedPort = (portInput.toIntOrNull() ?: CloudProtocol.DEFAULT_PORT)
                                    .coerceIn(1024, 65535)
                                portInput = normalizedPort.toString()
                                onSaveSettings(
                                    deviceNameInput,
                                    normalizedPort,
                                    pinInput,
                                    allowWriteInput,
                                    relayEnabledInput,
                                    relayUrlInput,
                                    relayRoomInput
                                )
                                Toast.makeText(context, "บันทึกการตั้งค่าแล้ว", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("บันทึกการตั้งค่า")
                        }
                    }
                }
            }

            // 5. Activity Log Card
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "บันทึกการทำงานล่าสุด",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (state.logs.isNotEmpty()) {
                            TextButton(onClick = onClearLogs) {
                                Text("ล้าง")
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    if (state.logs.isEmpty()) {
                        Text(
                            "ยังไม่มีประวัติการทำงาน",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            state.logs.take(20).forEach { logLine ->
                                Text(
                                    text = logLine,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
            Text(
                text = "PocketCloud Server v$appVersion • By NorthXbar",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun CopyableRow(label: String, onCopy: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onCopy, modifier = Modifier.size(34.dp)) {
            Icon(Icons.Rounded.ContentCopy, contentDescription = "คัดลอก", modifier = Modifier.size(18.dp))
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "คัดลอก $label แล้ว", Toast.LENGTH_SHORT).show()
}

private fun shareText(context: Context, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, "แชร์โค้ดเชื่อมต่อ PocketCloud"))
}
