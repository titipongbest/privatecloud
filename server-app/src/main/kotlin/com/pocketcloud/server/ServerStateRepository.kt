package com.pocketcloud.server

import android.content.Context
import android.net.Uri
import java.io.File
import android.os.Build
import androidx.documentfile.provider.DocumentFile
import com.pocketcloud.shared.CloudCrypto
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.RelayStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random

data class ServerUiState(
    val isRunning: Boolean = false,
    val folderUri: String? = null,
    val folderName: String = "",
    val hasWritePermission: Boolean = true,
    val deviceName: String = Build.MODEL ?: "Android Server",
    val port: Int = CloudProtocol.DEFAULT_PORT,
    val accessPin: String = "",
    val cloudCode: String = "",
    val tlsCertSha256: String = "",
    val cloudOnline: Boolean = false,
    val cloudStatusText: String = "",
    val allowWrite: Boolean = true,
    val localUrls: List<String> = emptyList(),
    val diagnosticOk: Boolean? = null,
    val diagnosticText: String = "",
    val activeConnections: Int = 0,
    val bytesTransferred: Long = 0L,
    val relayEnabled: Boolean = false,
    val relayUrl: String = "",
    val relayRoomId: String = "",
    val relayStatus: RelayStatus = RelayStatus.DISCONNECTED,
    val relayMessage: String = "",
    val publicRelayUrl: String = "",
    val logs: List<String> = emptyList(),
    val errorMessage: String? = null
)

object ServerStateRepository {
    private const val PREFS_NAME = "pocketcloud_server_prefs"
    private const val KEY_FOLDER_URI = "folder_uri"
    private const val KEY_PIN = "access_pin"
    private const val KEY_CLOUD_CODE = "cloud_code"
    private const val KEY_PORT = "port"
    private const val KEY_ALLOW_WRITE = "allow_write"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_RELAY_ENABLED = "relay_enabled"
    private const val KEY_RELAY_URL = "relay_url"
    private const val KEY_RELAY_ROOM = "relay_room"

    private val _state = MutableStateFlow(ServerUiState())
    val state: StateFlow<ServerUiState> = _state.asStateFlow()

    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    private var initialized = false
    private var appContext: Context? = null

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (initialized) {
            revalidateSharedFolder(ctx)
            refreshNetworkInfo()
            return
        }
        initialized = true
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedUri = prefs.getString(KEY_FOLDER_URI, null)
        val savedPin = ServerSecurityStore.decryptString(prefs.getString(KEY_PIN, null))
            ?.takeIf { it.isNotBlank() } ?: generatePin()
        val savedCloudCode = prefs.getString(KEY_CLOUD_CODE, null)
            ?.let { CloudCrypto.normalizeCloudCode(it) }
            ?.takeIf { it.length >= 6 }
            ?: CloudCrypto.generateCloudCode()
        val tlsIdentity = ServerSecurityStore.getOrCreateTlsIdentity(ctx)
        val savedPort = prefs.getInt(KEY_PORT, CloudProtocol.DEFAULT_PORT)
        val allowWrite = prefs.getBoolean(KEY_ALLOW_WRITE, true)
        val deviceName = prefs.getString(KEY_DEVICE_NAME, null)
            ?.takeIf { it.isNotBlank() } ?: (Build.MODEL ?: "Android Server")
        val relayEnabled = prefs.getBoolean(KEY_RELAY_ENABLED, false)
        val relayUrl = prefs.getString(KEY_RELAY_URL, "") ?: ""
        val relayRoom = prefs.getString(KEY_RELAY_ROOM, null)
            ?.takeIf { it.isNotBlank() } ?: generateRoomId()

        prefs.edit()
            .putString(KEY_PIN, ServerSecurityStore.encryptString(savedPin))
            .putString(KEY_CLOUD_CODE, savedCloudCode)
            .putString(KEY_RELAY_ROOM, relayRoom)
            .apply()

        _state.update {
            it.copy(
                folderUri = savedUri,
                deviceName = deviceName,
                port = savedPort,
                accessPin = savedPin,
                cloudCode = savedCloudCode,
                tlsCertSha256 = tlsIdentity.sha256Fingerprint,
                allowWrite = allowWrite,
                relayEnabled = relayEnabled,
                relayUrl = relayUrl,
                relayRoomId = relayRoom
            )
        }
        revalidateSharedFolder(ctx)
        refreshNetworkInfo()
    }

    fun revalidateSharedFolder(context: Context): Boolean {
        val ctx = context.applicationContext
        val uriStr = _state.value.folderUri
            ?: ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_FOLDER_URI, null)
        if (uriStr.isNullOrBlank()) {
            _state.update { it.copy(folderUri = null, folderName = "", hasWritePermission = true) }
            return false
        }
        val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: run {
            _state.update { it.copy(folderUri = null, folderName = "") }
            return false
        }
        if (uri.scheme == "file") {
            val dir = uri.path?.let { File(it) }
            if (dir == null || !StorageAccess.hasAllFilesAccess(ctx) || !dir.isDirectory) {
                _state.update {
                    it.copy(
                        folderUri = null,
                        folderName = "",
                        errorMessage = "เข้าถึงโฟลเดอร์ไม่ได้ กรุณาอนุญาตการเข้าถึงไฟล์ หรือเลือกโฟลเดอร์ใหม่"
                    )
                }
                return false
            }
            _state.update {
                it.copy(folderUri = uriStr, folderName = dir.path, hasWritePermission = true)
            }
            return true
        }
        val persisted = ctx.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
        val canRead = persisted?.isReadPermission == true
        val canWrite = persisted?.isWritePermission == true
        val doc = if (canRead) runCatching { DocumentFile.fromTreeUri(ctx, uri) }.getOrNull() else null
        if (doc == null || !doc.exists() || !doc.isDirectory) {
            _state.update {
                it.copy(
                    folderUri = null,
                    folderName = "",
                    errorMessage = "สิทธิ์โฟลเดอร์เดิมหมดอายุหรือโฟลเดอร์ถูกลบ กรุณาเลือกโฟลเดอร์ใหม่"
                )
            }
            return false
        }
        val folderName = doc.name?.takeIf { it.isNotBlank() } ?: "Shared Folder"
        _state.update {
            it.copy(
                folderUri = uriStr,
                folderName = folderName,
                hasWritePermission = canWrite,
                allowWrite = if (!canWrite) false else it.allowWrite
            )
        }
        return true
    }

    fun setSharedFolder(context: Context, uri: Uri, canRead: Boolean, canWrite: Boolean) {
        val ctx = context.applicationContext
        if (!canRead) {
            _state.update {
                it.copy(errorMessage = "ไม่ได้รับสิทธิ์อ่านโฟลเดอร์ที่เลือก กรุณาลองเลือกโฟลเดอร์อื่น")
            }
            return
        }
        val doc = runCatching { DocumentFile.fromTreeUri(ctx, uri) }.getOrNull()
        val name = doc?.name?.takeIf { it.isNotBlank() } ?: "Shared Folder"
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FOLDER_URI, uri.toString())
            .apply()
        _state.update {
            it.copy(
                folderUri = uri.toString(),
                folderName = name,
                hasWritePermission = canWrite,
                allowWrite = if (!canWrite) false else it.allowWrite,
                errorMessage = null
            )
        }
        addLog("เลือกโฟลเดอร์ที่แชร์: $name")
    }

    fun setSharedDirectory(context: Context, dir: File) {
        val uriStr = Uri.fromFile(dir).toString()
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FOLDER_URI, uriStr)
            .apply()
        _state.update {
            it.copy(
                folderUri = uriStr,
                folderName = dir.path,
                hasWritePermission = true,
                errorMessage = null
            )
        }
        addLog("เลือกโฟลเดอร์ที่แชร์: ${dir.path}")
    }

    fun updateSettings(
        context: Context,
        deviceName: String,
        port: Int,
        pin: String,
        allowWrite: Boolean,
        relayEnabled: Boolean,
        relayUrl: String,
        relayRoomId: String
    ) {
        val safePort = port.coerceIn(1024, 65535)
        val cleanDevice = deviceName.trim().ifBlank { Build.MODEL ?: "Android Server" }
        val cleanPin = pin.trim()
        val cleanRelayUrl = relayUrl.trim()
        val cleanRoom = relayRoomId.trim().ifBlank { generateRoomId() }
        val effectiveWrite = allowWrite && _state.value.hasWritePermission

        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEVICE_NAME, cleanDevice)
            .putInt(KEY_PORT, safePort)
            .putString(KEY_PIN, ServerSecurityStore.encryptString(cleanPin))
            .putBoolean(KEY_ALLOW_WRITE, effectiveWrite)
            .putBoolean(KEY_RELAY_ENABLED, relayEnabled)
            .putString(KEY_RELAY_URL, cleanRelayUrl)
            .putString(KEY_RELAY_ROOM, cleanRoom)
            .apply()

        _state.update {
            it.copy(
                deviceName = cleanDevice,
                port = safePort,
                accessPin = cleanPin,
                allowWrite = effectiveWrite,
                relayEnabled = relayEnabled,
                relayUrl = cleanRelayUrl,
                relayRoomId = cleanRoom
            )
        }
        refreshNetworkInfo()
    }

    fun regeneratePin(context: Context) {
        val newPin = generatePin()
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PIN, ServerSecurityStore.encryptString(newPin))
            .apply()
        _state.update { it.copy(accessPin = newPin) }
        addLog("สร้างรหัส PIN ใหม่แบบปลอดภัย (SecureRandom 8 หลัก) แล้ว")
    }

    fun regenerateCloudCode(context: Context) {
        val newCode = CloudCrypto.generateCloudCode()
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CLOUD_CODE, newCode)
            .apply()
        _state.update { it.copy(cloudCode = newCode) }
        addLog("สร้างรหัส Cloud ID ใหม่: ${CloudCrypto.formatCloudCodeDisplay(newCode)}")
    }

    fun refreshNetworkInfo() {
        val port = _state.value.port
        val urls = NetworkUtils.getLocalIpAddresses(appContext).map { "https://$it:$port" }
        _state.update { it.copy(localUrls = urls) }
    }

    fun setRunning(running: Boolean, actualPort: Int? = null, error: String? = null) {
        _state.update { current ->
            val port = actualPort ?: current.port
            val urls = NetworkUtils.getLocalIpAddresses(appContext).map { "https://$it:$port" }
            current.copy(
                isRunning = running,
                port = port,
                localUrls = urls,
                errorMessage = error,
                activeConnections = if (running) current.activeConnections else 0,
                cloudOnline = if (running) current.cloudOnline else false,
                cloudStatusText = if (running) current.cloudStatusText else "",
                diagnosticOk = if (running) current.diagnosticOk else null,
                diagnosticText = if (running) current.diagnosticText else "",
                relayStatus = if (running) current.relayStatus else RelayStatus.DISCONNECTED,
                publicRelayUrl = if (running) current.publicRelayUrl else ""
            )
        }
    }

    fun updateCloudStatus(online: Boolean, statusText: String) {
        _state.update { it.copy(cloudOnline = online, cloudStatusText = statusText) }
    }

    fun updateDiagnostics(ok: Boolean?, message: String) {
        _state.update { it.copy(diagnosticOk = ok, diagnosticText = message) }
    }

    fun updateActiveConnections(count: Int) {
        _state.update { it.copy(activeConnections = count) }
    }

    fun addBytesTransferred(bytes: Long) {
        if (bytes <= 0) return
        _state.update { it.copy(bytesTransferred = it.bytesTransferred + bytes) }
    }

    fun updateRelayStatus(status: RelayStatus, message: String, publicUrl: String = "") {
        _state.update {
            it.copy(
                relayStatus = status,
                relayMessage = message,
                publicRelayUrl = if (status == RelayStatus.CONNECTED) publicUrl else it.publicRelayUrl
            )
        }
    }

    fun addLog(message: String) {
        val ts = LocalTime.now().format(timeFormatter)
        val entry = "[$ts] $message"
        _state.update { current ->
            val next = (listOf(entry) + current.logs).take(60)
            current.copy(logs = next)
        }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    private fun generatePin(): String = CloudCrypto.generateStrongPin(8)

    private fun generateRoomId(): String {
        val chars = "abcdefghjkmnpqrstuvwxyz23456789"
        val rng = java.security.SecureRandom()
        return buildString {
            append("cloud-")
            repeat(10) { append(chars[rng.nextInt(chars.length)]) }
        }
    }
}
