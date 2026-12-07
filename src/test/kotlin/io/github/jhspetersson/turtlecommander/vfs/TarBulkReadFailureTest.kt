package io.github.jhspetersson.turtlecommander.vfs

import io.github.jhspetersson.turtlecommander.tarBytes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class TarBulkReadFailureTest {

    private val tempPaths = mutableListOf<Path>()
    private val opened = mutableListOf<VirtualFileSystem>()

    @After
    fun cleanup() {
        opened.forEach { runCatching { it.close() } }
        tempPaths.forEach { runCatching { it.toFile().deleteRecursively() } }
    }

    private fun tarOf(vararg entries: Pair<String, String>): Path {
        val path = Files.createTempFile("tar-stale-", ".tar")
        tempPaths.add(path)
        Files.write(path, tarBytes(*entries.map { it.first to it.second.toByteArray() }.toTypedArray()))
        return path
    }

    private fun open(path: Path, factory: (Path) -> java.io.InputStream = { Files.newInputStream(it) }): TarVirtualFileSystem =
        TarVirtualFileSystem(path, inputStreamFactory = factory, outputStreamFactory = { Files.newOutputStream(it) })
            .also { opened.add(it) }

    @Test
    fun `bulk read failure is reported to a caller that goes on to move the files`() {
        var fail = false
        val path = tarOf("dir/a.txt" to "aaa", "dir/b.txt" to "bbb")
        val vfs = open(path) { if (fail) throw IOException("simulated read failure") else Files.newInputStream(it) }
        val files = listOf(vfs.root.resolve("dir/a.txt"), vfs.root.resolve("dir/b.txt"))

        fail = true
        val thrown = runCatching { vfs.materializeAll(files) }.exceptionOrNull()

        assertNotNull("a failed bulk read must not look like success", thrown)
        fail = false
        vfs.materializeAll(files)
        assertEquals("aaa", Files.readString(files[0]))
        assertEquals("bbb", Files.readString(files[1]))
    }

    @Test
    fun `folder is not moved inside the archive when its files cannot be read`() {
        var fail = false
        val path = tarOf("dir/a.txt" to "aaa")
        val vfs = open(path) { if (fail) throw IOException("simulated read failure") else Files.newInputStream(it) }

        fail = true
        val thrown = runCatching { vfs.moveEntry(vfs.root.resolve("dir"), vfs.root.resolve("moved")) }.exceptionOrNull()
        fail = false

        assertNotNull(thrown)
        assertTrue(Files.isDirectory(vfs.root.resolve("dir")))
        vfs.materialize(vfs.root.resolve("dir/a.txt"))
        assertEquals("aaa", Files.readString(vfs.root.resolve("dir/a.txt")))
    }

    @Test
    fun `cancellable bulk read stays best effort`() {
        var fail = false
        val path = tarOf("a.txt" to "aaa")
        val vfs = open(path) { if (fail) throw IOException("simulated read failure") else Files.newInputStream(it) }

        fail = true
        vfs.materializeAllUnlessCancelled(listOf(vfs.root.resolve("a.txt"))) { false }
        fail = false

        vfs.materialize(vfs.root.resolve("a.txt"))
        assertEquals("aaa", Files.readString(vfs.root.resolve("a.txt")))
    }
}
