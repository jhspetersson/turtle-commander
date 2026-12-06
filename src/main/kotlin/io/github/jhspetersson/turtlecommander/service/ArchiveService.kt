package io.github.jhspetersson.turtlecommander.service

import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import io.github.jhspetersson.turtlecommander.operation.TarOutputStream
import io.github.jhspetersson.turtlecommander.util.deleteIfExistsClearingReadOnly
import io.github.jhspetersson.turtlecommander.util.createSymbolicLinkOfKind
import io.github.jhspetersson.turtlecommander.util.descendUnlessCycle
import io.github.jhspetersson.turtlecommander.util.isDirectoryLink
import io.github.jhspetersson.turtlecommander.util.refusePipeOrDevice
import io.github.jhspetersson.turtlecommander.util.stagingSibling
import io.github.jhspetersson.turtlecommander.util.withReadOnlyCleared
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.VfsOpenCancelledException
import io.github.jhspetersson.turtlecommander.vfs.VfsOpenProgress
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystemRegistry
import io.github.jhspetersson.turtlecommander.vfs.replaceAtomically
import io.github.jhspetersson.turtlecommander.vfs.symlinkTargetEscapes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.GZIPOutputStream

/**
 * One-shot decision returned by the per-file overwrite prompt. The seven values cover
 * the practical Total-Commander-style button set: act on this one, act on all, the
 * mtime-aware "if older" variants, and a global cancel.
 */
enum class OverwriteResponse {
    OVERWRITE,
    SKIP,
    OVERWRITE_ALL,
    SKIP_ALL,
    /** Overwrite this single file iff source mtime is strictly newer than target. */
    OVERWRITE_IF_OLDER,
    /** Apply the if-older rule to the current file and every remaining file in the run. */
    OVERWRITE_ALL_IF_OLDER,
    /** Abort the whole copy/move/extract operation immediately. */
    CANCEL,
}

/**
 * Long-lived policy carried across the whole copy/move/extract loop. The per-file dialog
 * may upgrade [ASK] to one of the other values; once set, the loop stops asking.
 */
enum class OverwritePolicy { ASK, OVERWRITE_ALL, SKIP_ALL, IF_OLDER }

@Service(Service.Level.PROJECT)
class ArchiveService {

    suspend fun packZip(
        archivePath: Path,
        sourcePaths: List<Path>,
        appendToExisting: Boolean,
        onProgress: (packedCount: Int, fileName: String) -> Unit,
        onError: (path: Path, error: Exception) -> Unit,
        isCancelled: () -> Boolean,
    ): Int = withContext(Dispatchers.IO) {
        if (isCancelled()) return@withContext 0
        OpenVfsRegistry.materializeTreesIfNeeded(sourcePaths, isCancelled)
        if (isCancelled()) return@withContext 0
        packStaged(archivePath, isCancelled, onError, keepsOldEntries = appendToExisting) { staged ->
            if (appendToExisting && Files.exists(archivePath)) {
                Files.copy(archivePath, staged)
            }
            // Single counter: the progress UI and the method's return value must agree on what
            // "packed" means. We count files only — directory entries are created implicitly by
            // walkFileTree and are not interesting to the user as progress ticks.
            var successCount = 0
            var directoryCount = 0
            var failureCount = 0
            val reportError = { path: Path, error: Exception ->
                failureCount++
                onError(path, error)
            }
            val entryNames = PackEntryNames(sourcePaths)
            val ownOutput = OwnOutput(archivePath, staged)
            FileSystems.newFileSystem(staged, mapOf("create" to "true", "useTempFile" to "true")).use { zipFs ->
                fun packDirectory(directory: Path, entryName: String, inside: List<Path>) {
                    var within = inside
                    var top = directory
                    if (Files.isSymbolicLink(directory)) {
                        val real = directory.toRealPath()
                        within = inside + listOfNotNull(directory.toAbsolutePath().parent?.toRealPath())
                        if (within.any { it.startsWith(real) }) {
                            reportError(directory, IOException("\"${directory.fileName}\" links back into a folder being packed"))
                            return
                        }
                        top = real
                    }
                    Files.walkFileTree(top, object : SimpleFileVisitor<Path>() {
                        fun nameOf(path: Path): String {
                            val relative = top.relativize(path).toString().replace("\\", "/")
                            return if (relative.isEmpty()) entryName else "$entryName/$relative"
                        }

                        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (isCancelled()) return FileVisitResult.TERMINATE
                            val zipDir = zipFs.getPath(nameOf(dir))
                            try { Files.createDirectories(zipDir) } catch (_: FileAlreadyExistsException) {}
                            Files.setLastModifiedTime(zipDir, attrs.lastModifiedTime())
                            directoryCount++
                            onProgress(successCount, dir.fileName.toString())
                            return if (dir == top) FileVisitResult.CONTINUE else descendUnlessCycle(dir, attrs)
                        }

                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (isCancelled()) return FileVisitResult.TERMINATE
                            if (ownOutput.contains(file)) return FileVisitResult.CONTINUE
                            try {
                                if (attrs.isSymbolicLink && Files.isDirectory(file)) {
                                    packDirectory(file, nameOf(file), within)
                                    return FileVisitResult.CONTINUE
                                }
                                OpenVfsRegistry.materializeIfNeeded(file)
                                copyPreservingAttributes(file, zipFs.getPath(nameOf(file)), replaceExisting = true)
                                successCount++
                                onProgress(successCount, file.fileName.toString())
                            } catch (e: Exception) {
                                reportError(file, e)
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                            if (isCancelled()) return FileVisitResult.TERMINATE
                            reportError(file, exc)
                            return FileVisitResult.CONTINUE
                        }
                    })
                }

                for (source in sourcePaths) {
                    if (isCancelled()) break
                    val base = entryNames.baseOf(source)
                    if (!entryNames.claim(source)) {
                        reportError(source, entryNames.clash(source))
                        continue
                    }
                    if (Files.isDirectory(source)) {
                        packDirectory(source, base.relativize(source).toString().replace("\\", "/"), emptyList())
                    } else {
                        try {
                            OpenVfsRegistry.materializeIfNeeded(source)
                            val zipEntry = zipFs.getPath(entryNames.nameOf(source))
                            zipEntry.parent?.let { Files.createDirectories(it) }
                            copyPreservingAttributes(source, zipEntry, replaceExisting = true)
                            successCount++
                            onProgress(successCount, source.fileName.toString())
                        } catch (e: Exception) {
                            reportError(source, e)
                        }
                    }
                }
            }
            PackTally(successCount, directoryCount, failureCount)
        }
    }

    suspend fun packTarGz(
        archivePath: Path,
        sourcePaths: List<Path>,
        onProgress: (packedCount: Int, fileName: String) -> Unit,
        onError: (path: Path, error: Exception) -> Unit,
        isCancelled: () -> Boolean,
    ): Int = withContext(Dispatchers.IO) {
        if (isCancelled()) return@withContext 0
        OpenVfsRegistry.materializeTreesIfNeeded(sourcePaths, isCancelled)
        if (isCancelled()) return@withContext 0
        packStaged(archivePath, isCancelled, onError, keepsOldEntries = false) { staged ->
            var successCount = 0
            var directoryCount = 0
            var failureCount = 0
            val reportError = { path: Path, error: Exception ->
                failureCount++
                onError(path, error)
            }
            val entryNames = PackEntryNames(sourcePaths)
            val ownOutput = OwnOutput(archivePath, staged)
            BufferedOutputStream(Files.newOutputStream(staged)).use { fos ->
                GZIPOutputStream(fos).use { gzos ->
                    TarOutputStream(gzos).use { tarOs ->
                        for (source in sourcePaths) {
                            if (isCancelled()) break
                            val base = entryNames.baseOf(source)
                            if (!entryNames.claim(source)) {
                                reportError(source, entryNames.clash(source))
                                continue
                            }
                            if (Files.isDirectory(source)) {
                                Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
                                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                                        if (isCancelled()) return FileVisitResult.TERMINATE
                                        val relativePath = base.relativize(dir).toString().replace("\\", "/")
                                        if (relativePath.isNotEmpty()) {
                                            tarOs.putDirectoryEntry("$relativePath/", attrs.lastModifiedTime().toMillis(), TarOutputStream.modeOf(dir, attrs))
                                            directoryCount++
                                        }
                                        onProgress(successCount, dir.fileName.toString())
                                        return if (dir == source) FileVisitResult.CONTINUE else descendUnlessCycle(dir, attrs)
                                    }

                                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                                        if (isCancelled()) return FileVisitResult.TERMINATE
                                        if (ownOutput.contains(file)) return FileVisitResult.CONTINUE
                                        try {
                                            val relativePath = base.relativize(file).toString().replace("\\", "/")
                                            putTarEntry(tarOs, relativePath, file, attrs)
                                            successCount++
                                            onProgress(successCount, file.fileName.toString())
                                        } catch (e: Exception) {
                                            reportError(file, e)
                                        }
                                        return FileVisitResult.CONTINUE
                                    }

                                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                                        if (isCancelled()) return FileVisitResult.TERMINATE
                                        reportError(file, exc)
                                        return FileVisitResult.CONTINUE
                                    }
                                })
                            } else {
                                try {
                                    val attrs = Files.readAttributes(source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                                    putTarEntry(tarOs, entryNames.nameOf(source), source, attrs)
                                    successCount++
                                    onProgress(successCount, source.fileName.toString())
                                } catch (e: Exception) {
                                    reportError(source, e)
                                }
                            }
                        }
                        tarOs.finish()
                    }
                }
            }
            PackTally(successCount, directoryCount, failureCount)
        }
    }

    private fun putTarEntry(tarOs: TarOutputStream, name: String, file: Path, attrs: BasicFileAttributes) {
        val modTime = attrs.lastModifiedTime().toMillis()
        if (attrs.isSymbolicLink) {
            tarOs.putSymlinkEntry(name, Files.readSymbolicLink(file).toString().replace('\\', '/'), modTime)
        } else {
            refusePipeOrDevice(file)
            tarOs.putFileEntry(name, file, modTime, TarOutputStream.modeOf(file, attrs))
        }
    }

    private class PackEntryNames(sources: List<Path>) {
        private val sharedBase: Path? = sharedBaseOf(sources)
        private val claimed = HashMap<String, Path>()

        fun baseOf(source: Path): Path = sharedBase ?: source.parent ?: source

        fun nameOf(source: Path): String {
            val relative = baseOf(source).relativize(source).toString().replace("\\", "/")
            return relative.ifEmpty { source.fileName?.toString().orEmpty() }
        }

        fun claim(source: Path): Boolean {
            val owner = claimed.getOrPut(nameOf(source)) { source }
            return owner == source
        }

        fun clash(source: Path): IOException =
            IOException("\"${nameOf(source)}\" is already in the archive from ${claimed[nameOf(source)]}")

        private fun sharedBaseOf(sources: List<Path>): Path? {
            val names = sources.map { it.fileName?.toString() }
            if (names.toSet().size == names.size) return null
            if (sources.any { !it.isAbsolute }) return null
            var base = sources.first().parent ?: return null
            while (sources.any { it.fileSystem != base.fileSystem || !it.startsWith(base) || it == base }) {
                base = base.parent ?: return null
            }
            return base
        }
    }

    private class OwnOutput(private val archivePath: Path, private val staged: Path) {
        private val directory: Path? = staged.toAbsolutePath().parent?.let { realOrSame(it) }
        private val spoolsBefore: Set<String> = directory?.let { spoolNames(it) } ?: emptySet()

        fun contains(file: Path): Boolean {
            val name = file.fileName?.toString() ?: return false
            if (name.startsWith(SPOOL_PREFIX) && name !in spoolsBefore) {
                val parent = file.toAbsolutePath().parent ?: return false
                return file.fileSystem == staged.fileSystem && realOrSame(parent) == directory
            }
            return isSame(file, name, staged) || isSame(file, name, archivePath)
        }

        private fun isSame(file: Path, name: String, own: Path): Boolean =
            name.equals(own.fileName?.toString(), ignoreCase = true) &&
                runCatching { Files.isSameFile(file, own) }.getOrDefault(false)

        private fun realOrSame(path: Path): Path = runCatching { path.toRealPath() }.getOrDefault(path)

        private fun spoolNames(directory: Path): Set<String> = runCatching {
            Files.newDirectoryStream(directory, "$SPOOL_PREFIX*").use { stream ->
                stream.mapNotNullTo(HashSet()) { it.fileName?.toString() }
            }
        }.getOrDefault(emptySet())
    }

    private class PackTally(val files: Int, val directories: Int, val failures: Int) {
        val worthKeeping: Boolean get() = files > 0 || (directories > 0 && failures == 0)
    }

    private fun hasContent(path: Path): Boolean = runCatching { Files.size(path) > 0 }.getOrDefault(false)

    private fun packStaged(
        archivePath: Path,
        isCancelled: () -> Boolean,
        onError: (path: Path, error: Exception) -> Unit,
        keepsOldEntries: Boolean,
        write: (Path) -> PackTally,
    ): Int {
        val dir = archivePath.toAbsolutePath().normalize().parent
            ?: throw IOException("Cannot pack into an archive with no parent directory: $archivePath")
        val staged = Files.createTempFile(dir, "tc-pack-", ".tmp")
        try {
            Files.delete(staged)
            val tally = write(staged)
            if (!tally.worthKeeping || isCancelled()) return tally.files
            if (tally.failures > 0 && !keepsOldEntries && hasContent(archivePath)) {
                onError(archivePath, IOException("the existing archive was left unchanged because not every file could be packed"))
                return 0
            }
            replaceAtomically(staged, archivePath)
            return tally.files
        } finally {
            runCatching { Files.deleteIfExists(staged) }
        }
    }

    suspend fun extractArchiveWithProgress(
        archivePath: Path,
        destination: Path,
        initialPolicy: OverwritePolicy,
        onProgress: suspend (extractedCount: Int, currentFile: String) -> Unit,
        onOverwriteConfirm: suspend (path: Path) -> OverwriteResponse,
        onError: suspend (path: Path, error: Exception) -> Unit,
        isCancelled: () -> Boolean,
        openProgress: VfsOpenProgress? = null,
        onTotal: suspend (totalCount: Int) -> Unit = {},
    ): Unit = withContext(Dispatchers.IO) {
        var extractedCount = 0
        var policy = initialPolicy
        var stopped = false

        try {
            VirtualFileSystemRegistry.create(archivePath, openProgress).use { vfs ->
                val root = vfs.root
                data class VfsEntry(val sourcePath: Path, val relativePath: String, val isDirectory: Boolean)
                val entries = mutableListOf<VfsEntry>()
                Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (dir != root) {
                            entries.add(VfsEntry(dir, root.relativize(dir).toString(), true))
                        }
                        return FileVisitResult.CONTINUE
                    }
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        entries.add(VfsEntry(file, root.relativize(file).toString(), false))
                        return FileVisitResult.CONTINUE
                    }
                })
                val unresolvedLinks = vfs.unresolvedLinks.filterKeys { !Files.exists(root.resolve(it), LinkOption.NOFOLLOW_LINKS) }
                onTotal(entries.size + unresolvedLinks.size)
                vfs.materializeAllUnlessCancelled(entries.filter { !it.isDirectory }.map { it.sourcePath }, isCancelled)
                val linksLast = entries.sortedBy { Files.isSymbolicLink(it.sourcePath) }
                val linkSetByName = HashMap<String, Set<String>>()
                for (set in vfs.hardLinkSets()) set.forEach { linkSetByName[it] = set }
                val extractedMember = HashMap<Set<String>, Path>()
                val extractedFolders = mutableListOf<Pair<Path, Path>>()
                val touchedFolders = HashSet<Path>()
                loop@ for ((sourcePath, relativePath, isDirectory) in linksLast) {
                    if (isCancelled()) break
                    if (isDirectory) {
                        val targetDir = destination.resolve(relativePath)
                        try {
                            val existed = Files.isDirectory(targetDir, LinkOption.NOFOLLOW_LINKS)
                            createExtractionDirectories(destination, targetDir)
                            if (!existed) {
                                touchedFolders.add(targetDir)
                                targetDir.parent?.let { touchedFolders.add(it) }
                            }
                            extractedFolders.add(sourcePath to targetDir)
                        } catch (e: Exception) {
                            onError(targetDir, e)
                        }
                    } else {
                        val targetFile = destination.resolve(relativePath)
                        val linkSet = linkSetByName[root.relativize(sourcePath).joinToString("/")]
                        val place = { replaceExisting: Boolean ->
                            createExtractionDirectories(destination, targetFile.parent ?: destination)
                            val member = linkSet?.let { extractedMember[it] }
                            if (member == null || !linkExtracted(member, targetFile, replaceExisting)) {
                                copyExtracted(destination, sourcePath, targetFile, replaceExisting)
                                if (linkSet != null) extractedMember.putIfAbsent(linkSet, targetFile)
                            }
                            targetFile.parent?.let { touchedFolders.add(it) }
                        }
                        try {
                            // Lazy VFSs (currently .iso) populate the temp dir with sparse
                            // stubs; without this the copies below would write zero-filled
                            // files of the right size.
                            OpenVfsRegistry.materializeIfNeeded(sourcePath)
                            createExtractionDirectories(destination, targetFile.parent ?: destination)
                            if (Files.exists(targetFile) || Files.isSymbolicLink(targetFile)) {
                                val action = resolveExtractAction(
                                    sourcePath, targetFile, policy, onOverwriteConfirm,
                                ) { policy = it }
                                when (action) {
                                    ExtractAction.OVERWRITE -> place(true)
                                    ExtractAction.SKIP -> { /* nothing */ }
                                    ExtractAction.CANCEL -> {
                                        stopped = true
                                        break@loop
                                    }
                                }
                            } else {
                                place(false)
                            }
                        } catch (e: Exception) {
                            onError(targetFile, e)
                        }
                    }
                    extractedCount++
                    onProgress(extractedCount, relativePath)
                }
                links@ for ((relativePath, linkTarget) in unresolvedLinks) {
                    if (stopped || isCancelled()) break
                    val targetLink = destination.resolve(relativePath)
                    try {
                        createExtractionDirectories(destination, targetLink.parent ?: destination)
                        val exists = Files.exists(targetLink, LinkOption.NOFOLLOW_LINKS)
                        val action = if (exists) {
                            resolveExtractAction(null, targetLink, policy, onOverwriteConfirm) { policy = it }
                        } else {
                            ExtractAction.OVERWRITE
                        }
                        when (action) {
                            ExtractAction.OVERWRITE -> {
                                createExtractionDirectories(destination, targetLink.parent ?: destination)
                                if (symlinkTargetEscapes(destination, targetLink, linkTarget)) {
                                    throw IOException("the symbolic link to \"$linkTarget\" escapes the extraction destination")
                                }
                                createExtractedLink(targetLink, linkTarget, replaceExisting = exists)
                                targetLink.parent?.let { touchedFolders.add(it) }
                            }
                            ExtractAction.SKIP -> { }
                            ExtractAction.CANCEL -> break@links
                        }
                    } catch (e: Exception) {
                        onError(targetLink, e)
                    }
                    extractedCount++
                    onProgress(extractedCount, relativePath)
                }
                for ((source, target) in extractedFolders.sortedByDescending { it.second.nameCount }) {
                    if (target !in touchedFolders) continue
                    runCatching {
                        Files.setLastModifiedTime(target, vfs.recordedTime(source) ?: Files.getLastModifiedTime(source))
                    }
                }
            }
        } catch (_: VfsOpenCancelledException) {
        } catch (e: Exception) {
            thisLogger().warn("Failed to extract archive $archivePath: ${e.message}")
            onError(archivePath, e)
        }
    }

    private fun linkExtracted(member: Path, target: Path, replaceExisting: Boolean): Boolean = try {
        if (!Files.isRegularFile(member, LinkOption.NOFOLLOW_LINKS)) {
            false
        } else {
            if (replaceExisting) deleteIfExistsClearingReadOnly(target)
            Files.createLink(target, member)
            true
        }
    } catch (_: Exception) {
        false
    }

    private fun copyExtracted(destination: Path, source: Path, target: Path, replaceExisting: Boolean) {
        val isLink = Files.isSymbolicLink(source)
        val linksFit = source.fileSystem.provider() == target.fileSystem.provider()
        if (isLink && !linksFit && Files.isDirectory(source)) {
            throw IOException("\"${source.fileName}\" is a symbolic link to a folder, and links cannot be stored there")
        }
        if (!isLink || !linksFit) {
            copyPreservingAttributes(source, target, replaceExisting)
            return
        }
        val linkTarget = Files.readSymbolicLink(source)
        if (symlinkTargetEscapes(destination, target, linkTarget.toString())) {
            throw IOException("the symbolic link to \"$linkTarget\" escapes the extraction destination")
        }
        if (replaceExisting) deleteIfExistsClearingReadOnly(target)
        createSymbolicLinkOfKind(target, linkTarget, isDirectoryLink(source))
    }

    /**
     * Creates an extraction directory one component at a time and refuses existing link-like
     * ancestors. A later archive must not be able to route a pathname write through a link left
     * by an earlier archive (or through an untrusted link already present in the destination).
     */
    private fun createExtractionDirectories(destination: Path, directory: Path) {
        val root = destination.toAbsolutePath().normalize()
        val target = directory.toAbsolutePath().normalize()
        if (!target.startsWith(root)) {
            throw IOException("the extraction path \"$directory\" escapes the destination")
        }

        Files.createDirectories(root)
        var current = root
        for (component in root.relativize(target)) {
            current = current.resolve(component)
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.createDirectory(current)
                } catch (_: FileAlreadyExistsException) {
                    // Validate the entry below. It may have appeared between the check and create.
                }
            }
            val attributes = Files.readAttributes(
                current,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            if (attributes.isSymbolicLink || attributes.isOther) {
                throw IOException("refusing to extract through symbolic link or reparse point \"$current\"")
            }
            if (!attributes.isDirectory) {
                throw FileAlreadyExistsException(current.toString(), null, "not a directory")
            }
        }
    }

    private fun createExtractedLink(link: Path, linkTarget: String, replaceExisting: Boolean) {
        try {
            val target = link.fileSystem.getPath(linkTarget)
            if (!replaceExisting) {
                Files.createSymbolicLink(link, target)
                return
            }
            val staged = stagingSibling(link, "link")
            Files.createSymbolicLink(staged, target)
            try {
                withReadOnlyCleared(link) { Files.move(staged, link, StandardCopyOption.REPLACE_EXISTING) }
            } catch (e: Exception) {
                runCatching { Files.deleteIfExists(staged) }
                throw e
            }
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            throw IOException("the symbolic link to \"$linkTarget\" could not be created: $reason", e)
        }
    }

    private enum class ExtractAction { OVERWRITE, SKIP, CANCEL }

    /**
     * Mirror of FileOperationService.resolveOverwriteAction for the extract path. The
     * service is in the same module but extract is the only consumer that can't sit
     * on the FileOperationService instance directly (it works through a VFS), so the
     * decision logic is duplicated rather than dragged through another dependency.
     */
    private suspend fun resolveExtractAction(
        source: Path?,
        target: Path,
        policy: OverwritePolicy,
        onOverwriteConfirm: suspend (Path) -> OverwriteResponse,
        setPolicy: (OverwritePolicy) -> Unit,
    ): ExtractAction = when (policy) {
        OverwritePolicy.OVERWRITE_ALL -> ExtractAction.OVERWRITE
        OverwritePolicy.SKIP_ALL -> ExtractAction.SKIP
        OverwritePolicy.IF_OLDER -> ifOlder(source, target)
        OverwritePolicy.ASK -> when (onOverwriteConfirm(target)) {
            OverwriteResponse.OVERWRITE -> ExtractAction.OVERWRITE
            OverwriteResponse.SKIP -> ExtractAction.SKIP
            OverwriteResponse.OVERWRITE_ALL -> {
                setPolicy(OverwritePolicy.OVERWRITE_ALL); ExtractAction.OVERWRITE
            }
            OverwriteResponse.SKIP_ALL -> {
                setPolicy(OverwritePolicy.SKIP_ALL); ExtractAction.SKIP
            }
            OverwriteResponse.OVERWRITE_IF_OLDER -> ifOlder(source, target)
            OverwriteResponse.OVERWRITE_ALL_IF_OLDER -> {
                setPolicy(OverwritePolicy.IF_OLDER); ifOlder(source, target)
            }
            OverwriteResponse.CANCEL -> ExtractAction.CANCEL
        }
    }

    private fun ifOlder(source: Path?, target: Path): ExtractAction {
        if (source == null) return ExtractAction.SKIP
        val sourceNewer = try {
            Files.getLastModifiedTime(source) > Files.getLastModifiedTime(target)
        } catch (_: Exception) {
            true
        }
        return if (sourceNewer) ExtractAction.OVERWRITE else ExtractAction.SKIP
    }
}

private const val SPOOL_PREFIX = "zipfstmp"
