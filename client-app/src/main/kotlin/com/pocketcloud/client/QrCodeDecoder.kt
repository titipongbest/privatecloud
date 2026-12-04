package com.pocketcloud.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.camera.core.ImageProxy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer

object QrCodeDecoder {
    private fun newReader(): MultiFormatReader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.CHARACTER_SET to "UTF-8",
                DecodeHintType.TRY_HARDER to true
            )
        )
    }

    fun decodeImageProxy(image: ImageProxy): String? {
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height

            val yBytes = ByteArray(width * height)
            if (rowStride == width) {
                buffer.rewind()
                buffer.get(yBytes, 0, minOf(buffer.remaining(), yBytes.size))
            } else {
                for (row in 0 until height) {
                    val srcPos = row * rowStride
                    if (srcPos + width > buffer.limit()) break
                    buffer.position(srcPos)
                    buffer.get(yBytes, row * width, width)
                }
            }

            // QR codes have 3 corner finder patterns and are orientation-invariant in ZXing TRY_HARDER mode
            val source = PlanarYUVLuminanceSource(
                yBytes,
                width,
                height,
                0,
                0,
                width,
                height,
                false
            )
            val reader = newReader()
            runCatching {
                reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
            }.getOrElse {
                reader.reset()
                runCatching {
                    reader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(source))).text
                }.getOrNull()
            }
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    fun decodeUri(context: Context, uri: Uri): String? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            } ?: return null

            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sampleSize = 1
            while (bounds.outWidth / sampleSize > 1600 || bounds.outHeight / sampleSize > 1600) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null

            try {
                decodeBitmap(bitmap)
            } finally {
                bitmap.recycle()
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun decodeBitmap(bitmap: Bitmap): String? {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val source = RGBLuminanceSource(w, h, pixels)
        val reader = newReader()
        return runCatching {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        }.getOrElse {
            reader.reset()
            runCatching {
                reader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(source))).text
            }.getOrNull()
        }
    }
}
