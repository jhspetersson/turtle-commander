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
import io.github.jhspetersson.turtlecommander.ui.ViewMode
import io.github.jhspetersson.turtlecommander.ui.setViewMode
import io.github.jhspetersson.turtlecommander.vfs.VfsStackEntry
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class TreeRebuildKeepsSelectionIntegrationTest : BasePlatformTestCase() {

    private class GatedVfs(override val root: Path, override val archivePath: Path) : VirtualFileSystem {
        @Volatile
        var gate: CountDownLatch? = null

        @Volatile
        var started: CountDownLatch? = null

        override suspend fun listFiles(directory: Path): List<FileEntry> {
            started?.countDown()
            gate?.let { held -> withContext(Dispatchers.IO) { held.await() } }
            val stamp = FileTime.fromMillis(0)
            return listOf("a", "b", "c").map { FileEntry(it, root.resolve(it), false, 1, stamp, stamp, permissions = "") }
        }

        override fun isRoot(path: Path): Boolean = path == root
        override fun getPath(relativePath: String): Path = root.resolve(relativePath.removePrefix("/"))
        override fun flush() {}
        override suspend fun renameFile(source: Path, newName: String): Path = source
        override fun close() {}
    }

    private lateinit var tempDir: Path
    private lateinit var tab: FileTab
    private lateinit var vfs: GatedVfs
    private val parentDisposable = Disposer.newDisposable("turtle-test-tree-rebuild-selection")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-tree-rebuild-selection-")
        val root = Files.createDirectories(tempDir.resolve("archive-root"))
        val panel = FileManagerPanel(
            project = project,
            initialPath = tempDir,
            otherPanelPathProvider = { tempDir },
        )
        panel.parentDisposable = parentDisposable
        panel.restoreState(FileManagerStateService.PanelState(), project.service())
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        tab = panel.getActiveTab()!!
        vfs = GatedVfs(root, tempDir.resolve("fake.zip"))
        tab.vfsStack.add(VfsStackEntry(vfs, vfs.archivePath))
        val job = tab.fileOps.launch { tab.navigateTo(root, selectName = "a", requestFocus = false) }
        waitFor("navigation to the archive root") { job.isCompleted }
    }

    override fun tearDown() {
        try {
            vfs.gate?.countDown()
            tab.vfsStack.clear()
            Disposer.dispose(parentDisposable)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            tempDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        repeat(100) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            if (condition()) return
            Thread.sleep(50)
        }
        fail("Timed out waiting for $description")
    }

    private fun pathOf(name: String): TreePath {
        val node = (0 until tab.treeRootNode.childCount)
            .map { tab.treeRootNode.getChildAt(it) as DefaultMutableTreeNode }
            .first { (it.userObject as? FileEntry)?.name == name }
        return TreePath(node.path)
    }

    private fun selectedNames(): List<String> =
        tab.tree.selectionPaths.orEmpty()
            .mapNotNull { ((it.lastPathComponent as DefaultMutableTreeNode).userObject as? FileEntry)?.name }
            .sorted()

    private fun switchToTreeWithListingHeld(): Pair<CountDownLatch, TreePath> {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        vfs.gate = gate
        vfs.started = started
        val staleA = pathOf("a")
        tab.setViewMode(ViewMode.TREE)
        waitFor("the tree listing to start") { started.count == 0L }
        return gate to staleA
    }

    private fun awaitRebuild(gate: CountDownLatch, stale: TreePath) {
        gate.countDown()
        waitFor("the tree rebuild") { (stale.lastPathComponent as DefaultMutableTreeNode).parent == null }
    }

    fun testSelectionMadeWhileTheTreeIsRebuildingIsKept() {
        val (gate, staleA) = switchToTreeWithListingHeld()

        tab.tree.selectionPaths = arrayOf(pathOf("b"), pathOf("c"))
        awaitRebuild(gate, staleA)

        assertEquals(listOf("b", "c"), selectedNames())
    }

    fun testSelectionCarriedFromTheOtherViewIsUsedWhenNothingWasChosenMeanwhile() {
        val (gate, staleA) = switchToTreeWithListingHeld()

        awaitRebuild(gate, staleA)

        assertEquals(listOf("a"), selectedNames())
    }
}
