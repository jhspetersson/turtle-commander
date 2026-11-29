package io.github.jhspetersson.turtlecommander.operation

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class FileTimestampsTest {

    private lateinit var dir: Path
    private val then = FileTime.from(Instant.parse("2001-02-03T04:05:06Z"))
    private val later = FileTime.from(Instant.parse("2010-11-12T13:14:16Z"))

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("file-timestamps-")
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun file(name: String): Path {
        val path = dir.resolve(name)
        Files.createDirectories(path.parent)
        return Files.writeString(path, "x")
    }

    @Test
    fun `text round-trips through the editing format`() {
        assertEquals("2001-02-03 04:05:06", FileTimestampsOperation.format(then, ZoneOffset.UTC))
        assertEquals(then, FileTimestampsOperation.parse(" 2001-02-03 04:05:06 ", ZoneOffset.UTC))
        assertEquals(
            Instant.parse("2001-02-03T02:05:06Z"),
            FileTimestampsOperation.parse("2001-02-03 04:05:06", ZoneId.of("+02:00"))!!.toInstant(),
        )
    }

    @Test
    fun `text that is not a real date and time is rejected`() {
        for (text in listOf("", "2001-02-03", "2001-02-30 04:05:06", "2001-13-01 00:00:00", "2001-02-03 24:00:00", "yesterday")) {
            assertNull(text, FileTimestampsOperation.parse(text, ZoneOffset.UTC))
        }
    }

    @Test
    fun `only the chosen times change`() {
        val path = file("a.txt")
        FileTimestampsOperation.apply(path, FileTimestamps(modified = then, accessed = then))
        val before = FileTimestampsOperation.read(path)

        FileTimestampsOperation.apply(path, FileTimestamps(modified = later))

        val after = FileTimestampsOperation.read(path)
        assertEquals(later, after.modified)
        assertEquals(before.accessed, after.accessed)
        assertEquals(before.created, after.created)
    }

    @Test
    fun `the access time is changed on its own`() {
        val path = file("a.txt")
        FileTimestampsOperation.apply(path, FileTimestamps(modified = then))

        FileTimestampsOperation.apply(path, FileTimestamps(accessed = later))

        val after = FileTimestampsOperation.read(path)
        assertEquals(later, after.accessed)
        assertEquals(then, after.modified)
    }

    @Test
    fun `the creation time is changed where the system keeps one`() {
        assumeTrue(FileTimestampsOperation.creationTimeEditable(dir))
        val path = file("a.txt")

        FileTimestampsOperation.apply(path, FileTimestamps(created = then))

        assertEquals(then, FileTimestampsOperation.read(path).created)
    }

    @Test
    fun `the creation time is editable on windows and macos only`() {
        assertTrue(FileTimestampsOperation.creationTimeEditable(dir, "Windows 11"))
        assertTrue(FileTimestampsOperation.creationTimeEditable(dir, "Mac OS X"))
        assertFalse(FileTimestampsOperation.creationTimeEditable(dir, "Linux"))
    }

    @Test
    fun `a directory gets its own times`() {
        val sub = Files.createDirectories(dir.resolve("sub"))

        FileTimestampsOperation.apply(sub, FileTimestamps(modified = then))

        assertEquals(then, FileTimestampsOperation.read(sub).modified)
    }

    @Test
    fun `a directory is one target unless its contents are asked for`() {
        val inner = file("sub/deep/a.txt")
        val sibling = file("sub/b.txt")
        val sub = dir.resolve("sub")

        assertEquals(listOf(sub), FileTimestampsOperation.targets(listOf(sub), includeContents = false))
        assertEquals(
            setOf(sub, sub.resolve("deep"), inner, sibling),
            FileTimestampsOperation.targets(listOf(sub), includeContents = true).toSet(),
        )
        assertEquals(
            setOf(inner, sibling),
            FileTimestampsOperation.targets(listOf(sub), includeContents = true, includeDirectories = false).toSet(),
        )
    }

    @Test
    fun `contents get the new time and the directory keeps it afterwards`() {
        val inner = file("sub/deep/a.txt")
        val sub = dir.resolve("sub")
        val errors = mutableListOf<Path>()

        val changed = FileTimestampsOperation.applyAll(
            FileTimestampsOperation.targets(listOf(sub), includeContents = true),
            FileTimestamps(modified = then),
        ) { path, _ -> errors.add(path) }

        assertEquals(3, changed)
        assertEquals(emptyList<Path>(), errors)
        for (path in listOf(sub, sub.resolve("deep"), inner)) {
            assertEquals(path.toString(), then, FileTimestampsOperation.read(path).modified)
        }
    }

    @Test
    fun `a missing file is reported and the rest are changed`() {
        val present = file("a.txt")
        val missing = dir.resolve("gone.txt")
        val errors = mutableListOf<Path>()

        val changed = FileTimestampsOperation.applyAll(listOf(missing, present), FileTimestamps(modified = then)) { path, _ ->
            errors.add(path)
        }

        assertEquals(1, changed)
        assertEquals(listOf(missing), errors)
        assertEquals(then, FileTimestampsOperation.read(present).modified)
    }
}
