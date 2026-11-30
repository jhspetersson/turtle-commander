package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.performRename
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.nio.file.Files
import java.nio.file.Path

class RenameRejectsPathsIntegrationTest : BasePlatformTestCase() {

    private lateinit var tempDir: Path
    private lateinit var workDir: Path
    private lateinit var tar: Path
    private lateinit var panel: FileManagerPanel
    private val parentDisposable = Disposer.newDisposable("turtle-test-rename-rejects-paths")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-rename-rejects-paths-")
        workDir = Files.createDirectories(tempDir.resolve("work"))
        Files.writeString(workDir.resolve("a.txt"), "aaa")
        Files.createDirectories(workDir.resolve("sub"))
        tar = tempDir.resolve("data.tar")
        TarArchiveOutputStream(Files.newOutputStream(tar)).use { out ->
            val bytes = "inside".toByteArray()
            val entry = TarArchiveEntry("dir/a.txt")
            entry.size = bytes.size.toLong()
            out.putArchiveEntry(entry)
            out.write(bytes)
            out.closeArchiveEntry()
        }
        panel = FileManagerPanel(project = project, initialPath = workDir, otherPanelPathProvider = { workDir })
        panel.parentDisposable = parentDisposable
        panel.restoreState(FileManagerStateService.PanelState(), project.service())
        waitFor("first listing") { "a.txt" in tableNames(panel.getActiveTab()!!) }
    }

    override fun tearDown() {
        try {
            Disposer.dispose(parentDisposable)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            tempDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        repeat(150) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            if (condition()) return
            Thread.sleep(100)
        }
        fail("Timed out waiting for $description")
    }

    private fun tableNames(tab: FileTab): List<String> =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it)?.name }

    private fun entryNamed(tab: FileTab, name: String): FileEntry =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it) }.first { it.name == name }

    private fun rename(tab: FileTab, name: String, newName: String) {
        val job = tab.performRename(entryNamed(tab, name), newName)
        waitFor("rename to finish") { job.isCompleted }
    }

    fun testANameThatPointsToTheParentIsRejected() {
        val tab = panel.getActiveTab()!!

        rename(tab, "a.txt", "../escaped.txt")

        assertTrue(Files.exists(workDir.resolve("a.txt")))
        assertFalse(Files.exists(tempDir.resolve("escaped.txt")))
    }

    fun testANameWithASeparatorIsRejected() {
        val tab = panel.getActiveTab()!!

        rename(tab, "a.txt", "sub/moved.txt")

        assertTrue(Files.exists(workDir.resolve("a.txt")))
        assertFalse(Files.exists(workDir.resolve("sub").resolve("moved.txt")))
    }

    fun testAnAbsoluteNameIsRejected() {
        val tab = panel.getActiveTab()!!
        val elsewhere = tempDir.resolve("elsewhere.txt")

        rename(tab, "a.txt", elsewhere.toString())

        assertTrue(Files.exists(workDir.resolve("a.txt")))
        assertFalse(Files.exists(elsewhere))
    }

    fun testAnArchiveEntryCannotBeRenamedOutOfItsDirectory() {
        panel.openArchiveEntryInNewTab(tar, "dir/a.txt", false)
        val tab = panel.getActiveTab()!!
        waitFor("tar opened") { tab.isInsideArchive && "a.txt" in tableNames(tab) }

        rename(tab, "a.txt", "../up.txt")
        tab.closeVfsStackAsync()
        waitFor("tab back on the real filesystem") { !tab.isInsideArchive }

        val names = TarArchiveInputStream(Files.newInputStream(tar)).use { tis ->
            generateSequence { tis.nextEntry }.filter { !it.isDirectory }.map { it.name }.toList()
        }
        assertEquals(listOf("dir/a.txt"), names)
    }
}
