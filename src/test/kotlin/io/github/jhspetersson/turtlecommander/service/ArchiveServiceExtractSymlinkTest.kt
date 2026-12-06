package io.github.jhspetersson.turtlecommander.service

import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class ArchiveServiceExtractSymlinkTest {

    private lateinit var dir: Path
    private lateinit var archive: Path
    private lateinit var destination: Path
    private val errors = mutableListOf<Pair<Path, Exception>>()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("extract-symlink-")
        val probe = runCatching { Files.createSymbolicLink(dir.resolve("probe"), Path.of("nothing")) }
        assumeTrue("symlinks not creatable here: ${probe.exceptionOrNull()?.message}", probe.isSuccess)
        Files.delete(dir.resolve("probe"))
        archive = dir.resolve("links.tar")
        TarArchiveOutputStream(Files.newOutputStream(archive)).use { out ->
            out.putArchiveEntry(TarArchiveEntry("data/"))
            out.closeArchiveEntry()
            val file = TarArchiveEntry("data/real.txt")
            file.size = 4
            out.putArchiveEntry(file)
            out.write("real".toByteArray())
            out.closeArchiveEntry()
            for ((name, target) in listOf("file-link.txt" to "data/real.txt", "dir-link" to "data")) {
                val link = TarArchiveEntry(name, TarConstants.LF_SYMLINK)
                link.linkName = target
                out.putArchiveEntry(link)
                out.closeArchiveEntry()
            }
        }
        destination = Files.createDirectories(dir.resolve("out"))
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun extract(policy: OverwritePolicy = OverwritePolicy.OVERWRITE_ALL) = runBlocking {
        ArchiveService().extractArchiveWithProgress(
            archivePath = archive,
            destination = destination,
            initialPolicy = policy,
            onProgress = { _, _ -> },
            onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
            onError = { path, e -> errors.add(path to e) },
            isCancelled = { false },
        )
    }

    private fun assertLinksExtracted() {
        assertEquals(emptyList<Pair<Path, Exception>>(), errors)
        val fileLink = destination.resolve("file-link.txt")
        assertTrue(Files.isSymbolicLink(fileLink))
        assertEquals("data/real.txt", Files.readSymbolicLink(fileLink).toString().replace('\\', '/'))
        assertEquals("real", Files.readString(fileLink))
        val dirLink = destination.resolve("dir-link")
        assertTrue(Files.isSymbolicLink(dirLink))
        assertEquals("data", Files.readSymbolicLink(dirLink).toString())
        assertEquals("real", Files.readString(dirLink.resolve("real.txt")))
    }

    @Test
    fun `symlink entries are extracted as symlinks`() {
        extract()

        assertLinksExtracted()
    }

    @Test
    fun `extracting again replaces the links with links`() {
        extract()
        extract()

        assertLinksExtracted()
    }

    @Test
    fun `a link to a folder extracted into a zip is reported and not stored as an empty folder`() {
        val zip = dir.resolve("out.zip")
        java.nio.file.FileSystems.newFileSystem(zip, mapOf("create" to "true")).use { zipFs ->
            destination = zipFs.getPath("/")

            extract()

            assertEquals(listOf("/dir-link"), errors.map { it.first.toString() })
            assertTrue(errors.single().second.message!!.contains("link"))
            assertTrue(!Files.exists(zipFs.getPath("/dir-link")))
            assertEquals("real", Files.readString(zipFs.getPath("/data/real.txt")))
            assertEquals("real", Files.readString(zipFs.getPath("/file-link.txt")))
        }
    }
}
