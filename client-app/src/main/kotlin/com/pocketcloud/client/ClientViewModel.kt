package com.pocketcloud.client

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pocketcloud.client.ui.PreviewContent
import com.pocketcloud.client.ui.TransferProgress
import com.pocketcloud.shared.CloudAuthException
import com.pocketcloud.shared.CloudClientConnector
import com.pocketcloud.shared.CloudCrypto
import com.pocketcloud.shared.CloudItem
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.ServerInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

data class ClientUiState(
    val addressInput: String = "",
    val pinInput: String = "",
    val isConnecting: Boolean = false,
    val connectError: String? = null,
    val savedServers: List<SavedServer> = emptyList(),
    val isConnected: Boolean = false,
    val connectionMode: String = "",
    val serverInfo: ServerInfo? = null,
    val currentPath: String = "",
    val items: List<CloudItem> = emptyList(),
    val isLoadingFiles: Boolean = false,
    val browserError: String? = null,
    val transferProgress: TransferProgress? = null,
    val previewItem: CloudItem? = null,
    val previewContent: PreviewContent = PreviewContent.Loading
)

class ClientViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val savedStore = SavedServersStore(appContext)
    val discoveryManager = NsdDiscoveryManager(appContext)

    private val _state = MutableStateFlow(ClientUiState())
    val state: StateFlow<ClientUiState> = _state.asStateFlow()

    private var activeApiClient: CloudApiClient? = null
    private var activeTunnelBridge: Closeable? = null
    private var loadDirJob: Job? = null
    private var handledInitialDeepLink = false

    init {
        val saved = savedStore.loadAll()
        val first = saved.firstOrNull()
        _state.update {
            it.copy(
                savedServers = saved,
                addressInput = first?.address.orEmpty(),
                pinInput = first?.pin.orEmpty()
            )
        }
        discoveryManager.startDiscovery()
    }

    fun updateAddressInput(value: String) {
        _state.update { it.copy(addressInput = value, connectError = null) }
    }

    fun updatePinInput(value: String) {
        _state.update { it.copy(pinInput = value, connectError = null) }
    }

    fun removeSavedServer(address: String) {
        val updated = savedStore.remove(address)
        _state.update { it.copy(savedServers = updated) }
    }

    fun rescanNetwork() {
        if (!_state.value.isConnected) {
            discoveryManager.startDiscovery()
        }
    }

    fun handleIncomingLink(raw: String, isInitialIntent: Boolean = false) {
        if (isInitialIntent && handledInitialDeepLink) return
        if (isInitialIntent) handledInitialDeepLink = true

        val parsed = CloudProtocol.parseConnectionLink(raw)
        if (parsed != null) {
            val bestInput = when {
                parsed.url.isNotBlank() && !parsed.url.startsWith("cloud://", ignoreCase = true) && parsed.cloudId.isNotBlank() ->
                    raw.trim()
                parsed.cloudId.isNotBlank() -> CloudCrypto.formatCloudCodeDisplay(parsed.cloudId)
                else -> parsed.url
            }
            _state.update {
                it.copy(
                    addressInput = if (parsed.cloudId.isNotBlank()) {
                        CloudCrypto.formatCloudCodeDisplay(parsed.cloudId)
                    } else parsed.url,
                    pinInput = parsed.pin,
                    connectError = null
                )
            }
            connect(rawInput = bestInput, rawPin = parsed.pin, explicitCloudId = parsed.cloudId, hintUrl = parsed.url)
        } else if (raw.startsWith("http://", ignoreCase = true) ||
            raw.startsWith("https://", ignoreCase = true) ||
            CloudCrypto.isLikelyCloudCode(raw)
        ) {
            _state.update { it.copy(addressInput = raw.trim(), connectError = null) }
            if (_state.value.pinInput.isNotBlank()) {
                connect(rawInput = raw.trim(), rawPin = _state.value.pinInput)
            }
        }
    }

    fun connect(
        rawInput: String = _state.value.addressInput,
        rawPin: String = _state.value.pinInput,
        explicitCloudId: String = "",
        hintUrl: String = ""
    ) {
        val trimmedInput = rawInput.trim()
        if (trimmedInput.isBlank()) return

        // Check if user pasted a full pocketcloud://connect?... link into the address field
        val parsedLink = CloudProtocol.parseConnectionLink(trimmedInput)
        if (parsedLink != null) {
            val effectivePin = parsedLink.pin.ifBlank { rawPin.trim() }
            _state.update {
                it.copy(
                    addressInput = if (parsedLink.cloudId.isNotBlank()) {
                        CloudCrypto.formatCloudCodeDisplay(parsedLink.cloudId)
                    } else parsedLink.url,
                    pinInput = effectivePin
                )
            }
            performConnection(
                displayAddress = if (parsedLink.cloudId.isNotBlank()) {
                    CloudCrypto.formatCloudCodeDisplay(parsedLink.cloudId)
                } else parsedLink.url,
                pin = effectivePin,
                cloudId = parsedLink.cloudId,
                directUrl = parsedLink.url.takeUnless { it.startsWith("cloud://", ignoreCase = true) }.orEmpty()
            )
            return
        }

        val cleanPin = rawPin.trim()
        val detectedCloudCode = when {
            explicitCloudId.isNotBlank() -> CloudCrypto.normalizeCloudCode(explicitCloudId)
            CloudCrypto.isLikelyCloudCode(trimmedInput) -> CloudCrypto.normalizeCloudCode(trimmedInput)
            else -> ""
        }
        val effectiveDirectUrl = when {
            hintUrl.isNotBlank() && !hintUrl.startsWith("cloud://", ignoreCase = true) -> hintUrl
            detectedCloudCode.isBlank() -> trimmedInput
            else -> ""
        }

        performConnection(
            displayAddress = if (detectedCloudCode.isNotBlank()) {
                CloudCrypto.formatCloudCodeDisplay(detectedCloudCode)
            } else CloudApiClient.normalizeBaseUrl(trimmedInput),
            pin = cleanPin,
            cloudId = detectedCloudCode,
            directUrl = effectiveDirectUrl
        )
    }

    private fun performConnection(
        displayAddress: String,
        pin: String,
        cloudId: String,
        directUrl: String
    ) {
        viewModelScope.launch {
            _state.update { it.copy(isConnecting = true, connectError = null) }
            closeBridgeQuietly()

            try {
                var finalClient: CloudApiClient? = null
                var finalInfo: ServerInfo? = null
                var finalMode = "Direct Wi-Fi/LAN"

                if (cloudId.isNotBlank()) {
                    // Smart Multi-Path: races direct LAN hint URLs first, then E2EE Cloud ID Tunnel!
                    val resolved = CloudClientConnector.connect(
                        cloudCode = cloudId,
                        pin = pin,
                        hintUrls = listOfNotNull(directUrl.takeIf { it.isNotBlank() }),
                        directUrlTester = { candidateUrl, candidatePin ->
                            val probeClient = CloudApiClient(
                                baseUrl = candidateUrl,
                                accessPin = candidatePin,
                                context = appContext,
                                connectTimeoutSec = 2L
                            )
                            probeClient.getServerInfo()
                            true
                        }
                    )
                    activeTunnelBridge = resolved.bridge
                    val client = CloudApiClient(
                        baseUrl = resolved.httpBaseUrl,
                        accessPin = pin,
                        context = appContext
                    )
                    finalInfo = client.getServerInfo()
                    finalClient = client
                    finalMode = resolved.mode
                } else {
                    val client = CloudApiClient(
                        baseUrl = directUrl,
                        accessPin = pin,
                        context = appContext
                    )
                    finalInfo = client.getServerInfo()
                    finalClient = client
                    finalMode = if (client.normalizedBaseUrl.startsWith("https://", ignoreCase = true)) {
                        "Relay HTTPS"
                    } else {
                        "Direct Wi-Fi/LAN"
                    }
                }

                activeApiClient = finalClient
                discoveryManager.stopDiscovery()

                val updatedSaved = savedStore.save(
                    SavedServer(
                        address = displayAddress,
                        pin = pin,
                        deviceName = finalInfo.deviceName,
                        rootFolderName = finalInfo.rootFolderName,
                        cloudId = cloudId
                    )
                )

                _state.update {
                    it.copy(
                        isConnecting = false,
                        isConnected = true,
                        connectionMode = finalMode,
                        serverInfo = finalInfo,
                        savedServers = updatedSaved,
                        currentPath = "",
                        items = emptyList(),
                        connectError = null
                    )
                }
                loadDirectory("")
            } catch (e: Exception) {
                closeBridgeQuietly()
                val friendlyError = when (e) {
                    is CloudAuthException -> "รหัส PIN ไม่ถูกต้อง กรุณาตรวจสอบรหัส PIN บนเครื่อง Server"
                    is SocketTimeoutException ->
                        "เชื่อมต่อหมดเวลา (Timeout) — หาก Wi-Fi บล็อกระหว่างเครื่อง (AP Isolation) ให้ใช้รหัส Cloud ID 6 ตัว หรือสแกน QR จากหน้า Server ได้เลย"
                    is ConnectException ->
                        "เชื่อมต่อถูกปฏิเสธ — กรุณาตรวจว่าเครื่อง Server กดเปิดเซิร์ฟเวอร์แล้ว"
                    is UnknownHostException ->
                        "ไม่พบที่อยู่เซิร์ฟเวอร์ — ตรวจสอบ URL หรือการเชื่อมต่ออินเทอร์เน็ต"
                    else -> e.message ?: "เชื่อมต่อไม่สำเร็จ กรุณาตรวจสอบรหัส Cloud ID / URL และ PIN"
                }
                _state.update {
                    it.copy(isConnecting = false, connectError = friendlyError)
                }
            }
        }
    }

    fun loadDirectory(path: String) {
        val client = activeApiClient ?: return
        loadDirJob?.cancel()
        loadDirJob = viewModelScope.launch {
            _state.update { it.copy(isLoadingFiles = true, browserError = null) }
            runCatching { client.listFiles(path) }
                .onSuccess { resp ->
                    _state.update {
                        it.copy(
                            currentPath = resp.path,
                            items = resp.items,
                            isLoadingFiles = false
                        )
                    }
                }
                .onFailure { e ->
                    if (e !is kotlinx.coroutines.CancellationException) {
                        _state.update {
                            it.copy(
                                isLoadingFiles = false,
                                browserError = e.message ?: "โหลดรายชื่อไฟล์ไม่สำเร็จ"
                            )
                        }
                    }
                }
        }
    }

    fun navigateUp() {
        val cur = _state.value.currentPath
        val parent = cur.substringBeforeLast('/', "").takeIf { cur.contains('/') } ?: ""
        loadDirectory(parent)
    }

    suspend fun fetchThumbnail(path: String): Bitmap? {
        return activeApiClient?.fetchThumbnail(path)
    }

    fun openPreview(item: CloudItem) {
        val client = activeApiClient ?: return
        _state.update { it.copy(previewItem = item, previewContent = PreviewContent.Loading) }
        viewModelScope.launch {
            if (CloudProtocol.isImageMime(item.mimeType, item.name)) {
                runCatching { client.fetchImagePreview(item.path) }
                    .onSuccess { bmp ->
                        _state.update {
                            it.copy(
                                previewContent = if (bmp != null) {
                                    PreviewContent.ImageContent(bmp)
                                } else {
                                    PreviewContent.Error("ไม่สามารถแสดงรูปภาพนี้ได้")
                                }
                            )
                        }
                    }
                    .onFailure { e ->
                        _state.update {
                            it.copy(previewContent = PreviewContent.Error(e.message ?: "โหลดรูปไม่สำเร็จ"))
                        }
                    }
            } else {
                runCatching { client.fetchTextPreview(item.path) }
                    .onSuccess { txt ->
                        _state.update { it.copy(previewContent = PreviewContent.TextContent(txt)) }
                    }
                    .onFailure { e ->
                        _state.update {
                            it.copy(previewContent = PreviewContent.Error(e.message ?: "อ่านไฟล์ไม่สำเร็จ"))
                        }
                    }
            }
        }
    }

    fun closePreview() {
        _state.update { it.copy(previewItem = null) }
    }

    fun downloadItemToPublic(item: CloudItem, onToast: (String) -> Unit) {
        val client = activeApiClient ?: return
        viewModelScope.launch {
            _state.update {
                it.copy(transferProgress = TransferProgress("กำลังดาวน์โหลด ${item.name}...", 0L, item.size))
            }
            runCatching {
                client.downloadToPublicDownloads(appContext, item) { done, total ->
                    _state.update {
                        it.copy(transferProgress = TransferProgress("กำลังดาวน์โหลด ${item.name}...", done, total))
                    }
                }
            }.onSuccess { savedPath ->
                _state.update { it.copy(transferProgress = null) }
                onToast("บันทึกแล้วที่ $savedPath")
            }.onFailure { e ->
                _state.update { it.copy(transferProgress = null) }
                onToast("ดาวน์โหลดไม่สำเร็จ: ${e.message}")
            }
        }
    }

    fun downloadItemForOpenWith(item: CloudItem, onReady: (File, CloudItem) -> Unit, onError: (String) -> Unit) {
        val client = activeApiClient ?: return
        viewModelScope.launch {
            _state.update {
                it.copy(transferProgress = TransferProgress("กำลังเตรียมเปิด ${item.name}...", 0L, item.size))
            }
            runCatching {
                client.downloadToCache(appContext, item) { done, total ->
                    _state.update {
                        it.copy(transferProgress = TransferProgress("กำลังโหลด ${item.name}...", done, total))
                    }
                }
            }.onSuccess { cachedFile ->
                _state.update { it.copy(transferProgress = null) }
                onReady(cachedFile, item)
            }.onFailure { e ->
                _state.update { it.copy(transferProgress = null) }
                onError("เปิดไฟล์ไม่สำเร็จ: ${e.message}")
            }
        }
    }

    fun uploadPickedUri(pickedUri: Uri, onToast: (String) -> Unit) {
        val client = activeApiClient ?: return
        val targetFolder = _state.value.currentPath
        viewModelScope.launch {
            _state.update {
                it.copy(transferProgress = TransferProgress("กำลังอัปโหลดไฟล์ขึ้นคลาวด์...", 0L, -1L))
            }
            runCatching {
                client.uploadUri(appContext, targetFolder, pickedUri) { done, total ->
                    _state.update {
                        it.copy(transferProgress = TransferProgress("กำลังอัปโหลดไฟล์...", done, total))
                    }
                }
            }.onSuccess { uploaded ->
                _state.update { it.copy(transferProgress = null) }
                onToast("อัปโหลด ${uploaded.name} สำเร็จ")
                loadDirectory(targetFolder)
            }.onFailure { e ->
                _state.update { it.copy(transferProgress = null) }
                onToast("อัปโหลดไม่สำเร็จ: ${e.message}")
            }
        }
    }

    fun createFolder(folderName: String, onToast: (String) -> Unit) {
        val client = activeApiClient ?: return
        val targetFolder = _state.value.currentPath
        viewModelScope.launch {
            runCatching { client.createFolder(targetFolder, folderName) }
                .onSuccess {
                    onToast("สร้างโฟลเดอร์ $folderName แล้ว")
                    loadDirectory(targetFolder)
                }
                .onFailure { e ->
                    onToast("สร้างโฟลเดอร์ไม่สำเร็จ: ${e.message}")
                }
        }
    }

    fun deleteItem(item: CloudItem, onToast: (String) -> Unit) {
        val client = activeApiClient ?: return
        val targetFolder = _state.value.currentPath
        viewModelScope.launch {
            runCatching { client.deleteItem(item.path) }
                .onSuccess {
                    onToast("ลบ ${item.name} แล้ว")
                    loadDirectory(targetFolder)
                }
                .onFailure { e ->
                    onToast("ลบไม่สำเร็จ: ${e.message}")
                }
        }
    }

    fun disconnect() {
        loadDirJob?.cancel()
        activeApiClient = null
        closeBridgeQuietly()
        _state.update {
            it.copy(
                isConnected = false,
                connectionMode = "",
                serverInfo = null,
                currentPath = "",
                items = emptyList(),
                previewItem = null,
                transferProgress = null,
                browserError = null
            )
        }
        discoveryManager.startDiscovery()
    }

    private fun closeBridgeQuietly() {
        runCatching { activeTunnelBridge?.close() }
        activeTunnelBridge = null
    }

    override fun onCleared() {
        closeBridgeQuietly()
        discoveryManager.release()
        super.onCleared()
    }
}
