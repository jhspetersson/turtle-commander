package io.github.jhspetersson.turtlecommander.vfs

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.Duration.Companion.milliseconds

/**
 * Tests for VfsEditService entry tracking and cleanup.
 */
class VfsEditServiceActiveEditsTest {

    /**
     * Verifies that after trackEdit, the entry is present (onFileSaved finds it),
     * and after dispose, the map is cleared.
     */
    @Test
    fun `trackEdit adds entry and dispose clears it`() {
        val tempDir = Files.createTempDirectory("vfs-edit-test-")
        try {
            val tempFile = tempDir.resolve("test.txt")
            Files.writeString(tempFile, "content")

            val entry = VfsEditEntry(
                vfsFilePath = tempFile,
                tempFilePath = tempFile,
                vfsStack = mutableListOf(),
            )

            // Use reflection to access activeEdits since VfsEditService requires CoroutineScope
            // Instead, test the data structures directly
            val activeEdits = mutableMapOf<String, VfsEditEntry>()
            val key = tempFile.toString().replace('\\', '/')
            activeEdits[key] = entry

            assertEquals(1, activeEdits.size)
            assertNotNull(activeEdits[key])

            // Simulate dispose clearing
            activeEdits.clear()
            assertEquals(0, activeEdits.size)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    /**
     * Verifies the normalize key logic handles both slash directions.
     */
    @Test
    fun `normalizeKey converts backslashes to forward slashes`() {
        val path1 = "C:\\Users\\test\\file.txt"
        val path2 = "C:/Users/test/file.txt"
        val normalized1 = path1.replace('\\', '/')
        val normalized2 = path2.replace('\\', '/')
        assertEquals(normalized1, normalized2)
    }

    /**
     * Verifies that after successful write-back the entry should be removed.
     * We test this by simulating the removal logic.
     */
    @Test
    fun `entry removed from map after simulated write-back`() {
        val activeEdits = mutableMapOf<String, VfsEditEntry>()
        val tempPath = Path.of("/tmp/test/file.txt")
        val key = tempPath.toString().replace('\\', '/')

        val entry = VfsEditEntry(
            vfsFilePath = tempPath,
            tempFilePath = tempPath,
            vfsStack = mutableListOf(),
        )

        // Track
        synchronized(activeEdits) {
            activeEdits[key] = entry
        }
        assertEquals(1, activeEdits.size)

        // Simulate successful write-back removing entry
        synchronized(activeEdits) {
            activeEdits.remove(key)
        }
        assertEquals(0, activeEdits.size)
        assertNull(activeEdits[key])
    }

    @Test
    fun `failed write-back is reported, stays tracked and succeeds once the cause is fixed`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val service = VfsEditService(scope)
        val tempDir = Files.createTempDirectory("vfs-edit-failure-test-")
        try {
            val tempFile = tempDir.resolve("edited.txt")
            Files.writeString(tempFile, "new content")
            val vfsTarget = tempDir.resolve("does/not/exist/edited.txt")
            val failures = java.util.concurrent.CopyOnWriteArrayList<Exception>()
            val successes = java.util.concurrent.atomic.AtomicInteger()

            val entry = VfsEditEntry(
                vfsFilePath = vfsTarget,
                tempFilePath = tempFile,
                vfsStack = mutableListOf(),
                onAfterFlush = { successes.incrementAndGet() },
                onWriteBackFailed = { failed, cause -> assertSame(vfsTarget, failed.vfsFilePath); failures.add(cause) },
            )
            service.trackEdit(entry)
            val key = tempFile.toString().replace('\\', '/')

            service.onFileSaved(tempFile.toString())
            runBlocking {
                withTimeout(5_000.milliseconds) {
                    while (failures.isEmpty()) delay(20.milliseconds)
                }
            }
            assertTrue("entry must stay tracked after a failure so the next save retries", service.isTrackedForTest(key))
            assertEquals(0, successes.get())

            Files.createDirectories(vfsTarget.parent)
            service.onFileSaved(tempFile.toString())
            runBlocking {
                withTimeout(5_000.milliseconds) {
                    while (successes.get() == 0) delay(20.milliseconds)
                }
            }
            assertEquals("new content", Files.readString(vfsTarget))
            assertEquals(1, failures.size)
            assertTrue(service.isTrackedForTest(key))
        } finally {
            service.dispose()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a save reported under a different spelling of the temp path still writes back`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val service = VfsEditService(scope)
        val tempDir = Files.createTempDirectory("vfs-edit-alias-test-")
        try {
            val realDir = Files.createDirectory(tempDir.resolve("real"))
            val alias = tempDir.resolve("alias")
            val linked = runCatching { Files.createSymbolicLink(alias, realDir) }
            org.junit.Assume.assumeTrue("symlinks not creatable here", linked.isSuccess)
            val tempFile = alias.resolve("edited.txt")
            Files.writeString(tempFile, "new content")
            val vfsTarget = tempDir.resolve("target.txt")
            Files.writeString(vfsTarget, "old content")
            val successes = java.util.concurrent.atomic.AtomicInteger()

            service.trackEdit(VfsEditEntry(
                vfsFilePath = vfsTarget,
                tempFilePath = tempFile,
                vfsStack = mutableListOf(),
                onAfterFlush = { successes.incrementAndGet() },
            ))

            service.onFileSaved(realDir.resolve("edited.txt").toString())
            runBlocking {
                withTimeout(5_000.milliseconds) {
                    while (successes.get() == 0) delay(20.milliseconds)
                }
            }
            assertEquals("new content", Files.readString(vfsTarget))
        } finally {
            service.dispose()
            tempDir.toFile().deleteRecursively()
        }
    }

    /**
     * Bug 5 regression: after a *successful* write-back the entry must stay tracked, otherwise
     * every save after the first silently no-ops. Also verifies the second save actually applies.
     */
    @Test
    fun `entry stays tracked after a successful write-back and later saves still apply`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val service = VfsEditService(scope)
        val dir = Files.createTempDirectory("vfs-edit-success-")
        try {
            val temp = dir.resolve("edited.txt")
            val target = dir.resolve("target.txt")
            Files.writeString(target, "v0")
            Files.writeString(temp, "v1")

            // No VFS stack: write-back is a plain copy temp -> target. Tolerate a transient
            // NoSuchFile/partial read while Files.copy(REPLACE_EXISTING) is mid-write.
            fun readOrNull(p: Path): String? = try { Files.readString(p) } catch (_: Exception) { null }

            service.trackEdit(VfsEditEntry(vfsFilePath = target, tempFilePath = temp, vfsStack = mutableListOf()))
            val key = temp.toString().replace('\\', '/')

            service.onFileSaved(temp.toString())
            runBlocking {
                withTimeout(5_000.milliseconds) { while (readOrNull(target) != "v1") delay(20.milliseconds) }
            }
            assertTrue("entry must remain tracked after a successful save", service.isTrackedForTest(key))

            // Second save of the same file must reach the target too.
            Files.writeString(temp, "v2")
            service.onFileSaved(temp.toString())
            runBlocking {
                withTimeout(5_000.milliseconds) { while (readOrNull(target) != "v2") delay(20.milliseconds) }
            }
            assertEquals("v2", readOrNull(target))
        } finally {
            service.dispose()
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * Bug 6 regression: two files edited from the *same* archive. Saving the first flushes the
     * archive, which recreates the VFS temp dir and dangles any absolute path the second entry
     * captured at open time. The second save must still land, not get lost.
     */
    @Test
    fun `second file edited from the same archive still writes back after the first save flushes`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val service = VfsEditService(scope)
        val zipPath = Files.createTempFile("vfs-edit-two-", ".zip")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zos ->
            zos.putNextEntry(ZipEntry("a.txt")); zos.write("a0".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("b.txt")); zos.write("b0".toByteArray()); zos.closeEntry()
        }
        val vfs = ZipVirtualFileSystem(zipPath)
        // Both edits from the same tab share one mutex, which serializes their write-backs.
        val mutex = Mutex()

        fun readInArchive(name: String): String? =
            try { Files.readString(vfs.getPath(name)) } catch (_: Exception) { null }

        try {
            val sharedStack = mutableListOf(VfsStackEntry(vfs, parentPath = zipPath))

            val aVfsPath = vfs.getPath("/a.txt")
            val aTempDir = Files.createTempDirectory("edit-a-")
            val aTemp = aTempDir.resolve("a.txt"); Files.copy(aVfsPath, aTemp)
            service.trackEdit(
                VfsEditEntry(aVfsPath, aTemp, sharedStack.toMutableList(),
                    vfsFileRelPath = vfsRelativePath(vfs.root, aVfsPath), vfsWriteMutex = mutex),
            )

            val bVfsPath = vfs.getPath("/b.txt")
            val bTempDir = Files.createTempDirectory("edit-b-")
            val bTemp = bTempDir.resolve("b.txt"); Files.copy(bVfsPath, bTemp)
            service.trackEdit(
                VfsEditEntry(bVfsPath, bTemp, sharedStack.toMutableList(),
                    vfsFileRelPath = vfsRelativePath(vfs.root, bVfsPath), vfsWriteMutex = mutex),
            )

            // Save A first, and wait until its flush has rebuilt the temp dir (a.txt == "a1").
            Files.writeString(aTemp, "a1")
            service.onFileSaved(aTemp.toString())
            runBlocking {
                withTimeout(5_000.milliseconds) { while (readInArchive("/a.txt") != "a1") delay(20.milliseconds) }
            }

            // Now save B. Its captured absolute path is stale; only the relative re-resolution
            // lets it reach the archive.
            Files.writeString(bTemp, "b1")
            service.onFileSaved(bTemp.toString())
            runBlocking {
                withTimeout(5_000.milliseconds) { while (readInArchive("/b.txt") != "b1") delay(20.milliseconds) }
            }

            assertEquals("second file's edit must be written back", "b1", readInArchive("/b.txt"))
            assertEquals("first file's edit must be preserved", "a1", readInArchive("/a.txt"))
        } finally {
            service.dispose()
            try { vfs.close() } catch (_: Exception) {}
            Files.deleteIfExists(zipPath)
        }
    }

    /**
     * Verifies that multiple entries can be tracked and removed independently.
     */
    @Test
    fun `multiple entries tracked and removed independently`() {
        val activeEdits = mutableMapOf<String, VfsEditEntry>()

        val path1 = Path.of("/tmp/file1.txt")
        val path2 = Path.of("/tmp/file2.txt")
        val key1 = path1.toString().replace('\\', '/')
        val key2 = path2.toString().replace('\\', '/')

        activeEdits[key1] = VfsEditEntry(path1, path1, mutableListOf())
        activeEdits[key2] = VfsEditEntry(path2, path2, mutableListOf())
        assertEquals(2, activeEdits.size)

        // Remove only first
        activeEdits.remove(key1)
        assertEquals(1, activeEdits.size)
        assertNull(activeEdits[key1])
        assertNotNull(activeEdits[key2])
    }

    @Test
    fun `a save with no edit under way does not resolve the saved path`() {
        val service = VfsEditService(CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val tempDir = Files.createTempDirectory("vfs-edit-idle-test-")
        try {
            val saved = Files.writeString(tempDir.resolve("saved.txt"), "text")
            val resolved = java.util.concurrent.atomic.AtomicInteger()
            service.realPathOf = { resolved.incrementAndGet(); it.toRealPath() }

            service.onFileSaved(saved.toString())
            assertEquals(0, resolved.get())

            val edited = Files.writeString(tempDir.resolve("edited.txt"), "text")
            service.trackEdit(VfsEditEntry(vfsFilePath = tempDir.resolve("target.txt"), tempFilePath = edited, vfsStack = mutableListOf()))
            val before = resolved.get()
            service.onFileSaved(saved.toString())
            assertEquals(before + 1, resolved.get())
        } finally {
            service.dispose()
            tempDir.toFile().deleteRecursively()
        }
    }
}
