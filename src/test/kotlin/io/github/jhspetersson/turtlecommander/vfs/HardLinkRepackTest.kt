package io.github.jhspetersson.turtlecommander.vfs

import org.apache.commons.compress.archivers.cpio.CpioArchiveEntry
import org.apache.commons.compress.archivers.cpio.CpioArchiveInputStream
import org.apache.commons.compress.archivers.cpio.CpioArchiveOutputStream
import org.apache.commons.compress.archivers.cpio.CpioConstants
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class HardLinkRepackTest {

    private lateinit var dir: Path
    private var vfs: VirtualFileSystem? = null

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("hard-link-repack-")
    }

    @After
    fun tearDown() {
        vfs?.close()
        dir.toFile().deleteRecursively()
    }

    private fun tar(target: String, link: String): Path {
        val path = dir.resolve("links.tar")
        TarArchiveOutputStream(Files.newOutputStream(path)).use { out ->
            for (name in listOf(target, "other.txt")) {
                val bytes = "body of $name".toByteArray()
                val file = TarArchiveEntry(name)
                file.size = bytes.size.toLong()
                out.putArchiveEntry(file)
                out.write(bytes)
                out.closeArchiveEntry()
            }
            val entry = TarArchiveEntry(link, TarConstants.LF_LINK)
            entry.linkName = target
            out.putArchiveEntry(entry)
            out.closeArchiveEntry()
        }
        return path
    }

    private class TarRecord(val isLink: Boolean, val linkName: String, val content: String)

    private fun tarRecords(path: Path): Map<String, TarRecord> =
        TarArchiveInputStream(Files.newInputStream(path)).use { tar ->
            generateSequence { tar.nextEntry }.associate {
                it.name to TarRecord(it.isLink, it.linkName, String(tar.readAllBytes()))
            }
        }

    private fun openTar(path: Path) =
        TarVirtualFileSystem(path, { Files.newInputStream(it) }, { Files.newOutputStream(it) }).also { vfs = it }

    @Test
    fun `tar hard link is still a link after a repack`() {
        val archive = tar(target = "a.txt", link = "b.txt")
        val opened = openTar(archive)

        Files.writeString(opened.root.resolve("other.txt"), "changed")
        opened.flush()

        val records = tarRecords(archive)
        assertFalse(records.getValue("a.txt").isLink)
        assertEquals("body of a.txt", records.getValue("a.txt").content)
        assertTrue(records.getValue("b.txt").isLink)
        assertEquals("a.txt", records.getValue("b.txt").linkName)
    }

    @Test
    fun `tar hard link sorted before its target carries the data and the target links to it`() {
        val archive = tar(target = "z.txt", link = "a.txt")
        val opened = openTar(archive)

        Files.writeString(opened.root.resolve("other.txt"), "changed")
        opened.flush()

        val records = tarRecords(archive)
        assertFalse(records.getValue("a.txt").isLink)
        assertEquals("body of z.txt", records.getValue("a.txt").content)
        assertTrue(records.getValue("z.txt").isLink)
        assertEquals("a.txt", records.getValue("z.txt").linkName)
    }

    @Test
    fun `tar hard link replaced by a separate file is written as a file`() {
        val archive = tar(target = "a.txt", link = "b.txt")
        val opened = openTar(archive)

        val link = opened.root.resolve("b.txt")
        Files.delete(link)
        Files.writeString(link, "on its own")
        opened.flush()

        val records = tarRecords(archive)
        assertFalse(records.getValue("b.txt").isLink)
        assertEquals("on its own", records.getValue("b.txt").content)
        assertEquals("body of a.txt", records.getValue("a.txt").content)
    }

    private val fileMode = (CpioConstants.C_ISREG or 0x1A4).toLong()

    private fun cpio(): Path {
        val path = dir.resolve("links.cpio")
        val body = "shared body".toByteArray()
        CpioArchiveOutputStream(Files.newOutputStream(path)).use { out ->
            val names = listOf("bin/one", "bin/two")
            names.forEachIndexed { index, name ->
                val last = index == names.lastIndex
                val entry = CpioArchiveEntry(name)
                entry.mode = fileMode
                entry.inode = 42
                entry.numberOfLinks = 2
                entry.size = if (last) body.size.toLong() else 0L
                out.putArchiveEntry(entry)
                if (last) out.write(body)
                out.closeArchiveEntry()
            }
            for (name in listOf("bin/other", "bin/plain")) {
                val entry = CpioArchiveEntry(name)
                entry.mode = fileMode
                entry.size = 5
                out.putArchiveEntry(entry)
                out.write("other".toByteArray())
                out.closeArchiveEntry()
            }
        }
        return path
    }

    private class CpioRecord(val inode: Long, val links: Long, val size: Long)

    private fun cpioRecords(path: Path): Map<String, CpioRecord> =
        CpioArchiveInputStream(Files.newInputStream(path)).use { cpio ->
            generateSequence { cpio.nextEntry }.associate { it.name to CpioRecord(it.inode, it.numberOfLinks, it.size) }
        }

    @Test
    fun `cpio hard links are still links after a repack`() {
        val archive = cpio()
        val opened = CpioVirtualFileSystem(archive).also { vfs = it }

        Files.writeString(opened.root.resolve("bin/other"), "changed")
        opened.flush()

        val records = cpioRecords(archive)
        val one = records.getValue("bin/one")
        val two = records.getValue("bin/two")
        assertEquals(2, one.links)
        assertEquals(2, two.links)
        assertEquals(one.inode, two.inode)
        assertEquals(0, one.size)
        assertEquals(11, two.size)
        assertNotEquals(one.inode, records.getValue("bin/other").inode)
        assertNotEquals(one.inode, records.getValue("bin/plain").inode)
        assertNotEquals(records.getValue("bin/other").inode, records.getValue("bin/plain").inode)
        assertEquals(1, records.getValue("bin/other").links)

        opened.close()
        val reopened = CpioVirtualFileSystem(archive).also { vfs = it }
        assertEquals("shared body", Files.readString(reopened.root.resolve("bin/one")))
        assertTrue(Files.isSameFile(reopened.root.resolve("bin/one"), reopened.root.resolve("bin/two")))
    }

    @Test
    fun `cpio hard link replaced by a separate file is written as a file`() {
        val archive = cpio()
        val opened = CpioVirtualFileSystem(archive).also { vfs = it }

        val two = opened.root.resolve("bin/two")
        Files.delete(two)
        Files.writeString(two, "on its own")
        opened.flush()

        val records = cpioRecords(archive)
        assertEquals(1, records.getValue("bin/one").links)
        assertEquals(11, records.getValue("bin/one").size)
        assertEquals(1, records.getValue("bin/two").links)
        assertEquals(10, records.getValue("bin/two").size)
        assertNotEquals(records.getValue("bin/one").inode, records.getValue("bin/two").inode)
    }
}
