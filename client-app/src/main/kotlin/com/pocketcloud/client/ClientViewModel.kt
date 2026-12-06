package com.pocketcloud.client

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pocketcloud.client.ui.PreviewContent
import com.pocketcloud.client.ui.TransferProgress
import com.pocketcloud.shared.CloudAuthException
import com.pocketcloud.shared.CloudBridgeHandle
import com.pocketcloud.shared.CloudClientConnector
import com.pocketcloud.shared.CloudCrypto
import com.pocketcloud.shared.CloudItem
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.ServerInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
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
    val isReconnecting: Boolean = false,
    val connectionLostMessage: String? = null,
    val connectionMode: String = "",
    val serverInfo: ServerInfo? = null,
    val currentPath: String = "",
    val items: List<CloudItem> = emptyList(),
    val isLoadingFiles: Boolean = false,
    val browserError: String? = null,
    val transferProgress: TransferProgress? = null,
    val previewItem: CloudItem? = null,
    val previewContent: PreviewContent = PreviewContent.Loading,
    val previewImageIndex: Int = -1,
    val previewImageTotal: Int = 0,
    val streamingItem: CloudItem? = null,
    val streamingUrl: String = "",
    val streamRetryNonce: Int = 0,
    val thumbnailEpoch: Int = 0
)

class ClientViewModel(application: Application) : AndroidViewModel(application) {

    private data class ConnectionSpec(
        val displayAddress: String,
        val pin: String,
        val cloudId: String,
        val directUrl: String
    )

    private val appContext = application.applicationContext
    private val savedStore = SavedServersStore(appContext)
    val discoveryManager = NsdDiscoveryManager(appContext)

    private val _state = MutableStateFlow(ClientUiState())
    val state: StateFlow<ClientUiState> = _state.asStateFlow()

    @Volatile
    private var activeApiClient: CloudApiClient? = null
    @Volatile
    private var activeTunnelBridge: CloudBridgeHandle? = null
    @Volatile
    private var activeConnectionSpec: ConnectionSpec? = null

    private var loadDirJob: Job? = null
    private var previewJob: Job? = null
    private var autoReconnectLoopJob: Job? = null
    private var handledInitialDeepLink = false

    private val reconnectMutex = Mutex()
    private val thumbnailSemaphore = Semaphore(2)
    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null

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
        registerNetworkMonitor()
        discoveryManager.startDiscovery()
    }

    private fun registerNetworkMonitor() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val snap = _state.value
                if (!snap.isConnected || activeConnectionSpec == null) return
                val needsHeal = activeTunnelBridge?.isAlive == false ||
                    snap.connectionLostMessage != null ||
                    snap.browserError != null ||
                    snap.previewContent is PreviewContent.Error
                if (needsHeal) {
                    viewModelScope.launch {
                        val recovered = ensureReconnected(forceNewSession = false)
                        if (recovered != null) {
                            recoverErroredViews()
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                if (_state.value.isConnected && activeConnectionSpec != null) {
                    scheduleBackgroundReconnect()
                }
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(callback)
            connectivityCallback = callback
        }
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
                ConnectionSpec(
                    displayAddress = if (parsedLink.cloudId.isNotBlank()) {
                        CloudCrypto.formatCloudCodeDisplay(parsedLink.cloudId)
                    } else parsedLink.url,
                    pin = effectivePin,
                    cloudId = parsedLink.cloudId,
                    directUrl = parsedLink.url.takeUnless { it.startsWith("cloud://", ignoreCase = true) }.orEmpty()
                )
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
            ConnectionSpec(
                displayAddress = if (detectedCloudCode.isNotBlank()) {
                    CloudCrypto.formatCloudCodeDisplay(detectedCloudCode)
                } else CloudApiClient.normalizeBaseUrl(trimmedInput),
                pin = cleanPin,
                cloudId = detectedCloudCode,
                directUrl = effectiveDirectUrl
            )
        )
    }

    private suspend fun establishSession(spec: ConnectionSpec): Triple<CloudApiClient, ServerInfo, Pair<String, CloudBridgeHandle?>> {
        if (spec.cloudId.isNotBlank()) {
            val resolved = CloudClientConnector.connect(
                cloudCode = spec.cloudId,
                pin = spec.pin,
                hintUrls = listOfNotNull(spec.directUrl.takeIf { it.isNotBlank() }),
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
            val client = CloudApiClient(
                baseUrl = resolved.httpBaseUrl,
                accessPin = spec.pin,
                context = appContext
            )
            val info = try {
                client.getServerInfo()
            } catch (e: Exception) {
                runCatching { resolved.bridge?.close() }
                throw e
            }
            return Triple(client, info, resolved.mode to resolved.bridge)
        } else {
            val client = CloudApiClient(
                baseUrl = spec.directUrl,
                accessPin = spec.pin,
                context = appContext
            )
            val info = client.getServerInfo()
            val mode = if (client.normalizedBaseUrl.startsWith("https://", ignoreCase = true)) {
                "Relay HTTPS"
            } else {
                "Direct Wi-Fi/LAN"
            }
            return Triple(client, info, mode to null)
        }
    }

    private fun performConnection(spec: ConnectionSpec) {
        viewModelScope.launch {
            _state.update { it.copy(isConnecting = true, connectError = null) }
            autoReconnectLoopJob?.cancel()
            closeBridgeQuietly()

            try {
                val (finalClient, finalInfo, modeAndBridge) = establishSession(spec)
                val (finalMode, newBridge) = modeAndBridge

                activeConnectionSpec = spec
                activeTunnelBridge = newBridge
                activeApiClient = finalClient
                discoveryManager.stopDiscovery()

                val savedEntry = SavedServer(
                    address = spec.displayAddress,
                    pin = spec.pin,
                    deviceName = finalInfo.deviceName,
                    rootFolderName = finalInfo.rootFolderName,
                    cloudId = spec.cloudId
                )
                val updatedSaved = savedStore.save(savedEntry)
                CloudSessionPool.registerUiSession(
                    context = appContext,
                    server = savedEntry,
                    client = finalClient,
                    serverInfo = finalInfo,
                    mode = finalMode,
                    bridge = newBridge
                )

                _state.update {
                    it.copy(
                        isConnecting = false,
                        isConnected = true,
                        isReconnecting = false,
                        connectionLostMessage = null,
                        connectionMode = finalMode,
                        serverInfo = finalInfo,
                        savedServers = updatedSaved,
                        currentPath = "",
                        items = emptyList(),
                        connectError = null,
                        browserError = null,
                        thumbnailEpoch = it.thumbnailEpoch + 1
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

    private fun isRecoverableNetworkError(error: Throwable): Boolean {
        if (error is CancellationException) return false
        if (error is CloudAuthException) return false
        if (error is CloudApiException) {
            return error.code == 0 || error.code in listOf(408, 502, 503, 504)
        }
        return error is IOException
    }

    /**
     * Single-flight connection healer: keeps isConnected = true, preserves currentPath and file list,
     * and transparently rebuilds Direct LAN or E2EE Cloud Tunnel without kicking the user out!
     */
    private suspend fun ensureReconnected(forceNewSession: Boolean): CloudApiClient? {
        val spec = activeConnectionSpec ?: return null
        if (!_state.value.isConnected) return null

        return reconnectMutex.withLock {
            if (!_state.value.isConnected) return@withLock null

            // Fast check: maybe another coroutine already healed the connection while we waited for the lock!
            val currentClient = activeApiClient
            val currentBridge = activeTunnelBridge
            if (!forceNewSession && currentClient != null && (currentBridge == null || currentBridge.isAlive)) {
                val pingOk = runCatching { currentClient.getServerInfo() }.isSuccess
                if (pingOk) {
                    autoReconnectLoopJob?.cancel()
                    _state.update {
                        it.copy(
                            isReconnecting = false,
                            connectionLostMessage = null,
                            thumbnailEpoch = if (it.connectionLostMessage != null) it.thumbnailEpoch + 1 else it.thumbnailEpoch
                        )
                    }
                    return@withLock currentClient
                }
            }

            _state.update {
                it.copy(
                    isReconnecting = true,
                    connectionLostMessage = "การเชื่อมต่อไม่เสถียร กำลังเชื่อมต่อใหม่อัตโนมัติ..."
                )
            }

            return@withLock try {
                closeBridgeQuietly()
                val (newClient, newInfo, modeAndBridge) = establishSession(spec)
                val (newMode, newBridge) = modeAndBridge

                if (!_state.value.isConnected) {
                    runCatching { newBridge?.close() }
                    return@withLock null
                }

                activeTunnelBridge = newBridge
                activeApiClient = newClient
                autoReconnectLoopJob?.cancel()

                CloudSessionPool.registerUiSession(
                    context = appContext,
                    server = SavedServer(
                        address = spec.displayAddress,
                        pin = spec.pin,
                        deviceName = newInfo.deviceName,
                        rootFolderName = newInfo.rootFolderName,
                        cloudId = spec.cloudId
                    ),
                    client = newClient,
                    serverInfo = newInfo,
                    mode = newMode,
                    bridge = newBridge
                )

                _state.update { state ->
                    val updatedStreamUrl = state.streamingItem?.let { newClient.buildStreamUrl(it.path) }
                        ?: state.streamingUrl
                    state.copy(
                        isReconnecting = false,
                        connectionLostMessage = null,
                        connectionMode = newMode,
                        serverInfo = newInfo,
                        streamingUrl = updatedStreamUrl,
                        thumbnailEpoch = state.thumbnailEpoch + 1
                    )
                }
                newClient
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = if (e is CloudAuthException) {
                    "รหัส PIN บนเครื่อง Server เปลี่ยนไป กรุณาเชื่อมต่อใหม่"
                } else {
                    "การเชื่อมต่อขาดหาย — ระบบกำลังรอเน็ตและเชื่อมต่อใหม่อัตโนมัติ"
                }
                _state.update {
                    it.copy(
                        isReconnecting = false,
                        connectionLostMessage = msg
                    )
                }
                if (e !is CloudAuthException) {
                    scheduleBackgroundReconnect()
                }
                null
            }
        }
    }

    private fun scheduleBackgroundReconnect() {
        if (!_state.value.isConnected || activeConnectionSpec == null) return
        if (autoReconnectLoopJob?.isActive == true) return
        autoReconnectLoopJob = viewModelScope.launch {
            while (isActive && _state.value.isConnected) {
                delay(5000L)
                if (!_state.value.isConnected) break
                val needsHeal = activeTunnelBridge?.isAlive == false ||
                    _state.value.connectionLostMessage != null ||
                    _state.value.browserError != null
                if (!needsHeal) break
                val recovered = ensureReconnected(forceNewSession = false)
                if (recovered != null) {
                    recoverErroredViews()
                    break
                }
            }
        }
    }

    private fun recoverErroredViews() {
        val snap = _state.value
        if (snap.browserError != null || (snap.items.isEmpty() && !snap.isLoadingFiles)) {
            loadDirectory(snap.currentPath)
        }
        if (snap.previewItem != null && snap.previewContent is PreviewContent.Error) {
            openPreview(snap.previewItem)
        }
    }

    fun manualReconnect() {
        viewModelScope.launch {
            val recovered = ensureReconnected(forceNewSession = true)
            if (recovered != null) {
                recoverErroredViews()
            }
        }
    }

    private suspend fun <T> withAutoReconnect(action: suspend (CloudApiClient) -> T): T {
        var client = activeApiClient
        if (client == null || (activeTunnelBridge != null && activeTunnelBridge?.isAlive == false)) {
            client = ensureReconnected(forceNewSession = true)
                ?: throw IOException("การเชื่อมต่อขาดหาย กรุณากดลองใหม่อีกครั้ง")
        }
        return try {
            val result = action(client)
            if (_state.value.connectionLostMessage != null) {
                _state.update { it.copy(connectionLostMessage = null, isReconnecting = false) }
            }
            result
        } catch (e: Exception) {
            if (!isRecoverableNetworkError(e)) throw e
            val recovered = ensureReconnected(forceNewSession = true) ?: throw e
            action(recovered)
        }
    }

    fun loadDirectory(path: String) {
        if (!_state.value.isConnected) return
        loadDirJob?.cancel()
        loadDirJob = viewModelScope.launch {
            _state.update { it.copy(isLoadingFiles = true, browserError = null) }
            runCatching { withAutoReconnect { client -> client.listFiles(path) } }
                .onSuccess { resp ->
                    _state.update {
                        it.copy(
                            currentPath = resp.path,
                            items = resp.items,
                            isLoadingFiles = false,
                            browserError = null,
                            connectionLostMessage = null
                        )
                    }
                }
                .onFailure { e ->
                    if (e !is CancellationException) {
                        _state.update {
                            it.copy(
                                isLoadingFiles = false,
                                browserError = e.message ?: "โหลดรายชื่อไฟล์ไม่สำเร็จ กดลองใหม่เพื่อโหลดอีกครั้ง"
                            )
                        }
                    }
                }
        }
    }

    fun refreshCurrentDirectory() {
        _state.update { it.copy(thumbnailEpoch = it.thumbnailEpoch + 1) }
        loadDirectory(_state.value.currentPath)
    }

    fun navigateUp() {
        val cur = _state.value.currentPath
        val parent = cur.substringBeforeLast('/', "").takeIf { cur.contains('/') } ?: ""
        loadDirectory(parent)
    }

    suspend fun fetchThumbnail(path: String): Bitmap? {
        if (!_state.value.isConnected || _state.value.isReconnecting) return null
        if (activeTunnelBridge?.isAlive == false) {
            scheduleBackgroundReconnect()
            return null
        }
        val client = activeApiClient ?: return null
        return thumbnailSemaphore.withPermit {
            if (!_state.value.isConnected || activeTunnelBridge?.isAlive == false) return@withPermit null
            try {
                client.fetchThumbnail(path, maxDim = 160)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isRecoverableNetworkError(e)) {
                    scheduleBackgroundReconnect()
                }
                null
            }
        }
    }

    fun getStreamHttpClient(): OkHttpClient? = activeApiClient?.streamHttpClient

    fun getStreamAuthHeaders(): Map<String, String> = activeApiClient?.defaultAuthHeaders().orEmpty()

    fun openMediaStream(item: CloudItem) {
        previewJob?.cancel()
        viewModelScope.launch {
            var client = activeApiClient
            if (client == null || activeTunnelBridge?.isAlive == false) {
                client = ensureReconnected(forceNewSession = true) ?: activeApiClient
            }
            val url = client?.buildStreamUrl(item.path).orEmpty()
            _state.update {
                it.copy(
                    previewItem = null,
                    previewImageIndex = -1,
                    previewImageTotal = 0,
                    streamingItem = item,
                    streamingUrl = url,
                    streamRetryNonce = it.streamRetryNonce + 1
                )
            }
        }
    }

    fun retryMediaStream() {
        val item = _state.value.streamingItem ?: return
        viewModelScope.launch {
            val client = ensureReconnected(forceNewSession = true) ?: activeApiClient
            val url = client?.buildStreamUrl(item.path).orEmpty()
            _state.update {
                it.copy(
                    streamingUrl = url,
                    streamRetryNonce = it.streamRetryNonce + 1
                )
            }
        }
    }

    fun closeMediaStream() {
        _state.update { it.copy(streamingItem = null, streamingUrl = "") }
    }

    fun openPreview(item: CloudItem) {
        if (!_state.value.isConnected) return
        previewJob?.cancel()

        val isImage = CloudProtocol.isImageMime(item.mimeType, item.name)
        val imageItems = if (isImage) {
            _state.value.items.filter { !it.isDirectory && CloudProtocol.isImageMime(it.mimeType, it.name) }
        } else {
            emptyList()
        }
        val imgIndex = if (isImage) imageItems.indexOfFirst { it.path == item.path } else -1

        _state.update {
            it.copy(
                previewItem = item,
                previewContent = PreviewContent.Loading,
                previewImageIndex = imgIndex,
                previewImageTotal = imageItems.size
            )
        }
        previewJob = viewModelScope.launch {
            if (isImage) {
                runCatching { withAutoReconnect { client -> client.fetchImagePreview(item.path) } }
                    .onSuccess { bmp ->
                        _state.update { state ->
                            if (state.previewItem?.path != item.path) return@update state
                            state.copy(
                                previewContent = if (bmp != null) {
                                    PreviewContent.ImageContent(bmp)
                                } else {
                                    PreviewContent.Error("ไม่สามารถแสดงรูปภาพนี้ได้")
                                }
                            )
                        }
                    }
                    .onFailure { e ->
                        if (e is CancellationException) return@onFailure
                        _state.update { state ->
                            if (state.previewItem?.path != item.path) return@update state
                            state.copy(
                                previewContent = PreviewContent.Error(
                                    e.message ?: "โหลดรูปไม่สำเร็จ กรุณากดลองใหม่อีกครั้ง"
                                )
                            )
                        }
                    }
            } else {
                runCatching { withAutoReconnect { client -> client.fetchTextPreview(item.path) } }
                    .onSuccess { txt ->
                        _state.update { state ->
                            if (state.previewItem?.path != item.path) return@update state
                            state.copy(previewContent = PreviewContent.TextContent(txt))
                        }
                    }
                    .onFailure { e ->
                        if (e is CancellationException) return@onFailure
                        _state.update { state ->
                            if (state.previewItem?.path != item.path) return@update state
                            state.copy(
                                previewContent = PreviewContent.Error(
                                    e.message ?: "อ่านไฟล์ไม่สำเร็จ กรุณากดลองใหม่อีกครั้ง"
                                )
                            )
                        }
                    }
            }
        }
    }

    fun retryPreview() {
        val current = _state.value.previewItem ?: return
        openPreview(current)
    }

    fun openAdjacentImage(delta: Int) {
        val current = _state.value.previewItem ?: return
        val imageItems = _state.value.items.filter { !it.isDirectory && CloudProtocol.isImageMime(it.mimeType, it.name) }
        val currentIdx = imageItems.indexOfFirst { it.path == current.path }
        if (currentIdx < 0) return
        val target = imageItems.getOrNull(currentIdx + delta) ?: return
        openPreview(target)
    }

    fun closePreview() {
        previewJob?.cancel()
        _state.update {
            it.copy(
                previewItem = null,
                previewImageIndex = -1,
                previewImageTotal = 0
            )
        }
    }

    fun downloadItemToPublic(item: CloudItem, onToast: (String) -> Unit) {
        if (!_state.value.isConnected) return
        viewModelScope.launch {
            _state.update {
                it.copy(transferProgress = TransferProgress("กำลังดาวน์โหลด ${item.name}...", 0L, item.size))
            }
            runCatching {
                withAutoReconnect { client ->
                    client.downloadToPublicDownloads(appContext, item) { done, total ->
                        _state.update {
                            it.copy(transferProgress = TransferProgress("กำลังดาวน์โหลด ${item.name}...", done, total))
                        }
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
        if (!_state.value.isConnected) return
        viewModelScope.launch {
            _state.update {
                it.copy(transferProgress = TransferProgress("กำลังเตรียมเปิด ${item.name}...", 0L, item.size))
            }
            runCatching {
                withAutoReconnect { client ->
                    client.downloadToCache(appContext, item) { done, total ->
                        _state.update {
                            it.copy(transferProgress = TransferProgress("กำลังโหลด ${item.name}...", done, total))
                        }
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
        if (!_state.value.isConnected) return
        val targetFolder = _state.value.currentPath
        viewModelScope.launch {
            _state.update {
                it.copy(transferProgress = TransferProgress("กำลังอัปโหลดไฟล์ขึ้นคลาวด์...", 0L, -1L))
            }
            runCatching {
                withAutoReconnect { client ->
                    client.uploadUri(appContext, targetFolder, pickedUri) { done, total ->
                        _state.update {
                            it.copy(transferProgress = TransferProgress("กำลังอัปโหลดไฟล์...", done, total))
                        }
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
        if (!_state.value.isConnected) return
        val targetFolder = _state.value.currentPath
        viewModelScope.launch {
            runCatching { withAutoReconnect { client -> client.createFolder(targetFolder, folderName) } }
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
        if (!_state.value.isConnected) return
        val targetFolder = _state.value.currentPath
        viewModelScope.launch {
            runCatching { withAutoReconnect { client -> client.deleteItem(item.path) } }
                .onSuccess {
                    onToast("ลบ ${item.name} แล้ว")
                    loadDirectory(targetFolder)
                }
                .onFailure { e ->
                    onToast("ลบไม่สำเร็จ: ${e.message}")
                }
        }
    }

    fun renameItem(item: CloudItem, newName: String, onToast: (String) -> Unit) {
        if (!_state.value.isConnected) return
        val clean = newName.trim()
        if (clean.isBlank() || clean == item.name) return
        val targetFolder = _state.value.currentPath
        viewModelScope.launch {
            runCatching { withAutoReconnect { client -> client.renameItem(item.path, clean) } }
                .onSuccess { renamed ->
                    onToast("เปลี่ยนชื่อเป็น ${renamed.name} แล้ว")
                    loadDirectory(targetFolder)
                }
                .onFailure { e ->
                    onToast("เปลี่ยนชื่อไม่สำเร็จ: ${e.message}")
                }
        }
    }

    fun disconnect() {
        autoReconnectLoopJob?.cancel()
        loadDirJob?.cancel()
        previewJob?.cancel()
        val bridge = activeTunnelBridge
        val spec = activeConnectionSpec
        CloudSessionPool.disconnectUiSession(
            context = appContext,
            server = spec?.let { SavedServer(it.displayAddress, it.pin, "", "", it.cloudId) },
            bridge = bridge
        )
        runCatching { bridge?.close() }
        activeTunnelBridge = null
        activeConnectionSpec = null
        activeApiClient = null
        _state.update {
            it.copy(
                isConnected = false,
                isReconnecting = false,
                connectionLostMessage = null,
                connectionMode = "",
                serverInfo = null,
                currentPath = "",
                items = emptyList(),
                previewItem = null,
                previewImageIndex = -1,
                previewImageTotal = 0,
                streamingItem = null,
                streamingUrl = "",
                transferProgress = null,
                browserError = null
            )
        }
        discoveryManager.startDiscovery()
    }

    private fun closeBridgeQuietly() {
        val bridge = activeTunnelBridge
        val spec = activeConnectionSpec
        CloudSessionPool.unregisterUiSession(
            server = spec?.let { SavedServer(it.displayAddress, it.pin, "", "", it.cloudId) },
            bridge = bridge
        )
        runCatching { bridge?.close() }
        activeTunnelBridge = null
    }

    override fun onCleared() {
        autoReconnectLoopJob?.cancel()
        connectivityCallback?.let { cb ->
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        connectivityCallback = null
        closeBridgeQuietly()
        discoveryManager.release()
        super.onCleared()
    }
}
