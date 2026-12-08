package io.github.jhspetersson.turtlecommander.operation

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.CancellationException

class DirectoryComparisonTest {

    private lateinit var tempDir: Path
    private lateinit var left: Path
    private lateinit var right: Path
    private val noon = 1_700_000_000_000L

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("turtle-test-compare-")
        left = Files.createDirectories(tempDir.resolve("left"))
        right = Files.createDirectories(tempDir.resolve("right"))
    }

    @After
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    private fun put(root: Path, name: String, text: String, millis: Long = noon): Path {
        val file = root.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
        Files.setLastModifiedTime(file, FileTime.fromMillis(millis))
        return file
    }

    private fun states(options: CompareOptions = CompareOptions()): Map<String, SyncState> =
        compareDirectories(left, right, options).items.associate { it.relativePath to it.state }

    @Test
    fun `a file on one side only is offered to the other side`() {
        put(left, "only-left.txt", "a")
        put(right, "only-right.txt", "b")

        val items = compareDirectories(left, right).items.associateBy { it.relativePath }

        assertEquals(SyncState.LEFT_ONLY, items.getValue("only-left.txt").state)
        assertEquals(SyncAction.COPY_TO_RIGHT, items.getValue("only-left.txt").defaultAction)
        assertNull(items.getValue("only-left.txt").right)
        assertEquals(SyncState.RIGHT_ONLY, items.getValue("only-right.txt").state)
        assertEquals(SyncAction.COPY_TO_LEFT, items.getValue("only-right.txt").defaultAction)
    }

    @Test
    fun `the same size and time is equal and gets no action`() {
        put(left, "same.txt", "abc")
        put(right, "same.txt", "xyz")

        val item = compareDirectories(left, right).items.single()

        assertEquals(SyncState.EQUAL, item.state)
        assertEquals(SyncAction.NONE, item.defaultAction)
    }

    @Test
    fun `the newer file wins`() {
        put(left, "a.txt", "new", noon + 60_000)
        put(right, "a.txt", "old", noon)
        put(left, "b.txt", "old", noon)
        put(right, "b.txt", "newer", noon + 60_000)

        val items = compareDirectories(left, right).items.associateBy { it.relativePath }

        assertEquals(SyncState.LEFT_NEWER, items.getValue("a.txt").state)
        assertEquals(SyncAction.COPY_TO_RIGHT, items.getValue("a.txt").defaultAction)
        assertEquals(SyncState.RIGHT_NEWER, items.getValue("b.txt").state)
        assertEquals(SyncAction.COPY_TO_LEFT, items.getValue("b.txt").defaultAction)
    }

    @Test
    fun `times within two seconds count as the same`() {
        put(left, "a.txt", "abc", noon + 1_500)
        put(right, "a.txt", "abc", noon)

        assertEquals(mapOf("a.txt" to SyncState.EQUAL), states())
    }

    @Test
    fun `the same time with another size is different and gets no action`() {
        put(left, "a.txt", "abc")
        put(right, "a.txt", "abcdef")

        val item = compareDirectories(left, right).items.single()

        assertEquals(SyncState.DIFFERENT, item.state)
        assertEquals(SyncAction.NONE, item.defaultAction)
    }

    @Test
    fun `subfolders are compared by relative path`() {
        put(left, "sub/deep/a.txt", "a")
        put(right, "sub/b.txt", "b")
        put(left, "top.txt", "t")
        put(right, "top.txt", "t")

        assertEquals(
            mapOf(
                "top.txt" to SyncState.EQUAL,
                "sub/b.txt" to SyncState.RIGHT_ONLY,
                "sub/deep/a.txt" to SyncState.LEFT_ONLY,
            ),
            states(),
        )
    }

    @Test
    fun `without subfolders only the top level is compared`() {
        put(left, "sub/a.txt", "a")
        put(left, "top.txt", "t")

        assertEquals(mapOf("top.txt" to SyncState.LEFT_ONLY), states(CompareOptions(subfolders = false)))
    }

    @Test
    fun `by content tells apart files of the same size and time`() {
        put(left, "same.txt", "abc")
        put(right, "same.txt", "abc")
        put(left, "differs.txt", "abc")
        put(right, "differs.txt", "xyz")

        assertEquals(
            mapOf("differs.txt" to SyncState.DIFFERENT, "same.txt" to SyncState.EQUAL),
            states(CompareOptions(byContent = true)),
        )
    }

    @Test
    fun `by content finds files equal although their times differ`() {
        put(left, "a.txt", "abc", noon + 60_000)
        put(right, "a.txt", "abc", noon)

        assertEquals(mapOf("a.txt" to SyncState.EQUAL), states(CompareOptions(byContent = true)))
    }

    @Test
    fun `by content still points at the newer file when the content differs`() {
        put(left, "a.txt", "abc", noon + 60_000)
        put(right, "a.txt", "xyz", noon)

        assertEquals(mapOf("a.txt" to SyncState.LEFT_NEWER), states(CompareOptions(byContent = true)))
    }

    @Test
    fun `ignoring the date leaves only the size`() {
        put(left, "same.txt", "abc", noon + 60_000)
        put(right, "same.txt", "abc", noon)
        put(left, "differs.txt", "abc", noon + 60_000)
        put(right, "differs.txt", "abcdef", noon)

        assertEquals(
            mapOf("differs.txt" to SyncState.DIFFERENT, "same.txt" to SyncState.EQUAL),
            states(CompareOptions(ignoreDate = true)),
        )
    }

    @Test
    fun `a file facing a folder of the same name is a conflict and is not descended into`() {
        put(left, "thing", "file")
        put(right, "thing/inner.txt", "inner")

        val item = compareDirectories(left, right).items.single()

        assertEquals("thing", item.relativePath)
        assertEquals(SyncState.CONFLICT, item.state)
        assertEquals(SyncAction.NONE, item.defaultAction)
    }

    @Test
    fun `names that differ only in case are matched when asked to fold case`() {
        put(left, "Readme.TXT", "abc")
        put(right, "readme.txt", "abc")

        val folded = compareDirectories(left, right, foldCase = true).items
        val exact = compareDirectories(left, right, foldCase = false).items

        assertEquals(listOf(SyncState.EQUAL), folded.map { it.state })
        assertEquals(setOf(SyncState.LEFT_ONLY, SyncState.RIGHT_ONLY), exact.map { it.state }.toSet())
    }

    @Test
    fun `empty folders produce nothing`() {
        Files.createDirectories(left.resolve("empty"))

        assertTrue(compareDirectories(left, right).items.isEmpty())
    }

    @Test
    fun `a link to a folder is not followed`() {
        val outside = Files.createDirectories(tempDir.resolve("outside"))
        put(outside, "far.txt", "far")
        val linked = runCatching { Files.createSymbolicLink(left.resolve("link"), outside) }.isSuccess
        assumeTrue("symbolic links are not available here", linked)

        assertTrue(compareDirectories(left, right).items.isEmpty())
    }

    @Test
    fun `a folder that cannot be listed is reported and skipped on both sides`() {
        put(right, "gone/a.txt", "a")
        put(right, "kept.txt", "k")

        val result = compareDirectories(left.resolve("missing"), right)

        assertTrue(result.items.isEmpty())
        assertEquals(1, result.problems.size)
    }

    @Test(expected = CancellationException::class)
    fun `the cancel check stops the walk`() {
        put(left, "a.txt", "a")

        compareDirectories(left, right) { throw CancellationException("stop") }
    }

    @Test
    fun `files come before subfolders and both are sorted by name`() {
        put(left, "b/x.txt", "x")
        put(left, "a/y.txt", "y")
        put(left, "Zed.txt", "z")
        put(left, "alpha.txt", "a")

        assertEquals(
            listOf("alpha.txt", "Zed.txt", "a/y.txt", "b/x.txt"),
            compareDirectories(left, right).items.map { it.relativePath },
        )
    }
}
