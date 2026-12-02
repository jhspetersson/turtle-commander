package io.github.jhspetersson.turtlecommander.service

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

class ArchiveServicePackZipSymlinkTest {

    private lateinit var dir: Path
    private lateinit var root: Path
    private val errors = mutableListOf<Path>()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("pack-zip-symlink-")
        root = Files.createDirectories(dir.resolve("tree"))
        Files.writeString(root.resolve("plain.txt"), "plain")
        Files.createDirectories(dir.resolve("outside/deeper"))
        Files.writeString(dir.resolve("outside/b.txt"), "from outside")
        Files.writeString(dir.resolve("outside/deeper/c.txt"), "deeper")
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun symlink(link: Path, target: Path) {
        val created = runCatching { Files.createSymbolicLink(link, target) }
        assumeTrue("symlinks not creatable here: ${created.exceptionOrNull()?.message}", created.isSuccess)
    }

    private fun packZip(archive: Path): Int = runBlocking {
        ArchiveService().packZip(
            archive,
            listOf(root),
            appendToExisting = false,
            onProgress = { _, _ -> },
            onError = { path, _ -> errors.add(path) },
            isCancelled = { false },
        )
    }

    private fun contents(archive: Path): Map<String, String> =
        ZipFile(archive.toFile()).use { zip ->
            zip.entries().asSequence().filter { !it.isDirectory }
                .associate { it.name to String(zip.getInputStream(it).readAllBytes()) }
        }

    @Test
    fun `a directory symlink is packed with the files it leads to`() {
        symlink(root.resolve("dir-link"), dir.resolve("outside"))
        val archive = dir.resolve("out.zip")

        val packed = packZip(archive)

        assertEquals(emptyList<Path>(), errors)
        assertEquals(
            mapOf(
                "tree/plain.txt" to "plain",
                "tree/dir-link/b.txt" to "from outside",
                "tree/dir-link/deeper/c.txt" to "deeper",
            ),
            contents(archive),
        )
        assertEquals(3, packed)
    }

    @Test
    fun `a directory symlink back into the packed tree is reported and not followed`() {
        Files.createDirectories(root.resolve("sub"))
        Files.writeString(root.resolve("sub/inner.txt"), "inner")
        symlink(root.resolve("sub/loop"), root)
        val archive = dir.resolve("out.zip")

        val packed = packZip(archive)

        assertEquals(listOf(root.resolve("sub/loop")), errors)
        assertEquals(mapOf("tree/plain.txt" to "plain", "tree/sub/inner.txt" to "inner"), contents(archive))
        assertEquals(2, packed)
        assertFalse(contents(archive).keys.any { it.startsWith("tree/sub/loop") })
        assertTrue(Files.isSymbolicLink(root.resolve("sub/loop")))
    }
}
