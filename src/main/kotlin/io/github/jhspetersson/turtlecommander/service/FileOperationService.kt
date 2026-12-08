package io.github.jhspetersson.turtlecommander.service

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.util.SystemInfo
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.operation.SyncCopy
import io.github.jhspetersson.turtlecommander.operation.SyncFile
import io.github.jhspetersson.turtlecommander.settings.ColorRuleManager
import io.github.jhspetersson.turtlecommander.settings.RuleMatcher
import io.github.jhspetersson.turtlecommander.settings.TextProperty
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.util.*
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.parentEntry
import kotlinx.coroutines.*
import java.awt.Desktop
import java.io.File
import java.io.IOException
import java.nio.file.*
import java.nio.file.Files.walkFileTree
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.time.Duration.Companion.milliseconds

@Service(Service.Level.PROJECT)
class FileOperationService(
    private val cs: CoroutineScope,
) {
    private val isWindows = SystemInfo.isWindows
    private val isMac = SystemInfo.isMac

    /** Test-only clock override. Defaults to wall clock. */
    internal var clock: () -> Long = System::currentTimeMillis

    internal var directoryStamp: (Path) -> FileTime = { Files.getLastModifiedTime(it) }

    /**
     * Test-only hook for the "Delete to Recycle Bin" flow. Defaults to the real AWT Desktop
     * `moveToTrash`. Tests replace this with an in-memory fake so they don't depend on the
     * presence of a real trash on the CI runner and don't actually litter the system trash.
     */
    internal var moveToTrash: (Path) -> Boolean = { path ->
        try {
            Desktop.getDesktop().moveToTrash(path.toFile())
        } catch (_: UnsupportedOperationException) {
            false
        }
    }

    /**
     * Test-only hook for the platform capability check. Mirrors [moveToTrash] so tests can
     * exercise the recycle-bin code path regardless of whether the runner has a graphical
     * desktop available.
     */
    internal var isMoveToTrashSupported: () -> Boolean = {
        try {
            Desktop.isDesktopSupported() &&
                Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Whether this platform can move files to the OS trash. The delete UI checks this before
     * offering the recycle-bin dialog so the user is never shown a reversible operation that
     * would actually run as a permanent delete.
     */
    fun isRecycleBinAvailable(): Boolean = isMoveToTrashSupported()

    private data class CachedListing(
        val dirs: List<FileEntry>,
        val files: List<FileEntry>,
        val timestamp: Long,
        // Directory mtime captured when the listing was built. Used to auto-invalidate the
        // cache on external modifications (other process, shell, IDE). Nullable because
        // some filesystems or paths (e.g. unreadable system dirs) may refuse the stat.
        val dirMtime: FileTime?,
    ) {
        val sortedTogether: List<FileEntry> by lazy { (dirs + files).sortedBy { it.name.lowercase() } }
    }

    private val listingCache = object : LinkedHashMap<Path, CachedListing>(CACHE_MAX_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Path, CachedListing>): Boolean =
            size > CACHE_MAX_SIZE
    }

    private var listingEpoch = 0L

    private class NestedListingStamp(val directories: Map<Path, FileTime?>, val timestamp: Long)

    private val nestedListingStamps = object : LinkedHashMap<Path, NestedListingStamp>(CACHE_MAX_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Path, NestedListingStamp>): Boolean =
            size > CACHE_MAX_SIZE
    }

    fun isNestedListingFresh(directory: Path): Boolean {
        val stamp = synchronized(listingCache) { nestedListingStamps[directory] } ?: return false
        if (clock() - stamp.timestamp > CACHE_TTL_MS) return false
        return stamp.directories.all { (path, recorded) ->
            recorded != null && runCatching { directoryStamp(path) }.getOrNull() == recorded
        }
    }

    fun launch(block: suspend CoroutineScope.() -> Unit): Job = cs.launch(block = block)

    suspend fun listFiles(directory: Path, forceRefresh: Boolean = false): List<FileEntry> = withContext(Dispatchers.IO) {
        val result = mutableListOf<FileEntry>()

        val parent = directory.parent
        if (parent != null) {
            result.add(parentEntry(parent))
        }

        val cached = if (!forceRefresh) getCachedListing(directory) else null
        if (cached != null) {
            appendSortedEntries(result, cached)
            return@withContext result
        }

        val epoch = synchronized(listingCache) { listingEpoch }
        val dirs = mutableListOf<FileEntry>()
        val files = mutableListOf<FileEntry>()

        val needs = entryReadNeeds()

        var effectiveDirectory = directory
        val directoryStream = try {
            Files.newDirectoryStream(directory)
        } catch (e: AccessDeniedException) {
            effectiveDirectory = resolveReparsePoint(directory)
            if (effectiveDirectory == directory) throw e
            Files.newDirectoryStream(effectiveDirectory)
        }

        val mtime: FileTime?
        directoryStream.use { stream ->
            mtime = try { directoryStamp(effectiveDirectory) } catch (_: Exception) { null }
            for (entry in stream) {
                val fileEntry = buildFileEntry(entry, needs) ?: continue
                if (fileEntry.isDirectory) dirs.add(fileEntry) else files.add(fileEntry)
            }
        }

        val listing = CachedListing(dirs.sortedBy { it.name.lowercase() }, files.sortedBy { it.name.lowercase() }, clock(), mtime)
        putCachedListing(directory, listing, epoch)
        appendSortedEntries(result, listing)

        result
    }

    suspend fun listAllNestedFiles(directory: Path): List<FileEntry> = withContext(Dispatchers.IO) {
        val result = mutableListOf<FileEntry>()
        directory.parent?.let { result.add(parentEntry(it)) }

        val needs = entryReadNeeds()
        val files = mutableListOf<FileEntry>()
        val start = resolveWalkRoot(directory)
        val epoch = synchronized(listingCache) { listingEpoch }
        val walked = HashMap<Path, FileTime?>()
        try {
            walkFileTree(start, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val result = if (dir == start) FileVisitResult.CONTINUE else descendUnlessCycle(dir, attrs)
                    if (result == FileVisitResult.CONTINUE) walked[dir] = runCatching { directoryStamp(dir) }.getOrNull()
                    return result
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    // buildFileEntry follows symlinks to classify them, so a link to a directory
                    // resolves as a directory and is excluded — only true files are kept.
                    buildFileEntry(file, needs)?.takeIf { !it.isDirectory }?.let { files.add(it) }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                    FileVisitResult.CONTINUE
            })
            synchronized(listingCache) {
                if (epoch == listingEpoch) nestedListingStamps[directory] = NestedListingStamp(walked, clock())
            }
        } catch (e: IOException) {
            thisLogger().debug("Cannot walk directory $directory: ${e.message}")
        }
        files.sortBy { it.name.lowercase() }
        result.addAll(files)
        result
    }

    private data class EntryReadNeeds(
        val owner: Boolean,
        val group: Boolean,
        val permissions: Boolean,
        val inode: Boolean,
        val links: Boolean,
    ) {
        val anyUnixAttribute: Boolean get() = owner || group || permissions || inode || links
    }

    suspend fun readFileEntry(path: Path): FileEntry? = withContext(Dispatchers.IO) {
        buildFileEntry(path, entryReadNeeds())
    }

    /**
     * Resolve which expensive per-entry lookups are actually displayed. On Windows the User
     * column is hidden by default, so `Files.getOwner(...)` (a slow Win32 security descriptor +
     * SID-to-name lookup) shouldn't run for every file in a large directory. Owner / group /
     * permissions are also read when an active color rule matches on them, otherwise such a rule
     * could never fire while its column is hidden. (Created / modified timestamps come from the
     * same attribute read as size, so they need no opt-in.)
     */
    private fun entryReadNeeds(): EntryReadNeeds {
        val settings = TurtleCommanderSettings.getInstance()
        val visibleColumnIds = settings
            .getEffectiveColumns()
            .filter { it.visible }
            .map { it.id }
            .toSet()
        val state = settings.state
        val activeRules = if (state.enableFileNameHighlighting) {
            ColorRuleManager.getActiveRulesForEvaluation(state)
        } else {
            emptyList()
        }
        fun rulesMatchOn(prop: TextProperty): Boolean =
            activeRules.any { rule -> rule.matchers.any { it is RuleMatcher.Text && it.field == prop } }
        return EntryReadNeeds(
            owner = "User" in visibleColumnIds || rulesMatchOn(TextProperty.OWNER),
            group = !isWindows && ("Group" in visibleColumnIds || rulesMatchOn(TextProperty.GROUP)),
            permissions = "Permissions" in visibleColumnIds || rulesMatchOn(TextProperty.PERMISSIONS),
            // Inode and Links are Unix-only and hidden by default; read them only when shown.
            inode = "Inode" in visibleColumnIds,
            links = "Links" in visibleColumnIds,
        )
    }

    /**
     * Reads attributes for a single directory [entry] and builds its [FileEntry], or returns null
     * (with a debug log) when the read fails — usually a file disappearing mid-iteration, which
     * shouldn't abort the whole listing.
     */
    private fun buildFileEntry(entry: Path, needs: EntryReadNeeds): FileEntry? {
        return try {
            // Read with NOFOLLOW first: it's a single stat that tells us whether the entry is a
            // symlink, and for the common non-link case it already *is* the real attributes (so no
            // second syscall). On Windows, read DosFileAttributes directly (extends
            // BasicFileAttributes) so permission flags come from the same syscall as size/time.
            val linkAttrs = if (isWindows && needs.permissions) {
                Files.readAttributes(entry, DosFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } else {
                Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }
            val isLink = linkAttrs.isSymbolicLink
            // For a symlink, follow it to describe the target (type/size/dates). A failure here
            // means a dangling link — keep the entry (using the link's own attrs) and flag it
            // broken instead of silently dropping it from the listing.
            var attrs: BasicFileAttributes = linkAttrs
            var broken = false
            var linkTarget: String? = null
            if (isLink) {
                linkTarget = try { Files.readSymbolicLink(entry).toString() } catch (_: Exception) { null }
                attrs = try {
                    if (isWindows && needs.permissions) {
                        Files.readAttributes(entry, DosFileAttributes::class.java)
                    } else {
                        Files.readAttributes(entry, BasicFileAttributes::class.java)
                    }
                } catch (_: IOException) {
                    broken = true
                    linkAttrs
                }
            }
            val namedPipe = !isWindows && !isLink && attrs.isOther && isNamedPipe(entry)
            val unix = if (!isWindows && needs.anyUnixAttribute) readUnixEntryAttributes(entry) else null
            val owner = if (needs.owner) unix?.owner ?: readOwner(entry) else ""
            val group = if (needs.group) unix?.group ?: readGroup(entry) else ""
            val inode = if (needs.inode) unix?.inode ?: readInode(entry) else null
            val nlink = if (needs.links) unix?.nlink ?: readNlink(entry) else null
            val permissions = when {
                !needs.permissions -> ""
                isWindows && attrs is DosFileAttributes -> dosAttrsToString(attrs)
                else -> unix?.permissions ?: readPermissions(entry)
            }
            FileEntry(
                name = entry.name,
                path = entry,
                isDirectory = attrs.isDirectory,
                size = attrs.size(),
                creationTime = attrs.creationTime(),
                lastModified = attrs.lastModifiedTime(),
                owner = owner,
                group = group,
                permissions = permissions,
                inode = inode,
                nlink = nlink,
                isSymbolicLink = isLink,
                isBrokenSymlink = broken,
                linkTarget = linkTarget,
                isNamedPipe = namedPipe,
            )
        } catch (e: IOException) {
            thisLogger().debug("Cannot read attributes for $entry: ${e.message}")
            null
        }
    }

    private fun appendSortedEntries(result: MutableList<FileEntry>, listing: CachedListing) {
        if (TurtleCommanderSettings.getInstance().state.sortWithDirectories) {
            result.addAll(listing.sortedTogether)
        } else {
            result.addAll(listing.dirs)
            result.addAll(listing.files)
        }
    }

    private fun getCachedListing(directory: Path): CachedListing? {
        val entry = synchronized(listingCache) {
            val e = listingCache[directory] ?: return null
            if (clock() - e.timestamp > CACHE_TTL_MS) {
                listingCache.remove(directory)
                return null
            }
            e
        }
        // mtime check is done outside the lock to avoid blocking other cache users on a
        // filesystem stat. A racing `put` can't corrupt the result — worst case we evict a
        // freshly-repopulated entry, which is a self-healing no-op on the next listFiles.
        if (entry.dirMtime != null) {
            val current = try { Files.getLastModifiedTime(directory) } catch (_: Exception) { null }
            if (current == null || current != entry.dirMtime) {
                synchronized(listingCache) { listingCache.remove(directory) }
                return null
            }
        }
        return entry
    }

    private fun putCachedListing(
        directory: Path,
        listing: CachedListing,
        epoch: Long,
    ) {
        synchronized(listingCache) {
            if (epoch != listingEpoch) return
            listingCache[directory] = listing
        }
    }

    fun invalidateListingCache(directory: Path) {
        synchronized(listingCache) {
            listingCache.remove(directory)
            nestedListingStamps.keys.removeIf { directory.startsWith(it) }
            listingEpoch++
        }
    }

    internal fun invalidateListingCacheUnder(root: Path) {
        val prefix = root.toAbsolutePath().normalize()
        synchronized(listingCache) {
            listingCache.keys.removeIf { runCatching { it.toAbsolutePath().normalize().startsWith(prefix) }.getOrDefault(false) }
            nestedListingStamps.keys.removeIf {
                runCatching {
                    val nestedRoot = it.toAbsolutePath().normalize()
                    nestedRoot.startsWith(prefix) || prefix.startsWith(nestedRoot)
                }.getOrDefault(false)
            }
            listingEpoch++
        }
    }

    fun clearListingCache() {
        synchronized(listingCache) {
            listingCache.clear()
            nestedListingStamps.clear()
            listingEpoch++
        }
    }

    internal fun listingCacheSize(): Int = synchronized(listingCache) { listingCache.size }

    internal fun isListingCached(directory: Path): Boolean = synchronized(listingCache) {
        val entry = listingCache[directory] ?: return@synchronized false
        clock() - entry.timestamp <= CACHE_TTL_MS
    }

    /**
     * Like [isListingCached] but also verifies the directory's mtime still matches. Returns
     * false if the cache would be re-read on the next [listFiles] call — used by the UI to
     * skip a costly re-render on tab activation when nothing has changed.
     */
    fun isListingCacheFresh(directory: Path): Boolean {
        val entry = synchronized(listingCache) {
            val e = listingCache[directory] ?: return false
            if (clock() - e.timestamp > CACHE_TTL_MS) return false
            e
        }
        if (entry.dirMtime == null) return true
        val current = try { directoryStamp(directory) } catch (_: Exception) { return false }
        return current == entry.dirMtime
    }

    companion object {
        internal const val CACHE_MAX_SIZE = 20
        internal const val CACHE_TTL_MS = 2L * 60 * 1000 // 2 minutes; mtime invalidation handles most staleness
        internal const val ROOTS_POLL_INTERVAL_MS = 5_000L // matches the historical per-tab Swing timer
    }

    /**
     * On Windows some system junctions like `C:\Documents and Settings` have an ACL that denies
     * listing, but they are reparse points pointing at an accessible target (`C:\Users`). Follow
     * the reparse point to the real target in that case so the user can still enter them.
     */
    private fun resolveReparsePoint(directory: Path): Path {
        if (!isWindows) return directory
        return try {
            val real = directory.toRealPath()
            if (real != directory) real else directory
        } catch (_: Exception) {
            directory
        }
    }

    suspend fun copyFilesWithProgress(
        sources: List<Path>,
        destination: Path,
        initialPolicy: OverwritePolicy,
        onProgress: suspend (copiedCount: Int, currentFile: String) -> Unit,
        onOverwriteConfirm: suspend (path: Path) -> OverwriteResponse,
        onError: suspend (path: Path, error: Exception) -> Unit,
        isCancelled: () -> Boolean,
    ): Unit = withContext(Dispatchers.IO) {
        var copiedCount = 0
        val holder = PolicyHolder(initialPolicy)

        OpenVfsRegistry.materializeTreesIfNeeded(sources, isCancelled)

        loop@ for (source in sources) {
            if (isCancelled()) break
            val target = destination.resolve(source.name)
            if (targetIsInsideSource(source, target, sourceLinkStaysALink = true)) {
                onError(source, IOException("Cannot copy \"${source.name}\" into itself"))
                continue@loop
            }
            try {
                val sourceIsLink = Files.isSymbolicLink(source)
                if (source.isDirectory() && !sourceIsLink) {
                    val (newCount, cancelled) = copyDirectoryWithProgress(
                        source, target, copiedCount, holder,
                        onProgress, onOverwriteConfirm, onError, isCancelled,
                    )
                    copiedCount = newCount
                    if (cancelled) break@loop
                } else {
                    when (val action = copyFileWithOverwrite(source, target, holder, onOverwriteConfirm, nofollow = sourceIsLink)) {
                        TargetAction.OVERWRITE, TargetAction.SKIP -> {
                            if (action == TargetAction.OVERWRITE) {
                                copiedCount++
                                onProgress(copiedCount, source.name)
                            }
                        }
                        TargetAction.CANCEL -> break@loop
                    }
                }
            } catch (e: Exception) {
                thisLogger().warn("Failed to copy $source to $destination: ${e.message}")
                onError(source, e)
            }
        }
        invalidateListingCacheUnder(destination)
    }

    internal suspend fun copyComparedFilesWithProgress(
        copies: List<SyncCopy>,
        roots: List<Path>,
        onProgress: suspend (copiedCount: Int, currentFile: String) -> Unit,
        onError: suspend (path: Path, error: Exception) -> Unit,
        isCancelled: () -> Boolean,
    ): Unit = withContext(Dispatchers.IO) {
        var copiedCount = 0
        for (copy in copies) {
            if (isCancelled()) break
            val source = copy.source.path
            try {
                refuseChangedSinceCompared(copy.source)
                if (copy.replaced != null) {
                    refuseChangedSinceCompared(copy.replaced)
                } else if (Files.exists(copy.target, LinkOption.NOFOLLOW_LINKS)) {
                    throw IOException("\"${copy.target.name}\" appeared in the other folder since the folders were compared")
                }
                OpenVfsRegistry.materializeIfNeeded(source)
                copy.target.parent?.let { Files.createDirectories(it) }
                copyPreservingAttributes(source, copy.target, replaceExisting = copy.replaced != null)
                copiedCount++
                onProgress(copiedCount, source.name)
            } catch (e: Exception) {
                thisLogger().warn("Failed to copy $source to ${copy.target}: ${e.message}")
                onError(source, e)
            }
        }
        roots.forEach { invalidateListingCacheUnder(it) }
    }

    private fun refuseChangedSinceCompared(file: SyncFile) {
        val now = Files.readAttributes(file.path, BasicFileAttributes::class.java)
        if (now.size() != file.size || now.lastModifiedTime().toMillis() != file.modified.toMillis()) {
            throw IOException("\"${file.path.name}\" changed since the folders were compared")
        }
    }

    /**
     * Copy a single file honouring [holder]'s policy. Returns [TargetAction.OVERWRITE]
     * when the file was actually written (so the caller can tick progress), [SKIP] when
     * the policy chose to skip it, or [CANCEL] when the user aborted via the dialog.
     */
    private suspend fun copyFileWithOverwrite(
        source: Path,
        target: Path,
        holder: PolicyHolder,
        onOverwriteConfirm: suspend (Path) -> OverwriteResponse,
        nofollow: Boolean = false,
    ): TargetAction {
        // Stream bytes onto the stub if [source] lives in a lazy VFS (currently only .iso).
        // No-op for ordinary files and for VFSs that extract eagerly.
        OpenVfsRegistry.materializeIfNeeded(source)
        // For a symlink, copy the link node itself rather than following it to its target —
        // avoids duplicating the target's content (and cyclic-link loops).
        holder.batch.refuseTakenTarget(source, target)
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            copyPreservingAttributes(source, target, replaceExisting = false, nofollow = nofollow)
            holder.batch.wrote(target)
            return TargetAction.OVERWRITE
        }
        return when (val action = resolveOverwriteAction(source, target, holder, onOverwriteConfirm)) {
            TargetAction.OVERWRITE -> {
                copyPreservingAttributes(source, target, replaceExisting = true, nofollow = nofollow)
                holder.batch.wrote(target)
                action
            }
            TargetAction.SKIP, TargetAction.CANCEL -> action
        }
    }

    private suspend fun copyDirectoryWithProgress(
        source: Path,
        target: Path,
        startCount: Int,
        holder: PolicyHolder,
        onProgress: suspend (Int, String) -> Unit,
        onOverwriteConfirm: suspend (Path) -> OverwriteResponse,
        onError: suspend (Path, Exception) -> Unit,
        isCancelled: () -> Boolean,
        ancestors: List<Path> = emptyList(),
    ): Pair<Int, Boolean> {
        var copiedCount = startCount
        val lineage = ancestors + listOf(source)

        try {
            // Tick progress only when the directory is actually created — when merging
            // into an existing tree the pre-existing directory isn't "copied" work, same
            // as a skipped file. (A target that exists as a regular file makes
            // createDirectories throw, landing in the error path below.)
            val alreadyExists = Files.isDirectory(target)
            Files.createDirectories(target)
            if (!alreadyExists) {
                copiedCount++
                onProgress(copiedCount, source.name)
            }
        } catch (e: Exception) {
            thisLogger().warn("Failed to create directory $target: ${e.message}")
            onError(source, e)
            return copiedCount to false
        }

        try {
            Files.newDirectoryStream(source).use { stream ->
                for (entry in stream) {
                    if (isCancelled()) break
                    val entryTarget = target.resolve(entry.name)
                    val entryIsLink = Files.isSymbolicLink(entry)
                    if (entry.isDirectory() && !entryIsLink) {
                        if (linksBackInto(entry, lineage)) {
                            onError(entry, IOException("Cannot copy \"${entry.name}\": it links back into a directory being copied"))
                            continue
                        }
                        val (sub, cancelled) = copyDirectoryWithProgress(
                            entry, entryTarget, copiedCount, holder,
                            onProgress, onOverwriteConfirm, onError, isCancelled, lineage,
                        )
                        copiedCount = sub
                        if (cancelled) return copiedCount to true
                    } else {
                        try {
                            when (copyFileWithOverwrite(entry, entryTarget, holder, onOverwriteConfirm, nofollow = entryIsLink)) {
                                TargetAction.OVERWRITE -> {
                                    copiedCount++
                                    onProgress(copiedCount, entry.name)
                                }
                                TargetAction.SKIP -> { /* nothing */ }
                                TargetAction.CANCEL -> return copiedCount to true
                            }
                        } catch (e: Exception) {
                            thisLogger().warn("Failed to copy $entry: ${e.message}")
                            onError(entry, e)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            thisLogger().warn("Failed to list directory $source: ${e.message}")
            onError(source, e)
        }
        return copiedCount to false
    }

    suspend fun moveFilesWithProgress(
        sources: List<Path>,
        destination: Path,
        initialPolicy: OverwritePolicy,
        onProgress: suspend (movedCount: Int, currentFile: String) -> Unit,
        onOverwriteConfirm: suspend (path: Path) -> OverwriteResponse,
        onError: suspend (path: Path, error: Exception) -> Unit,
        isCancelled: () -> Boolean,
        keptSources: KeptSources? = null,
    ): Unit = withContext(Dispatchers.IO) {
        var movedCount = 0
        val holder = PolicyHolder(initialPolicy)

        OpenVfsRegistry.materializeTreesIfNeeded(sources, isCancelled)

        loop@ for (source in sources) {
            if (isCancelled()) break
            val target = destination.resolve(source.name)
            if (targetIsInsideSource(source, target, sourceLinkStaysALink = true)) {
                onError(source, IOException("Cannot move \"${source.name}\" into itself"))
                continue@loop
            }
            val kept = keptSources?.takeIf { it.keeps(source) }
            try {
                // A symlink to a directory must be moved as the link node itself —
                // isDirectory() follows the link, and recursing through it would move the
                // *target's* contents and leave the linked directory drained.
                if (isTraversableDirectory(source)) {
                    // A fresh same-volume target is one rename; otherwise the tree is
                    // merged entry by entry so each file ticks the progress bar and
                    // honours the overwrite policy.
                    val (newCount, cancelled) = moveDirectoryWithProgress(
                        source, target, movedCount, holder,
                        onProgress, onOverwriteConfirm, onError, isCancelled, kept,
                    )
                    movedCount = newCount
                    if (cancelled) break@loop
                } else {
                    when (val action = moveFileWithOverwrite(source, target, holder, onOverwriteConfirm, kept)) {
                        TargetAction.OVERWRITE -> {
                            movedCount++
                            onProgress(movedCount, source.name)
                        }
                        TargetAction.SKIP -> { /* nothing */ }
                        TargetAction.CANCEL -> break@loop
                    }
                }
            } catch (e: Exception) {
                thisLogger().warn("Failed to move $source to $destination: ${e.message}")
                onError(source, e)
            }
        }
        invalidateListingCacheUnder(destination)
        sources.mapNotNull { it.parent }.toSet().forEach { invalidateListingCache(it) }
    }

    /**
     * Move a single file honouring [holder]'s policy. Returns [TargetAction.OVERWRITE]
     * when the file was actually moved, [SKIP] when the policy chose to skip it, or
     * [CANCEL] when the user aborted.
     */
    private suspend fun moveFileWithOverwrite(
        source: Path,
        target: Path,
        holder: PolicyHolder,
        onOverwriteConfirm: suspend (Path) -> OverwriteResponse,
        kept: KeptSources? = null,
    ): TargetAction {
        holder.batch.refuseTakenTarget(source, target)
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (kept != null) copyKeepingSource(source, target, replaceExisting = false, kept) else crossFileSystemMove(source, target)
            holder.batch.wrote(target)
            return TargetAction.OVERWRITE
        }
        return when (val action = resolveOverwriteAction(source, target, holder, onOverwriteConfirm)) {
            TargetAction.OVERWRITE -> {
                if (kept != null) {
                    copyKeepingSource(source, target, replaceExisting = true, kept)
                } else {
                    crossFileSystemMove(source, target, StandardCopyOption.REPLACE_EXISTING)
                }
                holder.batch.wrote(target)
                action
            }
            TargetAction.SKIP, TargetAction.CANCEL -> action
        }
    }

    private fun copyKeepingSource(source: Path, target: Path, replaceExisting: Boolean, kept: KeptSources) {
        val attrs = Files.readAttributes(source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (attrs.isDirectory && attrs.isOther) {
            throw IOException("\"${source.name}\" is a junction and cannot be moved into an archive; copy it instead")
        }
        if (attrs.isSymbolicLink && source.fileSystem.provider() != target.fileSystem.provider()) {
            throw IOException("\"${source.name}\" is a symbolic link, and links cannot be stored there")
        }
        OpenVfsRegistry.materializeIfNeeded(source)
        val backup = if (replaceExisting) kept.backUp(target) else null
        try {
            copyPreservingAttributes(source, target, replaceExisting, nofollow = attrs.isSymbolicLink)
        } catch (e: Exception) {
            kept.discard(backup)
            throw e
        }
        kept.copied(source, target, replaceExisting, backup, attrs)
    }

    private data class MoveDirResult(val movedCount: Int, val cancelled: Boolean, val leftBehind: Boolean)

    private suspend fun moveDirectoryWithProgress(
        source: Path,
        target: Path,
        startCount: Int,
        holder: PolicyHolder,
        onProgress: suspend (Int, String) -> Unit,
        onOverwriteConfirm: suspend (Path) -> OverwriteResponse,
        onError: suspend (Path, Exception) -> Unit,
        isCancelled: () -> Boolean,
        kept: KeptSources? = null,
    ): MoveDirResult {
        var movedCount = startCount
        var leftBehind = false

        if (kept == null && renameDirectoryInPlace(source, target)) {
            holder.batch.wroteTree(target)
            movedCount++
            onProgress(movedCount, source.name)
            return MoveDirResult(movedCount, cancelled = false, leftBehind = false)
        }

        try {
            // Same as the copy path: only an actually-created directory counts as work.
            val alreadyExists = Files.isDirectory(target)
            Files.createDirectories(target)
            if (!alreadyExists) {
                kept?.created(target)
                movedCount++
                onProgress(movedCount, source.name)
            }
        } catch (e: Exception) {
            thisLogger().warn("Failed to create directory $target: ${e.message}")
            onError(source, e)
            return MoveDirResult(movedCount, cancelled = false, leftBehind = true)
        }

        try {
            Files.newDirectoryStream(source).use { stream ->
                for (entry in stream) {
                    if (isCancelled()) return MoveDirResult(movedCount, cancelled = true, leftBehind = true)
                    val entryTarget = target.resolve(entry.name)
                    // Same symlink guard as the top-level loop: recurse only into real
                    // directories, move link nodes as files.
                    if (isTraversableDirectory(entry)) {
                        val sub = moveDirectoryWithProgress(
                            entry, entryTarget, movedCount, holder,
                            onProgress, onOverwriteConfirm, onError, isCancelled, kept,
                        )
                        movedCount = sub.movedCount
                        if (sub.leftBehind) leftBehind = true
                        if (sub.cancelled) return MoveDirResult(movedCount, cancelled = true, leftBehind = true)
                    } else {
                        try {
                            when (moveFileWithOverwrite(entry, entryTarget, holder, onOverwriteConfirm, kept)) {
                                TargetAction.OVERWRITE -> {
                                    movedCount++
                                    onProgress(movedCount, entry.name)
                                }
                                TargetAction.SKIP -> leftBehind = true
                                TargetAction.CANCEL -> return MoveDirResult(movedCount, cancelled = true, leftBehind = true)
                            }
                        } catch (e: Exception) {
                            thisLogger().warn("Failed to move $entry: ${e.message}")
                            onError(entry, e)
                            leftBehind = true
                        }
                    }
                }
            }
        } catch (e: Exception) {
            thisLogger().warn("Failed to list directory $source: ${e.message}")
            onError(source, e)
            return MoveDirResult(movedCount, cancelled = false, leftBehind = true)
        }

        if (kept != null) {
            kept.emptied(source, target)
            return MoveDirResult(movedCount, cancelled = false, leftBehind = leftBehind)
        }

        try {
            deleteIfExistsClearingReadOnly(source)
        } catch (e: Exception) {
            if (e !is DirectoryNotEmptyException || !leftBehind) {
                thisLogger().warn("Failed to remove source directory $source: ${e.message}")
                onError(source, e)
            }
            leftBehind = true
        }
        return MoveDirResult(movedCount, cancelled = false, leftBehind = leftBehind)
    }

    suspend fun deleteFilesWithProgress(
        paths: List<Path>,
        onProgress: suspend (deletedCount: Int, currentFile: String) -> Unit,
        onError: suspend (path: Path, error: Exception) -> Unit,
        isCancelled: () -> Boolean,
        useRecycleBin: Boolean = false,
    ): Unit = withContext(Dispatchers.IO) {
        var deletedCount = 0

        // Recycle-bin mode: move each top-level path to the OS trash in one call. Directories
        // move atomically (the OS handles recursion), so we don't walk the tree ourselves.
        // Progress is reported once per top-level path since moveToTrash is a single op.
        if (useRecycleBin) {
            // The UI checks availability before showing the recycle-bin dialog; if support
            // vanished since (or a caller skipped that check), refuse rather than silently
            // downgrading the reversible operation the user confirmed into a permanent delete.
            if (!isMoveToTrashSupported()) {
                for (path in paths) {
                    onError(path, IOException("Recycle Bin is not available on this system"))
                }
                return@withContext
            }
            for (path in paths) {
                if (isCancelled()) break
                try {
                    val moved = moveToTrash(path)
                    if (moved) {
                        deletedCount++
                        onProgress(deletedCount, path.name)
                    } else {
                        onError(path, IOException("Failed to move to Recycle Bin: $path"))
                    }
                } catch (e: Exception) {
                    thisLogger().warn("Failed to move to trash $path: ${e.message}")
                    onError(path, e)
                }
            }
            paths.mapNotNull { it.parent }.toSet().forEach { invalidateListingCache(it) }
            return@withContext
        }

        for (path in paths) {
            if (isCancelled()) break
            try {
                if (isTraversableDirectory(path)) {
                    // Collect the file tree first to avoid runBlocking inside walkFileTree callbacks
                    val entries = mutableListOf<Path>()
                    val walkErrors = mutableListOf<Pair<Path, IOException>>()
                    walkFileTree(path, object : SimpleFileVisitor<Path>() {
                        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (attrs.isOther) {
                                entries.add(dir)
                                return FileVisitResult.SKIP_SUBTREE
                            }
                            return FileVisitResult.CONTINUE
                        }
                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            entries.add(file)
                            return FileVisitResult.CONTINUE
                        }
                        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                            walkErrors.add(file to exc)
                            return FileVisitResult.CONTINUE
                        }
                        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                            if (exc != null) {
                                walkErrors.add(dir to exc)
                            }
                            entries.add(dir)
                            return FileVisitResult.CONTINUE
                        }
                    })
                    for ((errorPath, errorExc) in walkErrors) {
                        onError(errorPath, errorExc)
                    }
                    for (entry in entries) {
                        if (isCancelled()) break
                        try {
                            deleteClearingReadOnly(entry)
                            deletedCount++
                            onProgress(deletedCount, entry.name)
                        } catch (e: Exception) {
                            thisLogger().warn("Failed to delete $entry: ${e.message}")
                            onError(entry, e)
                        }
                    }
                } else {
                    try {
                        deleteIfExistsClearingReadOnly(path)
                        deletedCount++
                        onProgress(deletedCount, path.name)
                    } catch (e: Exception) {
                        thisLogger().warn("Failed to delete $path: ${e.message}")
                        onError(path, e)
                    }
                }
            } catch (e: Exception) {
                thisLogger().warn("Failed to process $path: ${e.message}")
                onError(path, e)
            }
        }
        paths.mapNotNull { it.parent }.toSet().forEach { invalidateListingCache(it) }
    }

    suspend fun renameFile(source: Path, newName: String): Path = withContext(Dispatchers.IO) {
        val parent = source.parent ?: throw IllegalArgumentException("Cannot rename a root path")
        val target = parent.resolve(newName)
        val moved = renameInPlace(source, target)
        invalidateListingCache(parent)
        moved
    }

    suspend fun createDirectory(parent: Path, name: String): Path = withContext(Dispatchers.IO) {
        val created = Files.createDirectory(parent.resolve(name))
        invalidateListingCache(parent)
        created
    }

    /**
     * Creates a symbolic link at [link] pointing at [target] (which may be absolute or relative,
     * and need not exist — a link to a missing target is valid and renders as broken). The link's
     * parent directory is created if needed. Throws on failure; notably on Windows
     * [Files.createSymbolicLink] requires Developer Mode or elevation.
     */
    suspend fun createSymbolicLink(link: Path, target: Path): Path = withContext(Dispatchers.IO) {
        link.parent?.let { Files.createDirectories(it) }
        val created = Files.createSymbolicLink(link, target)
        invalidateListingCache(link.parent ?: link)
        created
    }

    /**
     * Creates a hard link at [link] referencing the existing file [target] (a second directory
     * entry for the same data — both names are equal peers). Unlike a symbolic link, [target] must
     * exist, must be a regular file (most filesystems forbid hard-linking directories), and must
     * live on the same filesystem as [link]. The link's parent directory is created if needed.
     * Throws on failure.
     */
    suspend fun createHardLink(link: Path, target: Path): Path = withContext(Dispatchers.IO) {
        link.parent?.let { Files.createDirectories(it) }
        val created = Files.createLink(link, target)
        invalidateListingCache(link.parent ?: link)
        created
    }

    // --- Shared drive-roots polling ---------------------------------------------------
    // Each FileTab used to run its own 5-second javax.swing.Timer around getRoots(), and
    // also called it synchronously on the EDT at construction — File.listRoots() can block
    // for seconds on Windows (disconnected network drives, empty card readers). One shared
    // poller serves every subscribed tab: it scans on Dispatchers.IO, warms the drive label
    // cache there too, and notifies listeners on the EDT only when the list actually changes.

    private val rootsListeners = CopyOnWriteArrayList<(List<String>) -> Unit>()
    @Volatile
    private var cachedRoots: List<String>? = null
    private var rootsPollJob: Job? = null
    internal var rootsSourceForTesting: (() -> List<String>)? = null
    internal var rootsPollIntervalMsForTesting: Long? = null

    /** Most recent root list produced by the shared poller; null before the first scan. */
    fun currentRoots(): List<String>? = cachedRoots

    /**
     * Subscribe to drive-root updates. The listener is invoked with the cached list
     * immediately (on the caller's thread) when one exists, then on the EDT whenever the
     * list changes. The first subscriber starts the shared poller; the returned handle
     * unsubscribes, and the poller stops when the last subscriber leaves.
     */
    fun subscribeToRoots(listener: (List<String>) -> Unit): () -> Unit {
        synchronized(rootsListeners) {
            rootsListeners.add(listener)
            if (rootsPollJob == null) {
                rootsPollJob = cs.launch { pollRoots() }
            }
        }
        cachedRoots?.let(listener)
        return {
            synchronized(rootsListeners) {
                rootsListeners.remove(listener)
                if (rootsListeners.isEmpty()) {
                    rootsPollJob?.cancel()
                    rootsPollJob = null
                }
            }
        }
    }

    private suspend fun pollRoots() {
        while (true) {
            val sourceOverride = rootsSourceForTesting
            val roots = withContext(Dispatchers.IO) {
                runCatching {
                    sourceOverride?.invoke() ?: getRoots().also { list ->
                        // Resolve Windows drive labels here so the EDT renderer only ever
                        // hits the cache (getSystemDisplayName is a blocking shell call).
                        list.forEach { DriveLabels.getDisplayText(it) }
                    }
                }.getOrNull()
            }
            if (roots != null && roots != cachedRoots) {
                cachedRoots = roots
                val snapshot = rootsListeners.toList()
                withContext(Dispatchers.EDT) {
                    for (listener in snapshot) {
                        runCatching { listener(roots) }
                            .onFailure { thisLogger().warn("Drive-roots listener failed", it) }
                    }
                }
            }
            delay((rootsPollIntervalMsForTesting ?: ROOTS_POLL_INTERVAL_MS).milliseconds)
        }
    }

    fun getRoots(): List<String> {
        return if (isWindows) {
            val roots = File.listRoots().map { it.absolutePath }.toMutableList()
            val home = System.getProperty("user.home")
            if (home != null) {
                val homePath = Path.of(home)
                if (homePath.exists() && homePath.isDirectory()) {
                    roots.add(homePath.toString())
                }
            }
            roots
        } else {
            val roots = mutableListOf("/")

            val home = System.getProperty("user.home")
            if (home != null) {
                val homePath = Path.of(home)
                if (homePath.exists() && homePath.isDirectory()) {
                    roots.add(homePath.toString())
                }
            }

            if (isMac) {
                addSubdirectories(roots, Path.of("/Volumes"))
            } else {
                addSubdirectories(roots, Path.of("/media"))
                addSubdirectories(roots, Path.of("/mnt"))
                val user = System.getProperty("user.name")
                if (user != null) {
                    addSubdirectories(roots, Path.of("/run/media/$user"))
                }
            }

            roots
        }
    }

    private fun addSubdirectories(roots: MutableList<String>, dir: Path) {
        if (dir.exists() && dir.isDirectory()) {
            try {
                Files.newDirectoryStream(dir).use { stream ->
                    stream.filter { it.isDirectory() }.forEach { roots.add(it.toString()) }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun readOwner(path: Path): String = readFileOwner(path)
    private fun readGroup(path: Path): String = readFileGroup(path)
    private fun readPermissions(path: Path): String = readFilePermissions(path, isWindows)
    private fun readInode(path: Path): Long? = readFileInode(path)
    private fun readNlink(path: Path): Int? = readFileNlink(path)

    private fun dosAttrsToString(attrs: DosFileAttributes): String = buildString {
        if (attrs.isReadOnly) append('R')
        if (attrs.isHidden) append('H')
        if (attrs.isSystem) append('S')
        if (attrs.isArchive) append('A')
    }

    private fun copyDirectoryRecursive(source: Path, target: Path) {
        val failures = mutableListOf<Pair<Path, Exception>>()
        OpenVfsRegistry.materializeTreeIfNeeded(source)
        walkFileTree(source, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != source && descendUnlessCycle(dir, attrs) == FileVisitResult.SKIP_SUBTREE) {
                    return FileVisitResult.SKIP_SUBTREE
                }
                val relativePath = source.relativize(dir).toString()
                val targetDir = if (relativePath.isEmpty()) target else target.resolve(relativePath)
                try {
                    Files.createDirectories(targetDir)
                } catch (e: IOException) {
                    failures.add(dir to e)
                    thisLogger().warn("Failed to create directory $targetDir: ${e.message}")
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                try {
                    OpenVfsRegistry.materializeIfNeeded(file)
                    val relativePath = source.relativize(file).toString()
                    copyPreservingAttributes(file, target.resolve(relativePath), replaceExisting = true)
                } catch (e: IOException) {
                    failures.add(file to e)
                    thisLogger().warn("Failed to copy $file: ${e.message}")
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                failures.add(file to exc)
                thisLogger().warn("Failed to copy $file: ${exc.message}")
                return FileVisitResult.CONTINUE
            }
        })
        if (failures.isNotEmpty()) {
            val (firstPath, firstError) = failures.first()
            throw IOException(
                "Failed to copy ${failures.size} item(s) under $source, including $firstPath: ${firstError.message}",
                firstError,
            )
        }
    }

    internal fun crossFileSystemMove(source: Path, target: Path, vararg options: CopyOption) {
        if (source.fileSystem == target.fileSystem) {
            // A lazy-VFS temp dir lives on the default filesystem, so moving an entry out
            // of an open archive takes this branch — pull the real bytes onto the stubs
            // first, or the destination would receive zero-filled placeholders. No-op for
            // paths outside any VFS.
            OpenVfsRegistry.materializeTreeIfNeeded(source)
            withReadOnlyCleared(target) { Files.move(source, target, *options) }
            OpenVfsRegistry.markModified(target)
            return
        }
        val replaceExisting = StandardCopyOption.REPLACE_EXISTING in options
        if (Files.isSymbolicLink(source)) {
            // Recreate the link node on the target side rather than following it:
            // isDirectory() on a dir link would otherwise route it through the recursive
            // copy+delete below, duplicating the target's content and then deleting it.
            if (source.fileSystem.provider() != target.fileSystem.provider()) {
                throw IOException("\"${source.fileName}\" is a symbolic link, and links cannot be stored there")
            }
            if (replaceExisting) deleteIfExistsClearingReadOnly(target)
            copyPreservingAttributes(source, target, replaceExisting = false, nofollow = true)
            deleteClearingReadOnly(source)
            return
        }
        if (source.isDirectory()) {
            // Same-FS Files.move(..., REPLACE_EXISTING) replaces atomically (or fails on a
            // non-empty target). copyDirectoryRecursive alone would *merge* into an existing
            // target, leaving stale entries the user expected to be replaced. Wipe the target
            // first so cross-FS semantics line up with the same-FS path.
            if (replaceExisting && Files.exists(target)) {
                deleteDirectoryRecursive(target)
            }
            copyDirectoryRecursive(source, target)
            deleteDirectoryRecursive(source)
        } else {
            OpenVfsRegistry.materializeIfNeeded(source)
            copyPreservingAttributes(source, target, replaceExisting)
            deleteClearingReadOnly(source)
        }
    }

    private fun renameDirectoryInPlace(source: Path, target: Path): Boolean {
        val local = FileSystems.getDefault()
        if (source.fileSystem != local || target.fileSystem != local) return false
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            OpenVfsRegistry.materializeTreeIfNeeded(source)
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
            OpenVfsRegistry.markModified(target)
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun linksBackInto(dir: Path, lineage: List<Path>): Boolean {
        val attrs = runCatching {
            Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return false
        if (!attrs.isOther) return false
        val real = runCatching { dir.toRealPath() }.getOrNull() ?: return false
        return lineage.any { ancestor -> runCatching { ancestor.toRealPath().startsWith(real) }.getOrDefault(false) }
    }

    private fun isTraversableDirectory(path: Path): Boolean {
        val attrs = runCatching {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return false
        return attrs.isDirectory && !attrs.isOther
    }

    private fun deleteDirectoryRecursive(path: Path) {
        if (!isTraversableDirectory(path)) {
            deleteIfExistsClearingReadOnly(path)
            return
        }
        walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isOther) {
                    deleteClearingReadOnly(dir)
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                deleteClearingReadOnly(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                thisLogger().warn("Failed to delete $file: ${exc.message}")
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) {
                    thisLogger().warn("Failed to fully iterate $dir: ${exc.message}")
                }
                try {
                    deleteClearingReadOnly(dir)
                } catch (e: Exception) {
                    thisLogger().warn("Failed to delete directory $dir: ${e.message}")
                }
                return FileVisitResult.CONTINUE
            }
        })
    }
}

internal fun resolveWalkRoot(path: Path): Path {
    val attrs = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
        ?: return path
    if (attrs.isDirectory && !attrs.isOther) return path
    return runCatching { path.toRealPath() }.getOrDefault(path)
}

internal fun copyPreservingAttributes(source: Path, target: Path, replaceExisting: Boolean, nofollow: Boolean = false) {
    val options = buildList<CopyOption> {
        add(StandardCopyOption.COPY_ATTRIBUTES)
        if (replaceExisting) add(StandardCopyOption.REPLACE_EXISTING)
        if (nofollow) add(LinkOption.NOFOLLOW_LINKS)
    }
    if (!nofollow) refusePipeOrDevice(source)
    if (nofollow && recreatesLinks(source, target) && Files.isSymbolicLink(source)) {
        recreateLink(source, target, replaceExisting)
    } else if (replaceExisting && replacesAFileWithAFile(source, target, nofollow)) {
        copyThenReplace(source, target, options.filter { it != StandardCopyOption.REPLACE_EXISTING })
    } else if (replaceExisting) {
        withReadOnlyCleared(target) { Files.copy(source, target, *options.toTypedArray()) }
    } else {
        Files.copy(source, target, *options.toTypedArray())
    }
    OpenVfsRegistry.markModified(target)
}

private fun replacesAFileWithAFile(source: Path, target: Path, nofollow: Boolean): Boolean {
    if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return false
    return if (nofollow) Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) else Files.isRegularFile(source)
}

private fun copyThenReplace(source: Path, target: Path, options: List<CopyOption>) {
    val staged = stagingSibling(target, "copy")
    try {
        Files.copy(source, staged, *options.toTypedArray())
        withReadOnlyCleared(target) { Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING) }
    } catch (e: Exception) {
        runCatching { deleteIfExistsClearingReadOnly(staged) }
        throw e
    }
}

private fun recreatesLinks(source: Path, target: Path): Boolean {
    val local = FileSystems.getDefault()
    return source.fileSystem == local && target.fileSystem == local
}

private fun recreateLink(source: Path, target: Path, replaceExisting: Boolean) {
    val linkTarget = Files.readSymbolicLink(source)
    val directoryLink = isDirectoryLink(source)
    if (replaceExisting && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
        val staged = stagingSibling(target, "link")
        createSymbolicLinkOfKind(staged, linkTarget, directoryLink)
        try {
            withReadOnlyCleared(target) { Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING) }
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(staged) }
            throw e
        }
    } else {
        createSymbolicLinkOfKind(target, linkTarget, directoryLink)
    }
    runCatching {
        val times = Files.readAttributes(source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        Files.getFileAttributeView(target, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            .setTimes(times.lastModifiedTime(), times.lastAccessTime(), times.creationTime())
    }
}

internal fun targetIsInsideSource(source: Path, target: Path, sourceLinkStaysALink: Boolean = false): Boolean =
    try {
        when {
            source.fileSystem != target.fileSystem -> false
            sourceLinkStaysALink && Files.isSymbolicLink(source) -> {
                val from = resolveBelowRealParent(source)
                resolveBelowRealParent(target) == from || resolveExistingPrefix(target).startsWith(from)
            }
            else -> resolveExistingPrefix(target).startsWith(resolveExistingPrefix(source))
        }
    } catch (_: Exception) {
        false
    }

private fun resolveBelowRealParent(path: Path): Path {
    val absolute = path.toAbsolutePath().normalize()
    return absolute.parent?.let { resolveExistingPrefix(it).resolve(absolute.fileName) } ?: absolute
}

private fun resolveExistingPrefix(path: Path): Path {
    val absolute = path.toAbsolutePath().normalize()
    var existing = absolute
    val missing = ArrayDeque<Path>()
    while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
        missing.addFirst(existing.fileName ?: return absolute)
        existing = existing.parent ?: return absolute
    }
    val real = try {
        existing.toRealPath()
    } catch (_: Exception) {
        existing
    }
    return missing.fold(real) { acc, name -> acc.resolve(name) }
}
