package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import io.github.jhspetersson.turtlecommander.TurtleIntegrationTestCase
import io.github.jhspetersson.turtlecommander.action.FileCopyBuffer
import io.github.jhspetersson.turtlecommander.action.pruneMovedEntriesFromCutBuffer
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.service.OverwritePolicy
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import io.github.jhspetersson.turtlecommander.ui.enterVfs
import io.github.jhspetersson.turtlecommander.ui.exitVfs
import io.github.jhspetersson.turtlecommander.ui.performRename
import io.github.jhspetersson.turtlecommander.ui.runTransfer
import io.github.jhspetersson.turtlecommander.vfs.VfsWriteLocks
import io.github.jhspetersson.turtlecommander.zipBytes
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream

class ZipReopenStalePathsIntegrationTest : TurtleIntegrationTestCase() {

    private lateinit var stateService: FileManagerStateService
    private lateinit var tempDir: Path
    private lateinit var outerZip: Path
    private lateinit var leftPanel: FileManagerPanel
    private lateinit var rightPanel: FileManagerPanel
    private val parentDisposable = Disposer.newDisposable("turtle-test-zip-reopen-stale-paths")

    override fun setUp() {
        super.setUp()
        stateService = project.service()
        notifications().forEach { it.expire() }
        tempDir = Files.createTempDirectory("turtle-test-zip-reopen-")
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        outerZip = tempDir.resolve("outer.zip")
        Files.write(
            outerZip,
            zipBytes(
                "d1/x.txt" to "x".toByteArray(),
                "d2/keep.txt" to "keep".toByteArray(),
                "a.txt" to "a".toByteArray(),
                "inner.zip" to zipBytes("old.txt" to "payload".toByteArray()),
            ),
        )
        leftPanel = createPanel()
        rightPanel = createPanel()
        leftPanel.otherPanel = rightPanel
        rightPanel.otherPanel = leftPanel
        stateService.registerPanels(leftPanel, rightPanel, null)
    }

    override fun tearDown() {
        try {
            FileCopyBuffer.isCut = false
            FileCopyBuffer.entries = emptyList()
            notifications().forEach { it.expire() }
            Disposer.dispose(parentDisposable)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            tempDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun saveProblems(): List<String> =
        notifications().map { it.content }.filter { "is not available" !in it }

    private fun entriesOnDisk(): Map<String, ByteArray>? = try {
        ZipInputStream(ByteArrayInputStream(Files.readAllBytes(outerZip))).use { zip ->
            generateSequence { zip.nextEntry }.filter { !it.isDirectory }.associate { it.name to zip.readBytes() }
        }
    } catch (_: Exception) {
        null
    }

    private fun outerFilesOnDisk(): Set<String>? = entriesOnDisk()?.keys

    private fun innerFilesOnDisk(): Set<String>? = entriesOnDisk()?.get("inner.zip")?.let { bytes ->
        ZipInputStream(ByteArrayInputStream(bytes)).use { inner -> generateSequence { inner.nextEntry }.map { it.name }.toSet() }
    }

    private fun createPanel(): FileManagerPanel = newPanel(tempDir, parentDisposable, stateService)

    override fun waitFailureDetails(): String = "notifications: ${notifications().map { it.content }}"

    private fun openInOuter(panel: FileManagerPanel, directory: String, marker: String): FileTab {
        panel.openArchiveEntryInNewTab(outerZip, directory, true)
        val tab = panel.getActiveTab()!!
        waitFor("tab at outer.zip/$directory") { tab.isInsideArchive && marker in tableNames(tab) }
        return tab
    }

    private fun openInner(panel: FileManagerPanel): FileTab {
        val tab = openInOuter(panel, "", "inner.zip")
        tab.enterVfs(entryNamed(tab, "inner.zip"))
        waitFor("tab inside inner.zip") { tab.vfsStack.size == 2 && "old.txt" in tableNames(tab) }
        return tab
    }

    private fun transfer(tab: FileTab, sources: List<Path>, move: Boolean, onFinished: (suspend () -> Unit)? = null) {
        tab.runTransfer(
            sources = sources,
            destination = tab.currentPath,
            initialPolicy = OverwritePolicy.OVERWRITE_ALL,
            taskTitle = if (move) "Moving files" else "Copying files",
            progressVerb = if (move) "Moving" else "Copying",
            errorVerb = if (move) "move" else "copy",
            op = { from, to, policy, onProgress, onOverwriteConfirm, onError, isCancelled ->
                if (move) {
                    tab.fileOps.moveFilesWithProgress(from, to, policy, onProgress, onOverwriteConfirm, onError, isCancelled)
                } else {
                    tab.fileOps.copyFilesWithProgress(from, to, policy, onProgress, onOverwriteConfirm, onError, isCancelled)
                }
            },
            changesSources = move,
            onTransferFinished = onFinished,
        )
    }

    private fun closeArchives(vararg tabs: FileTab) {
        val locks = tabs.mapNotNull { tab -> tab.vfsStack.firstOrNull()?.let { VfsWriteLocks.of(it.vfs) } }
        tabs.forEach { it.closeVfsStackAsync() }
        waitFor("tabs left the archive") { tabs.none { it.isInsideArchive } }
        waitFor("archive saves finished") { locks.none { it.isLocked } }
    }

    fun testCutAndPasteInsideAZipSettlesTheCutBuffer() {
        val from = openInOuter(leftPanel, "d1", "x.txt")
        val cut = listOf(entryNamed(from, "x.txt"))
        FileCopyBuffer.isCut = true
        FileCopyBuffer.entries = cut
        val to = openInOuter(leftPanel, "d2", "keep.txt")

        transfer(to, cut.map { it.path }, move = true) { pruneMovedEntriesFromCutBuffer(cut) }

        waitFor("the moved file is listed") { "x.txt" in tableNames(to) }
        waitFor("the cut buffer is empty") { FileCopyBuffer.entries.isEmpty() }
        closeArchives(from, to)
        assertEquals(setOf("d2/x.txt", "d2/keep.txt", "a.txt", "inner.zip"), outerFilesOnDisk())
    }

    fun testAZipEntryCopiedOnceCanBePastedAgainAfterTheZipWasSaved() {
        val from = openInOuter(leftPanel, "d1", "x.txt")
        val copied = listOf(entryNamed(from, "x.txt").path)
        val first = openInOuter(leftPanel, "d2", "keep.txt")
        transfer(first, copied, move = false)
        waitFor("first paste listed") { "x.txt" in tableNames(first) }
        val second = openInOuter(rightPanel, "", "a.txt")

        transfer(second, copied, move = false)

        waitFor("second paste listed") { "x.txt" in tableNames(second) }
        closeArchives(from, first, second)
        assertEquals(setOf("d1/x.txt", "d2/x.txt", "d2/keep.txt", "x.txt", "a.txt", "inner.zip"), outerFilesOnDisk())
    }

    fun testMovingFromAZipIntoAnArchiveNestedInItRemovesTheSource() {
        val outer = openInOuter(leftPanel, "", "a.txt")
        val inner = openInner(rightPanel)

        transfer(inner, listOf(entryNamed(outer, "a.txt").path), move = true)

        waitFor("the nested archive lists the file") { "a.txt" in tableNames(inner) }
        waitFor("the outer zip no longer lists it") { "a.txt" !in tableNames(outer) }
        closeArchives(outer, inner)
        assertEquals(emptyList<String>(), saveProblems())
        assertEquals(setOf("old.txt", "a.txt"), innerFilesOnDisk())
        assertEquals(setOf("d1/x.txt", "d2/keep.txt", "inner.zip"), outerFilesOnDisk())
    }

    fun testANestedArchiveIsStillSavedAfterItsOuterZipWasReopened() {
        val tab = openInner(leftPanel)
        tab.vfsStack.first().vfs.flush()

        tab.performRename(entryNamed(tab, "old.txt"), "new.txt")
        waitFor("renamed entry listed") { "new.txt" in tableNames(tab) && "old.txt" !in tableNames(tab) }
        tab.exitVfs()

        waitFor("tab back in outer.zip") { tab.vfsStack.size == 1 && "inner.zip" in tableNames(tab) }
        closeArchives(tab)
        assertEquals(emptyList<String>(), saveProblems())
        assertEquals(setOf("new.txt"), innerFilesOnDisk())
    }
}
