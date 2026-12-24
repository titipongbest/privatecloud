package com.pocketcloud.shared

import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileCloudStorageTest {
    private val base = createTempDirectory("pc_file_storage").toFile()
    private val root = File(base, "share").apply { mkdir() }
    private val storage = FileCloudStorage(root)

    @AfterTest
    fun tearDown() {
        base.deleteRecursively()
    }

    private fun save(name: String, text: String) = storage.saveFile("", name, "text/plain") {
        it.write(text.toByteArray())
        text.length.toLong()
    }

    @Test
    fun savesListsRenamesDeletes() {
        save("a.txt", "one")
        save("a.txt", "two")
        assertEquals("two", File(root, "a.txt").readText())
        assertEquals(listOf("a.txt"), storage.listFiles("")?.map { it.path })
        assertEquals("b.txt", storage.rename("a.txt", "b.txt")?.path)
        assertTrue(storage.delete("b.txt"))
    }

    @Test
    fun failedUploadKeepsOldFile() {
        save("a.txt", "old")
        assertFailsWith<IOException> {
            storage.saveFile("", "a.txt", "text/plain") { throw IOException("cut") }
        }
        assertEquals("old", File(root, "a.txt").readText())
        assertEquals(1, root.list()?.size)
    }

    @Test
    fun staysInsideRoot() {
        File(base, "share-secret").apply { mkdir() }.resolve("s.txt").writeText("x")
        assertNull(storage.openInputStream("../share-secret/s.txt"))
        assertNull(storage.listFiles(".."))
        assertFalse(storage.delete(""))
        assertFalse(storage.delete("."))
        assertTrue(root.exists())
    }
}
