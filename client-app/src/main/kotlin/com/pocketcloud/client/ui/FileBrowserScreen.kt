package com.pocketcloud.client.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.DriveFolderUpload
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pocketcloud.client.FileSortOption
import com.pocketcloud.shared.CloudItem
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.ServerInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class TransferProgress(
    val label: String,
    val bytesDone: Long,
    val totalBytes: Long
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun FileBrowserScreen(
    serverInfo: ServerInfo,
    connectionMode: String,
    currentPath: String,
    items: List<CloudItem>,
    totalItemCount: Int = items.size,
    hasMoreItems: Boolean = false,
    isLoadingMore: Boolean = false,
    remoteSearchResults: List<CloudItem>? = null,
    isSearchingRemote: Boolean = false,
    isLoading: Boolean,
    isReconnecting: Boolean,
    connectionLostMessage: String?,
    thumbnailEpoch: Int,
    errorMessage: String?,
    transferProgress: TransferProgress?,
    sortOption: FileSortOption = FileSortOption.NAME_ASC,
    onSortOptionChange: (FileSortOption) -> Unit = {},
    onGetCachedThumbnail: (String, Long) -> Bitmap? = { _, _ -> null },
    onLoadThumbnail: suspend (String, Long) -> Bitmap?,
    onLoadMore: () -> Unit = {},
    onSearchQueryChange: (String) -> Unit = {},
    onNavigateToPath: (String) -> Unit,
    onNavigateUp: () -> Unit,
    onRefresh: () -> Unit,
    onReconnectNow: () -> Unit,
    onRetryLoadDirectory: () -> Unit,
    onItemClick: (CloudItem) -> Unit,
    onDownloadItem: (CloudItem) -> Unit,
    onDownloadItems: (List<CloudItem>) -> Unit = { list -> list.forEach(onDownloadItem) },
    onOpenWithItem: (CloudItem) -> Unit,
    onRenameItem: (CloudItem, String) -> Unit,
    onDeleteItem: (CloudItem) -> Unit,
    onDeleteItems: (List<CloudItem>) -> Unit = { list -> list.forEach(onDeleteItem) },
    onUploadClick: () -> Unit,
    onUploadFolderClick: () -> Unit = {},
    onCreateFolder: (String) -> Unit,
    onOpenCacheSettings: () -> Unit = {},
    onDisconnect: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var showSearch by remember { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }
    var showAddMenu by remember { mutableStateOf(false) }
    var showMkdirDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<CloudItem?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var confirmDeleteItems by remember { mutableStateOf<List<CloudItem>?>(null) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    val listState = rememberLazyListState()
    val dateFormatter = remember {
        DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneId.systemDefault())
    }

    LaunchedEffect(currentPath) {
        searchQuery = ""
        showSearch = false
        selectionMode = false
        selectedPaths = emptySet()
        onSearchQueryChange("")
        if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
            listState.scrollToItem(0)
        }
    }

    LaunchedEffect(sortOption) {
        if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
            listState.scrollToItem(0)
        }
    }

    LaunchedEffect(searchQuery) {
        onSearchQueryChange(searchQuery)
    }

    LaunchedEffect(items) {
        if (selectedPaths.isNotEmpty()) {
            val valid = items.map { it.path }.toSet()
            selectedPaths = selectedPaths.intersect(valid)
            if (selectedPaths.isEmpty()) selectionMode = false
        }
    }

    val filteredItems by produceState(initialValue = items, items, searchQuery, remoteSearchResults, sortOption) {
        val base = when {
            searchQuery.isBlank() -> items
            remoteSearchResults != null -> remoteSearchResults
            items.size <= 500 -> items.filter { it.name.contains(searchQuery, ignoreCase = true) }
            else -> withContext(Dispatchers.Default) {
                items.filter { it.name.contains(searchQuery, ignoreCase = true) }
            }
        }
        value = if (base.size <= 500) {
            sortOption.sortItems(base)
        } else {
            withContext(Dispatchers.Default) { sortOption.sortItems(base) }
        }
    }

    val selectedItemsList = remember(filteredItems, selectedPaths) {
        if (selectedPaths.isEmpty()) emptyList() else filteredItems.filter { it.path in selectedPaths }
    }

    BackHandler(enabled = selectionMode) {
        selectionMode = false
        selectedPaths = emptySet()
    }

    Scaffold(
        topBar = {
            val topBarInsets = TopAppBarDefaults.windowInsets.union(
                WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
            )
            if (selectionMode) {
                TopAppBar(
                    windowInsets = topBarInsets,
                    navigationIcon = {
                        IconButton(onClick = { selectionMode = false; selectedPaths = emptySet() }) {
                            Icon(Icons.Rounded.Close, contentDescription = "ยกเลิกการเลือก")
                        }
                    },
                    title = {
                        Text(
                            text = "เลือก ${selectedPaths.size} รายการ",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    },
                    actions = {
                        IconButton(
                            onClick = {
                                val allPaths = filteredItems.map { it.path }.toSet()
                                selectedPaths = if (selectedPaths.size >= allPaths.size && allPaths.isNotEmpty()) {
                                    emptySet()
                                } else {
                                    allPaths
                                }
                            }
                        ) {
                            Icon(Icons.Rounded.SelectAll, contentDescription = "เลือกทั้งหมด")
                        }
                        IconButton(
                            enabled = selectedItemsList.isNotEmpty(),
                            onClick = {
                                val targets = selectedItemsList
                                selectionMode = false
                                selectedPaths = emptySet()
                                onDownloadItems(targets)
                            }
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = "ดาวน์โหลดที่เลือก")
                        }
                        if (serverInfo.allowWrite) {
                            IconButton(
                                enabled = selectedItemsList.isNotEmpty(),
                                onClick = { confirmDeleteItems = selectedItemsList }
                            ) {
                                Icon(
                                    Icons.Rounded.Delete,
                                    contentDescription = "ลบที่เลือก",
                                    tint = if (selectedItemsList.isNotEmpty()) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                )
            } else {
                TopAppBar(
                    windowInsets = topBarInsets,
                    navigationIcon = {
                        if (currentPath.isNotBlank()) {
                            IconButton(onClick = onNavigateUp) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "ย้อนกลับ")
                            }
                        }
                    },
                    title = {
                        Column {
                            Text(
                                text = serverInfo.rootFolderName.ifBlank { serverInfo.deviceName },
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val modeLabel = if (connectionMode.isNotBlank()) " • $connectionMode" else ""
                            Text(
                                text = "${serverInfo.deviceName}$modeLabel",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    actions = {
                        Box {
                            IconButton(onClick = { showSortMenu = true }) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.Sort,
                                    contentDescription = "เรียงลำดับ",
                                    tint = if (sortOption != FileSortOption.NAME_ASC) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                            DropdownMenu(
                                expanded = showSortMenu,
                                onDismissRequest = { showSortMenu = false }
                            ) {
                                FileSortOption.entries.forEach { option ->
                                    val selected = option == sortOption
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = option.label,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                            )
                                        },
                                        trailingIcon = if (selected) {
                                            {
                                                Icon(
                                                    Icons.Rounded.Check,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        } else null,
                                        onClick = {
                                            showSortMenu = false
                                            onSortOptionChange(option)
                                        }
                                    )
                                }
                            }
                        }
                        IconButton(
                            onClick = {
                                if (showSearch) {
                                    showSearch = false
                                    searchQuery = ""
                                } else {
                                    showSearch = true
                                }
                            }
                        ) {
                            Icon(Icons.Rounded.Search, contentDescription = "ค้นหา")
                        }
                        IconButton(onClick = onRefresh) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "รีเฟรช")
                        }
                        IconButton(onClick = onOpenCacheSettings) {
                            Icon(Icons.Rounded.Storage, contentDescription = "ตั้งค่าแคชไฟล์")
                        }
                        IconButton(onClick = onDisconnect) {
                            Icon(Icons.AutoMirrored.Rounded.Logout, contentDescription = "ตัดการเชื่อมต่อ")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                )
            }
        },
        floatingActionButton = {
            if (serverInfo.allowWrite && !selectionMode) {
                Box {
                    FloatingActionButton(
                        onClick = { showAddMenu = true },
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = Color.White
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "เพิ่มไฟล์/โฟลเดอร์")
                    }
                    DropdownMenu(
                        expanded = showAddMenu,
                        onDismissRequest = { showAddMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("อัปโหลดไฟล์ (เลือกได้หลายไฟล์)") },
                            leadingIcon = { Icon(Icons.Rounded.UploadFile, contentDescription = null) },
                            onClick = {
                                showAddMenu = false
                                onUploadClick()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("อัปโหลดทั้งโฟลเดอร์") },
                            leadingIcon = { Icon(Icons.Rounded.DriveFolderUpload, contentDescription = null) },
                            onClick = {
                                showAddMenu = false
                                onUploadFolderClick()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("สร้างโฟลเดอร์ใหม่") },
                            leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, contentDescription = null) },
                            onClick = {
                                showAddMenu = false
                                newFolderName = ""
                                showMkdirDialog = true
                            }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            BreadcrumbBar(
                rootName = serverInfo.rootFolderName.ifBlank { "หน้าหลัก" },
                currentPath = currentPath,
                loadedCount = items.size,
                totalCount = maxOf(totalItemCount, items.size),
                onSelectPath = onNavigateToPath
            )

            if ((isLoading && items.isNotEmpty()) || isSearchingRemote) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.5.dp)
                )
            }

            if (showSearch) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("ค้นหาชื่อไฟล์ในโฟลเดอร์นี้...") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }

            if (transferProgress != null) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = transferProgress.label,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(Modifier.height(6.dp))
                        if (transferProgress.totalBytes > 0) {
                            val progress = (transferProgress.bytesDone.toFloat() / transferProgress.totalBytes.toFloat())
                                .coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "${CloudProtocol.formatFileSize(transferProgress.bytesDone)} / ${CloudProtocol.formatFileSize(transferProgress.totalBytes)}",
                                style = MaterialTheme.typography.labelSmall
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = CloudProtocol.formatFileSize(transferProgress.bytesDone),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }

            if (isReconnecting || !connectionLostMessage.isNullOrBlank()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        if (isReconnecting) {
                            CircularProgressIndicator(
                                strokeWidth = 2.5.dp,
                                color = Color(0xFFB45309),
                                modifier = Modifier.size(18.dp)
                            )
                        } else {
                            Icon(
                                Icons.Rounded.WifiOff,
                                contentDescription = null,
                                tint = Color(0xFFB45309),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = connectionLostMessage ?: "กำลังเชื่อมต่อใหม่อัตโนมัติ...",
                            color = Color(0xFF78350F),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        if (!isReconnecting) {
                            TextButton(onClick = onReconnectNow) {
                                Text("เชื่อมต่อใหม่", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = errorMessage,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onRetryLoadDirectory) {
                            Text("ลองใหม่", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            Box(modifier = Modifier.fillMaxSize()) {
                when {
                    isLoading && items.isEmpty() -> {
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    }

                    filteredItems.isEmpty() -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                Icons.Rounded.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                                modifier = Modifier.size(64.dp)
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = if (searchQuery.isBlank()) "โฟลเดอร์นี้ยังว่างอยู่" else "ไม่พบไฟล์ที่ค้นหา",
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    else -> {
                        LaunchedEffect(listState, filteredItems.size, hasMoreItems, isLoadingMore, searchQuery) {
                            if (!hasMoreItems || isLoadingMore || searchQuery.isNotBlank()) return@LaunchedEffect
                            snapshotFlow {
                                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                                lastVisible >= (filteredItems.size - 35).coerceAtLeast(0)
                            }.first { it }
                            onLoadMore()
                        }
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            items(
                                items = filteredItems,
                                key = { it.path },
                                contentType = { if (it.isDirectory) 0 else 1 }
                            ) { item ->
                                val isSelected = item.path in selectedPaths
                                val supportsThumbnail = remember(item.isDirectory, item.mimeType, item.name) {
                                    !item.isDirectory && (
                                        CloudProtocol.isImageMime(item.mimeType, item.name) ||
                                            CloudProtocol.isVideoMime(item.mimeType, item.name)
                                        )
                                }
                                val thumbnail by produceState<Bitmap?>(
                                    initialValue = if (supportsThumbnail) onGetCachedThumbnail(item.path, item.lastModified) else null,
                                    key1 = item.path,
                                    key2 = item.lastModified,
                                    key3 = thumbnailEpoch
                                ) {
                                    if (!supportsThumbnail || value != null) return@produceState
                                    // เลื่อนเร็ว ๆ ผ่านไฟล์นับพันรายการ: รอให้หยุดเลื่อนก่อนค่อยยิงเครือข่ายโหลดรูปย่อ
                                    if (listState.isScrollInProgress) {
                                        snapshotFlow { listState.isScrollInProgress }.first { !it }
                                        delay(80L)
                                    }
                                    var loaded: Bitmap? = null
                                    for (attempt in 0 until 2) {
                                        loaded = onLoadThumbnail(item.path, item.lastModified)
                                        if (loaded != null) break
                                        if (attempt == 0) delay(500L)
                                    }
                                    if (loaded != null) {
                                        value = loaded
                                    }
                                }
                                val formattedDate = remember(item.lastModified) {
                                    if (item.lastModified > 0L) {
                                        dateFormatter.format(Instant.ofEpochMilli(item.lastModified))
                                    } else ""
                                }

                                CloudFileRow(
                                    item = item,
                                    thumbnail = thumbnail,
                                    formattedDate = formattedDate,
                                    allowWrite = serverInfo.allowWrite,
                                    selectionMode = selectionMode,
                                    isSelected = isSelected,
                                    onClick = {
                                        if (selectionMode) {
                                            selectedPaths = if (isSelected) selectedPaths - item.path else selectedPaths + item.path
                                            if (selectedPaths.isEmpty()) selectionMode = false
                                        } else {
                                            onItemClick(item)
                                        }
                                    },
                                    onLongClick = {
                                        selectionMode = true
                                        selectedPaths = selectedPaths + item.path
                                    },
                                    onDownload = { onDownloadItem(item) },
                                    onOpenWith = { onOpenWithItem(item) },
                                    onRename = {
                                        renameTarget = item
                                        renameInput = item.name
                                    },
                                    onDelete = { confirmDeleteItems = listOf(item) }
                                )
                            }
                            if (isLoadingMore && searchQuery.isBlank()) {
                                item(key = "__loading_more__", contentType = 2) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 14.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            text = "กำลังโหลดรายการเพิ่มเติม...",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            item(key = "__bottom_spacer__", contentType = 2) { Spacer(Modifier.height(84.dp)) }
                        }
                    }
                }
            }
        }
    }

    if (showMkdirDialog) {
        AlertDialog(
            onDismissRequest = { showMkdirDialog = false },
            title = { Text("สร้างโฟลเดอร์ใหม่") },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text("ชื่อโฟลเดอร์") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = newFolderName.trim()
                        if (trimmed.isNotBlank()) {
                            showMkdirDialog = false
                            onCreateFolder(trimmed)
                        }
                    }
                ) {
                    Text("สร้าง")
                }
            },
            dismissButton = {
                TextButton(onClick = { showMkdirDialog = false }) {
                    Text("ยกเลิก")
                }
            }
        )
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("เปลี่ยนชื่อ") },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = { Text("ชื่อใหม่") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = renameInput.trim()
                        if (trimmed.isNotBlank() && trimmed != target.name) {
                            renameTarget = null
                            onRenameItem(target, trimmed)
                        } else {
                            renameTarget = null
                        }
                    }
                ) {
                    Text("บันทึก")
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("ยกเลิก")
                }
            }
        )
    }

    confirmDeleteItems?.let { targets ->
        val prompt = if (targets.size == 1) {
            "ต้องการลบ \"${targets.first().name}\" ออกจากเครื่อง Server ใช่หรือไม่?"
        } else {
            "ต้องการลบ ${targets.size} รายการที่เลือกออกจากเครื่อง Server ใช่หรือไม่?"
        }
        AlertDialog(
            onDismissRequest = { confirmDeleteItems = null },
            title = { Text("ยืนยันการลบ") },
            text = { Text(prompt) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteItems = null
                        selectionMode = false
                        selectedPaths = emptySet()
                        if (targets.size == 1) onDeleteItem(targets.first()) else onDeleteItems(targets)
                    }
                ) {
                    Text("ลบ", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteItems = null }) {
                    Text("ยกเลิก")
                }
            }
        )
    }
}

@Composable
private fun BreadcrumbBar(
    rootName: String,
    currentPath: String,
    loadedCount: Int,
    totalCount: Int,
    onSelectPath: (String) -> Unit
) {
    val segments = remember(currentPath) {
        if (currentPath.isBlank()) emptyList() else currentPath.split('/').filter { it.isNotBlank() }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f))
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
        ) {
            Text(
                text = rootName,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                modifier = Modifier.clickable { onSelectPath("") }
            )
            segments.forEachIndexed { index, seg ->
                Text("  ›  ", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                val targetPath = segments.take(index + 1).joinToString("/")
                val isLast = index == segments.lastIndex
                Text(
                    text = seg,
                    color = if (isLast) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary,
                    fontWeight = if (isLast) FontWeight.Bold else FontWeight.Medium,
                    fontSize = 13.sp,
                    modifier = Modifier.clickable { onSelectPath(targetPath) }
                )
            }
        }
        if (totalCount > 0) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (loadedCount in 1 until totalCount) "$loadedCount/$totalCount รายการ" else "$totalCount รายการ",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                maxLines = 1
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CloudFileRow(
    item: CloudItem,
    thumbnail: Bitmap?,
    formattedDate: String,
    allowWrite: Boolean,
    selectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDownload: () -> Unit,
    onOpenWith: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val isVideo = remember(item.isDirectory, item.mimeType, item.name) {
        !item.isDirectory && CloudProtocol.isVideoMime(item.mimeType, item.name)
    }
    val isStreamable = remember(item.isDirectory, item.mimeType, item.name) {
        !item.isDirectory && CloudProtocol.isMediaStreamable(item.mimeType, item.name)
    }
    val subtitle = remember(item.isDirectory, item.size, formattedDate) {
        if (item.isDirectory) {
            if (formattedDate.isNotBlank()) "โฟลเดอร์ • $formattedDate" else "โฟลเดอร์"
        } else {
            val sizeStr = CloudProtocol.formatFileSize(item.size)
            if (formattedDate.isNotBlank()) "$sizeStr • $formattedDate" else sizeStr
        }
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                else MaterialTheme.colorScheme.surface
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        if (selectionMode) {
            Icon(
                imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = if (isSelected) "เลือกแล้ว" else "ยังไม่เลือก",
                tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
            Spacer(Modifier.width(10.dp))
        }

        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    if (item.isDirectory) Color(0xFFFEF3C7) else MaterialTheme.colorScheme.surfaceVariant
                ),
            contentAlignment = Alignment.Center
        ) {
            if (thumbnail != null) {
                Image(
                    bitmap = thumbnail.asImageBitmap(),
                    contentDescription = item.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                if (isVideo) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(Color(0xB3000000)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            } else {
                val (icon, tint) = iconForItem(item)
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(26.dp))
            }
        }

        Spacer(Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }

        if (!selectionMode) {
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "ตัวเลือก")
                }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    if (!item.isDirectory && isStreamable) {
                        DropdownMenuItem(
                            text = { Text("เล่นสตรีมทันที") },
                            leadingIcon = { Icon(Icons.Rounded.PlayCircle, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onClick()
                            }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(if (item.isDirectory) "ดาวน์โหลดทั้งโฟลเดอร์" else "ดาวน์โหลดลงเครื่อง") },
                        leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onDownload()
                        }
                    )
                    if (!item.isDirectory) {
                        DropdownMenuItem(
                            text = { Text("เปิดด้วยแอปอื่น") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onOpenWith()
                            }
                        )
                    }
                    if (allowWrite) {
                        DropdownMenuItem(
                            text = { Text("เปลี่ยนชื่อ") },
                            leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onRename()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("ลบ", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.Delete,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            }
                        )
                    }
                }
            }
        }
    }
}

private fun iconForItem(item: CloudItem): Pair<ImageVector, Color> {
    if (item.isDirectory) return Icons.Rounded.Folder to Color(0xFFD97706)
    val mime = item.mimeType.lowercase()
    return when {
        mime.startsWith("image/") -> Icons.Rounded.Image to Color(0xFF059669)
        mime.startsWith("video/") -> Icons.Rounded.VideoFile to Color(0xFFDC2626)
        mime.startsWith("audio/") -> Icons.Rounded.AudioFile to Color(0xFF7C3AED)
        mime == "application/pdf" -> Icons.Rounded.PictureAsPdf to Color(0xFFE11D48)
        mime.startsWith("text/") || mime == "application/json" -> Icons.Rounded.Description to Color(0xFF2563EB)
        mime.contains("zip") || mime.contains("rar") || mime.contains("7z") -> Icons.Rounded.FolderZip to Color(0xFF475569)
        else -> Icons.AutoMirrored.Rounded.InsertDriveFile to Color(0xFF64748B)
    }
}
