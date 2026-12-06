package io.github.jhspetersson.turtlecommander.service

import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystem
import io.github.jhspetersson.turtlecommander.vfs.ZipVirtualFileSystem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class KeptSourcesTest {

    private class FolderVfs(override val root: Path, override val storesEmptyDirectories: Boolean) : VirtualFileSystem {
        override val archivePath: Path = root.resolveSibling("folder.fake")
        override suspend fun listFiles(directory: Path): List<FileEntry> = emptyList()
        override fun isRoot(path: Path): Boolean = path == root
        override fun getPath(relativePath: String): Path = root.resolve(relativePath)
        override fun flush() {}
        override suspend fun renameFile(source: Path, newName: String): Path = source
        override fun close() {}
    }

    private lateinit var dir: Path
    private lateinit var sources: Path
    private lateinit var archiveRoot: Path

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("kept-sources-")
        sources = Files.createDirectories(dir.resolve("sources"))
        archiveRoot = Files.createDirectories(dir.resolve("archive-root"))
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun attrs(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    private fun copyIn(kept: KeptSources, source: Path, target: Path, replaced: Boolean = false) {
        val before = attrs(source)
        Files.createDirectories(target.parent)
        Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        kept.copied(source, target, replaced, null, before)
    }

    @Test
    fun `a source whose copy was replaced by another source stays`() {
        val first = Files.writeString(Files.createDirectories(sources.resolve("a")).resolve("item.txt"), "first")
        val second = Files.writeString(Files.createDirectories(sources.resolve("b")).resolve("item.txt"), "second")
        val kept = KeptSources(FolderVfs(archiveRoot, storesEmptyDirectories = true))
        copyIn(kept, first, archiveRoot.resolve("item.txt"))
        copyIn(kept, second, archiveRoot.resolve("item.txt"), replaced = true)

        val left = kept.removeSources()

        assertEquals("first", Files.readString(first))
        assertFalse(Files.exists(second))
        assertEquals(listOf(first), left.map { it.first })
    }

    @Test
    fun `a source that changed after it was copied stays`() {
        val changed = Files.writeString(sources.resolve("changed.txt"), "before")
        val same = Files.writeString(sources.resolve("same.txt"), "same")
        val kept = KeptSources(FolderVfs(archiveRoot, storesEmptyDirectories = true))
        copyIn(kept, changed, archiveRoot.resolve("changed.txt"))
        copyIn(kept, same, archiveRoot.resolve("same.txt"))
        Files.writeString(changed, "edited meanwhile")
        Files.setLastModifiedTime(changed, FileTime.fromMillis(Files.getLastModifiedTime(changed).toMillis() + 5_000))

        val left = kept.removeSources()

        assertEquals("edited meanwhile", Files.readString(changed))
        assertFalse(Files.exists(same))
        assertEquals(listOf(changed), left.map { it.first })
    }

    @Test
    fun `an empty folder stays when the archive cannot store it`() {
        val holder = Files.createDirectories(sources.resolve("holder"))
        val empty = Files.createDirectories(holder.resolve("empty"))
        val full = Files.createDirectories(holder.resolve("full"))
        val file = Files.writeString(full.resolve("f.txt"), "f")
        val kept = KeptSources(FolderVfs(archiveRoot, storesEmptyDirectories = false))
        Files.createDirectories(archiveRoot.resolve("holder").resolve("empty"))
        copyIn(kept, file, archiveRoot.resolve("holder").resolve("full").resolve("f.txt"))
        kept.emptied(empty, archiveRoot.resolve("holder").resolve("empty"))
        kept.emptied(full, archiveRoot.resolve("holder").resolve("full"))
        kept.emptied(holder, archiveRoot.resolve("holder"))

        val left = kept.removeSources()

        assertTrue(Files.isDirectory(empty))
        assertFalse(Files.exists(full))
        assertEquals(listOf(empty), left.map { it.first })
    }

    @Test
    fun `an empty folder goes when the archive stores it`() {
        val empty = Files.createDirectories(sources.resolve("empty"))
        val kept = KeptSources(FolderVfs(archiveRoot, storesEmptyDirectories = true))
        Files.createDirectories(archiveRoot.resolve("empty"))
        kept.emptied(empty, archiveRoot.resolve("empty"))

        assertEquals(emptyList<Path>(), kept.removeSources().map { it.first })
        assertFalse(Files.exists(empty))
    }

    @Test
    fun `copies are taken back out of a zip that was reopened by its own save`() {
        val zip = dir.resolve("inner.zip")
        ZipOutputStream(Files.newOutputStream(zip)).use { out ->
            out.putNextEntry(ZipEntry("old.txt"))
            out.write("original".toByteArray())
            out.closeEntry()
        }
        val incoming = Files.writeString(sources.resolve("old.txt"), "incoming")
        val added = Files.writeString(sources.resolve("new.txt"), "new")
        ZipVirtualFileSystem(zip).use { vfs ->
            val kept = KeptSources(vfs)
            val oldTarget = vfs.root.resolve("old.txt")
            val backup = kept.backUp(oldTarget)
            val before = attrs(incoming)
            Files.copy(incoming, oldTarget, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            kept.copied(incoming, oldTarget, true, backup, before)
            val addedBefore = attrs(added)
            Files.copy(added, vfs.root.resolve("new.txt"))
            kept.copied(added, vfs.root.resolve("new.txt"), false, null, addedBefore)
            vfs.flush()

            kept.removeCopies()
            vfs.flush()
        }

        ZipFile(zip.toFile()).use { file ->
            assertEquals(listOf("old.txt"), file.entries().asSequence().map { it.name }.toList())
            assertEquals("original", String(file.getInputStream(file.getEntry("old.txt")).readAllBytes()))
        }
        assertEquals("incoming", Files.readString(incoming))
    }

    @Test
    fun `sources whose names differ only by case do not both go when the archive folder ignores case`() {
        Files.writeString(archiveRoot.resolve("probe"), "p")
        org.junit.Assume.assumeTrue(Files.exists(archiveRoot.resolve("PROBE")))
        Files.delete(archiveRoot.resolve("probe"))
        val first = Files.writeString(Files.createDirectories(sources.resolve("a")).resolve("item.txt"), "first")
        val second = Files.writeString(Files.createDirectories(sources.resolve("b")).resolve("ITEM.txt"), "second")
        val kept = KeptSources(FolderVfs(archiveRoot, storesEmptyDirectories = true))
        copyIn(kept, first, archiveRoot.resolve("item.txt"))
        copyIn(kept, second, archiveRoot.resolve("ITEM.txt"), replaced = true)

        val left = kept.removeSources()

        assertEquals("first", Files.readString(first))
        assertFalse(Files.exists(second))
        assertEquals(listOf(first), left.map { it.first })
    }

    @Test
    fun `a failed move of two names that differ only by case leaves nothing behind`() {
        Files.writeString(archiveRoot.resolve("probe"), "p")
        org.junit.Assume.assumeTrue(Files.exists(archiveRoot.resolve("PROBE")))
        Files.delete(archiveRoot.resolve("probe"))
        val first = Files.writeString(Files.createDirectories(sources.resolve("a")).resolve("item.txt"), "first")
        val second = Files.writeString(Files.createDirectories(sources.resolve("b")).resolve("ITEM.txt"), "second")
        val kept = KeptSources(FolderVfs(archiveRoot, storesEmptyDirectories = true))
        copyIn(kept, first, archiveRoot.resolve("item.txt"))
        copyIn(kept, second, archiveRoot.resolve("ITEM.txt"), replaced = true)

        kept.removeCopies()

        assertEquals(0L, Files.list(archiveRoot).use { it.count() })
    }

    @Test
    fun `a source edited without a change of size or time stays`() {
        val edited = Files.writeString(sources.resolve("edited.txt"), "before")
        val kept = KeptSources(FolderVfs(archiveRoot, storesEmptyDirectories = true))
        copyIn(kept, edited, archiveRoot.resolve("edited.txt"))
        val stamp = Files.getLastModifiedTime(edited)
        Files.writeString(edited, "AFTER!")
        Files.setLastModifiedTime(edited, stamp)

        val left = kept.removeSources()

        assertEquals("AFTER!", Files.readString(edited))
        assertEquals(listOf(edited), left.map { it.first })
    }

    @Test
    fun `a link replaced by a moved file is back after a failed save`() {
        Files.writeString(archiveRoot.resolve("real.txt"), "real")
        val link = archiveRoot.resolve("link.txt")
        val created = runCatching { Files.createSymbolicLink(link, Path.of("real.txt")) }
        org.junit.Assume.assumeTrue(created.isSuccess)
        val incoming = Files.writeString(sources.resolve("link.txt"), "incoming")
        val kept = KeptSources(FolderVfs(archiveRoot, storesEmptyDirectories = true))
        val backup = kept.backUp(link)
        val before = attrs(incoming)
        Files.delete(link)
        Files.copy(incoming, link)
        kept.copied(incoming, link, true, backup, before)

        kept.removeCopies()

        assertTrue(Files.isSymbolicLink(link))
        assertEquals("real.txt", Files.readSymbolicLink(link).toString())
        assertEquals("incoming", Files.readString(incoming))
    }

    @Test
    fun `a source above the compare limit is judged by size and time alone`() {
        val large = Files.writeString(sources.resolve("large.bin"), "0123456789")
        val small = Files.writeString(sources.resolve("small.bin"), "0123")
        val kept = KeptSources(FolderVfs(archiveRoot, storesEmptyDirectories = true), compareUpToBytes = 5)
        copyIn(kept, large, archiveRoot.resolve("large.bin"))
        copyIn(kept, small, archiveRoot.resolve("small.bin"))
        for (file in listOf(large, small)) {
            val stamp = Files.getLastModifiedTime(file)
            Files.writeString(file, Files.readString(file).reversed())
            Files.setLastModifiedTime(file, stamp)
        }

        val left = kept.removeSources()

        assertFalse(Files.exists(large))
        assertEquals("3210", Files.readString(small))
        assertEquals(listOf(small), left.map { it.first })
    }
}
