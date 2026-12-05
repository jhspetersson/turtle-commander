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
import io.github.jhspetersson.turtlecommander.ui.enterVfs
import io.github.jhspetersson.turtlecommander.ui.refreshAfterVfsChange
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
            NotificationsManager.getNotificationsManager()
                .getNotificationsOfType(Notification::class.java, project)
                .forEach { it.expire() }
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

    private fun pakContents(path: Path): Map<String, String> {
        val bytes = Files.readAllBytes(path)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val directoryOffset = buffer.getInt(4)
        val count = buffer.getInt(8) / 64
        return (0 until count).associate { index ->
            val at = directoryOffset + index * 64
            val name = String(bytes, at, 56).trimEnd(0.toChar())
            val offset = buffer.getInt(at + 56)
            val size = buffer.getInt(at + 60)
            name to String(bytes, offset, size)
        }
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
        settle()
        assertEquals(mapOf("existing.txt" to "e", "old.txt" to "old"), pakContents(pakPath))
        val root = pakTab.currentVfs!!.root
        assertFalse(Files.exists(root.resolve(longName)))
        assertFalse(Files.exists(root.resolve("fine.txt")))
        assertFalse(Files.exists(root.resolve("folder")))
        assertEquals("old", read(root.resolve("old.txt")))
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
        waitFor("the sources to go") { !Files.exists(left.resolve("fine.txt")) && !Files.exists(left.resolve("folder")) }
    }

    private fun zipBytes(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zos ->
            for ((name, text) in entries) {
                zos.putNextEntry(java.util.zip.ZipEntry(name))
                zos.write(text.toByteArray())
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun move(tab: FileTab, sources: List<Path>, destination: Path) {
        tab.runTransfer(
            sources = sources,
            destination = destination,
            initialPolicy = OverwritePolicy.OVERWRITE_ALL,
            taskTitle = "Moving files",
            progressVerb = "Moving",
            errorVerb = "move",
            op = tab.fileOps::moveFilesWithProgress,
            traverseJunctions = false,
            changesSources = true,
        )
    }

    private fun settle() {
        repeat(15) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(100)
        }
    }

    private fun waitForFailedSave() {
        waitFor("the failed save to be reported") {
            NotificationsManager.getNotificationsManager()
                .getNotificationsOfType(Notification::class.java, project)
                .any { "were not saved" in it.content }
        }
    }

    fun testSameNamedFilesAndEmptyFoldersSurviveAFailedSave() {
        Files.writeString(Files.createDirectory(left.resolve("a")).resolve("item.txt"), "first")
        Files.writeString(Files.createDirectory(left.resolve("b")).resolve("item.txt"), "second")
        Files.createDirectories(left.resolve("holder").resolve("empty"))
        rightPanel.openArchiveEntryInNewTab(pakPath, "existing.txt", false)
        val pakTab = rightPanel.getActiveTab()!!
        waitFor("pak opened") { pakTab.currentVfs?.owns(pakTab.currentPath) == true && "existing.txt" in tableNames(pakTab) }
        val sources = listOf(
            left.resolve("a").resolve("item.txt"),
            left.resolve("b").resolve("item.txt"),
            left.resolve("holder"),
            left.resolve(longName),
        )

        move(leftPanel.getTabAt(0)!!, sources, pakTab.currentPath)

        waitForFailedSave()
        settle()
        assertEquals("first", read(left.resolve("a").resolve("item.txt")))
        assertEquals("second", read(left.resolve("b").resolve("item.txt")))
        assertTrue(Files.isDirectory(left.resolve("holder").resolve("empty")))
        assertEquals("long", read(left.resolve(longName)))
        assertEquals(mapOf("existing.txt" to "e", "old.txt" to "old"), pakContents(pakPath))
        val root = pakTab.currentVfs!!.root
        assertFalse(Files.exists(root.resolve("item.txt")))
        assertFalse(Files.exists(root.resolve("holder")))
    }

    fun testFilesMovedIntoANestedArchiveStayWhenTheOuterArchiveCannotBeSaved() {
        val nestedPak = pakPath.resolveSibling("nested.pak")
        Files.write(nestedPak, pakBytes("inner.zip" to zipBytes("x.txt" to "x")))
        rightPanel.openArchiveEntryInNewTab(nestedPak, "inner.zip", false)
        val tab = rightPanel.getActiveTab()!!
        waitFor("pak opened") { tab.currentVfs?.owns(tab.currentPath) == true && "inner.zip" in tableNames(tab) }
        val innerEntry = (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it) }.first { it.name == "inner.zip" }
        tab.enterVfs(innerEntry)
        waitFor("inner zip opened") { tab.vfsStack.size == 2 && "x.txt" in tableNames(tab) }
        Files.writeString(tab.vfsStack[0].vfs.root.resolve(longName), "blocks the outer save")
        val original = Files.readAllBytes(nestedPak)

        move(leftPanel.getTabAt(0)!!, listOf(left.resolve("fine.txt"), left.resolve("folder")), tab.currentPath)

        waitForFailedSave()
        settle()
        assertEquals("fine", read(left.resolve("fine.txt")))
        assertEquals("inner", read(left.resolve("folder").resolve("inner.txt")))
        assertEquals(original.toList(), Files.readAllBytes(nestedPak).toList())
    }

    fun testSourcesInsideAnotherArchiveAreRemovedFromItAfterTheMove() {
        val sourceZip = left.resolve("source.zip")
        Files.write(sourceZip, zipBytes("moved.txt" to "moved", "stays.txt" to "stays"))
        leftPanel.openArchiveEntryInNewTab(sourceZip, "moved.txt", false)
        val zipTab = leftPanel.getActiveTab()!!
        waitFor("zip opened") { zipTab.currentVfs?.owns(zipTab.currentPath) == true && "moved.txt" in tableNames(zipTab) }
        rightPanel.openArchiveEntryInNewTab(pakPath, "existing.txt", false)
        val pakTab = rightPanel.getActiveTab()!!
        waitFor("pak opened") { pakTab.currentVfs?.owns(pakTab.currentPath) == true && "existing.txt" in tableNames(pakTab) }
        val before = Files.size(pakPath)

        move(zipTab, listOf(zipTab.currentPath.resolve("moved.txt")), pakTab.currentPath)

        waitFor("the pak to grow") { Files.size(pakPath) > before }
        waitFor("the entry to leave the zip") {
            runCatching {
                java.util.zip.ZipFile(sourceZip.toFile()).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
            }.getOrNull() == listOf("stays.txt")
        }
    }

    private fun notified(text: String): Boolean =
        NotificationsManager.getNotificationsManager()
            .getNotificationsOfType(Notification::class.java, project)
            .any { text in it.content }

    fun testAnArchiveMovedIntoItselfIsRefusedAndStays() {
        rightPanel.openArchiveEntryInNewTab(pakPath, "existing.txt", false)
        val pakTab = rightPanel.getActiveTab()!!
        waitFor("pak opened") { pakTab.currentVfs?.owns(pakTab.currentPath) == true && "existing.txt" in tableNames(pakTab) }

        move(leftPanel.getTabAt(0)!!, listOf(pakPath, left.resolve("fine.txt")), pakTab.currentPath)

        waitFor("the other file to be moved") { !Files.exists(left.resolve("fine.txt")) }
        settle()
        assertTrue(notified("into itself"))
        assertTrue(Files.isRegularFile(pakPath))
        assertEquals(setOf("existing.txt", "old.txt", "fine.txt"), pakContents(pakPath).keys)
    }

    private fun innerZipTexts(pak: Path, entry: String): Map<String, String> {
        val bytes = Files.readAllBytes(pak)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val directoryOffset = buffer.getInt(4)
        val count = buffer.getInt(8) / 64
        val at = (0 until count).map { directoryOffset + it * 64 }.first { String(bytes, it, 56).trimEnd(0.toChar()) == entry }
        val zipped = bytes.copyOfRange(buffer.getInt(at + 56), buffer.getInt(at + 56) + buffer.getInt(at + 60))
        return java.util.zip.ZipInputStream(zipped.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to String(zip.readAllBytes()) }
        }
    }

    fun testAnEntryReplacedInANestedArchiveIsBackAfterTheOuterSaveFailed() {
        val nestedPak = pakPath.resolveSibling("nested.pak")
        Files.write(nestedPak, pakBytes("inner.zip" to zipBytes("x.txt" to "x", "fine.txt" to "original")))
        rightPanel.openArchiveEntryInNewTab(nestedPak, "inner.zip", false)
        val tab = rightPanel.getActiveTab()!!
        waitFor("pak opened") { tab.currentVfs?.owns(tab.currentPath) == true && "inner.zip" in tableNames(tab) }
        val innerEntry = (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it) }.first { it.name == "inner.zip" }
        tab.enterVfs(innerEntry)
        waitFor("inner zip opened") { tab.vfsStack.size == 2 && "x.txt" in tableNames(tab) }
        val blocker = tab.vfsStack[0].vfs.root.resolve(longName)
        Files.writeString(blocker, "blocks the outer save")
        val original = Files.readAllBytes(nestedPak)

        move(leftPanel.getTabAt(0)!!, listOf(left.resolve("fine.txt"), left.resolve("folder")), tab.currentPath)

        waitForFailedSave()
        settle()
        assertEquals("fine", read(left.resolve("fine.txt")))
        Files.delete(blocker)
        tab.fileOps.launch { tab.refreshAfterVfsChange() }
        waitFor("the outer archive to be saved") { !Files.readAllBytes(nestedPak).contentEquals(original) }
        settle()

        assertEquals(mapOf("x.txt" to "x", "fine.txt" to "original"), innerZipTexts(nestedPak, "inner.zip"))
        assertEquals("fine", read(left.resolve("fine.txt")))
    }
}
