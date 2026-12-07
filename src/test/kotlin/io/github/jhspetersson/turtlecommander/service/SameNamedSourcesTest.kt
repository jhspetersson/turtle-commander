package io.github.jhspetersson.turtlecommander.service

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

class SameNamedSourcesTest {

    private lateinit var dir: Path
    private lateinit var to: Path

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("same-named-")
        to = Files.createDirectories(dir.resolve("to"))
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun newService() = FileOperationService(CoroutineScope(Dispatchers.Unconfined))

    private fun file(relative: String, content: String): Path {
        val path = dir.resolve(relative)
        Files.createDirectories(path.parent)
        return Files.writeString(path, content)
    }

    private fun move(sources: List<Path>): List<Path> = runBlocking {
        val errors = mutableListOf<Path>()
        newService().moveFilesWithProgress(
            sources = sources,
            destination = to,
            initialPolicy = OverwritePolicy.OVERWRITE_ALL,
            onProgress = { _, _ -> },
            onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
            onError = { path, _ -> errors.add(path) },
            isCancelled = { false },
        )
        errors
    }

    private fun copy(sources: List<Path>): List<Path> = runBlocking {
        val errors = mutableListOf<Path>()
        newService().copyFilesWithProgress(
            sources = sources,
            destination = to,
            initialPolicy = OverwritePolicy.OVERWRITE_ALL,
            onProgress = { _, _ -> },
            onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
            onError = { path, _ -> errors.add(path) },
            isCancelled = { false },
        )
        errors
    }

    @Test
    fun `second of two same-named files in one move stays where it was`() {
        val first = file("a/x.txt", "from a")
        val second = file("b/x.txt", "from b")

        val errors = move(listOf(first, second))

        assertEquals(listOf(second), errors)
        assertEquals("from a", Files.readString(to.resolve("x.txt")))
        assertEquals("from b", Files.readString(second))
    }

    @Test
    fun `files of two same-named folders in one move do not replace each other`() {
        file("a/sub/x.txt", "from a")
        file("a/sub/only-a.txt", "a")
        val second = file("b/sub/x.txt", "from b")
        file("b/sub/only-b.txt", "b")

        val errors = move(listOf(dir.resolve("a/sub"), dir.resolve("b/sub")))

        assertEquals(listOf(second), errors)
        assertEquals("from a", Files.readString(to.resolve("sub/x.txt")))
        assertEquals("a", Files.readString(to.resolve("sub/only-a.txt")))
        assertEquals("b", Files.readString(to.resolve("sub/only-b.txt")))
        assertEquals("from b", Files.readString(second))
    }

    @Test
    fun `second of two same-named files in one copy is reported instead of winning`() {
        val first = file("a/x.txt", "from a")
        val second = file("b/x.txt", "from b")

        val errors = copy(listOf(first, second))

        assertEquals(listOf(second), errors)
        assertEquals("from a", Files.readString(to.resolve("x.txt")))
    }

    @Test
    fun `a file already in the destination is still replaced by the policy`() {
        Files.writeString(to.resolve("x.txt"), "old")
        val source = file("a/x.txt", "from a")

        val errors = move(listOf(source))

        assertTrue(errors.isEmpty())
        assertEquals("from a", Files.readString(to.resolve("x.txt")))
    }
}
