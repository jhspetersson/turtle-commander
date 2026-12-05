package io.github.jhspetersson.turtlecommander.vfs

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class TarMaterializeCanceledTest {

    private lateinit var dir: Path
    private lateinit var archive: Path
    private val big = ByteArray(1024 * 1024) { (it % 251 + 1).toByte() }
    private val small = "small".toByteArray()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("tar-materialize-canceled-")
        archive = dir.resolve("data.tar")
        TarArchiveOutputStream(Files.newOutputStream(archive)).use { out ->
            for ((name, bytes) in listOf("big.bin" to big, "small.txt" to small)) {
                val entry = TarArchiveEntry(name)
                entry.size = bytes.size.toLong()
                out.putArchiveEntry(entry)
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun open() = TarVirtualFileSystem(archive, Files::newInputStream, Files::newOutputStream)

    private fun names(root: Path): List<String> =
        Files.list(root).use { stream -> stream.map { it.fileName.toString() }.sorted().toList() }

    @Test
    fun `a bulk read that is already canceled fills nothing and can be repeated`() {
        open().use { vfs ->
            val paths = listOf(vfs.root.resolve("big.bin"), vfs.root.resolve("small.txt"))

            OpenVfsRegistry.materializeAllIfNeeded(paths) { true }

            assertTrue(Files.readAllBytes(paths[0]).all { it == 0.toByte() })
            assertTrue(Files.readAllBytes(paths[1]).all { it == 0.toByte() })
            OpenVfsRegistry.materializeAllIfNeeded(paths)
            assertArrayEquals(big, Files.readAllBytes(paths[0]))
            assertArrayEquals(small, Files.readAllBytes(paths[1]))
        }
    }

    @Test
    fun `a cancel in the middle of an entry stops the read and leaves the entry unread`() {
        open().use { vfs ->
            val paths = listOf(vfs.root.resolve("big.bin"), vfs.root.resolve("small.txt"))
            var polls = 0

            OpenVfsRegistry.materializeAllIfNeeded(paths) { polls++ >= 4 }

            assertTrue("the read must stop soon after the cancel, polled $polls times", polls < 12)
            assertTrue(Files.readAllBytes(paths[0]).all { it == 0.toByte() })
            assertEquals(listOf("big.bin", "small.txt"), names(vfs.root))
            OpenVfsRegistry.materializeAllIfNeeded(paths)
            assertArrayEquals(big, Files.readAllBytes(paths[0]))
            assertArrayEquals(small, Files.readAllBytes(paths[1]))
        }
    }
}
