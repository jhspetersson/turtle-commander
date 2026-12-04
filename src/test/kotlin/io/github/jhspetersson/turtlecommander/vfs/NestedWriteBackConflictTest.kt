package io.github.jhspetersson.turtlecommander.vfs

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class NestedWriteBackConflictTest {

    private lateinit var dir: Path
    private lateinit var outer: Path
    private lateinit var outerVfs: ZipVirtualFileSystem
    private val opened = mutableListOf<VirtualFileSystem>()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("nested-conflict-")
        outer = dir.resolve("outer.zip")
        Files.write(outer, zip("inner.zip" to zip("x.txt" to "x".toByteArray())))
        outerVfs = ZipVirtualFileSystem(outer).also { opened.add(it) }
    }

    @After
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        dir.toFile().deleteRecursively()
    }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun openInner(copyName: String): List<VfsStackEntry> {
        val temp = Files.createDirectory(dir.resolve(copyName)).resolve("inner.zip")
        Files.copy(outerVfs.root.resolve("inner.zip"), temp)
        val inner = ZipVirtualFileSystem(temp).also { opened.add(it) }
        return listOf(VfsStackEntry(outerVfs, outer), VfsStackEntry(inner, outerVfs.root.resolve("inner.zip"), temp.toFile()))
    }

    private fun addAndSave(stack: List<VfsStackEntry>, name: String) {
        val inner = stack.last()
        Files.writeString(inner.vfs.root.resolve(name), name)
        inner.vfs.flush()
        inner.parentPath = outerVfs.root.resolve("inner.zip")
        writeBackNestedStack(stack)
    }

    private fun innerNamesOnDisk(): Set<String> = ZipFile(outer.toFile()).use { zf ->
        ZipInputStream(zf.getInputStream(zf.getEntry("inner.zip"))).use { zis ->
            generateSequence { zis.nextEntry }.map { it.name }.toSet()
        }
    }

    @Test
    fun `a copy opened before another copy was saved is not written over it`() {
        val first = openInner("first")
        val second = openInner("second")

        addAndSave(first, "a.txt")
        assertThrows(IOException::class.java) { addAndSave(second, "b.txt") }

        assertEquals(setOf("x.txt", "a.txt"), innerNamesOnDisk())
    }

    @Test
    fun `a copy that takes over the saved one can be saved after it`() {
        val first = openInner("first")
        val second = openInner("second")

        addAndSave(first, "a.txt")
        second.last().parentPath = outerVfs.root.resolve("inner.zip")
        second.last().takeParentCopy()
        addAndSave(second, "b.txt")

        assertEquals(setOf("x.txt", "a.txt", "b.txt"), innerNamesOnDisk())
    }
}
