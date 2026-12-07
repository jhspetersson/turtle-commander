package io.github.jhspetersson.turtlecommander.vfs

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class SevenZDuplicateNamesTest {

    private val tempPaths = mutableListOf<Path>()

    @After
    fun cleanup() {
        tempPaths.forEach { runCatching { it.toFile().deleteRecursively() } }
    }

    private fun archiveOf(vararg entries: Pair<String, String>): Path {
        val archive = Files.createTempFile("7z-duplicates-", ".7z")
        tempPaths.add(archive)
        SevenZOutputFile(archive.toFile()).use { out ->
            for ((name, content) in entries) {
                val entry = SevenZArchiveEntry().apply {
                    this.name = name
                    size = content.length.toLong()
                }
                out.putArchiveEntry(entry)
                out.write(content.toByteArray())
                out.closeArchiveEntry()
            }
        }
        return archive
    }

    private fun foldsCase(): Boolean {
        val probe = Files.createTempDirectory("case-probe-")
        tempPaths.add(probe)
        Files.writeString(probe.resolve("probe"), "x")
        return Files.exists(probe.resolve("PROBE"))
    }

    @Test
    fun `second entry with the same name does not replace the first and makes the archive read-only`() {
        val archive = archiveOf("a.txt" to "first", "b.txt" to "bee", "a.txt" to "second")

        SevenZipVirtualFileSystem(archive).use { vfs ->
            assertEquals("first", Files.readString(vfs.root.resolve("a.txt")))
            assertEquals("bee", Files.readString(vfs.root.resolve("b.txt")))
            assertTrue("repacking would drop one of the entries", vfs.isReadOnly)
            assertEquals(listOf("a.txt"), vfs.unextractableEntries)
        }
    }

    @Test
    fun `entry whose name differs only by case is reported where names fold`() {
        assumeTrue(foldsCase())
        val archive = archiveOf("readme.txt" to "lower", "README.TXT" to "upper")

        SevenZipVirtualFileSystem(archive).use { vfs ->
            assertEquals("lower", Files.readString(vfs.root.resolve("readme.txt")))
            assertTrue(vfs.isReadOnly)
            assertEquals(listOf("README.TXT"), vfs.unextractableEntries)
        }
    }
}
