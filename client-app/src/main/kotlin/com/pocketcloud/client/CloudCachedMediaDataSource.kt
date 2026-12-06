package com.pocketcloud.client

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Media3 ExoPlayer DataSource backed by CloudFileCacheManager's 512 KB aligned block cache
 * (and whole-file cache fast-path).
 *
 * Shares the EXACT SAME disk cache with PocketCloudDocumentsProvider (BestSpace / Android Files):
 * - Video/audio opened in PocketCloud Client caches blocks on disk -> reopening in Client OR BestSpace is instant!
 * - Video/audio opened in BestSpace caches blocks on disk -> reopening in Client is instant!
 * - Respects the user's configured max cache size (0 MB = RAM-only streaming without disk writes).
 */
@OptIn(UnstableApi::class)
class CloudCachedMediaDataSource(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val authHeaders: Map<String, String>,
    private val rootId: String,
    private val relativePath: String,
    private val knownFileSize: Long,
    private val lastModified: Long
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        private val context: Context,
        private val okHttpClient: OkHttpClient,
        private val authHeaders: Map<String, String>,
        private val rootId: String,
        private val relativePath: String,
        private val knownFileSize: Long,
        private val lastModified: Long
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = CloudCachedMediaDataSource(
            context = context.applicationContext,
            okHttpClient = okHttpClient,
            authHeaders = authHeaders,
            rootId = rootId,
            relativePath = relativePath,
            knownFileSize = knownFileSize,
            lastModified = lastModified
        )
    }

    private var uri: Uri? = null
    private var totalFileSize: Long = knownFileSize
    private var keyHash: String = ""
    private var position: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened = false

    private var completeRaf: RandomAccessFile? = null
    private var ramBlockIndex: Long = -1L
    private var ramBlockBytes: ByteArray = ByteArray(0)

    @Volatile
    private var activeCall: Call? = null

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)

        if (totalFileSize <= 0L) {
            totalFileSize = probeFileSize(dataSpec.uri.toString())
        }
        if (totalFileSize <= 0L) {
            throw IOException("ไม่สามารถตรวจสอบขนาดไฟล์สื่อได้")
        }

        if (dataSpec.position < 0L || dataSpec.position > totalFileSize) {
            throw IOException("Invalid seek position: ${dataSpec.position} / $totalFileSize")
        }

        keyHash = CloudFileCacheManager.resolveExistingKeyHash(
            context = context,
            rootId = rootId,
            relativePath = relativePath,
            fileSize = totalFileSize,
            lastModified = lastModified
        )

        val completeFile = CloudFileCacheManager.getCompleteFileByHash(context, keyHash, totalFileSize)
        if (completeFile != null) {
            completeRaf = RandomAccessFile(completeFile, "r").apply {
                seek(dataSpec.position)
            }
        }

        position = dataSpec.position
        val available = totalFileSize - position
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, available)
        } else {
            available
        }

        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining <= 0L) return C.RESULT_END_OF_INPUT

        val toRead = minOf(length.toLong(), bytesRemaining).toInt()

        // Fast-path 1: whole cached file on disk
        val raf = completeRaf
        if (raf != null) {
            val read = raf.read(buffer, offset, toRead)
            if (read <= 0) return C.RESULT_END_OF_INPUT
            position += read
            bytesRemaining -= read
            bytesTransferred(read)
            return read
        }

        // Fast-path 2: 512 KB aligned block cache (RAM -> Disk -> HTTPS Range)
        val blockSize = CloudFileCacheManager.BLOCK_SIZE_BYTES.toLong()
        val blockIdx = position / blockSize
        val offsetInBlock = (position % blockSize).toInt()

        val blockData = if (ramBlockIndex == blockIdx && ramBlockBytes.isNotEmpty()) {
            ramBlockBytes
        } else {
            val fromDisk = CloudFileCacheManager.readBlock(context, keyHash, blockIdx)
            val resolved = if (fromDisk != null) {
                fromDisk
            } else {
                val blockStart = blockIdx * blockSize
                val fetchLen = minOf(blockSize, totalFileSize - blockStart).toInt()
                val fetched = fetchBlockFromNetwork(uri.toString(), blockStart, fetchLen)
                if (fetched.isNotEmpty()) {
                    CloudFileCacheManager.writeBlock(
                        context = context,
                        keyHash = keyHash,
                        rootId = rootId,
                        relativePath = relativePath,
                        fileSize = totalFileSize,
                        blockIndex = blockIdx,
                        data = fetched
                    )
                }
                fetched
            }
            ramBlockIndex = blockIdx
            ramBlockBytes = resolved
            resolved
        }

        if (offsetInBlock >= blockData.size) {
            return C.RESULT_END_OF_INPUT
        }

        val copyLen = minOf(toRead, blockData.size - offsetInBlock)
        System.arraycopy(blockData, offsetInBlock, buffer, offset, copyLen)
        position += copyLen
        bytesRemaining -= copyLen
        bytesTransferred(copyLen)
        return copyLen
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        activeCall?.cancel()
        activeCall = null
        runCatching { completeRaf?.close() }
        completeRaf = null
        ramBlockIndex = -1L
        ramBlockBytes = ByteArray(0)
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    private fun probeFileSize(url: String): Long {
        val reqBuilder = Request.Builder().url(url).head()
        for ((k, v) in authHeaders) reqBuilder.header(k, v)
        val call = okHttpClient.newCall(reqBuilder.build())
        activeCall = call
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                resp.header("Content-Length")?.toLongOrNull() ?: -1L
            }
        } finally {
            activeCall = null
        }
    }

    private fun fetchBlockFromNetwork(url: String, start: Long, length: Int): ByteArray {
        val end = start + length - 1
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Range", "bytes=$start-$end")
            .get()
        for ((k, v) in authHeaders) reqBuilder.header(k, v)
        val call = okHttpClient.newCall(reqBuilder.build())
        activeCall = call
        return try {
            call.execute().use { resp ->
                if (resp.code != 206 && resp.code != 200) {
                    throw IOException("HTTP ${resp.code}")
                }
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (resp.code == 200 && bytes.size > start) {
                    val s = start.toInt()
                    val e = minOf(bytes.size, s + length)
                    bytes.copyOfRange(s, e)
                } else {
                    bytes
                }
            }
        } finally {
            activeCall = null
        }
    }
}
