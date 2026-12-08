package io.github.jhspetersson.turtlecommander.service

import io.github.jhspetersson.turtlecommander.ui.detectRenameCollision
import io.github.jhspetersson.turtlecommander.util.isSameDirectoryEntry
import io.github.jhspetersson.turtlecommander.util.relativeLinkTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class LinkEdgeCasesTest {

    private lateinit var dir: Path

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("link-edge-").toRealPath()
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun linkOrSkip(link: Path, target: Path): Path {
        assumeTrue("symbolic links are not available here", runCatching { Files.createSymbolicLink(link, target) }.isSuccess)
        return link
    }

    private fun copy(source: Path, destination: Path): List<String> = runBlocking {
        val errors = mutableListOf<String>()
        FileOperationService(CoroutineScope(Dispatchers.Unconfined)).copyFilesWithProgress(
            sources = listOf(source),
            destination = destination,
            initialPolicy = OverwritePolicy.OVERWRITE_ALL,
            onProgress = { _, _ -> },
            onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
            onError = { _, error -> errors.add(error.message.orEmpty()) },
            isCancelled = { false },
        )
        errors
    }

    @Test
    fun `a folder link is copied into the folder it points to`() {
        val real = Files.createDirectories(dir.resolve("real"))
        Files.writeString(real.resolve("inside.txt"), "inside")
        val link = linkOrSkip(dir.resolve("link"), real)

        val errors = copy(link, real)

        assertEquals(emptyList<String>(), errors)
        assertTrue(Files.isSymbolicLink(real.resolve("link")))
    }

    @Test
    fun `a folder link is still not copied onto itself`() {
        val real = Files.createDirectories(dir.resolve("real"))
        val link = linkOrSkip(dir.resolve("link"), real)

        val errors = copy(link, dir)

        assertEquals(1, errors.size)
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test
    fun `a folder is still not copied into itself through a link`() {
        val real = Files.createDirectories(dir.resolve("real"))
        val link = linkOrSkip(dir.resolve("link"), real)

        val errors = copy(real, link)

        assertEquals(1, errors.size)
        assertFalse(Files.exists(real.resolve("real"), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `a relative target is counted from the real folder of the link`() {
        val source = Files.writeString(dir.resolve("source.txt"), "source")
        val deep = Files.createDirectories(dir.resolve("a/b/c"))
        val shortcut = linkOrSkip(dir.resolve("shortcut"), deep)

        val target = relativeLinkTarget(source, shortcut)
        val link = Files.createSymbolicLink(shortcut.resolve("made.lnk"), target)

        assertEquals("source", Files.readString(link))
    }

    @Test
    fun `a relative target in an ordinary folder is unchanged`() {
        val source = Files.writeString(dir.resolve("source.txt"), "source")
        val sub = Files.createDirectories(dir.resolve("sub"))

        assertEquals(sub.fileSystem.getPath("..", "source.txt"), relativeLinkTarget(source, sub))
    }

    @Test
    fun `a hard link of a file is another directory entry`() {
        val file = Files.writeString(dir.resolve("file.txt"), "file")
        val twin = dir.resolve("twin.txt")
        assumeTrue("hard links are not available here", runCatching { Files.createLink(twin, file) }.isSuccess)

        assertFalse(isSameDirectoryEntry(file, twin))
        assertNotNull(detectRenameCollision(file, twin, "twin.txt"))
    }

    @Test
    fun `a file is the same directory entry as itself`() {
        val file = Files.writeString(dir.resolve("file.txt"), "file")
        Files.createLink(dir.resolve("twin.txt"), file)

        assertTrue(isSameDirectoryEntry(file, dir.resolve("file.txt")))
    }
}
