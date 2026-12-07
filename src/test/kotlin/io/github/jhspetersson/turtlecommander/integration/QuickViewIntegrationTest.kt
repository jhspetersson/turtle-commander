package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import io.github.jhspetersson.turtlecommander.TurtleIntegrationTestCase
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.PanelLayout
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.QuickViewContent
import io.github.jhspetersson.turtlecommander.zipBytes
import java.nio.file.Files
import java.nio.file.Path

class QuickViewIntegrationTest : TurtleIntegrationTestCase() {

    private lateinit var tempDir: Path
    private lateinit var leftPanel: FileManagerPanel
    private lateinit var rightPanel: FileManagerPanel
    private lateinit var stateService: FileManagerStateService
    private val parentDisposable = Disposer.newDisposable("turtle-test-quick-view")

    override fun setUp() {
        super.setUp()
        val settings = TurtleCommanderSettings.getInstance().state
        settings.defaultViewMode = "TABLE"
        settings.panelLayout = PanelLayout.HORIZONTAL.name
        tempDir = Files.createTempDirectory("turtle-test-quick-view-")
        val left = Files.createDirectories(tempDir.resolve("left"))
        Files.writeString(left.resolve("a.txt"), "alpha")
        Files.writeString(left.resolve("b.strange"), "beta")
        Files.createDirectories(left.resolve("sub"))
        Files.write(left.resolve("pack.zip"), zipBytes("inner.txt" to "inside".toByteArray()))
        stateService = project.service()
        leftPanel = newPanel(left, parentDisposable, stateService)
        rightPanel = newPanel(Files.createDirectories(tempDir.resolve("right")), parentDisposable, stateService)
        leftPanel.otherPanel = rightPanel
        rightPanel.otherPanel = leftPanel
        stateService.registerPanels(leftPanel, rightPanel, null)
        waitFor("left listing") { tableNames(leftTab()).contains("a.txt") }
        stateService.noteFocusOwner(leftTab().table)
    }

    override fun tearDown() {
        try {
            TurtleCommanderSettings.getInstance().state.panelLayout = PanelLayout.HORIZONTAL.name
            Disposer.dispose(parentDisposable)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            tempDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun leftTab(): FileTab = leftPanel.getActiveTab()!!

    private fun putCursorOn(tab: FileTab, name: String) {
        val row = (0 until tab.table.rowCount).first {
            tab.tableModel.getEntryAt(tab.table.convertRowIndexToModel(it))?.name == name
        }
        tab.table.setRowSelectionInterval(row, row)
    }

    private fun shownText(): String? = (rightPanel.quickView?.shownContent as? QuickViewContent.Text)?.text

    private fun waitForPreviewOf(name: String) =
        waitFor("preview of $name") { rightPanel.quickView?.shownEntry?.name == name }

    fun testQuickViewFollowsTheCursorOfTheActivePanel() {
        putCursorOn(leftTab(), "a.txt")
        stateService.toggleQuickView()

        assertTrue(rightPanel.isQuickViewShown)
        assertFalse(leftPanel.isQuickViewShown)
        waitForPreviewOf("a.txt")
        assertEquals("alpha", shownText())

        putCursorOn(leftTab(), "b.strange")
        waitForPreviewOf("b.strange")
        assertEquals("beta", shownText())

        putCursorOn(leftTab(), "sub")
        waitForPreviewOf("sub")
        assertEquals(QuickViewContent.Folder(0, 0, true), rightPanel.quickView?.shownContent)
    }

    fun testSecondToggleRestoresTheTabs() {
        stateService.toggleQuickView()
        stateService.toggleQuickView()

        assertFalse(rightPanel.isQuickViewShown)
        assertNull(rightPanel.quickView)
    }

    fun testActivePanelStaysTheBrowsedOneWhileQuickViewIsShown() {
        stateService.toggleQuickView()
        stateService.noteFocusOwner(rightPanel.quickView)

        assertSame(leftPanel, stateService.getActivePanel())
        stateService.switchToOtherPanel()
        assertSame(leftPanel, stateService.getActivePanel())
        assertTrue(rightPanel.isQuickViewShown)
    }

    fun testShowingSomethingInThePreviewPanelClosesQuickView() {
        stateService.toggleQuickView()

        rightPanel.openDirectoryInNewTab(tempDir)

        assertFalse(rightPanel.isQuickViewShown)
    }

    fun testSinglePanelLayoutHasNoQuickView() {
        TurtleCommanderSettings.getInstance().state.panelLayout = PanelLayout.SINGLE.name

        assertFalse(stateService.canToggleQuickView())
        stateService.toggleQuickView()

        assertFalse(rightPanel.isQuickViewShown)
        assertFalse(leftPanel.isQuickViewShown)
    }

    fun testQuickViewShowsAFileInsideAnArchive() {
        val tab = leftTab()
        putCursorOn(tab, "pack.zip")
        tab.openSelectedEntry()
        waitFor("archive listing") { tableNames(tab).contains("inner.txt") }
        putCursorOn(tab, "inner.txt")

        stateService.toggleQuickView()

        waitForPreviewOf("inner.txt")
        assertEquals("inside", shownText())
    }

    fun testQuickViewFollowsTheSelectedTab() {
        putCursorOn(leftTab(), "a.txt")
        stateService.toggleQuickView()
        waitForPreviewOf("a.txt")

        leftPanel.openDirectoryInNewTab(tempDir.resolve("right"))

        waitFor("empty preview") { rightPanel.quickView?.shownEntry == null && rightPanel.quickView?.shownContent is QuickViewContent.Message }
    }
}
