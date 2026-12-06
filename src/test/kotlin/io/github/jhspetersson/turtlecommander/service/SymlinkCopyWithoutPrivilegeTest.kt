package io.github.jhspetersson.turtlecommander.service

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class SymlinkCopyWithoutPrivilegeTest {

    private lateinit var dir: Path
    private lateinit var link: Path

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("symlink-copy-")
        Files.writeString(dir.resolve("real.txt"), "real")
        link = dir.resolve("link.txt")
        val created = runCatching { Files.createSymbolicLink(link, Path.of("real.txt")) }
        assumeTrue("symlinks not creatable here: ${created.exceptionOrNull()?.message}", created.isSuccess)
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `a link that can be created can also be copied as a link`() {
        val target = dir.resolve("copy.txt")

        copyPreservingAttributes(link, target, replaceExisting = false, nofollow = true)

        assertTrue(Files.isSymbolicLink(target))
        assertEquals("real.txt", Files.readSymbolicLink(target).toString())
    }

    @Test
    fun `a link copied over an existing file replaces it`() {
        val target = dir.resolve("copy.txt")
        Files.writeString(target, "old")

        copyPreservingAttributes(link, target, replaceExisting = true, nofollow = true)

        assertTrue(Files.isSymbolicLink(target))
        assertEquals("real.txt", Files.readSymbolicLink(target).toString())
    }

    @Test
    fun `a link replaces a file whose name is close to the length limit`() {
        val target = dir.resolve("n".repeat(246) + ".txt")
        Files.writeString(target, "old")

        copyPreservingAttributes(link, target, replaceExisting = true, nofollow = true)

        assertTrue(Files.isSymbolicLink(target))
    }

    @Test
    fun `a relative link to a folder copied before the folder still leads into it`() {
        val source = Files.createDirectories(dir.resolve("from"))
        Files.writeString(Files.createDirectories(source.resolve("folder")).resolve("inside.txt"), "inside")
        val folderLink = source.resolve("to-folder")
        Files.createSymbolicLink(folderLink, Path.of("folder"))
        val destination = Files.createDirectories(dir.resolve("to"))

        copyPreservingAttributes(folderLink, destination.resolve("to-folder"), replaceExisting = false, nofollow = true)
        Files.writeString(Files.createDirectories(destination.resolve("folder")).resolve("inside.txt"), "inside")

        assertTrue(Files.isSymbolicLink(destination.resolve("to-folder")))
        assertEquals("folder", Files.readSymbolicLink(destination.resolve("to-folder")).toString())
        assertTrue(Files.isDirectory(destination.resolve("to-folder")))
        assertEquals("inside", Files.readString(destination.resolve("to-folder").resolve("inside.txt")))
        assertEquals(listOf("folder", "to-folder"), Files.list(destination).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
    }

    @Test
    fun `a relative link to a missing folder outside the copy keeps its kind and leaves nothing behind`() {
        val source = Files.createDirectories(dir.resolve("from"))
        Files.createDirectories(dir.resolve("from-sibling"))
        val folderLink = source.resolve("up")
        Files.createSymbolicLink(folderLink, Path.of("..").resolve("from-sibling").resolve("deep"))
        val destination = Files.createDirectories(dir.resolve("elsewhere").resolve("to"))

        copyPreservingAttributes(folderLink, destination.resolve("up"), replaceExisting = false, nofollow = true)

        assertTrue(Files.isSymbolicLink(destination.resolve("up")))
        assertEquals(listOf("to"), Files.list(dir.resolve("elsewhere")).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `a link to a folder keeps its kind when a file holds the folder's name at the destination`() {
        val source = Files.createDirectories(dir.resolve("from"))
        Files.writeString(Files.createDirectories(source.resolve("folder")).resolve("inside.txt"), "inside")
        val folderLink = source.resolve("to-folder")
        Files.createSymbolicLink(folderLink, Path.of("folder"))
        val destination = Files.createDirectories(dir.resolve("to"))
        Files.writeString(destination.resolve("folder"), "a file in the way")

        copyPreservingAttributes(folderLink, destination.resolve("to-folder"), replaceExisting = false, nofollow = true)

        assertEquals("a file in the way", Files.readString(destination.resolve("folder")))
        assertEquals(listOf("folder", "to-folder"), Files.list(destination).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
        Files.delete(destination.resolve("folder"))
        Files.writeString(Files.createDirectories(destination.resolve("folder")).resolve("inside.txt"), "inside")
        assertTrue(Files.isDirectory(destination.resolve("to-folder")))
        assertEquals("inside", Files.readString(destination.resolve("to-folder").resolve("inside.txt")))
    }

    @Test
    fun `a link to a folder two levels up keeps its kind and makes no folders there`() {
        val source = Files.createDirectories(dir.resolve("from").resolve("a").resolve("b"))
        Files.createDirectories(dir.resolve("from").resolve("shared"))
        val folderLink = source.resolve("up")
        Files.createSymbolicLink(folderLink, Path.of("..").resolve("..").resolve("shared"))
        val destination = Files.createDirectories(dir.resolve("to").resolve("a").resolve("b"))

        copyPreservingAttributes(folderLink, destination.resolve("up"), replaceExisting = false, nofollow = true)

        assertEquals(listOf("a"), Files.list(dir.resolve("to")).use { s -> s.map { it.fileName.toString() }.toList() })
        assertEquals(listOf("up"), Files.list(destination).use { s -> s.map { it.fileName.toString() }.toList() })
        Files.writeString(Files.createDirectories(dir.resolve("to").resolve("shared")).resolve("inside.txt"), "inside")
        assertTrue(Files.isDirectory(destination.resolve("up")))
    }

    @Test
    fun `a link to a file keeps its kind when a folder holds the file's name at the destination`() {
        val source = Files.createDirectories(dir.resolve("from"))
        Files.writeString(source.resolve("data"), "data")
        val fileLink = source.resolve("to-data")
        Files.createSymbolicLink(fileLink, Path.of("data"))
        val destination = Files.createDirectories(dir.resolve("to"))
        Files.createDirectories(destination.resolve("data"))

        copyPreservingAttributes(fileLink, destination.resolve("to-data"), replaceExisting = false, nofollow = true)

        assertEquals(listOf("data", "to-data"), Files.list(destination).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
        Files.delete(destination.resolve("data"))
        Files.writeString(destination.resolve("data"), "data")
        assertTrue(Files.isRegularFile(destination.resolve("to-data")))
        assertEquals("data", Files.readString(destination.resolve("to-data")))
    }

    @Test
    fun `a link with an absolute target keeps its kind whatever holds the target's name`() {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar != '/')
        val folder = Files.createDirectories(dir.resolve("abs-folder"))
        val folderLink = dir.resolve("abs-link")
        Files.createSymbolicLink(folderLink, folder)
        Files.delete(folder)
        Files.writeString(folder, "a file in the way")

        copyPreservingAttributes(folderLink, dir.resolve("abs-copy"), replaceExisting = false, nofollow = true)

        Files.delete(folder)
        Files.writeString(Files.createDirectories(folder).resolve("inside.txt"), "inside")
        assertTrue(Files.isDirectory(dir.resolve("abs-copy")))
        assertEquals("inside", Files.readString(dir.resolve("abs-copy").resolve("inside.txt")))
    }
}
