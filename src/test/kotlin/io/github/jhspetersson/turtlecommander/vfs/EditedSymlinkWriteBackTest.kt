package io.github.jhspetersson.turtlecommander.vfs

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class EditedSymlinkWriteBackTest {

    private val tempPaths = mutableListOf<Path>()

    @After
    fun cleanup() {
        tempPaths.forEach { runCatching { it.toFile().deleteRecursively() } }
    }

    private fun tarWithLink(): Path {
        val path = Files.createTempFile("edited-link-", ".tar")
        tempPaths.add(path)
        TarArchiveOutputStream(Files.newOutputStream(path)).use { tar ->
            val content = "original".toByteArray()
            val file = TarArchiveEntry("real.txt")
            file.size = content.size.toLong()
            tar.putArchiveEntry(file)
            tar.write(content)
            tar.closeArchiveEntry()
            val link = TarArchiveEntry("alias.txt", TarArchiveEntry.LF_SYMLINK)
            link.linkName = "real.txt"
            tar.putArchiveEntry(link)
            tar.closeArchiveEntry()
        }
        return path
    }

    private class Stored(val isLink: Boolean, val linkName: String, val content: String)

    private fun stored(path: Path): Map<String, Stored> =
        TarArchiveInputStream(Files.newInputStream(path)).use { tar ->
            generateSequence { tar.nextEntry }.associate { entry ->
                entry.name to Stored(entry.isSymbolicLink, entry.linkName.orEmpty(), tar.readBytes().toString(Charsets.UTF_8))
            }
        }

    @Test
    fun `saving an edited link writes to the file it points to and keeps the link`() {
        val tarPath = tarWithLink()
        val edits = Files.createTempDirectory("edited-link-temp-")
        tempPaths.add(edits)
        val service = VfsEditService(CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val vfs = TarVirtualFileSystem(tarPath, inputStreamFactory = { Files.newInputStream(it) }, outputStreamFactory = { Files.newOutputStream(it) })
        try {
            val alias = vfs.root.resolve("alias.txt")
            assumeTrue("this host cannot create symbolic links", Files.isSymbolicLink(alias))
            val edited = Files.writeString(edits.resolve("alias.txt"), "edited")
            val saved = AtomicInteger()
            val failures = CopyOnWriteArrayList<Exception>()
            service.trackEdit(
                VfsEditEntry(
                    vfsFilePath = alias,
                    tempFilePath = edited,
                    vfsStack = mutableListOf(VfsStackEntry(vfs, tarPath)),
                    vfsFileRelPath = "alias.txt",
                    onAfterFlush = { saved.incrementAndGet() },
                    onWriteBackFailed = { _, cause -> failures.add(cause) },
                ),
            )

            service.onFileSaved(edited.toString())
            runBlocking {
                withTimeout(10_000.milliseconds) {
                    while (saved.get() == 0 && failures.isEmpty()) delay(20.milliseconds)
                }
            }

            assertTrue("write-back failed: $failures", failures.isEmpty())
            val entries = stored(tarPath)
            assertTrue("the link must stay a link", entries.getValue("alias.txt").isLink)
            assertEquals("real.txt", entries.getValue("alias.txt").linkName)
            assertEquals("edited", entries.getValue("real.txt").content)
        } finally {
            service.dispose()
            vfs.close()
        }
    }
}
