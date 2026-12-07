package io.github.jhspetersson.turtlecommander.service

import io.github.jhspetersson.turtlecommander.makeUnreadableOrSkip
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class OverwriteKeepsOldTargetTest {

    private class FolderVfs(override val root: Path) : VirtualFileSystem {
        override val archivePath: Path = root.resolveSibling("folder.fake")
        override suspend fun listFiles(directory: Path): List<FileEntry> = emptyList()
        override fun isRoot(path: Path): Boolean = path == root
        override fun getPath(relativePath: String): Path = root.resolve(relativePath)
        override fun flush() {}
        override suspend fun renameFile(source: Path, newName: String): Path = source
        override fun close() {}
    }

    private lateinit var dir: Path
    private lateinit var from: Path
    private lateinit var to: Path

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("overwrite-keeps-")
        from = Files.createDirectories(dir.resolve("from"))
        to = Files.createDirectories(dir.resolve("to"))
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun newService() = FileOperationService(CoroutineScope(Dispatchers.Unconfined))

    private fun namesIn(folder: Path): List<String> =
        Files.list(folder).use { stream -> stream.map { it.fileName.toString() }.sorted().toList() }

    @Test
    fun `copy with overwrite keeps the old target when the source cannot be read`() = runBlocking {
        val source = Files.writeString(from.resolve("report.txt"), "new content")
        val target = Files.writeString(to.resolve("report.txt"), "old")
        val errors = mutableListOf<Path>()

        makeUnreadableOrSkip(source).use {
            newService().copyFilesWithProgress(
                sources = listOf(source),
                destination = to,
                initialPolicy = OverwritePolicy.OVERWRITE_ALL,
                onProgress = { _, _ -> },
                onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
                onError = { path, _ -> errors.add(path) },
                isCancelled = { false },
            )
        }

        assertEquals(listOf(source), errors)
        assertEquals(listOf("report.txt"), namesIn(to))
        assertEquals("old", Files.readString(target))
    }

    @Test
    fun `move into an archive with overwrite keeps the old entry when the source cannot be read`() = runBlocking {
        val source = Files.writeString(from.resolve("report.txt"), "new content")
        val target = Files.writeString(to.resolve("report.txt"), "old")
        val errors = mutableListOf<Path>()
        val kept = KeptSources(FolderVfs(to))

        makeUnreadableOrSkip(source).use {
            newService().moveFilesWithProgress(
                sources = listOf(source),
                destination = to,
                initialPolicy = OverwritePolicy.OVERWRITE_ALL,
                onProgress = { _, _ -> },
                onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
                onError = { path, _ -> errors.add(path) },
                isCancelled = { false },
                keptSources = kept,
            )
        }

        assertEquals(listOf(source), errors)
        assertEquals(listOf("report.txt"), namesIn(to))
        assertEquals("old", Files.readString(target))
        assertTrue(Files.exists(source))
    }

    @Test
    fun `adding to a zip keeps the old entry when its replacement cannot be read`() {
        val archive = dir.resolve("target.zip")
        ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
            zip.putNextEntry(ZipEntry("report.txt"))
            zip.write("old".toByteArray())
            zip.closeEntry()
        }
        val unreadable = Files.writeString(from.resolve("report.txt"), "new content")
        val readable = Files.writeString(from.resolve("other.txt"), "other")
        val errors = mutableListOf<Path>()

        makeUnreadableOrSkip(unreadable).use {
            runBlocking {
                ArchiveService().packZip(
                    archive, listOf(unreadable, readable), appendToExisting = true,
                    onProgress = { _, _ -> },
                    onError = { path, _ -> errors.add(path) },
                    isCancelled = { false },
                )
            }
        }

        assertEquals(listOf(unreadable), errors)
        ZipFile(archive.toFile()).use { zip ->
            assertEquals(setOf("report.txt", "other.txt"), zip.entries().asSequence().map { it.name }.toSet())
            assertEquals("old", zip.getInputStream(zip.getEntry("report.txt")).readBytes().toString(Charsets.UTF_8))
            assertEquals("other", zip.getInputStream(zip.getEntry("other.txt")).readBytes().toString(Charsets.UTF_8))
        }
    }
}
