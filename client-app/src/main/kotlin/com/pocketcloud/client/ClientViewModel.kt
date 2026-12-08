package com.pocketcloud.client

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.LruCache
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
import com.pocketcloud.shared.FileListResponse
import com.pocketcloud.shared.ServerInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

enum class FileSortOption(val apiValue: String, val label: String) {
    NAME_ASC("name_asc", "ชื่อ (A → Z)"),
    NAME_DESC("name_desc", "ชื่อ (Z → A)"),
    DATE_DESC("date_desc", "ล่าสุด → เก่าสุด"),
    DATE_ASC("date_asc", "เก่าสุด → ล่าสุด"),
    SIZE_DESC("size_desc", "ขนาดใหญ่ → เล็ก"),
    SIZE_ASC("size_asc", "ขนาดเล็ก → ใหญ่");

    fun sortItems(items: List<CloudItem>): List<CloudItem> {
        if (items.size <= 1) return items
        val comparator: Comparator<CloudItem> = when (this) {
            NAME_ASC -> compareBy<CloudItem>({ !it.isDirectory }, { it.name.lowercase() })
            NAME_DESC -> compareBy<CloudItem> { !it.isDirectory }
                .thenByDescending { it.name.lowercase() }
            DATE_DESC -> compareBy<CloudItem> { !it.isDirectory }
                .thenByDescending { it.lastModified }
                .thenBy { it.name.lowercase() }
            DATE_ASC -> compareBy<CloudItem> { !it.isDirectory }
                .thenBy { it.lastModified }
                .thenBy { it.name.lowercase() }
            SIZE_DESC -> compareBy<CloudItem> { !it.isDirectory }
                .thenByDescending { it.size }
                .thenBy { it.name.lowercase() }
            SIZE_ASC -> compareBy<CloudItem> { !it.isDirectory }
                .thenBy { it.size }
                .thenBy { it.name.lowercase() }
        }
        return items.sortedWith(comparator)
    }

    companion object {
        fun fromApiValue(raw: String?): FileSortOption =
            entries.firstOrNull { it.apiValue.equals(raw?.trim(), ignoreCase = true) } ?: NAME_ASC
    }
}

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
    val totalItemCount: Int = 0,
    val hasMoreItems: Boolean = false,
    val isLoadingMore: Boolean = false,
    val searchResults: List<CloudItem>? = null,
    val isSearchingRemote: Boolean = false,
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
    val thumbnailEpoch: Int = 0,
    val cacheStats: CloudCacheStats = CloudCacheStats(),
    val sortOption: FileSortOption = FileSortOption.NAME_ASC
)

class ClientViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val PAGE_INITIAL_LIMIT = 150
        private const val PAGE_MORE_LIMIT = 300
        private const val PREFS_NAME = "pocketcloud_client_prefs"
        private const val KEY_FILE_SORT_OPTION = "file_sort_option_v1"
    }

    private data class ConnectionSpec(
        val displayAddress: String,
        val pin: String,
        val cloudId: String,
        val directUrl: String,
        val tlsCertSha256: String = ""
    )

    private data class CachedDirectory(
        val items: List<CloudItem>,
        val total: Int,
        val hasMore: Boolean,
        val cachedAtMs: Long
    )

    private val appContext = application.applicationContext
    private val clientPrefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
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
    private var loadMoreJob: Job? = null
    private var searchJob: Job? = null
    private var previewJob: Job? = null
    private var autoReconnectLoopJob: Job? = null
    private var serverEventJob: Job? = null
    private var handledInitialDeepLink = false
    private var attemptedAutoConnect = false

    private val reconnectMutex = Mutex()
    private val thumbnailSemaphore = Semaphore(2)
    private val dirCache = ConcurrentHashMap<String, CachedDirectory>()
    private val dirDiskDir: File by lazy { File(appContext.cacheDir, "client_dir_cache").apply { mkdirs() } }
    private val inFlightThumbs = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()
    private val thumbDiskDir: File by lazy { File(appContext.cacheDir, "client_thumbs").apply { mkdirs() } }
    @Volatile
    private var diskThumbWriteCount = 0
    private val thumbnailMemoryCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(4096)
    }
    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null

    init {
        val saved = savedStore.loadAll()
        val preferred = savedStore.getAutoConnectServer() ?: saved.firstOrNull()
        val savedSort = FileSortOption.fromApiValue(clientPrefs.getString(KEY_FILE_SORT_OPTION, null))
        _state.update {
            it.copy(
                savedServers = saved,
                addressInput = preferred?.address.orEmpty(),
                pinInput = preferred?.pin.orEmpty(),
                sortOption = savedSort
            )
        }
        registerNetworkMonitor()
        discoveryManager.startDiscovery()
        refreshCacheStats()
    }

    fun setSortOption(option: FileSortOption) {
        if (_state.value.sortOption == option) return
        clientPrefs.edit().putString(KEY_FILE_SORT_OPTION, option.apiValue).apply()
        dirCache.clear()
        _state.update { cur ->
            cur.copy(
                sortOption = option,
                items = option.sortItems(cur.items),
                searchResults = cur.searchResults?.let { option.sortItems(it) }
            )
        }
        if (_state.value.isConnected) {
            loadDirectory(_state.value.currentPath, forceRefresh = false)
        }
    }

    fun activeRootId(): String {
        val spec = activeConnectionSpec ?: return ""
        return CloudSessionPool.rootIdFor(
            SavedServer(
                address = spec.displayAddress,
                pin = spec.pin,
                deviceName = "",
                rootFolderName = "",
                cloudId = spec.cloudId
            )
        )
    }

    fun refreshCacheStats() {
        viewModelScope.launch(Dispatchers.IO) {
            val stats = CloudFileCacheManager.getStats(appContext)
            _state.update { it.copy(cacheStats = stats) }
        }
    }

    fun setMaxFileCacheMb(mb: Int, onToast: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            CloudFileCacheManager.setMaxCacheMb(appContext, mb)
            val stats = CloudFileCacheManager.getStats(appContext)
            _state.update { it.copy(cacheStats = stats) }
            val label = if (stats.maxFileCacheMb == 0) {
                "ปิดการเก็บแคชไฟล์แล้ว"
            } else {
                "ตั้งขนาดแคชไฟล์สูงสุดเป็น ${CloudProtocol.formatFileSize(stats.maxFileCacheBytes)} แล้ว"
            }
            withContext(Dispatchers.Main) { onToast(label) }
        }
    }

    fun setAutoClearOnDisconnect(enabled: Boolean, onToast: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            CloudFileCacheManager.setAutoClearOnDisconnect(appContext, enabled)
            val stats = CloudFileCacheManager.getStats(appContext)
            _state.update { it.copy(cacheStats = stats) }
            val msg = if (enabled) {
                "เปิดการล้างแคชอัตโนมัติตอนตัดการเชื่อมต่อแล้ว"
            } else {
                "ปิดการล้างแคชอัตโนมัติตอนตัดการเชื่อมต่อแล้ว"
            }
            withContext(Dispatchers.Main) { onToast(msg) }
        }
    }

    fun clearFileCache(onToast: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            CloudFileCacheManager.clearFileCache(appContext)
            val stats = CloudFileCacheManager.getStats(appContext)
            _state.update { it.copy(cacheStats = stats) }
            withContext(Dispatchers.Main) { onToast("ล้างแคชไฟล์ที่เปิดแล้วเรียบร้อย") }
        }
    }

    fun clearAllCaches(onToast: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            CloudFileCacheManager.clearAllCaches(appContext)
            thumbnailMemoryCache.evictAll()
            dirCache.clear()
            val stats = CloudFileCacheManager.getStats(appContext)
            _state.update {
                it.copy(
                    cacheStats = stats,
                    thumbnailEpoch = it.thumbnailEpoch + 1
                )
            }
            withContext(Dispatchers.Main) { onToast("ล้างแคชทั้งหมด (ไฟล์ + รูปย่อ + โฟลเดอร์) เรียบร้อย") }
        }
    }

    /** เชื่อมต่อคลาวด์เดิมที่จำไว้อัตโนมัติตอนเปิดแอป (จะจำไว้จนกว่าผู้ใช้จะกดตัดการเชื่อมต่อเอง) */
    fun tryAutoConnectIfRemembered() {
        if (attemptedAutoConnect) return
        attemptedAutoConnect = true
        val snap = _state.value
        if (snap.isConnected || snap.isConnecting) return
        val remembered = savedStore.getAutoConnectServer() ?: return
        connect(
            rawInput = remembered.address,
            rawPin = remembered.pin,
            explicitCloudId = remembered.cloudId,
            hintUrl = remembered.address.takeIf { it.startsWith("http", ignoreCase = true) }.orEmpty(),
            explicitTlsCertSha256 = remembered.tlsCertSha256
        )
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
            connect(
                rawInput = bestInput,
                rawPin = parsed.pin,
                explicitCloudId = parsed.cloudId,
                hintUrl = parsed.url,
                explicitTlsCertSha256 = parsed.tlsCertSha256
            )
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
        hintUrl: String = "",
        explicitTlsCertSha256: String = ""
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
                    directUrl = parsedLink.url.takeUnless { it.startsWith("cloud://", ignoreCase = true) }.orEmpty(),
                    tlsCertSha256 = parsedLink.tlsCertSha256.ifBlank { explicitTlsCertSha256 }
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
        val displayAddr = if (detectedCloudCode.isNotBlank()) {
            CloudCrypto.formatCloudCodeDisplay(detectedCloudCode)
        } else CloudApiClient.normalizeBaseUrl(trimmedInput)

        // Look up any previously TOFU-pinned TLS cert fingerprint for this saved server
        val savedPinFp = _state.value.savedServers.firstOrNull { existing ->
            existing.address.equals(displayAddr, ignoreCase = true) ||
                (detectedCloudCode.isNotBlank() && existing.cloudId.equals(detectedCloudCode, ignoreCase = true))
        }?.tlsCertSha256.orEmpty()
        val effectiveFp = explicitTlsCertSha256.ifBlank { savedPinFp }

        performConnection(
            ConnectionSpec(
                displayAddress = displayAddr,
                pin = cleanPin,
                cloudId = detectedCloudCode,
                directUrl = effectiveDirectUrl,
                tlsCertSha256 = effectiveFp
            )
        )
    }

    private suspend fun establishSession(spec: ConnectionSpec): Triple<CloudApiClient, ServerInfo, Pair<String, CloudBridgeHandle?>> {
        if (spec.cloudId.isNotBlank()) {
            val resolved = CloudClientConnector.connect(
                cloudCode = spec.cloudId,
                pin = spec.pin,
                hintUrls = listOfNotNull(spec.directUrl.takeIf { it.isNotBlank() }),
                pinnedTlsCertSha256 = spec.tlsCertSha256,
                directUrlTesterWithPin = { candidateUrl, candidatePin, certFp ->
                    val probeClient = CloudApiClient(
                        baseUrl = candidateUrl,
                        accessPin = candidatePin,
                        context = appContext,
                        connectTimeoutSec = 2L,
                        expectedTlsCertSha256 = certFp
                    )
                    probeClient.getServerInfo()
                    true
                }
            )
            val effectiveFp = resolved.tlsCertSha256.ifBlank { spec.tlsCertSha256 }
            val client = CloudApiClient(
                baseUrl = resolved.httpBaseUrl,
                accessPin = spec.pin,
                context = appContext,
                expectedTlsCertSha256 = if (resolved.bridge == null) effectiveFp else ""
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
                context = appContext,
                expectedTlsCertSha256 = spec.tlsCertSha256
            )
            val info = client.getServerInfo()
            val mode = when {
                client.normalizedBaseUrl.startsWith("https://", ignoreCase = true) -> {
                    val host = runCatching { java.net.URI(client.normalizedBaseUrl).host.orEmpty() }.getOrDefault("")
                    if (com.pocketcloud.shared.TlsCertManager.isPrivateOrLocalHost(host)) {
                        "Direct HTTPS (TLS Pinned)"
                    } else {
                        "Relay HTTPS"
                    }
                }
                else -> "Direct Wi-Fi/LAN"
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
                val pinnedFp = spec.tlsCertSha256
                    .ifBlank { finalInfo.tlsCertSha256 }
                    .ifBlank { finalClient.observedCertSha256 }
                val pinnedSpec = spec.copy(tlsCertSha256 = pinnedFp)

                activeConnectionSpec = pinnedSpec
                activeTunnelBridge = newBridge
                activeApiClient = finalClient
                discoveryManager.stopDiscovery()

                val savedEntry = SavedServer(
                    address = pinnedSpec.displayAddress,
                    pin = pinnedSpec.pin,
                    deviceName = finalInfo.deviceName,
                    rootFolderName = finalInfo.rootFolderName,
                    cloudId = pinnedSpec.cloudId,
                    tlsCertSha256 = pinnedFp
                )
                val updatedSaved = savedStore.save(savedEntry)
                savedStore.setAutoConnectServer(savedEntry)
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
                dirCache.clear()
                loadMoreJob?.cancel()
                searchJob?.cancel()
                inFlightThumbs.clear()
                startServerShutdownMonitor(finalClient, newBridge)
                loadDirectory("")
            } catch (e: Exception) {
                closeBridgeQuietly()
                val friendlyError = when (e) {
                    is CloudAuthException -> "รหัส PIN ไม่ถูกต้อง กรุณาตรวจสอบรหัส PIN บนเครื่อง Server"
                    is javax.net.ssl.SSLHandshakeException, is javax.net.ssl.SSLException ->
                        "การยืนยันความปลอดภัย TLS ล้มเหลว (${e.message ?: "ใบรับรองไม่ตรงกัน"}) — หากเครื่อง Server ติดตั้งใหม่ให้ลบรายการเก่าแล้วสแกน QR ใหม่"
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

    private fun startServerShutdownMonitor(client: CloudApiClient, bridge: CloudBridgeHandle?) {
        serverEventJob?.cancel()
        if (bridge != null) {
            bridge.setOnServerShutdownListener { reason ->
                handleRemoteServerShutdown(reason)
            }
            return
        }
        serverEventJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive && _state.value.isConnected && activeApiClient === client) {
                val keepListening = try {
                    when (client.listenServerEvents { reason -> handleRemoteServerShutdown(reason) }) {
                        true -> false   // Received server_shutdown -> disconnecting
                        null -> false   // Older server without /api/events -> stop silently
                        false -> true   // Stream closed transiently -> retry after delay
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    true
                }
                if (!keepListening) break
                delay(4000L)
            }
        }
    }

    private fun handleRemoteServerShutdown(reason: String) {
        viewModelScope.launch {
            val snap = _state.value
            if (!snap.isConnected) return@launch
            val serverName = snap.serverInfo?.deviceName.orEmpty()
            val notice = if (serverName.isNotBlank()) {
                "เซิร์ฟเวอร์ $serverName ปิดการทำงานแล้ว ระบบตัดการเชื่อมต่ออัตโนมัติ"
            } else {
                reason.ifBlank { "เซิร์ฟเวอร์ปิดการทำงานแล้ว ระบบตัดการเชื่อมต่ออัตโนมัติ" }
            }
            disconnect(disconnectNotice = notice)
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

                val resolvedPinFp = newInfo.tlsCertSha256.ifBlank {
                    newClient.observedCertSha256.ifBlank { spec.tlsCertSha256 }
                }
                if (resolvedPinFp.isNotBlank() && spec.tlsCertSha256.isBlank()) {
                    activeConnectionSpec = spec.copy(tlsCertSha256 = resolvedPinFp)
                }

                CloudSessionPool.registerUiSession(
                    context = appContext,
                    server = SavedServer(
                        address = spec.displayAddress,
                        pin = spec.pin,
                        deviceName = newInfo.deviceName,
                        rootFolderName = newInfo.rootFolderName,
                        cloudId = spec.cloudId,
                        tlsCertSha256 = resolvedPinFp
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
                startServerShutdownMonitor(newClient, newBridge)
                newClient
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!_state.value.isConnected) return@withLock null
                val msg = if (e is CloudAuthException) {
                    "รหัส PIN บนเครื่อง Server เปลี่ยนไป กรุณาเชื่อมต่อใหม่"
                } else {
                    "การเชื่อมต่อขาดหาย — ระบบกำลังรอเน็ตและเชื่อมต่อใหม่อัตโนมัติ"
                }
                _state.update {
                    if (!it.isConnected) return@update it
                    it.copy(
                        isReconnecting = false,
                        connectionLostMessage = msg
                    )
                }
                if (e !is CloudAuthException && _state.value.isConnected) {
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

    private fun serverScopeKey(): String {
        val spec = activeConnectionSpec
        return spec?.cloudId?.takeIf { it.isNotBlank() }
            ?: spec?.directUrl?.takeIf { it.isNotBlank() }
            ?: spec?.displayAddress
            ?: "default"
    }

    private fun thumbKey(path: String, lastModified: Long): String =
        "${serverScopeKey()}|$path|$lastModified"

    private fun thumbDiskFile(cacheKey: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(cacheKey.toByteArray(Charsets.UTF_8))
        val hex = buildString(32) {
            for (i in 0 until 16) {
                val b = digest[i].toInt() and 0xFF
                append(Character.forDigit(b ushr 4, 16))
                append(Character.forDigit(b and 0x0F, 16))
            }
        }
        return File(thumbDiskDir, "$hex.jpg")
    }

    private fun trimThumbDiskCacheIfNeeded() {
        val writes = ++diskThumbWriteCount
        if (writes % 40 != 0) return
        runCatching {
            val files = thumbDiskDir.listFiles() ?: return
            if (files.size <= 600) return
            files.sortedBy { it.lastModified() }
                .take(files.size - 450)
                .forEach { it.delete() }
        }
    }

    private fun dirDiskFile(path: String, sortOption: FileSortOption = _state.value.sortOption): File {
        val rawKey = "${serverScopeKey()}|${sortOption.apiValue}|$path"
        val digest = MessageDigest.getInstance("SHA-256").digest(rawKey.toByteArray(Charsets.UTF_8))
        val hex = buildString(32) {
            for (i in 0 until 16) {
                val b = digest[i].toInt() and 0xFF
                append(Character.forDigit(b ushr 4, 16))
                append(Character.forDigit(b and 0x0F, 16))
            }
        }
        return File(dirDiskDir, "$hex.json")
    }

    private fun readDirDiskCache(path: String, sortOption: FileSortOption): CachedDirectory? = runCatching {
        val f = dirDiskFile(path, sortOption)
        if (!f.isFile || f.length() <= 0L) return@runCatching null
        val parsed = CloudProtocol.json.decodeFromString<FileListResponse>(f.readText(Charsets.UTF_8))
        val total = if (parsed.total >= 0) parsed.total else parsed.items.size
        CachedDirectory(sortOption.sortItems(parsed.items), total, parsed.hasMore, f.lastModified())
    }.getOrNull()

    private fun writeDirDiskCache(
        path: String,
        sortOption: FileSortOption,
        items: List<CloudItem>,
        total: Int,
        hasMore: Boolean
    ) {
        runCatching {
            val capped = if (items.size > PAGE_INITIAL_LIMIT) items.take(PAGE_INITIAL_LIMIT) else items
            val payload = FileListResponse(
                path = path,
                items = capped,
                total = total,
                offset = 0,
                hasMore = hasMore || items.size > capped.size
            )
            dirDiskFile(path, sortOption).writeText(CloudProtocol.json.encodeToString(payload), Charsets.UTF_8)
            val files = dirDiskDir.listFiles()
            if (files != null && files.size > 40) {
                files.sortedBy { it.lastModified() }.take(files.size - 30).forEach { it.delete() }
            }
        }
    }

    private fun putDirCache(path: String, items: List<CloudItem>, total: Int, hasMore: Boolean) {
        if (dirCache.size >= 80 && !dirCache.containsKey(path)) {
            val oldestKey = dirCache.entries.minByOrNull { it.value.cachedAtMs }?.key
            if (oldestKey != null) dirCache.remove(oldestKey)
        }
        dirCache[path] = CachedDirectory(items, total, hasMore, System.currentTimeMillis())
    }

    private fun invalidateDirectoryCache(path: String) {
        val clean = path.trim('/')
        dirCache.remove(clean)
        for (opt in FileSortOption.entries) {
            runCatching { dirDiskFile(clean, opt).delete() }
        }
        val prefix = if (clean.isEmpty()) "" else "$clean/"
        if (prefix.isNotEmpty()) {
            val iter = dirCache.keys.iterator()
            while (iter.hasNext()) {
                if (iter.next().startsWith(prefix)) iter.remove()
            }
        }
    }

    fun loadDirectory(path: String, forceRefresh: Boolean = false) {
        if (!_state.value.isConnected) return
        val cleanPath = path.trim('/')
        val activeSort = _state.value.sortOption
        loadDirJob?.cancel()
        loadMoreJob?.cancel()
        searchJob?.cancel()
        // ยกเลิกโหลดรูปย่อที่ค้างจากโฟลเดอร์เก่าทันที เพื่อให้ /api/files ได้แบนด์วิดท์เต็ม 100%
        activeApiClient?.cancelPendingThumbnails()

        val cached = if (!forceRefresh) dirCache[cleanPath] else null
        val cacheAgeMs = cached?.let { System.currentTimeMillis() - it.cachedAtMs } ?: Long.MAX_VALUE
        if (cached != null) {
            // แสดงรายการจากแคชทันที (0ms) แล้วค่อยรีเฟรชเงียบ ๆ เบื้องหลังหากเก่ากว่า 10 วิ
            _state.update {
                it.copy(
                    currentPath = cleanPath,
                    items = cached.items,
                    totalItemCount = cached.total,
                    hasMoreItems = cached.hasMore,
                    isLoadingMore = false,
                    searchResults = null,
                    isSearchingRemote = false,
                    isLoadingFiles = cacheAgeMs > 10_000L,
                    browserError = null
                )
            }
            if (cacheAgeMs <= 10_000L) {
                return
            }
        } else {
            val sameFolder = _state.value.currentPath.trim('/') == cleanPath
            _state.update {
                it.copy(
                    currentPath = cleanPath,
                    items = if (sameFolder) it.items else emptyList(),
                    totalItemCount = if (sameFolder) it.totalItemCount else 0,
                    hasMoreItems = if (sameFolder) it.hasMoreItems else false,
                    isLoadingMore = false,
                    searchResults = null,
                    isSearchingRemote = false,
                    isLoadingFiles = true,
                    browserError = null
                )
            }
        }

        loadDirJob = viewModelScope.launch {
            // ถ้าไม่มีใน RAM ให้ลองอ่านแคชหน้าแรกจากดิสก์ก่อน (< 15ms) จะได้ไม่เห็นหน้าหมุนว่างเปล่าตอนเปิดแอปใหม่
            var hadWarmCache = cached != null
            if (!forceRefresh && !hadWarmCache) {
                val diskCached = withContext(Dispatchers.IO) { readDirDiskCache(cleanPath, activeSort) }
                if (diskCached != null && isActive && _state.value.currentPath.trim('/') == cleanPath && _state.value.sortOption == activeSort) {
                    hadWarmCache = true
                    _state.update { cur ->
                        if (cur.currentPath.trim('/') != cleanPath || cur.sortOption != activeSort) return@update cur
                        cur.copy(
                            items = diskCached.items,
                            totalItemCount = diskCached.total,
                            hasMoreItems = diskCached.hasMore
                        )
                    }
                }
            }

            runCatching {
                withAutoReconnect { client ->
                    client.listFiles(
                        relativePath = cleanPath,
                        offset = 0,
                        limit = PAGE_INITIAL_LIMIT,
                        forceRefresh = forceRefresh,
                        sort = activeSort.apiValue
                    )
                }
            }
                .onSuccess { resp ->
                    if (_state.value.sortOption != activeSort) return@onSuccess
                    val normalized = resp.path.trim('/')
                    val total = if (resp.total >= 0) resp.total else resp.items.size
                    val sortedItems = activeSort.sortItems(resp.items)
                    putDirCache(normalized, sortedItems, total, resp.hasMore)
                    withContext(Dispatchers.IO) {
                        writeDirDiskCache(normalized, activeSort, sortedItems, total, resp.hasMore)
                    }
                    _state.update { cur ->
                        if (cur.sortOption != activeSort) return@update cur
                        if (cur.currentPath.trim('/') != cleanPath && cur.currentPath.trim('/') != normalized) {
                            return@update cur
                        }
                        val unchanged = hadWarmCache && cur.items == sortedItems &&
                            cur.totalItemCount == total && cur.hasMoreItems == resp.hasMore
                        cur.copy(
                            currentPath = normalized,
                            items = if (unchanged) cur.items else sortedItems,
                            totalItemCount = total,
                            hasMoreItems = resp.hasMore,
                            isLoadingMore = false,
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
                                isLoadingMore = false,
                                browserError = if (hadWarmCache) null
                                else (e.message ?: "โหลดรายชื่อไฟล์ไม่สำเร็จ กดลองใหม่เพื่อโหลดอีกครั้ง")
                            )
                        }
                    }
                }
        }
    }

    /** โหลดรายการหน้าถัดไปอัตโนมัติเมื่อเลื่อนลงใกล้ท้ายลิสต์ (ดึงจากแคชฝั่ง Server ใน ~20ms) */
    fun loadMoreItems() {
        val snap = _state.value
        if (!snap.isConnected || !snap.hasMoreItems || snap.isLoadingMore || snap.isLoadingFiles) return
        val targetPath = snap.currentPath.trim('/')
        val activeSort = snap.sortOption
        val nextOffset = snap.items.size
        loadMoreJob?.cancel()
        loadMoreJob = viewModelScope.launch {
            _state.update { it.copy(isLoadingMore = true) }
            runCatching {
                withAutoReconnect { client ->
                    client.listFiles(
                        relativePath = targetPath,
                        offset = nextOffset,
                        limit = PAGE_MORE_LIMIT,
                        sort = activeSort.apiValue
                    )
                }
            }
                .onSuccess { resp ->
                    _state.update { cur ->
                        if (cur.currentPath.trim('/') != targetPath || cur.sortOption != activeSort) return@update cur
                        val seen = cur.items.mapTo(HashSet(cur.items.size + resp.items.size)) { it.path }
                        val merged = ArrayList<CloudItem>(cur.items.size + resp.items.size).apply {
                            addAll(cur.items)
                            for (item in resp.items) {
                                if (seen.add(item.path)) add(item)
                            }
                        }
                        val total = if (resp.total >= 0) resp.total else merged.size
                        putDirCache(targetPath, merged, total, resp.hasMore)
                        cur.copy(
                            items = merged,
                            totalItemCount = total,
                            hasMoreItems = resp.hasMore,
                            isLoadingMore = false
                        )
                    }
                }
                .onFailure { e ->
                    if (e !is CancellationException) {
                        _state.update { it.copy(isLoadingMore = false) }
                    }
                }
        }
    }

    /** ค้นหาข้ามทุกไฟล์บน Server เมื่อโฟลเดอร์ยังโหลดแบบแบ่งหน้า (ไม่ครบทุกไฟล์ในเครื่อง) */
    fun searchCurrentDirectory(query: String) {
        searchJob?.cancel()
        val cleanQ = query.trim()
        val snap = _state.value
        if (cleanQ.isEmpty() || !snap.hasMoreItems) {
            if (snap.searchResults != null || snap.isSearchingRemote) {
                _state.update { it.copy(searchResults = null, isSearchingRemote = false) }
            }
            return
        }
        val targetPath = snap.currentPath.trim('/')
        val activeSort = snap.sortOption
        searchJob = viewModelScope.launch {
            delay(250L)
            _state.update { it.copy(isSearchingRemote = true) }
            runCatching {
                withAutoReconnect { client ->
                    client.listFiles(
                        relativePath = targetPath,
                        offset = 0,
                        limit = 300,
                        query = cleanQ,
                        sort = activeSort.apiValue
                    )
                }
            }
                .onSuccess { resp ->
                    _state.update { cur ->
                        if (cur.currentPath.trim('/') != targetPath || cur.sortOption != activeSort) return@update cur
                        cur.copy(searchResults = activeSort.sortItems(resp.items), isSearchingRemote = false)
                    }
                }
                .onFailure { e ->
                    if (e !is CancellationException) {
                        _state.update { it.copy(isSearchingRemote = false) }
                    }
                }
        }
    }

    fun refreshCurrentDirectory() {
        val cur = _state.value.currentPath
        invalidateDirectoryCache(cur)
        _state.update { it.copy(thumbnailEpoch = it.thumbnailEpoch + 1) }
        loadDirectory(cur, forceRefresh = true)
    }

    fun navigateUp() {
        val cur = _state.value.currentPath
        val parent = cur.substringBeforeLast('/', "").takeIf { cur.contains('/') } ?: ""
        loadDirectory(parent)
    }

    fun getCachedThumbnail(path: String, lastModified: Long = 0L): Bitmap? =
        thumbnailMemoryCache.get(thumbKey(path, lastModified))

    suspend fun fetchThumbnail(path: String, lastModified: Long = 0L): Bitmap? {
        val key = thumbKey(path, lastModified)
        thumbnailMemoryCache.get(key)?.let { return it }
        if (!_state.value.isConnected || _state.value.isReconnecting) return null
        if (activeTunnelBridge?.isAlive == false) {
            scheduleBackgroundReconnect()
            return null
        }

        // 1) ตรวจแคชบนดิสก์ก่อน (เร็วและไม่กินเครือข่าย)
        val diskHit = withContext(Dispatchers.IO) {
            runCatching {
                val f = thumbDiskFile(key)
                if (f.isFile && f.length() > 0L) BitmapFactory.decodeFile(f.absolutePath) else null
            }.getOrNull()
        }
        if (diskHit != null) {
            thumbnailMemoryCache.put(key, diskHit)
            return diskHit
        }

        // รอให้การโหลดรายชื่อโฟลเดอร์เสร็จก่อน เพื่อไม่ให้รูปย่อแย่งแบนด์วิดท์กับ /api/files
        var waitLoops = 0
        while (_state.value.isLoadingFiles && waitLoops < 60) {
            delay(100L)
            waitLoops++
        }
        if (!_state.value.isConnected || _state.value.isReconnecting) return null

        // 2) รวมคำขอซ้ำของไฟล์เดียวกันไม่ให้ยิงเครือข่ายซ้อนกัน
        val mine = CompletableDeferred<Bitmap?>()
        val existing = inFlightThumbs.putIfAbsent(key, mine)
        if (existing != null) {
            return existing.await()
        }

        var result: Bitmap? = null
        try {
            val client = activeApiClient ?: return null
            result = thumbnailSemaphore.withPermit {
                if (!_state.value.isConnected || _state.value.isLoadingFiles || activeTunnelBridge?.isAlive == false) {
                    return@withPermit null
                }
                try {
                    val bytes = client.fetchThumbnailBytes(path, maxDim = 160) ?: return@withPermit null
                    val bmp = withContext(Dispatchers.IO) {
                        runCatching {
                            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (decoded != null) {
                                runCatching {
                                    thumbDiskFile(key).writeBytes(bytes)
                                    trimThumbDiskCacheIfNeeded()
                                }
                            }
                            decoded
                        }.getOrNull()
                    }
                    if (bmp != null) {
                        thumbnailMemoryCache.put(key, bmp)
                    }
                    bmp
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (isRecoverableNetworkError(e)) {
                        scheduleBackgroundReconnect()
                    }
                    null
                }
            }
            return result
        } finally {
            inFlightThumbs.remove(key, mine)
            mine.complete(result)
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
            val rootId = activeRootId()
            if (isImage) {
                runCatching {
                    // 1) Fast-path: check full file cache (shared with BestSpace/SAF) OR 1440px preview cache on disk
                    if (rootId.isNotBlank() && CloudFileCacheManager.isEnabled(appContext)) {
                        val cachedBmp = withContext(Dispatchers.IO) {
                            val fullFile = CloudFileCacheManager.getCompleteFile(
                                appContext,
                                rootId,
                                item.path,
                                item.size,
                                item.lastModified
                            )
                            val previewFile = fullFile ?: CloudFileCacheManager.getCompleteFile(
                                appContext,
                                rootId,
                                "${item.path}#preview1440",
                                0L,
                                item.lastModified
                            )
                            previewFile?.let { f ->
                                activeApiClient?.decodeSampledBitmapFromFile(f, maxDim = 1920)
                                    ?: BitmapFactory.decodeFile(f.absolutePath)
                            }
                        }
                        if (cachedBmp != null) return@runCatching cachedBmp
                    }

                    // 2) Cache miss -> fetch over network & store in unified CloudFileCacheManager
                    withAutoReconnect { client ->
                        val fetched = client.fetchImagePreviewBytes(item.path) ?: return@withAutoReconnect null
                        val (bytes, isFullFile) = fetched
                        if (rootId.isNotBlank() && CloudFileCacheManager.isEnabled(appContext)) {
                            withContext(Dispatchers.IO) {
                                CloudFileCacheManager.putCompleteBytes(
                                    context = appContext,
                                    rootId = rootId,
                                    relativePath = if (isFullFile) item.path else "${item.path}#preview1440",
                                    fileName = item.name,
                                    fileSize = if (isFullFile) item.size else bytes.size.toLong(),
                                    lastModified = item.lastModified,
                                    bytes = bytes
                                )
                            }
                        }
                        client.decodeSampledBitmap(bytes, maxDim = 1920)
                    }
                }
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
                runCatching {
                    // 1) Fast-path: check cached file on disk (shared with BestSpace/SAF)
                    if (rootId.isNotBlank() && CloudFileCacheManager.isEnabled(appContext)) {
                        val cachedTxt = withContext(Dispatchers.IO) {
                            val cachedFile = CloudFileCacheManager.getCompleteFile(
                                appContext,
                                rootId,
                                item.path,
                                item.size,
                                item.lastModified
                            ) ?: return@withContext null
                            cachedFile.inputStream().use { input ->
                                val maxBytes = 256 * 1024
                                val buf = ByteArray(minOf(maxBytes.toLong(), cachedFile.length()).toInt().coerceAtLeast(1))
                                val read = input.read(buf)
                                if (read > 0) String(buf, 0, read, Charsets.UTF_8) else ""
                            }
                        }
                        if (cachedTxt != null) return@runCatching cachedTxt
                    }

                    // 2) Cache miss -> fetch text preview and cache whole file if small enough (<= 256 KB)
                    withAutoReconnect { client ->
                        val txt = client.fetchTextPreview(item.path)
                        if (rootId.isNotBlank() &&
                            CloudFileCacheManager.isEnabled(appContext) &&
                            item.size in 1L..(256L * 1024L)
                        ) {
                            withContext(Dispatchers.IO) {
                                val raw = txt.toByteArray(Charsets.UTF_8)
                                if (raw.size.toLong() == item.size) {
                                    CloudFileCacheManager.putCompleteBytes(
                                        context = appContext,
                                        rootId = rootId,
                                        relativePath = item.path,
                                        fileName = item.name,
                                        fileSize = item.size,
                                        lastModified = item.lastModified,
                                        bytes = raw
                                    )
                                }
                            }
                        }
                        txt
                    }
                }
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
        if (item.isDirectory) {
            downloadItemsToPublic(listOf(item), onToast)
            return
        }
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

    /** ดาวน์โหลดหลายรายการพร้อมกัน รองรับทั้งไฟล์และโฟลเดอร์ (แตกโฟลเดอร์ย่อยและเก็บโครงสร้างโฟลเดอร์ลง Downloads/PocketCloud) */
    fun downloadItemsToPublic(items: List<CloudItem>, onToast: (String) -> Unit) {
        if (!_state.value.isConnected || items.isEmpty()) return
        if (items.size == 1 && !items.first().isDirectory) {
            downloadItemToPublic(items.first(), onToast)
            return
        }
        viewModelScope.launch {
            _state.update {
                it.copy(transferProgress = TransferProgress("กำลังรวบรวมรายการที่จะดาวน์โหลด...", 0L, -1L))
            }
            val queue = ArrayList<Pair<CloudItem, String>>()
            val walkResult = runCatching {
                suspend fun collectFolder(dir: CloudItem, subDir: String) {
                    val listing = withAutoReconnect { client -> client.listFiles(dir.path) }
                    for (child in listing.items) {
                        if (child.isDirectory) {
                            val nextSub = if (subDir.isEmpty()) child.name else "$subDir/${child.name}"
                            collectFolder(child, nextSub)
                        } else {
                            queue.add(child to subDir)
                        }
                    }
                }
                for (item in items) {
                    if (item.isDirectory) {
                        collectFolder(item, item.name)
                    } else {
                        queue.add(item to "")
                    }
                }
            }
            if (walkResult.isFailure) {
                _state.update { it.copy(transferProgress = null) }
                onToast("อ่านรายการโฟลเดอร์ไม่สำเร็จ: ${walkResult.exceptionOrNull()?.message}")
                return@launch
            }
            if (queue.isEmpty()) {
                _state.update { it.copy(transferProgress = null) }
                onToast("ไม่มีไฟล์ภายในรายการที่เลือก")
                return@launch
            }

            var successCount = 0
            var failedCount = 0
            var lastError: String? = null
            val totalFiles = queue.size
            for ((idx, pair) in queue.withIndex()) {
                val (fileItem, subDir) = pair
                val label = "กำลังดาวน์โหลด (${idx + 1}/$totalFiles) ${fileItem.name}"
                _state.update {
                    it.copy(transferProgress = TransferProgress(label, 0L, fileItem.size))
                }
                val res = runCatching {
                    withAutoReconnect { client ->
                        client.downloadToPublicDownloads(appContext, fileItem, relativeSubDir = subDir) { done, total ->
                            _state.update {
                                it.copy(transferProgress = TransferProgress(label, done, total))
                            }
                        }
                    }
                }
                if (res.isSuccess) {
                    successCount++
                } else {
                    failedCount++
                    lastError = res.exceptionOrNull()?.message
                }
            }
            _state.update { it.copy(transferProgress = null) }
            val msg = if (failedCount == 0) {
                "ดาวน์โหลดสำเร็จ $successCount ไฟล์ ลง Downloads/PocketCloud"
            } else {
                "ดาวน์โหลดสำเร็จ $successCount/$totalFiles ไฟล์ (ล้มเหลว $failedCount: ${lastError ?: "ผิดพลาด"})"
            }
            onToast(msg)
        }
    }

    fun downloadItemForOpenWith(item: CloudItem, onReady: (File, CloudItem) -> Unit, onError: (String) -> Unit) {
        if (!_state.value.isConnected) return
        val rootId = activeRootId()
        viewModelScope.launch {
            // Fast-path: instant open from unified file cache (shared with BestSpace/SAF)
            if (rootId.isNotBlank() && CloudFileCacheManager.isEnabled(appContext)) {
                val cachedHit = withContext(Dispatchers.IO) {
                    CloudFileCacheManager.getCompleteFile(
                        context = appContext,
                        rootId = rootId,
                        relativePath = item.path,
                        fileSize = item.size,
                        lastModified = item.lastModified
                    )
                }
                if (cachedHit != null) {
                    onReady(cachedHit, item)
                    return@launch
                }
            }

            _state.update {
                it.copy(transferProgress = TransferProgress("กำลังเตรียมเปิด ${item.name}...", 0L, item.size))
            }
            runCatching {
                val downloaded = withAutoReconnect { client ->
                    client.downloadToCache(appContext, item) { done, total ->
                        _state.update {
                            it.copy(transferProgress = TransferProgress("กำลังโหลด ${item.name}...", done, total))
                        }
                    }
                }
                if (rootId.isNotBlank() && CloudFileCacheManager.isEnabled(appContext)) {
                    withContext(Dispatchers.IO) {
                        CloudFileCacheManager.promoteCompleteFile(
                            context = appContext,
                            rootId = rootId,
                            relativePath = item.path,
                            fileName = item.name,
                            fileSize = item.size,
                            lastModified = item.lastModified,
                            sourceFile = downloaded
                        )
                    } ?: downloaded
                } else {
                    downloaded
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
        uploadPickedUris(listOf(pickedUri), onToast)
    }

    /** อัปโหลดได้หลายไฟล์พร้อมกันไปยังโฟลเดอร์ปัจจุบันบนคลาวด์ */
    fun uploadPickedUris(pickedUris: List<Uri>, onToast: (String) -> Unit) {
        if (!_state.value.isConnected || pickedUris.isEmpty()) return
        val targetFolder = _state.value.currentPath
        viewModelScope.launch {
            var successCount = 0
            var failedCount = 0
            var lastError: String? = null
            var lastUploadedName = ""
            val totalFiles = pickedUris.size
            for ((idx, uri) in pickedUris.withIndex()) {
                val displayName = withContext(Dispatchers.IO) { queryUriDisplayName(uri) }
                val label = if (totalFiles == 1) {
                    "กำลังอัปโหลด $displayName..."
                } else {
                    "กำลังอัปโหลด (${idx + 1}/$totalFiles) $displayName"
                }
                _state.update {
                    it.copy(transferProgress = TransferProgress(label, 0L, -1L))
                }
                val res = runCatching {
                    withAutoReconnect { client ->
                        client.uploadUri(appContext, targetFolder, uri) { done, total ->
                            _state.update {
                                it.copy(transferProgress = TransferProgress(label, done, total))
                            }
                        }
                    }
                }
                if (res.isSuccess) {
                    successCount++
                    lastUploadedName = res.getOrNull()?.name ?: displayName
                } else {
                    failedCount++
                    lastError = res.exceptionOrNull()?.message
                }
            }
            _state.update { it.copy(transferProgress = null) }
            val msg = when {
                totalFiles == 1 && successCount == 1 -> "อัปโหลด $lastUploadedName สำเร็จ"
                failedCount == 0 -> "อัปโหลดสำเร็จ $successCount ไฟล์"
                else -> "อัปโหลดสำเร็จ $successCount/$totalFiles ไฟล์ (ล้มเหลว $failedCount: ${lastError ?: "ผิดพลาด"})"
            }
            onToast(msg)
            invalidateDirectoryCache(targetFolder)
            loadDirectory(targetFolder, forceRefresh = true)
        }
    }

    private data class LocalTreeFile(
        val uri: Uri,
        val name: String,
        val size: Long,
        val remoteParentPath: String
    )

    /** อัปโหลดทั้งโฟลเดอร์ (รวมโฟลเดอร์ย่อยและไฟล์ทั้งหมดข้างใน) ขึ้นคลาวด์ */
    fun uploadPickedFolderTree(treeUri: Uri, onToast: (String) -> Unit) {
        if (!_state.value.isConnected) return
        val baseRemotePath = _state.value.currentPath
        viewModelScope.launch {
            _state.update {
                it.copy(transferProgress = TransferProgress("กำลังสแกนไฟล์ในโฟลเดอร์ที่เลือก...", 0L, -1L))
            }
            val scanResult = runCatching {
                withContext(Dispatchers.IO) {
                    val resolver = appContext.contentResolver
                    val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                    val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
                    var rootName = "Folder"
                    resolver.query(rootDocUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst() && !c.isNull(0)) {
                            c.getString(0)?.takeIf { it.isNotBlank() }?.let { rootName = it }
                        }
                    }
                    val safeRootName = CloudProtocol.sanitizeFileName(rootName)
                    val dirsToCreate = ArrayList<Pair<String, String>>() // (parentPath, dirName)
                    val filesToUpload = ArrayList<LocalTreeFile>()

                    fun walk(parentDocId: String, remoteDirPath: String) {
                        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
                        val proj = arrayOf(
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE,
                            DocumentsContract.Document.COLUMN_SIZE
                        )
                        resolver.query(childrenUri, proj, null, null, null)?.use { c ->
                            while (c.moveToNext()) {
                                val docId = c.getString(0) ?: continue
                                val rawName = c.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                                val mime = if (c.isNull(2)) "" else c.getString(2).orEmpty()
                                val size = if (c.isNull(3)) -1L else c.getLong(3)
                                val safeName = CloudProtocol.sanitizeFileName(rawName)
                                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                    dirsToCreate.add(remoteDirPath to safeName)
                                    val nextRemote = if (remoteDirPath.isEmpty()) safeName else "$remoteDirPath/$safeName"
                                    walk(docId, nextRemote)
                                } else {
                                    val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                                    filesToUpload.add(LocalTreeFile(fileUri, safeName, size, remoteDirPath))
                                }
                            }
                        }
                    }

                    dirsToCreate.add(baseRemotePath to safeRootName)
                    val topRemote = if (baseRemotePath.isEmpty()) safeRootName else "$baseRemotePath/$safeRootName"
                    walk(rootDocId, topRemote)
                    Triple(safeRootName, dirsToCreate, filesToUpload)
                }
            }

            val (rootName, dirsToCreate, filesToUpload) = scanResult.getOrElse { e ->
                _state.update { it.copy(transferProgress = null) }
                onToast("อ่านโฟลเดอร์ที่เลือกไม่สำเร็จ: ${e.message}")
                return@launch
            }

            // สร้างโครงสร้างโฟลเดอร์บนคลาวด์ก่อน (ถ้ามีอยู่แล้วจะข้ามได้อัตโนมัติ)
            for ((idx, dirPair) in dirsToCreate.withIndex()) {
                val (parentPath, dirName) = dirPair
                _state.update {
                    it.copy(transferProgress = TransferProgress("กำลังสร้างโฟลเดอร์ (${idx + 1}/${dirsToCreate.size}) $dirName...", 0L, -1L))
                }
                runCatching {
                    withAutoReconnect { client -> client.createFolder(parentPath, dirName) }
                }
            }

            if (filesToUpload.isEmpty()) {
                _state.update { it.copy(transferProgress = null) }
                onToast("สร้างโฟลเดอร์ $rootName แล้ว (ไม่มีไฟล์ข้างใน)")
                invalidateDirectoryCache(baseRemotePath)
                loadDirectory(baseRemotePath, forceRefresh = true)
                return@launch
            }

            var successCount = 0
            var failedCount = 0
            var lastError: String? = null
            val totalFiles = filesToUpload.size
            for ((idx, item) in filesToUpload.withIndex()) {
                val label = "กำลังอัปโหลดโฟลเดอร์ (${idx + 1}/$totalFiles) ${item.name}"
                _state.update {
                    it.copy(transferProgress = TransferProgress(label, 0L, item.size))
                }
                val res = runCatching {
                    withAutoReconnect { client ->
                        client.uploadUri(
                            context = appContext,
                            parentPath = item.remoteParentPath,
                            sourceUri = item.uri,
                            overrideName = item.name,
                            overrideSize = item.size
                        ) { done, total ->
                            _state.update {
                                it.copy(transferProgress = TransferProgress(label, done, total))
                            }
                        }
                    }
                }
                if (res.isSuccess) {
                    successCount++
                } else {
                    failedCount++
                    lastError = res.exceptionOrNull()?.message
                }
            }

            _state.update { it.copy(transferProgress = null) }
            val msg = if (failedCount == 0) {
                "อัปโหลดโฟลเดอร์ $rootName สำเร็จ ($successCount ไฟล์)"
            } else {
                "อัปโหลดโฟลเดอร์ $rootName สำเร็จ $successCount/$totalFiles ไฟล์ (ล้มเหลว $failedCount: ${lastError ?: "ผิดพลาด"})"
            }
            onToast(msg)
            invalidateDirectoryCache(baseRemotePath)
            loadDirectory(baseRemotePath, forceRefresh = true)
        }
    }

    private fun queryUriDisplayName(uri: Uri): String {
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { return it }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "ไฟล์"
    }

    fun createFolder(folderName: String, onToast: (String) -> Unit) {
        if (!_state.value.isConnected) return
        val targetFolder = _state.value.currentPath
        viewModelScope.launch {
            runCatching { withAutoReconnect { client -> client.createFolder(targetFolder, folderName) } }
                .onSuccess {
                    onToast("สร้างโฟลเดอร์ $folderName แล้ว")
                    invalidateDirectoryCache(targetFolder)
                    loadDirectory(targetFolder, forceRefresh = true)
                }
                .onFailure { e ->
                    onToast("สร้างโฟลเดอร์ไม่สำเร็จ: ${e.message}")
                }
        }
    }

    fun deleteItem(item: CloudItem, onToast: (String) -> Unit) {
        deleteItems(listOf(item), onToast)
    }

    fun deleteItems(items: List<CloudItem>, onToast: (String) -> Unit) {
        if (!_state.value.isConnected || items.isEmpty()) return
        val targetFolder = _state.value.currentPath
        val rootId = activeRootId()
        viewModelScope.launch {
            var ok = 0
            var fail = 0
            var lastErr: String? = null
            for (item in items) {
                val res = runCatching { withAutoReconnect { client -> client.deleteItem(item.path) } }
                if (res.isSuccess) {
                    ok++
                    if (rootId.isNotBlank()) {
                        withContext(Dispatchers.IO) {
                            CloudFileCacheManager.invalidatePath(appContext, rootId, item.path)
                        }
                    }
                } else {
                    fail++
                    lastErr = res.exceptionOrNull()?.message
                }
            }
            val msg = when {
                items.size == 1 && ok == 1 -> "ลบ ${items.first().name} แล้ว"
                fail == 0 -> "ลบแล้ว $ok รายการ"
                else -> "ลบสำเร็จ $ok/${items.size} รายการ (ล้มเหลว $fail: ${lastErr ?: "ผิดพลาด"})"
            }
            onToast(msg)
            invalidateDirectoryCache(targetFolder)
            loadDirectory(targetFolder, forceRefresh = true)
        }
    }

    fun renameItem(item: CloudItem, newName: String, onToast: (String) -> Unit) {
        if (!_state.value.isConnected) return
        val clean = newName.trim()
        if (clean.isBlank() || clean == item.name) return
        val targetFolder = _state.value.currentPath
        val rootId = activeRootId()
        viewModelScope.launch {
            runCatching { withAutoReconnect { client -> client.renameItem(item.path, clean) } }
                .onSuccess { renamed ->
                    if (rootId.isNotBlank()) {
                        withContext(Dispatchers.IO) {
                            CloudFileCacheManager.invalidatePath(appContext, rootId, item.path)
                        }
                    }
                    onToast("เปลี่ยนชื่อเป็น ${renamed.name} แล้ว")
                    invalidateDirectoryCache(targetFolder)
                    loadDirectory(targetFolder, forceRefresh = true)
                }
                .onFailure { e ->
                    onToast("เปลี่ยนชื่อไม่สำเร็จ: ${e.message}")
                }
        }
    }

    fun disconnect(disconnectNotice: String? = null) {
        serverEventJob?.cancel()
        serverEventJob = null
        autoReconnectLoopJob?.cancel()
        loadDirJob?.cancel()
        loadMoreJob?.cancel()
        searchJob?.cancel()
        previewJob?.cancel()
        activeApiClient?.cancelPendingThumbnails()
        dirCache.clear()
        inFlightThumbs.clear()
        savedStore.setAutoConnectServer(null)
        if (CloudFileCacheManager.isAutoClearOnDisconnectEnabled(appContext)) {
            thumbnailMemoryCache.evictAll()
            viewModelScope.launch(Dispatchers.IO) {
                CloudFileCacheManager.clearAllCaches(appContext)
                val stats = CloudFileCacheManager.getStats(appContext)
                _state.update { it.copy(cacheStats = stats) }
            }
        }
        val bridge = activeTunnelBridge
        val spec = activeConnectionSpec
        bridge?.setOnServerShutdownListener(null)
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
                totalItemCount = 0,
                hasMoreItems = false,
                isLoadingMore = false,
                searchResults = null,
                isSearchingRemote = false,
                previewItem = null,
                previewImageIndex = -1,
                previewImageTotal = 0,
                streamingItem = null,
                streamingUrl = "",
                transferProgress = null,
                browserError = null,
                connectError = disconnectNotice
            )
        }
        discoveryManager.startDiscovery()
    }

    private fun closeBridgeQuietly() {
        val bridge = activeTunnelBridge
        val spec = activeConnectionSpec
        bridge?.setOnServerShutdownListener(null)
        CloudSessionPool.unregisterUiSession(
            server = spec?.let { SavedServer(it.displayAddress, it.pin, "", "", it.cloudId) },
            bridge = bridge
        )
        runCatching { bridge?.close() }
        activeTunnelBridge = null
    }

    override fun onCleared() {
        serverEventJob?.cancel()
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
