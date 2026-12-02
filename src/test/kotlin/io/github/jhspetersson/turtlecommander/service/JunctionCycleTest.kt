package io.github.jhspetersson.turtlecommander.service

import com.intellij.openapi.util.SystemInfo
import io.github.jhspetersson.turtlecommander.ui.walkDirectorySize
import io.github.jhspetersson.turtlecommander.util.countFiles
import io.github.jhspetersson.turtlecommander.util.walkDirectoryTotals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipFile

class JunctionCycleTest {

    private val service = FileOperationService(CoroutineScope(Dispatchers.Unconfined))
    private lateinit var root: Path
    private lateinit var first: Path
    private lateinit var second: Path

    @Before
    fun setUp() {
        assumeTrue("junctions exist only on Windows", SystemInfo.isWindows)
        root = Files.createTempDirectory("junction-cycle-")
        first = Files.createDirectory(root.resolve("first"))
        second = Files.createDirectory(root.resolve("second"))
        Files.writeString(first.resolve("a.txt"), "aaa")
        Files.writeString(second.resolve("b.txt"), "bbbbb")
        junction(first.resolve("j"), second)
        junction(second.resolve("k"), first)
    }

    @After
    fun tearDown() {
        if (!::root.isInitialized) return
        runCatching { deleteTreeWithoutFollowingJunctions(root) }
    }

    private fun junction(link: Path, target: Path) {
        val process = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
            .redirectErrorStream(true)
            .start()
        process.inputStream.readBytes()
        assumeTrue("mklink /J is not available on this host", process.waitFor() == 0)
    }

    private fun deleteTreeWithoutFollowingJunctions(top: Path) {
        if (!Files.exists(top, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(top, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isOther) {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    @Test
    fun `directory size goes once through two junctions that point at each other`() {
        assertEquals(8L, walkDirectorySize(first))
    }

    @Test
    fun `file count goes once through two junctions that point at each other`() {
        assertEquals(4, runBlocking { countFiles(listOf(first)) })
    }

    @Test
    fun `folder totals go once through two junctions that point at each other`() {
        val totals = walkDirectoryTotals(first)

        assertEquals(8L, totals.bytes)
        assertEquals(2L, totals.files)
        assertEquals(2L, totals.directories)
    }

    @Test
    fun `zip pack stores each file once`() {
        val archive = root.resolve("out.zip")
        val errors = mutableListOf<Path>()

        runBlocking {
            ArchiveService().packZip(
                archive,
                listOf(first),
                appendToExisting = false,
                onProgress = { _, _ -> },
                onError = { path, _ -> errors.add(path) },
                isCancelled = { false },
            )
        }

        val names = ZipFile(archive.toFile()).use { zip ->
            zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList().sorted()
        }
        assertEquals(listOf("first/a.txt", "first/j/b.txt"), names)
        assertEquals(emptyList<Path>(), errors)
    }

    @Test
    fun `moving a folder with a junction to itself into a zip copies its files once`() {
        val looped = Files.createDirectory(root.resolve("looped"))
        Files.writeString(looped.resolve("s.txt"), "s")
        junction(looped.resolve("self"), looped)
        val zipPath = root.resolve("target.zip")

        FileSystems.newFileSystem(zipPath, mapOf("create" to "true")).use { zip ->
            service.crossFileSystemMove(looped, zip.getPath("/looped"))
        }

        val names = ZipFile(zipPath.toFile()).use { zip ->
            zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
        }
        assertEquals(listOf("looped/s.txt"), names)
        assertFalse(Files.exists(looped, LinkOption.NOFOLLOW_LINKS))
    }
}
