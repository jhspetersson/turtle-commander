package io.github.jhspetersson.turtlecommander.service

import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Date

class ArchiveServiceExtractFidelityTest {

    private lateinit var dir: Path
    private lateinit var destination: Path
    private val errors = mutableListOf<Pair<Path, Exception>>()
    private val old = Instant.parse("2001-01-01T00:00:00Z")

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("extract-fidelity-")
        destination = Files.createDirectories(dir.resolve("out"))
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun tar(): Path {
        val archive = dir.resolve("data.tar")
        TarArchiveOutputStream(Files.newOutputStream(archive)).use { out ->
            for (name in listOf("folder/", "folder/deeper/")) {
                val folder = TarArchiveEntry(name)
                folder.modTime = Date.from(old)
                out.putArchiveEntry(folder)
                out.closeArchiveEntry()
            }
            for (name in listOf("folder/a.txt", "folder/deeper/c.txt")) {
                val file = TarArchiveEntry(name)
                file.size = 4
                file.modTime = Date.from(old.plusSeconds(3600))
                out.putArchiveEntry(file)
                out.write("body".toByteArray())
                out.closeArchiveEntry()
            }
            val link = TarArchiveEntry("folder/b.txt", TarConstants.LF_LINK)
            link.linkName = "folder/a.txt"
            link.modTime = Date.from(old.plusSeconds(3600))
            out.putArchiveEntry(link)
            out.closeArchiveEntry()
        }
        return archive
    }

    private fun extract(policy: OverwritePolicy = OverwritePolicy.OVERWRITE_ALL) = runBlocking {
        ArchiveService().extractArchiveWithProgress(
            archivePath = tar(),
            destination = destination,
            initialPolicy = policy,
            onProgress = { _, _ -> },
            onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
            onError = { path, e -> errors.add(path to e) },
            isCancelled = { false },
        )
    }

    @Test
    fun `extracted folders keep the time recorded in the archive`() {
        extract()

        assertEquals(emptyList<Pair<Path, Exception>>(), errors)
        assertEquals(old, Files.getLastModifiedTime(destination.resolve("folder")).toInstant())
        assertEquals(old, Files.getLastModifiedTime(destination.resolve("folder").resolve("deeper")).toInstant())
        assertEquals(old.plusSeconds(3600), Files.getLastModifiedTime(destination.resolve("folder").resolve("a.txt")).toInstant())
    }

    @Test
    fun `extracted hard links are still one file`() {
        extract()

        val a = destination.resolve("folder").resolve("a.txt")
        val b = destination.resolve("folder").resolve("b.txt")
        assertEquals(emptyList<Pair<Path, Exception>>(), errors)
        assertEquals("body", Files.readString(b))
        Files.writeString(a, "edited")
        assertEquals("edited", Files.readString(b))
    }

    @Test
    fun `hard links extracted over existing files replace them and stay one file`() {
        val folder = Files.createDirectories(destination.resolve("folder"))
        Files.writeString(folder.resolve("a.txt"), "mine a")
        Files.writeString(folder.resolve("b.txt"), "mine b")

        extract()

        assertEquals(emptyList<Pair<Path, Exception>>(), errors)
        Files.writeString(folder.resolve("a.txt"), "edited")
        assertEquals("edited", Files.readString(folder.resolve("b.txt")))
    }

    @Test
    fun `a skipped hard link member keeps the existing file`() {
        val folder = Files.createDirectories(destination.resolve("folder"))
        Files.writeString(folder.resolve("b.txt"), "mine b")

        extract(OverwritePolicy.SKIP_ALL)

        assertEquals("mine b", Files.readString(folder.resolve("b.txt")))
        assertEquals("body", Files.readString(folder.resolve("a.txt")))
        assertTrue(errors.isEmpty())
    }
}
