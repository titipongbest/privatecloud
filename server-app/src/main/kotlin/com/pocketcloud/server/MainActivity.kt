package com.pocketcloud.server

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pocketcloud.server.ui.PocketCloudServerTheme
import com.pocketcloud.server.ui.ServerScreen

class MainActivity : ComponentActivity() {

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            var canRead = false
            var canWrite = false
            val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching {
                contentResolver.takePersistableUriPermission(uri, rwFlags)
                canRead = true
                canWrite = true
            }.onFailure {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                    canRead = true
                }
            }
            ServerStateRepository.setSharedFolder(applicationContext, uri, canRead, canWrite)
        }
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            results[Manifest.permission.POST_NOTIFICATIONS] == false
        ) {
            Toast.makeText(
                applicationContext,
                "เซิร์ฟเวอร์กำลังทำงานโดยไม่แสดงแถบแจ้งเตือน (เนื่องจากไม่ได้อนุญาตการแจ้งเตือน)",
                Toast.LENGTH_LONG
            ).show()
        }
        if (ServerStateRepository.revalidateSharedFolder(applicationContext)) {
            CloudServerService.start(applicationContext)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.light(
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT
            )
        )
        super.onCreate(savedInstanceState)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        ServerStateRepository.init(applicationContext)

        setContent {
            PocketCloudServerTheme {
                val state by ServerStateRepository.state.collectAsStateWithLifecycle()
                ServerScreen(
                    state = state,
                    onPickFolder = { folderPickerLauncher.launch(null) },
                    onToggleServer = {
                        if (ServerStateRepository.state.value.isRunning) {
                            CloudServerService.stop(applicationContext)
                        } else {
                            startServerWithPermissionCheck()
                        }
                    },
                    onSaveSettings = { deviceName, port, pin, allowWrite, relayEnabled, relayUrl, relayRoom ->
                        ServerStateRepository.updateSettings(
                            context = applicationContext,
                            deviceName = deviceName,
                            port = port,
                            pin = pin,
                            allowWrite = allowWrite,
                            relayEnabled = relayEnabled,
                            relayUrl = relayUrl,
                            relayRoomId = relayRoom
                        )
                    },
                    onRegeneratePin = { ServerStateRepository.regeneratePin(applicationContext) },
                    onRegenerateCloudCode = { ServerStateRepository.regenerateCloudCode(applicationContext) },
                    onRefreshNetwork = { ServerStateRepository.refreshNetworkInfo() },
                    onClearLogs = { ServerStateRepository.clearLogs() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ServerStateRepository.revalidateSharedFolder(applicationContext)
        ServerStateRepository.refreshNetworkInfo()
        if (!ServerStateRepository.state.value.isRunning) {
            CloudServerService.cancelNotification(applicationContext)
        }
    }

    private fun startServerWithPermissionCheck() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val needed = mutableListOf<String>()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
            if (needed.isNotEmpty()) {
                permissionsLauncher.launch(needed.toTypedArray())
                return
            }
        }
        if (ServerStateRepository.revalidateSharedFolder(applicationContext)) {
            CloudServerService.start(applicationContext)
        }
    }
}
