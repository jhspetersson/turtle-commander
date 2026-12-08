package io.github.jhspetersson.turtlecommander.ui
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.keymap.KeymapUtil
import java.nio.file.AccessDeniedException

import com.intellij.execution.process.CapturingProcessAdapter
import com.intellij.execution.process.OSProcessHandler
import com.intellij.ide.actions.RevealFileAction
import com.intellij.ide.util.DeleteHandler
import com.intellij.notification.NotificationAction.createSimpleExpiring
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import io.github.jhspetersson.turtlecommander.dialog.*
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.operation.CombineFilesOperation
import io.github.jhspetersson.turtlecommander.operation.MultiRenameTemplate
import io.github.jhspetersson.turtlecommander.operation.SplitFileOperation
import io.github.jhspetersson.turtlecommander.operation.SyncCopy
import io.github.jhspetersson.turtlecommander.service.ArchiveService
import io.github.jhspetersson.turtlecommander.service.KeptSources
import io.github.jhspetersson.turtlecommander.service.OverwritePolicy
import io.github.jhspetersson.turtlecommander.service.targetIsInsideSource
import io.github.jhspetersson.turtlecommander.service.OverwriteResponse
import io.github.jhspetersson.turtlecommander.service.VfsTempCleanup
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.util.countFiles
import io.github.jhspetersson.turtlecommander.util.fileErrorMessage
import io.github.jhspetersson.turtlecommander.util.formatSize
import io.github.jhspetersson.turtlecommander.util.isPipeOrDevice
import io.github.jhspetersson.turtlecommander.util.withUninterruptedProgress
import io.github.jhspetersson.turtlecommander.util.stagingSibling
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.SharedVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.VfsEditEntry
import io.github.jhspetersson.turtlecommander.vfs.VfsEditService
import io.github.jhspetersson.turtlecommander.vfs.VfsOpenProgress
import io.github.jhspetersson.turtlecommander.vfs.VfsStackEntry
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystem
import io.github.jhspetersson.turtlecommander.vfs.ZipVirtualFileSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import io.github.jhspetersson.turtlecommander.util.notifyTurtle
import io.github.jhspetersson.turtlecommander.util.turtleNotification

internal fun FileTab.performCopy() {
    val otherTab = getOtherPanelTab()
    if (otherTab?.currentVfs?.isReadOnly == true) {
        fileErrorNotification("Cannot copy into a read-only archive")
        return
    }
    val destination = if (otherTab?.isInsideArchive == true) otherTab.currentPath else otherPanelPathProvider() ?: return
    performCopyEntries(getSelectedEntries(), destination)
}

internal fun FileTab.performCopyEntries(selected: List<FileEntry>, destination: Path, destinationDisplayPath: String? = null) {
    if (selected.isEmpty()) return
    val displayPath = destinationDisplayPath ?: getOtherPanelDisplayPath() ?: destination.toString()
    val dialog = TransferDialog(project, "Copy", selected, destination, displayPath)
    if (!dialog.showAndGet()) return
    runTransfer(
        sources = selected.map { it.path },
        destination = dialog.targetDirectory,
        initialPolicy = dialog.policy,
        taskTitle = "Copying files",
        progressVerb = "Copying",
        errorVerb = "copy",
        op = fileOps::copyFilesWithProgress,
    )
}

internal fun FileTab.performMove() {
    val selected = getSelectedEntries()
    if (selected.isEmpty()) return
    val otherTab = getOtherPanelTab()
    if (otherTab?.currentVfs?.isReadOnly == true) {
        fileErrorNotification("Cannot move into a read-only archive")
        return
    }
    val destination = if (otherTab?.isInsideArchive == true) otherTab.currentPath else otherPanelPathProvider() ?: return
    performMoveEntries(selected, destination)
}

internal fun FileTab.performMoveEntries(
    selected: List<FileEntry>,
    destination: Path,
    destinationDisplayPath: String? = null,
    onTransferFinished: (suspend () -> Unit)? = null,
) {
    if (selected.isEmpty()) return
    val displayPath = destinationDisplayPath ?: getOtherPanelDisplayPath() ?: destination.toString()
    val dialog = TransferDialog(project, "Move", selected, destination, displayPath)
    if (!dialog.showAndGet()) return
    runTransfer(
        sources = selected.map { it.path },
        destination = dialog.targetDirectory,
        initialPolicy = dialog.policy,
        taskTitle = "Moving files",
        progressVerb = "Moving",
        errorVerb = "move",
        op = fileOps::moveFilesWithProgress,
        traverseJunctions = false,
        changesSources = true,
        onTransferFinished = onTransferFinished,
    )
}

/**
 * Shape that `FileOperationService.copyFilesWithProgress` and `moveFilesWithProgress` share —
 * the only thing that differs between copy and move at this layer is which method gets called.
 * Extracting the alias keeps [runTransfer]'s signature readable.
 */
internal typealias TransferOp = suspend (
    sources: List<Path>,
    destination: Path,
    initialPolicy: OverwritePolicy,
    onProgress: suspend (Int, String) -> Unit,
    onOverwriteConfirm: suspend (Path) -> OverwriteResponse,
    onError: suspend (Path, Exception) -> Unit,
    isCancelled: () -> Boolean,
) -> Unit

/**
 * Shared background-progress driver for copy and move: count the files, kick off [op] with a
 * progress-bound `onProgress`, wire the per-file overwrite prompt, surface errors as notifications,
 * and refresh both panels when done. Caller picks the dialog, the operation, and the user-facing
 * verbs ([taskTitle] for the task header, [progressVerb] for the bar text, [errorVerb] for the
 * "Failed to … foo.txt" notification).
 *
 * Cancellation contract (shared by every operation in this file, matching the historical
 * `Task.Backgroundable` behavior): the cancel button is observed through the polled
 * `isCancelled` lambda, so the operation finishes its in-flight file and still runs cache
 * invalidation and the panel refresh. The `NonCancellable` wrapper keeps the
 * CancellationException that would otherwise fire at the next suspension point from
 * skipping that graceful path — the captured [kotlinx.coroutines.Job] still observes the
 * cancel request (including the one triggered by project close cancelling the service scope).
 */
internal fun FileTab.runTransfer(
    sources: List<Path>,
    destination: Path,
    initialPolicy: OverwritePolicy,
    taskTitle: String,
    progressVerb: String,
    errorVerb: String,
    op: TransferOp,
    traverseJunctions: Boolean = true,
    changesSources: Boolean = false,
    /**
     * Runs after [op] returns — normally, after per-file errors, or after a cancel — but
     * never when the transfer dialog was dismissed (the caller's transfer didn't start).
     * Used by cut-paste to settle the cut buffer against the actual outcome.
     */
    onTransferFinished: (suspend () -> Unit)? = null,
) {
    val sources = sources.map { OpenVfsRegistry.livePath(it) }
    val destination = OpenVfsRegistry.livePath(destination)
    val destinationArchive = archiveStackOwning(destination)
    val sourceArchive = if (changesSources) sources.firstOrNull()?.let { archiveStackOwning(it) } else null
    fileOps.launch {
        withUninterruptedProgress(project, taskTitle) { indicator ->
            val refusal = listOfNotNull(destinationArchive, sourceArchive).firstNotNullOfOrNull { archiveWriteRefusal(it) }
            if (refusal != null) {
                fileErrorNotification("Failed to $errorVerb: ${fileErrorMessage(refusal)}", refusal)
                return@withUninterruptedProgress
            }
            val movable = if (changesSources && destinationArchive != null) {
                val backing = destinationArchive.flatMap { listOf(it.vfs.archivePath, it.parentPath) }
                val (own, others) = withContext(Dispatchers.IO) {
                    sources.partition { source -> backing.any { targetIsInsideSource(source, it) } }
                }
                own.forEach { fileErrorNotification("Cannot $errorVerb \"${it.fileName}\" into itself") }
                others
            } else {
                sources
            }
            if (movable.isEmpty()) return@withUninterruptedProgress
            indicator.text = "Counting files..."
            val totalFiles = countFiles(movable, traverseJunctions) { indicator.isCanceled }
            indicator.isIndeterminate = false

            withLocks(transferWriteLocks(movable + listOf(destination))) {
                val held = holdArchives(listOfNotNull(destinationArchive, sourceArchive))
                val keptSources = if (changesSources && destinationArchive != null) {
                    KeptSources(destinationArchive.last().vfs)
                } else {
                    null
                }
                val transfer: TransferOp = if (keptSources == null) {
                    op
                } else {
                    { from, to, policy, onProgress, onOverwriteConfirm, onError, isCancelled ->
                        fileOps.moveFilesWithProgress(from, to, policy, onProgress, onOverwriteConfirm, onError, isCancelled, keptSources)
                    }
                }
                try {
                    transfer(
                        movable,
                        destination,
                        initialPolicy,
                        { count, name ->
                            indicator.fraction = if (totalFiles > 0) count.toDouble() / totalFiles else 1.0
                            indicator.text = "$progressVerb $count / $totalFiles"
                            indicator.text2 = name
                        },
                        { path -> askOverwriteConfirm(path) },
                        { path, error ->
                            fileErrorNotification("Failed to $errorVerb ${path.fileName}: ${fileErrorMessage(error)}")
                        },
                        { indicator.isCanceled },
                    )
                } finally {
                    withContext(Dispatchers.IO) { releaseArchives(held) }
                }
                if (destinationArchive != null) {
                    val saved = withContext(Dispatchers.IO) { saveArchiveStackLocked(destinationArchive) }
                    if (keptSources != null && !keptSources.isEmpty) {
                        if (saved) {
                            val failures = withContext(Dispatchers.IO) { keptSources.removeSources() }
                            movable.map { OpenVfsRegistry.livePath(it) }.forEach { source ->
                                fileOps.invalidateListingCacheUnder(source)
                                source.parent?.let { fileOps.invalidateListingCache(it) }
                            }
                            failures.firstOrNull()?.let { (path, error) ->
                                fileErrorNotification(
                                    "${failures.size} item(s) were left where they came from, " +
                                        "including ${path.fileName}: ${fileErrorMessage(error)}",
                                )
                            }
                        } else {
                            withContext(Dispatchers.IO) { keptSources.removeCopies() }
                            fileErrorNotification("Nothing was moved: the files are still where they came from")
                        }
                    }
                }
                if (sourceArchive != null && sourceArchive.last().vfs !== destinationArchive?.last()?.vfs) {
                    withContext(Dispatchers.IO) { saveArchiveStackLocked(sourceArchive) }
                }
            }
            destinationArchive?.let { SharedVfsRegistry.notifyMutated(it.first().vfs) }
            sourceArchive?.takeIf { it.first().vfs !== destinationArchive?.first()?.vfs }?.let { stack ->
                SharedVfsRegistry.notifyMutated(stack.first().vfs, vfsStack.firstOrNull { it.vfs === stack.first().vfs }?.mutationListener)
            }

            onTransferFinished?.invoke()
            refreshAfterVfsChange()
            withContext(Dispatchers.EDT) {
                onRefreshOtherPanel()
            }
        }
    }
}

internal fun FileTab.performSynchronize() {
    val other = getOtherPanelTab() ?: return
    val onTheLeft = stateService?.let { it.panelOf(this) !== it.rightPanel } ?: true
    val (leftTab, rightTab) = if (onTheLeft) this to other else other to this
    val leftRoot = leftTab.currentPath
    val rightRoot = rightTab.currentPath
    if (leftRoot.fileSystem == rightRoot.fileSystem && (leftRoot.startsWith(rightRoot) || rightRoot.startsWith(leftRoot))) {
        fileErrorNotification(
            if (leftRoot == rightRoot) "Both panels show the same folder" else "Cannot synchronize a folder with one inside it",
        )
        return
    }
    val dialog = SynchronizeDialog(
        project,
        SyncSide(leftTab.currentPath, leftTab.getDisplayPath(), leftTab.currentVfs?.isReadOnly != true),
        SyncSide(rightTab.currentPath, rightTab.getDisplayPath(), rightTab.currentVfs?.isReadOnly != true),
    )
    if (!dialog.showAndGet()) return
    runSynchronize(dialog.plannedCopies(), leftTab.currentPath, rightTab.currentPath)
}

internal fun FileTab.runSynchronize(copies: List<SyncCopy>, leftRoot: Path, rightRoot: Path) {
    if (copies.isEmpty()) return
    val roots = listOf(leftRoot, rightRoot)
    val written = roots.filter { root -> copies.any { it.target.fileSystem == root.fileSystem && it.target.startsWith(root) } }
    val archives = written.mapNotNull { archiveStackOwning(it) }.distinctBy { it.last().vfs }
    fileOps.launch {
        withUninterruptedProgress(project, "Synchronizing folders") { indicator ->
            val refusal = archives.firstNotNullOfOrNull { archiveWriteRefusal(it) }
            if (refusal != null) {
                fileErrorNotification("Failed to synchronize: ${fileErrorMessage(refusal)}", refusal)
                return@withUninterruptedProgress
            }
            indicator.isIndeterminate = false
            withLocks(transferWriteLocks(roots)) {
                val held = holdArchives(archives)
                try {
                    fileOps.copyComparedFilesWithProgress(
                        copies,
                        written,
                        { count, name ->
                            indicator.fraction = count.toDouble() / copies.size
                            indicator.text = "Copying $count / ${copies.size}"
                            indicator.text2 = name
                        },
                        { path, error ->
                            fileErrorNotification("Failed to copy ${path.fileName}: ${fileErrorMessage(error)}")
                        },
                        { indicator.isCanceled },
                    )
                } finally {
                    withContext(Dispatchers.IO) { releaseArchives(held) }
                }
                for (archive in archives) withContext(Dispatchers.IO) { saveArchiveStackLocked(archive) }
            }
            archives.forEach { SharedVfsRegistry.notifyMutated(it.first().vfs) }
            refreshAfterVfsChange()
            withContext(Dispatchers.EDT) {
                onRefreshOtherPanel()
            }
        }
    }
}

internal fun FileTab.archiveStackOwning(path: Path): List<VfsStackEntry>? {
    val panels = listOfNotNull(stateService?.leftPanel, stateService?.rightPanel)
    val tabs = (panels.flatMap { it.tabs() } + this).distinct()
    for (tab in tabs) {
        val stack = tab.vfsStack.toList()
        val index = stack.indexOfLast { entry ->
            entry.vfs.root.fileSystem == path.fileSystem && runCatching { entry.vfs.owns(path) }.getOrDefault(false)
        }
        if (index >= 0) return stack.subList(0, index + 1)
    }
    return null
}

internal fun FileTab.transferWriteLocks(paths: List<Path>): List<Mutex> {
    val panels = listOfNotNull(stateService?.leftPanel, stateService?.rightPanel)
    val tabs = (panels.flatMap { it.tabs() } + this).distinct()
    return paths
        .mapNotNull { path -> tabs.firstOrNull { tab -> tab.vfsStack.any { runCatching { it.vfs.owns(path) }.getOrDefault(false) } }?.vfsWriteMutex }
        .distinct()
        .sortedBy { System.identityHashCode(it) }
}

private suspend fun withLocks(locks: List<Mutex>, block: suspend () -> Unit) {
    if (locks.isEmpty()) block() else locks.first().withLock { withLocks(locks.drop(1), block) }
}

internal fun FileTab.performDelete(forcePermanent: Boolean = false) {
    if (currentVfs?.isReadOnly == true) {
        fileErrorNotification("Cannot delete inside a read-only archive")
        return
    }
    val selected = getSelectedEntries()
    if (selected.isEmpty()) return

    // Shift+DELETE (forcePermanent) always does an irreversible delete, bypassing the
    // recycle-bin setting. Otherwise honor the user's preference — but only when the
    // platform actually has a trash: otherwise the user must knowingly confirm a
    // permanent delete instead of getting the reversible one they asked for silently
    // downgraded.
    val wantsRecycleBin = recycleBinWanted(forcePermanent, currentVfs != null, TurtleCommanderSettings.getInstance().state.deleteToRecycleBin)
    val useRecycleBin = wantsRecycleBin && fileOps.isRecycleBinAvailable()

    // IDE's DeleteHandler performs a permanent delete with its own UX; we only hand off to it
    // when the user expects a permanent delete (recycle-bin mode has its own dialog + service
    // path so we keep it consistent with VFS-side deletes).
    if (!useRecycleBin && currentVfs == null && tryIdeaDelete(selected)) return

    val downgradedFromRecycleBin = wantsRecycleBin && !useRecycleBin
    val deleteDialog = DeleteDialog(
        project, selected, useRecycleBin = useRecycleBin,
        note = if (downgradedFromRecycleBin) {
            "Recycle Bin is not available on this system — items will be deleted permanently."
        } else {
            null
        },
        checkboxText = if (downgradedFromRecycleBin) {
            "Turn off \"Delete to Recycle Bin\" and don't show this note again"
        } else {
            null
        },
    )
    if (!deleteDialog.showAndGet()) return
    if (downgradedFromRecycleBin && deleteDialog.isCheckboxSelected) {
        TurtleCommanderSettings.getInstance().state.deleteToRecycleBin = false
    }
    runDelete(selected.map { it.path }, useRecycleBin)
}

internal fun FileTab.runDelete(sourcePaths: List<Path>, useRecycleBin: Boolean) {
    val position = archivePosition()
    val taskTitle = if (useRecycleBin) "Moving files to Recycle Bin" else "Deleting files"
    val progressVerb = if (useRecycleBin) "Moving" else "Deleting"
    fileOps.launch {
        withUninterruptedProgress(project, taskTitle) { indicator ->
            // Recycle-bin mode moves each top-level path to the trash in a single
            // OS call and the service ticks once per path, so the denominator is
            // the path count — countFiles' recursive total would leave the bar
            // stuck near zero, and the tree walk itself would be wasted work.
            val delete: suspend () -> Unit = {
                val totalFiles = if (useRecycleBin) {
                    sourcePaths.size
                } else {
                    indicator.text = "Counting files..."
                    countFilesToDelete(sourcePaths) { indicator.isCanceled }
                }
                indicator.isIndeterminate = false
                fileOps.deleteFilesWithProgress(
                    paths = sourcePaths,
                    onProgress = { count, name ->
                        indicator.fraction = if (totalFiles > 0) count.toDouble() / totalFiles else 1.0
                        indicator.text = "$progressVerb $count / $totalFiles"
                        indicator.text2 = name
                    },
                    onError = { path, error ->
                        fileErrorNotification("Failed to delete ${path.fileName}: ${fileErrorMessage(error)}")
                    },
                    isCancelled = { indicator.isCanceled },
                    useRecycleBin = useRecycleBin,
                )
            }
            try {
                if (position != null) {
                    changeArchiveAndRelist(position, change = delete)
                } else {
                    delete()
                    refreshAfterVfsChange()
                }
            } catch (e: IOException) {
                fileErrorNotification("Delete failed: ${fileErrorMessage(e)}", e)
            }
            withContext(Dispatchers.EDT) {
                onRefreshOtherPanel()
            }
        }
    }
}

internal fun allUnderProjectBase(paths: List<Path>, basePathStr: String?): Boolean {
    val basePath = basePathStr?.let {
        runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull()
    } ?: return false
    return paths.isNotEmpty() && paths.all { p ->
        runCatching { p.toAbsolutePath().normalize().startsWith(basePath) }.getOrDefault(false)
    }
}

internal fun findLocalVirtualFiles(paths: List<Path>): List<VirtualFile>? {
    val lfs = LocalFileSystem.getInstance()
    val parents = HashMap<Path, VirtualFile?>()
    return paths.map { path ->
        val parentPath = path.parent ?: return null
        val parent = parents.getOrPut(parentPath) { lfs.refreshAndFindFileByNioFile(parentPath) } ?: return null
        parent.findChild(path.fileName.toString()) ?: lfs.refreshAndFindFileByNioFile(path) ?: return null
    }
}

private fun FileTab.tryIdeaDelete(selected: List<FileEntry>): Boolean {
    if (!allUnderProjectBase(selected.map { it.path }, project.basePath)) return false

    val psiManager = PsiManager.getInstance(project)
    val elements = mutableListOf<PsiElement>()
    for (vf in findLocalVirtualFiles(selected.map { it.path }) ?: return false) {
        val psi = if (vf.isDirectory) psiManager.findDirectory(vf) else psiManager.findFile(vf)
        elements.add(psi ?: return false)
    }

    DeleteHandler.deletePsiElement(elements.toTypedArray(), project)

    fileOps.launch {
        refreshAfterVfsChange()
        withContext(Dispatchers.EDT) { onRefreshOtherPanel() }
    }
    return true
}

internal fun FileTab.performCreateDirectory() {
    if (currentVfs?.isReadOnly == true) {
        fileErrorNotification("Cannot create a directory inside a read-only archive")
        return
    }
    val dialog = InputDialog(project, "New Directory", "Enter directory name:")
    if (!dialog.showAndGet()) return
    val name = dialog.inputValue
    if (name.isBlank()) return

    fileOps.launch {
        try {
            val directory = currentPath
            if (currentVfs != null) {
                changeArchiveAndRelist(selectName = name) { fileOps.createDirectory(directory, name) }
            } else {
                fileOps.createDirectory(directory, name)
                invalidateFreeSpaceCache()
                navigateTo(currentPath, selectName = name)
            }
            withContext(Dispatchers.EDT) {
                onRefreshOtherPanel()
            }
        } catch (e: Exception) {
            fileErrorNotification("Create directory failed: ${fileErrorMessage(e)}")
        }
    }
}

/**
 * Dual-pane link creation: the active panel's selection becomes symbolic or hard links (per the
 * dialog's choice) in the opposite panel's directory (the orthodox "link in other panel" idiom).
 * Links are created off the EDT; afterwards the other panel is refreshed and the new link selected,
 * without stealing focus from the active panel.
 */
internal fun FileTab.performCreateLink() {
    if (isInsideArchive) {
        fileErrorNotification("Cannot create symbolic links inside an archive")
        return
    }
    val selected = getSelectedEntries().filter { !it.isParentLink }
    if (selected.isEmpty()) return
    val otherTab = getOtherPanelTab()
    if (otherTab?.currentVfs != null) {
        fileErrorNotification("Cannot create symbolic links inside an archive")
        return
    }
    val destination = otherPanelPathProvider() ?: return
    val displayPath = getOtherPanelDisplayPath() ?: destination.toString()

    val dialog = CreateLinkDialog(project, selected, destination, displayPath)
    if (!dialog.showAndGet()) return
    val specs = dialog.specs
    if (specs.isEmpty()) return

    fileOps.launch {
        var failures = 0
        for (spec in specs) {
            try {
                if (spec.hard) {
                    fileOps.createHardLink(spec.link, spec.target)
                } else {
                    fileOps.createSymbolicLink(spec.link, spec.target)
                }
            } catch (e: Exception) {
                failures++
                fileErrorNotification(symlinkErrorMessage(spec.link, spec.hard, e))
            }
        }
        if (failures < specs.size) {
            val target = getOtherPanelTab()
            if (target != null) {
                val selectName = if (specs.size == 1) specs[0].link.fileName?.toString() else null
                target.navigateTo(target.currentPath, selectName = selectName, requestFocus = false)
            } else {
                withContext(Dispatchers.EDT) { onRefreshOtherPanel() }
            }
        }
    }
}

private fun symlinkErrorMessage(link: Path, hard: Boolean, e: Exception): String {
    val privilege = e is AccessDeniedException ||
        e.message?.contains("privilege", ignoreCase = true) == true
    return if (privilege && !hard) {
        "Creating symbolic links requires Windows Developer Mode or administrator rights."
    } else {
        "Failed to create link ${link.fileName}: ${fileErrorMessage(e)}"
    }
}

internal fun FileTab.performCreateFile() {
    if (currentVfs?.isReadOnly == true) {
        fileErrorNotification("Cannot create a file inside a read-only archive")
        return
    }
    val dialog = InputDialog(project, "New File", "Enter file name:")
    if (!dialog.showAndGet()) return
    val name = dialog.inputValue
    if (name.isBlank()) return

    fileOps.launch {
        try {
            val directory = currentPath
            val filePath = directory.resolve(name)
            val create: suspend () -> Unit = {
                withContext(Dispatchers.IO) { Files.createFile(filePath) }
                fileOps.invalidateListingCache(directory)
            }
            if (currentVfs != null) {
                changeArchiveAndRelist(selectName = name, change = create)
            } else {
                create()
                invalidateFreeSpaceCache()
                navigateTo(currentPath, selectName = name)
            }
            withContext(Dispatchers.EDT) {
                onRefreshOtherPanel()
            }
            // Open the created file in editor
            val entryPath = if (currentVfs != null) {
                // After refresh, resolve the file in the (potentially new) VFS path
                currentPath.resolve(name)
            } else {
                filePath
            }
            val entry = FileEntry(name, entryPath, isDirectory = false, size = 0, lastModified = null, permissions = "")
            withContext(Dispatchers.EDT) {
                openFile(entry)
            }
        } catch (e: Exception) {
            fileErrorNotification("Create file failed: ${fileErrorMessage(e)}")
        }
    }
}

internal fun FileTab.performSplitFile() {
    if (isInsideArchive) return
    val entry = getSelectedEntry() ?: return
    if (entry.isDirectory || entry.isParentLink) return

    val otherPath = otherPanelPathProvider()?.toString() ?: destinationBasePath.toString()
    val dialog = SplitFileDialog(project, entry.name, entry.size, otherPath, destinationBasePath)
    if (!dialog.showAndGet()) return

    val targetDir = resolveDestinationPath(dialog.targetDirectory, destinationBasePath)

    fileOps.launch {
        val chunkSize = if (dialog.isSplitBySize) dialog.chunkSize else 0L
        val parts = if (dialog.isSplitBySize) 0 else dialog.numberOfParts
        try {
            withContext(Dispatchers.IO) { Files.createDirectories(targetDir) }
        } catch (e: Exception) {
            fileErrorNotification("Failed to create target directory: ${e.message}")
            return@launch
        }
        val existing = withContext(Dispatchers.IO) { SplitFileOperation.existingChunkFiles(targetDir, entry.name) }
        if (existing.isNotEmpty()) {
            val overwrite = withContext(Dispatchers.EDT) {
                Messages.showYesNoDialog(
                    project,
                    "\"${targetDir}\" already contains ${existing.size} part(s) of \"${entry.name}\". Overwrite them?",
                    "Split File",
                    Messages.getQuestionIcon(),
                ) == Messages.YES
            }
            if (!overwrite) return@launch
        }
        withUninterruptedProgress(project, "Splitting ${entry.name}") { indicator ->
            indicator.isIndeterminate = false
            try {
                val totalChunks = withContext(Dispatchers.IO) {
                    SplitFileOperation.split(
                        sourceFile = entry.path,
                        targetDirectory = targetDir,
                        chunkSize = chunkSize,
                        parts = parts,
                        onProgress = { chunkIndex, totalChunks, bytesWritten, totalBytes ->
                            indicator.fraction = if (totalBytes > 0) bytesWritten.toDouble() / totalBytes else 1.0
                            indicator.text = "Writing chunk $chunkIndex of $totalChunks"
                            indicator.text2 = "${formatSize(bytesWritten)} / ${formatSize(totalBytes)}"
                        },
                        isCancelled = { indicator.isCanceled },
                    )
                }

                if (!indicator.isCanceled) {
                    notifyTurtle(
                        project,
                        "${entry.name} split into $totalChunks parts",
                        NotificationType.INFORMATION,
                        "File split complete",
                    )
                }
            } catch (e: Exception) {
                if (!indicator.isCanceled) {
                    fileErrorNotification("Failed to split ${entry.name}: ${e.message}")
                }
            }

            // Chunks + .crc file are written into targetDir; invalidate so
            // whichever panel lands on it doesn't serve a stale listing.
            fileOps.invalidateListingCache(targetDir)
            refreshAfterVfsChange()
            withContext(Dispatchers.EDT) {
                onRefreshOtherPanel()
            }
        }
    }
}

internal fun FileTab.performCombineFiles() {
    if (isInsideArchive) return
    val entry = getSelectedEntry() ?: return
    if (entry.isDirectory || entry.isParentLink) return

    val directory = entry.path.parent ?: return
    val baseFileName = CombineFilesOperation.resolveBaseFileName(entry.path) ?: return
    val otherPath = otherPanelPathProvider()?.toString() ?: destinationBasePath.toString()

    fileOps.launch {
        // The chunk scan probes Files.exists per index and stats every chunk for its size —
        // thousands of calls for a finely-split file — so the whole discovery runs off the
        // EDT, hopping back only for the dialogs.
        val crcFile = directory.resolve("$baseFileName.crc")
        val hasCrc = withContext(Dispatchers.IO) { Files.exists(crcFile) }

        val crcInfo = if (hasCrc) {
            try {
                withContext(Dispatchers.IO) { CombineFilesOperation.parseCrcFile(crcFile) }
            } catch (e: Exception) {
                fileErrorNotification("Failed to parse CRC file: ${e.message}")
                return@launch
            }
        } else null

        val targetFileName = crcInfo?.filename ?: baseFileName
        val chunkFiles = withContext(Dispatchers.IO) {
            CombineFilesOperation.findChunkFiles(directory, crcInfo?.filename ?: baseFileName)
        }
        val missingPart = withContext(Dispatchers.IO) {
            val recordedParts = if (hasCrc) SplitFileOperation.readRecordedParts(crcFile) else null
            runCatching { CombineFilesOperation.missingPart(directory, targetFileName, chunkFiles, recordedParts) }.getOrNull()
        }
        if (missingPart != null) {
            fileErrorNotification("Cannot combine $targetFileName: the part \"$missingPart\" is missing")
            return@launch
        }
        if (chunkFiles.isEmpty()) {
            fileErrorNotification("No chunk files found for $baseFileName")
            return@launch
        }

        val totalSize = withContext(Dispatchers.IO) { chunkFiles.sumOf { Files.size(it) } }

        val dialogChoice = withContext(Dispatchers.EDT) {
            val dialog = CombineFilesDialog(project, chunkFiles.size, totalSize, hasCrc, otherPath, targetFileName, destinationBasePath)
            if (dialog.showAndGet()) dialog.targetDirectory to dialog.targetFile else null
        } ?: return@launch
        val (targetDirString, finalTargetFileName) = dialogChoice

        val targetDir = resolveDestinationPath(targetDirString, destinationBasePath)
        try {
            withContext(Dispatchers.IO) { Files.createDirectories(targetDir) }
        } catch (e: Exception) {
            fileErrorNotification("Failed to create target directory: ${e.message}")
            return@launch
        }
        val targetFile = targetDir.resolve(finalTargetFileName)

        if (withContext(Dispatchers.IO) { Files.exists(targetFile) }) {
            val overwrite = withContext(Dispatchers.EDT) {
                Messages.showYesNoDialog(
                    project,
                    "File \"$finalTargetFileName\" already exists. Overwrite?",
                    "Combine Files",
                    Messages.getQuestionIcon(),
                ) == Messages.YES
            }
            if (!overwrite) return@launch
        }

        withUninterruptedProgress(project, "Combining $finalTargetFileName") { indicator ->
            indicator.isIndeterminate = false
            try {
                withContext(Dispatchers.IO) {
                    CombineFilesOperation.combine(
                        chunkFiles = chunkFiles,
                        targetFile = targetFile,
                        expectedSize = crcInfo?.size,
                        expectedCrc32 = crcInfo?.crc32,
                        onProgress = { chunkIndex, totalChunks, bytesWritten, totalBytes ->
                            indicator.fraction = if (totalBytes > 0) bytesWritten.toDouble() / totalBytes else 1.0
                            indicator.text = "Reading chunk $chunkIndex of $totalChunks"
                            indicator.text2 = "${formatSize(bytesWritten)} / ${formatSize(totalBytes)}"
                        },
                        isCancelled = { indicator.isCanceled },
                    )
                }

                if (!indicator.isCanceled) {
                    notifyTurtle(
                        project,
                        "$finalTargetFileName assembled from ${chunkFiles.size} parts" +
                                if (hasCrc) " (CRC verified)" else "",
                        NotificationType.INFORMATION,
                        "File combine complete",
                    )
                }
            } catch (e: Exception) {
                if (!indicator.isCanceled) {
                    fileErrorNotification("Failed to combine files: ${e.message}")
                }
            }

            // The combined file is created in targetDir — invalidate so
            // either panel sees it on refresh.
            fileOps.invalidateListingCache(targetDir)
            refreshAfterVfsChange()
            withContext(Dispatchers.EDT) {
                onRefreshOtherPanel()
            }
        }
    }
}

internal fun sourcesSafeToDelete(sourcePaths: List<Path>, failedPaths: Set<Path>): List<Path> {
    if (failedPaths.isEmpty()) return sourcePaths
    return sourcePaths.filter { source -> failedPaths.none { failed -> failed.startsWith(source) } }
}

internal fun FileTab.performPack() {
    val selected = getSelectedEntries()
    if (selected.isEmpty()) return
    val destination = otherPanelPathProvider() ?: destinationBasePath

    val archiveName = if (selected.size == 1) {
        selected[0].name + ".zip"
    } else {
        "archive.zip"
    }
    val defaultArchivePath = destination.resolve(archiveName).toString()

    val packDialog = PackDialog(project, selected, defaultArchivePath, destinationBasePath)
    if (!packDialog.showAndGet()) return

    val archivePath = resolveDestinationPath(packDialog.archivePath, destinationBasePath)
    val format = packDialog.archiveFormat
    val deleteAfterPacking = packDialog.deleteAfterPacking
    val sourcePaths = selected.map { it.path }

    val archiveService = project.service<ArchiveService>()
    val finalArchivePath = archivePath
    val position = archivePosition()

    fileOps.launch {
        // The exists probe can block on a network destination — stat off the EDT,
        // hop back only to show the overwrite/append prompt.
        val archiveExists = withContext(Dispatchers.IO) { Files.exists(finalArchivePath) }
        var appendToExisting = false

        if (archiveExists) {
            val action = withContext(Dispatchers.EDT) {
                askArchiveExistsAction(project, finalArchivePath, format)
            }
            when (action) {
                ArchiveExistsAction.OVERWRITE -> {}
                ArchiveExistsAction.APPEND -> appendToExisting = true
                ArchiveExistsAction.CANCEL -> return@launch
            }
        }

        withUninterruptedProgress(project, "Packing files") { indicator ->
            indicator.text = "Counting files..."
            val totalFiles = countFiles(sourcePaths) { indicator.isCanceled }
            indicator.isIndeterminate = false

            val work: suspend () -> Unit = {
                val failedPaths = ConcurrentHashMap.newKeySet<Path>()
                try {
                    val packedCount = when (format) {
                        ArchiveFormat.ZIP -> archiveService.packZip(
                            finalArchivePath, sourcePaths, appendToExisting,
                            onProgress = { count, name ->
                                indicator.fraction = if (totalFiles > 0) count.toDouble() / totalFiles else 1.0
                                indicator.text = "Packing $count / $totalFiles"
                                indicator.text2 = name
                            },
                            onError = { path, error ->
                                failedPaths.add(path)
                                fileErrorNotification("Failed to pack ${path.fileName}: ${fileErrorMessage(error)}")
                            },
                            isCancelled = { indicator.isCanceled },
                        )
                        ArchiveFormat.TAR_GZ -> archiveService.packTarGz(
                            finalArchivePath, sourcePaths,
                            onProgress = { count, name ->
                                indicator.fraction = if (totalFiles > 0) count.toDouble() / totalFiles else 1.0
                                indicator.text = "Packing $count / $totalFiles"
                                indicator.text2 = name
                            },
                            onError = { path, error ->
                                failedPaths.add(path)
                                fileErrorNotification("Failed to pack ${path.fileName}: ${fileErrorMessage(error)}")
                            },
                            isCancelled = { indicator.isCanceled },
                        )
                    }

                    if (!indicator.isCanceled && deleteAfterPacking && (packedCount > 0 || failedPaths.isEmpty())) {
                        val deletablePaths = sourcesSafeToDelete(sourcePaths, failedPaths)
                        val keptCount = sourcePaths.size - deletablePaths.size
                        if (keptCount > 0) {
                            fileErrorNotification(
                                "Kept $keptCount source ${if (keptCount == 1) "item" else "items"} " +
                                    "that failed to pack completely",
                            )
                        }
                        if (deletablePaths.isNotEmpty()) {
                            indicator.fraction = 0.0
                            indicator.text = "Deleting source files..."

                            fileOps.deleteFilesWithProgress(
                                paths = deletablePaths,
                                onProgress = { count, name ->
                                    indicator.fraction = if (totalFiles > 0) count.toDouble() / totalFiles else 1.0
                                    indicator.text = "Deleting $count / $totalFiles"
                                    indicator.text2 = name
                                },
                                onError = { path, error ->
                                    fileErrorNotification("Failed to delete ${path.fileName}: ${fileErrorMessage(error)}")
                                },
                                isCancelled = { indicator.isCanceled },
                            )
                        }
                    }
                } catch (e: Exception) {
                    fileErrorNotification("Packing failed: ${fileErrorMessage(e)}")
                }
            }
            if (position != null) {
                try {
                    changeArchiveAndRelist(
                        position,
                        checkWritable = deleteAfterPacking,
                        holdArchive = deleteAfterPacking,
                        change = work,
                    )
                } catch (e: IOException) {
                    fileErrorNotification("Packing failed: ${fileErrorMessage(e)}", e)
                }
            } else {
                work()
            }

            refreshPanelsAfterPack(finalArchivePath, relistSelf = position == null)
        }
    }
}

internal suspend fun FileTab.refreshPanelsAfterPack(archivePath: Path, relistSelf: Boolean = true) {
    val archiveFileName = archivePath.fileName.toString()
    val archiveParent = archivePath.parent
    if (archiveParent != null) fileOps.invalidateListingCache(archiveParent)
    if (archiveParent != null && archiveParent == currentPath) {
        if (relistSelf) refreshAfterVfsChange(selectName = archiveFileName)
        withContext(Dispatchers.EDT) {
            onRefreshOtherPanel()
        }
    } else {
        if (relistSelf) refreshAfterVfsChange()
        val otherPath = otherPanelPathProvider()
        if (archiveParent != null && otherPath != null && archiveParent == otherPath) {
            withContext(Dispatchers.EDT) {
                val otherPanel = stateService?.panelOf(this@refreshPanelsAfterPack)?.otherPanel
                if (otherPanel != null) {
                    otherPanel.refreshActiveTab(archiveFileName, requestFocus = false)
                } else {
                    onRefreshOtherPanel()
                }
            }
        } else {
            withContext(Dispatchers.EDT) {
                onRefreshOtherPanel()
            }
        }
    }
}

internal fun FileTab.performExtract() {
    val selected = getSelectedEntries().filter { isArchiveFile(it) }
    if (selected.isEmpty()) return
    val destination = otherPanelPathProvider() ?: destinationBasePath

    val dialog = ExtractDialog(project, selected, destination.toString(), destinationBasePath)
    if (!dialog.showAndGet()) return

    val destPath = resolveDestinationPath(dialog.destinationPath, destinationBasePath)
    if (rejectReadOnlyExtractDestination(destPath)) return

    extractArchives(selected.map { it.path }, destPath, dialog.policy)
}

internal fun FileTab.performExtractHere() {
    if (rejectReadOnlyExtractDestination(currentPath)) return
    val selected = getSelectedEntries().filter { isArchiveFile(it) }
    if (selected.isEmpty()) return
    extractArchives(selected.map { it.path }, currentPath, OverwritePolicy.ASK)
}

internal fun FileTab.isInsideReadOnlyArchive(path: Path): Boolean {
    val target = path.normalize()
    return listOfNotNull(currentVfs, getOtherPanelTab()?.currentVfs)
        .any { it.isReadOnly && target.startsWith(it.root.normalize()) }
}

private fun FileTab.rejectReadOnlyExtractDestination(destination: Path): Boolean {
    if (!isInsideReadOnlyArchive(destination)) return false
    fileErrorNotification("Cannot extract into a read-only archive")
    return true
}

internal fun FileTab.performExtractToSubdir() {
    val selected = getSelectedEntries().filter { isArchiveFile(it) }
    if (selected.isEmpty()) return
    val destination = extractToSubdirDefault(currentPath, isInsideArchive, destinationBasePath, selected.first().name)

    val dialog = ExtractDialog(project, selected, destination.toString(), destinationBasePath)
    if (!dialog.showAndGet()) return

    val destPath = resolveDestinationPath(dialog.destinationPath, destinationBasePath)
    if (rejectReadOnlyExtractDestination(destPath)) return

    extractArchives(selected.map { it.path }, destPath, dialog.policy)
}

internal fun extractToSubdirDefault(currentPath: Path, insideArchive: Boolean, destinationBasePath: Path, archiveName: String): Path =
    (if (insideArchive) destinationBasePath else currentPath).resolve(archiveBaseName(archiveName))

/**
 * Returns the archive name with its extension stripped, handling the common compound
 * forms (`foo.tar.gz` → `foo`, `foo.tar.bz2` → `foo`, `foo.tar.xz` → `foo`) as well as
 * single-extension archives (`foo.zip` → `foo`, `foo.tgz` → `foo`). The result is what
 * "Extract to Subdir" offers as the default subdirectory name.
 */
internal fun archiveBaseName(archiveName: String): String {
    val afterLast = archiveName.substringBeforeLast('.', archiveName)
    if (afterLast == archiveName) return archiveName
    return if (afterLast.endsWith(".tar", ignoreCase = true)) {
        afterLast.substringBeforeLast('.', afterLast)
    } else {
        afterLast
    }
}

internal fun FileTab.extractArchives(archivePaths: List<Path>, destination: Path, initialPolicy: OverwritePolicy) {
    val archiveService = project.service<ArchiveService>()
    val destinationArchive = archiveStackOwning(destination)

    fileOps.launch {
        withUninterruptedProgress(project, "Extracting files") { indicator ->
            val refusal = destinationArchive?.let { archiveWriteRefusal(it) }
            if (refusal != null) {
                fileErrorNotification("Failed to extract: ${fileErrorMessage(refusal)}", refusal)
                return@withUninterruptedProgress
            }
            val openProgress = VfsOpenProgress.fromIndicator(indicator)

            withLocks(transferWriteLocks(archivePaths + listOf(destination))) {
                val held = holdArchives(listOfNotNull(destinationArchive))
                try {
                    for (archivePath in archivePaths) {
                        if (indicator.isCanceled) break

                        indicator.isIndeterminate = true
                        indicator.text = "Opening ${archivePath.fileName}..."
                        var totalEntries = 0

                        archiveService.extractArchiveWithProgress(
                            archivePath = archivePath,
                            destination = destination,
                            initialPolicy = initialPolicy,
                            onProgress = { count, name ->
                                indicator.fraction = if (totalEntries > 0) count.toDouble() / totalEntries else 1.0
                                indicator.text = "Extracting $count / $totalEntries"
                                indicator.text2 = name
                            },
                            onOverwriteConfirm = { path ->
                                askOverwriteConfirm(path)
                            },
                            onError = { path, error ->
                                fileErrorNotification("Failed to extract ${path.fileName}: ${fileErrorMessage(error)}", error)
                            },
                            isCancelled = { indicator.isCanceled },
                            openProgress = openProgress,
                            onTotal = { total ->
                                totalEntries = total
                                indicator.isIndeterminate = false
                            },
                        )
                    }
                } finally {
                    withContext(Dispatchers.IO) { releaseArchives(held) }
                }
                if (destinationArchive != null) {
                    withContext(Dispatchers.IO) { saveArchiveStackLocked(destinationArchive) }
                }
            }
            destinationArchive?.let { SharedVfsRegistry.notifyMutated(it.first().vfs) }

            fileOps.invalidateListingCache(destination)
            refreshAfterVfsChange()
            withContext(Dispatchers.EDT) {
                onRefreshOtherPanel()
            }
        }
    }
}

internal fun openInSystemExplorer(path: Path) {
    RevealFileAction.openFile(path)
}

internal fun openDirectoryInSystemExplorer(path: Path) {
    RevealFileAction.openDirectory(path)
}

internal fun FileTab.openFile(entry: FileEntry) {
    if (entry.isNamedPipe) {
        turtleNotification("${entry.name} is a named pipe (FIFO) and cannot be opened", NotificationType.WARNING)
            .notify(project)
        return
    }
    val vfs = currentVfs
    if (vfs != null) {
        if (vfs.isReadOnly) {
            openVfsFileReadOnly(entry)
        } else {
            openVfsFileEditable(entry)
        }
        return
    }
    fileOps.launch {
        if (withContext(Dispatchers.IO) { isPipeOrDevice(entry.path) }) {
            fileErrorNotification("${entry.name} is a named pipe or device and cannot be opened")
            return@launch
        }
        val virtualFile = withContext(Dispatchers.IO) {
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(entry.path)
            vf?.fileType // pre-cache file type detection off EDT
            vf
        } ?: return@launch
        withContext(Dispatchers.EDT) {
            OpenFileDescriptor(project, virtualFile).navigate(true)
        }
    }
}

/**
 * Copy a VFS-internal file out to a fresh local temp directory so external code
 * (LocalFileSystem-backed editors, the OS file association handler) can see a
 * real path. Marks both the temp file and its parent dir for delete-on-exit and
 * runs the periodic stale-temp sweep so abandoned previous extractions don't
 * accumulate. [prefix] disambiguates the dir name purely for forensic use when
 * a leak shows up in /var/folders or %TEMP%.
 */
private suspend fun materializeVfsEntryToTemp(entry: FileEntry, prefix: String): Path =
    withContext(Dispatchers.IO) {
        VfsTempCleanup.cleanupOnce()
        // Pull bytes from the source archive into the stub first if this VFS does lazy
        // materialization (currently just .iso) — otherwise Files.copy below sees an empty
        // sparse file and the user opens a zero-byte view of their file.
        OpenVfsRegistry.materializeIfNeeded(entry.path)
        val tempDir = Files.createTempDirectory(prefix)
        VfsTempCleanup.claim(tempDir)
        val tempPath = tempDir.resolve(entry.path.fileName.toString())
        Files.copy(entry.path, tempPath)
        tempPath.toFile().deleteOnExit()
        tempDir.toFile().deleteOnExit()
        tempPath
    }

private fun FileTab.openVfsFileReadOnly(entry: FileEntry) {
    val vfs = currentVfs ?: return
    val isTempDirVfs = vfs !is ZipVirtualFileSystem
    fileOps.launch {
        try {
            val filePath = if (isTempDirVfs) {
                // Force a lazy VFS to stream this file's bytes onto the stub before the
                // editor opens it. No-op for fully-materialised VFSs (Tar/Crx/Rpm/Pak/Ar).
                withContext(Dispatchers.IO) { vfs.materialize(entry.path) }
                entry.path
            } else {
                materializeVfsEntryToTemp(entry, "turtle-vfs-view-")
            }
            val virtualFile = withContext(Dispatchers.IO) {
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(filePath)
                vf?.fileType
                vf
            } ?: return@launch
            withContext(Dispatchers.EDT) {
                OpenFileDescriptor(project, virtualFile).navigate(true)
            }
        } catch (e: Exception) {
            fileErrorNotification("Failed to open file: ${fileErrorMessage(e)}")
        }
    }
}

private fun FileTab.openVfsFileEditable(entry: FileEntry) {
    if (currentVfs == null) return
    val vfsFilePath = entry.path
    val stackRef = vfsStack.toMutableList()
    fileOps.launch {
        try {
            val tempPath = materializeVfsEntryToTemp(entry, "turtle-vfs-edit-")
            val virtualFile = withContext(Dispatchers.IO) {
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(tempPath)
                vf?.fileType
                vf
            } ?: return@launch

            // Capture the archive-relative path now, while vfsFilePath is still valid — the
            // write-back re-resolves the destination from it against the current VFS root so a
            // later flush (this file's own re-save, or another file saved from the same archive)
            // can't leave it pointing at a deleted temp dir.
            val innerVfs = stackRef.lastOrNull()?.vfs
            val vfsFileRel = if (innerVfs != null) vfsRelativePath(innerVfs, vfsFilePath) else ""

            val editService = project.service<VfsEditService>()
            editService.trackEdit(VfsEditEntry(vfsFilePath, tempPath, stackRef,
                vfsFileRelPath = vfsFileRel,
                vfsWriteMutex = vfsWriteMutex,
                onBeforeFlush = {
                    val innerVfs = currentVfs ?: return@VfsEditEntry ""
                    vfsRelativePath(innerVfs, currentPath)
                },
                onAfterFlush = { relPath ->
                    val innerVfs = currentVfs ?: return@VfsEditEntry
                    val newPath = if (relPath.isEmpty()) innerVfs.root else innerVfs.root.resolve(relPath)
                    fileOps.launch { navigateTo(newPath) }
                },
                onWriteBackFailed = { failed, cause ->
                    val archive = stackRef.firstOrNull()?.vfs?.archivePath?.fileName?.toString() ?: "the archive"
                    val reason = cause.message ?: cause.javaClass.simpleName
                    fileErrorNotification(
                        "Changes to \"${entry.name}\" were not written back to $archive: $reason. " +
                            "The edited copy is kept at ${failed.tempFilePath}; fix the problem and save again.",
                        cause,
                    )
                },
            ))

            withContext(Dispatchers.EDT) {
                OpenFileDescriptor(project, virtualFile).navigate(true)
            }
        } catch (e: Exception) {
            fileErrorNotification("Failed to open file: ${fileErrorMessage(e)}")
        }
    }
}

internal fun FileTab.openSelectedInAssociatedApp() {
    val entry = getSelectedEntry() ?: return
    if (entry.isParentLink || entry.isDirectory) return
    val vfs = currentVfs
    if (vfs != null) {
        val isZipVfs = vfs is ZipVirtualFileSystem
        fileOps.launch {
            try {
                val filePath = if (isZipVfs) {
                    materializeVfsEntryToTemp(entry, "turtle-vfs-app-")
                } else {
                    withContext(Dispatchers.IO) { vfs.materialize(entry.path) }
                    entry.path
                }
                // Desktop.open resolves the file association and launches the handler
                // synchronously — the JDK explicitly warns against calling it on the EDT.
                withContext(Dispatchers.IO) { openWithAssociatedApp(filePath) }
            } catch (e: Exception) {
                fileErrorNotification("Failed to open file: ${fileErrorMessage(e)}")
            }
        }
    } else {
        fileOps.launch {
            try {
                withContext(Dispatchers.IO) { openWithAssociatedApp(entry.path) }
            } catch (e: Exception) {
                fileErrorNotification("Failed to open file: ${fileErrorMessage(e)}")
            }
        }
    }
}

internal fun FileTab.runExecutable(entry: FileEntry) {
    if (entry.isDirectory || entry.isParentLink || isInsideArchive) return
    val workingDir = entry.path.parent ?: return
    fileOps.launch {
        try {
            val output = withContext(Dispatchers.IO) {
                val process = ProcessBuilder(entry.path.toString())
                    .directory(workingDir.toFile())
                    .start()
                val handler = OSProcessHandler(process, entry.name)
                val capture = CapturingProcessAdapter()
                handler.addProcessListener(capture)
                handler.startNotify()
                if (!handler.waitFor(RUN_EXECUTABLE_REFRESH_MS)) {
                    withContext(Dispatchers.EDT) { refresh(requestFocus = false) }
                    handler.waitFor()
                }
                capture.output
            }
            if (output.exitCode != 0) {
                val detail = output.stderr.ifBlank { output.stdout }.trim().take(500)
                fileErrorNotification(buildString {
                    append("\"${entry.name}\" exited with code ${output.exitCode}")
                    if (detail.isNotEmpty()) append("\n").append(detail)
                })
            }
        } catch (e: Exception) {
            fileErrorNotification("Failed to run \"${entry.name}\": ${fileErrorMessage(e)}")
        }
        withContext(Dispatchers.EDT) { refresh(requestFocus = false) }
    }
}

private const val RUN_EXECUTABLE_REFRESH_MS = 10_000L

internal fun FileTab.startRename() {
    val entry = getSelectedEntry() ?: return
    if (entry.isParentLink) return
    openRenameEditor(entry, entry.name)
}

internal fun FileTab.openRenameEditor(entry: FileEntry, initialName: String) {
    if (viewMode == ViewMode.TABLE) {
        val modelRow = (0 until tableModel.rowCount).firstOrNull { tableModel.getEntryAt(it)?.path == entry.path }
        val row = modelRow?.let { table.convertRowIndexToView(it) } ?: -1
        if (row >= 0) {
            table.setRowSelectionInterval(row, row)
            val nameViewCol = (0 until table.columnCount).firstOrNull {
                table.convertColumnIndexToModel(it) == FileTableModel.COL_NAME
            } ?: 0
            renameEditorInitialText = initialName
            table.editCellAt(row, nameViewCol)
            table.editorComponent?.requestFocusInWindow()
            return
        }
    }
    val newName = promptRenameName(initialName) ?: return
    if (newName.isNotBlank() && newName != entry.name) {
        performRename(entry, newName)
    }
}

internal fun FileTab.performRename(entry: FileEntry, newName: String): Job =
    fileOps.launch {
        try {
            val vfs = currentVfs
            if (vfs != null && vfs.isReadOnly) {
                fileErrorNotification("Cannot rename in a read-only archive")
                return@launch
            }
            if (MultiRenameTemplate.resolveTarget(entry.path, newName) == null) {
                val destination = if (vfs == null) resolveRenameDestination(entry.path, newName) else null
                if (destination == null) {
                    fileErrorNotification("Cannot rename \"${entry.name}\": \"$newName\" is not a valid file name")
                } else {
                    renameIntoPath(entry, destination)
                }
                return@launch
            }
            val target = entry.path.parent?.resolve(newName)
            val collision = target?.let { withContext(Dispatchers.IO) { detectRenameCollision(entry.path, it, newName) } }
            var makeRoom: suspend () -> Unit = {}
            if (collision != null) {
                when (withContext(Dispatchers.EDT) { askRenameCollision(collision) }) {
                    RenameCollisionChoice.OVERWRITE -> makeRoom = { deleteRenameTarget(collision.target, vfs) }
                    RenameCollisionChoice.RENAME_TARGET -> {
                        val existingName = withContext(Dispatchers.EDT) { askRenameExistingName(collision.target) }
                            ?: return@launch
                        if (MultiRenameTemplate.resolveTarget(collision.target, existingName) == null) {
                            fileErrorNotification("Cannot rename \"${collision.target.fileName}\": \"$existingName\" is not a valid file name")
                            return@launch
                        }
                        val taken = withContext(Dispatchers.IO) {
                            detectRenameCollision(collision.target, collision.target.resolveSibling(existingName), existingName)
                        }
                        if (taken != null) {
                            fileErrorNotification("Cannot rename \"${collision.target.fileName}\" to \"$existingName\": it already exists")
                            return@launch
                        }
                        makeRoom = { renamePath(collision.target, existingName, vfs) }
                    }
                    RenameCollisionChoice.KEEP_EDITING -> {
                        withContext(Dispatchers.EDT) { openRenameEditor(entry, newName) }
                        return@launch
                    }
                    RenameCollisionChoice.CANCEL -> return@launch
                }
            }
            val rename: suspend () -> Unit = {
                makeRoom()
                val source = if (vfs != null && entry.path.fileSystem != FileSystems.getDefault()) {
                    vfs.getPath(entry.path.toString())
                } else {
                    entry.path
                }
                renamePath(source, newName, vfs)
            }
            if (vfs != null) {
                changeArchiveAndRelist(selectName = newName, holdArchive = false, change = rename)
            } else {
                rename()
                navigateTo(currentPath, selectName = newName)
            }
        } catch (e: Exception) {
            fileErrorNotification("Rename failed: ${fileErrorMessage(e)}")
        }
    }

private suspend fun FileTab.renamePath(path: Path, newName: String, vfs: VirtualFileSystem?) {
    if (vfs != null) {
        vfs.renameFile(path, newName)
        return
    }
    // Rename via IntelliJ VFS if possible, so open editors track the rename
    val vFile = LocalFileSystem.getInstance().findFileByNioFile(path)
    if (vFile != null) {
        withContext(Dispatchers.EDT) {
            WriteAction.run<Exception> {
                vFile.rename(this, newName)
            }
        }
        // FileOperationService.renameFile() invalidates the listing cache
        // itself; the VFS rename path bypasses it, so do it here.
        path.parent?.let { fileOps.invalidateListingCache(it) }
    } else {
        fileOps.renameFile(path, newName)
    }
}

private suspend fun FileTab.deleteRenameTarget(target: Path, vfs: VirtualFileSystem?) {
    if (vfs == null) {
        val vFile = LocalFileSystem.getInstance().findFileByNioFile(target)
        if (vFile != null) {
            withContext(Dispatchers.EDT) {
                WriteAction.run<Exception> {
                    vFile.delete(this)
                }
            }
            target.parent?.let { fileOps.invalidateListingCache(it) }
            return
        }
    }
    withContext(Dispatchers.IO) { Files.delete(target) }
}

internal fun FileTab.viewSelectedFile() {
    val entry = getSelectedEntry() ?: return
    if (!entry.isParentLink && !entry.isDirectory) {
        openFile(entry)
    }
}

/**
 * Stores the last multi-rename as (originalPath, finalPath) pairs so Undo can reverse it.
 * Undo is a per-plugin-process single slot — rerunning multi-rename overwrites the slot.
 * Stored on the object, not per-tab, so undoing works regardless of which panel is focused
 * (the user might switch tabs between the rename and the undo).
 */
internal object MultiRenameUndo {
    @Volatile
    var lastBatch: List<Pair<Path, Path>>? = null

    @Volatile
    var createdDirectories: List<Path> = emptyList()
}

internal fun FileTab.performMultiRename() {
    if (currentVfs?.isReadOnly == true) {
        fileErrorNotification("Cannot rename inside a read-only archive")
        return
    }
    val selected = getSelectedEntries().filter { !it.isParentLink }
    val targets = selected.ifEmpty {
        // When nothing is selected, default to every non-parent entry in the current view.
        (0 until tableModel.rowCount).mapNotNull { tableModel.getEntryAt(it) }.filter { !it.isParentLink }
    }
    if (targets.isEmpty()) {
        fileErrorNotification("Nothing to rename")
        return
    }
    val dialog = MultiRenameDialog(project, targets, allowPaths = currentVfs == null)
    if (!dialog.showAndGet()) return
    val pairs = dialog.result?.pairs.orEmpty()
    if (pairs.isEmpty()) return
    runMultiRename(pairs)
}

internal fun FileTab.runMultiRename(pairs: List<Pair<FileEntry, String>>) {
    fileOps.launch {
        // Two-phase rename to survive cyclic swaps like a↔b: first move every source to a
        // uniquely-named temp file, then move each temp to its final target. Without this,
        // renaming a→b when b also needs renaming would collide on the first move.
        val directories = pairs.mapNotNull { it.first.path.parent }.toSet()
        try {
            val vfs = currentVfs
            val insideArchive = vfs != null
            val move: (Path, Path) -> Unit = if (vfs != null) vfs::moveEntry else { from, to -> Files.move(from, to) }
            var completed = emptyList<Pair<Path, Path>>()
            val created = mutableListOf<Path>()
            val rename: suspend () -> Unit = {
                completed = withContext(Dispatchers.IO) {
                    renameBatch(pairs.map { it.first.path to it.second }, allowPaths = vfs == null, createdDirectories = created, move = move)
                }
                (completed.flatMap { listOf(it.first.parent, it.second.parent) } + created.map { it.parent })
                    .filterNotNull()
                    .toSet()
                    .forEach { fileOps.invalidateListingCache(it) }
            }
            if (insideArchive) changeArchiveAndRelist(change = rename) else rename()
            MultiRenameUndo.lastBatch = if (insideArchive) null else completed
            MultiRenameUndo.createdDirectories = if (insideArchive) emptyList() else created.toList()
            withContext(Dispatchers.EDT) {
                val tab = this@runMultiRename
                // Look up the live shortcut for the Undo action so the hint stays correct if
                // the user has rebound it. Empty when the user has cleared the binding.
                val undoAction = ActionManager.getInstance()
                    .getAction("TurtleCommander.MultiRenameUndo")
                val shortcut = undoAction?.let {
                    KeymapUtil.getFirstKeyboardShortcutText(it)
                }.orEmpty()
                val hint = if (!insideArchive && shortcut.isNotEmpty()) " Press $shortcut to undo." else ""
                val content = "Renamed ${completed.size} file(s).$hint"
                val notification = turtleNotification(content, NotificationType.INFORMATION)
                if (!insideArchive) {
                    notification.addAction(createSimpleExpiring("Undo") {
                        tab.performMultiRenameUndo()
                    })
                }
                notification.notify(project)
            }
            if (!insideArchive) navigateTo(currentPath)
        } catch (e: Exception) {
            directories.forEach { fileOps.invalidateListingCache(it) }
            val outcome = if (e.suppressed.isEmpty()) {
                "nothing was renamed"
            } else {
                "${e.suppressed.size} file(s) could not be restored to their old names"
            }
            fileErrorNotification("Multi-rename failed, $outcome: ${fileErrorMessage(e)}")
            if (currentVfs != null) refreshAfterVfsChange() else navigateTo(currentPath)
        }
    }
}

internal fun renameBatch(
    pairs: List<Pair<Path, String>>,
    allowPaths: Boolean = false,
    createdDirectories: MutableList<Path> = mutableListOf(),
    move: (Path, Path) -> Unit = { from, to -> Files.move(from, to) },
): List<Pair<Path, Path>> {
    val planned = pairs.map { (source, finalName) ->
        source to (MultiRenameTemplate.resolveTarget(source, finalName, allowPaths) ?: throw IOException("Invalid file name: $finalName"))
    }
    return moveBatch(planned, createdDirectories, move)
}

internal fun undoRenameBatch(completed: List<Pair<Path, Path>>) {
    moveBatch(completed.filter { Files.exists(it.second) }.map { (original, current) -> current to original })
}

private fun moveBatch(
    planned: List<Pair<Path, Path>>,
    createdDirectories: MutableList<Path> = mutableListOf(),
    move: (Path, Path) -> Unit = { from, to -> Files.move(from, to) },
): List<Pair<Path, Path>> {
    val parked = mutableListOf<Triple<Path, Path, Path>>()
    val completed = mutableListOf<Pair<Path, Path>>()
    try {
        for ((source, finalPath) in planned) {
            if (source.parent == null) continue
            val temp = stagingSibling(source, "multirename")
            move(source, temp)
            parked.add(Triple(source, temp, finalPath))
        }
        for ((original, temp, finalPath) in parked) {
            val directory = finalPath.parent
            if (directory != null && !Files.isDirectory(directory)) {
                createdDirectories.addAll(planRenameIntoPath(original, finalPath).newDirectories)
                Files.createDirectories(directory)
            }
            move(temp, finalPath)
            completed.add(original to finalPath)
        }
        return completed
    } catch (e: Exception) {
        val renamed = completed.toMap()
        val stuck = mutableSetOf<Path>()
        for ((original, temp, finalPath) in parked) {
            if (original !in renamed) continue
            try {
                move(finalPath, temp)
            } catch (restore: Exception) {
                e.addSuppressed(restore)
                stuck.add(original)
            }
        }
        for ((original, temp, _) in parked) {
            if (original in stuck) continue
            try {
                move(temp, original)
            } catch (restore: Exception) {
                e.addSuppressed(restore)
            }
        }
        removeEmptyDirectories(createdDirectories)
        createdDirectories.clear()
        throw e
    }
}

internal fun FileTab.performMultiRenameUndo() {
    val batch = MultiRenameUndo.lastBatch
    val created = MultiRenameUndo.createdDirectories
    if (batch.isNullOrEmpty()) {
        fileErrorNotification("Nothing to undo")
        return
    }
    fileOps.launch {
        try {
            withContext(Dispatchers.IO) {
                undoRenameBatch(batch)
                removeEmptyDirectories(created)
            }
            (batch.mapNotNull { it.first.parent } + batch.mapNotNull { it.second.parent } + created.mapNotNull { it.parent })
                .toSet()
                .forEach { fileOps.invalidateListingCache(it) }
            MultiRenameUndo.lastBatch = null
            MultiRenameUndo.createdDirectories = emptyList()
            navigateTo(currentPath)
        } catch (e: Exception) {
            batch.flatMap { listOf(it.first.parent, it.second.parent) }.filterNotNull().toSet()
                .forEach { fileOps.invalidateListingCache(it) }
            val outcome = if (e.suppressed.isEmpty()) {
                "the files keep their new names"
            } else {
                "${e.suppressed.size} file(s) could not be put back under their new names"
            }
            fileErrorNotification("Undo failed, $outcome: ${fileErrorMessage(e)}")
            navigateTo(currentPath)
        }
    }
}

/**
 * Outcome of the "archive already exists" prompt in [performPack]. Distinct from the
 * raw button index so the dispatch in performPack reads as a typed three-way decision
 * regardless of which format-specific button set was actually shown.
 */
private enum class ArchiveExistsAction { OVERWRITE, APPEND, CANCEL }

/**
 * Show the "archive already exists" dialog and translate the chosen button into
 * an [ArchiveExistsAction]. Append is only offered for formats that support it
 * (currently ZIP); for other formats the dialog is reduced to Overwrite / Cancel
 * and "1" maps to Cancel rather than Append.
 */
private fun askArchiveExistsAction(
    project: Project,
    archivePath: Path,
    format: ArchiveFormat,
): ArchiveExistsAction {
    val supportsAppend = format == ArchiveFormat.ZIP
    val options = if (supportsAppend) {
        arrayOf("Overwrite", "Add to Existing", "Cancel")
    } else {
        arrayOf("Overwrite", "Cancel")
    }
    val result = Messages.showDialog(
        project,
        "Archive already exists:\n${archivePath.fileName}\n\nWhat would you like to do?",
        "Archive Exists",
        options,
        0,
        Messages.getQuestionIcon(),
    )
    return when (result) {
        0 -> ArchiveExistsAction.OVERWRITE
        1 if supportsAppend -> ArchiveExistsAction.APPEND
        else -> ArchiveExistsAction.CANCEL
    }
}

private suspend fun askOverwriteConfirm(path: Path): OverwriteResponse {
    return withContext(Dispatchers.EDT) {
        // Order matches the array index returned by Messages.showDialog. Messages.CANCEL_BUTTON
        // (Esc / X) maps to the same OverwriteResponse.CANCEL slot at index 6 so the user can't
        // accidentally fall into a stale default.
        val labels = arrayOf(
            "Overwrite",
            "Skip",
            "Overwrite All",
            "Skip All",
            "Overwrite if Older",
            "Overwrite All Older",
            "Cancel",
        )
        val result = Messages.showDialog(
            null,
            "File already exists:\n${path.fileName}\n\nWhat would you like to do?",
            "File Exists",
            labels,
            0,
            Messages.getQuestionIcon(),
        )
        when (result) {
            0 -> OverwriteResponse.OVERWRITE
            1 -> OverwriteResponse.SKIP
            2 -> OverwriteResponse.OVERWRITE_ALL
            3 -> OverwriteResponse.SKIP_ALL
            4 -> OverwriteResponse.OVERWRITE_IF_OLDER
            5 -> OverwriteResponse.OVERWRITE_ALL_IF_OLDER
            else -> OverwriteResponse.CANCEL
        }
    }
}

internal fun resolveDestinationPath(input: String, base: Path): Path {
    val path = Path.of(input.trim())
    if (path.isAbsolute) return path
    if (base.fileSystem != FileSystems.getDefault()) {
        throw InvalidPathException(input, "relative paths cannot be resolved inside an archive, enter a full path")
    }
    return base.resolve(path)
}

internal fun recycleBinWanted(forcePermanent: Boolean, insideArchive: Boolean, setting: Boolean): Boolean =
    !forcePermanent && !insideArchive && setting
