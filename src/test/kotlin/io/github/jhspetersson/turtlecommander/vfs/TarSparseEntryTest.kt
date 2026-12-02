package io.github.jhspetersson.turtlecommander.vfs

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class TarSparseEntryTest {

    private lateinit var tempDir: Path
    private var vfs: TarVirtualFileSystem? = null

    private val realSize = 1024L * 1024 + 9

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("turtle-test-tar-sparse-")
    }

    @After
    fun tearDown() {
        vfs?.close()
        tempDir.toFile().deleteRecursively()
    }

    private fun fixture(name: String): Path {
        val target = tempDir.resolve(name)
        javaClass.getResourceAsStream("/vfs/tar/$name")!!.use { Files.copy(it, target) }
        return target
    }

    private fun open(archive: Path) = TarVirtualFileSystem(
        archive,
        inputStreamFactory = { Files.newInputStream(it) },
        outputStreamFactory = { Files.newOutputStream(it) },
    ).also { vfs = it }

    private fun listedWithRealSize(name: String) {
        val opened = open(fixture(name))
        assertEquals(realSize, Files.size(opened.root.resolve("sparse.bin")))
    }

    private fun readingDoesNotRewrite(name: String) {
        val archive = fixture(name)
        val before = Files.readAllBytes(archive)
        val opened = open(archive)
        val entry = opened.root.resolve("sparse.bin")
        opened.materialize(entry)
        val content = Files.readAllBytes(entry)
        assertEquals(realSize, content.size.toLong())
        assertEquals("tail-data", String(content, content.size - 9, 9))

        opened.flush()

        assertArrayEquals(before, Files.readAllBytes(archive))
    }

    @Test
    fun `gnu sparse entry is listed with its real size`() = listedWithRealSize("gnu-sparse.tar")

    @Test
    fun `pax sparse entry is listed with its real size`() = listedWithRealSize("pax-sparse.tar")

    @Test
    fun `reading a gnu sparse entry does not rewrite the archive`() = readingDoesNotRewrite("gnu-sparse.tar")

    @Test
    fun `reading a pax sparse entry does not rewrite the archive`() = readingDoesNotRewrite("pax-sparse.tar")
}
