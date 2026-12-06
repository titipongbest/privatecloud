package com.pocketcloud.server

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.pocketcloud.shared.CloudItem
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.CloudStorage
import com.pocketcloud.shared.OpenFileResult
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

class SafCloudStorage(
    private val context: Context,
    private val rootTreeUri: Uri
) : CloudStorage {

    private data class CachedDoc(
        val doc: ResolvedDoc,
        val cachedAtMs: Long
    )

    // O(1) cache mapping normalized relativePath -> ResolvedDoc so 2,000+ file SD-card folders
    // don't re-scan every SAF cursor row on every thumbnail / preview request.
    private val pathCache = ConcurrentHashMap<String, CachedDoc>()
    private val cacheTtlMs = 5 * 60_000L
    private val maxCacheEntries = 25_000

    private fun getCachedDoc(relativePath: String): ResolvedDoc? {
        val entry = pathCache[relativePath] ?: return null
        if (System.currentTimeMillis() - entry.cachedAtMs > cacheTtlMs) {
            pathCache.remove(relativePath)
            return null
        }
        return entry.doc
    }

    private fun putCachedDoc(relativePath: String, doc: ResolvedDoc) {
        if (pathCache.size >= maxCacheEntries) {
            pathCache.clear()
        }
        pathCache[relativePath] = CachedDoc(doc, System.currentTimeMillis())
    }

    private fun invalidatePath(relativePath: String) {
        pathCache.remove(relativePath)
        val prefix = if (relativePath.isBlank()) "" else "$relativePath/"
        if (prefix.isNotEmpty()) {
            val iter = pathCache.keys.iterator()
            while (iter.hasNext()) {
                if (iter.next().startsWith(prefix)) {
                    iter.remove()
                }
            }
        }
    }

    private fun rootDoc(): DocumentFile? =
        runCatching { DocumentFile.fromTreeUri(context, rootTreeUri) }.getOrNull()

    override fun getRootName(): String {
        return rootDoc()?.name?.takeIf { it.isNotBlank() } ?: "Shared Folder"
    }

    /**
     * Resolves a relative path using O(1) pathCache first, falling back to single-cursor
     * DocumentsContract queries per segment instead of slow DocumentFile.findFile() N+1 IPC loops.
     */
    private fun resolveDocumentUri(relativePath: String, bypassCache: Boolean = false): ResolvedDoc? {
        if (!bypassCache) {
            getCachedDoc(relativePath)?.let { return it }
        }
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(rootTreeUri) }.getOrNull()
            ?: return resolveFallback(relativePath)
        var currentDocId = rootDocId
        var currentName = getRootName()
        var currentMime = DocumentsContract.Document.MIME_TYPE_DIR
        var currentSize = 0L
        var currentModified = 0L

        if (relativePath.isBlank()) {
            val uri = DocumentsContract.buildDocumentUriUsingTree(rootTreeUri, currentDocId)
            val resolved = ResolvedDoc(uri, currentDocId, currentName, true, 0L, 0L, currentMime)
            putCachedDoc("", resolved)
            return resolved
        }

        val segments = relativePath.split('/').filter { it.isNotBlank() }
        var startIdx = 0
        // Fast-path: check if parent folder is already cached so we skip scanning parent segments!
        if (!bypassCache && segments.size > 1) {
            for (i in segments.size - 1 downTo 1) {
                val ancestorPath = segments.take(i).joinToString("/")
                val cachedAncestor = getCachedDoc(ancestorPath)
                if (cachedAncestor != null && cachedAncestor.isDirectory && cachedAncestor.documentId.isNotBlank()) {
                    currentDocId = cachedAncestor.documentId
                    currentName = cachedAncestor.name
                    currentMime = cachedAncestor.mimeType
                    startIdx = i
                    break
                }
            }
        }

        for (segIdx in startIdx until segments.size) {
            val segment = segments[segIdx]
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(rootTreeUri, currentDocId)
            var matched = false
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            val queried = runCatching {
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    while (cursor.moveToNext()) {
                        val name = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else continue
                        if (name == segment) {
                            currentDocId = cursor.getString(idIdx)
                            currentName = name
                            currentMime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx) else ""
                            currentSize = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                            currentModified = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                            matched = true
                            break
                        }
                    }
                    true
                } ?: false
            }.getOrDefault(false)

            if (!queried) {
                return resolveFallback(relativePath)
            }
            if (!matched) {
                return null
            }
        }

        val docUri = DocumentsContract.buildDocumentUriUsingTree(rootTreeUri, currentDocId)
        val isDir = currentMime == DocumentsContract.Document.MIME_TYPE_DIR
        val effectiveMime = when {
            isDir -> "inode/directory"
            currentMime.isNotBlank() -> currentMime
            else -> CloudProtocol.guessMimeType(currentName)
        }
        val resolved = ResolvedDoc(
            uri = docUri,
            documentId = currentDocId,
            name = currentName,
            isDirectory = isDir,
            size = if (isDir) 0L else currentSize,
            lastModified = currentModified,
            mimeType = effectiveMime
        )
        putCachedDoc(relativePath, resolved)
        return resolved
    }

    private fun resolveFallback(relativePath: String): ResolvedDoc? {
        var current = rootDoc() ?: return null
        if (relativePath.isNotBlank()) {
            for (segment in relativePath.split('/').filter { it.isNotBlank() }) {
                current = current.findFile(segment) ?: return null
            }
        }
        val name = current.name ?: "unknown"
        val isDir = current.isDirectory
        val mime = if (isDir) {
            "inode/directory"
        } else {
            current.type?.takeIf { it.isNotBlank() } ?: CloudProtocol.guessMimeType(name)
        }
        val resolved = ResolvedDoc(
            uri = current.uri,
            documentId = runCatching { DocumentsContract.getDocumentId(current.uri) }.getOrDefault(""),
            name = name,
            isDirectory = isDir,
            size = if (isDir) 0L else current.length(),
            lastModified = current.lastModified(),
            mimeType = mime
        )
        putCachedDoc(relativePath, resolved)
        return resolved
    }

    private data class ResolvedDoc(
        val uri: Uri,
        val documentId: String,
        val name: String,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long,
        val mimeType: String
    ) {
        fun toCloudItem(fullPath: String): CloudItem = CloudItem(
            name = name,
            path = fullPath,
            isDirectory = isDirectory,
            size = size,
            lastModified = lastModified,
            mimeType = mimeType
        )
    }

    override fun listFiles(relativePath: String): List<CloudItem>? {
        val target = resolveDocumentUri(relativePath) ?: return null
        if (!target.isDirectory) return null

        if (target.documentId.isNotBlank()) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(rootTreeUri, target.documentId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            val fastList = runCatching {
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val count = cursor.count.coerceAtLeast(0)
                    val items = ArrayList<CloudItem>(count.coerceAtLeast(16))
                    val nowMs = System.currentTimeMillis()
                    if (pathCache.size + count >= maxCacheEntries) {
                        pathCache.clear()
                    }
                    val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    val prefix = if (relativePath.isBlank()) "" else "$relativePath/"
                    while (cursor.moveToNext()) {
                        val name = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else continue
                        if (name.isBlank() || name.startsWith(".pocketcloud_tmp_")) continue
                        val childDocId = if (idIdx >= 0 && !cursor.isNull(idIdx)) cursor.getString(idIdx) else ""
                        val rawMime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx) else ""
                        val isDir = rawMime == DocumentsContract.Document.MIME_TYPE_DIR
                        val size = if (!isDir && sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                        val mod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                        val itemPath = if (prefix.isEmpty()) name else "$prefix$name"
                        val mime = when {
                            isDir -> "inode/directory"
                            rawMime.isNotBlank() -> rawMime
                            else -> CloudProtocol.guessMimeType(name)
                        }
                        if (childDocId.isNotBlank()) {
                            val childUri = DocumentsContract.buildDocumentUriUsingTree(rootTreeUri, childDocId)
                            pathCache[itemPath] = CachedDoc(
                                ResolvedDoc(childUri, childDocId, name, isDir, size, mod, mime),
                                nowMs
                            )
                        }
                        items.add(
                            CloudItem(
                                name = name,
                                path = itemPath,
                                isDirectory = isDir,
                                size = size,
                                lastModified = mod,
                                mimeType = mime
                            )
                        )
                    }
                    items
                }
            }.getOrNull()

            if (fastList != null) return fastList
        }

        // Fallback to DocumentFile if provider doesn't support tree child query
        var doc = rootDoc() ?: return null
        if (relativePath.isNotBlank()) {
            for (seg in relativePath.split('/').filter { it.isNotBlank() }) {
                doc = doc.findFile(seg) ?: return null
            }
        }
        if (!doc.isDirectory) return null
        return doc.listFiles()
            .filter { !it.name.isNullOrBlank() && !it.name!!.startsWith(".pocketcloud_tmp_") }
            .map { child ->
                val name = child.name ?: "unknown"
                val itemPath = if (relativePath.isBlank()) name else "$relativePath/$name"
                val isDir = child.isDirectory
                CloudItem(
                    name = name,
                    path = itemPath,
                    isDirectory = isDir,
                    size = if (isDir) 0L else child.length(),
                    lastModified = child.lastModified(),
                    mimeType = if (isDir) "inode/directory" else (child.type ?: CloudProtocol.guessMimeType(name))
                )
            }
    }

    override fun getItem(relativePath: String): CloudItem? {
        val resolved = resolveDocumentUri(relativePath) ?: return null
        return resolved.toCloudItem(relativePath)
    }

    override fun openInputStream(relativePath: String): OpenFileResult? {
        var target = resolveDocumentUri(relativePath) ?: return null
        if (target.isDirectory) return null
        var input = runCatching { context.contentResolver.openInputStream(target.uri) }.getOrNull()
        if (input == null) {
            // Cache entry might be stale if file was recreated on disk — retry fresh SAF lookup once
            invalidatePath(relativePath)
            target = resolveDocumentUri(relativePath, bypassCache = true) ?: return null
            if (target.isDirectory) return null
            input = runCatching { context.contentResolver.openInputStream(target.uri) }.getOrNull() ?: return null
        }
        val actualSize = if (target.size > 0L) {
            target.size
        } else {
            runCatching {
                context.contentResolver.openFileDescriptor(target.uri, "r")?.use { pfd ->
                    pfd.statSize.takeIf { it > 0L }
                }
            }.getOrNull() ?: target.size
        }
        return OpenFileResult(
            item = target.copy(size = actualSize).toCloudItem(relativePath),
            inputStream = input
        )
    }

    override fun createThumbnailJpeg(relativePath: String, maxDimension: Int): ByteArray? {
        return try {
            var target = resolveDocumentUri(relativePath) ?: return null
            if (target.isDirectory) return null

            if (CloudProtocol.isVideoMime(target.mimeType, target.name)) {
                return createVideoThumbnailJpeg(target.uri, maxDimension)
            }
            if (!CloudProtocol.isImageMime(target.mimeType, target.name)) return null

            // Fast-path for list thumbnails: try Android SAF provider's native thumbnail first (EXIF/micro cache!)
            if (maxDimension <= 360) {
                val nativeThumb = runCatching {
                    DocumentsContract.getDocumentThumbnail(
                        context.contentResolver,
                        target.uri,
                        Point(maxDimension, maxDimension),
                        null
                    )
                }.getOrNull()
                if (nativeThumb != null) {
                    val scaled = scaleBitmapIfNeeded(nativeThumb, maxDimension)
                    val out = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 72, out)
                    if (scaled !== nativeThumb) scaled.recycle()
                    nativeThumb.recycle()
                    val bytes = out.toByteArray()
                    if (bytes.isNotEmpty()) return bytes
                }
            }

            // Decode with BitmapFactory (fast, low-memory) or ImageDecoder fallback (HEIC/WebP/EXIF)
            val decoded = decodeImageSafely(target.uri, maxDimension) ?: run {
                // Retry once bypassing cache in case document URI went stale
                invalidatePath(relativePath)
                target = resolveDocumentUri(relativePath, bypassCache = true) ?: return null
                decodeImageSafely(target.uri, maxDimension)
            } ?: return null

            val scaled = scaleBitmapIfNeeded(decoded, maxDimension)
            val out = ByteArrayOutputStream()
            val quality = when {
                maxDimension <= 360 -> 72
                maxDimension <= 600 -> 78
                else -> 84
            }
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (scaled !== decoded) {
                scaled.recycle()
            }
            decoded.recycle()
            out.toByteArray()
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeImageSafely(uri: Uri, maxDimension: Int): Bitmap? {
        // On Android 9+ (API 28+), ImageDecoder handles EXIF orientation, HEIC, WebP, progressive JPEG cleanly
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val fromDecoder = runCatching {
                val source = ImageDecoder.createSource(context.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    if (w > maxDimension || h > maxDimension) {
                        val ratio = minOf(maxDimension.toFloat() / w, maxDimension.toFloat() / h)
                        decoder.setTargetSize(
                            (w * ratio).toInt().coerceAtLeast(1),
                            (h * ratio).toInt().coerceAtLeast(1)
                        )
                    }
                }
            }.getOrNull()
            if (fromDecoder != null) return fromDecoder
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDimension * 2 ||
            bounds.outHeight / sampleSize > maxDimension * 2
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        }
    }

    private fun createVideoThumbnailJpeg(uri: Uri, maxDimension: Int): ByteArray? {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val frame = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    1_000_000L,
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxDimension,
                    maxDimension
                ) ?: retriever.getScaledFrameAtTime(
                    0L,
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxDimension,
                    maxDimension
                )
            } else {
                retriever.getFrameAtTime(1_000_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0L)
            } ?: return null

            val scaled = scaleBitmapIfNeeded(frame, maxDimension)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            if (scaled !== frame) {
                scaled.recycle()
            }
            frame.recycle()
            out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun scaleBitmapIfNeeded(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxDim && h <= maxDim) return src
        val ratio = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h)
        val newW = (w * ratio).toInt().coerceAtLeast(1)
        val newH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }

    override fun createDirectory(parentRelativePath: String, name: String): CloudItem? {
        val parent = resolveDocumentUri(parentRelativePath) ?: return null
        if (!parent.isDirectory) return null
        val fullPath = if (parentRelativePath.isBlank()) name else "$parentRelativePath/$name"
        val existing = resolveDocumentUri(fullPath)
        if (existing != null && existing.isDirectory) {
            return existing.toCloudItem(fullPath)
        }
        val createdUri = runCatching {
            DocumentsContract.createDocument(
                context.contentResolver,
                parent.uri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                name
            )
        }.getOrNull() ?: run {
            val parentDoc = DocumentFile.fromTreeUri(context, parent.uri) ?: return null
            parentDoc.createDirectory(name)?.uri ?: return null
        }

        if (createdUri.toString().isBlank()) return null
        invalidatePath(fullPath)

        return CloudItem(
            name = name,
            path = fullPath,
            isDirectory = true,
            size = 0L,
            lastModified = System.currentTimeMillis(),
            mimeType = "inode/directory"
        )
    }

    override fun saveFile(
        parentRelativePath: String,
        name: String,
        mimeType: String,
        writer: (OutputStream) -> Long
    ): CloudItem? {
        val parent = resolveDocumentUri(parentRelativePath) ?: return null
        if (!parent.isDirectory) return null
        val fullPath = if (parentRelativePath.isBlank()) name else "$parentRelativePath/$name"
        invalidatePath(fullPath)

        // Use application/octet-stream when filename already has an extension so Android's
        // ExternalStorageProvider preserves exact filenames like script.sh or README.md
        val createMime = if (name.contains('.')) "application/octet-stream" else mimeType

        val existing = resolveDocumentUri(fullPath, bypassCache = true)
        if (existing != null && !existing.isDirectory) {
            // Stage upload to a temporary SAF document first so an interrupted upload never destroys existing file
            val tmpName = ".pocketcloud_tmp_${System.currentTimeMillis()}_$name"
            val tmpUri = createSafFile(parent.uri, createMime, mimeType, tmpName)
            if (tmpUri != null) {
                val writtenBytes = try {
                    val out = context.contentResolver.openOutputStream(tmpUri)
                        ?: throw IllegalStateException("ไม่สามารถเปิดไฟล์ชั่วคราวเพื่อเขียนได้")
                    out.use { writer(it) }
                } catch (t: Throwable) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, tmpUri) }
                    throw t
                }
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, existing.uri) }
                val renamedUri = runCatching {
                    DocumentsContract.renameDocument(context.contentResolver, tmpUri, name)
                }.getOrNull()
                if (renamedUri != null) {
                    invalidatePath(fullPath)
                    return CloudItem(
                        name = name,
                        path = fullPath,
                        isDirectory = false,
                        size = writtenBytes,
                        lastModified = System.currentTimeMillis(),
                        mimeType = mimeType
                    )
                }
                // Provider didn't support renameDocument: copy temp stream into final document
                val finalUri = createSafFile(parent.uri, createMime, mimeType, name)
                if (finalUri != null) {
                    try {
                        context.contentResolver.openInputStream(tmpUri)?.use { src ->
                            context.contentResolver.openOutputStream(finalUri)?.use { dst ->
                                src.copyTo(dst, 64 * 1024)
                            }
                        }
                    } finally {
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, tmpUri) }
                    }
                    invalidatePath(fullPath)
                    return CloudItem(
                        name = name,
                        path = fullPath,
                        isDirectory = false,
                        size = writtenBytes,
                        lastModified = System.currentTimeMillis(),
                        mimeType = mimeType
                    )
                }
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, tmpUri) }
                return null
            }
        }

        val createdUri = createSafFile(parent.uri, createMime, mimeType, name) ?: return null
        val writtenBytes = try {
            val output = context.contentResolver.openOutputStream(createdUri)
                ?: throw IllegalStateException("ไม่สามารถเปิดไฟล์เพื่อเขียนได้")
            output.use { stream -> writer(stream) }
        } catch (t: Throwable) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, createdUri) }
            throw t
        }
        invalidatePath(fullPath)

        return CloudItem(
            name = name,
            path = fullPath,
            isDirectory = false,
            size = writtenBytes,
            lastModified = System.currentTimeMillis(),
            mimeType = mimeType
        )
    }

    private fun createSafFile(parentUri: Uri, preferredMime: String, fallbackMime: String, name: String): Uri? {
        return runCatching {
            DocumentsContract.createDocument(context.contentResolver, parentUri, preferredMime, name)
        }.getOrNull() ?: runCatching {
            DocumentsContract.createDocument(context.contentResolver, parentUri, fallbackMime, name)
        }.getOrNull()
    }

    override fun delete(relativePath: String): Boolean {
        val target = resolveDocumentUri(relativePath) ?: return false
        invalidatePath(relativePath)
        return runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, target.uri)
        }.getOrElse {
            DocumentFile.fromSingleUri(context, target.uri)?.delete() == true
        }
    }

    override fun rename(relativePath: String, newName: String): CloudItem? {
        val cleanName = newName.trim()
        if (!CloudProtocol.isSafeSingleName(cleanName)) return null
        val target = resolveDocumentUri(relativePath) ?: return null
        val parentPath = if (relativePath.contains('/')) relativePath.substringBeforeLast('/') else ""
        val newPath = if (parentPath.isBlank()) cleanName else "$parentPath/$cleanName"
        if (newPath == relativePath) {
            return target.toCloudItem(relativePath)
        }

        val renamedUri = runCatching {
            DocumentsContract.renameDocument(context.contentResolver, target.uri, cleanName)
        }.getOrNull() ?: run {
            val doc = DocumentFile.fromSingleUri(context, target.uri)
            if (doc != null && doc.renameTo(cleanName)) doc.uri else null
        } ?: return null

        invalidatePath(relativePath)
        invalidatePath(newPath)

        val newDocId = runCatching { DocumentsContract.getDocumentId(renamedUri) }.getOrDefault("")
        val effectiveMime = if (target.isDirectory) {
            "inode/directory"
        } else {
            CloudProtocol.guessMimeType(cleanName).takeIf { it != "application/octet-stream" }
                ?: target.mimeType.ifBlank { "application/octet-stream" }
        }
        val now = System.currentTimeMillis()
        if (newDocId.isNotBlank()) {
            putCachedDoc(
                newPath,
                ResolvedDoc(
                    uri = renamedUri,
                    documentId = newDocId,
                    name = cleanName,
                    isDirectory = target.isDirectory,
                    size = target.size,
                    lastModified = now,
                    mimeType = effectiveMime
                )
            )
        }
        return CloudItem(
            name = cleanName,
            path = newPath,
            isDirectory = target.isDirectory,
            size = if (target.isDirectory) 0L else target.size,
            lastModified = now,
            mimeType = effectiveMime
        )
    }
}
