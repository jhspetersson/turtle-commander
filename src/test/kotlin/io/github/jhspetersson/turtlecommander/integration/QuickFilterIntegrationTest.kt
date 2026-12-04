package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService.PanelState
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.FileTableModel
import io.github.jhspetersson.turtlecommander.ui.getSelectedEntry
import io.github.jhspetersson.turtlecommander.ui.ViewMode
import io.github.jhspetersson.turtlecommander.ui.getSelectedEntries
import io.github.jhspetersson.turtlecommander.ui.setViewMode
import io.github.jhspetersson.turtlecommander.ui.toggleSelection
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.RowSorter
import javax.swing.SortOrder
import javax.swing.tree.DefaultMutableTreeNode

/**
 * Tests for the quick filter (Ctrl-S) across view modes, in particular the tree view:
 * - the flat tree (show-all-nested-files) filters live like the table/list/thumbnail views
 * - the full-hierarchy tree refuses to open the filter bar instead of silently no-opping
 * - switching into the full-hierarchy tree drops an active filter
 * - switching into the flat tree keeps an active filter
 */
class QuickFilterIntegrationTest : BasePlatformTestCase() {

    private lateinit var projectPath: Path
    private lateinit var stateService: FileManagerStateService
    private lateinit var tempDir: Path

    override fun setUp() {
        super.setUp()
        projectPath = Path.of(project.basePath!!)
        stateService = project.service()
        tempDir = Files.createTempDirectory("turtle-test-filter-")
        Files.writeString(tempDir.resolve("alpha.txt"), "a")
        Files.writeString(tempDir.resolve("beta.txt"), "b")
        Files.writeString(tempDir.resolve("notes.md"), "n")
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
    }

    override fun tearDown() {
        try {
            tempDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun openTab(): FileTab {
        val panel = FileManagerPanel(
            project = project,
            initialPath = projectPath,
            otherPanelPathProvider = { projectPath },
        )
        panel.restoreState(PanelState(), stateService)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        panel.openDirectoryInNewTab(tempDir)
        val tab = panel.getTabAt(1)!!
        waitForListing(tab, "alpha.txt")
        return tab
    }

    /** Navigation is coroutine-based; pump the EDT until the listing shows up. */
    private fun waitForListing(tab: FileTab, name: String) {
        repeat(50) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            if (name in tableNames(tab)) return
            Thread.sleep(100)
        }
        fail("Timed out waiting for listing to contain $name")
    }

    private fun tableNames(tab: FileTab): List<String> =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it)?.name }

    private fun treeNames(tab: FileTab): List<String> =
        (0 until tab.treeRootNode.childCount).mapNotNull { i ->
            val node = tab.treeRootNode.getChildAt(i) as? DefaultMutableTreeNode
            (node?.userObject as? io.github.jhspetersson.turtlecommander.model.FileEntry)?.name
        }

    fun testFilterAppliesToFlatTreeInTreeView() {
        val tab = openTab()
        tab.showAllNestedFiles = true
        tab.setViewMode(ViewMode.TREE)
        assertTrue("Unfiltered flat tree should show notes.md", "notes.md" in treeNames(tab))

        tab.setQuickFilterText("*.txt")

        assertTrue("Filter bar should be active in flat tree view", tab.isQuickFilterActive())
        val filtered = treeNames(tab)
        assertTrue("Flat tree should keep alpha.txt", "alpha.txt" in filtered)
        assertTrue("Flat tree should keep beta.txt", "beta.txt" in filtered)
        assertFalse("Flat tree should hide notes.md", "notes.md" in filtered)

        tab.setQuickFilterText("")
        assertTrue("Clearing the filter should restore notes.md", "notes.md" in treeNames(tab))
    }

    fun testFilterRefusedInFullHierarchyTreeView() {
        val tab = openTab()
        tab.setViewMode(ViewMode.TREE)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        tab.setQuickFilterText("*.txt")

        assertFalse("Filter bar must refuse to open in the hierarchical tree", tab.isQuickFilterActive())
        assertTrue("Models must stay unfiltered after a refused activation", "notes.md" in tableNames(tab))
    }

    fun testSwitchingToFullTreeDropsActiveFilter() {
        val tab = openTab()
        tab.setQuickFilterText("*.txt")
        assertTrue(tab.isQuickFilterActive())
        assertFalse("Table should be filtered before the switch", "notes.md" in tableNames(tab))

        tab.setViewMode(ViewMode.TREE)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertFalse("Switching to the hierarchical tree should drop the filter", tab.isQuickFilterActive())
        assertTrue("Models should be unfiltered again", "notes.md" in tableNames(tab))
    }

    fun testSwitchingToFlatTreeKeepsActiveFilter() {
        val tab = openTab()
        tab.showAllNestedFiles = true
        tab.setQuickFilterText("*.txt")
        assertFalse("Table should be filtered before the switch", "notes.md" in tableNames(tab))

        tab.setViewMode(ViewMode.TREE)

        assertTrue("Filter should survive switching to the flat tree", tab.isQuickFilterActive())
        val names = treeNames(tab)
        assertTrue("Flat tree should keep alpha.txt", "alpha.txt" in names)
        assertFalse("Flat tree should respect the active filter", "notes.md" in names)
    }

    fun testFilterKeepsCursorOnSameEntryWhenTableIsSorted() {
        val tab = openTab()
        tab.table.rowSorter.sortKeys = listOf(RowSorter.SortKey(FileTableModel.COL_NAME, SortOrder.DESCENDING))
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        val viewRow = (0 until tab.table.rowCount).first {
            tab.tableModel.getEntryAt(tab.table.convertRowIndexToModel(it))?.name == "alpha.txt"
        }
        tab.table.setRowSelectionInterval(viewRow, viewRow)
        assertEquals("alpha.txt", tab.getSelectedEntry()?.name)

        tab.setQuickFilterText("*a*")

        assertEquals("alpha.txt", tab.getSelectedEntry()?.name)
    }

    fun testNavigatingWithActiveFilterPopulatesModelsOnce() {
        val tab = openTab()
        val sub = Files.createDirectory(tempDir.resolve("sub"))
        Files.writeString(sub.resolve("inner.txt"), "i")
        tab.setQuickFilterText("*.txt")
        assertTrue(tab.isQuickFilterActive())

        var tableEvents = 0
        var listAdds = 0
        tab.tableModel.addTableModelListener { tableEvents++ }
        tab.listModel.addListDataListener(object : javax.swing.event.ListDataListener {
            override fun intervalAdded(e: javax.swing.event.ListDataEvent) { listAdds++ }
            override fun intervalRemoved(e: javax.swing.event.ListDataEvent) {}
            override fun contentsChanged(e: javax.swing.event.ListDataEvent) {}
        })

        val job = tab.fileOps.launch { tab.navigateTo(sub, requestFocus = false) }
        repeat(50) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            if (job.isCompleted) return@repeat
            Thread.sleep(50)
        }
        assertTrue(job.isCompleted)
        assertTrue("inner.txt" in tableNames(tab))
        assertFalse(tab.isQuickFilterActive())

        assertEquals(1, tableEvents)
        assertEquals(0, listAdds)
    }

    fun testHidingActiveFilterPopulatesModelsOnce() {
        val tab = openTab()
        tab.setQuickFilterText("*.txt")
        var tableEvents = 0
        tab.tableModel.addTableModelListener { tableEvents++ }

        tab.hideQuickFilterIfActive()

        assertFalse(tab.isQuickFilterActive())
        assertTrue("notes.md" in tableNames(tab))
        assertEquals(1, tableEvents)
    }

    private fun putCursorOn(tab: FileTab, name: String) {
        val modelRow = (0 until tab.tableModel.rowCount).first { tab.tableModel.getEntryAt(it)?.name == name }
        val viewRow = tab.table.convertRowIndexToView(modelRow)
        tab.table.setRowSelectionInterval(viewRow, viewRow)
    }

    private fun selectedNames(tab: FileTab): List<String> =
        tab.getSelectedEntries().map { it.name }

    private fun mark(tab: FileTab, name: String) {
        putCursorOn(tab, name)
        tab.toggleSelection()
    }

    fun testTheCursorFileIsSelectedWhenEveryMarkIsHiddenByTheFilter() {
        val tab = openTab()
        mark(tab, "notes.md")

        tab.setQuickFilterText("*.txt")
        putCursorOn(tab, "beta.txt")

        assertEquals(listOf("beta.txt"), selectedNames(tab))
    }

    fun testVisibleMarksStillWinOverTheCursorUnderAFilter() {
        val tab = openTab()
        mark(tab, "notes.md")
        mark(tab, "alpha.txt")

        tab.setQuickFilterText("*.txt")
        putCursorOn(tab, "beta.txt")

        assertEquals(listOf("alpha.txt"), selectedNames(tab))
    }

    fun testHiddenMarksComeBackWhenTheFilterIsCleared() {
        val tab = openTab()
        mark(tab, "notes.md")
        tab.setQuickFilterText("*.txt")
        putCursorOn(tab, "beta.txt")

        tab.setQuickFilterText("")
        putCursorOn(tab, "alpha.txt")

        assertEquals(listOf("notes.md"), selectedNames(tab))
    }

    private class ModelEvents(tab: FileTab) {
        var table = 0
        var list = 0
        var thumbnail = 0
        var tree = 0

        init {
            tab.tableModel.addTableModelListener { table++ }
            tab.listModel.addListDataListener(counting { list++ })
            tab.thumbnailListModel.addListDataListener(counting { thumbnail++ })
            tab.treeModel.addTreeModelListener(object : javax.swing.event.TreeModelListener {
                override fun treeNodesChanged(e: javax.swing.event.TreeModelEvent) { tree++ }
                override fun treeNodesInserted(e: javax.swing.event.TreeModelEvent) { tree++ }
                override fun treeNodesRemoved(e: javax.swing.event.TreeModelEvent) { tree++ }
                override fun treeStructureChanged(e: javax.swing.event.TreeModelEvent) { tree++ }
            })
        }

        private fun counting(onEvent: () -> Unit) = object : javax.swing.event.ListDataListener {
            override fun intervalAdded(e: javax.swing.event.ListDataEvent) = onEvent()
            override fun intervalRemoved(e: javax.swing.event.ListDataEvent) = onEvent()
            override fun contentsChanged(e: javax.swing.event.ListDataEvent) = onEvent()
        }
    }

    private fun listNames(model: javax.swing.DefaultListModel<io.github.jhspetersson.turtlecommander.model.FileEntry>): List<String> =
        (0 until model.size()).map { model.getElementAt(it).name }.filter { it != ".." }

    fun testFilteringInTheTableViewLeavesTheOtherViewsAlone() {
        val tab = openTab()
        val events = ModelEvents(tab)

        tab.setQuickFilterText("*.txt")

        assertEquals(listOf("alpha.txt", "beta.txt"), tableNames(tab).filter { it != ".." })
        assertEquals(1, events.table)
        assertEquals(0, events.list)
        assertEquals(0, events.thumbnail)
        assertEquals(0, events.tree)
    }

    fun testFilteringInTheListViewFillsOnlyTheListBesideTheTable() {
        val tab = openTab()
        tab.setViewMode(ViewMode.LIST)
        val events = ModelEvents(tab)

        tab.setQuickFilterText("*.txt")

        assertEquals(listOf("alpha.txt", "beta.txt"), listNames(tab.listModel))
        assertEquals(0, events.thumbnail)
        assertEquals(0, events.tree)
    }

    fun testAViewEnteredWhileFilteredShowsTheFilteredEntries() {
        val tab = openTab()
        tab.setQuickFilterText("*.txt")

        tab.setViewMode(ViewMode.LIST)
        assertEquals(listOf("alpha.txt", "beta.txt"), listNames(tab.listModel))

        tab.setViewMode(ViewMode.THUMBNAIL)
        assertEquals(listOf("alpha.txt", "beta.txt"), listNames(tab.thumbnailListModel))
        assertEquals(0, tab.listModel.size())

        tab.setQuickFilterText("*.md")
        tab.setViewMode(ViewMode.LIST)
        assertEquals(listOf("notes.md"), listNames(tab.listModel))
        assertEquals(0, tab.thumbnailListModel.size())
    }

    fun testAViewEnteredAfterNavigationShowsTheNewDirectory() {
        val tab = openTab()
        val sub = Files.createDirectory(tempDir.resolve("sub"))
        Files.writeString(sub.resolve("inner.txt"), "i")

        tab.fileOps.launch { tab.navigateTo(sub, requestFocus = false) }
        waitForListing(tab, "inner.txt")
        tab.setViewMode(ViewMode.THUMBNAIL)

        assertEquals(listOf("inner.txt"), listNames(tab.thumbnailListModel))
    }
}
