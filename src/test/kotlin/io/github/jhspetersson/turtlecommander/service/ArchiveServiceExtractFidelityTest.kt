package io.github.jhspetersson.turtlecommander.service

import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystem
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystemProvider
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystemRegistry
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

    @Test
    fun `skipping everything leaves the time of an existing folder alone`() {
        val folder = Files.createDirectories(destination.resolve("folder"))
        Files.writeString(folder.resolve("a.txt"), "mine a")
        Files.writeString(folder.resolve("b.txt"), "mine b")
        Files.writeString(Files.createDirectories(folder.resolve("deeper")).resolve("c.txt"), "mine c")
        val mine = java.nio.file.attribute.FileTime.from(Instant.parse("2015-05-05T05:05:05Z"))
        Files.setLastModifiedTime(folder.resolve("deeper"), mine)
        Files.setLastModifiedTime(folder, mine)

        extract(OverwritePolicy.SKIP_ALL)

        assertEquals("mine a", Files.readString(folder.resolve("a.txt")))
        assertEquals(mine, Files.getLastModifiedTime(folder))
        assertEquals(mine, Files.getLastModifiedTime(folder.resolve("deeper")))
    }

    private class CountingVfs(override val root: Path, override val archivePath: Path) : VirtualFileSystem {
        var reads = 0
        override suspend fun listFiles(directory: Path): List<FileEntry> = emptyList()
        override fun isRoot(path: Path): Boolean = path == root
        override fun getPath(relativePath: String): Path = root.resolve(relativePath)
        override fun flush() {}
        override suspend fun renameFile(source: Path, newName: String): Path = source
        override fun close() {}
        override fun materialize(path: Path) {
            reads++
        }
    }

    private object CountingProvider : VirtualFileSystemProvider {
        var created: CountingVfs? = null
        var registered = false

        override fun supportsExtension(ext: String): Boolean = ext == "turtlecountextract"

        override fun create(archivePath: Path): VirtualFileSystem {
            val root = Files.createDirectories(archivePath.resolveSibling("counting-root"))
            Files.writeString(Files.createDirectories(root.resolve("folder")).resolve("a.txt"), "body")
            return CountingVfs(root, archivePath).also { created = it }
        }
    }

    @Test
    fun `a canceled extract reads nothing from the archive and changes nothing`() {
        if (!CountingProvider.registered) {
            VirtualFileSystemRegistry.register(CountingProvider)
            CountingProvider.registered = true
        }
        val folder = Files.createDirectories(destination.resolve("folder"))
        val mine = java.nio.file.attribute.FileTime.from(Instant.parse("2015-05-05T05:05:05Z"))
        Files.setLastModifiedTime(folder, mine)
        var canceled = false
        val archive = Files.write(dir.resolve("data.turtlecountextract"), byteArrayOf(1))

        runBlocking {
            ArchiveService().extractArchiveWithProgress(
                archivePath = archive,
                destination = destination,
                initialPolicy = OverwritePolicy.OVERWRITE_ALL,
                onProgress = { _, _ -> },
                onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
                onError = { path, e -> errors.add(path to e) },
                isCancelled = { canceled },
                onTotal = { canceled = true },
            )
        }

        assertEquals(0, CountingProvider.created!!.reads)
        assertEquals(mine, Files.getLastModifiedTime(folder))
        assertEquals(0L, Files.list(folder).use { it.count() })
    }
}
