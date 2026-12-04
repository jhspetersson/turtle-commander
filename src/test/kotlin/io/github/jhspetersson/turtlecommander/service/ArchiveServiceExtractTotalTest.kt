package io.github.jhspetersson.turtlecommander.service

import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

class ArchiveServiceExtractTotalTest {

    private lateinit var tempDir: Path

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("turtle-test-extract-total-")
    }

    @After
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `extract reports the number of entries once before the first one is copied`() {
        val archive = tempDir.resolve("data.tar.gz")
        GZIPOutputStream(Files.newOutputStream(archive)).use { gz ->
            TarArchiveOutputStream(gz).use { tar ->
                for (name in listOf("a.txt", "sub/b.txt", "sub/c.txt")) {
                    val entry = TarArchiveEntry(name)
                    entry.size = 1
                    tar.putArchiveEntry(entry)
                    tar.write(byteArrayOf(1))
                    tar.closeArchiveEntry()
                }
            }
        }
        val destination = Files.createDirectory(tempDir.resolve("out"))
        val events = mutableListOf<String>()

        runBlocking {
            ArchiveService().extractArchiveWithProgress(
                archivePath = archive,
                destination = destination,
                initialPolicy = OverwritePolicy.ASK,
                onProgress = { count, _ -> events.add("progress $count") },
                onOverwriteConfirm = { OverwriteResponse.OVERWRITE },
                onError = { path, error -> events.add("error $path $error") },
                isCancelled = { false },
                onTotal = { total -> events.add("total $total") },
            )
        }

        assertEquals(listOf("total 4", "progress 1", "progress 2", "progress 3", "progress 4"), events)
    }
}
