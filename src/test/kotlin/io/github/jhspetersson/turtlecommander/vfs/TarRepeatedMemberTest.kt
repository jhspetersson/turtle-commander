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

class TarRepeatedMemberTest {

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
    fun `repeated member shows the newest body`() {
        val vfs = open(tarOf("a.txt" to "old", "b.txt" to "bee", "a.txt" to "newest"))
        val file = vfs.root.resolve("a.txt")

        vfs.materialize(file)

        assertEquals("newest", Files.readString(file))
        assertTrue("an archive with repeated members must not be rewritten", vfs.isReadOnly)
    }
}
