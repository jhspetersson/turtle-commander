package io.github.jhspetersson.turtlecommander.service

import com.intellij.openapi.util.SystemInfo
import io.github.jhspetersson.turtlecommander.vfs.CompressedStreams
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

class ArchiveServicePackOwnOutputTest {

    private lateinit var dir: Path
    private lateinit var root: Path
    private lateinit var output: Path
    private var junction: Path? = null
    private val errors = mutableListOf<Path>()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("pack-own-output-")
        root = Files.createDirectories(dir.resolve("tree"))
        Files.writeString(root.resolve("plain.txt"), "plain")
        output = Files.createDirectories(dir.resolve("output"))
        Files.writeString(output.resolve("other.txt"), "other")
    }

    @After
    fun tearDown() {
        junction?.let { Files.deleteIfExists(it) }
        dir.toFile().deleteRecursively()
    }

    private fun symlinkToOutput() {
        val created = runCatching { Files.createSymbolicLink(root.resolve("link"), output) }
        assumeTrue("symlinks not creatable here: ${created.exceptionOrNull()?.message}", created.isSuccess)
    }

    private fun junctionToOutput() {
        assumeTrue(SystemInfo.isWindows)
        val link = root.resolve("link")
        val process = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), output.toString())
            .redirectErrorStream(true)
            .start()
        process.inputStream.readBytes()
        assumeTrue(process.waitFor() == 0)
        junction = link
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

    private fun packTarGz(archive: Path): Int = runBlocking {
        ArchiveService().packTarGz(
            archive,
            listOf(root),
            onProgress = { _, _ -> },
            onError = { path, _ -> errors.add(path) },
            isCancelled = { false },
        )
    }

    private fun zipNames(archive: Path): List<String> =
        ZipFile(archive.toFile()).use { zip ->
            zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.sorted().toList()
        }

    private fun tarNames(archive: Path): List<String> =
        TarArchiveInputStream(CompressedStreams.gzipInput(Files.newInputStream(archive))).use { tar ->
            generateSequence { tar.nextEntry }.filter { !it.isDirectory }.map { it.name }.sorted().toList()
        }

    @Test
    fun `a zip reached through a directory symlink does not pack its own staging files`() {
        symlinkToOutput()
        val archive = output.resolve("out.zip")

        val packed = packZip(archive)

        assertEquals(emptyList<Path>(), errors)
        assertEquals(listOf("tree/link/other.txt", "tree/plain.txt"), zipNames(archive))
        assertEquals(2, packed)
    }

    @Test
    fun `a zip reached through a directory symlink does not pack the archive it replaces`() {
        symlinkToOutput()
        val archive = output.resolve("out.zip")
        Files.writeString(archive, "the old archive")

        packZip(archive)

        assertEquals(emptyList<Path>(), errors)
        assertEquals(listOf("tree/link/other.txt", "tree/plain.txt"), zipNames(archive))
    }

    @Test
    fun `a zip reached through a junction does not pack its own staging files`() {
        junctionToOutput()
        val archive = output.resolve("out.zip")

        packZip(archive)

        assertEquals(emptyList<Path>(), errors)
        assertEquals(listOf("tree/link/other.txt", "tree/plain.txt"), zipNames(archive))
    }

    @Test
    fun `a tar gz reached through a junction does not pack its own staging file`() {
        junctionToOutput()
        val archive = output.resolve("out.tar.gz")

        packTarGz(archive)

        assertEquals(emptyList<Path>(), errors)
        assertEquals(listOf("tree/link/other.txt", "tree/plain.txt"), tarNames(archive))
    }
}
