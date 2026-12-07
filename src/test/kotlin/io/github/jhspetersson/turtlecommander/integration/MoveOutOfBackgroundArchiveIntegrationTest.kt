package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import io.github.jhspetersson.turtlecommander.TurtleIntegrationTestCase
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.service.FileOperationService
import io.github.jhspetersson.turtlecommander.service.OverwritePolicy
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.tarBytes
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.runTransfer
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.nio.file.Files
import java.nio.file.Path

class MoveOutOfBackgroundArchiveIntegrationTest : TurtleIntegrationTestCase() {

    private lateinit var tempDir: Path
    private lateinit var tarPath: Path
    private lateinit var leftPanel: FileManagerPanel
    private lateinit var rightPanel: FileManagerPanel
    private lateinit var stateService: FileManagerStateService
    private val parentDisposable = Disposer.newDisposable("turtle-test-move-out-background")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-move-out-background-")
        stateService = project.service()
        val left = Files.createDirectories(tempDir.resolve("left"))
        tarPath = left.resolve("data.tar")
        Files.write(tarPath, tarBytes("moved.txt" to "payload".toByteArray(), "stays.txt" to "stays".toByteArray()))
        leftPanel = newPanel(left, parentDisposable, stateService)
        rightPanel = newPanel(Files.createDirectories(tempDir.resolve("right")), parentDisposable, stateService)
        leftPanel.otherPanel = rightPanel
        rightPanel.otherPanel = leftPanel
        stateService.registerPanels(leftPanel, rightPanel, null)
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

    private fun namesOnDisk(): Set<String> =
        TarArchiveInputStream(Files.newInputStream(tarPath)).use { tar ->
            generateSequence { tar.nextEntry }.map { it.name }.toSet()
        }

    private fun openTarInBackgroundTab(): FileTab {
        leftPanel.openArchiveEntryInNewTab(tarPath, "moved.txt", false)
        val tab = leftPanel.getActiveTab()!!
        waitFor("tar opened") { tab.isInsideArchive && "moved.txt" in tableNames(tab) }
        leftPanel.openDirectoryInNewTab(tempDir)
        waitFor("another tab is active") { leftPanel.getActiveTab() !== tab }
        return tab
    }

    fun testMovingOutOfAnArchiveShownInABackgroundTabSavesThatArchive() {
        val tarTab = openTarInBackgroundTab()
        val localTab = rightPanel.getActiveTab()!!
        val destination = tempDir.resolve("right")

        localTab.runTransfer(
            sources = listOf(entryNamed(tarTab, "moved.txt").path),
            destination = destination,
            initialPolicy = OverwritePolicy.OVERWRITE_ALL,
            taskTitle = "Moving files",
            progressVerb = "Moving",
            errorVerb = "move",
            op = project.service<FileOperationService>()::moveFilesWithProgress,
            traverseJunctions = false,
            changesSources = true,
        )

        waitFor("file arrived") { Files.exists(destination.resolve("moved.txt")) }
        assertEquals("payload", Files.readString(destination.resolve("moved.txt")))
        waitFor("archive on disk no longer holds the moved file") { namesOnDisk() == setOf("stays.txt") }
        waitFor("archive tab no longer lists the moved file") { "moved.txt" !in tableNames(tarTab) }
    }
}
