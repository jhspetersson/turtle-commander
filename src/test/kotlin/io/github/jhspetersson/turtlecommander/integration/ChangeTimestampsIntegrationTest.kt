package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.dialog.ChangeTimestampsDialog
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.operation.FileTimestamps
import io.github.jhspetersson.turtlecommander.operation.TimestampRequest
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.performChangeTimestamps
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant

class ChangeTimestampsIntegrationTest : BasePlatformTestCase() {

    private lateinit var tempDir: Path
    private lateinit var panel: FileManagerPanel
    private val parentDisposable = Disposer.newDisposable("turtle-test-change-timestamps")
    private val then = FileTime.from(Instant.parse("2001-02-03T04:05:06Z"))

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-change-timestamps-")
        Files.writeString(tempDir.resolve("a.txt"), "aaa")
        Files.writeString(tempDir.resolve("b.txt"), "bbb")
        Files.writeString(Files.createDirectories(tempDir.resolve("sub")).resolve("inner.txt"), "inner")
        TarArchiveOutputStream(Files.newOutputStream(tempDir.resolve("data.tar"))).use { tar ->
            for (name in listOf("keep.txt", "touched.txt")) {
                val bytes = "content of $name".toByteArray()
                val entry = TarArchiveEntry(name)
                entry.size = bytes.size.toLong()
                entry.setModTime(1_500_000_000_000L)
                tar.putArchiveEntry(entry)
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
        panel = FileManagerPanel(project = project, initialPath = tempDir, otherPanelPathProvider = { tempDir })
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

    private fun select(tab: FileTab, vararg names: String) {
        tab.table.clearSelection()
        for (row in 0 until tab.table.rowCount) {
            val entry = tab.tableModel.getEntryAt(tab.table.convertRowIndexToModel(row)) ?: continue
            if (entry.name in names) tab.table.addRowSelectionInterval(row, row)
        }
    }

    private fun shownModified(tab: FileTab, name: String): FileTime? =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it) }.first { it.name == name }.lastModified

    private fun runChange(tab: FileTab, request: TimestampRequest?): List<Triple<List<String>, FileTimestamps?, Boolean>> {
        val asked = mutableListOf<Triple<List<String>, FileTimestamps?, Boolean>>()
        tab.timestampPrompt = { entries: List<FileEntry>, current: FileTimestamps?, insideArchive: Boolean ->
            asked.add(Triple(entries.map { it.name }, current, insideArchive))
            request
        }
        val job = tab.performChangeTimestamps()!!
        waitFor("timestamp change") { job.isCompleted }
        return asked
    }

    fun testModifiedTimeOfTheSelectionIsChangedAndShown() {
        val tab = panel.getActiveTab()!!
        select(tab, "a.txt", "b.txt")

        val asked = runChange(tab, TimestampRequest(FileTimestamps(modified = then), includeContents = false))

        assertEquals(listOf(Triple(listOf("a.txt", "b.txt"), null, false)), asked)
        assertEquals(then, Files.getLastModifiedTime(tempDir.resolve("a.txt")))
        assertEquals(then, Files.getLastModifiedTime(tempDir.resolve("b.txt")))
        waitFor("the listing to show the new time") { shownModified(tab, "a.txt") == then }
    }

    fun testASingleEntryIsOfferedItsCurrentTimes() {
        val tab = panel.getActiveTab()!!
        Files.setLastModifiedTime(tempDir.resolve("a.txt"), then)
        select(tab, "a.txt")

        val asked = runChange(tab, null)

        assertEquals(then, asked.single().second!!.modified)
        assertNotNull(asked.single().second!!.accessed)
    }

    fun testCancellingChangesNothing() {
        val tab = panel.getActiveTab()!!
        val before = Files.getLastModifiedTime(tempDir.resolve("a.txt"))
        select(tab, "a.txt")

        runChange(tab, null)

        assertEquals(before, Files.getLastModifiedTime(tempDir.resolve("a.txt")))
    }

    fun testContentsOfADirectoryAreChangedOnlyWhenAsked() {
        val tab = panel.getActiveTab()!!
        val inner = tempDir.resolve("sub").resolve("inner.txt")
        val before = Files.getLastModifiedTime(inner)
        select(tab, "sub")

        runChange(tab, TimestampRequest(FileTimestamps(modified = then), includeContents = false))
        assertEquals(then, Files.getLastModifiedTime(tempDir.resolve("sub")))
        assertEquals(before, Files.getLastModifiedTime(inner))

        select(tab, "sub")
        runChange(tab, TimestampRequest(FileTimestamps(modified = then), includeContents = true))
        assertEquals(then, Files.getLastModifiedTime(inner))
        assertEquals(then, Files.getLastModifiedTime(tempDir.resolve("sub")))
    }

    fun testModifiedTimeInsideAnArchiveIsSavedWithTheContentIntact() {
        panel.openArchiveEntryInNewTab(tempDir.resolve("data.tar"), "touched.txt", false)
        val tab = panel.getActiveTab()!!
        waitFor("tar opened") { tab.isInsideArchive && "touched.txt" in tableNames(tab) }
        select(tab, "touched.txt")

        val asked = runChange(tab, TimestampRequest(FileTimestamps(modified = then), includeContents = false))

        assertTrue(asked.single().third)
        val entries = TarArchiveInputStream(Files.newInputStream(tempDir.resolve("data.tar"))).use { tar ->
            generateSequence { tar.nextEntry }.associate { it.name to (it.modTime.time to String(tar.readAllBytes())) }
        }
        assertEquals(then.toMillis() to "content of touched.txt", entries["touched.txt"])
        assertEquals(1_500_000_000_000L to "content of keep.txt", entries["keep.txt"])
    }

    fun testTheDialogRejectsBadInputAndBuildsTheRequest() {
        val entry = FileEntry("sub", tempDir.resolve("sub"), true, 0, then, then, permissions = "")
        val dialog = ChangeTimestampsDialog(
            project, listOf(entry), FileTimestamps(then, then, then),
            creationEditable = false, accessEditable = true,
            clock = { Instant.parse("2020-01-01T00:00:00Z") },
        )
        try {
            assertNotNull(dialog.doValidate())
            assertFalse(dialog.createdRow.check.isEnabled)
            assertFalse(dialog.modifiedRow.field.isEnabled)

            dialog.modifiedRow.check.isSelected = true
            assertTrue(dialog.modifiedRow.field.isEnabled)
            assertNull(dialog.doValidate())
            assertEquals(TimestampRequest(FileTimestamps(modified = then), includeContents = false), dialog.request())

            dialog.modifiedRow.field.text = "2001-02-30 00:00:00"
            assertSame(dialog.modifiedRow.field, dialog.doValidate()!!.component)

            dialog.modifiedRow.check.isSelected = false
            dialog.accessedRow.nowButton.doClick()
            dialog.includeContents.isSelected = true
            assertNull(dialog.doValidate())
            assertEquals(
                TimestampRequest(
                    FileTimestamps(accessed = FileTime.from(Instant.parse("2020-01-01T00:00:00Z"))),
                    includeContents = true,
                ),
                dialog.request(),
            )
        } finally {
            dialog.close(0)
        }
    }
}
