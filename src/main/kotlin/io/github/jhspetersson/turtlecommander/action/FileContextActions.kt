package io.github.jhspetersson.turtlecommander.action

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.contents.DiffContent
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import io.github.jhspetersson.turtlecommander.util.fileErrorMessage
import java.nio.file.FileSystems
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.LocalFileSystem
import io.github.jhspetersson.turtlecommander.dialog.FileSearchDialog
import io.github.jhspetersson.turtlecommander.dialog.PropertiesDialog
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.operation.ExecutableFile
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.ui.*
import com.intellij.ide.actions.RevealFileAction
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystem
import java.nio.file.Path
import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.SystemInfo
import io.github.jhspetersson.turtlecommander.util.NativeProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.LinkOption

/** The `place` the file context menu is shown with (see FileTab.showContextMenu). */
internal const val FILE_CONTEXT_PLACE = "TurtleCommander.FileContextMenu"

object FileContextMenuState {
    var clickedEntry: FileEntry? = null
    var clickedTab: FileTab? = null

    /** Release the tab reference once the file context menu closes (see the popup listener). */
    fun clear() {
        clickedEntry = null
        clickedTab = null
    }
}

/**
 * Resolves the tab a file context action should target.
 *
 * - From the file context menu ([FILE_CONTEXT_PLACE]): the right-clicked tab.
 * - Keyboard (Ctrl+C/X/V) or Find Action: the focused tab only. The cached [FileContextMenuState]
 *   is stale between menus and would otherwise make these hijack the editor's copy/paste (or act
 *   on a tab in the other panel) while the tool window is merely open.
 */
internal fun resolveFileContextTab(e: AnActionEvent): FileTab? =
    if (e.place == FILE_CONTEXT_PLACE) {
        FileContextMenuState.clickedTab ?: findActiveTab(e)
    } else {
        findActiveTab(e)?.takeIf { it.hasAnyViewFocus() }
    }

internal fun resolveFileContextEntry(e: AnActionEvent): FileEntry? =
    resolveFileContextEntry(resolveFileContextTab(e), e.place == FILE_CONTEXT_PLACE)

internal fun resolveFileContextEntry(tab: FileTab?, isMenu: Boolean): FileEntry? =
    if (isMenu) FileContextMenuState.clickedEntry else tab?.getSelectedEntry()

object FileCopyBuffer {
    var entries: List<FileEntry> = emptyList()
        set(value) {
            field = value
            listeners.forEach { it() }
        }
    var isCut: Boolean = false

    private val listeners = mutableListOf<() -> Unit>()

    fun addChangeListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun dropEntriesOwnedBy(closed: Collection<VirtualFileSystem>) {
        val remaining = entries.filterNot { entry ->
            closed.any { it.owns(entry.path) } && !OpenVfsRegistry.isInsideVfs(entry.path)
        }
        if (remaining.size != entries.size) entries = remaining
    }
}

class ContextSearchInDirectoryAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        e.presentation.isEnabledAndVisible = entry != null && entry.isDirectory && !entry.isParentLink
    }

    override fun actionPerformed(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry ?: return
        val tab = FileContextMenuState.clickedTab
        val project = e.project ?: return
        val dialog = FileSearchDialog(project, entry.path, shownRoot = tab?.takeIf { it.isInsideArchive }?.let { entryFullPath(entry, it) })
        if (!dialog.showAndGet()) return
        val criteria = dialog.getCriteria()
        val stateService = project.service<FileManagerStateService>()
        val panel = tab?.let { stateService.panelOf(it) } ?: stateService.getActivePanel()
        panel?.openSearchTab(criteria)
    }
}

class OpenInNewTabAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        e.presentation.isEnabledAndVisible = entry != null && entry.isDirectory && !entry.isParentLink
    }

    override fun actionPerformed(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry ?: return
        val tab = FileContextMenuState.clickedTab
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        val panel = tab?.let { stateService.panelOf(it) } ?: stateService.getActivePanel()
        panel?.openDirectoryInNewTab(entry.path)
    }
}

class OpenFileAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        e.presentation.isEnabledAndVisible = entry != null && !entry.isDirectory && !entry.isParentLink
    }

    override fun actionPerformed(e: AnActionEvent) {
        FileContextMenuState.clickedTab?.openSelectedEntry()
    }
}

class OpenInAssociatedAppAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        e.presentation.isEnabledAndVisible = entry != null && !entry.isDirectory && !entry.isParentLink
    }

    override fun actionPerformed(e: AnActionEvent) {
        FileContextMenuState.clickedTab?.openSelectedInAssociatedApp()
    }
}

class RunExecutableAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val tab = resolveFileContextTab(e)
        val entry = resolveFileContextEntry(tab, e.place == FILE_CONTEXT_PLACE)
        e.presentation.isEnabledAndVisible = entry != null && tab != null && !tab.isInsideArchive
            && ExecutableFile.isExecutable(entry, SystemInfo.isWindows)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val tab = resolveFileContextTab(e) ?: return
        val entry = resolveFileContextEntry(tab, e.place == FILE_CONTEXT_PLACE) ?: return
        tab.runExecutable(entry)
    }
}

class OpenInExplorerAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        e.presentation.isEnabled = entry != null && !entry.isParentLink
        e.presentation.text = RevealFileAction.getActionName()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry ?: return
        openInSystemExplorer(explorerRevealTarget(FileContextMenuState.clickedTab, entry))
    }
}

internal fun explorerRevealTarget(tab: FileTab?, entry: FileEntry): Path =
    tab?.vfsStack?.firstOrNull()?.parentPath ?: entry.path

class ContextCopyAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val tab = resolveFileContextTab(e)
        e.presentation.isEnabled = tab != null && tab.getSelectedEntries().isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val tab = resolveFileContextTab(e) ?: return
        FileCopyBuffer.isCut = false
        FileCopyBuffer.entries = tab.getSelectedEntries()
    }
}

class ContextCutAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val tab = resolveFileContextTab(e)
        e.presentation.isEnabled = tab != null && tab.getSelectedEntries().isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val tab = resolveFileContextTab(e) ?: return
        FileCopyBuffer.isCut = true
        FileCopyBuffer.entries = tab.getSelectedEntries()
    }
}

class ContextPasteAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val hasBuffer = FileCopyBuffer.entries.isNotEmpty()
        val tab = resolveFileContextTab(e)
        e.presentation.isEnabled = hasBuffer && tab != null && tab.currentVfs?.isReadOnly != true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val entries = FileCopyBuffer.entries
        if (entries.isEmpty()) return
        val cut = FileCopyBuffer.isCut
        val tab = resolveFileContextTab(e) ?: return
        val destination = tab.currentPath

        if (cut) {
            tab.performMoveEntries(entries, destination, tab.getDisplayPath()) {
                pruneMovedEntriesFromCutBuffer(entries)
            }
        } else {
            tab.performCopyEntries(entries, destination, tab.getDisplayPath())
        }
    }
}

/**
 * Settles the cut buffer against a finished cut-paste move. Existence decides each entry's
 * outcome: a source path that is gone was moved and leaves the buffer; one still on disk
 * failed, was skipped, or was never reached after a cancel — it stays cut so pasting again
 * retries just the remainder (a partially moved directory keeps its leftovers the same way).
 * A no-op when the buffer no longer holds the exact list this paste consumed: a cut/copy
 * made while the move was running wins.
 */
internal suspend fun pruneMovedEntriesFromCutBuffer(consumed: List<FileEntry>) {
    val remaining = withContext(Dispatchers.IO) {
        consumed.filter { entry ->
            runCatching { Files.exists(OpenVfsRegistry.livePath(entry.path), LinkOption.NOFOLLOW_LINKS) }.getOrDefault(false)
        }
    }
    withContext(Dispatchers.EDT) {
        if (FileCopyBuffer.isCut && FileCopyBuffer.entries === consumed) {
            FileCopyBuffer.entries = remaining
        }
    }
}

class ContextPasteIntoAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val hasBuffer = FileCopyBuffer.entries.isNotEmpty()
        val entry = FileContextMenuState.clickedEntry
        val tab = resolveFileContextTab(e)
        e.presentation.isEnabledAndVisible = hasBuffer && entry != null && entry.isDirectory && !entry.isParentLink && tab?.currentVfs?.isReadOnly != true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val entries = FileCopyBuffer.entries
        if (entries.isEmpty()) return
        val cut = FileCopyBuffer.isCut
        val entry = FileContextMenuState.clickedEntry ?: return
        val tab = resolveFileContextTab(e) ?: return

        if (cut) {
            tab.performMoveEntries(entries, entry.path, tab.getDisplayPath()) {
                pruneMovedEntriesFromCutBuffer(entries)
            }
        } else {
            tab.performCopyEntries(entries, entry.path, tab.getDisplayPath())
        }
    }
}

class ContextRenameAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        e.presentation.isEnabled = entry != null && !entry.isParentLink
    }

    override fun actionPerformed(e: AnActionEvent) {
        FileContextMenuState.clickedTab?.startRename()
    }
}

class ContextMultiRenameAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val tab = FileContextMenuState.clickedTab
        e.presentation.isEnabled = tab != null && tab.getSelectedEntries().any { !it.isParentLink }
    }

    override fun actionPerformed(e: AnActionEvent) {
        FileContextMenuState.clickedTab?.performMultiRename()
    }
}

class ContextDeleteAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val tab = FileContextMenuState.clickedTab
        e.presentation.isEnabled = tab != null && tab.getSelectedEntries().isNotEmpty() && tab.currentVfs?.isReadOnly != true
    }

    override fun actionPerformed(e: AnActionEvent) {
        FileContextMenuState.clickedTab?.performDelete()
    }
}

class PackFilesAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val tab = resolveFileContextTab(e)
        e.presentation.isEnabled = tab != null && tab.getSelectedEntries().isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        resolveFileContextTab(e)?.performPack()
    }
}

class ExtractFilesAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = resolveFileContextEntry(e)
        e.presentation.isEnabledAndVisible = entry != null && isArchiveFile(entry)
    }

    override fun actionPerformed(e: AnActionEvent) {
        resolveFileContextTab(e)?.performExtract()
    }
}

class ExtractHereAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        val tab = FileContextMenuState.clickedTab
        e.presentation.isEnabledAndVisible = entry != null && isArchiveFile(entry) && tab?.currentVfs?.isReadOnly != true
    }

    override fun actionPerformed(e: AnActionEvent) {
        FileContextMenuState.clickedTab?.performExtractHere()
    }
}

class ExtractToSubdirAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        val tab = FileContextMenuState.clickedTab
        e.presentation.isEnabledAndVisible = entry != null && isArchiveFile(entry) && tab?.currentVfs?.isReadOnly != true
    }

    override fun actionPerformed(e: AnActionEvent) {
        FileContextMenuState.clickedTab?.performExtractToSubdir()
    }
}

class SplitFileAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val tab = FileContextMenuState.clickedTab
        val entry = FileContextMenuState.clickedEntry
        e.presentation.isEnabledAndVisible = tab != null && entry != null
            && !entry.isDirectory && !entry.isParentLink && !tab.isInsideArchive
    }

    override fun actionPerformed(e: AnActionEvent) {
        FileContextMenuState.clickedTab?.performSplitFile()
    }
}

class CombineFilesAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val tab = FileContextMenuState.clickedTab
        val entry = FileContextMenuState.clickedEntry
        e.presentation.isEnabledAndVisible = tab != null && entry != null
            && !entry.isDirectory && !entry.isParentLink && !tab.isInsideArchive
            && isSplitChunkOrCrc(entry.name)
    }

    override fun actionPerformed(e: AnActionEvent) {
        FileContextMenuState.clickedTab?.performCombineFiles()
    }

    private fun isSplitChunkOrCrc(name: String): Boolean {
        val ext = name.substringAfterLast('.', "")
        return ext == "crc" || ext.length in 3..6 && ext.all { it.isDigit() }
    }
}

internal fun isInsideArchive(path: Path): Boolean =
    path.fileSystem != FileSystems.getDefault() || OpenVfsRegistry.isInsideVfs(path)

internal fun archiveFileBytes(path: Path): ByteArray? {
    if (!isInsideArchive(path)) return null
    OpenVfsRegistry.materializeIfNeeded(path)
    return Files.readAllBytes(path)
}

internal fun diffContentOf(project: Project, name: String, path: Path, bytes: ByteArray?): DiffContent? {
    val factory = DiffContentFactory.getInstance()
    if (bytes != null) {
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(name)
        return factory.createFromBytes(project, bytes, fileType, name)
    }
    val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) ?: return null
    return factory.create(project, file)
}

class CompareFilesAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = resolveFiles(e).let { it.first != null && it.second != null }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val (left, right) = resolveFiles(e)
        if (left == null || right == null) return

        val tab = FileContextMenuState.clickedTab ?: return
        tab.fileOps.launch {
            val bytes = try {
                withContext(Dispatchers.IO) { archiveFileBytes(left.path) to archiveFileBytes(right.path) }
            } catch (e: Exception) {
                withContext(Dispatchers.EDT) { tab.fileErrorNotification("Cannot compare files: ${fileErrorMessage(e)}", e) }
                return@launch
            }
            withContext(Dispatchers.EDT) {
                val leftContent = diffContentOf(project, left.name, left.path, bytes.first) ?: return@withContext
                val rightContent = diffContentOf(project, right.name, right.path, bytes.second) ?: return@withContext
                val request = SimpleDiffRequest(
                    "${left.name} vs ${right.name}",
                    leftContent,
                    rightContent,
                    left.name,
                    right.name,
                )
                DiffManager.getInstance().showDiff(project, request)
            }
        }
    }

    private fun resolveFiles(e: AnActionEvent): Pair<FileEntry?, FileEntry?> {
        val tab = FileContextMenuState.clickedTab ?: return null to null
        val selected = tab.getSelectedEntries().filter { !it.isDirectory && !it.isParentLink }

        if (selected.size == 2) {
            return selected[0] to selected[1]
        }

        if (selected.size == 1) {
            val project = e.project ?: return null to null
            val stateService = project.service<FileManagerStateService>()
            val leftPanel = stateService.leftPanel
            val rightPanel = stateService.rightPanel
            val otherPanel = if (leftPanel?.getActiveTab() === tab) rightPanel else leftPanel
            val otherSelected = otherPanel?.getActiveTab()?.getSelectedEntries()
                ?.filter { !it.isDirectory && !it.isParentLink }
            if (otherSelected?.size == 1) {
                // Left panel's file always goes on the left side
                return if (leftPanel?.getActiveTab() === tab) {
                    selected[0] to otherSelected[0]
                } else {
                    otherSelected[0] to selected[0]
                }
            }
        }

        return null to null
    }
}

/**
 * Opens the platform Properties / Get Info dialog for the right-clicked file
 * or directory. Tries the native dialog first (Explorer on Windows, Finder
 * on macOS, Nautilus / Dolphin on supported Linux DEs); falls back to a
 * read-only Swing [PropertiesDialog] when no native dialog is available
 * (unknown Linux DE) or when the entry is mounted inside an archive (where
 * the path points at a temp-extracted file whose metadata is misleading).
 *
 * Single-target only. Right-click is implicitly single-target, and the
 * combined multi-item dialog from Explorer / Finder needs lower-level shell
 * APIs (IShellFolder + IDLIST, or a Finder selection) we don't bother
 * building.
 */
class ShowPropertiesAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        e.presentation.isEnabledAndVisible = entry != null && !entry.isParentLink
        e.presentation.text = if (SystemInfo.isMac) "Get Info" else "Properties"
    }

    override fun actionPerformed(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry ?: return
        val tab = FileContextMenuState.clickedTab
        val project = e.project
        // Inside an archive entry.path is a temp-extracted file — its real
        // size / dates / owner won't match the archive entry. Skip the
        // native attempt and use the Swing dialog, which reads from the
        // FileEntry record we already have.
        val canUseNative = tab?.isInsideArchive != true
        val shownPath = if (canUseNative) null else entryFullPath(entry, tab)
        // The native call shells out (ShellExecuteEx / osascript / gdbus) and can block
        // for up to a second — run it on a pooled thread and only hop back to the EDT
        // for the Swing fallback dialog.
        ApplicationManager.getApplication().executeOnPooledThread {
            val opened = canUseNative && NativeProperties.showProperties(entry.path)
            if (!opened) {
                ApplicationManager.getApplication().invokeLater {
                    PropertiesDialog(project, entry, shownPath).show()
                }
            }
        }
    }
}

class ContextCreateLinkAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        val tab = FileContextMenuState.clickedTab
        e.presentation.isEnabledAndVisible =
            entry != null && !entry.isParentLink && tab != null && !tab.isInsideArchive
    }

    override fun actionPerformed(e: AnActionEvent) {
        FileContextMenuState.clickedTab?.performCreateLink()
    }
}

class ChangeTimestampsAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val tab = resolveFileContextTab(e)
        val entry = resolveFileContextEntry(e)
        val available = tab != null && entry != null && !entry.isParentLink
        if (e.place == FILE_CONTEXT_PLACE) {
            e.presentation.isEnabledAndVisible = available
        } else {
            e.presentation.isEnabled = available
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        resolveFileContextTab(e)?.performChangeTimestamps()
    }
}

class AddToFavoritesAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry
        e.presentation.isEnabledAndVisible =
            entry != null && entry.isDirectory && !entry.isParentLink && !isInsideArchive(entry.path)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val entry = FileContextMenuState.clickedEntry ?: return
        if (isInsideArchive(entry.path)) return
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        stateService.addFavorite(entry.path.toString())
    }
}
