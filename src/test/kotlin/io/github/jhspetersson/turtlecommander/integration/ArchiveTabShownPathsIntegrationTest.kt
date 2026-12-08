package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import io.github.jhspetersson.turtlecommander.TurtleIntegrationTestCase
import io.github.jhspetersson.turtlecommander.action.entryFullPath
import io.github.jhspetersson.turtlecommander.dialog.PropertiesDialog
import io.github.jhspetersson.turtlecommander.dialog.propertiesTimeText
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.tarBytes
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.shownParentPath
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class ArchiveTabShownPathsIntegrationTest : TurtleIntegrationTestCase() {

    private lateinit var tempDir: Path
    private lateinit var tarPath: Path
    private lateinit var panel: FileManagerPanel
    private val parentDisposable = Disposer.newDisposable("turtle-test-shown-paths")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-shown-paths-")
        tarPath = tempDir.resolve("data.tar")
        Files.write(tarPath, tarBytes("sub/deep/x.txt" to "x".toByteArray(), "top.txt" to "t".toByteArray()))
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

    private fun openTarAt(entryName: String, listed: String): FileTab {
        panel.openArchiveEntryInNewTab(tarPath, entryName, false)
        val tab = panel.getActiveTab()!!
        waitFor("tar opened") { tab.isInsideArchive && listed in tableNames(tab) }
        return tab
    }

    fun testTheParentOfAFolderInsideAnArchiveIsTheFolderAboveItInTheArchive() {
        val tab = openTarAt("sub/deep/x.txt", "x.txt")

        assertEquals(tarPath.toString() + File.separator + "sub", tab.shownParentPath())
    }

    fun testTheParentOfAnArchiveRootIsTheFolderHoldingTheArchive() {
        val tab = openTarAt("top.txt", "top.txt")

        assertEquals(tempDir.toString(), tab.shownParentPath())
    }

    fun testTheParentOfAnOrdinaryFolderIsItsParent() {
        assertEquals(tempDir.parent.toString(), panel.getActiveTab()!!.shownParentPath())
    }

    fun testPropertiesShowTheArchivePathOfAnEntry() {
        val tab = openTarAt("sub/deep/x.txt", "x.txt")
        val entry = entryNamed(tab, "x.txt")
        val shown = listOf(tarPath.toString(), "sub", "deep").joinToString(File.separator)

        val dialog = PropertiesDialog(project, entry, entryFullPath(entry, tab))
        try {
            assertEquals(shown + File.separator + "x.txt", dialog.pathText)
            assertEquals(shown, dialog.locationText)
        } finally {
            dialog.close(0)
        }
    }

    fun testPropertiesOfAnOrdinaryFileShowItsPath() {
        waitFor("listing") { "data.tar" in tableNames(panel.getActiveTab()!!) }
        val entry = entryNamed(panel.getActiveTab()!!, "data.tar")

        val dialog = PropertiesDialog(project, entry)
        try {
            assertEquals(tarPath.toString(), dialog.pathText)
            assertEquals(tempDir.toString(), dialog.locationText)
        } finally {
            dialog.close(0)
        }
    }

    fun testATimestampAtTheEpochIsShownAsADate() {
        assertEquals("-", propertiesTimeText(null))
        assertFalse(propertiesTimeText(0L) == "-")
        assertTrue(propertiesTimeText(0L).contains("19"))
    }
}
