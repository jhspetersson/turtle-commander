package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.ui.FileEntryTransferable
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystem
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class DragOutOfArchiveOffEdtIntegrationTest : BasePlatformTestCase() {

    private lateinit var tempDir: Path

    private class LazyVfs(override val root: Path) : VirtualFileSystem {
        val materializedOnEdt = CopyOnWriteArrayList<Boolean>()
        override val archivePath: Path = root.resolveSibling("lazy.fake")
        override suspend fun listFiles(directory: Path): List<FileEntry> = emptyList()
        override fun isRoot(path: Path): Boolean = path == root
        override fun getPath(relativePath: String): Path = root.resolve(relativePath)
        override fun flush() {}
        override suspend fun renameFile(source: Path, newName: String): Path = source
        override fun close() {}
        override fun materialize(path: Path) {
            materializedOnEdt.add(ApplicationManager.getApplication().isDispatchThread)
        }
    }

    override fun setUp() {
        super.setUp()
        tempDir = Files.createTempDirectory("turtle-test-drag-out-")
    }

    override fun tearDown() {
        try {
            tempDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun entry(path: Path) = FileEntry(
        name = path.fileName.toString(),
        path = path,
        isDirectory = false,
        size = 0,
        lastModified = null,
        permissions = "",
    )

    fun testDraggingALazyArchiveEntryReadsItOffTheEdt() {
        val vfs = LazyVfs(Files.createDirectories(tempDir.resolve("root")))
        val file = vfs.root.resolve("stub.bin")
        Files.write(file, ByteArray(16))
        OpenVfsRegistry.register(vfs)
        try {
            assertTrue(ApplicationManager.getApplication().isDispatchThread)

            @Suppress("UNCHECKED_CAST")
            val files = FileEntryTransferable(listOf(entry(file)), project)
                .getTransferData(DataFlavor.javaFileListFlavor) as List<File>

            assertEquals(listOf(file.toFile()), files)
            assertEquals(listOf(false), vfs.materializedOnEdt.toList())
        } finally {
            OpenVfsRegistry.unregister(vfs)
        }
    }
}
