package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.SimpleColoredComponent
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.service.ColorizationService
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.ColorRule
import io.github.jhspetersson.turtlecommander.settings.PatternKind
import io.github.jhspetersson.turtlecommander.settings.RuleMatcher
import io.github.jhspetersson.turtlecommander.settings.RuleStyle
import io.github.jhspetersson.turtlecommander.settings.SavedColorRule
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileListCellRenderer
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.FileThumbnailCellRenderer
import io.github.jhspetersson.turtlecommander.ui.FileTreeCellRenderer
import io.github.jhspetersson.turtlecommander.ui.StyledFileNameCellRenderer
import java.awt.Font
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.tree.DefaultMutableTreeNode

class ColorRuleFontIntegrationTest : BasePlatformTestCase() {

    private lateinit var tempDir: Path
    private lateinit var tab: FileTab
    private var savedRules = mutableListOf<SavedColorRule>()
    private var savedInitialized = false
    private var savedHighlighting = false
    private val parentDisposable = Disposer.newDisposable("turtle-test-color-rule-font")

    override fun setUp() {
        super.setUp()
        val state = TurtleCommanderSettings.getInstance().state
        savedRules = state.colorRules
        savedInitialized = state.colorRulesInitialized
        savedHighlighting = state.enableFileNameHighlighting
        state.defaultViewMode = "TABLE"
        state.enableFileNameHighlighting = true
        state.colorRulesInitialized = true
        state.colorRules = mutableListOf(
            SavedColorRule.fromRule(
                ColorRule(
                    id = "md",
                    name = "md",
                    priority = 10,
                    matchers = listOf(RuleMatcher.Name(PatternKind.GLOB, "*.md")),
                    style = RuleStyle(fontStyle = Font.BOLD, fontSize = 23),
                ),
            ),
        )
        ColorizationService.getInstance().refreshSnapshot()
        tempDir = Files.createTempDirectory("turtle-test-color-rule-font-")
        Files.writeString(tempDir.resolve("a.md"), "a")
        Files.writeString(tempDir.resolve("b.txt"), "b")
        val panel = FileManagerPanel(project = project, initialPath = tempDir, otherPanelPathProvider = { tempDir })
        panel.parentDisposable = parentDisposable
        panel.restoreState(FileManagerStateService.PanelState(), project.service())
        tab = panel.getActiveTab()!!
        tab.enableFileNameHighlighting = true
        waitFor("listing") { entryNamed("a.md") != null && entryNamed("b.txt") != null }
    }

    override fun tearDown() {
        try {
            val state = TurtleCommanderSettings.getInstance().state
            state.colorRules = savedRules
            state.colorRulesInitialized = savedInitialized
            state.enableFileNameHighlighting = savedHighlighting
            ColorizationService.getInstance().refreshSnapshot()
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

    private fun rowOf(name: String): Int =
        (0 until tab.tableModel.rowCount).firstOrNull { tab.tableModel.getEntryAt(it)?.name == name } ?: -1

    private fun entryNamed(name: String): FileEntry? = rowOf(name).takeIf { it >= 0 }?.let { tab.tableModel.getEntryAt(it) }

    private fun assertRuleFont(component: SimpleColoredComponent) {
        val attributes = component.iterator().apply { next() }.textAttributes
        assertEquals(Font.BOLD, attributes.fontStyle)
        assertEquals(23, component.font.size)
    }

    private fun assertOwnFont(component: SimpleColoredComponent, own: Font) {
        val attributes = component.iterator().apply { next() }.textAttributes
        assertEquals(Font.PLAIN, attributes.fontStyle)
        assertEquals(own.size, component.font.size)
    }

    private fun tableCell(name: String): SimpleColoredComponent {
        val viewRow = tab.table.convertRowIndexToView(rowOf(name))
        tab.table.clearSelection()
        return StyledFileNameCellRenderer(tab, null)
            .getTableCellRendererComponent(tab.table, name, false, false, viewRow, 0) as SimpleColoredComponent
    }

    fun testTheTableShowsARuleFontStyleAndSize() {
        assertRuleFont(tableCell("a.md"))
        assertOwnFont(tableCell("b.txt"), tab.table.font)
    }

    fun testTheListShowsARuleFontStyleAndSize() {
        val renderer = FileListCellRenderer(tab)
        fun cell(name: String) =
            renderer.getListCellRendererComponent(tab.list, entryNamed(name)!!, 7, false, false) as SimpleColoredComponent

        assertRuleFont(cell("a.md"))
        assertOwnFont(cell("b.txt"), tab.list.font)
    }

    fun testTheTreeShowsARuleFontStyleAndSize() {
        val renderer = FileTreeCellRenderer(tab)
        fun cell(name: String) = renderer.getTreeCellRendererComponent(
            tab.tree, DefaultMutableTreeNode(entryNamed(name)!!), false, false, true, 7, false,
        ) as SimpleColoredComponent

        assertRuleFont(cell("a.md"))
        assertOwnFont(cell("b.txt"), tab.tree.font)
    }

    fun testThumbnailNamesShowARuleFontStyleAndSize() {
        val renderer = FileThumbnailCellRenderer(tab)
        fun nameFont(name: String) = ((renderer.getListCellRendererComponent(tab.thumbnailList, entryNamed(name)!!, 7, false, false) as JPanel)
            .getComponent(1) as JLabel).font

        assertTrue(nameFont("a.md").isBold)
        assertEquals(23, nameFont("a.md").size)
        assertEquals(tab.thumbnailList.font, nameFont("b.txt"))
    }
}
