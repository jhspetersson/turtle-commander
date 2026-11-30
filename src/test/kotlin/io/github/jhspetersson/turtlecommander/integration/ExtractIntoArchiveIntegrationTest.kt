package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.service.OverwritePolicy
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.exitVfs
import io.github.jhspetersson.turtlecommander.ui.extractArchives
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExtractIntoArchiveIntegrationTest : BasePlatformTestCase() {

    private lateinit var tempDir: Path
    private lateinit var tarPath: Path
    private lateinit var zipPath: Path
    private lateinit var panel: FileManagerPanel
    private val parentDisposable = Disposer.newDisposable("turtle-test-extract-into-archive")
    private val release = CountDownLatch(1)

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-extract-into-archive-")
        tarPath = tempDir.resolve("data.tar")
        TarArchiveOutputStream(Files.newOutputStream(tarPath)).use { tar ->
            val entry = TarArchiveEntry("keep.txt")
            entry.size = 1
            tar.putArchiveEntry(entry)
            tar.write(byteArrayOf(1))
            tar.closeArchiveEntry()
        }
        zipPath = tempDir.resolve("payload.zip")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
            zip.putNextEntry(ZipEntry("inner.txt"))
            zip.write("inner".toByteArray())
            zip.closeEntry()
        }
        panel = FileManagerPanel(project = project, initialPath = tempDir, otherPanelPathProvider = { tempDir })
        panel.parentDisposable = parentDisposable
        panel.restoreState(FileManagerStateService.PanelState(), project.service())
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    override fun tearDown() {
        try {
            release.countDown()
            Disposer.dispose(parentDisposable)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            tempDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        repeat(100) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            if (condition()) return
            Thread.sleep(100)
        }
        fail("Timed out waiting for $description")
    }

    private fun settle() {
        repeat(10) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(50)
        }
    }

    private fun tableNames(tab: FileTab): List<String> =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it)?.name }

    private fun namesOnDisk(): Set<String> =
        TarArchiveInputStream(Files.newInputStream(tarPath)).use { tar ->
            generateSequence { tar.nextEntry }.map { it.name }.toSet()
        }

    private fun openTar(): FileTab {
        panel.openArchiveEntryInNewTab(tarPath, "keep.txt", false)
        val tab = panel.getActiveTab()!!
        waitFor("tar opened") { tab.isInsideArchive && "keep.txt" in tableNames(tab) }
        return tab
    }

    fun testExtractingIntoAnArchiveSavesIt() {
        val tab = openTar()

        tab.extractArchives(listOf(zipPath), tab.currentPath, OverwritePolicy.OVERWRITE_ALL)

        waitFor("archive on disk holds the extracted file") { namesOnDisk() == setOf("keep.txt", "inner.txt") }
        waitFor("tab lists the extracted file") { "inner.txt" in tableNames(tab) }
    }

    fun testExtractingIntoAnArchiveInUseDoesNotStart() {
        val tab = openTar()
        val root = tab.currentPath
        val probes = AtomicInteger()
        tab.archiveWriteProbe = {
            probes.incrementAndGet()
            IOException("held by another program")
        }

        tab.extractArchives(listOf(zipPath), root, OverwritePolicy.OVERWRITE_ALL)

        waitFor("probe") { probes.get() > 0 }
        settle()
        assertFalse(Files.exists(root.resolve("inner.txt")))
        assertEquals(setOf("keep.txt"), namesOnDisk())
    }

    fun testExtractedFilesReachTheArchiveWhenItsTabLeavesBeforeTheEnd() {
        val tab = openTar()
        val started = CountDownLatch(1)
        val released = AtomicBoolean()
        tab.archiveHold = {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            Closeable { released.set(true) }
        }

        tab.extractArchives(listOf(zipPath), tab.currentPath, OverwritePolicy.OVERWRITE_ALL)
        assertTrue(started.await(10, TimeUnit.SECONDS))
        tab.exitVfs()
        waitFor("tab left the archive") { !tab.isInsideArchive }
        release.countDown()

        waitFor("archive on disk holds the extracted file") { namesOnDisk() == setOf("keep.txt", "inner.txt") }
        assertTrue(released.get())
    }
}
