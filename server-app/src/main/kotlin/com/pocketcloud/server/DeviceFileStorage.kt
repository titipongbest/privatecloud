package com.pocketcloud.server

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.os.Build
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.FileCloudStorage
import java.io.ByteArrayOutputStream
import java.io.File

/** Direct-path storage (needs storage permission) with Android thumbnails. */
class DeviceFileStorage(rootDir: File) : FileCloudStorage(rootDir) {

    override fun createThumbnailJpeg(relativePath: String, maxDimension: Int): ByteArray? = try {
        val file = resolve(relativePath)?.takeIf { it.isFile }
        val mime = file?.let { CloudProtocol.guessMimeType(it.name) }
        val bitmap = when {
            file == null || mime == null -> null
            CloudProtocol.isVideoMime(mime, file.name) -> videoFrame(file)
            CloudProtocol.isImageMime(mime, file.name) -> image(file, maxDimension)
            else -> null
        }
        bitmap?.let { toJpeg(it, maxDimension) }
    } catch (_: Throwable) {
        null
    }

    private fun image(file: File, maxDimension: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val ratio = minOf(
                    1f,
                    maxDimension.toFloat() / maxOf(info.size.width, info.size.height)
                )
                decoder.setTargetSize(
                    (info.size.width * ratio).toInt().coerceAtLeast(1),
                    (info.size.height * ratio).toInt().coerceAtLeast(1)
                )
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDimension * 2) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun videoFrame(file: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun toJpeg(source: Bitmap, maxDimension: Int): ByteArray {
        val ratio = minOf(1f, maxDimension.toFloat() / maxOf(source.width, source.height))
        val scaled = Bitmap.createScaledBitmap(
            source,
            (source.width * ratio).toInt().coerceAtLeast(1),
            (source.height * ratio).toInt().coerceAtLeast(1),
            true
        )
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
        if (scaled !== source) scaled.recycle()
        source.recycle()
        return out.toByteArray()
    }
}
