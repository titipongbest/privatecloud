package com.pocketcloud.shared

import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** CloudStorage backed by java.io.File, confined to [rootDir]. */
open class FileCloudStorage(private val rootDir: File) : CloudStorage {

    private companion object {
        const val TMP_PREFIX = ".pocketcloud_tmp_"
    }

    override fun getRootName(): String = rootDir.name.ifBlank { "Shared Folder" }

    /** Returns null for paths that escape the shared folder (".." or symlinks). */
    protected fun resolve(relativePath: String): File? {
        if (relativePath.isBlank()) return rootDir
        val target = File(rootDir, relativePath)
        val root = rootDir.canonicalFile.toPath()
        val canonical = target.canonicalFile.toPath()
        return target.takeIf { canonical != root && canonical.startsWith(root) }
    }

    private fun child(parent: File, name: String): File? =
        if (CloudProtocol.isSafeSingleName(name)) File(parent, name) else null

    private fun join(parent: String, name: String) = if (parent.isBlank()) name else "$parent/$name"

    private fun toItem(file: File, path: String): CloudItem {
        val isDir = file.isDirectory
        return CloudItem(
            name = file.name,
            path = path,
            isDirectory = isDir,
            size = if (isDir) 0L else file.length(),
            lastModified = file.lastModified(),
            mimeType = if (isDir) "inode/directory" else CloudProtocol.guessMimeType(file.name)
        )
    }

    override fun listFiles(relativePath: String): List<CloudItem>? {
        val dir = resolve(relativePath)?.takeIf { it.isDirectory } ?: return null
        val children = dir.listFiles() ?: return null
        return children
            .filter { !it.name.startsWith(TMP_PREFIX) }
            .map { toItem(it, join(relativePath, it.name)) }
    }

    override fun getItem(relativePath: String): CloudItem? {
        val file = resolve(relativePath)?.takeIf { it.exists() } ?: return null
        return toItem(file, relativePath)
    }

    override fun openInputStream(relativePath: String): OpenFileResult? {
        val file = resolve(relativePath)?.takeIf { it.isFile } ?: return null
        val stream = runCatching { FileInputStream(file) }.getOrNull() ?: return null
        return OpenFileResult(toItem(file, relativePath), stream)
    }

    override fun createThumbnailJpeg(relativePath: String, maxDimension: Int): ByteArray? = null

    override fun createDirectory(parentRelativePath: String, name: String): CloudItem? {
        val parent = resolve(parentRelativePath)?.takeIf { it.isDirectory } ?: return null
        val target = child(parent, name) ?: return null
        if (!target.isDirectory && !target.mkdir()) return null
        return toItem(target, join(parentRelativePath, name))
    }

    override fun saveFile(
        parentRelativePath: String,
        name: String,
        mimeType: String,
        writer: (OutputStream) -> Long
    ): CloudItem? {
        val parent = resolve(parentRelativePath)?.takeIf { it.isDirectory } ?: return null
        val target = child(parent, name) ?: return null
        if (target.isDirectory) return null
        // Write to a temp file first so an interrupted upload never destroys an existing file.
        val tmp = File.createTempFile(TMP_PREFIX, null, parent)
        try {
            tmp.outputStream().use { writer(it) }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
        return toItem(target, join(parentRelativePath, name))
    }

    override fun delete(relativePath: String): Boolean {
        if (relativePath.isBlank()) return false
        val file = resolve(relativePath)?.takeIf { it.exists() } ?: return false
        return deleteTree(file)
    }

    private fun deleteTree(file: File): Boolean {
        // Never follow symlinks: remove the link itself, not what it points to.
        if (!Files.isSymbolicLink(file.toPath())) {
            file.listFiles()?.forEach { deleteTree(it) }
        }
        return file.delete()
    }

    override fun rename(relativePath: String, newName: String): CloudItem? {
        if (relativePath.isBlank()) return null
        val source = resolve(relativePath)?.takeIf { it.exists() } ?: return null
        val cleanName = newName.trim()
        val target = child(source.parentFile ?: return null, cleanName) ?: return null
        if (target.exists() || !source.renameTo(target)) return null
        val parentPath = relativePath.substringBeforeLast('/', "")
        return toItem(target, join(parentPath, cleanName))
    }
}
