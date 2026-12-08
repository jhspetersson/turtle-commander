package io.github.jhspetersson.turtlecommander.service

import io.github.jhspetersson.turtlecommander.operation.SyncAction
import io.github.jhspetersson.turtlecommander.operation.SyncCopy
import io.github.jhspetersson.turtlecommander.operation.SyncItem
import io.github.jhspetersson.turtlecommander.operation.compareDirectories
import io.github.jhspetersson.turtlecommander.operation.resolveRelative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

class CopyComparedFilesTest {

    private lateinit var dir: Path
    private lateinit var left: Path
    private lateinit var right: Path
    private val noon = 1_700_000_000_000L

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("copy-compared-")
        left = Files.createDirectories(dir.resolve("left"))
        right = Files.createDirectories(dir.resolve("right"))
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun put(root: Path, name: String, text: String, millis: Long = noon): Path {
        val file = root.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
        Files.setLastModifiedTime(file, FileTime.fromMillis(millis))
        return file
    }

    private fun planned(item: SyncItem): SyncCopy? = when (item.defaultAction) {
        SyncAction.COPY_TO_RIGHT -> SyncCopy(item.left!!, item.right?.path ?: resolveRelative(right, item.relativePath), item.right)
        SyncAction.COPY_TO_LEFT -> SyncCopy(item.right!!, item.left?.path ?: resolveRelative(left, item.relativePath), item.left)
        SyncAction.NONE -> null
    }

    private fun plan(): List<SyncCopy> = compareDirectories(left, right).items.mapNotNull { planned(it) }

    private fun run(copies: List<SyncCopy>): List<String> = runBlocking {
        val errors = mutableListOf<String>()
        FileOperationService(CoroutineScope(Dispatchers.Unconfined)).copyComparedFilesWithProgress(
            copies = copies,
            roots = listOf(left, right),
            onProgress = { _, _ -> },
            onError = { path, error -> errors.add("${path.fileName}: ${error.message}") },
            isCancelled = { false },
        )
        errors
    }

    @Test
    fun `both folders hold the same files afterwards and compare as equal`() {
        put(left, "sub/deep/new-left.txt", "from left")
        put(right, "other/new-right.txt", "from right")
        put(left, "both.txt", "newer", noon + 60_000)
        put(right, "both.txt", "old")

        val errors = run(plan())

        assertEquals(emptyList<String>(), errors)
        assertEquals("from left", Files.readString(right.resolve("sub/deep/new-left.txt")))
        assertEquals("from right", Files.readString(left.resolve("other/new-right.txt")))
        assertEquals("newer", Files.readString(right.resolve("both.txt")))
        assertTrue(plan().isEmpty())
    }

    @Test
    fun `a source changed since the comparison is not copied`() {
        put(left, "a.txt", "compared")
        val copies = plan()
        put(left, "a.txt", "changed afterwards", noon + 120_000)

        val errors = run(copies)

        assertEquals(1, errors.size)
        assertTrue(errors.single(), errors.single().contains("changed since"))
        assertFalse(Files.exists(right.resolve("a.txt")))
    }

    @Test
    fun `a target changed since the comparison is not overwritten`() {
        put(left, "a.txt", "newer", noon + 60_000)
        put(right, "a.txt", "old")
        val copies = plan()
        put(right, "a.txt", "edited meanwhile", noon + 120_000)

        val errors = run(copies)

        assertEquals(1, errors.size)
        assertEquals("edited meanwhile", Files.readString(right.resolve("a.txt")))
    }

    @Test
    fun `a target that appeared since the comparison is not overwritten`() {
        put(left, "a.txt", "left")
        val copies = plan()
        put(right, "a.txt", "appeared")

        val errors = run(copies)

        assertEquals(1, errors.size)
        assertEquals("appeared", Files.readString(right.resolve("a.txt")))
    }

    @Test
    fun `one failure does not stop the rest`() {
        put(left, "a.txt", "a")
        put(left, "b.txt", "b")
        val copies = plan()
        Files.delete(left.resolve("a.txt"))

        val errors = run(copies)

        assertEquals(1, errors.size)
        assertEquals("b", Files.readString(right.resolve("b.txt")))
    }
}
