package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.dialog.MultiRenameDialog
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.MultiRenameUndo
import io.github.jhspetersson.turtlecommander.ui.performMultiRenameUndo
import io.github.jhspetersson.turtlecommander.ui.runMultiRename
import java.nio.file.Files
import java.nio.file.Path

class MultiRenameIntoPathIntegrationTest : BasePlatformTestCase() {

    private lateinit var tempDir: Path
    private lateinit var panel: FileManagerPanel
    private val parentDisposable = Disposer.newDisposable("turtle-test-multi-rename-into-path")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-multi-rename-into-path-")
        Files.writeString(tempDir.resolve("a.txt"), "aaa")
        Files.writeString(tempDir.resolve("b.txt"), "bbb")
        Files.createDirectories(tempDir.resolve("sub"))
        MultiRenameUndo.lastBatch = null
        MultiRenameUndo.createdDirectories = emptyList()
        panel = FileManagerPanel(project = project, initialPath = tempDir, otherPanelPathProvider = { tempDir })
        panel.parentDisposable = parentDisposable
        panel.restoreState(FileManagerStateService.PanelState(), project.service())
        waitFor("first listing") { "a.txt" in tableNames(panel.getActiveTab()!!) }
    }

    override fun tearDown() {
        try {
            MultiRenameUndo.lastBatch = null
            MultiRenameUndo.createdDirectories = emptyList()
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

    fun testABatchMovesIntoNewDirectoriesAndUndoRemovesThem() {
        val tab = panel.getActiveTab()!!

        tab.runMultiRename(listOf(entryNamed(tab, "a.txt") to "x/y/a.txt", entryNamed(tab, "b.txt") to "x/b.txt"))
        waitFor("the new directory to be listed") { "x" in tableNames(tab) && "a.txt" !in tableNames(tab) }

        assertEquals("aaa", Files.readString(tempDir.resolve("x").resolve("y").resolve("a.txt")))
        assertEquals("bbb", Files.readString(tempDir.resolve("x").resolve("b.txt")))
        assertEquals(
            setOf(tempDir.resolve("x"), tempDir.resolve("x").resolve("y")),
            MultiRenameUndo.createdDirectories.toSet(),
        )

        tab.performMultiRenameUndo()
        waitFor("the files to be back") { "a.txt" in tableNames(tab) && "b.txt" in tableNames(tab) && "x" !in tableNames(tab) }

        assertEquals("aaa", Files.readString(tempDir.resolve("a.txt")))
        assertFalse(Files.exists(tempDir.resolve("x")))
    }

    fun testAnExistingDirectoryIsKeptOnUndo() {
        val tab = panel.getActiveTab()!!

        tab.runMultiRename(listOf(entryNamed(tab, "a.txt") to "sub/a.txt"))
        waitFor("the file to leave the listing") { "a.txt" !in tableNames(tab) }
        assertTrue(MultiRenameUndo.createdDirectories.isEmpty())

        tab.performMultiRenameUndo()
        waitFor("the file to be back") { "a.txt" in tableNames(tab) }

        assertTrue(Files.isDirectory(tempDir.resolve("sub")))
    }

    fun testTheDialogListsTheDirectoriesToBeCreated() {
        val tab = panel.getActiveTab()!!
        val dialog = MultiRenameDialog(project, listOf(entryNamed(tab, "a.txt"), entryNamed(tab, "b.txt")), allowPaths = true)
        try {
            assertFalse(dialog.newDirectoriesLabel.isVisible)

            dialog.nameField.text = "new/deep/[N]"

            assertTrue(dialog.conflictRows.isEmpty())
            assertTrue(dialog.newDirectoriesLabel.isVisible)
            assertEquals(
                "Directories to be created: ${tempDir.resolve("new")}, ${tempDir.resolve("new").resolve("deep")}",
                dialog.newDirectoriesLabel.text,
            )

            dialog.nameField.text = "sub/[N]"
            assertTrue(dialog.conflictRows.isEmpty())
            assertFalse(dialog.newDirectoriesLabel.isVisible)
        } finally {
            dialog.close(0)
        }
    }

    fun testPathsAreConflictsWhenNotAllowed() {
        val tab = panel.getActiveTab()!!
        val dialog = MultiRenameDialog(project, listOf(entryNamed(tab, "a.txt")))
        try {
            dialog.nameField.text = "new/[N]"

            assertEquals(setOf(0), dialog.conflictRows)
            assertFalse(dialog.newDirectoriesLabel.isVisible)
        } finally {
            dialog.close(0)
        }
    }
}
