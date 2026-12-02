package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import java.nio.file.Files
import java.nio.file.Path

class NestedListingRevalidateIntegrationTest : BasePlatformTestCase() {

    private lateinit var tempDir: Path
    private lateinit var tab: FileTab
    private val parentDisposable = Disposer.newDisposable("turtle-test-nested-listing-revalidate")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-nested-listing-revalidate-")
        Files.writeString(tempDir.resolve("top.txt"), "top")
        Files.createDirectories(tempDir.resolve("sub/inner"))
        Files.writeString(tempDir.resolve("sub/inner/deep.txt"), "deep")
        val panel = FileManagerPanel(project = project, initialPath = tempDir, otherPanelPathProvider = { tempDir })
        panel.parentDisposable = parentDisposable
        panel.restoreState(FileManagerStateService.PanelState(), project.service())
        tab = panel.getActiveTab()!!
        waitFor("listing") { "top.txt" in tableNames() }
        tab.setShowAllNestedFiles(true)
        waitFor("nested listing") { "deep.txt" in tableNames() }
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

    private fun settle() {
        repeat(10) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(50)
        }
    }

    private fun tableNames(): List<String> =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it)?.name }

    fun testAnUnchangedTreeIsNotListedAgain() {
        val before = tab.navigationGeneration.get()
        tab.refresh()
        waitFor("relist") { tab.navigationGeneration.get() > before }
        settle()
        val generation = tab.navigationGeneration.get()

        tab.revalidateIfStale()
        settle()

        assertEquals(generation, tab.navigationGeneration.get())
    }

    fun testAFileAddedDeepInTheTreeIsPickedUp() {
        Files.writeString(tempDir.resolve("sub/inner/added.txt"), "added")

        tab.revalidateIfStale()

        waitFor("relist") { "added.txt" in tableNames() }
    }

    fun testAnExplicitRefreshStillListsAgain() {
        val generation = tab.navigationGeneration.get()

        tab.refresh()

        waitFor("relist") { tab.navigationGeneration.get() > generation }
    }
}
