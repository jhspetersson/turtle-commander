package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import io.github.jhspetersson.turtlecommander.TurtleIntegrationTestCase
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.tarBytes
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.enterVfs
import io.github.jhspetersson.turtlecommander.ui.getDisplayPath
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class NewTabInsideNestedArchiveIntegrationTest : TurtleIntegrationTestCase() {

    private lateinit var tempDir: Path
    private lateinit var outerTar: Path
    private lateinit var panel: FileManagerPanel
    private val parentDisposable = Disposer.newDisposable("turtle-test-new-tab-nested")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-new-tab-nested-")
        outerTar = tempDir.resolve("outer.tar")
        val inner = tarBytes("docs/a.txt" to "a".toByteArray(), "top.txt" to "t".toByteArray())
        Files.write(outerTar, tarBytes("box/inner.tar" to inner, "side.txt" to "s".toByteArray()))
        panel = newPanel(tempDir, parentDisposable, project.service<FileManagerStateService>())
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

    private fun openInnerArchive(): FileTab {
        panel.openArchiveEntryInNewTab(outerTar, "box/inner.tar", false)
        val tab = panel.getActiveTab()!!
        waitFor("outer archive opened") { tab.isInsideArchive && "inner.tar" in tableNames(tab) }
        tab.enterVfs(entryNamed(tab, "inner.tar"))
        waitFor("inner archive opened") { tab.vfsStack.size == 2 && "docs" in tableNames(tab) }
        return tab
    }

    fun testAFolderOfANestedArchiveOpensInANewTabInsideThatArchive() {
        val nestedTab = openInnerArchive()
        val docs = nestedTab.currentPath.resolve("docs")

        panel.openDirectoryInNewTab(docs, selectName = "a.txt")
        waitFor("new tab shows the folder of the nested archive") {
            val tab = panel.getActiveTab()
            tab != null && tab !== nestedTab && tab.vfsStack.size == 2 && "a.txt" in tableNames(tab)
        }

        val expected = listOf(outerTar.toString(), "box", "inner.tar", "docs").joinToString(File.separator)
        assertEquals(expected, panel.getActiveTab()!!.getDisplayPath())
    }

    fun testAFolderOfTheOuterArchiveStillOpensThereWhileANestedOneIsShown() {
        val nestedTab = openInnerArchive()
        val box = nestedTab.vfsStack.first().vfs.root.resolve("box")

        panel.openDirectoryInNewTab(box, selectName = "inner.tar")
        waitFor("new tab shows the folder of the outer archive") {
            val tab = panel.getActiveTab()
            tab != null && tab !== nestedTab && tab.vfsStack.size == 1 && "inner.tar" in tableNames(tab)
        }
    }
}
