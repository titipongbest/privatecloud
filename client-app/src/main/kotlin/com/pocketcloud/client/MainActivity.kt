package com.pocketcloud.client

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.pocketcloud.client.ui.CacheSettingsDialog
import com.pocketcloud.client.ui.ConnectScreen
import com.pocketcloud.client.ui.FileBrowserScreen
import com.pocketcloud.client.ui.FilePreviewDialog
import com.pocketcloud.client.ui.MediaPlayerDialog
import com.pocketcloud.client.ui.PocketCloudClientTheme
import com.pocketcloud.client.ui.QrScannerDialog
import com.pocketcloud.shared.CloudItem
import com.pocketcloud.shared.CloudProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    private val viewModel: ClientViewModel by viewModels()
    private var showQrDialogState by mutableStateOf(false)
    private var showCacheDialogState by mutableStateOf(false)
    private var pendingLegacyDownloadItems: List<CloudItem>? = null

    private val uploadPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.uploadPickedUris(uris) { msg ->
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private val uploadFolderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.uploadPickedFolderTree(treeUri) { msg ->
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private val qrGalleryPickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                val decoded = withContext(Dispatchers.IO) {
                    QrCodeDecoder.decodeUri(applicationContext, uri)
                }
                if (!decoded.isNullOrBlank()) {
                    showQrDialogState = false
                    Toast.makeText(applicationContext, "อ่าน QR Code สำเร็จ", Toast.LENGTH_SHORT).show()
                    viewModel.handleIncomingLink(decoded)
                } else {
                    Toast.makeText(applicationContext, "ไม่พบ QR Code ในรูปที่เลือก", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showQrDialogState = true
        } else {
            Toast.makeText(
                applicationContext,
                "ไม่ได้รับสิทธิ์กล้อง — สามารถเลือกรูปภาพ QR จากอัลบั้มแทนได้",
                Toast.LENGTH_LONG
            ).show()
            qrGalleryPickerLauncher.launch("image/*")
        }
    }

    private val legacyWriteStorageLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingLegacyDownloadItems
        pendingLegacyDownloadItems = null
        if (granted && !pending.isNullOrEmpty()) {
            viewModel.downloadItemsToPublic(pending) { msg ->
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            }
        } else if (!granted) {
            Toast.makeText(applicationContext, "ไม่ได้รับสิทธิ์บันทึกไฟล์ลงโฟลเดอร์ Downloads", Toast.LENGTH_LONG).show()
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

        val deepLink = intent?.data?.toString()
        if (!deepLink.isNullOrBlank()) {
            viewModel.handleIncomingLink(deepLink, isInitialIntent = true)
        } else {
            viewModel.tryAutoConnectIfRemembered()
        }

        setContent {
            PocketCloudClientTheme {
                val state by viewModel.state.collectAsStateWithLifecycle()
                val previewItem = state.previewItem
                val isDarkFullScreenOverlay = state.streamingItem != null ||
                    (previewItem != null && CloudProtocol.isImageMime(previewItem.mimeType, previewItem.name))
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !isDarkFullScreenOverlay
                        isAppearanceLightNavigationBars = !isDarkFullScreenOverlay
                    }
                }
                val discoveredServers by viewModel.discoveryManager.servers.collectAsStateWithLifecycle()
                val isScanning by viewModel.discoveryManager.isScanning.collectAsStateWithLifecycle()
                val localIp by viewModel.discoveryManager.localIp.collectAsStateWithLifecycle()
                val scanStatus by viewModel.discoveryManager.scanStatus.collectAsStateWithLifecycle()
                var requestedAutoScan by rememberSaveable { mutableStateOf(false) }

                LaunchedEffect(Unit) {
                    if (!requestedAutoScan && !state.isConnected && !state.isConnecting) {
                        requestedAutoScan = true
                        viewModel.rescanNetwork()
                    }
                }

                if (!state.isConnected || state.serverInfo == null) {
                    ConnectScreen(
                        addressInput = state.addressInput,
                        pinInput = state.pinInput,
                        isConnecting = state.isConnecting,
                        errorMessage = state.connectError,
                        discoveredServers = discoveredServers,
                        isScanning = isScanning,
                        localIp = localIp,
                        scanStatus = scanStatus,
                        savedServers = state.savedServers,
                        onAddressChange = { viewModel.updateAddressInput(it) },
                        onPinChange = { viewModel.updatePinInput(it) },
                        onConnect = { viewModel.connect() },
                        onScanQrClick = { openQrScannerWithPermission() },
                        onPasteLink = { pasted -> viewModel.handleIncomingLink(pasted) },
                        onSelectDiscovered = { server ->
                            viewModel.updateAddressInput(server.address)
                            if (state.pinInput.isNotBlank()) {
                                viewModel.connect(
                                    rawInput = server.address,
                                    rawPin = state.pinInput,
                                    explicitCloudId = server.cloudId,
                                    hintUrl = server.address.takeIf {
                                        it.startsWith("https://", ignoreCase = true) ||
                                            it.startsWith("http://", ignoreCase = true)
                                    }.orEmpty(),
                                    explicitTlsCertSha256 = server.tlsCertSha256
                                )
                            }
                        },
                        onSelectSaved = { saved ->
                            viewModel.updateAddressInput(saved.address)
                            viewModel.updatePinInput(saved.pin)
                            viewModel.connect(
                                rawInput = saved.address,
                                rawPin = saved.pin,
                                explicitCloudId = saved.cloudId,
                                hintUrl = saved.address.takeIf { it.startsWith("http", ignoreCase = true) }.orEmpty(),
                                explicitTlsCertSha256 = saved.tlsCertSha256
                            )
                        },
                        onRescan = { viewModel.rescanNetwork() },
                        onRemoveSaved = { addr -> viewModel.removeSavedServer(addr) },
                        onOpenCacheSettings = {
                            viewModel.refreshCacheStats()
                            showCacheDialogState = true
                        }
                    )

                    if (showQrDialogState) {
                        QrScannerDialog(
                            onDecoded = { raw ->
                                showQrDialogState = false
                                Toast.makeText(applicationContext, "สแกน QR สำเร็จ กำลังเชื่อมต่อ...", Toast.LENGTH_SHORT).show()
                                viewModel.handleIncomingLink(raw)
                            },
                            onPickFromGallery = {
                                qrGalleryPickerLauncher.launch("image/*")
                            },
                            onDismiss = { showQrDialogState = false }
                        )
                    }
                } else {
                    val activeInfo = state.serverInfo!!
                    BackHandler(
                        enabled = state.currentPath.isNotBlank() &&
                            state.previewItem == null &&
                            state.streamingItem == null
                    ) {
                        viewModel.navigateUp()
                    }

                    Box(modifier = Modifier.fillMaxSize()) {
                        FileBrowserScreen(
                            serverInfo = activeInfo,
                            connectionMode = state.connectionMode,
                            currentPath = state.currentPath,
                            items = state.items,
                            totalItemCount = state.totalItemCount,
                            hasMoreItems = state.hasMoreItems,
                            isLoadingMore = state.isLoadingMore,
                            remoteSearchResults = state.searchResults,
                            isSearchingRemote = state.isSearchingRemote,
                            isLoading = state.isLoadingFiles,
                            isReconnecting = state.isReconnecting,
                            connectionLostMessage = state.connectionLostMessage,
                            thumbnailEpoch = state.thumbnailEpoch,
                            errorMessage = state.browserError,
                            transferProgress = state.transferProgress,
                            sortOption = state.sortOption,
                            onSortOptionChange = { viewModel.setSortOption(it) },
                            onGetCachedThumbnail = { path, lastModified -> viewModel.getCachedThumbnail(path, lastModified) },
                            onLoadThumbnail = { path, lastModified -> viewModel.fetchThumbnail(path, lastModified) },
                            onLoadMore = { viewModel.loadMoreItems() },
                            onSearchQueryChange = { q -> viewModel.searchCurrentDirectory(q) },
                            onNavigateToPath = { path -> viewModel.loadDirectory(path) },
                            onNavigateUp = { viewModel.navigateUp() },
                            onRefresh = { viewModel.refreshCurrentDirectory() },
                            onReconnectNow = { viewModel.manualReconnect() },
                            onRetryLoadDirectory = { viewModel.refreshCurrentDirectory() },
                            onItemClick = { item ->
                                if (item.isDirectory) {
                                    viewModel.loadDirectory(item.path)
                                } else if (CloudProtocol.isMediaStreamable(item.mimeType, item.name)) {
                                    viewModel.openMediaStream(item)
                                } else if (CloudProtocol.isImageMime(item.mimeType, item.name) ||
                                    CloudProtocol.isTextPreviewable(item.mimeType, item.name)
                                ) {
                                    viewModel.openPreview(item)
                                } else {
                                    openItemWithExternalApp(item)
                                }
                            },
                            onDownloadItem = { item -> startDownloadItemsWithPermissionCheck(listOf(item)) },
                            onDownloadItems = { list -> startDownloadItemsWithPermissionCheck(list) },
                            onOpenWithItem = { item -> openItemWithExternalApp(item) },
                            onRenameItem = { item, newName ->
                                viewModel.renameItem(item, newName) { msg ->
                                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                            onDeleteItem = { item ->
                                viewModel.deleteItem(item) { msg ->
                                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                            onDeleteItems = { list ->
                                viewModel.deleteItems(list) { msg ->
                                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                            onUploadClick = { uploadPickerLauncher.launch(arrayOf("*/*")) },
                            onUploadFolderClick = { uploadFolderPickerLauncher.launch(null) },
                            onCreateFolder = { folderName ->
                                viewModel.createFolder(folderName) { msg ->
                                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                            onOpenCacheSettings = {
                                viewModel.refreshCacheStats()
                                showCacheDialogState = true
                            },
                            onDisconnect = { viewModel.disconnect() }
                        )

                        state.previewItem?.let { currentPreview ->
                            FilePreviewDialog(
                                item = currentPreview,
                                content = state.previewContent,
                                isReconnecting = state.isReconnecting,
                                imageIndex = state.previewImageIndex,
                                imageTotal = state.previewImageTotal,
                                onPreviousImage = { viewModel.openAdjacentImage(-1) },
                                onNextImage = { viewModel.openAdjacentImage(1) },
                                onRetry = { viewModel.retryPreview() },
                                onDismiss = { viewModel.closePreview() },
                                onDownload = {
                                    viewModel.closePreview()
                                    startDownloadItemsWithPermissionCheck(listOf(currentPreview))
                                },
                                onOpenWith = {
                                    viewModel.closePreview()
                                    openItemWithExternalApp(currentPreview)
                                }
                            )
                        }

                        val activeStreamItem = state.streamingItem
                        val streamHttpClient = viewModel.getStreamHttpClient()
                        if (activeStreamItem != null && streamHttpClient != null) {
                            MediaPlayerDialog(
                                item = activeStreamItem,
                                streamUrl = state.streamingUrl,
                                okHttpClient = streamHttpClient,
                                authHeaders = viewModel.getStreamAuthHeaders(),
                                cacheRootId = viewModel.activeRootId(),
                                retryNonce = state.streamRetryNonce,
                                isReconnecting = state.isReconnecting,
                                onRetry = { viewModel.retryMediaStream() },
                                onDismiss = { viewModel.closeMediaStream() },
                                onDownload = {
                                    viewModel.closeMediaStream()
                                    startDownloadItemsWithPermissionCheck(listOf(activeStreamItem))
                                },
                                onOpenWith = {
                                    viewModel.closeMediaStream()
                                    openItemWithExternalApp(activeStreamItem)
                                }
                            )
                        }
                    }
                }

                if (showCacheDialogState) {
                    CacheSettingsDialog(
                        stats = state.cacheStats,
                        onApplyMaxCacheMb = { mb ->
                            viewModel.setMaxFileCacheMb(mb) { msg ->
                                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onToggleAutoClearOnDisconnect = { enabled ->
                            viewModel.setAutoClearOnDisconnect(enabled) { msg ->
                                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onClearFileCache = {
                            viewModel.clearFileCache { msg ->
                                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onClearAllCaches = {
                            viewModel.clearAllCaches { msg ->
                                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onDismiss = { showCacheDialogState = false }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.toString()?.let { deepLink ->
            viewModel.handleIncomingLink(deepLink, isInitialIntent = false)
        }
    }

    private fun openQrScannerWithPermission() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            showQrDialogState = true
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startDownloadItemsWithPermissionCheck(items: List<CloudItem>) {
        if (items.isEmpty()) return
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingLegacyDownloadItems = items
                legacyWriteStorageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        viewModel.downloadItemsToPublic(items) { msg ->
            Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun openItemWithExternalApp(item: CloudItem) {
        viewModel.downloadItemForOpenWith(
            item = item,
            onReady = { cachedFile: File, target: CloudItem ->
                val uri = FileProvider.getUriForFile(
                    applicationContext,
                    "${applicationContext.packageName}.fileprovider",
                    cachedFile
                )
                val mime = target.mimeType.ifBlank { CloudProtocol.guessMimeType(target.name) }
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    clipData = ClipData.newRawUri("", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching {
                    startActivity(Intent.createChooser(viewIntent, "เปิดไฟล์ด้วย"))
                }.onFailure {
                    Toast.makeText(applicationContext, "ไม่พบแอปที่รองรับไฟล์ชนิดนี้", Toast.LENGTH_SHORT).show()
                }
            },
            onError = { msg ->
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            }
        )
    }
}
