package io.github.jhspetersson.turtlecommander.vfs

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.io.IOException
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap

class VfsStackEntry(
    val vfs: VirtualFileSystem,
    parentPath: Path,
    val tempFile: File? = null,
) {
    var parentPath: Path = parentPath
        get() {
            val live = OpenVfsRegistry.livePath(field)
            field = live
            return live
        }

    var mutationListener: (() -> Unit)? = null

    private var writtenBackSignature: Pair<Long, FileTime>? = tempFile?.let { fileSignature(it.toPath()) }

    internal fun tempFileChangedSinceWriteBack(): Boolean =
        tempFile != null && fileSignature(tempFile.toPath()) != writtenBackSignature

    private var syncedContent: ByteArray? = tempFile?.let { contentDigest(it.toPath()) }

    private var offeredContent: ByteArray? = null

    internal fun markWrittenBack() {
        writtenBackSignature = tempFile?.let { fileSignature(it.toPath()) }
        syncedContent = tempFile?.let { contentDigest(it.toPath()) }
        offeredContent = null
    }

    internal fun markOfferedToParent() {
        offeredContent = tempFile?.let { contentDigest(it.toPath()) }
    }

    internal fun parentCopyDeleted(): Boolean =
        runCatching { Files.notExists(parentPath, LinkOption.NOFOLLOW_LINKS) }.getOrDefault(false)

    internal fun parentCopyChangedElsewhere(): Boolean {
        val synced = syncedContent ?: return false
        OpenVfsRegistry.materializeIfNeeded(parentPath)
        val current = contentDigest(parentPath) ?: return false
        return !current.contentEquals(synced) && offeredContent?.contentEquals(current) != true
    }

    internal fun takeParentCopy(): Boolean {
        val temp = tempFile?.toPath() ?: return false
        if (parentCopyDeleted()) return false
        if (tempFileChangedSinceWriteBack() || !parentCopyChangedElsewhere()) return false
        Files.copy(parentPath, temp, StandardCopyOption.REPLACE_EXISTING)
        markWrittenBack()
        vfs.flush()
        return true
    }

    fun cleanupTempFile() {
        tempFile?.parentFile?.let { TempRootLocks.discard(it.toPath()) }
    }
}

private fun fileSignature(path: Path): Pair<Long, FileTime>? = runCatching {
    Files.size(path) to Files.getLastModifiedTime(path)
}.getOrNull()

private fun contentDigest(path: Path): ByteArray? = runCatching {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    digest.digest()
}.getOrNull()

fun writeBackNestedStack(stack: List<VfsStackEntry>) {
    for (i in stack.indices.reversed()) {
        val entry = stack[i]
        if (entry.tempFile == null || i == 0 || !entry.tempFileChangedSinceWriteBack()) continue
        val parentEntry = stack[i - 1]
        if (entry.parentCopyDeleted()) {
            throw IOException(
                "\"${entry.parentPath.fileName}\" was deleted from \"${parentEntry.vfs.archivePath.fileName}\" " +
                    "after it was opened here; copy its files elsewhere to keep them",
            )
        }
        if (entry.parentCopyChangedElsewhere()) {
            throw IOException(
                "\"${entry.parentPath.fileName}\" was changed from another tab after it was opened here; " +
                    "leave it and open it again to continue",
            )
        }
        Files.copy(entry.tempFile.toPath(), entry.parentPath, StandardCopyOption.REPLACE_EXISTING)
        entry.markOfferedToParent()
        val relPath = vfsRelativePath(parentEntry.vfs.root, entry.parentPath)
        parentEntry.vfs.flush()
        entry.parentPath = if (relPath.isEmpty()) parentEntry.vfs.root else parentEntry.vfs.root.resolve(relPath)
        entry.markWrittenBack()
    }
}

class VfsEditEntry(
    var vfsFilePath: Path,
    val tempFilePath: Path,
    val vfsStack: MutableList<VfsStackEntry>,
    /**
     * Path of the edited file relative to the innermost VFS root, captured when the edit is
     * tracked (while [vfsFilePath] is still valid). The write-back resolves the destination fresh
     * from this against the *current* innermost root on every save, so it survives the temp dir
     * being recreated by a flush — whether this file's own earlier save, or another file edited
     * from the same archive (see [writeBackLocked]). Empty when there is no VFS stack.
     */
    val vfsFileRelPath: String = "",
    /**
     * Mutex owned by the originating [io.github.jhspetersson.turtlecommander.ui.FileTab] that
     * serializes all write-back work against the shared [vfsStack]. Must be held while flushing
     * or copying into any VFS in the stack; otherwise a concurrent refresh can close a parent
     * ZipFileSystem mid-`Files.copy` and raise `ClosedFileSystemException`.
     */
    val vfsWriteMutex: Mutex? = null,
    val onBeforeFlush: (() -> String)? = null,
    val onAfterFlush: ((String) -> Unit)? = null,
    val onWriteBackFailed: ((VfsEditEntry, Exception) -> Unit)? = null,
)

@Service(Service.Level.PROJECT)
class VfsEditService(
    private val cs: CoroutineScope,
) : Disposable {

    private val activeEdits = ConcurrentHashMap<String, VfsEditEntry>()

    internal var realPathOf: (Path) -> Path = { it.toRealPath() }

    private fun normalizeKey(path: String): String = path.replace('\\', '/')
    private fun normalizeKey(path: Path): String = normalizeKey(path.toString())

    private fun canonicalKey(path: Path): String =
        normalizeKey(runCatching { realPathOf(path) }.getOrElse { path.toAbsolutePath().normalize() })

    private fun canonicalKey(path: String): String =
        runCatching { Path.of(path) }.getOrNull()?.let { canonicalKey(it) } ?: normalizeKey(path)

    fun trackEdit(entry: VfsEditEntry) {
        activeEdits[canonicalKey(entry.tempFilePath)] = entry
    }

    /** Test-only: checks whether a tracking entry still exists for the given normalized key. */
    internal fun isTrackedForTest(normalizedKey: String): Boolean =
        activeEdits.containsKey(normalizedKey) || activeEdits.containsKey(canonicalKey(normalizedKey))

    fun onFileSaved(filePath: String) {
        if (activeEdits.isEmpty()) return
        val entry = activeEdits[canonicalKey(filePath)] ?: return
        cs.launch {
            writeBack(entry)
        }
    }

    private suspend fun writeBack(entry: VfsEditEntry) = withContext(Dispatchers.IO) {
        try {
            val mutex = entry.vfsWriteMutex
            if (mutex != null) {
                mutex.withLock { writeBackLocked(entry) }
            } else {
                writeBackLocked(entry)
            }
            // Keep the entry tracked on success: the same file can be saved again, and each save
            // must be written back. (Previously it was removed here, so only the *first* save ever
            // reached the archive — every later save silently no-op'd.) It is cleaned up in
            // [dispose].
        } catch (e: Exception) {
            thisLogger().warn("VFS edit write-back failed for ${entry.tempFilePath}: ${e.message}")
            entry.onWriteBackFailed?.invoke(entry, e)
        }
    }

    /**
     * Core write-back body. Must be called with [VfsEditEntry.vfsWriteMutex] held (if one is
     * set) so that no concurrent refresh closes a parent ZipFileSystem while this loop is
     * mid-`Files.copy` into one of its ZipPaths.
     */
    private fun writeBackLocked(entry: VfsEditEntry) {
        val stack = entry.vfsStack
        val innermostVfs = stack.lastOrNull()?.vfs

        // Resolve the destination against the CURRENT innermost root every time. Any absolute path
        // captured when the edit was opened may now dangle: the temp dir gets deleted and recreated
        // by a flush — this file's own previous save, or another file edited from the same archive
        // that was saved first. Re-resolving from the archive-relative path keeps every save landing
        // on the right entry instead of a NoSuchFile/ClosedFileSystem failure that loses the edit.
        val target = when {
            innermostVfs == null -> entry.vfsFilePath
            entry.vfsFileRelPath.isEmpty() -> innermostVfs.root
            else -> innermostVfs.root.resolve(entry.vfsFileRelPath)
        }
        Files.copy(entry.tempFilePath, fileBehindLink(target, innermostVfs), StandardCopyOption.REPLACE_EXISTING)
        entry.vfsFilePath = target

        // Capture the relative path of currentPath BEFORE any flush invalidates it
        val currentPathRel = entry.onBeforeFlush?.invoke() ?: ""

        // Flush the innermost VFS and reconstruct the file path for navigation/reuse.
        if (innermostVfs != null) {
            innermostVfs.flush()
            entry.vfsFilePath = if (entry.vfsFileRelPath.isEmpty()) innermostVfs.root else innermostVfs.root.resolve(entry.vfsFileRelPath)
        }

        // Write-back through the VFS stack (innermost to outermost)
        writeBackNestedStack(stack)

        stack.firstOrNull()?.let { SharedVfsRegistry.notifyMutated(it.vfs, it.mutationListener) }

        entry.onAfterFlush?.invoke(currentPathRel)
    }

    private fun fileBehindLink(target: Path, vfs: VirtualFileSystem?): Path {
        if (vfs == null || !Files.isSymbolicLink(target)) return target
        val root = runCatching { vfs.root.toRealPath() }.getOrNull()
        val real = runCatching { target.toRealPath() }.getOrNull()
        if (root == null || real == null || !real.startsWith(root) || !Files.isRegularFile(real)) {
            throw IOException("\"${target.fileName}\" is a link, and the file it points to is not in the archive")
        }
        return vfs.root.resolve(root.relativize(real))
    }

    override fun dispose() {
        cs.cancel()
        val snapshot = activeEdits.values.toList()
        activeEdits.clear()
        for (entry in snapshot) {
            try {
                entry.tempFilePath.toFile().delete()
                entry.tempFilePath.parent?.toFile()?.delete()
            } catch (e: Exception) {
                thisLogger().debug("Failed to clean up temp file: ${entry.tempFilePath}", e)
            }
        }
    }
}

class VfsEditFileListener(private val project: Project) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        val editService = project.service<VfsEditService>()
        val stateService = project.serviceIfCreated<FileManagerStateService>()
        for (event in events) {
            if (event !is VFileContentChangeEvent) continue
            editService.onFileSaved(event.file.path)
            if (stateService == null || !event.file.isInLocalFileSystem) continue
            val path = runCatching { Path.of(event.file.path) }.getOrNull() ?: continue
            stateService.onLocalFileContentChanged(path)
        }
    }
}
