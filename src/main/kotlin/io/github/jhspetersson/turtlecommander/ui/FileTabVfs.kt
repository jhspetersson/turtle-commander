package io.github.jhspetersson.turtlecommander.ui
import io.github.jhspetersson.turtlecommander.service.VfsTempCleanup
import io.github.jhspetersson.turtlecommander.vfs.vfsRelativePath as vfsRootRelativePath
import java.io.File

import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.util.fileErrorMessage
import io.github.jhspetersson.turtlecommander.util.withIndicatorProgress
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.resolveEntryPath
import io.github.jhspetersson.turtlecommander.vfs.SilentVfsOpenException
import io.github.jhspetersson.turtlecommander.vfs.SharedVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.VfsOpenCancelledException
import io.github.jhspetersson.turtlecommander.vfs.VfsOpenProgress
import io.github.jhspetersson.turtlecommander.vfs.VfsStackEntry
import io.github.jhspetersson.turtlecommander.vfs.VfsWriteLocks
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystem
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystemRegistry
import io.github.jhspetersson.turtlecommander.vfs.writeBackNestedStack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.intellij.openapi.progress.ProcessCanceledException
import java.io.Closeable
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileSystemException
import java.nio.file.FileSystems
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.Path
import io.github.jhspetersson.turtlecommander.util.shownParentOf
import io.github.jhspetersson.turtlecommander.util.shownSeparator

internal fun FileTab.enterVfs(entry: FileEntry) {
    fileOps.launch { openVfs(entry) }
}

internal suspend fun FileTab.openArchive(archivePath: Path, directory: String, selectName: String?) {
    val entry = withContext(Dispatchers.IO) {
        try {
            FileEntry(
                name = archivePath.fileName?.toString() ?: archivePath.toString(),
                path = archivePath,
                isDirectory = false,
                size = Files.size(archivePath),
                lastModified = Files.getLastModifiedTime(archivePath),
                permissions = "",
            )
        } catch (_: Exception) {
            null
        }
    } ?: return
    openVfs(entry, directory, selectName)
}

private fun FileTab.notifyUnextractableEntries(vfs: VirtualFileSystem, fileName: String) {
    val entries = vfs.unextractableEntries
    if (entries.isEmpty()) return
    val shown = entries.take(3).joinToString(", ")
    val more = if (entries.size > 3) " and ${entries.size - 3} more" else ""
    val noun = if (entries.size == 1) "entry" else "entries"
    fileErrorNotification("Opened $fileName read-only: ${entries.size} $noun could not be extracted ($shown$more)")
}

internal suspend fun FileTab.openVfs(entry: FileEntry, directory: String = "", selectName: String? = null) {
    val archivePath = entry.path
    if (vfsStack.lastOrNull()?.parentPath == archivePath) return
    if (!vfsOpening.compareAndSet(null, archivePath)) return
    try {
        openVfsExclusively(entry, directory, selectName)
    } finally {
        vfsOpening.compareAndSet(archivePath, null)
    }
}

private suspend fun FileTab.openVfsExclusively(entry: FileEntry, directory: String, selectName: String?) {
    val archivePath = entry.path
    val fileName = archivePath.fileName?.toString() ?: "archive"
    val startPath = currentPath
    val startGeneration = navigationGeneration.get()
    withIndicatorProgress(project, "Opening $fileName…") { indicator ->
        // Same graceful-cancel contract as the operations in FileTabOperations:
        // extraction observes the cancel request through the polled hook and returns
        // a partial VFS that the checks below close - NonCancellable keeps an abrupt
        // CancellationException from skipping that cleanup or leaving a VFS on the
        // stack without the follow-up navigation.
        withContext(NonCancellable) {
            val openProgress = VfsOpenProgress.fromIndicator(indicator)
            try {
                if (vfsStack.isEmpty()) {
                    val vfs = withContext(Dispatchers.IO) {
                        SharedVfsRegistry.acquire(archivePath, openProgress)
                    }
                    if (indicator.isCanceled || disposed || vfsStack.isNotEmpty() || navigatedAwaySince(startPath, startGeneration)) {
                        runCatching { SharedVfsRegistry.release(vfs) }
                        return@withContext
                    }
                    attachSharedVfs(vfs, archivePath)
                    vfsOpening.compareAndSet(archivePath, null)
                    notifyUnextractableEntries(vfs, fileName)
                    navigateTo(vfsDirectory(vfs, directory), selectName)
                } else {
                    var tempFile: File? = null
                    val insideReadOnlyArchive = vfsStack.any { it.vfs.isReadOnly }
                    val outer = vfsStack.last().vfs
                    try {
                        VfsTempCleanup.cleanupOnce()
                        val vfs = withContext(Dispatchers.IO) {
                            // If the parent VFS is lazy (an .iso), the entry we're about to nest
                            // into is still a sparse stub on disk - stream the actual bytes from
                            // the disc image first so the Files.copy below sees real content.
                            // No-op for any VFS that already extracted everything in extract().
                            OpenVfsRegistry.materializeIfNeeded(archivePath)
                            val tempDir = Files.createTempDirectory("turtle-vfs-")
                            VfsTempCleanup.claim(tempDir)
                            val tempPath = tempDir.resolve(fileName)
                            tempFile = tempPath.toFile()
                            Files.copy(archivePath, tempPath)
                            if (insideReadOnlyArchive) tempPath.toFile().setWritable(false)
                            VirtualFileSystemRegistry.create(tempPath, openProgress)
                        }
                        if (indicator.isCanceled || disposed || currentVfs !== outer || navigatedAwaySince(startPath, startGeneration)) {
                            vfs.close()
                            tempFile?.parentFile?.let { VfsTempCleanup.discard(it.toPath()) }
                            return@withContext
                        }
                        vfsStack.add(VfsStackEntry(vfs, archivePath, tempFile))
                        vfsOpening.compareAndSet(archivePath, null)
                        notifyUnextractableEntries(vfs, fileName)
                        navigateTo(vfsDirectory(vfs, directory), selectName)
                    } catch (_: SilentVfsOpenException) {
                        // Recognised extension but unrecognised contents (e.g. a .pak that is
                        // neither PAK nor ZIP): fall through to opening it as a normal file.
                        tempFile?.parentFile?.let { VfsTempCleanup.discard(it.toPath()) }
                        openFile(entry)
                    } catch (_: VfsOpenCancelledException) {
                        tempFile?.parentFile?.let { VfsTempCleanup.discard(it.toPath()) }
                    } catch (e: Exception) {
                        tempFile?.parentFile?.let { VfsTempCleanup.discard(it.toPath()) }
                        if (currentVfs === outer) fileErrorNotification("Cannot open nested archive: ${fileErrorMessage(e)}", e)
                    }
                }
            } catch (_: SilentVfsOpenException) {
                // Recognised extension but unrecognised contents: open it as a normal file.
                openFile(entry)
            } catch (_: VfsOpenCancelledException) {
            } catch (e: Exception) {
                fileErrorNotification("Cannot open archive: ${fileErrorMessage(e)}", e)
            }
        }
    }
}

private suspend fun vfsDirectory(vfs: VirtualFileSystem, directory: String): Path {
    if (directory.isEmpty()) return vfs.root
    val resolved = resolveEntryPath(vfs.root, directory) ?: return vfs.root
    return if (withContext(Dispatchers.IO) { Files.isDirectory(resolved) }) resolved else vfs.root
}

internal fun FileTab.exitVfs() {
    if (vfsStack.isEmpty()) return
    val entry = vfsStack.removeLast()
    exitedArchivePath = currentPath
    // Close off the EDT under the write mutex — see FileTab.scheduleVfsClose. Closing here
    // (Backspace at an archive root) used to run the recursive temp-dir delete inline and could
    // race an in-flight write-back on the same stack.
    scheduleVfsClose(listOf(entry))
    val parentPath = entry.parentPath
    val selectName = parentPath.fileName?.toString() ?: ""
    if (vfsStack.isNotEmpty()) {
        val parentVfsPath = parentPath.parent ?: vfsStack.last().vfs.root
        fileOps.launch { navigateTo(parentVfsPath, selectName = selectName) }
    } else {
        fileOps.launch { navigateTo(parentPath.parent ?: parentPath, selectName = selectName) }
    }
}

internal fun FileTab.handleVfsBreadcrumbClick(segmentPath: String) {
    val outerArchiveStr = vfsStack.first().parentPath.toString()

    if (segmentPath.length < outerArchiveStr.length) {
        closeVfsStackAsync()
        val path = try { Path.of(segmentPath) } catch (_: Exception) { null }
        if (path != null) {
            // Stat off the EDT: a dead network path can block for many seconds.
            fileOps.launch {
                if (withContext(Dispatchers.IO) { Files.isDirectory(path) }) {
                    navigateTo(path)
                }
            }
        }
        return
    }

    val (_, prefixes) = buildVfsStackPrefixes()

    var targetLevel = -1
    for (i in prefixes.indices.reversed()) {
        if (segmentPath.length >= prefixes[i].length) {
            targetLevel = i
            break
        }
    }

    if (targetLevel < 0) return

    val removed = mutableListOf<VfsStackEntry>()
    while (vfsStack.size > targetLevel + 1) {
        removed.add(vfsStack.removeLast())
    }
    scheduleVfsClose(removed)

    val vfs = vfsStack.last().vfs
    val archivePrefix = prefixes[targetLevel]
    val relativePath = segmentPath.removePrefix(archivePrefix)
        .removePrefix("\\").removePrefix("/")
        .replace("\\", "/")
    val vfsPath = if (relativePath.isEmpty()) vfs.root else vfs.getPath("/$relativePath")
    fileOps.launch { navigateTo(vfsPath) }
}

/**
 * Body of the nested-archive write-back loop. The caller is responsible for holding
 * [FileTab.vfsWriteMutex] and for being on [Dispatchers.IO]. Split out so callers that
 * also need to flush the innermost VFS atomically (e.g. [refreshAfterVfsChange]) can
 * do so under the same lock without re-entering the mutex.
 */
internal fun FileTab.writeBackNestedArchivesLocked() {
    writeBackNestedStack(vfsStack)
}

internal suspend fun FileTab.writeBackNestedArchives() {
    withContext(Dispatchers.IO) {
        vfsWriteMutex.withLock {
            writeBackNestedArchivesLocked()
        }
    }
    notifySharedVfsMutated()
}

internal fun archiveSaveFailureMessage(vfs: VirtualFileSystem, cause: Throwable): String {
    val archive = vfs.archivePath.fileName?.toString() ?: vfs.archivePath.toString()
    val reason = cause.message ?: cause.javaClass.simpleName
    val kept = if (vfs.root.fileSystem == FileSystems.getDefault()) {
        " The unsaved files are kept in ${vfs.root} until the archive is closed; fix the problem and refresh to retry."
    } else {
        ""
    }
    return "Changes inside \"$archive\" were not saved: $reason.$kept"
}

internal fun FileTab.saveArchiveStackLocked(stack: List<VfsStackEntry>): Boolean {
    val vfs = stack.lastOrNull()?.vfs ?: return true
    return try {
        vfs.flush()
        writeBackNestedStack(stack)
        true
    } catch (e: ProcessCanceledException) {
        throw e
    } catch (e: Exception) {
        onArchiveSaveFailed(vfs, e)
        false
    }
}

internal suspend fun FileTab.saveArchiveAndRelist(
    stack: List<VfsStackEntry>,
    relativePath: String,
    selectName: String?,
    requestFocus: Boolean,
    holdArchive: Boolean = false,
    change: suspend () -> Unit = {},
) {
    val vfs = stack.last().vfs
    val mutex = VfsWriteLocks.of(stack.first().vfs)
    mutex.withLock {
        val held = if (holdArchive) holdArchives(listOf(stack)) else emptyList()
        try {
            change()
        } finally {
            withContext(Dispatchers.IO) {
                releaseArchives(held)
                saveArchiveStackLocked(stack)
            }
        }
    }
    stack.first().let { SharedVfsRegistry.notifyMutated(it.vfs, it.mutationListener) }
    if (currentVfs !== vfs) return
    val startPath = if (relativePath.isEmpty()) vfs.root else vfs.root.resolve(relativePath)
    val here = vfsRelativePath(vfs, currentPath)
    if (sameArchivePlace(here, relativePath)) {
        navigateTo(startPath, selectName = selectName, requestFocus = requestFocus)
        return
    }
    val herePath = if (here.isEmpty()) vfs.root else vfs.root.resolve(here)
    val stillThere = withContext(Dispatchers.IO) { runCatching { Files.isDirectory(herePath) }.getOrDefault(false) }
    if (stillThere) navigateTo(herePath, requestFocus = requestFocus) else navigateTo(startPath, selectName = selectName, requestFocus = requestFocus)
}

private fun sameArchivePlace(first: String, second: String): Boolean =
    first.replace('\\', '/').trim('/') == second.replace('\\', '/').trim('/')

internal suspend fun FileTab.refreshAfterVfsChange(selectName: String? = null) {
    invalidateFreeSpaceCache()
    val vfs = currentVfs
    if (vfs != null) {
        saveArchiveAndRelist(vfsStack.toList(), vfsRelativePath(vfs, currentPath), selectName, requestFocus = true)
    } else {
        navigateTo(currentPath, selectName = selectName)
    }
}

internal fun vfsRelativePath(vfs: VirtualFileSystem, path: Path): String {
    return vfsRootRelativePath(vfs.root, path)
}

/**
 * Builds the prefix string for each level of the VFS stack, e.g.
 * `["C:\dir\archive.zip", "C:\dir\archive.zip\inner.tar"]`.
 */
internal fun FileTab.buildVfsStackPrefixes(): Pair<String, List<String>> {
    val separator = shownSeparator(vfsStack.first().parentPath.toString())
    val prefixes = mutableListOf<String>()
    val sb = StringBuilder()
    for ((i, stackEntry) in vfsStack.withIndex()) {
        if (i == 0) {
            sb.append(stackEntry.parentPath.toString())
        } else {
            val parentVfs = vfsStack[i - 1].vfs
            val nestedPath = vfsRelativePath(parentVfs, stackEntry.parentPath)
                .removePrefix("/").replace("/", separator)
            sb.append(separator).append(nestedPath)
        }
        prefixes.add(sb.toString())
    }
    return separator to prefixes
}

internal fun FileTab.shownParentPath(): String =
    if (isInsideArchive) shownParentOf(getDisplayPath()) else currentPath.parent?.toString().orEmpty()

fun FileTab.getDisplayPath(): String {
    val vfs = currentVfs ?: return currentPath.toString()
    val (separator, prefixes) = buildVfsStackPrefixes()
    val sb = StringBuilder(prefixes.last())
    if (!vfs.isRoot(currentPath)) {
        val relativePath = vfsRelativePath(vfs, currentPath)
        sb.append(separator).append(relativePath.removePrefix("/").replace("/", separator))
    }
    return sb.toString()
}

fun FileTab.tabTitle(): String {
    if (currentVfs == null) return currentPath.fileName?.toString() ?: currentPath.toString()
    val display = getDisplayPath().trimEnd('/', '\\')
    return display.substringAfterLast('/').substringAfterLast('\\')
}

internal fun FileTab.attachSharedVfs(vfs: VirtualFileSystem, archivePath: Path) {
    val entry = VfsStackEntry(vfs, archivePath)
    val listener: () -> Unit = { onSharedVfsMutated() }
    entry.mutationListener = listener
    SharedVfsRegistry.addMutationListener(vfs, listener)
    vfsStack.add(entry)
}

internal fun FileTab.detachSharedVfs(entry: VfsStackEntry) {
    entry.mutationListener?.let { SharedVfsRegistry.removeMutationListener(entry.vfs, it) }
    entry.mutationListener = null
}

internal fun FileTab.notifySharedVfsMutated() {
    vfsStack.firstOrNull()?.let { SharedVfsRegistry.notifyMutated(it.vfs, it.mutationListener) }
}

internal fun FileTab.onSharedVfsMutated() {
    fileOps.launch {
        val stack = vfsStack.toList()
        val first = stack.firstOrNull() ?: return@launch
        val innermost = stack.last()
        val position = if (currentVfs === innermost.vfs) vfsRelativePath(innermost.vfs, currentPath) else null
        val refreshed = withContext(Dispatchers.IO) {
            vfsWriteMutex.withLock {
                val current = vfsStack.toList()
                if (current.size != stack.size || current.indices.any { current[it] !== stack[it] }) return@withLock false
                val names = (1 until stack.size).map { level ->
                    runCatching { vfsRelativePath(stack[level - 1].vfs, stack[level].parentPath) }.getOrNull()
                }
                var any = false
                for (level in 1 until stack.size) {
                    val name = names[level - 1] ?: break
                    val parent = stack[level - 1].vfs
                    val entry = stack[level]
                    entry.parentPath = if (name.isEmpty()) parent.root else parent.root.resolve(name)
                    if (runCatching { entry.takeParentCopy() }.getOrDefault(false)) any = true
                }
                any
            }
        }
        if (stack.size > 1) {
            if (refreshed && position != null && currentVfs === innermost.vfs) {
                val newPath = if (position.isEmpty()) innermost.vfs.root else innermost.vfs.root.resolve(position)
                val target = withContext(Dispatchers.IO) {
                    if (Files.exists(newPath)) newPath else innermost.vfs.root
                }
                navigateTo(target, requestFocus = false)
            }
        } else if (currentVfs === first.vfs) {
            val rel = vfsRelativePath(first.vfs, currentPath)
            val newPath = if (rel.isEmpty()) first.vfs.root else first.vfs.root.resolve(rel)
            val target = withContext(Dispatchers.IO) {
                if (Files.exists(newPath)) newPath else first.vfs.root
            }
            navigateTo(target, requestFocus = false)
        }
    }
}

internal class ArchivePosition(val stack: List<VfsStackEntry>, val relativePath: String)

internal fun FileTab.archivePosition(): ArchivePosition? {
    val vfs = currentVfs ?: return null
    return ArchivePosition(vfsStack.toList(), vfsRelativePath(vfs, currentPath))
}

internal suspend fun FileTab.changeArchiveAndRelist(
    selectName: String? = null,
    holdArchive: Boolean = true,
    change: suspend () -> Unit,
) {
    val position = archivePosition()
    if (position == null) {
        change()
        refreshAfterVfsChange(selectName)
        return
    }
    changeArchiveAndRelist(position, selectName, holdArchive = holdArchive, change = change)
}

internal suspend fun FileTab.changeArchiveAndRelist(
    position: ArchivePosition,
    selectName: String? = null,
    checkWritable: Boolean = true,
    holdArchive: Boolean = true,
    change: suspend () -> Unit,
) {
    if (checkWritable) archiveWriteRefusal(position.stack)?.let { throw it }
    invalidateFreeSpaceCache()
    saveArchiveAndRelist(
        position.stack, position.relativePath, selectName,
        requestFocus = true, holdArchive = holdArchive, change = change,
    )
}

internal fun holdArchiveOpen(archive: Path): Closeable? = try {
    FileChannel.open(archive, StandardOpenOption.WRITE)
} catch (_: IOException) {
    null
}

internal suspend fun FileTab.holdArchives(stacks: List<List<VfsStackEntry>>): List<Closeable> =
    withContext(Dispatchers.IO) {
        stacks.filter { stack -> stack.none { it.vfs.isReadOnly } }
            .mapNotNull { it.firstOrNull()?.vfs?.archivePath }
            .distinct()
            .mapNotNull { archiveHold(it) }
    }

internal fun releaseArchives(held: List<Closeable>) {
    held.forEach { runCatching { it.close() } }
}

internal fun archiveWriteObstacle(archive: Path): IOException? = try {
    FileChannel.open(archive, StandardOpenOption.WRITE).close()
    null
} catch (_: NoSuchFileException) {
    null
} catch (e: IOException) {
    e
}

internal suspend fun FileTab.archiveWriteRefusal(stack: List<VfsStackEntry>): IOException? {
    val archive = stack.firstOrNull()?.vfs?.archivePath ?: return null
    val obstacle = withContext(Dispatchers.IO) { archiveWriteProbe(archive) } ?: return null
    val reason = (obstacle as? FileSystemException)?.reason ?: obstacle.message ?: obstacle.javaClass.simpleName
    return IOException("\"${archive.fileName}\" cannot be changed right now: $reason", obstacle)
}
