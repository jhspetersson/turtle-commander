package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.getSelectedEntries
import io.github.jhspetersson.turtlecommander.ui.toggleSelectionAndMoveDown
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path

class SameDirectoryRelistIntegrationTest : BasePlatformTestCase() {

    private lateinit var tempDir: Path
    private lateinit var tab: FileTab
    private val parentDisposable = Disposer.newDisposable("turtle-test-same-directory-relist")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-same-directory-relist-")
        for (name in listOf("a.txt", "b.txt", "c.txt")) Files.writeString(tempDir.resolve(name), name)
        Files.createDirectory(tempDir.resolve("sub"))
        val panel = FileManagerPanel(project = project, initialPath = tempDir, otherPanelPathProvider = { tempDir })
        panel.parentDisposable = parentDisposable
        panel.restoreState(FileManagerStateService.PanelState(), project.service())
        tab = panel.getActiveTab()!!
        waitFor("listing") { "c.txt" in tableNames() }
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
        repeat(100) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            if (condition()) return
            Thread.sleep(100)
        }
        fail("Timed out waiting for $description")
    }

    private fun tableNames(): List<String> =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it)?.name }

    private fun selectRow(name: String) {
        val row = (0 until tab.table.rowCount).first {
            tab.tableModel.getEntryAt(tab.table.convertRowIndexToModel(it))?.name == name
        }
        tab.table.setRowSelectionInterval(row, row)
    }

    private fun markedNames(): Set<String> = tab.markedPaths.map { it.fileName.toString() }.toSet()

    fun testMarksSurviveARefreshOfTheSameDirectory() {
        selectRow("a.txt")
        tab.toggleSelectionAndMoveDown()
        tab.toggleSelectionAndMoveDown()
        assertEquals(setOf("a.txt", "b.txt"), markedNames())

        Files.delete(tempDir.resolve("b.txt"))
        Files.writeString(tempDir.resolve("d.txt"), "d")
        tab.refresh()
        waitFor("relist") { "d.txt" in tableNames() }

        assertEquals(setOf("a.txt"), markedNames())
        assertEquals(listOf("a.txt"), tab.getSelectedEntries().map { it.name })
    }

    fun testTheQuickFilterSurvivesARefreshOfTheSameDirectory() {
        tab.setQuickFilterText("a")
        waitFor("filter") { tableNames().filter { it != ".." } == listOf("a.txt") }

        Files.writeString(tempDir.resolve("aa.txt"), "aa")
        Files.writeString(tempDir.resolve("zz.txt"), "zz")
        tab.refresh()
        waitFor("relist") { "aa.txt" in tableNames() }

        assertTrue(tab.isQuickFilterActive())
        assertEquals(listOf("a.txt", "aa.txt"), tableNames().filter { it != ".." }.sorted())
    }

    fun testGoingToAnotherDirectoryStillClearsMarksAndTheFilter() {
        selectRow("a.txt")
        tab.toggleSelectionAndMoveDown()
        tab.setQuickFilterText("a")
        waitFor("filter") { tableNames().filter { it != ".." } == listOf("a.txt") }

        tab.fileOps.launch { tab.navigateTo(tempDir.resolve("sub")) }
        waitFor("navigation") { tab.currentPath == tempDir.resolve("sub") }

        assertTrue(markedNames().isEmpty())
        assertFalse(tab.isQuickFilterActive())
    }
}
