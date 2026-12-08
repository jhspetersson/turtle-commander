package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import io.github.jhspetersson.turtlecommander.TurtleIntegrationTestCase
import io.github.jhspetersson.turtlecommander.dialog.SyncSide
import io.github.jhspetersson.turtlecommander.dialog.SynchronizeDialog
import io.github.jhspetersson.turtlecommander.dialog.syncActionSymbol
import io.github.jhspetersson.turtlecommander.operation.SyncAction
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.getDisplayPath
import io.github.jhspetersson.turtlecommander.ui.runSynchronize
import io.github.jhspetersson.turtlecommander.zipBytes
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.zip.ZipFile

class SynchronizeDirectoriesIntegrationTest : TurtleIntegrationTestCase() {

    private lateinit var tempDir: Path
    private lateinit var left: Path
    private lateinit var right: Path
    private lateinit var leftPanel: FileManagerPanel
    private lateinit var rightPanel: FileManagerPanel
    private lateinit var stateService: FileManagerStateService
    private val parentDisposable = Disposer.newDisposable("turtle-test-synchronize")
    private val noon = 1_700_000_000_000L

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-synchronize-")
        left = Files.createDirectories(tempDir.resolve("left"))
        right = Files.createDirectories(tempDir.resolve("right"))
        put(left, "only-left.txt", "from left")
        put(left, "sub/nested.txt", "nested")
        put(left, "both.txt", "newer", noon + 60_000)
        put(right, "both.txt", "old")
        put(right, "only-right.txt", "from right")
        put(left, "same.txt", "same")
        put(right, "same.txt", "same")
        stateService = project.service()
        leftPanel = newPanel(left, parentDisposable, stateService)
        rightPanel = newPanel(right, parentDisposable, stateService)
        leftPanel.otherPanel = rightPanel
        rightPanel.otherPanel = leftPanel
        stateService.registerPanels(leftPanel, rightPanel, null)
        waitFor("left listing") { "only-left.txt" in tableNames(leftTab()) }
        waitFor("right listing") { "only-right.txt" in tableNames(rightTab()) }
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

    private fun put(root: Path, name: String, text: String, millis: Long = noon): Path {
        val file = root.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
        Files.setLastModifiedTime(file, FileTime.fromMillis(millis))
        return file
    }

    private fun leftTab(): FileTab = leftPanel.getActiveTab()!!

    private fun rightTab(): FileTab = rightPanel.getActiveTab()!!

    private fun sideOf(tab: FileTab) = SyncSide(tab.currentPath, tab.getDisplayPath(), tab.currentVfs?.isReadOnly != true)

    private fun <T> withDialog(block: (SynchronizeDialog) -> T): T {
        val dialog = SynchronizeDialog(project, sideOf(leftTab()), sideOf(rightTab()))
        try {
            return block(dialog)
        } finally {
            dialog.close(0)
        }
    }

    private fun symbols(dialog: SynchronizeDialog): Map<String, String> =
        (0 until dialog.model.rowCount).associate { dialog.model.rowAt(it).item.relativePath to syncActionSymbol(dialog.model.rowAt(it)) }

    fun testTheDialogListsWhatDiffersAndHidesEqualFiles() {
        withDialog { dialog ->
            assertFalse(dialog.isOKActionEnabled)

            dialog.compare()

            assertEquals(
                mapOf("both.txt" to "→", "only-left.txt" to "→", "only-right.txt" to "←", "sub/nested.txt" to "→"),
                symbols(dialog),
            )
            assertTrue(dialog.isOKActionEnabled)
            assertEquals("3 to the right, 1 to the left, 1 equal, 0 skipped", dialog.statusText)

            dialog.model.showEqual = true
            assertEquals("=", symbols(dialog)["same.txt"])
        }
    }

    fun testADirectionCanBeTurnedAroundOrSkippedButNotForAMissingSide() {
        withDialog { dialog ->
            dialog.compare()
            val rows = (0 until dialog.model.rowCount).associateBy { dialog.model.rowAt(it).item.relativePath }

            dialog.model.setAction(intArrayOf(rows.getValue("both.txt")), SyncAction.COPY_TO_LEFT)
            dialog.model.setAction(intArrayOf(rows.getValue("only-left.txt")), SyncAction.COPY_TO_LEFT)
            dialog.model.setAction(intArrayOf(rows.getValue("only-right.txt")), SyncAction.NONE)

            assertEquals("←", symbols(dialog)["both.txt"])
            assertEquals("→", symbols(dialog)["only-left.txt"])
            assertEquals("≠", symbols(dialog)["only-right.txt"])
            val planned = dialog.plannedCopies().associate { it.source.path to it.target }
            assertEquals(left.resolve("both.txt"), planned[right.resolve("both.txt")])
            assertFalse(right.resolve("only-right.txt") in planned)
        }
    }

    fun testSynchronizingMakesBothFoldersHoldTheSameFilesAndRelistsBothPanels() {
        val copies = withDialog { dialog ->
            dialog.compare()
            dialog.plannedCopies()
        }

        leftTab().runSynchronize(copies, left, right)

        waitFor("left panel lists the file from the right") { "only-right.txt" in tableNames(leftTab()) }
        waitFor("right panel lists the files from the left") { tableNames(rightTab()).containsAll(listOf("only-left.txt", "sub")) }
        assertEquals("newer", Files.readString(right.resolve("both.txt")))
        assertEquals("nested", Files.readString(right.resolve("sub/nested.txt")))
        assertEquals("from right", Files.readString(left.resolve("only-right.txt")))
        withDialog { dialog ->
            dialog.compare()
            assertEquals(0, dialog.model.rowCount)
            assertFalse(dialog.isOKActionEnabled)
        }
    }

    fun testSynchronizingIntoAZipSavesTheArchive() {
        val zip = tempDir.resolve("pack.zip")
        Files.write(zip, zipBytes("kept.txt" to "kept".toByteArray()))
        rightPanel.openArchiveEntryInNewTab(zip, "kept.txt", false)
        waitFor("zip opened") { rightTab().isInsideArchive && "kept.txt" in tableNames(rightTab()) }

        val copies = withDialog { dialog ->
            dialog.compare()
            dialog.model.setAction((0 until dialog.model.rowCount).toList().toIntArray(), SyncAction.COPY_TO_RIGHT)
            dialog.plannedCopies()
        }
        leftTab().runSynchronize(copies, left, rightTab().currentPath)

        waitFor("zip on disk holds the copied files") {
            runCatching { ZipFile(zip.toFile()).use { file -> file.entries().asSequence().map { it.name }.toSet() } }
                .getOrDefault(emptySet())
                .containsAll(listOf("kept.txt", "only-left.txt", "sub/nested.txt"))
        }
        waitFor("zip tab lists the copied files") { "only-left.txt" in tableNames(rightTab()) }
    }
}
