package com.pocketcloud.client

import android.content.Context
import com.pocketcloud.shared.CloudProtocol
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class CloudCacheStats(
    val usedFileCacheBytes: Long = 0L,
    val usedAuxCacheBytes: Long = 0L,
    val maxFileCacheBytes: Long = CloudFileCacheManager.DEFAULT_MAX_CACHE_MB * 1024L * 1024L,
    val maxFileCacheMb: Int = CloudFileCacheManager.DEFAULT_MAX_CACHE_MB,
    val cachedWholeFileCount: Int = 0,
    val cachedBlockFileCount: Int = 0,
    val autoClearOnDisconnect: Boolean = true
)

/**
 * Unified persistent disk LRU file & block cache shared between:
 *  - PocketCloud Client in-app previews, "Open With", and Media3 ExoPlayer video/audio streaming
 *  - PocketCloudDocumentsProvider (Android System Files / BestSpace SAF)
 *
 * Cache keys bind (rootId, relativePath, fileSize, lastModified) so modified server files
 * never return stale bytes, and both in-app and BestSpace reads hit the exact same cached data.
 */
object CloudFileCacheManager {

    const val BLOCK_SIZE_BYTES: Int = 512 * 1024 // 512 KB aligned blocks
    const val DEFAULT_MAX_CACHE_MB: Int = 512
    const val MAX_ALLOWED_CACHE_MB: Int = 32 * 1024 // 32 GB upper bound

    private const val PREFS_NAME = "pocketcloud_cache_prefs"
    private const val KEY_MAX_CACHE_MB = "max_file_cache_mb_v1"
    private const val KEY_AUTO_CLEAR_ON_DISCONNECT = "auto_clear_cache_on_disconnect_v1"

    private const val ROOT_DIR_NAME = "pocketcloud_file_cache"
    private const val FILES_DIR_NAME = "files"
    private const val BLOCKS_DIR_NAME = "blocks"
    private const val META_DIR_NAME = "meta"
    private const val TOUCH_THROTTLE_MS = 30_000L

    private val evictLock = Any()
    private val estimatedBytes = AtomicLong(-1L)
    private val trimming = AtomicBoolean(false)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun rootDir(context: Context): File =
        File(context.applicationContext.cacheDir, ROOT_DIR_NAME).apply { mkdirs() }

    private fun filesDir(context: Context): File =
        File(rootDir(context), FILES_DIR_NAME).apply { mkdirs() }

    private fun blocksDir(context: Context): File =
        File(rootDir(context), BLOCKS_DIR_NAME).apply { mkdirs() }

    private fun metaDir(context: Context): File =
        File(rootDir(context), META_DIR_NAME).apply { mkdirs() }

    fun getMaxCacheMb(context: Context): Int {
        return prefs(context)
            .getInt(KEY_MAX_CACHE_MB, DEFAULT_MAX_CACHE_MB)
            .coerceIn(0, MAX_ALLOWED_CACHE_MB)
    }

    fun getMaxCacheBytes(context: Context): Long =
        getMaxCacheMb(context).toLong() * 1024L * 1024L

    fun isEnabled(context: Context): Boolean = getMaxCacheMb(context) > 0

    fun isAutoClearOnDisconnectEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_CLEAR_ON_DISCONNECT, true)

    fun setAutoClearOnDisconnect(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_CLEAR_ON_DISCONNECT, enabled).apply()
    }

    fun setMaxCacheMb(context: Context, mb: Int) {
        val clamped = mb.coerceIn(0, MAX_ALLOWED_CACHE_MB)
        prefs(context).edit().putInt(KEY_MAX_CACHE_MB, clamped).apply()
        if (clamped == 0) {
            clearFileCache(context)
        } else {
            trimToLimit(context, forceScan = true)
        }
    }

    fun buildKeyHash(
        rootId: String,
        relativePath: String,
        fileSize: Long,
        lastModified: Long
    ): String {
        val cleanPath = relativePath.trim('/')
        val raw = "$rootId|$cleanPath|$fileSize|$lastModified"
        return sha256Short(raw)
    }

    private fun buildPathTag(rootId: String, relativePath: String): String {
        val cleanPath = relativePath.trim('/')
        return sha256Short("$rootId|$cleanPath")
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    private fun ensureEstimatedBytesInitialized(context: Context) {
        if (estimatedBytes.get() >= 0L) return
        synchronized(evictLock) {
            if (estimatedBytes.get() >= 0L) return
            var sum = 0L
            sum += computeDirBytes(filesDir(context))
            sum += computeDirBytes(blocksDir(context))
            estimatedBytes.set(sum)
        }
    }

    private fun touchIfStale(file: File) {
        val now = System.currentTimeMillis()
        if (now - file.lastModified() >= TOUCH_THROTTLE_MS) {
            runCatching { file.setLastModified(now) }
        }
    }

    private fun recordMeta(context: Context, keyHash: String, rootId: String, relativePath: String, fileSize: Long) {
        runCatching {
            val tag = buildPathTag(rootId, relativePath)
            val metaFile = File(metaDir(context), "$keyHash.meta")
            if (!metaFile.exists()) {
                metaFile.writeText("$tag\n$fileSize\n${relativePath.trim('/')}")
            }
        }
    }

    /**
     * Resolves an existing keyHash even when caller lacks lastModified (e.g. cold SAF open).
     */
    fun resolveExistingKeyHash(
        context: Context,
        rootId: String,
        relativePath: String,
        fileSize: Long,
        lastModified: Long
    ): String {
        val exact = buildKeyHash(rootId, relativePath, fileSize, lastModified)
        if (lastModified > 0L) return exact
        if (File(filesDir(context), exact).exists() || File(blocksDir(context), exact).exists()) {
            return exact
        }
        val expectedTag = buildPathTag(rootId, relativePath)
        val metas = metaDir(context).listFiles() ?: return exact
        var bestHash: String? = null
        var bestTime = -1L
        for (mf in metas) {
            if (!mf.name.endsWith(".meta")) continue
            val lines = runCatching { mf.readLines() }.getOrNull() ?: continue
            if (lines.size >= 2 && lines[0] == expectedTag && lines[1].toLongOrNull() == fileSize) {
                val hash = mf.name.removeSuffix(".meta")
                if (mf.lastModified() > bestTime) {
                    bestTime = mf.lastModified()
                    bestHash = hash
                }
            }
        }
        return bestHash ?: exact
    }

    // -------------------------------------------------------------------------
    // Whole-file cache (used by Image/Text preview, Open With, SAF fast-path, Media3 fast-path)
    // -------------------------------------------------------------------------

    fun getCompleteFile(
        context: Context,
        rootId: String,
        relativePath: String,
        fileSize: Long,
        lastModified: Long
    ): File? {
        if (!isEnabled(context)) return null
        val keyHash = resolveExistingKeyHash(context, rootId, relativePath, fileSize, lastModified)
        return getCompleteFileByHash(context, keyHash, fileSize)
    }

    fun getCompleteFileByHash(context: Context, keyHash: String, expectedSize: Long): File? {
        if (!isEnabled(context)) return null
        val entryDir = File(filesDir(context), keyHash)
        if (!entryDir.isDirectory) return null
        val match = entryDir.listFiles()?.firstOrNull { f ->
            f.isFile && !f.name.endsWith(".tmp") &&
                (expectedSize <= 0L || f.length() == expectedSize)
        } ?: return null
        touchIfStale(match)
        touchIfStale(entryDir)
        return match
    }

    fun putCompleteBytes(
        context: Context,
        rootId: String,
        relativePath: String,
        fileName: String,
        fileSize: Long,
        lastModified: Long,
        bytes: ByteArray
    ): File? {
        val maxBytes = getMaxCacheBytes(context)
        if (maxBytes <= 0L || bytes.isEmpty() || bytes.size.toLong() > maxBytes) return null
        ensureEstimatedBytesInitialized(context)

        val effectiveSize = if (fileSize > 0L) fileSize else bytes.size.toLong()
        val keyHash = buildKeyHash(rootId, relativePath, effectiveSize, lastModified)
        val entryDir = File(filesDir(context), keyHash).apply { mkdirs() }
        val safeName = CloudProtocol.sanitizeFileName(fileName).ifBlank { "cached.bin" }
        val dest = File(entryDir, safeName)
        val tmp = File(entryDir, "${safeName}.${UUID.randomUUID()}.tmp")

        return try {
            FileOutputStream(tmp).use { it.write(bytes) }
            val oldSize = if (dest.isFile) dest.length() else 0L
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            recordMeta(context, keyHash, rootId, relativePath, effectiveSize)
            val delta = dest.length() - oldSize
            if (delta != 0L) estimatedBytes.addAndGet(delta)
            maybeTrim(context, maxBytes)
            dest
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            null
        }
    }

    /**
     * Atomically promotes a fully downloaded local file into the unified file cache.
     * Returns the cached File if promoted, or null if caching is disabled or file exceeds limit.
     */
    fun promoteCompleteFile(
        context: Context,
        rootId: String,
        relativePath: String,
        fileName: String,
        fileSize: Long,
        lastModified: Long,
        sourceFile: File
    ): File? {
        val maxBytes = getMaxCacheBytes(context)
        if (maxBytes <= 0L || !sourceFile.isFile) return null
        val actualLen = sourceFile.length()
        if (actualLen <= 0L || actualLen > maxBytes) return null
        ensureEstimatedBytesInitialized(context)

        val effectiveSize = if (fileSize > 0L) fileSize else actualLen
        val keyHash = buildKeyHash(rootId, relativePath, effectiveSize, lastModified)
        val entryDir = File(filesDir(context), keyHash).apply { mkdirs() }
        val safeName = CloudProtocol.sanitizeFileName(fileName).ifBlank { "cached.bin" }
        val dest = File(entryDir, safeName)

        return try {
            val oldSize = if (dest.isFile) dest.length() else 0L
            if (dest.exists()) dest.delete()
            if (!sourceFile.renameTo(dest)) {
                val tmp = File(entryDir, "${safeName}.${UUID.randomUUID()}.tmp")
                sourceFile.copyTo(tmp, overwrite = true)
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                runCatching { sourceFile.delete() }
            }
            recordMeta(context, keyHash, rootId, relativePath, effectiveSize)
            val delta = dest.length() - oldSize
            if (delta != 0L) estimatedBytes.addAndGet(delta)
            maybeTrim(context, maxBytes)
            dest
        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // 512 KB aligned block cache (shared between BestSpace/SAF proxy & Media3 ExoPlayer)
    // -------------------------------------------------------------------------

    fun readBlock(context: Context, keyHash: String, blockIndex: Long): ByteArray? {
        if (!isEnabled(context) || blockIndex < 0L) return null
        val blockFile = File(File(blocksDir(context), keyHash), "$blockIndex.blk")
        if (!blockFile.isFile) return null
        return runCatching {
            val bytes = blockFile.readBytes()
            if (bytes.isEmpty()) return@runCatching null
            touchIfStale(blockFile)
            bytes
        }.getOrNull()
    }

    fun writeBlock(
        context: Context,
        keyHash: String,
        rootId: String,
        relativePath: String,
        fileSize: Long,
        blockIndex: Long,
        data: ByteArray
    ) {
        val maxBytes = getMaxCacheBytes(context)
        if (maxBytes <= 0L || data.isEmpty() || data.size.toLong() > maxBytes || blockIndex < 0L) return
        ensureEstimatedBytesInitialized(context)

        val dir = File(blocksDir(context), keyHash).apply { mkdirs() }
        val dest = File(dir, "$blockIndex.blk")
        val tmp = File(dir, "$blockIndex.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { it.write(data) }
            val oldSize = if (dest.isFile) dest.length() else 0L
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            recordMeta(context, keyHash, rootId, relativePath, fileSize)
            val delta = dest.length() - oldSize
            if (delta != 0L) estimatedBytes.addAndGet(delta)
            maybeTrim(context, maxBytes)
        } catch (_: Exception) {
            runCatching { tmp.delete() }
        }
    }

    // -------------------------------------------------------------------------
    // Invalidation, Eviction, Stats & Clearing
    // -------------------------------------------------------------------------

    fun invalidatePath(context: Context, rootId: String, relativePath: String) {
        if (rootId.isBlank() || relativePath.isBlank()) return
        val expectedTag = buildPathTag(rootId, relativePath)
        val cleanPath = relativePath.trim('/')
        val prefix = "$cleanPath/"
        synchronized(evictLock) {
            val metas = metaDir(context).listFiles() ?: return
            for (mf in metas) {
                if (!mf.name.endsWith(".meta")) continue
                val lines = runCatching { mf.readLines() }.getOrNull() ?: continue
                val storedPath = if (lines.size >= 3) lines[2] else ""
                val matchesExact = lines.isNotEmpty() && lines[0] == expectedTag
                val matchesVariant = storedPath == cleanPath ||
                    storedPath.startsWith("$cleanPath#") ||
                    storedPath.startsWith(prefix)
                if (matchesExact || matchesVariant) {
                    val hash = mf.name.removeSuffix(".meta")
                    val fDir = File(filesDir(context), hash)
                    val bDir = File(blocksDir(context), hash)
                    val freed = computeDirBytes(fDir) + computeDirBytes(bDir)
                    runCatching { fDir.deleteRecursively() }
                    runCatching { bDir.deleteRecursively() }
                    runCatching { mf.delete() }
                    if (estimatedBytes.get() >= 0L && freed > 0L) {
                        estimatedBytes.addAndGet(-freed).coerceAtLeast(0L)
                    }
                }
            }
        }
    }

    private fun maybeTrim(context: Context, maxBytes: Long) {
        if (estimatedBytes.get() <= maxBytes) return
        trimToLimit(context, forceScan = false)
    }

    fun trimToLimit(context: Context, forceScan: Boolean = false) {
        val maxBytes = getMaxCacheBytes(context)
        if (maxBytes <= 0L) {
            clearFileCache(context)
            return
        }
        if (!forceScan && !trimming.compareAndSet(false, true)) return
        try {
            synchronized(evictLock) {
                val allLeafFiles = mutableListOf<File>()
                collectLeafFiles(filesDir(context), allLeafFiles)
                collectLeafFiles(blocksDir(context), allLeafFiles)

                var total = 0L
                val cleanFiles = mutableListOf<File>()
                for (f in allLeafFiles) {
                    if (f.name.endsWith(".tmp")) {
                        // Clean stale temp files older than 5 minutes
                        if (System.currentTimeMillis() - f.lastModified() > 5 * 60_000L) {
                            runCatching { f.delete() }
                        }
                        continue
                    }
                    total += f.length()
                    cleanFiles.add(f)
                }

                if (total > maxBytes) {
                    // Trim to 90% of maxBytes so we don't thrash on every 512 KB block write
                    val targetBytes = (maxBytes * 9L) / 10L
                    cleanFiles.sortBy { it.lastModified() }
                    for (f in cleanFiles) {
                        if (total <= targetBytes) break
                        val len = f.length()
                        val parent = f.parentFile
                        if (runCatching { f.delete() }.getOrDefault(false)) {
                            total -= len
                            if (parent != null && parent.listFiles().isNullOrEmpty()) {
                                val hash = parent.name
                                runCatching { parent.delete() }
                                cleanupOrphanMeta(context, hash)
                            }
                        }
                    }
                }
                estimatedBytes.set(total.coerceAtLeast(0L))
            }
        } finally {
            if (!forceScan) trimming.set(false)
        }
    }

    private fun cleanupOrphanMeta(context: Context, hash: String) {
        val fExists = File(filesDir(context), hash).exists()
        val bExists = File(blocksDir(context), hash).exists()
        if (!fExists && !bExists) {
            runCatching { File(metaDir(context), "$hash.meta").delete() }
        }
    }

    fun getStats(context: Context): CloudCacheStats {
        val appCtx = context.applicationContext
        val wholeFiles = mutableListOf<File>()
        val blockFiles = mutableListOf<File>()
        collectLeafFiles(filesDir(appCtx), wholeFiles)
        collectLeafFiles(blocksDir(appCtx), blockFiles)

        val validWhole = wholeFiles.filter { !it.name.endsWith(".tmp") }
        val validBlocks = blockFiles.filter { !it.name.endsWith(".tmp") }
        val fileBytes = validWhole.sumOf { it.length() } + validBlocks.sumOf { it.length() }
        estimatedBytes.set(fileBytes)

        val auxDirs = listOf(
            File(appCtx.cacheDir, "client_thumbs"),
            File(appCtx.cacheDir, "saf_thumbs"),
            File(appCtx.cacheDir, "client_dir_cache"),
            File(appCtx.cacheDir, "cloud_downloads")
        )
        val auxBytes = auxDirs.sumOf { computeDirBytes(it) }
        val maxMb = getMaxCacheMb(appCtx)

        return CloudCacheStats(
            usedFileCacheBytes = fileBytes,
            usedAuxCacheBytes = auxBytes,
            maxFileCacheBytes = maxMb.toLong() * 1024L * 1024L,
            maxFileCacheMb = maxMb,
            cachedWholeFileCount = validWhole.size,
            cachedBlockFileCount = validBlocks.size,
            autoClearOnDisconnect = isAutoClearOnDisconnectEnabled(appCtx)
        )
    }

    fun clearFileCache(context: Context) {
        val appCtx = context.applicationContext
        synchronized(evictLock) {
            runCatching { rootDir(appCtx).deleteRecursively() }
            runCatching { File(appCtx.cacheDir, "cloud_downloads").deleteRecursively() }
            estimatedBytes.set(0L)
        }
    }

    fun clearAllCaches(context: Context) {
        val appCtx = context.applicationContext
        clearFileCache(appCtx)
        runCatching { File(appCtx.cacheDir, "client_thumbs").deleteRecursively() }
        runCatching { File(appCtx.cacheDir, "saf_thumbs").deleteRecursively() }
        runCatching { File(appCtx.cacheDir, "client_dir_cache").deleteRecursively() }
    }

    private fun collectLeafFiles(dir: File, out: MutableList<File>) {
        if (!dir.exists()) return
        val children = dir.listFiles() ?: return
        for (c in children) {
            if (c.isDirectory) {
                collectLeafFiles(c, out)
            } else if (c.isFile) {
                out.add(c)
            }
        }
    }

    private fun computeDirBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        val children = dir.listFiles() ?: return 0L
        for (c in children) {
            sum += if (c.isDirectory) computeDirBytes(c) else c.length()
        }
        return sum
    }
}
