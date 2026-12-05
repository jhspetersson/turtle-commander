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

    private class FailingOnceVfs(
        private val delegate: VirtualFileSystem,
        private val beforeFailing: () -> Unit = {},
    ) : VirtualFileSystem by delegate {
        var failed = false

        override fun flush() {
            if (!failed) {
                failed = true
                beforeFailing()
                throw IOException("disk full")
            }
            delegate.flush()
        }
    }

    private fun changeInner(stack: List<VfsStackEntry>, name: String) {
        val inner = stack.last()
        Files.writeString(inner.vfs.root.resolve(name), name)
        inner.vfs.flush()
    }

    @Test
    fun `a save that failed in the outer archive can be tried again`() {
        val opened = openInner("first")
        val stack = listOf(VfsStackEntry(FailingOnceVfs(outerVfs), outer), opened.last())
        changeInner(stack, "a.txt")

        assertThrows(IOException::class.java) { writeBackNestedStack(stack) }
        writeBackNestedStack(stack)

        assertEquals(setOf("x.txt", "a.txt"), innerNamesOnDisk())
    }

    @Test
    fun `a failed save that lost the copy in the outer archive can be tried again`() {
        val opened = openInner("first")
        val original = Files.readAllBytes(outerVfs.root.resolve("inner.zip"))
        val failing = FailingOnceVfs(outerVfs) { Files.write(outerVfs.root.resolve("inner.zip"), original) }
        val stack = listOf(VfsStackEntry(failing, outer), opened.last())
        changeInner(stack, "a.txt")

        assertThrows(IOException::class.java) { writeBackNestedStack(stack) }
        writeBackNestedStack(stack)

        assertEquals(setOf("x.txt", "a.txt"), innerNamesOnDisk())
    }

    @Test
    fun `an archive deleted from its parent is not put back by a save`() {
        val stack = openInner("first")
        Files.delete(outerVfs.root.resolve("inner.zip"))
        outerVfs.flush()
        stack.last().parentPath = outerVfs.root.resolve("inner.zip")
        changeInner(stack, "a.txt")

        val failure = assertThrows(IOException::class.java) { writeBackNestedStack(stack) }

        assertEquals(true, failure.message?.contains("deleted"))
        outerVfs.flush()
        assertEquals(null, ZipFile(outer.toFile()).use { it.getEntry("inner.zip") })
    }

    @Test
    fun `a copy does not take over an archive deleted from its parent`() {
        val stack = openInner("first")
        Files.delete(outerVfs.root.resolve("inner.zip"))
        outerVfs.flush()
        stack.last().parentPath = outerVfs.root.resolve("inner.zip")

        assertEquals(false, stack.last().takeParentCopy())
    }
}
