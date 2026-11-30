package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.RenameIntoPath
import io.github.jhspetersson.turtlecommander.ui.performRename
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.nio.file.Files
import java.nio.file.Path

class RenameIntoPathIntegrationTest : BasePlatformTestCase() {

    private lateinit var tempDir: Path
    private lateinit var workDir: Path
    private lateinit var tar: Path
    private lateinit var panel: FileManagerPanel
    private val parentDisposable = Disposer.newDisposable("turtle-test-rename-into-path")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-rename-into-path-")
        workDir = Files.createDirectories(tempDir.resolve("work"))
        Files.writeString(workDir.resolve("a.txt"), "aaa")
        Files.createDirectories(workDir.resolve("sub"))
        tar = tempDir.resolve("data.tar")
        TarArchiveOutputStream(Files.newOutputStream(tar)).use { out ->
            val bytes = "inside".toByteArray()
            val entry = TarArchiveEntry("dir/a.txt")
            entry.size = bytes.size.toLong()
            out.putArchiveEntry(entry)
            out.write(bytes)
            out.closeArchiveEntry()
        }
        panel = FileManagerPanel(project = project, initialPath = workDir, otherPanelPathProvider = { workDir })
        panel.parentDisposable = parentDisposable
        panel.restoreState(FileManagerStateService.PanelState(), project.service())
        waitFor("first listing") { "a.txt" in tableNames(panel.getActiveTab()!!) }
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
        repeat(150) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            if (condition()) return
            Thread.sleep(100)
        }
        fail("Timed out waiting for $description")
    }

    private fun tableNames(tab: FileTab): List<String> =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it)?.name }

    private fun entryNamed(tab: FileTab, name: String): FileEntry =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it) }.first { it.name == name }

    private val asked = mutableListOf<RenameIntoPath>()

    private fun rename(tab: FileTab, name: String, newName: String, accept: Boolean = true) {
        tab.confirmRenameIntoPath = { asked.add(it); accept }
        val job = tab.performRename(entryNamed(tab, name), newName)
        waitFor("rename to finish") { job.isCompleted }
    }

    fun testANewPathCreatesItsDirectoriesAfterAsking() {
        val tab = panel.getActiveTab()!!

        rename(tab, "a.txt", "x/y/b.txt")

        assertEquals(listOf(workDir.resolve("x"), workDir.resolve("x").resolve("y")), asked.single().newDirectories)
        assertEquals("aaa", Files.readString(workDir.resolve("x").resolve("y").resolve("b.txt")))
        assertFalse(Files.exists(workDir.resolve("a.txt")))
        waitFor("the new directory to be listed") { "x" in tableNames(tab) && "a.txt" !in tableNames(tab) }
    }

    fun testDecliningCreatesNothing() {
        val tab = panel.getActiveTab()!!

        rename(tab, "a.txt", "x/y/b.txt", accept = false)

        assertEquals(1, asked.size)
        assertTrue(Files.exists(workDir.resolve("a.txt")))
        assertFalse(Files.exists(workDir.resolve("x")))
    }

    fun testAnExistingDirectoryIsUsedWithoutAsking() {
        val tab = panel.getActiveTab()!!

        rename(tab, "a.txt", "sub/moved.txt")

        assertTrue(asked.isEmpty())
        assertEquals("aaa", Files.readString(workDir.resolve("sub").resolve("moved.txt")))
        assertFalse(Files.exists(workDir.resolve("a.txt")))
    }

    fun testAPathThroughTheParentIsFollowed() {
        val tab = panel.getActiveTab()!!

        rename(tab, "a.txt", "../up/a.txt")

        assertEquals(listOf(tempDir.resolve("up")), asked.single().newDirectories)
        assertEquals("aaa", Files.readString(tempDir.resolve("up").resolve("a.txt")))
    }

    fun testAnExistingTargetIsNotReplaced() {
        val tab = panel.getActiveTab()!!
        Files.writeString(workDir.resolve("sub").resolve("taken.txt"), "old")

        rename(tab, "a.txt", "sub/taken.txt")

        assertEquals("old", Files.readString(workDir.resolve("sub").resolve("taken.txt")))
        assertTrue(Files.exists(workDir.resolve("a.txt")))
    }

    fun testADirectoryCannotBeMovedIntoItself() {
        val tab = panel.getActiveTab()!!

        rename(tab, "sub", "sub/inner/sub")

        assertTrue(asked.isEmpty())
        assertTrue(Files.isDirectory(workDir.resolve("sub")))
        assertFalse(Files.exists(workDir.resolve("sub").resolve("inner")))
    }
}
