package io.github.jhspetersson.turtlecommander.vfs

import org.apache.commons.compress.archivers.cpio.CpioArchiveEntry
import org.apache.commons.compress.archivers.cpio.CpioArchiveInputStream
import org.apache.commons.compress.archivers.cpio.CpioArchiveOutputStream
import org.apache.commons.compress.archivers.cpio.CpioConstants
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date

class RepackKeepsEntryTimesTest {

    private lateinit var dir: Path
    private var vfs: VirtualFileSystem? = null

    private val directoryTime = 1_000_000_000_000L
    private val linkTime = 1_100_000_000_000L
    private val fileTime = 1_200_000_000_000L

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("repack-entry-times-")
    }

    @After
    fun tearDown() {
        vfs?.close()
        dir.toFile().deleteRecursively()
    }

    private fun editAndSave(opened: VirtualFileSystem) {
        vfs = opened
        Files.writeString(opened.root.resolve("other.txt"), "changed content")
        opened.flush()
    }

    @Test
    fun `tar repack keeps directory and symlink times`() {
        val archive = dir.resolve("a.tar")
        TarArchiveOutputStream(Files.newOutputStream(archive)).use { out ->
            val folder = TarArchiveEntry("folder/")
            folder.modTime = Date(directoryTime)
            out.putArchiveEntry(folder)
            out.closeArchiveEntry()
            for (name in listOf("folder/inner.txt", "other.txt")) {
                val file = TarArchiveEntry(name)
                file.size = 3
                file.modTime = Date(fileTime)
                out.putArchiveEntry(file)
                out.write("abc".toByteArray())
                out.closeArchiveEntry()
            }
            val link = TarArchiveEntry("link", TarConstants.LF_SYMLINK)
            link.linkName = "folder/inner.txt"
            link.modTime = Date(linkTime)
            out.putArchiveEntry(link)
            out.closeArchiveEntry()
            val escaping = TarArchiveEntry("escaping", TarConstants.LF_SYMLINK)
            escaping.linkName = "/etc/hosts"
            escaping.modTime = Date(linkTime)
            out.putArchiveEntry(escaping)
            out.closeArchiveEntry()
        }

        editAndSave(TarVirtualFileSystem(archive, { Files.newInputStream(it) }, { Files.newOutputStream(it) }))

        val times = TarArchiveInputStream(Files.newInputStream(archive)).use { tar ->
            generateSequence { tar.nextEntry }.associate { it.name.removeSuffix("/") to it.modTime.time }
        }
        assertEquals(directoryTime, times["folder"])
        assertEquals(linkTime, times["link"])
        assertEquals(linkTime, times["escaping"])
        assertEquals(fileTime, times["folder/inner.txt"])
    }

    @Test
    fun `cpio repack keeps directory and symlink times`() {
        val archive = dir.resolve("a.cpio")
        CpioArchiveOutputStream(Files.newOutputStream(archive)).use { out ->
            val folder = CpioArchiveEntry("folder")
            folder.mode = (CpioConstants.C_ISDIR or 0x1ED).toLong()
            folder.time = directoryTime / 1000
            out.putArchiveEntry(folder)
            out.closeArchiveEntry()
            for (name in listOf("folder/inner.txt", "other.txt")) {
                val file = CpioArchiveEntry(name)
                file.mode = (CpioConstants.C_ISREG or 0x1A4).toLong()
                file.size = 3
                file.time = fileTime / 1000
                out.putArchiveEntry(file)
                out.write("abc".toByteArray())
                out.closeArchiveEntry()
            }
            for ((name, target) in listOf("link" to "folder/inner.txt", "escaping" to "/etc/hosts")) {
                val body = target.toByteArray()
                val link = CpioArchiveEntry(name)
                link.mode = (CpioConstants.C_ISLNK or 0x1FF).toLong()
                link.size = body.size.toLong()
                link.time = linkTime / 1000
                out.putArchiveEntry(link)
                out.write(body)
                out.closeArchiveEntry()
            }
        }

        editAndSave(CpioVirtualFileSystem(archive))

        val times = CpioArchiveInputStream(Files.newInputStream(archive)).use { cpio ->
            generateSequence { cpio.nextEntry }.associate { it.name to it.time * 1000 }
        }
        assertEquals(directoryTime, times["folder"])
        assertEquals(linkTime, times["link"])
        assertEquals(linkTime, times["escaping"])
        assertEquals(fileTime, times["folder/inner.txt"])
    }

    @Test
    fun `zip repack keeps directory times`() {
        val archive = dir.resolve("a.zip")
        ZipArchiveOutputStream(archive).use { out ->
            val folder = ZipArchiveEntry("folder/")
            folder.time = directoryTime
            out.putArchiveEntry(folder)
            out.closeArchiveEntry()
            for (name in listOf("folder/inner.txt", "other.txt")) {
                val file = ZipArchiveEntry(name)
                file.time = fileTime
                out.putArchiveEntry(file)
                out.write("abc".toByteArray())
                out.closeArchiveEntry()
            }
        }

        editAndSave(ZipExtractVirtualFileSystem(archive))

        ZipFile.builder().setPath(archive).get().use { zip ->
            assertEquals(directoryTime, zip.getEntry("folder/").time)
            assertEquals(fileTime, zip.getEntry("folder/inner.txt").time)
        }
    }

    @Test
    fun `7z repack keeps directory times`() {
        val archive = dir.resolve("a.7z")
        SevenZOutputFile(archive.toFile()).use { out ->
            val folder = SevenZArchiveEntry()
            folder.name = "folder/"
            folder.isDirectory = true
            folder.lastModifiedDate = Date(directoryTime)
            out.putArchiveEntry(folder)
            out.closeArchiveEntry()
            for (name in listOf("folder/inner.txt", "other.txt")) {
                val file = SevenZArchiveEntry()
                file.name = name
                file.lastModifiedDate = Date(fileTime)
                out.putArchiveEntry(file)
                out.write("abc".toByteArray())
                out.closeArchiveEntry()
            }
        }

        editAndSave(SevenZipVirtualFileSystem(archive))

        val times = SevenZFile.builder().setPath(archive).get().use { sevenZ ->
            generateSequence { sevenZ.nextEntry }.associate { it.name.removeSuffix("/") to it.lastModifiedDate.time }
        }
        assertEquals(directoryTime, times["folder"])
        assertEquals(fileTime, times["folder/inner.txt"])
    }
}
