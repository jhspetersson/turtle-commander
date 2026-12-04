package io.github.jhspetersson.turtlecommander.vfs

import io.github.jhspetersson.turtlecommander.service.FileOperationService
import io.github.jhspetersson.turtlecommander.service.copyPreservingAttributes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.Date

class SameStampReplacementTest {

    private val stamp = 1_600_000_000_000L
    private lateinit var dir: Path
    private lateinit var archive: Path

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("same-stamp-")
        archive = dir.resolve("data.tar")
        TarArchiveOutputStream(Files.newOutputStream(archive)).use { out ->
            for (name in listOf("a.txt", "b.txt")) {
                val bytes = "old $name".toByteArray()
                val entry = TarArchiveEntry(name)
                entry.size = bytes.size.toLong()
                entry.modTime = Date(stamp)
                out.putArchiveEntry(entry)
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun open() = TarVirtualFileSystem(archive, Files::newInputStream, Files::newOutputStream)

    private fun replacement(name: String): Path {
        val file = Files.writeString(dir.resolve("new-$name"), "NEW $name")
        Files.setLastModifiedTime(file, FileTime.fromMillis(stamp))
        return file
    }

    private fun archived(): Map<String, String> =
        TarArchiveInputStream(Files.newInputStream(archive)).use { tar ->
            generateSequence { tar.nextEntry }.associate { it.name to String(tar.readAllBytes()) }
        }

    @Test
    fun `a copy over an entry with the same size and time is saved`() {
        open().use { vfs ->
            copyPreservingAttributes(replacement("a.txt"), vfs.root.resolve("a.txt"), replaceExisting = true)
            vfs.flush()
        }

        assertEquals(mapOf("a.txt" to "NEW a.txt", "b.txt" to "old b.txt"), archived())
    }

    @Test
    fun `a move over an entry with the same size and time is saved`() {
        val service = FileOperationService(CoroutineScope(Dispatchers.Unconfined))
        open().use { vfs ->
            service.crossFileSystemMove(replacement("a.txt"), vfs.root.resolve("a.txt"), StandardCopyOption.REPLACE_EXISTING)
            vfs.flush()
        }

        assertEquals(mapOf("a.txt" to "NEW a.txt", "b.txt" to "old b.txt"), archived())
    }

    @Test
    fun `reading a replaced entry does not bring the archived content back`() {
        open().use { vfs ->
            val entry = vfs.root.resolve("a.txt")
            copyPreservingAttributes(replacement("a.txt"), entry, replaceExisting = true)

            vfs.materialize(entry)

            assertEquals("NEW a.txt", Files.readString(entry))
        }
    }

    @Test
    fun `an untouched archive is not rewritten`() {
        val before = Files.readAllBytes(archive)

        open().use { vfs -> vfs.flush() }

        assertEquals(before.toList(), Files.readAllBytes(archive).toList())
    }
}
