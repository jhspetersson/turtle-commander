package io.github.jhspetersson.turtlecommander.operation

import io.github.jhspetersson.turtlecommander.service.ArchiveService
import io.github.jhspetersson.turtlecommander.service.OverwritePolicy
import io.github.jhspetersson.turtlecommander.service.OverwriteResponse
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.DosFileAttributeView
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ReadOnlyOverwriteTest {

    private lateinit var dir: Path

    @Before
    fun setUp() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        dir = Files.createTempDirectory("read-only-overwrite-")
    }

    @After
    fun tearDown() {
        if (!::dir.isInitialized) return
        Files.walk(dir).use { stream -> stream.forEach { setReadOnly(it, false) } }
        dir.toFile().deleteRecursively()
    }

    private fun setReadOnly(path: Path, value: Boolean) {
        Files.getFileAttributeView(path, DosFileAttributeView::class.java).setReadOnly(value)
    }

    private fun readOnlyFile(path: Path, content: String): Path =
        Files.writeString(path, content).also { setReadOnly(it, true) }

    @Test
    fun `extract overwrites a read-only file`() {
        val archive = dir.resolve("a.zip")
        ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
            zip.putNextEntry(ZipEntry("x.txt"))
            zip.write("new".toByteArray())
            zip.closeEntry()
        }
        val out = Files.createDirectories(dir.resolve("out"))
        val target = readOnlyFile(out.resolve("x.txt"), "old")
        val errors = CopyOnWriteArrayList<Exception>()

        runBlocking {
            ArchiveService().extractArchiveWithProgress(
                archivePath = archive,
                destination = out,
                initialPolicy = OverwritePolicy.ASK,
                onProgress = { _, _ -> },
                onOverwriteConfirm = { OverwriteResponse.OVERWRITE },
                onError = { _, e -> errors.add(e) },
                isCancelled = { false },
            )
        }

        assertEquals(emptyList<Exception>(), errors.toList())
        assertEquals("new", Files.readString(target))
    }

    @Test
    fun `split replaces read-only chunks from an earlier split`() {
        val source = Files.writeString(dir.resolve("data.bin"), "abcdef")
        val out = Files.createDirectories(dir.resolve("parts"))
        readOnlyFile(out.resolve("data.bin.001"), "old")
        readOnlyFile(out.resolve("data.bin.002"), "old")
        val stale = readOnlyFile(out.resolve("data.bin.003"), "old")
        readOnlyFile(out.resolve("data.bin.crc"), "filename=data.bin\nsize=9\ncrc32=00000000\nparts=3\n")

        val chunks = SplitFileOperation.split(source, out, 3, { _, _, _, _ -> }, { false })

        assertEquals(2, chunks)
        assertEquals("abc", Files.readString(out.resolve("data.bin.001")))
        assertEquals("def", Files.readString(out.resolve("data.bin.002")))
        assertFalse(Files.exists(stale))
        assertEquals(2, SplitFileOperation.readRecordedParts(out.resolve("data.bin.crc")))
    }

    @Test
    fun `split writes over a read-only leftover part file`() {
        val source = Files.writeString(dir.resolve("data.bin"), "abcdef")
        val out = Files.createDirectories(dir.resolve("parts"))
        readOnlyFile(out.resolve("data.bin.001.part"), "old")

        SplitFileOperation.split(source, out, 6, { _, _, _, _ -> }, { false })

        assertEquals("abcdef", Files.readString(out.resolve("data.bin.001")))
    }

    @Test
    fun `combine replaces a read-only target`() {
        val first = Files.writeString(dir.resolve("data.bin.001"), "abc")
        val second = Files.writeString(dir.resolve("data.bin.002"), "def")
        val target = readOnlyFile(dir.resolve("data.bin"), "old")

        CombineFilesOperation.combine(listOf(first, second), target, null, null, { _, _, _, _ -> }, { false })

        assertEquals("abcdef", Files.readString(target))
    }
}
