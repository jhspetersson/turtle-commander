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

class TarRewrittenArchiveTest {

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
    fun `entry is not read from an archive that another program rewrote`() {
        val path = tarOf("a.txt" to "aaa", "b.txt" to "bbb")
        val vfs = open(path)
        val file = vfs.root.resolve("b.txt")
        Files.write(path, tarBytes("zzz-first.txt" to "something else".toByteArray(), "x.txt" to "xxx".toByteArray(), "b.txt" to "bbb".toByteArray()))

        val thrown = runCatching { vfs.materialize(file) }.exceptionOrNull()

        assertNotNull("reading by position from a rewritten archive must be refused", thrown)
        assertTrue(thrown is IOException)
        assertFalse("xxx" == Files.readString(file))
    }

    @Test
    fun `repack does not fill entries from an archive that another program rewrote`() {
        val path = tarOf("a.txt" to "aaa", "b.txt" to "bbb")
        val vfs = open(path)
        val rewritten = tarBytes("b.txt" to "other b".toByteArray(), "a.txt" to "other a".toByteArray(), "c.txt" to "c".toByteArray())
        Files.write(path, rewritten)
        Files.writeString(vfs.root.resolve("new.txt"), "new")

        val thrown = runCatching { vfs.flush() }.exceptionOrNull()

        assertNotNull(thrown)
        assertTrue(Files.readAllBytes(path).contentEquals(rewritten))
    }
}
