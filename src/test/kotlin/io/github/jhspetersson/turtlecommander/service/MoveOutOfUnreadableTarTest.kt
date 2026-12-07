package io.github.jhspetersson.turtlecommander.service

import io.github.jhspetersson.turtlecommander.tarBytes
import io.github.jhspetersson.turtlecommander.vfs.TarVirtualFileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class MoveOutOfUnreadableTarTest {

    private val tempPaths = mutableListOf<Path>()

    @After
    fun cleanup() {
        tempPaths.forEach { runCatching { it.toFile().deleteRecursively() } }
    }

    @Test
    fun `folder moved out of a tar that cannot be read is not delivered as zeros`() = runBlocking {
        val tarPath = Files.createTempFile("move-out-", ".tar").also { tempPaths.add(it) }
        Files.write(tarPath, tarBytes("dir/a.txt" to "aaa".toByteArray(), "dir/b.txt" to "bbb".toByteArray()))
        val destination = Files.createTempDirectory("move-out-dest-").also { tempPaths.add(it) }
        var fail = false
        val vfs = TarVirtualFileSystem(
            tarPath,
            inputStreamFactory = { if (fail) throw IOException("simulated read failure") else Files.newInputStream(it) },
            outputStreamFactory = { Files.newOutputStream(it) },
        )
        try {
            val errors = mutableListOf<Path>()
            fail = true
            FileOperationService(CoroutineScope(Dispatchers.Unconfined)).moveFilesWithProgress(
                sources = listOf(vfs.root.resolve("dir")),
                destination = destination,
                initialPolicy = OverwritePolicy.OVERWRITE_ALL,
                onProgress = { _, _ -> },
                onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
                onError = { path, _ -> errors.add(path) },
                isCancelled = { false },
            )
            fail = false

            assertFalse("the failure must be reported", errors.isEmpty())
            assertFalse("no placeholder may reach the destination", Files.exists(destination.resolve("dir/a.txt")))
            assertFalse(Files.exists(destination.resolve("dir/b.txt")))
            val stillThere = vfs.root.resolve("dir/a.txt")
            assertTrue(Files.exists(stillThere))
            vfs.materialize(stillThere)
            assertEquals("aaa", Files.readString(stillThere))
        } finally {
            vfs.close()
        }
    }
}
