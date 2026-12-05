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
}
