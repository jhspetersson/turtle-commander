package io.github.jhspetersson.turtlecommander.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

class SymlinkIntoZipTest {

    private val service = FileOperationService(CoroutineScope(Dispatchers.Unconfined))
    private lateinit var dir: Path
    private lateinit var link: Path
    private var zipFs: FileSystem? = null

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("symlink-into-zip-")
        Files.writeString(dir.resolve("real.txt"), "real content")
        link = dir.resolve("link.txt")
        val created = runCatching { Files.createSymbolicLink(link, Path.of("real.txt")) }
        assumeTrue("symlinks not creatable here: ${created.exceptionOrNull()?.message}", created.isSuccess)
    }

    @After
    fun tearDown() {
        zipFs?.close()
        dir.toFile().deleteRecursively()
    }

    private fun zipWith(entries: Map<String, String>): FileSystem {
        val fs = FileSystems.newFileSystem(dir.resolve("target.zip"), mapOf("create" to "true"))
        zipFs = fs
        for ((name, content) in entries) Files.writeString(fs.getPath(name), content)
        return fs
    }

    private fun moveLinkInto(fs: FileSystem): List<Pair<Path, Exception>> = runBlocking {
        val errors = mutableListOf<Pair<Path, Exception>>()
        service.moveFilesWithProgress(
            sources = listOf(link),
            destination = fs.getPath("/"),
            initialPolicy = OverwritePolicy.OVERWRITE_ALL,
            onProgress = { _, _ -> },
            onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
            onError = { path, e -> errors.add(path to e) },
            isCancelled = { false },
        )
        errors
    }

    @Test
    fun `moving a symlink over a zip entry keeps the entry when the link cannot be stored`() {
        val fs = zipWith(mapOf("link.txt" to "already in the archive"))

        val errors = moveLinkInto(fs)

        assertEquals(listOf(link), errors.map { it.first })
        assertEquals("already in the archive", Files.readString(fs.getPath("/link.txt")))
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test
    fun `moving a symlink into a zip says that links cannot be stored`() {
        val fs = zipWith(mapOf("other.txt" to "other"))

        val errors = moveLinkInto(fs)

        assertEquals(listOf(link), errors.map { it.first })
        assertTrue(errors.single().second.message, errors.single().second.message!!.contains("symbolic link"))
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("real content", Files.readString(dir.resolve("real.txt")))
    }
}
