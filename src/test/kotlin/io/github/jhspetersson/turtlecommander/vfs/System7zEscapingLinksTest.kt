package io.github.jhspetersson.turtlecommander.vfs

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class System7zEscapingLinksTest {

    private lateinit var dir: Path
    private lateinit var into: Path
    private lateinit var outside: Path

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("system7z-links-").toRealPath()
        into = Files.createDirectories(dir.resolve("into"))
        outside = Files.createDirectories(dir.resolve("outside"))
        Files.writeString(outside.resolve("secret.txt"), "secret")
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun link(link: Path, target: Path): Path {
        Files.createDirectories(link.parent)
        assumeTrue("symbolic links are not available here", runCatching { Files.createSymbolicLink(link, target) }.isSuccess)
        return link
    }

    @Test
    fun `links that leave the extraction folder are removed and named`() {
        val up = link(into.resolve("sub/up"), Path.of("..", "..", "outside"))
        val absolute = link(into.resolve("abs"), outside)

        val removed = System7z.removeEscapingLinks(into)

        assertEquals(listOf("abs", "sub/up"), removed.sorted())
        assertFalse(Files.exists(up, LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(absolute, LinkOption.NOFOLLOW_LINKS))
        assertEquals("secret", Files.readString(outside.resolve("secret.txt")))
    }

    @Test
    fun `a link that stays inside is kept`() {
        Files.writeString(into.resolve("real.txt"), "real")
        val inside = link(into.resolve("sub/inside"), Path.of("..", "real.txt"))

        val removed = System7z.removeEscapingLinks(into)

        assertTrue(removed.isEmpty())
        assertEquals("real", Files.readString(inside))
    }

    @Test
    fun `a link that leaves through another link is removed too`() {
        link(into.resolve("door"), outside)
        val through = link(into.resolve("through"), Path.of("door", "secret.txt"))

        val removed = System7z.removeEscapingLinks(into)

        assertEquals(listOf("door", "through"), removed.sorted())
        assertFalse(Files.exists(through, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `a folder without links is left alone`() {
        Files.writeString(Files.createDirectories(into.resolve("a/b")).resolve("f.txt"), "f")

        assertTrue(System7z.removeEscapingLinks(into).isEmpty())
        assertEquals("f", Files.readString(into.resolve("a/b/f.txt")))
    }
}
