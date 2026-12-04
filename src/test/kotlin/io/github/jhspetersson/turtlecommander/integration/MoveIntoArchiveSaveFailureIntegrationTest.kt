package io.github.jhspetersson.turtlecommander.integration

import com.intellij.notification.Notification
import com.intellij.notification.NotificationsManager
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.service.OverwritePolicy
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.runTransfer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

class MoveIntoArchiveSaveFailureIntegrationTest : BasePlatformTestCase() {

    private val longName = "a".repeat(60) + ".txt"
    private lateinit var tempDir: Path
    private lateinit var left: Path
    private lateinit var pakPath: Path
    private lateinit var leftPanel: FileManagerPanel
    private lateinit var rightPanel: FileManagerPanel
    private lateinit var stateService: FileManagerStateService
    private val parentDisposable = Disposer.newDisposable("turtle-test-move-into-archive-failure")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-move-into-archive-failure-")
        stateService = project.service()
        left = Files.createDirectories(tempDir.resolve("left"))
        Files.writeString(left.resolve(longName), "long")
        Files.writeString(left.resolve("fine.txt"), "fine")
        Files.writeString(left.resolve("old.txt"), "replacement")
        Files.writeString(Files.createDirectory(left.resolve("folder")).resolve("inner.txt"), "inner")
        pakPath = Files.createDirectories(tempDir.resolve("right")).resolve("data.pak")
        Files.write(pakPath, pakBytes("existing.txt" to "e".toByteArray(), "old.txt" to "old".toByteArray()))
        leftPanel = createPanel(left)
        rightPanel = createPanel(pakPath.parent)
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

    private fun pakBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val data = ByteArrayOutputStream()
        val directory = ByteBuffer.allocate(entries.size * 64).order(ByteOrder.LITTLE_ENDIAN)
        for ((name, bytes) in entries) {
            directory.put(name.toByteArray().copyOf(56))
            directory.putInt(12 + data.size())
            directory.putInt(bytes.size)
            data.write(bytes)
        }
        val header = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        header.put("PACK".toByteArray())
        header.putInt(12 + data.size())
        header.putInt(directory.capacity())
        return header.array() + data.toByteArray() + directory.array()
    }

    private fun createPanel(root: Path): FileManagerPanel {
        val panel = FileManagerPanel(project = project, initialPath = root, otherPanelPathProvider = { root })
        panel.parentDisposable = parentDisposable
        panel.restoreState(FileManagerStateService.PanelState(), stateService)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        return panel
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

    private fun read(path: Path): String? = if (Files.isRegularFile(path)) Files.readString(path) else null

    fun testFilesMovedIntoAnArchiveThatCannotBeSavedAreNotLost() {
        rightPanel.openArchiveEntryInNewTab(pakPath, "existing.txt", false)
        val pakTab = rightPanel.getActiveTab()!!
        waitFor("pak opened") { pakTab.currentVfs?.owns(pakTab.currentPath) == true && "existing.txt" in tableNames(pakTab) }
        val archiveRoot = pakTab.currentPath
        val original = Files.readAllBytes(pakPath)
        val sources = listOf(longName, "fine.txt", "old.txt", "folder").map { left.resolve(it) }
        val localTab = leftPanel.getTabAt(0)!!

        localTab.runTransfer(
            sources = sources,
            destination = archiveRoot,
            initialPolicy = OverwritePolicy.OVERWRITE_ALL,
            taskTitle = "Moving files",
            progressVerb = "Moving",
            errorVerb = "move",
            op = localTab.fileOps::moveFilesWithProgress,
            traverseJunctions = false,
            changesSources = true,
        )

        waitFor("the failed save to be reported") {
            NotificationsManager.getNotificationsManager()
                .getNotificationsOfType(Notification::class.java, project)
                .any { "were not saved" in it.content }
        }
        waitFor("the sources to be back") {
            read(left.resolve(longName)) == "long" &&
                read(left.resolve("fine.txt")) == "fine" &&
                read(left.resolve("old.txt")) == "replacement" &&
                read(left.resolve("folder").resolve("inner.txt")) == "inner"
        }
        assertEquals(original.toList(), Files.readAllBytes(pakPath).toList())
        val root = pakTab.currentVfs!!.root
        assertFalse(Files.exists(root.resolve(longName)))
        assertFalse(Files.exists(root.resolve("fine.txt")))
        assertFalse(Files.exists(root.resolve("folder")))
    }

    fun testFilesMovedIntoAnArchiveThatCanBeSavedAreGoneFromTheSource() {
        rightPanel.openArchiveEntryInNewTab(pakPath, "existing.txt", false)
        val pakTab = rightPanel.getActiveTab()!!
        waitFor("pak opened") { pakTab.currentVfs?.owns(pakTab.currentPath) == true && "existing.txt" in tableNames(pakTab) }
        val before = Files.size(pakPath)
        val localTab = leftPanel.getTabAt(0)!!

        localTab.runTransfer(
            sources = listOf(left.resolve("fine.txt"), left.resolve("folder")),
            destination = pakTab.currentPath,
            initialPolicy = OverwritePolicy.OVERWRITE_ALL,
            taskTitle = "Moving files",
            progressVerb = "Moving",
            errorVerb = "move",
            op = localTab.fileOps::moveFilesWithProgress,
            traverseJunctions = false,
            changesSources = true,
        )

        waitFor("the archive to grow") { Files.size(pakPath) > before }
        assertFalse(Files.exists(left.resolve("fine.txt")))
        assertFalse(Files.exists(left.resolve("folder")))
    }
}
