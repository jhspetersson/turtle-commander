package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import io.github.jhspetersson.turtlecommander.TurtleIntegrationTestCase
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.ViewMode
import io.github.jhspetersson.turtlecommander.ui.setViewMode
import java.nio.file.Files
import java.nio.file.Path

class MoveSelectionFromCursorIntegrationTest : TurtleIntegrationTestCase() {

    private lateinit var tempDir: Path
    private lateinit var panel: FileManagerPanel
    private val parentDisposable = Disposer.newDisposable("turtle-test-move-selection")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-move-selection-")
        for (name in listOf("a.txt", "b.txt", "c.txt", "d.txt", "e.txt", "f.txt")) Files.writeString(tempDir.resolve(name), name)
        panel = newPanel(tempDir, parentDisposable, project.service<FileManagerStateService>())
        waitFor("listing") { "f.txt" in tableNames(tab()) }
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

    private fun tab(): FileTab = panel.getActiveTab()!!

    fun testTheTableStepsFromTheCursorAndNotFromTheFirstSelectedRow() {
        tab().table.setRowSelectionInterval(1, 1)
        tab().table.addRowSelectionInterval(4, 4)

        tab().moveSelection(1)

        assertEquals(5, tab().table.selectionModel.leadSelectionIndex)
    }

    fun testTheListStepsFromTheCursorAndNotFromTheFirstSelectedRow() {
        tab().setViewMode(ViewMode.LIST)
        waitFor("list filled") { tab().list.model.size >= 6 }
        tab().list.setSelectionInterval(1, 1)
        tab().list.addSelectionInterval(4, 4)

        tab().moveSelection(-1)

        assertEquals(3, tab().list.leadSelectionIndex)
    }
}
