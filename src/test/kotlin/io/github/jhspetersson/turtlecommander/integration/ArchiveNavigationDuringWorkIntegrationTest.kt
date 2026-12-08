package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import io.github.jhspetersson.turtlecommander.TurtleIntegrationTestCase
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.service.FileOperationService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.tarBytes
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.changeArchiveAndRelist
import io.github.jhspetersson.turtlecommander.ui.exitVfs
import io.github.jhspetersson.turtlecommander.ui.runDelete
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ArchiveNavigationDuringWorkIntegrationTest : TurtleIntegrationTestCase() {

    private lateinit var tempDir: Path
    private lateinit var tarPath: Path
    private lateinit var panel: FileManagerPanel
    private val release = CountDownLatch(1)
    private val parentDisposable = Disposer.newDisposable("turtle-test-archive-navigation")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-archive-navigation-").toRealPath()
        tarPath = tempDir.resolve("data.tar")
        Files.write(
            tarPath,
            tarBytes("keep.txt" to "keep".toByteArray(), "doomed.txt" to "doomed".toByteArray(), "sub/inner.txt" to "inner".toByteArray()),
        )
        panel = newPanel(tempDir, parentDisposable, project.service<FileManagerStateService>())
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

    private fun namesOnDisk(): Set<String> =
        TarArchiveInputStream(Files.newInputStream(tarPath)).use { tar ->
            generateSequence { tar.nextEntry }.map { it.name.trimEnd('/') }.toSet()
        }

    private fun openTar(): FileTab {
        panel.openArchiveEntryInNewTab(tarPath, "keep.txt", false)
        val tab = panel.getActiveTab()!!
        waitFor("tar opened") { tab.isInsideArchive && "doomed.txt" in tableNames(tab) }
        return tab
    }

    private fun settle() {
        val until = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < until) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(50)
        }
    }

    fun testASecondGoUpWhileLeavingAnArchiveDoesNotClimbOutOfItsTempFolder() {
        val tab = openTar()

        tab.goUp()
        tab.goUp()
        settle()

        assertEquals(tempDir, tab.currentPath)
        tab.goUp()
        waitFor("go up works again once the archive is left") { tab.currentPath == tempDir.parent }
    }

    fun testAFolderEnteredDuringALongChangeStaysShownWhenTheChangeEnds() {
        val tab = openTar()
        val doomed = tab.currentPath.resolve("doomed.txt")
        val sub = tab.currentPath.resolve("sub")
        val started = CountDownLatch(1)

        project.service<FileOperationService>().launch {
            tab.changeArchiveAndRelist {
                Files.delete(doomed)
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        project.service<FileOperationService>().launch { tab.navigateTo(sub) }
        waitFor("tab entered the folder") { "inner.txt" in tableNames(tab) }
        release.countDown()

        waitFor("archive on disk lost the deleted file") { "doomed.txt" !in namesOnDisk() }
        settle()
        assertEquals("sub", tab.currentPath.fileName.toString())
        assertTrue("inner.txt" in tableNames(tab))
    }

    fun testADeleteStartedInAnArchiveIsSavedWhenTheTabLeavesWhileFilesAreCounted() {
        val tab = openTar()
        val doomed = tab.currentPath.resolve("doomed.txt")
        val counting = CountDownLatch(1)
        tab.countFilesToDelete = { paths, _ ->
            counting.countDown()
            release.await(10, TimeUnit.SECONDS)
            paths.size
        }

        tab.runDelete(listOf(doomed), useRecycleBin = false)
        assertTrue(counting.await(10, TimeUnit.SECONDS))
        tab.exitVfs()
        waitFor("tab left the archive") { !tab.isInsideArchive }
        release.countDown()

        waitFor("archive on disk lost the deleted file") { "doomed.txt" !in namesOnDisk() }
        assertEquals(setOf("keep.txt", "sub", "sub/inner.txt") - namesOnDisk(), emptySet<String>())
    }
}
