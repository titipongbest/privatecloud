package com.pocketcloud.client

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import com.pocketcloud.shared.CloudItem
import com.pocketcloud.shared.CloudProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Full-featured Android Storage Access Framework (SAF) DocumentsProvider for PocketCloud.
 *
 * Makes every saved/connected PocketCloud server appear natively inside:
 * - Android System Files app (AOSP Files / Material Files / Solid Explorer)
 * - System File Picker (attaching or saving files from any Android app)
 *
 * Supports:
 * - Browsing folders & metadata with fast caching
 * - Streaming random-access reads via StorageManager.openProxyFileDescriptor + HTTP 206 Range (no full pre-download!)
 * - Writing / copying files into PocketCloud (staged locally and uploaded on close)
 * - Creating folders & files (createDocument)
 * - Deleting files & folders (deleteDocument)
 * - Photo & video thumbnails (openDocumentThumbnail)
 * - Auto-reconnect on unstable network without dropping Android Files
 */
class PocketCloudDocumentsProvider : DocumentsProvider() {

    companion object {
        fun authority(context: Context): String = "${context.packageName}.documents"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_MIME_TYPES
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE
        )

        private const val META_CACHE_TTL_MS = 2 * 60_000L
        private const val MAX_META_CACHE = 20_000
        private const val DIR_CACHE_TTL_MS = 8_000L
        private const val MAX_DIR_CACHE = 60
        private const val READ_AHEAD_CHUNK_BYTES = 512 * 1024
        private const val PROXY_IO_POOL_SIZE = 4

        fun encodeDocId(rootId: String, relativePath: String): String {
            val clean = relativePath.trim('/')
            return "$rootId:$clean"
        }

        fun decodeDocId(documentId: String): Pair<String, String> {
            val idx = documentId.indexOf(':')
            if (idx <= 0) return documentId to ""
            return documentId.substring(0, idx) to documentId.substring(idx + 1).trim('/')
        }

        fun parentPathOf(relativePath: String): String {
            val clean = relativePath.trim('/')
            if (!clean.contains('/')) return ""
            return clean.substringBeforeLast('/')
        }
    }

    private data class CachedDocMeta(
        val item: CloudItem,
        val allowWrite: Boolean,
        val cachedAtMs: Long
    )

    private data class CachedDirList(
        val items: List<CloudItem>,
        val allowWrite: Boolean,
        val cachedAtMs: Long
    )

    private val metaCache = ConcurrentHashMap<String, CachedDocMeta>()
    private val dirListCache = ConcurrentHashMap<String, CachedDirList>()
    private val proxyThreads = arrayOfNulls<HandlerThread>(PROXY_IO_POOL_SIZE)
    private val proxyHandlers = arrayOfNulls<Handler>(PROXY_IO_POOL_SIZE)
    private val proxyPoolNext = java.util.concurrent.atomic.AtomicInteger(0)

    override fun onCreate(): Boolean {
        ensureIoPool()
        return true
    }

    override fun shutdown() {
        metaCache.clear()
        dirListCache.clear()
        synchronized(this) {
            for (i in 0 until PROXY_IO_POOL_SIZE) {
                runCatching { proxyThreads[i]?.quitSafely() }
                proxyThreads[i] = null
                proxyHandlers[i] = null
            }
        }
        super.shutdown()
    }

    private fun appContext(): Context =
        context?.applicationContext ?: throw IllegalStateException("DocumentsProvider context unavailable")

    private fun ensureIoPool() {
        synchronized(this) {
            for (i in 0 until PROXY_IO_POOL_SIZE) {
                if (proxyHandlers[i] == null || proxyThreads[i]?.isAlive != true) {
                    val t = HandlerThread("PocketCloudSafIO-$i").apply { start() }
                    proxyThreads[i] = t
                    proxyHandlers[i] = Handler(t.looper)
                }
            }
        }
    }

    private fun ensureIoHandler(): Handler {
        val idx = (proxyPoolNext.getAndIncrement() and 0x7FFFFFFF) % PROXY_IO_POOL_SIZE
        proxyHandlers[idx]?.let { h ->
            if (proxyThreads[idx]?.isAlive == true) return h
        }
        ensureIoPool()
        return proxyHandlers[idx]!!
    }

    private fun putMeta(rootId: String, item: CloudItem, allowWrite: Boolean) {
        if (metaCache.size >= MAX_META_CACHE) {
            metaCache.clear()
        }
        val docId = encodeDocId(rootId, item.path)
        metaCache[docId] = CachedDocMeta(item, allowWrite, System.currentTimeMillis())
    }

    private fun getMeta(docId: String): CachedDocMeta? {
        val entry = metaCache[docId] ?: return null
        if (System.currentTimeMillis() - entry.cachedAtMs > META_CACHE_TTL_MS) {
            metaCache.remove(docId)
            return null
        }
        return entry
    }

    private fun getCachedDirList(parentDocId: String): CachedDirList? {
        val entry = dirListCache[parentDocId] ?: return null
        if (System.currentTimeMillis() - entry.cachedAtMs > DIR_CACHE_TTL_MS) {
            dirListCache.remove(parentDocId)
            return null
        }
        return entry
    }

    private fun putCachedDirList(parentDocId: String, items: List<CloudItem>, allowWrite: Boolean) {
        if (dirListCache.size >= MAX_DIR_CACHE) {
            dirListCache.clear()
        }
        dirListCache[parentDocId] = CachedDirList(items, allowWrite, System.currentTimeMillis())
    }

    private fun invalidateMeta(docId: String) {
        metaCache.remove(docId)
        dirListCache.remove(docId)
        val prefix = "$docId/"
        val iter = metaCache.keys.iterator()
        while (iter.hasNext()) {
            if (iter.next().startsWith(prefix)) {
                iter.remove()
            }
        }
        val dirIter = dirListCache.keys.iterator()
        while (dirIter.hasNext()) {
            if (dirIter.next().startsWith(prefix)) {
                dirIter.remove()
            }
        }
    }

    private fun notifyChildrenChanged(rootId: String, parentPath: String) {
        val parentDocId = encodeDocId(rootId, parentPath)
        dirListCache.remove(parentDocId)
        val ctx = context ?: return
        val uri = DocumentsContract.buildChildDocumentsUri(authority(ctx), parentDocId)
        runCatching { ctx.contentResolver.notifyChange(uri, null, false) }
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val ctx = appContext()
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val servers = CloudSessionPool.listAllRootServers(ctx)

        for (server in servers) {
            val rootId = CloudSessionPool.rootIdFor(server)
            val cached = CloudSessionPool.getCachedSession(rootId)
            val allowWrite = cached?.serverInfo?.allowWrite ?: true
            val title = server.deviceName.ifBlank { "PocketCloud" }
            val summary = buildString {
                if (server.rootFolderName.isNotBlank()) {
                    append(server.rootFolderName)
                } else {
                    append(server.address)
                }
                if (cached != null && cached.mode.isNotBlank()) {
                    append(" • ")
                    append(cached.mode)
                }
            }

            var flags = Root.FLAG_SUPPORTS_IS_CHILD
            if (allowWrite) {
                flags = flags or Root.FLAG_SUPPORTS_CREATE
            }

            result.newRow().apply {
                add(Root.COLUMN_ROOT_ID, rootId)
                add(Root.COLUMN_FLAGS, flags)
                add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                add(Root.COLUMN_TITLE, "PocketCloud • $title")
                add(Root.COLUMN_SUMMARY, summary)
                add(Root.COLUMN_DOCUMENT_ID, encodeDocId(rootId, ""))
                add(Root.COLUMN_MIME_TYPES, "*/*")
            }
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val ctx = appContext()
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val (rootId, relPath) = decodeDocId(documentId)

        if (relPath.isEmpty()) {
            val cachedSession = CloudSessionPool.getCachedSession(rootId)
            val server = cachedSession?.server ?: CloudSessionPool.findServerByRootId(ctx, rootId)
            val allowWrite = cachedSession?.serverInfo?.allowWrite ?: true
            val displayName = server?.rootFolderName?.ifBlank { server.deviceName }?.ifBlank { "PocketCloud" }
                ?: "PocketCloud"
            var flags = 0
            if (allowWrite) {
                flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
            }
            result.newRow().apply {
                add(Document.COLUMN_DOCUMENT_ID, encodeDocId(rootId, ""))
                add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                add(Document.COLUMN_DISPLAY_NAME, displayName)
                add(Document.COLUMN_LAST_MODIFIED, System.currentTimeMillis())
                add(Document.COLUMN_FLAGS, flags)
                add(Document.COLUMN_SIZE, 0L)
            }
            return result
        }

        var meta = getMeta(documentId)
        if (meta == null) {
            // Populate cache by listing parent folder on cloud server
            val parentPath = parentPathOf(relPath)
            runCatching {
                runBlocking(Dispatchers.IO) {
                    CloudSessionPool.executeWithAutoReconnect(ctx, rootId) { session ->
                        val list = session.client.listFiles(parentPath)
                        val writable = session.serverInfo.allowWrite
                        for (child in list.items) {
                            putMeta(rootId, child, writable)
                        }
                    }
                }
            }
            meta = getMeta(documentId)
        }

        if (meta != null) {
            appendItemRow(result, rootId, meta.item, meta.allowWrite)
            return result
        }

        throw FileNotFoundException("ไม่พบไฟล์บนคลาวด์: $relPath")
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val ctx = appContext()
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val (rootId, relPath) = decodeDocId(parentDocumentId)

        val cachedDir = getCachedDirList(parentDocumentId)
        val (items, allowWrite) = if (cachedDir != null) {
            cachedDir.items to cachedDir.allowWrite
        } else {
            val fetched = try {
                runBlocking(Dispatchers.IO) {
                    CloudSessionPool.executeWithAutoReconnect(ctx, rootId) { session ->
                        val list = session.client.listFiles(relPath)
                        list.items to session.serverInfo.allowWrite
                    }
                }
            } catch (e: Exception) {
                throw FileNotFoundException("ไม่สามารถเชื่อมต่อคลาวด์ได้: ${e.message}")
            }
            putCachedDirList(parentDocumentId, fetched.first, fetched.second)
            fetched
        }

        for (item in items) {
            putMeta(rootId, item, allowWrite)
            appendItemRow(result, rootId, item, allowWrite)
        }

        val notifyUri = DocumentsContract.buildChildDocumentsUri(authority(ctx), parentDocumentId)
        result.setNotificationUri(ctx.contentResolver, notifyUri)
        return result
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val (parentRoot, parentPath) = decodeDocId(parentDocumentId)
        val (childRoot, childPath) = decodeDocId(documentId)
        if (parentRoot != childRoot) return false
        if (parentPath.isEmpty()) return true
        return childPath == parentPath || childPath.startsWith("$parentPath/")
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val ctx = appContext()
        val (rootId, parentPath) = decodeDocId(parentDocumentId)
        val safeName = CloudProtocol.sanitizeFileName(displayName)
        val isDir = mimeType == Document.MIME_TYPE_DIR

        val (created, allowWrite) = try {
            runBlocking(Dispatchers.IO) {
                CloudSessionPool.executeWithAutoReconnect(ctx, rootId) { session ->
                    if (!session.serverInfo.allowWrite) {
                        throw SecurityException("เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว")
                    }
                    val item = if (isDir) {
                        session.client.createFolder(parentPath, safeName)
                    } else {
                        val effectiveMime = mimeType.ifBlank { CloudProtocol.guessMimeType(safeName) }
                        session.client.uploadBytes(parentPath, safeName, effectiveMime, ByteArray(0))
                    }
                    item to session.serverInfo.allowWrite
                }
            }
        } catch (e: Exception) {
            throw FileNotFoundException("สร้างไฟล์/โฟลเดอร์ไม่สำเร็จ: ${e.message}")
        }

        putMeta(rootId, created, allowWrite)
        notifyChildrenChanged(rootId, parentPath)
        return encodeDocId(rootId, created.path)
    }

    override fun deleteDocument(documentId: String) {
        val ctx = appContext()
        val (rootId, relPath) = decodeDocId(documentId)
        if (relPath.isBlank()) {
            throw FileNotFoundException("ไม่สามารถลบโฟลเดอร์หลักได้")
        }

        try {
            runBlocking(Dispatchers.IO) {
                CloudSessionPool.executeWithAutoReconnect(ctx, rootId) { session ->
                    if (!session.serverInfo.allowWrite) {
                        throw SecurityException("เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว")
                    }
                    session.client.deleteItem(relPath)
                }
            }
        } catch (e: Exception) {
            throw FileNotFoundException("ลบไม่สำเร็จ: ${e.message}")
        }

        invalidateMeta(documentId)
        CloudFileCacheManager.invalidatePath(ctx, rootId, relPath)
        notifyChildrenChanged(rootId, parentPathOf(relPath))
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val ctx = appContext()
        val (rootId, relPath) = decodeDocId(documentId)
        if (relPath.isBlank()) {
            throw FileNotFoundException("ไม่สามารถเปลี่ยนชื่อโฟลเดอร์หลักได้")
        }
        val safeName = CloudProtocol.sanitizeFileName(displayName)
        if (!CloudProtocol.isSafeSingleName(safeName)) {
            throw FileNotFoundException("ชื่อใหม่ไม่ถูกต้อง")
        }

        val (renamed, allowWrite) = try {
            runBlocking(Dispatchers.IO) {
                CloudSessionPool.executeWithAutoReconnect(ctx, rootId) { session ->
                    if (!session.serverInfo.allowWrite) {
                        throw SecurityException("เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว")
                    }
                    val updated = session.client.renameItem(relPath, safeName)
                    updated to session.serverInfo.allowWrite
                }
            }
        } catch (e: Exception) {
            throw FileNotFoundException("เปลี่ยนชื่อไม่สำเร็จ: ${e.message}")
        }

        invalidateMeta(documentId)
        CloudFileCacheManager.invalidatePath(ctx, rootId, relPath)
        putMeta(rootId, renamed, allowWrite)
        notifyChildrenChanged(rootId, parentPathOf(relPath))
        return encodeDocId(rootId, renamed.path)
    }

    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point?,
        signal: CancellationSignal?
    ): AssetFileDescriptor {
        val ctx = appContext()
        val (rootId, relPath) = decodeDocId(documentId)
        if (relPath.isBlank()) throw FileNotFoundException("Root has no thumbnail")

        val maxDim = sizeHint?.let { maxOf(it.x, it.y) }?.coerceIn(160, 512) ?: 256
        val thumbDir = File(ctx.cacheDir, "saf_thumbs").apply { mkdirs() }
        val metaLm = getMeta(documentId)?.item?.lastModified ?: 0L
        val thumbFile = File(thumbDir, "thumb_${Math.abs(documentId.hashCode())}_${metaLm}_$maxDim.jpg")
        if (thumbFile.isFile && thumbFile.length() > 0L) {
            val pfd = ParcelFileDescriptor.open(thumbFile, ParcelFileDescriptor.MODE_READ_ONLY)
            return AssetFileDescriptor(pfd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
        }

        val jpegBytes = try {
            runBlocking(Dispatchers.IO) {
                CloudSessionPool.executeWithAutoReconnect(ctx, rootId) { session ->
                    session.client.fetchThumbnailBytes(relPath, maxDim)
                }
            }
        } catch (e: Exception) {
            throw FileNotFoundException("โหลดรูปตัวอย่างไม่สำเร็จ: ${e.message}")
        } ?: throw FileNotFoundException("ไม่มีรูปตัวอย่างสำหรับไฟล์นี้")

        if (signal?.isCanceled == true) {
            throw FileNotFoundException("Cancelled")
        }

        trimDirectoryIfNeeded(thumbDir, maxFiles = 200)
        thumbFile.writeBytes(jpegBytes)
        val pfd = ParcelFileDescriptor.open(thumbFile, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(pfd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val ctx = appContext()
        val (rootId, relPath) = decodeDocId(documentId)
        if (relPath.isBlank()) {
            throw FileNotFoundException("ไม่สามารถเปิดโฟลเดอร์เป็นไฟล์ได้")
        }

        val isWriteMode = mode.contains('w', ignoreCase = true) ||
            mode.contains('a', ignoreCase = true) ||
            mode.contains('t', ignoreCase = true)

        if (!isWriteMode) {
            return openStreamingReadDescriptor(ctx, rootId, relPath, documentId)
        }

        return openStagedWriteDescriptor(ctx, rootId, relPath, documentId, mode)
    }

    private fun openStreamingReadDescriptor(
        ctx: Context,
        rootId: String,
        relPath: String,
        documentId: String
    ): ParcelFileDescriptor {
        val cachedItem = getMeta(documentId)?.item
        val cachedSize = cachedItem?.size?.takeIf { it > 0L }
        val lastModified = cachedItem?.lastModified ?: 0L
        val resolvedSize = cachedSize ?: try {
            runBlocking(Dispatchers.IO) {
                CloudSessionPool.executeWithAutoReconnect(ctx, rootId) { session ->
                    session.client.headFileSize(relPath) ?: 0L
                }
            }
        } catch (e: Exception) {
            throw FileNotFoundException("เปิดอ่านไฟล์ไม่สำเร็จ: ${e.message}")
        }

        // Fast-path 1: whole file already cached in unified CloudFileCacheManager -> direct local FD (0ms, zero network!)
        if (resolvedSize > 0L && CloudFileCacheManager.isEnabled(ctx)) {
            val cachedFile = CloudFileCacheManager.getCompleteFile(
                context = ctx,
                rootId = rootId,
                relativePath = relPath,
                fileSize = resolvedSize,
                lastModified = lastModified
            )
            if (cachedFile != null) {
                return ParcelFileDescriptor.open(cachedFile, ParcelFileDescriptor.MODE_READ_ONLY)
            }
        }

        val storageManager = ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val callback = CloudRangeProxyCallback(ctx, rootId, relPath, resolvedSize, lastModified)
        return storageManager.openProxyFileDescriptor(
            ParcelFileDescriptor.MODE_READ_ONLY,
            callback,
            ensureIoHandler()
        )
    }

    private fun openStagedWriteDescriptor(
        ctx: Context,
        rootId: String,
        relPath: String,
        documentId: String,
        mode: String
    ): ParcelFileDescriptor {
        val stagingDir = File(ctx.cacheDir, "saf_write_staging").apply { mkdirs() }
        val fileName = relPath.substringAfterLast('/')
        val parentPath = parentPathOf(relPath)
        val stagingFile = File(stagingDir, "${UUID.randomUUID()}_${CloudProtocol.sanitizeFileName(fileName)}")

        val wantsRead = mode.contains('r', ignoreCase = true)
        val wantsTruncate = mode.contains('t', ignoreCase = true)
        if (wantsRead && !wantsTruncate) {
            runCatching {
                runBlocking(Dispatchers.IO) {
                    CloudSessionPool.executeWithAutoReconnect(ctx, rootId) { session ->
                        session.client.downloadToFile(relPath, stagingFile)
                    }
                }
            }
        } else {
            stagingFile.createNewFile()
        }

        val pfdMode = ParcelFileDescriptor.parseMode(mode)
        return ParcelFileDescriptor.open(stagingFile, pfdMode, ensureIoHandler()) { closeError ->
            try {
                if (closeError == null && stagingFile.exists()) {
                    val mime = getMeta(documentId)?.item?.mimeType?.ifBlank { CloudProtocol.guessMimeType(fileName) }
                        ?: CloudProtocol.guessMimeType(fileName)
                    runCatching {
                        runBlocking(Dispatchers.IO) {
                            CloudSessionPool.executeWithAutoReconnect(ctx, rootId) { session ->
                                val uploaded = session.client.uploadFile(parentPath, fileName, mime, stagingFile)
                                CloudFileCacheManager.invalidatePath(ctx, rootId, relPath)
                                putMeta(rootId, uploaded, session.serverInfo.allowWrite)
                            }
                        }
                        notifyChildrenChanged(rootId, parentPath)
                    }
                }
            } finally {
                runCatching { stagingFile.delete() }
            }
        }
    }

    private fun appendItemRow(
        cursor: MatrixCursor,
        rootId: String,
        item: CloudItem,
        allowWrite: Boolean
    ) {
        val docId = encodeDocId(rootId, item.path)
        val mime = if (item.isDirectory) {
            Document.MIME_TYPE_DIR
        } else {
            item.mimeType.ifBlank { CloudProtocol.guessMimeType(item.name) }
        }

        var flags = 0
        if (item.isDirectory) {
            if (allowWrite) {
                flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE or
                    Document.FLAG_SUPPORTS_RENAME or
                    Document.FLAG_SUPPORTS_DELETE
            }
        } else {
            if (CloudProtocol.isImageMime(mime, item.name) || CloudProtocol.isVideoMime(mime, item.name)) {
                flags = flags or Document.FLAG_SUPPORTS_THUMBNAIL
            }
            if (allowWrite) {
                flags = flags or Document.FLAG_SUPPORTS_WRITE or
                    Document.FLAG_SUPPORTS_RENAME or
                    Document.FLAG_SUPPORTS_DELETE
            }
        }

        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, docId)
            add(Document.COLUMN_MIME_TYPE, mime)
            add(Document.COLUMN_DISPLAY_NAME, item.name)
            add(Document.COLUMN_LAST_MODIFIED, item.lastModified.takeIf { it > 0L })
            add(Document.COLUMN_FLAGS, flags)
            add(Document.COLUMN_SIZE, if (item.isDirectory) 0L else item.size)
        }
    }

    private fun trimDirectoryIfNeeded(dir: File, maxFiles: Int) {
        val files = dir.listFiles() ?: return
        if (files.size <= maxFiles) return
        files.sortedBy { it.lastModified() }
            .take(files.size - maxFiles)
            .forEach { runCatching { it.delete() } }
    }

    /**
     * Random-access streaming ProxyFileDescriptorCallback backed by:
     *  1) 512 KB in-memory active block window
     *  2) Unified CloudFileCacheManager 512 KB aligned disk block cache (shared with PocketCloud Client!)
     *  3) HTTP 206 Range requests on cache miss (persisting fetched blocks to disk up to user's configured limit)
     */
    private class CloudRangeProxyCallback(
        private val ctx: Context,
        private val rootId: String,
        private val relPath: String,
        private val fileSize: Long,
        private val lastModified: Long
    ) : ProxyFileDescriptorCallback() {

        private val keyHash: String = CloudFileCacheManager.resolveExistingKeyHash(
            context = ctx,
            rootId = rootId,
            relativePath = relPath,
            fileSize = fileSize,
            lastModified = lastModified
        )
        private var cachedBlockIndex: Long = -1L
        private var cachedData: ByteArray = ByteArray(0)

        override fun onGetSize(): Long = fileSize

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            if (size <= 0 || offset >= fileSize) return 0
            val toRead = minOf(size.toLong(), fileSize - offset).toInt()
            val blockSize = CloudFileCacheManager.BLOCK_SIZE_BYTES.toLong()
            val blockIdx = offset / blockSize
            val offsetInBlock = (offset % blockSize).toInt()

            // Fast-path 1: RAM active 512 KB block
            val blockData = if (cachedBlockIndex == blockIdx && cachedData.isNotEmpty()) {
                cachedData
            } else {
                // Fast-path 2: Unified disk block cache (hits blocks from previous BestSpace OR Client opens!)
                val diskBlock = CloudFileCacheManager.readBlock(ctx, keyHash, blockIdx)
                val resolved = if (diskBlock != null) {
                    diskBlock
                } else {
                    val blockStart = blockIdx * blockSize
                    val fetchLen = minOf(blockSize, fileSize - blockStart).toInt()
                    val fetched = try {
                        runBlocking(Dispatchers.IO) {
                            CloudSessionPool.executeWithAutoReconnect(ctx, rootId) { session ->
                                session.client.readRange(relPath, blockStart, fetchLen)
                            }
                        }
                    } catch (_: Exception) {
                        throw ErrnoException("onRead", OsConstants.EIO)
                    }
                    if (fetched.isNotEmpty()) {
                        CloudFileCacheManager.writeBlock(
                            context = ctx,
                            keyHash = keyHash,
                            rootId = rootId,
                            relativePath = relPath,
                            fileSize = fileSize,
                            blockIndex = blockIdx,
                            data = fetched
                        )
                    }
                    fetched
                }
                cachedBlockIndex = blockIdx
                cachedData = resolved
                resolved
            }

            if (offsetInBlock >= blockData.size) return 0
            val copyLen = minOf(toRead, blockData.size - offsetInBlock)
            System.arraycopy(blockData, offsetInBlock, data, 0, copyLen)
            return copyLen
        }

        override fun onRelease() {
            cachedBlockIndex = -1L
            cachedData = ByteArray(0)
        }
    }
}
