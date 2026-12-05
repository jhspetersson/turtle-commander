package io.github.jhspetersson.turtlecommander.service

import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

class ArchiveServicePackCanceledEarlyTest {

    private class CountingVfs(override val root: Path) : VirtualFileSystem {
        val reads = AtomicInteger()
        override val archivePath: Path = root.resolveSibling("counting.fake")
        override suspend fun listFiles(directory: Path): List<FileEntry> = emptyList()
        override fun isRoot(path: Path): Boolean = path == root
        override fun getPath(relativePath: String): Path = root.resolve(relativePath)
        override fun flush() {}
        override suspend fun renameFile(source: Path, newName: String): Path = source
        override fun close() {}
        override fun materialize(path: Path) {
            reads.incrementAndGet()
        }
        override fun materializeAll(paths: Collection<Path>) {
            reads.addAndGet(paths.size)
        }
    }

    private lateinit var dir: Path
    private lateinit var vfs: CountingVfs

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("pack-canceled-early-")
        vfs = CountingVfs(Files.createDirectories(dir.resolve("root")))
        Files.writeString(Files.createDirectories(vfs.root.resolve("folder")).resolve("a.txt"), "a")
        OpenVfsRegistry.register(vfs)
    }

    @After
    fun tearDown() {
        OpenVfsRegistry.unregister(vfs)
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `a zip pack that is already canceled reads nothing from the source archive`() {
        val archive = dir.resolve("out.zip")

        val packed = runBlocking {
            ArchiveService().packZip(archive, listOf(vfs.root.resolve("folder")), false, { _, _ -> }, { _, _ -> }, { true })
        }

        assertEquals(0, packed)
        assertEquals(0, vfs.reads.get())
        assertFalse(Files.exists(archive))
    }

    @Test
    fun `a tar gz pack that is already canceled reads nothing from the source archive`() {
        val archive = dir.resolve("out.tar.gz")

        val packed = runBlocking {
            ArchiveService().packTarGz(archive, listOf(vfs.root.resolve("folder")), { _, _ -> }, { _, _ -> }, { true })
        }

        assertEquals(0, packed)
        assertEquals(0, vfs.reads.get())
        assertFalse(Files.exists(archive))
    }
}
