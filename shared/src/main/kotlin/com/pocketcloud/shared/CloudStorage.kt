package com.pocketcloud.shared

import java.io.InputStream
import java.io.OutputStream

data class OpenFileResult(
    val item: CloudItem,
    val inputStream: InputStream
)

/**
 * Storage abstraction implemented by Android SAF (DocumentFile) in server-app
 * and by java.io.File in unit/integration tests.
 */
interface CloudStorage {
    fun getRootName(): String
    fun listFiles(relativePath: String): List<CloudItem>?
    fun getItem(relativePath: String): CloudItem?
    fun openInputStream(relativePath: String): OpenFileResult?
    fun createThumbnailJpeg(relativePath: String, maxDimension: Int = 320): ByteArray?
    fun createDirectory(parentRelativePath: String, name: String): CloudItem?
    fun saveFile(
        parentRelativePath: String,
        name: String,
        mimeType: String,
        writer: (OutputStream) -> Long
    ): CloudItem?
    fun delete(relativePath: String): Boolean
    fun rename(relativePath: String, newName: String): CloudItem? = null
}
